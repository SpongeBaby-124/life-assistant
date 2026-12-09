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
import com.lifeassistant.collector.service.Notifications

class UploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as App).container
        val photosOnly = inputData.getBoolean(UploadScheduler.KEY_PHOTOS_ONLY, false)
        val outcome = if (photosOnly) {
            container.uploadExecutor.runPhotosOnly()
        } else {
            container.uploadExecutor.runOnce()
        }
        return when (outcome) {
            UploadExecutor.Outcome.Done -> Result.success()
            UploadExecutor.Outcome.Retry -> Result.retry()
            UploadExecutor.Outcome.AuthInvalid -> Result.failure()
        }
    }

    /** 兼容 Android 12~15 加急任务（setExpedited）在配额不足回退前台服务时的必需实现。 */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_FOREGROUND)
            .setSmallIcon(R.drawable.ic_stat_assistant)
            .setContentTitle("正在快速同步关键提醒")
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(
                EXPEDITED_UPLOAD_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            )
        } else {
            ForegroundInfo(EXPEDITED_UPLOAD_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val EXPEDITED_UPLOAD_NOTIFICATION_ID = 1098
    }
}
