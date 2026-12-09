package com.lifeassistant.collector.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.lifeassistant.collector.App
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.service.AlignedSyncReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 调度入口：
 * - 普通设备数据按北京时间整点/半点刻度（默认 30 分钟，如 12:00、12:30）批量同步；
 * - 高时效履约（外卖放柜/送达、快递取件码、检票口变动）走 15 秒合并加急快传通道；
 * - 拍照待办独立通道，立即上传并由服务器即时唤醒 Hermes。
 */
object UploadScheduler {

    private const val UNIQUE_ALL = "upload_worker_all"
    private const val UNIQUE_FAST = "upload_worker_fast"
    private const val UNIQUE_PHOTOS = "upload_worker_photos"
    const val KEY_PHOTOS_ONLY = "photos_only"
    private const val FAST_SYNC_DEFAULT_DELAY_SEC = 15L
    private const val FAST_SYNC_FALLBACK_EXTRA_SEC = 15L

    private val fastDebounceArmed = AtomicBoolean(false)
    @Volatile
    private var fastDebounceJob: Job? = null

    /** 立即上传全部（待上传事件 + 待上传照片），用于整点同步或用户点击「立即同步」。 */
    fun scheduleAllNow(context: Context, delaySeconds: Long = 0L) {
        val builder = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(networkConstraints())
            .setInputData(Data.Builder().putBoolean(KEY_PHOTOS_ONLY, false).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        if (delaySeconds > 0L) {
            builder.setInitialDelay(delaySeconds, TimeUnit.SECONDS)
        } else {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_ALL, ExistingWorkPolicy.REPLACE, builder.build())
    }

    /**
     * 高时效快传通道（15 秒合并防抖 + 加急发车，双轨防丢）：
     * - 仅在捕获到外卖放柜/送达/取餐码、新快递取件码、高铁/航班检票口或延误等极低频关键事件时调用；
     * - 正常态：进程内合并 15 秒内的连续关联通知（如骑手放柜取件码 + 平台已送达），到点后以
     *   setExpedited 零延迟加急立即上传，避免被普通 WorkManager/Doze 拖延 3~5 分钟；
     * - 兜底态：同步写入一条稍晚的持久化 WorkManager 任务（KEEP），即使 15 秒内进程被杀仍保底上传。
     */
    fun scheduleFastSync(context: Context, delaySeconds: Long = FAST_SYNC_DEFAULT_DELAY_SEC) {
        val appContext = context.applicationContext
        val cleanDelay = delaySeconds.coerceAtLeast(1L)

        // 1) 持久化兜底轨：防极端情况下防抖期间进程被杀导致漏发
        val fallbackReq = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(networkConstraints())
            .setInputData(Data.Builder().putBoolean(KEY_PHOTOS_ONLY, false).build())
            .setInitialDelay(cleanDelay + FAST_SYNC_FALLBACK_EXTRA_SEC, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(UNIQUE_FAST, ExistingWorkPolicy.KEEP, fallbackReq)

        // 2) 加急主轨：首条高优事件到达起精准等待 cleanDelay 秒合并同批消息，随后零延迟加急直发
        val app = appContext as? App ?: return
        if (!fastDebounceArmed.compareAndSet(false, true)) return
        fastDebounceJob = app.container.appScope.launch(Dispatchers.Default) {
            try {
                delay(cleanDelay * 1000L)
                enqueueExpeditedFastUpload(appContext)
            } finally {
                fastDebounceArmed.set(false)
            }
        }
    }

    private fun enqueueExpeditedFastUpload(context: Context) {
        val expeditedReq = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(networkConstraints())
            .setInputData(Data.Builder().putBoolean(KEY_PHOTOS_ONLY, false).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_FAST, ExistingWorkPolicy.REPLACE, expeditedReq)
    }

    /** 仅立即上传手写待办照片，不提前发送普通待上传事件。 */
    fun schedulePhotosOnlyUrgent(context: Context, delaySeconds: Long = 1L) {
        val builder = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(networkConstraints())
            .setInputData(Data.Builder().putBoolean(KEY_PHOTOS_ONLY, true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        if (delaySeconds > 0L) {
            builder.setInitialDelay(delaySeconds, TimeUnit.SECONDS)
        } else {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_PHOTOS, ExistingWorkPolicy.APPEND_OR_REPLACE, builder.build())
    }

    /** 兼容旧调用点：常规触发走立即批量同步。 */
    fun scheduleNormal(context: Context) = scheduleAllNow(context, delaySeconds = 0L)

    /** 兼容旧调用点：紧急触发走立即批量同步。 */
    fun scheduleUrgent(context: Context, delaySeconds: Long = 1L) =
        scheduleAllNow(context, delaySeconds = delaySeconds)

    /** 解绑时取消全部待执行上传任务。 */
    fun cancelAll(context: Context) {
        fastDebounceJob?.cancel()
        fastDebounceJob = null
        fastDebounceArmed.set(false)
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(UNIQUE_ALL)
        wm.cancelUniqueWork(UNIQUE_FAST)
        wm.cancelUniqueWork(UNIQUE_PHOTOS)
    }

    private fun networkConstraints(): Constraints =
        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

object HeartbeatScheduler {

    private const val UNIQUE_LEGACY_ALIGNED = "aligned_sync_worker"
    private const val UNIQUE_LEGACY_PERIODIC = "heartbeat_worker"
    private const val UNIQUE_ONCE = "heartbeat_once"
    private const val TAG_ALIGNED_FALLBACK = "aligned_sync_fallback"
    const val KEY_TARGET_SLOT_MS = "target_slot_ms"
    private const val ALARM_REQUEST_CODE = 3101
    private const val PRE_SYNC_ALARM_REQUEST_CODE = 3102
    private const val PRE_SYNC_LEAD_MS = 3L * 60_000L
    private const val FALLBACK_GRACE_MS = 90_000L

    /**
     * 双轨北京时间整点/半点精准排期 + 上传前 3 分钟静默预采集：
     * 1. 预采集轨：在 nextSlotMs - 3 分钟静默扫描负一屏交互窗口与通知栏存量，提前备好数据；
     * 2. 主轨：AlarmManager RTC_WAKEUP（锁屏 Doze 休眠不停表，秒级对齐 :00 / :30）；
     * 3. 兜底轨：按目标槽位分桶命名，延后 90 秒作为安全网；校时或切换周期时通过 resetPending 清理旧延迟。
     */
    fun scheduleAligned(context: Context, intervalMinutes: Int, resetPending: Boolean = false) {
        val wm = WorkManager.getInstance(context)
        // 清理旧版非对齐周期任务与旧版共用名任务
        wm.cancelUniqueWork(UNIQUE_LEGACY_PERIODIC)
        wm.cancelUniqueWork(UNIQUE_LEGACY_ALIGNED)
        if (resetPending) {
            wm.cancelAllWorkByTag(TAG_ALIGNED_FALLBACK)
        }

        val nowMs = System.currentTimeMillis()
        val nextSlotMs = SyncClock.nextAlignedSlotMs(nowMs, intervalMinutes)
        val delayMs = (nextSlotMs - nowMs).coerceAtLeast(1_000L)

        schedulePreSyncAlarm(context, nowMs, nextSlotMs)
        scheduleExactAlarm(context, nextSlotMs)

        val nextSlotName = "aligned_slot_${SyncClock.currentSlotKey(nextSlotMs, intervalMinutes)}_$intervalMinutes"
        val request = OneTimeWorkRequestBuilder<HeartbeatWorker>()
            .addTag(TAG_ALIGNED_FALLBACK)
            .setInputData(Data.Builder().putLong(KEY_TARGET_SLOT_MS, nextSlotMs).build())
            .setInitialDelay(delayMs + FALLBACK_GRACE_MS, TimeUnit.MILLISECONDS)
            .build()
        val policy = if (resetPending) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        wm.enqueueUniqueWork(nextSlotName, policy, request)
    }

    /** 彻底取消整点闹钟、预采闹钟及全部 WorkManager 兜底同步任务（未绑定或解绑时调用）。 */
    fun cancelAll(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java)
        if (am != null) {
            val prePi = PendingIntent.getBroadcast(
                context,
                PRE_SYNC_ALARM_REQUEST_CODE,
                Intent(context, AlignedSyncReceiver::class.java).apply {
                    action = AlignedSyncReceiver.ACTION_PRE_SYNC_CAPTURE
                },
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (prePi != null) {
                runCatching { am.cancel(prePi) }
                runCatching { prePi.cancel() }
            }
            val mainPi = PendingIntent.getBroadcast(
                context,
                ALARM_REQUEST_CODE,
                Intent(context, AlignedSyncReceiver::class.java).apply {
                    action = AlignedSyncReceiver.ACTION_ALIGNED_SYNC
                },
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (mainPi != null) {
                runCatching { am.cancel(mainPi) }
                runCatching { mainPi.cancel() }
            }
        }
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(UNIQUE_LEGACY_PERIODIC)
        wm.cancelUniqueWork(UNIQUE_LEGACY_ALIGNED)
        wm.cancelUniqueWork(UNIQUE_ONCE)
        wm.cancelAllWorkByTag(TAG_ALIGNED_FALLBACK)
    }

    /** 检查是否已拥有 Android 12+ 精确闹钟权限。 */
    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    /** 在每次整点上传前 3 分钟触发静默预采集（负一屏交互窗口 + 通知栏存量）。 */
    private fun schedulePreSyncAlarm(context: Context, nowMs: Long, nextSlotMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val preTriggerMs = nextSlotMs - PRE_SYNC_LEAD_MS
        val intent = Intent(context, AlignedSyncReceiver::class.java).apply {
            action = AlignedSyncReceiver.ACTION_PRE_SYNC_CAPTURE
            putExtra(AlignedSyncReceiver.EXTRA_TARGET_SLOT_MS, nextSlotMs)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            PRE_SYNC_ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (preTriggerMs <= nowMs + 10_000L) {
            runCatching { am.cancel(pi) }
            return
        }
        runCatching {
            if (canScheduleExactAlarms(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, preTriggerMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, preTriggerMs, pi)
            }
        }
    }

    private fun scheduleExactAlarm(context: Context, triggerAtMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, AlignedSyncReceiver::class.java).apply {
            action = AlignedSyncReceiver.ACTION_ALIGNED_SYNC
            putExtra(AlignedSyncReceiver.EXTRA_TARGET_SLOT_MS, triggerAtMs)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            if (canScheduleExactAlarms(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }

    /** 兼容旧入口：使用默认 30 分钟刻度对齐。 */
    fun schedulePeriodic(context: Context) {
        scheduleAligned(context, SyncClock.DEFAULT_INTERVAL_MIN)
    }

    /** 立即触发一次加急同步与心跳（闹钟唤醒 / 开机兜底时由 WorkManager 承载，彻底避免广播 ANR）。 */
    fun scheduleOnce(context: Context, targetSlotMs: Long = 0L) {
        val builder = OneTimeWorkRequestBuilder<HeartbeatWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        if (targetSlotMs > 0L) {
            builder.setInputData(Data.Builder().putLong(KEY_TARGET_SLOT_MS, targetSlotMs).build())
        }
        WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, builder.build())
    }
}

object ConfigScheduler {

    private const val UNIQUE_NAME = "config_worker"

    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<ConfigWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    }
}
