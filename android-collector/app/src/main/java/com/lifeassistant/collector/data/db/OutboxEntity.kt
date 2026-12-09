package com.lifeassistant.collector.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 表 1：outbox（待上传事件队列）。
 */
@Entity(
    tableName = "outbox",
    indices = [Index("ts_epoch_ms"), Index("local_date")]
)
data class OutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "event_id")
    val eventId: String,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "ts_epoch_ms")
    val tsEpochMs: Long,
    @ColumnInfo(name = "local_date")
    val localDate: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "byte_size")
    val byteSize: Int,
    @ColumnInfo(name = "attempts")
    val attempts: Int = 0,
    @ColumnInfo(name = "created_at")
    val createdAt: Long
)
