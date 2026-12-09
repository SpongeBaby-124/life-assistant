package com.lifeassistant.collector.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lifeassistant.collector.App
import com.lifeassistant.collector.core.ConfigRepository
import kotlinx.coroutines.CancellationException

/**
 * 6 小时周期任务：拉取远程配置 + 清理过期日志与照片文件。
 */
class ConfigWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as App).container
        return try {
            val fetchRes = container.configRepository.fetch(force = true)
            container.maintenance.cleanup()
            if (fetchRes is ConfigRepository.FetchResult.Failed) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }
}
