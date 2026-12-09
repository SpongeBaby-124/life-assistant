package com.lifeassistant.collector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lifeassistant.collector.App
import com.lifeassistant.collector.collect.HyperOsAssistantAccessibilityService
import com.lifeassistant.collector.collect.NotifyListenerService
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.work.HeartbeatScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 北京时间整点/半点精准同步与上传前 3 分钟预采集广播接收器（由 AlarmManager.RTC_WAKEUP 唤醒）。
 *
 * ANR 安全铁律：
 * - BroadcastReceiver.goAsync() 窗口极短，严禁在广播内直接跑长耗时 HTTP 网络上传！
 * - ACTION_PRE_SYNC_CAPTURE：严格限 4 秒超时做轻量本地窗口预采；
 * - ACTION_ALIGNED_SYNC：毫秒级续排下一刻度并立即移交加急 WorkManager（HeartbeatWorker）执行同步上传。
 */
class AlignedSyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? App ?: return
        val pendingResult = goAsync()

        app.container.appScope.launch(Dispatchers.IO) {
            try {
                val container = app.container
                withTimeoutOrNull(3_000L) { container.awaitInitialized() }
                if (container.secureStore.credentials.value == null) {
                    HeartbeatScheduler.cancelAll(context)
                    return@launch
                }

                when (action) {
                    ACTION_PRE_SYNC_CAPTURE -> {
                        val targetSlotMs = intent.getLongExtra(
                            EXTRA_TARGET_SLOT_MS,
                            System.currentTimeMillis() + 3L * 60_000L
                        )
                        withTimeoutOrNull(4_000L) {
                            if (!container.prefs.isPaused() && !container.remoteConfigStore.config.value.sharedMode) {
                                if (container.prefs.isModuleEnabled(ModuleIds.HYPEROS_ASSISTANT)) {
                                    runCatching {
                                        HyperOsAssistantAccessibilityService.runPreSyncSilentScan(app, targetSlotMs)
                                    }
                                }
                                if (container.prefs.isModuleEnabled(ModuleIds.NOTIFICATION)) {
                                    runCatching {
                                        NotifyListenerService.rescanActiveNotifications(bypassDedupe = false)
                                    }
                                }
                            }
                        }
                    }

                    ACTION_ALIGNED_SYNC -> {
                        val targetSlotMs = intent.getLongExtra(EXTRA_TARGET_SLOT_MS, 0L)
                        val intervalMin = runCatching { container.prefs.uploadIntervalMin() }
                            .getOrDefault(30)
                        // 先立即交由加急 HeartbeatWorker 承载真实采集与网络批量上传，彻底规避 goAsync ANR
                        runCatching { HeartbeatScheduler.scheduleOnce(context, targetSlotMs) }
                        runCatching { HeartbeatScheduler.scheduleAligned(context, intervalMin) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                runCatching { HeartbeatScheduler.scheduleOnce(context) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_ALIGNED_SYNC = "com.lifeassistant.collector.action.ALIGNED_SYNC"
        const val ACTION_PRE_SYNC_CAPTURE = "com.lifeassistant.collector.action.PRE_SYNC_CAPTURE"
        const val EXTRA_TARGET_SLOT_MS = "target_slot_ms"
    }
}
