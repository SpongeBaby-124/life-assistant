package com.lifeassistant.collector.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 表 2：upload_log（已上传记录，界面仅展示最近 24 小时，支持点击查看完整上传内容）。
 */
@Entity(
    tableName = "upload_log",
    indices = [Index("local_date"), Index("created_at")]
)
data class UploadLogEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "summary")
    val summary: String,
    @ColumnInfo(name = "detail_json", defaultValue = "")
    val detailJson: String = "",
    @ColumnInfo(name = "local_date")
    val localDate: String,
    @ColumnInfo(name = "created_at")
    val createdAt: Long
)
