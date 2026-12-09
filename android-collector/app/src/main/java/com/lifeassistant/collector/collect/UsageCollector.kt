package com.lifeassistant.collector.collect

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.EventQueue
import com.lifeassistant.collector.core.LateNightSession
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.core.UsageDailyPayload
import com.lifeassistant.collector.core.UsagePackageItem
import com.lifeassistant.collector.data.prefs.PrefsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * v2：App 使用时长。
 * 必须用 queryEvents 自行配对 ACTIVITY_RESUMED / ACTIVITY_PAUSED / ACTIVITY_STOPPED，
 * 禁止使用 queryUsageStats（系统桶统计跨天误差大）。
 */
class UsageCollector(
    private val context: Context,
    private val queue: EventQueue,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) : Collector {

    override val id: String = ModuleIds.USAGE
    override val allowedInSharedMode: Boolean = true

    @Volatile
    private var started = false
    private val emitMutex = Mutex()

    override fun hasRequiredPermissions(): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = runCatching {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }.getOrDefault(AppOpsManager.MODE_DEFAULT)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Synchronized
    override fun start() {
        started = true
    }

    @Synchronized
    override fun stop() {
        started = false
    }

    val isRunning: Boolean get() = started

    /**
     * 由 HeartbeatWorker 在晚间（20:00–21:59）与睡前（23:00–23:59）各上报一次使用时长：
     * 收窄睡前槽至 23 点，避免 22:00 提前锁死而遗漏 22:00–23:59 的熬夜时长。
     */
    suspend fun emitDailyIfDue() = emitMutex.withLock {
        if (!started || !hasRequiredPermissions()) return
        if (prefs.isPaused()) return
        val now = LocalDateTime.now()
        val slot = when (now.hour) {
            in 20..21 -> "21"
            23 -> "23"
            else -> return
        }
        val date = now.toLocalDate().toString()
        val key = "$date-$slot"
        if (prefs.lastUsageSlot() == key) return

        val payload = withContext(Dispatchers.IO) { queryDaily(now) }
        val enqueued = queue.enqueue(
            "usage.daily",
            AppJson.encodeToJsonElement(UsageDailyPayload.serializer(), payload)
        )
        if (enqueued) {
            prefs.setLastUsageSlot(key)
        }
    }

    private fun queryDaily(now: LocalDateTime): UsageDailyPayload {
        val dayStart = TimeUtils.epochMs(now.toLocalDate())
        val endMs = System.currentTimeMillis()
        val usageStatsManager = context.getSystemService(UsageStatsManager::class.java)

        // 按“包名/类名”组件级跟踪活跃界面，避免同 App 跳转 A.PAUSED -> B.RESUMED -> A.STOPPED 误杀 B 的会话
        val resumedAt = HashMap<String, ActiveActivity>()
        val durations = HashMap<String, Long>()
        val sessions = mutableListOf<Session>()
        var unlocks = 0

        val events = runCatching { usageStatsManager?.queryEvents(dayStart, endMs) }.getOrNull()
        if (events != null) {
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                val componentKey = "$pkg/${event.className.orEmpty()}"
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> {
                        resumedAt[componentKey] = ActiveActivity(pkg, event.timeStamp)
                    }

                    UsageEvents.Event.ACTIVITY_PAUSED,
                    UsageEvents.Event.ACTIVITY_STOPPED -> {
                        val active = resumedAt.remove(componentKey) ?: continue
                        addSession(active.packageName, active.startMs, event.timeStamp, durations, sessions)
                    }

                    // 熄屏或回到锁屏界面时立即结束所有挂起中的前台会话，避免把锁屏时长误算成某 App 使用时长
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                    UsageEvents.Event.KEYGUARD_SHOWN -> {
                        if (resumedAt.isNotEmpty()) {
                            for (active in resumedAt.values) {
                                addSession(active.packageName, active.startMs, event.timeStamp, durations, sessions)
                            }
                            resumedAt.clear()
                        }
                    }

                    UsageEvents.Event.KEYGUARD_HIDDEN -> unlocks++
                }
            }
            // 统计结束时仍在使用的会话
            for (active in resumedAt.values) {
                addSession(active.packageName, active.startMs, endMs, durations, sessions)
            }
        }

        val byPackage = durations.entries
            .map { it.key to (it.value / 60_000L).toInt() }
            .filter { it.second >= 1 }
            .sortedByDescending { it.second }
            .take(30)
            .map { (pkg, minutes) -> UsagePackageItem(pkg, resolveAppName(pkg), minutes) }

        val totalMin = byPackage.sumOf { it.minutes }

        val lateNight = sessions
            .filter { isLateNight(it.startMs, it.endMs) && it.endMs - it.startMs >= 3L * 60_000L }
            .map {
                LateNightSession(
                    start = TimeUtils.iso(it.startMs),
                    end = TimeUtils.iso(it.endMs),
                    packageName = it.packageName
                )
            }

        return UsageDailyPayload(
            date = now.toLocalDate().toString(),
            total_min = totalMin,
            unlocks = unlocks,
            by_package = byPackage,
            late_night_sessions = lateNight
        )
    }

    private fun addSession(
        pkg: String,
        startMs: Long,
        endMs: Long,
        durations: MutableMap<String, Long>,
        sessions: MutableList<Session>
    ) {
        if (endMs <= startMs) return
        durations[pkg] = (durations[pkg] ?: 0L) + (endMs - startMs)
        sessions.add(Session(pkg, startMs, endMs))
    }

    private fun isLateNight(startMs: Long, endMs: Long): Boolean {
        val startHour = Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault()).hour
        val endHour = Instant.ofEpochMilli(endMs).atZone(ZoneId.systemDefault()).hour
        return startHour >= 23 || startHour < 6 || endHour >= 23 || endHour < 6
    }

    private fun resolveAppName(packageName: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)

    private data class ActiveActivity(val packageName: String, val startMs: Long)

    private data class Session(val packageName: String, val startMs: Long, val endMs: Long)
}
