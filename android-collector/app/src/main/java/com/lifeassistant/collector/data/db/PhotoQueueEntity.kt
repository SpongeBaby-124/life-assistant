package com.lifeassistant.collector.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 表 3：photo_queue（手写待办照片队列）。
 * status: pending | uploaded | confirming | done | failed
 */
@Entity(
    tableName = "photo_queue",
    indices = [Index("local_date")]
)
data class PhotoQueueEntity(
    @PrimaryKey
    @ColumnInfo(name = "photo_id")
    val photoId: String,
    @ColumnInfo(name = "file_path")
    val filePath: String,
    @ColumnInfo(name = "taken_at")
    val takenAt: String,
    @ColumnInfo(name = "local_date")
    val localDate: String,
    @ColumnInfo(name = "note")
    val note: String = "",
    @ColumnInfo(name = "status")
    val status: String = STATUS_PENDING,
    @ColumnInfo(name = "items_count")
    val itemsCount: Int = 0,
    @ColumnInfo(name = "attempts")
    val attempts: Int = 0,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_UPLOADED = "uploaded"
        const val STATUS_CONFIRMING = "confirming"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"
    }
}
