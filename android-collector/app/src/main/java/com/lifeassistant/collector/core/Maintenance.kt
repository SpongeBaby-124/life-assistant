package com.lifeassistant.collector.core

import android.content.Context
import com.lifeassistant.collector.data.db.CollectorDatabase
import com.lifeassistant.collector.data.db.PhotoQueueEntity
import java.io.File

/**
 * 每日维护：清理 24 小时前上传日志、已上传照片文件、7 天前非活跃照片记录、孤儿照片与废弃相机临时原图。
 */
class Maintenance(
    private val context: Context,
    private val db: CollectorDatabase
) {

    suspend fun cleanup() {
        val now = System.currentTimeMillis()

        // 已上传日志在端侧仅保留最近 24 小时
        db.uploadLogDao().deleteOlderThan(now - ONE_DAY_MS)
        db.outboxDao().deleteOlderThan(now - SEVEN_DAYS_MS)

        // 已上传/待确认/已入库且超过 24 小时：只删图片文件，保留记录
        val terminal = db.photoQueueDao().byStatusesOlderThan(
            listOf(
                PhotoQueueEntity.STATUS_UPLOADED,
                PhotoQueueEntity.STATUS_CONFIRMING,
                PhotoQueueEntity.STATUS_DONE
            ),
            now - ONE_DAY_MS
        )
        terminal.forEach { runCatching { File(it.filePath).delete() } }

        // 7 天前且非 pending 活跃状态的照片记录：删除记录与残留文件（绝不误删刚重试或待传中的照片）
        val old = db.photoQueueDao().olderThanNonPending(now - SEVEN_DAYS_MS)
        old.forEach { runCatching { File(it.filePath).delete() } }
        db.photoQueueDao().deleteOlderThanNonPending(now - SEVEN_DAYS_MS)

        // 孤儿对账清理：删除不在 photo_queue 中且超过 1 小时的孤立照片文件
        val trackedPaths = db.photoQueueDao().allFilePaths().toHashSet()
        val orphanCutoff = now - ONE_HOUR_MS
        runCatching {
            File(context.filesDir, "photos").listFiles()?.forEach { f ->
                if (f.isFile && f.absolutePath !in trackedPaths && f.lastModified() < orphanCutoff) {
                    runCatching { f.delete() }
                }
            }
        }

        // 清理超过 1 小时的废弃相机临时原图（防未脱敏 EXIF 原图残留与磁盘膨胀）
        runCatching {
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("todo_") && f.lastModified() < orphanCutoff) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    /** 解绑：清空压缩照片目录与相机临时原图。 */
    fun clearPhotoFiles() {
        runCatching {
            File(context.filesDir, "photos").listFiles()?.forEach { it.delete() }
        }
        runCatching {
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("todo_")) f.delete()
            }
        }
    }

    private companion object {
        const val ONE_HOUR_MS = 60L * 60 * 1000
        const val ONE_DAY_MS = 24L * 60 * 60 * 1000
        const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000
    }
}
