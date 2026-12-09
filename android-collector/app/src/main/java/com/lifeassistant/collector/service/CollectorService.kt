package com.lifeassistant.collector.service

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.lifeassistant.collector.App
import com.lifeassistant.collector.MainActivity
import com.lifeassistant.collector.R
import com.lifeassistant.collector.work.HeartbeatScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 常驻前台采集服务。
 * Android 14/15 硬规则：
 * - 未授予定位权限或后台拉起缺少始终定位权限时，严禁传入 LOCATION 前台服务类型；
 * - 捕获 ForegroundServiceStartNotAllowedException / SecurityException 避免崩溃，降级走兜底恢复提醒。
 */
class CollectorService : LifecycleService() {

    @Volatile
    private var currentPausedUntil: Long = 0L

    private val timeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val container = (application as App).container
            lifecycleScope.launch(Dispatchers.IO) {
                container.awaitInitialized()
                if (container.secureStore.credentials.value == null) return@launch
                val interval = container.prefs.uploadIntervalMin()
                // 校时或变更时区后必须重置旧兜底任务，避免旧单调时钟延迟在错位时刻唤醒
                HeartbeatScheduler.scheduleAligned(this@CollectorService, interval, resetPending = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!startAsForeground()) {
            return
        }
        Notifications.cancelRestoreHint(this)
        val container = (application as App).container
        container.collectorManager.onServiceStarted()

        // 系统校时或时区变化时自动重排整点闹钟
        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, timeChangeReceiver, timeFilter, ContextCompat.RECEIVER_EXPORTED)

        // 暂停状态变化时更新常驻通知文案，并在定时暂停到期后自动复位与恢复通知
        lifecycleScope.launch {
            container.prefs.pausedUntilFlow.distinctUntilChanged().collectLatest { until ->
                currentPausedUntil = until
                val now = System.currentTimeMillis()
                val paused = until == -1L || (until > 0L && now < until)
                updateNotification(paused)
                if (until > now) {
                    val remaining = (until - now).coerceAtMost(24L * 60 * 60_000L)
                    delay(remaining + 500L)
                    val cur = container.prefs.pausedUntil()
                    if (cur > 0L && System.currentTimeMillis() >= cur) {
                        container.prefs.setPausedUntil(0L)
                        currentPausedUntil = 0L
                        updateNotification(false)
                    }
                } else if (until > 0L) {
                    // 启动时发现旧的定时暂停已过期，立即自动复位
                    container.prefs.setPausedUntil(0L)
                    currentPausedUntil = 0L
                }
            }
        }

        // 同步周期变化时立即刷新 AlarmManager RTC 整点闹钟与 WorkManager 安全网（仅在已绑定时排期）
        lifecycleScope.launch {
            container.awaitInitialized()
            container.prefs.uploadIntervalMinFlow.distinctUntilChanged().collectLatest { intervalMin ->
                if (container.secureStore.credentials.value != null) {
                    HeartbeatScheduler.scheduleAligned(this@CollectorService, intervalMin, resetPending = true)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 当用户后续授予了定位权限回到前台并触发 start() 时，自动热刷新前台服务类型（同时保持当前暂停文案）
        if (!startAsForeground()) {
            return START_NOT_STICKY
        }
        Notifications.cancelRestoreHint(this)
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(timeChangeReceiver) }
        val container = (application as App).container
        container.collectorManager.onServiceStopped()
        // 使用应用级作用域刷盘，避免 super.onDestroy() 取消 lifecycleScope 导致亮锁屏缓冲丢失
        container.appScope.launch(Dispatchers.IO) {
            runCatching { container.deviceStateCollector.flushScreenBuffer() }
        }
        super.onDestroy()
    }

    private fun isCurrentlyPaused(now: Long = System.currentTimeMillis()): Boolean {
        val until = currentPausedUntil
        return until == -1L || (until > 0L && now < until)
    }

    /** 尝试进入前台服务；返回 false 表示被系统拦截并已安全降级自停。 */
    private fun startAsForeground(): Boolean {
        val hasFineOrCoarse =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasBackgroundLocation =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        val inForeground = isProcessForeground()

        // Android 14/15 硬规则：
        // - 未授定位权限时严禁附加 LOCATION；
        // - 后台/开机拉起时必须拥有 ACCESS_BACKGROUND_LOCATION（「始终允许」）才能附加 LOCATION，否则会 SecurityException。
        val canAttachLocation = hasFineOrCoarse && (inForeground || hasBackgroundLocation)

        val type = if (Build.VERSION.SDK_INT >= 34) {
            if (canAttachLocation) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        } else {
            if (canAttachLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        }

        val notification = buildNotification(paused = isCurrentlyPaused())
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (e: SecurityException) {
            if (canAttachLocation) {
                // 仅当此前尝试附加 LOCATION 时，才降级为纯 specialUse 重试一次
                val fallbackType = if (Build.VERSION.SDK_INT >= 34) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fallbackType)
                    true
                } catch (_: Exception) {
                    handleForegroundBlocked()
                    false
                }
            } else {
                handleForegroundBlocked()
                false
            }
        } catch (_: IllegalStateException) {
            // 捕获 Android 12/14/15 的 ForegroundServiceStartNotAllowedException，避免闪退
            handleForegroundBlocked()
            false
        }
    }

    private fun handleForegroundBlocked() {
        runCatching { HeartbeatScheduler.scheduleOnce(this) }
        runCatching { Notifications.postRestoreHint(this) }
        runCatching { stopSelf() }
    }

    private fun isProcessForeground(): Boolean = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    private fun buildNotification(paused: Boolean): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, Notifications.CHANNEL_FOREGROUND)
            .setSmallIcon(R.drawable.ic_stat_assistant)
            .setContentTitle(
                getString(
                    if (paused) R.string.foreground_notification_title_paused
                    else R.string.foreground_notification_title
                )
            )
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    private fun updateNotification(paused: Boolean) {
        if (!Notifications.canPostNotifications(this)) return
        try {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID, buildNotification(paused))
        } catch (_: SecurityException) {
            // 权限动态撤销时安全忽略
        }
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.lifeassistant.collector.action.STOP"

        fun start(context: Context) {
            val intent = Intent(context, CollectorService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
