package com.lifeassistant.collector.collect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.HealthStepsPayload
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.StepDeltaCalculator
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import java.util.Locale

/**
 * v2：每日步数。TYPE_STEP_COUNTER 累计值 + 硬件 BOOT_COUNT 真重启校准 + 串行保序消费，整点随心跳上报增量。
 */
class StepsCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.STEPS
    override val allowedInSharedMode: Boolean = false

    @Volatile
    private var started = false
    private var sensorManager: SensorManager? = null
    private var listener: SensorEventListener? = null
    private var stepChannel: Channel<Float>? = null
    private var consumerJob: Job? = null
    private val mutex = Mutex()

    private var hourDelta = 0
    private var dayTotal = 0
    private var dayDate = ""
    private var lastEmitHourKey = ""
    private var baselineLoaded = false
    private var lastBaseline = -1f
    private var lastBootEpochMs = 0L
    private var lastBootCount = -1
    private var lastSampleMs = 0L
    private var lastPersistMs = 0L
    private var dirty = false

    override fun hasRequiredPermissions(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACTIVITY_RECOGNITION
        ) == PackageManager.PERMISSION_GRANTED

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started || !hasRequiredPermissions()) return
        val manager = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return

        // 保序无界通道：严格按传感器回调 FIFO 顺序串行消费，彻底根治批处理突发回调协程乱序触发假重启 Bug
        val channel = Channel<Float>(Channel.UNLIMITED)
        val job = scope.launch(Dispatchers.IO) {
            for (value in channel) {
                handleStep(value)
            }
            // 通道关闭后排空尾部样本并落盘，避免 stop() 丢失尾批步数
            flushStepState()
        }

        val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val value = event.values.getOrNull(0) ?: return
                channel.trySend(value)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // no-op
            }
        }
        // 使用 60 秒硬件批处理延迟，由 Sensor Hub 缓存计步，避免走路时频繁唤醒主 CPU
        val registered = runCatching {
            manager.registerListener(
                sensorListener,
                sensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                STEP_BATCH_LATENCY_US
            )
        }.getOrDefault(false)
        if (registered) {
            started = true
            sensorManager = manager
            listener = sensorListener
            stepChannel = channel
            consumerJob = job
        } else {
            channel.close()
            job.cancel()
        }
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        listener?.let { runCatching { sensorManager?.unregisterListener(it) } }
        listener = null
        sensorManager = null
        // 仅关闭 channel 让 consumerJob 自然消费完尾批并 flushStepState()，不强杀协程
        stepChannel?.close()
        stepChannel = null
        consumerJob = null
    }

    val isRunning: Boolean get() = started

    /** 主动请求 Sensor Hub 立即刷出缓存中的计步事件（用于存量刷新）。 */
    fun flushHardwareBatch() {
        val manager = sensorManager ?: return
        val l = listener ?: return
        runCatching { manager.flush(l) }
    }

    private fun readSystemBootCount(): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    private suspend fun ensureLoadedLocked(today: String) {
        if (baselineLoaded) return
        lastBaseline = prefs.stepBaseline()
        dayDate = prefs.stepDayDate().ifEmpty { today }
        dayTotal = prefs.stepDayTotal()
        lastBootEpochMs = prefs.stepBootEpochMs()
        lastBootCount = prefs.stepBootCount()
        lastSampleMs = prefs.stepLastSampleMs()
        hourDelta = prefs.stepHourDelta()
        lastEmitHourKey = prefs.stepLastEmitHour()
        // 升级自修复：若本地残留旧版乱序 Bug 污染的离谱单日步数（>8 万步），直接重置当天累计防持续污染
        if (dayDate == today && dayTotal > CORRUPTED_DAY_TOTAL_THRESHOLD) {
            dayTotal = 0
            hourDelta = 0
            dirty = true
        }
        baselineLoaded = true
    }

    private suspend fun rolloverDayIfNeededLocked(today: String) {
        if (dayDate.isEmpty() || dayDate == today) return
        // 跨午夜清零前若昨日 23 点仍有未上报步数，先补发一条昨日 23:00 末小时记录，绝不吞步数
        if (hourDelta > 0) {
            val prevKey = "$dayDate-23"
            if (lastEmitHourKey != prevKey) {
                val accepted = queue.enqueue(
                    "health.steps",
                    AppJson.encodeToJsonElement(
                        HealthStepsPayload.serializer(),
                        HealthStepsPayload(
                            date = dayDate,
                            hour = 23,
                            steps = hourDelta,
                            day_total = dayTotal
                        )
                    )
                )
                if (accepted) {
                    lastEmitHourKey = prevKey
                }
            }
        }
        dayDate = today
        dayTotal = 0
        hourDelta = 0
        dirty = true
    }

    private suspend fun handleStep(currentValue: Float) {
        mutex.withLock {
            val nowMs = System.currentTimeMillis()
            val currentBootEpochMs = nowMs - SystemClock.elapsedRealtime()
            val currentBootCount = readSystemBootCount()
            val today = TimeUtils.todayString()
            ensureLoadedLocked(today)
            rolloverDayIfNeededLocked(today)

            val calc = StepDeltaCalculator.compute(
                StepDeltaCalculator.Input(
                    currentValue = currentValue,
                    lastBaseline = lastBaseline,
                    lastBootEpochMs = lastBootEpochMs,
                    currentBootEpochMs = currentBootEpochMs,
                    lastSampleMs = lastSampleMs,
                    nowMs = nowMs,
                    lastBootCount = lastBootCount,
                    currentBootCount = currentBootCount
                )
            )
            // 暂停期间仅更新传感器硬件基线不累加到业务步数，防止暂停期数据污染恢复后统计
            val paused = prefs.isPaused(nowMs)
            if (!paused && calc.delta > 0) {
                dayTotal += calc.delta
                hourDelta += calc.delta
            }
            lastBaseline = calc.nextBaseline
            lastBootEpochMs = calc.nextBootEpochMs
            if (currentBootCount >= 0) lastBootCount = currentBootCount
            lastSampleMs = nowMs
            dirty = true

            // 节流落盘：每 5 分钟最多写 1 次 DataStore（首次校准或异常校准立即落盘，避免杀进程丢基线）
            if (lastPersistMs == 0L || calc.anomalyCalibrated || nowMs - lastPersistMs >= PERSIST_INTERVAL_MS) {
                persistLocked()
            }
        }
    }

    private suspend fun persistLocked() {
        prefs.saveStepState(
            baseline = lastBaseline,
            dayDate = dayDate,
            dayTotal = dayTotal,
            bootEpochMs = lastBootEpochMs,
            lastSampleMs = lastSampleMs,
            bootCount = lastBootCount,
            hourDelta = hourDelta,
            lastEmitHour = lastEmitHourKey
        )
        lastPersistMs = System.currentTimeMillis()
        dirty = false
    }

    /** 主动落盘当前内存中的计步状态。 */
    suspend fun flushStepState() {
        mutex.withLock {
            if (!baselineLoaded || !dirty) return
            persistLocked()
        }
    }

    /** 由 HeartbeatWorker 调用：每个整点后入队一次 health.steps，并顺带落盘。 */
    suspend fun emitHourlyIfDue() {
        if (!started || prefs.isPaused()) return
        mutex.withLock {
            val now = LocalDateTime.now()
            val today = now.toLocalDate().toString()
            ensureLoadedLocked(today)
            rolloverDayIfNeededLocked(today)

            val hourKey = String.format(Locale.US, "%s-%02d", today, now.hour)
            if (lastEmitHourKey == hourKey) {
                if (dirty) persistLocked()
                return
            }
            val accepted = queue.enqueue(
                "health.steps",
                AppJson.encodeToJsonElement(
                    HealthStepsPayload.serializer(),
                    HealthStepsPayload(
                        date = today,
                        hour = now.hour,
                        steps = hourDelta,
                        day_total = dayTotal
                    )
                )
            )
            if (accepted) {
                lastEmitHourKey = hourKey
                hourDelta = 0
                dirty = true
            }
            if (dirty) persistLocked()
        }
    }

    private companion object {
        const val STEP_BATCH_LATENCY_US = 60_000_000 // 60 秒硬件批处理
        const val PERSIST_INTERVAL_MS = 5L * 60_000L // 每 5 分钟最多落盘一次
        const val CORRUPTED_DAY_TOTAL_THRESHOLD = 80_000
    }
}
