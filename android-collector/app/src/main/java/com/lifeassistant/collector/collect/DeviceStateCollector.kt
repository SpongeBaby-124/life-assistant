package com.lifeassistant.collector.collect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.BatteryBand
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.FirstUnlockPayload
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.PowerPayload
import com.lifeassistant.collector.core.ScreenPayload
import com.lifeassistant.collector.core.ScreenTransition
import com.lifeassistant.collector.core.BatteryPayload
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime

/**
 * 设备状态采集：电量滞回、充放电、亮/锁屏缓冲、每日首次解锁。
 */
class DeviceStateCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.DEVICE_STATE
    override val allowedInSharedMode: Boolean = true

    @Volatile
    private var started = false
    private val screenBuffer = mutableListOf<ScreenTransition>()
    private val batteryMutex = Mutex()
    private val unlockMutex = Mutex()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> handleBattery(intent)
                Intent.ACTION_POWER_CONNECTED -> handlePower(true)
                Intent.ACTION_POWER_DISCONNECTED -> handlePower(false)
                Intent.ACTION_SCREEN_ON -> bufferScreen("on")
                Intent.ACTION_SCREEN_OFF -> bufferScreen("off")
                Intent.ACTION_USER_PRESENT -> handleUserPresent()
            }
        }
    }

    override fun hasRequiredPermissions(): Boolean = true

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Android 14+ 动态注册必须显式声明导出性；系统广播使用 RECEIVER_EXPORTED
        val ok = runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            true
        }.getOrDefault(false)
        if (ok) started = true
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    val isRunning: Boolean get() = started

    // ---------- 电量 ----------

    private fun extractBatteryPercent(intent: Intent?): Int {
        if (intent == null) return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        if (level < 0) return -1
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        return ((level * 100) / scale).coerceIn(0, 100)
    }

    private fun handleBattery(intent: Intent) {
        val level = extractBatteryPercent(intent)
        if (level < 0) return
        val charging = isCharging(intent)
        scope.launch(Dispatchers.IO) {
            batteryMutex.withLock {
                if (prefs.isPaused()) return@withLock
                val lastBand = prefs.lastBatteryBand()
                val band = BatteryBand.bandOf(level, lastBand)
                if (band != lastBand) {
                    val accepted = queue.enqueue(
                        "device.battery",
                        AppJson.encodeToJsonElement(
                            BatteryPayload.serializer(),
                            BatteryPayload(level = level, band = band, charging = charging)
                        )
                    )
                    if (accepted) {
                        prefs.setLastBatteryBand(band)
                    }
                }
            }
        }
    }

    private fun handlePower(charging: Boolean) {
        val level = currentBatteryLevel()
        scope.launch(Dispatchers.IO) {
            queue.enqueue(
                "device.power",
                AppJson.encodeToJsonElement(
                    PowerPayload.serializer(),
                    PowerPayload(charging = charging, level = level)
                )
            )
        }
    }

    private fun isCharging(intent: Intent): Boolean {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    fun currentBatteryLevel(): Int {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return extractBatteryPercent(sticky)
    }

    fun isCurrentlyCharging(): Boolean {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        return isCharging(sticky)
    }

    // ---------- 亮 / 锁屏缓冲 ----------

    private fun bufferScreen(state: String) {
        val ts = TimeUtils.nowIso()
        scope.launch(Dispatchers.IO) {
            // 暂停期间绝不写入亮锁屏缓冲，防止恢复后混传暂停期记录
            if (prefs.isPaused()) return@launch
            val transition = ScreenTransition(ts = ts, state = state)
            val shouldFlush = synchronized(screenBuffer) {
                screenBuffer.add(transition)
                screenBuffer.size >= SCREEN_BUFFER_FLUSH_SIZE
            }
            if (shouldFlush) {
                flushScreenBuffer()
            }
        }
    }

    /** 心跳前 / 满 20 条 / 服务销毁时打包成 1 条 device.screen；若入队失败或异常则回补防丢批。 */
    suspend fun flushScreenBuffer() {
        val batch: List<ScreenTransition>
        synchronized(screenBuffer) {
            if (screenBuffer.isEmpty()) return
            batch = screenBuffer.toList()
            screenBuffer.clear()
        }
        try {
            val accepted = queue.enqueue(
                "device.screen",
                AppJson.encodeToJsonElement(ScreenPayload.serializer(), ScreenPayload(batch))
            )
            // 若因为刚刚切换为暂停被丢弃，不再回补；仅在真正发生异常时在 catch 中回补
            if (!accepted) return
        } catch (t: Throwable) {
            synchronized(screenBuffer) {
                screenBuffer.addAll(0, batch)
                if (screenBuffer.size > SCREEN_BUFFER_FLUSH_SIZE * 5) {
                    screenBuffer.subList(0, screenBuffer.size - SCREEN_BUFFER_FLUSH_SIZE * 5).clear()
                }
            }
            throw t
        }
    }

    // ---------- 每日首次解锁 ----------

    private fun handleUserPresent() {
        scope.launch(Dispatchers.IO) {
            unlockMutex.withLock {
                if (prefs.isPaused()) return@withLock
                val now = LocalDateTime.now()
                // 凌晨 4 点前的解锁不计入当日首次解锁
                if (now.hour < 4) return@withLock
                val logicalDate = TimeUtils.logicalDate(now)
                if (logicalDate != prefs.lastFirstUnlockDate()) {
                    val accepted = queue.enqueue(
                        "device.first_unlock",
                        AppJson.encodeToJsonElement(
                            FirstUnlockPayload.serializer(),
                            FirstUnlockPayload(logical_date = logicalDate, unlocked_at = TimeUtils.nowIso())
                        )
                    )
                    if (accepted) {
                        prefs.setLastFirstUnlockDate(logicalDate)
                    }
                }
            }
        }
    }

    private companion object {
        const val SCREEN_BUFFER_FLUSH_SIZE = 20
    }
}
