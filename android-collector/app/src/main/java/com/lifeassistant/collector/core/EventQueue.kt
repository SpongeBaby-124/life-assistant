package com.lifeassistant.collector.core

import com.lifeassistant.collector.data.db.OutboxDao
import com.lifeassistant.collector.data.db.OutboxEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * 事件入队：生成 EventEnvelope、持久化到 outbox，并做容量保护。
 * 暂停期间除 heartbeat 与 app.paused 外的业务事件一律不入队（返回 false，调用方据此避免脏写去重游标）。
 */
class EventQueue(
    private val outboxDao: OutboxDao,
    private val pauseChecker: suspend () -> Boolean,
    private val deviceIdProvider: suspend () -> String
) {

    private val mutex = Mutex()
    private var writesSinceTrim = 0

    suspend fun enqueue(type: String, payload: JsonElement): Boolean =
        enqueueInternal(type, payload, replacePendingSameType = false)

    /**
     * 快照型状态入队（如 alarm.next、calendar.snapshot）：
     * 若待上传队列中已有尚未发出的同类型旧快照，在单事务内原子替换，避免上传中间态与读空窗。
     */
    suspend fun enqueueReplacing(type: String, payload: JsonElement): Boolean =
        enqueueInternal(type, payload, replacePendingSameType = true)

    private suspend fun enqueueInternal(
        type: String,
        payload: JsonElement,
        replacePendingSameType: Boolean
    ): Boolean {
        if (isBusinessEvent(type) && pauseChecker()) return false

        val now = OffsetDateTime.now()
        val ts = now.truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val envelope = EventEnvelope(
            event_id = UUID.randomUUID().toString(),
            device_id = deviceIdProvider(),
            ts = ts,
            type = type,
            payload = payload
        )
        val body = AppJson.encodeToString(EventEnvelope.serializer(), envelope)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val entity = OutboxEntity(
            eventId = envelope.event_id,
            type = type,
            tsEpochMs = now.toInstant().toEpochMilli(),
            localDate = now.toLocalDate().toString(),
            payloadJson = body,
            byteSize = bytes.size,
            attempts = 0,
            createdAt = System.currentTimeMillis()
        )

        mutex.withLock {
            if (replacePendingSameType) {
                outboxDao.replaceByType(type, entity)
            } else {
                outboxDao.insert(entity)
            }
            // 节流触发容量裁剪（每写入 25 条检查一次），减少高频入队的 SQLite 写放大
            writesSinceTrim++
            if (writesSinceTrim >= TRIM_EVERY_N_WRITES) {
                writesSinceTrim = 0
                outboxDao.deleteOlderThan(System.currentTimeMillis() - RETENTION_MS)
                val count = outboxDao.count()
                if (count > MAX_ROWS) outboxDao.deleteOldest(count - MAX_ROWS)
            }
        }
        return true
    }

    private fun isBusinessEvent(type: String): Boolean =
        type != "device.heartbeat" && type != "app.paused"

    companion object {
        const val MAX_ROWS = 5000
        const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        private const val TRIM_EVERY_N_WRITES = 25
    }
}
