package com.lifeassistant.collector.collect

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.core.AlarmPayload
import com.lifeassistant.collector.core.AlarmTimeResolver
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

/**
 * 下一个闹钟：监听系统广播，另由 HeartbeatWorker 在晚间窗口强制读取。
 *
 * 修复两类真机问题：
 * 1. 加入 Mutex + 1.5 秒防抖，根治小米开关闹钟瞬间连发多次广播导致同一秒重复入队；
 * 2. 结合系统 NEXT_ALARM_FORMATTED 交叉校准小米时钟（com.android.deskclock）提前 1 小时预提醒偏差。
 */
class AlarmCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.ALARM
    override val allowedInSharedMode: Boolean = false

    @Volatile
    private var started = false
    private val mutex = Mutex()
    private var debounceJob: Job? = null
    private var initJob: Job? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            // 系统在拨动闹钟开关时常连续发送多条广播，防抖 1.5 秒只采集最终稳定态
            debounceJob?.cancel()
            debounceJob = scope.launch(Dispatchers.IO) {
                delay(DEBOUNCE_MS)
                readAndEnqueue(force = false)
            }
        }
    }

    override fun hasRequiredPermissions(): Boolean = true

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        if (started) return
        val filter = IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        val ok = runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            true
        }.getOrDefault(false)
        if (!ok) return
        started = true
        // 补齐冷启动存量盲区：启动监听时采样一次，保存在 initJob 中便于 stop() 取消
        initJob?.cancel()
        initJob = scope.launch(Dispatchers.IO) {
            runCatching { readAndEnqueue(force = false) }
        }
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        initJob?.cancel()
        initJob = null
        debounceJob?.cancel()
        debounceJob = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    val isRunning: Boolean get() = started

    /** 读取系统下一个已启用闹钟；返回是否成功入队（或无变化跳过）。 */
    suspend fun readAndEnqueue(force: Boolean): Boolean = mutex.withLock {
        if (prefs.isPaused()) return@withLock false
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return@withLock false
        val info = runCatching { alarmManager.nextAlarmClock }.getOrNull()
        val sourcePkg = info?.showIntent?.creatorPackage
        val formattedSystemAlarm = readSystemFormattedAlarm()
        val nowMs = System.currentTimeMillis()
        val prevResolved = prefs.lastResolvedAlarmMs().takeIf { it > nowMs }
        val resolvedMs = info?.triggerTime?.let { rawMs ->
            AlarmTimeResolver.resolveTriggerTimeMs(
                triggerTimeMs = rawMs,
                sourcePkg = sourcePkg,
                systemFormattedAlarm = formattedSystemAlarm,
                nowMs = nowMs,
                isXiaomiDevice = isXiaomiBrand(),
                zone = ZoneId.systemDefault(),
                previousResolvedMs = prevResolved
            )
        }
        val payload = AlarmPayload(
            trigger_at = resolvedMs?.let { TimeUtils.iso(it) },
            source_pkg = if (resolvedMs != null) sourcePkg else null
        )
        val json = AppJson.encodeToString(AlarmPayload.serializer(), payload)
        prefs.setLastResolvedAlarmMs(resolvedMs ?: 0L)
        if (!force && json == prefs.lastAlarmJson()) return@withLock true

        val accepted = queue.enqueueReplacing(
            "alarm.next",
            AppJson.encodeToJsonElement(AlarmPayload.serializer(), payload)
        )
        if (accepted) {
            prefs.setLastAlarmJson(json)
        }
        accepted
    }

    private fun isXiaomiBrand(): Boolean {
        val m = Build.MANUFACTURER.orEmpty().lowercase()
        val b = Build.BRAND.orEmpty().lowercase()
        return listOf("xiaomi", "redmi", "poco").any { m.contains(it) || b.contains(it) }
    }

    @Suppress("DEPRECATION")
    private fun readSystemFormattedAlarm(): String? {
        val resolver = context.contentResolver
        return runCatching {
            Settings.System.getString(resolver, Settings.System.NEXT_ALARM_FORMATTED)
                ?.takeIf { it.isNotBlank() }
                ?: Settings.System.getString(resolver, "next_alarm_clock_formatted")
                    ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private companion object {
        const val DEBOUNCE_MS = 1_500L
    }
}
