package com.lifeassistant.collector.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.lifeassistant.collector.App
import com.lifeassistant.collector.R
import com.lifeassistant.collector.collect.HyperOsAssistantAccessibilityService
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.service.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 对齐刻度的周期同步任务（默认每 30 分钟，严格对齐北京时间 :00 / :30）：
 * 刷盘亮锁屏缓冲 → 整点步数 / 定时快照（严格遵守模块开关、暂停态与 sharedMode）→ 心跳 → 批量上传 → 续排下一刻度。
 */
class HeartbeatWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val targetSlotMs = inputData.getLong(HeartbeatScheduler.KEY_TARGET_SLOT_MS, 0L)
        var cancelled = false
        return try {
            val ok = runAlignedSync(app, targetSlotMs = targetSlotMs)
            if (ok) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (_: Exception) {
            Result.retry()
        } finally {
            // 仅在未被取消（非用户改周期强杀）且仍已绑定凭证时，重读最新周期续排下一槽位
            if (!cancelled) {
                runCatching {
                    app.container.awaitInitialized()
                    if (app.container.secureStore.credentials.value != null) {
                        val latestInterval = app.container.prefs.uploadIntervalMin()
                        HeartbeatScheduler.scheduleAligned(applicationContext, latestInterval)
                    } else {
                        HeartbeatScheduler.cancelAll(applicationContext)
                    }
                }
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_FOREGROUND)
            .setSmallIcon(R.drawable.ic_stat_assistant)
            .setContentTitle("正在执行整点数据同步")
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(
                EXPEDITED_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            )
        } else {
            ForegroundInfo(EXPEDITED_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val EXPEDITED_NOTIFICATION_ID = 1099
        private const val EARLY_ALARM_TOLERANCE_MS = 5_000L
        private val syncMutex = Mutex()

        /**
         * 执行单次北京时间对齐槽同步：
         * - 先 awaitInitialized() 杜绝冷启未加载配置绕过 sharedMode 或未绑定写脏数据；
         * - 仅对心跳落盘与写入 lastSyncSlotKey 使用 NonCancellable，长耗时网络上传正常响应取消；
         * - 所有强制快照严格校验 !paused && !sharedMode && isModuleEnabled(id)。
         */
        suspend fun runAlignedSync(app: App, targetSlotMs: Long = 0L): Boolean = withContext(Dispatchers.IO) {
            val container = app.container
            container.awaitInitialized()
            if (container.secureStore.credentials.value == null) {
                HeartbeatScheduler.cancelAll(app)
                return@withContext true
            }

            // 顺带自动复位已到期的定时暂停（防止 Doze 期间协程延迟导致暂停态滞留）
            val nowMs = System.currentTimeMillis()
            val pausedUntil = container.prefs.pausedUntil()
            if (pausedUntil > 0L && nowMs >= pausedUntil) {
                container.prefs.setPausedUntil(0L)
            }

            var shouldUpload = false
            syncMutex.withLock {
                val intervalMin = container.prefs.uploadIntervalMin()
                // 若 AlarmManager 因 RTC 抖动提前 <= 5 秒触发，仍归属到目标时间槽，避免放空当轮精准同步
                val effectiveMs = if (targetSlotMs > nowMs && (targetSlotMs - nowMs) <= EARLY_ALARM_TOLERANCE_MS) {
                    targetSlotMs
                } else {
                    nowMs
                }
                val slotKey = "${SyncClock.currentSlotKey(effectiveMs, intervalMin)}/$intervalMin"

                if (slotKey == container.prefs.lastSyncSlotKey()) {
                    shouldUpload = container.db.outboxDao().count() > 0 ||
                        container.db.photoQueueDao().pendingCount() > 0
                    return@withLock
                }

                val paused = container.prefs.isPaused(nowMs)
                val sharedMode = container.remoteConfigStore.config.value.sharedMode

                // 仅在未暂停时执行常规采集刷盘，防止暂停期消费缓冲或脏写当日强制槽位
                if (!paused) {
                    if (container.prefs.isModuleEnabled(ModuleIds.DEVICE_STATE)) {
                        runCatching { container.deviceStateCollector.flushScreenBuffer() }
                    }
                    if (!sharedMode && container.prefs.isModuleEnabled(ModuleIds.STEPS)) {
                        runCatching { container.stepsCollector.emitHourlyIfDue() }
                    }

                    // 使用用户本地时区判定早晚窗口，与 CalendarCollector/UsageCollector 日期保持一致
                    val nowLocal = ZonedDateTime.now(ZoneId.systemDefault())
                    val today = nowLocal.toLocalDate().toString()

                    // 早间（06:00-08:59）与晚间（20:00-21:59）强制快照日历（严格受开关与 sharedMode 约束）
                    if (!sharedMode && container.prefs.isModuleEnabled(ModuleIds.CALENDAR)) {
                        val calSlot = when (nowLocal.hour) {
                            in 6..8 -> "$today-am"
                            in 20..21 -> "$today-pm"
                            else -> null
                        }
                        if (calSlot != null && container.prefs.lastCalendarForcedSlot() != calSlot) {
                            runCatching {
                                if (container.calendarCollector.snapshot(force = true)) {
                                    container.prefs.setLastCalendarForcedSlot(calSlot)
                                }
                            }
                        }
                    }

                    // 晚间（20:00-22:59）强制读取次日闹钟（严格受开关与 sharedMode 约束）
                    if (!sharedMode &&
                        container.prefs.isModuleEnabled(ModuleIds.ALARM) &&
                        nowLocal.hour in 20..22 &&
                        container.prefs.lastAlarmForcedDate() != today
                    ) {
                        runCatching {
                            if (container.alarmCollector.readAndEnqueue(force = true)) {
                                container.prefs.setLastAlarmForcedDate(today)
                            }
                        }
                    }

                    // 晚间与睡前使用时长日报（严格受开关与 sharedMode 约束）
                    if (!sharedMode && container.prefs.isModuleEnabled(ModuleIds.USAGE)) {
                        runCatching { container.usageCollector.emitDailyIfDue() }
                    }

                    // 上传前再静默尝试兜底扫描一次澎湃负一屏
                    if (!sharedMode && container.prefs.isModuleEnabled(ModuleIds.HYPEROS_ASSISTANT)) {
                        runCatching {
                            HyperOsAssistantAccessibilityService.runPreSyncSilentScan(app, effectiveMs)
                        }
                    }
                }

                // 仅对毫秒级本地心跳落盘与槽位锁定施加 NonCancellable，防半路截断又不阻塞后续取消
                withContext(NonCancellable) {
                    container.heartbeatEmitter.emit()
                    container.prefs.setLastSyncSlotKey(slotKey)
                }
                shouldUpload = true
            }

            if (shouldUpload) {
                val outcome = container.uploadExecutor.runOnce()
                if (outcome == UploadExecutor.Outcome.Retry) {
                    UploadScheduler.scheduleAllNow(app, delaySeconds = 15)
                }
            }
            true
        }
    }
}
