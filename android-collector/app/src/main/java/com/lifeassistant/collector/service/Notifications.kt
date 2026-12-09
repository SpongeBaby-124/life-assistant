package com.lifeassistant.collector.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lifeassistant.collector.MainActivity
import com.lifeassistant.collector.R

/**
 * 通知渠道与提醒。
 * 常驻渠道使用 IMPORTANCE_MIN：不响铃、不震动、不显示状态栏图标。
 */
object Notifications {

    const val CHANNEL_FOREGROUND = "collector_foreground"
    const val CHANNEL_ALERT = "collector_alert"

    private const val ALERT_NOTIFICATION_ID = 1002

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val foreground = NotificationChannel(
            CHANNEL_FOREGROUND,
            context.getString(R.string.foreground_channel_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "生活助手后台采集运行状态"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }

        val alert = NotificationChannel(
            CHANNEL_ALERT,
            "采集提醒",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "后台采集异常或需要用户处理时的提醒"
        }

        manager.createNotificationChannels(listOf(foreground, alert))
    }

    /** 检查 Android 13+ 通知发送权限（同时消除 Lint MissingPermission Error）。 */
    fun canPostNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    /** 开机或后台被系统拦截时，提醒用户手动打开 App 恢复采集。 */
    fun postRestoreHint(context: Context) {
        if (!canPostNotifications(context)) return
        val intent = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_assistant)
            .setContentTitle("后台采集未启动")
            .setContentText("系统限制了开机自启，请打开「生活助手采集端」恢复采集")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(ALERT_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // 权限动态撤销时安全忽略
        }
    }

    /** 前台服务恢复正常运行后撤销旧的异常提醒通知。 */
    fun cancelRestoreHint(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(ALERT_NOTIFICATION_ID) }
    }
}
