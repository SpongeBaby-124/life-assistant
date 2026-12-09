package com.lifeassistant.collector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lifeassistant.collector.App
import com.lifeassistant.collector.work.HeartbeatScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 开机 / 应用更新后尝试拉起前台服务。
 * 若被系统拦截（ForegroundServiceStartNotAllowedException / SecurityException），
 * 退化为立即调度一次心跳 + 通知用户打开 App。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val app = context.applicationContext as? App ?: return
        val pendingResult = goAsync()
        app.container.appScope.launch(Dispatchers.IO) {
            try {
                app.container.awaitInitialized()
                if (app.container.secureStore.credentials.value == null) return@launch

                val interval = app.container.prefs.uploadIntervalMin()
                HeartbeatScheduler.scheduleAligned(context, interval)
                try {
                    CollectorService.start(context)
                } catch (e: Exception) {
                    // Android 12/14/15 可能抛出 ForegroundServiceStartNotAllowedException 或 SecurityException
                    HeartbeatScheduler.scheduleOnce(context)
                    Notifications.postRestoreHint(context)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 兜底防止冷启动广播异常直接杀进程
            } finally {
                pendingResult.finish()
            }
        }
    }
}
