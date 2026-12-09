package com.lifeassistant.collector.work

import android.content.Context
import androidx.room.withTransaction
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.EventEnvelope
import com.lifeassistant.collector.core.OutboxBatcher
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.db.CollectorDatabase
import com.lifeassistant.collector.data.db.OutboxEntity
import com.lifeassistant.collector.data.db.PhotoQueueEntity
import com.lifeassistant.collector.data.db.UploadLogEntity
import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.net.ApiResult
import com.lifeassistant.collector.net.EventsRequest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID

/**
 * 上传执行器：全局 Mutex 串行化，防并发读写 outbox / photo_queue。
 * 实现坏信封隔离、413/400 二分定位、Fatal 保护、照片排空与防队头阻塞、本地日志隐私脱敏与事务落盘。
 */
class UploadExecutor(
    private val context: Context,
    private val db: CollectorDatabase,
    private val api: ApiClient,
    private val prefs: PrefsRepository,
    private val ensureHeartbeat: (suspend () -> Unit)? = null
) {

    sealed class Outcome {
        data object Done : Outcome()
        data object Retry : Outcome()
        data object AuthInvalid : Outcome()
    }

    private val mutex = Mutex()

    /** 与上传队列串行互斥执行敏感写操作（如删除今日数据），避免在途上传并发回写。 */
    suspend fun <T> runExclusive(block: suspend () -> T): T = mutex.withLock {
        block()
    }

    suspend fun runOnce(forceHeartbeat: Boolean = false): Outcome = mutex.withLock {
        // 鉴权已失效：停止重试，等待用户修改配置
        if (prefs.authInvalid()) return@withLock Outcome.Done
        when (val eventsOutcome = uploadEvents(forceHeartbeat = forceHeartbeat)) {
            Outcome.Done -> uploadPhotos()
            else -> eventsOutcome
        }
    }

    /** 仅上传手写待办照片（拍照立即通道，不提前发送普通待上传事件）。 */
    suspend fun runPhotosOnly(): Outcome = mutex.withLock {
        if (prefs.authInvalid()) return@withLock Outcome.Done
        uploadPhotos()
    }

    // ---------- 事件上传 ----------

    private suspend fun uploadEvents(forceHeartbeat: Boolean = false): Outcome {
        val dao = db.outboxDao()
        var heartbeatChecked = false
        var loops = 0
        while (loops < MAX_EVENT_LOOPS) {
            loops++
            var pending = dao.peek(PEEK_LIMIT)
            // 铁律：每次事件上传批次（或手动强制同步）至少包含 1 条设备心跳，方便核对在线状态与电量
            if (!heartbeatChecked && ensureHeartbeat != null) {
                heartbeatChecked = true
                val needsHeartbeat = (forceHeartbeat && pending.none { it.type == "device.heartbeat" }) ||
                    (pending.isNotEmpty() && pending.none { it.type == "device.heartbeat" })
                if (needsHeartbeat) {
                    runCatching { ensureHeartbeat?.invoke() }
                    pending = dao.peek(PEEK_LIMIT)
                }
            }
            if (pending.isEmpty()) return Outcome.Done

            // 毒丸保护：单条超 256KB 或重试 ≥ 20 次，直接隔离
            val poison = pending.filter {
                it.byteSize > MAX_EVENT_BYTES || it.attempts >= MAX_EVENT_ATTEMPTS
            }
            if (poison.isNotEmpty()) {
                poison.forEach { dropPoison(it, "事件超限或重试过多，已隔离") }
                continue
            }

            val batches = OutboxBatcher.batch(
                pending.map { OutboxBatcher.Item(it.eventId, it.byteSize) }
            )
            if (batches.isEmpty()) return Outcome.Done

            var currentBatch = batches.first()
            val byId = pending.associateBy { it.eventId }

            while (true) {
                val entities = currentBatch.mapNotNull { byId[it.eventId] }
                val validPairs = mutableListOf<Pair<OutboxEntity, EventEnvelope>>()
                val brokenEntities = mutableListOf<OutboxEntity>()
                for (entity in entities) {
                    val parsed = parseEnvelope(entity)
                    if (parsed != null) {
                        validPairs.add(entity to parsed)
                    } else {
                        brokenEntities.add(entity)
                    }
                }
                // 先行隔离同批中损坏的信封，绝不混入正常记录被静默标成功
                if (brokenEntities.isNotEmpty()) {
                    brokenEntities.forEach { dropPoison(it, "事件信封解析失败") }
                }
                if (validPairs.isEmpty()) break

                val validEntities = validPairs.map { it.first }
                val envelopes = validPairs.map { it.second }

                val request = EventsRequest(
                    batch_id = UUID.randomUUID().toString(),
                    sent_at = TimeUtils.nowIso(),
                    events = envelopes
                )

                when (val result = api.uploadEvents(request)) {
                    is ApiResult.Success -> {
                        val ids = validEntities.map { it.eventId }
                        val rejectedIds = result.value.rejected.map { it.event_id }.toSet()
                        val hasAccepted = result.value.accepted > 0 || result.value.duplicated > 0
                        withContext(NonCancellable) {
                            db.withTransaction {
                                dao.deleteByIds(ids)
                                validEntities
                                    .filter { it.eventId !in rejectedIds }
                                    .forEach { logUpload(it) }
                                result.value.rejected.forEach { rejected ->
                                    val srcEntity = byId[rejected.event_id]
                                    db.uploadLogDao().insert(
                                        errorLog(
                                            rejected.event_id,
                                            "服务器拒绝：${rejected.reason}",
                                            localDate = srcEntity?.localDate ?: TimeUtils.todayString()
                                        )
                                    )
                                }
                            }
                            if (hasAccepted) {
                                prefs.setLastUploadOk(System.currentTimeMillis())
                            }
                        }
                        break // 处理下一批
                    }

                    is ApiResult.TooLarge -> {
                        if (validEntities.size <= 1) {
                            validEntities.forEach { dropPoison(it, "单条事件仍超限（413）") }
                            break
                        }
                        val half = (validEntities.size / 2).coerceAtLeast(1)
                        currentBatch = validEntities.take(half).map { OutboxBatcher.Item(it.eventId, it.byteSize) }
                    }

                    is ApiResult.AuthInvalid -> {
                        prefs.setAuthInvalid(true)
                        return Outcome.AuthInvalid
                    }

                    is ApiResult.BadRequest -> {
                        // 多条合并触发 400/422 时先二分折半定位坏事件，严禁连坐销毁同批正常数据
                        if (validEntities.size > 1) {
                            val half = (validEntities.size / 2).coerceAtLeast(1)
                            currentBatch = validEntities.take(half).map { OutboxBatcher.Item(it.eventId, it.byteSize) }
                            continue
                        }
                        val single = validEntities.single()
                        dao.bumpAttempts(listOf(single.eventId))
                        if (single.attempts + 1 >= MAX_BAD_REQUEST_ATTEMPTS) {
                            dropPoison(single, "单条格式错误重试 ${single.attempts + 1} 次后丢弃")
                            break
                        }
                        return Outcome.Retry
                    }

                    is ApiResult.Fatal -> {
                        // 404/405 属服务端路由或配置故障，保留客户端待上传队列不销毁数据
                        db.uploadLogDao().insert(errorLog(validEntities.first().eventId, result.message))
                        return Outcome.Done
                    }

                    is ApiResult.Retryable -> {
                        dao.bumpAttempts(validEntities.map { it.eventId })
                        return Outcome.Retry
                    }

                    ApiResult.NotConfigured, ApiResult.NotModified -> return Outcome.Done
                }
            }
        }
        return Outcome.Done
    }

    private fun parseEnvelope(entity: OutboxEntity): EventEnvelope? = runCatching {
        AppJson.decodeFromString(EventEnvelope.serializer(), entity.payloadJson)
    }.getOrNull()

    private suspend fun dropPoison(entity: OutboxEntity, reason: String) {
        withContext(NonCancellable) {
            db.withTransaction {
                db.outboxDao().deleteByIds(listOf(entity.eventId))
                db.uploadLogDao().insert(errorLog(entity.eventId, reason, localDate = entity.localDate))
            }
        }
    }

    private suspend fun logUpload(entity: OutboxEntity) {
        db.uploadLogDao().insert(
            UploadLogEntity(
                eventId = entity.eventId,
                type = entity.type,
                summary = summaryFor(entity).take(60),
                detailJson = sanitizeDetailJsonForLog(entity.type, entity.payloadJson),
                localDate = entity.localDate,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    /** 写入本地上传日志前剥离敏感原始位置坐标、Wi-Fi SSID 与蓝牙设备名，兑现隐私不留痕承诺。 */
    private fun sanitizeDetailJsonForLog(type: String, rawJson: String): String {
        if (type !in SENSITIVE_LOG_TYPES) return rawJson
        return runCatching {
            val root = AppJson.parseToJsonElement(rawJson).jsonObject
            val payload = root["payload"]?.jsonObject ?: return rawJson
            val redactedPayload = buildJsonObject {
                for ((k, v) in payload) {
                    when (k) {
                        "lat", "lng" -> put(k, JsonPrimitive("[REDACTED]"))
                        "ssid", "name", "bt_name" -> put(k, JsonPrimitive("[隐私已脱敏]"))
                        else -> put(k, v)
                    }
                }
            }
            val redactedRoot = buildJsonObject {
                for ((k, v) in root) {
                    if (k == "payload") put(k, redactedPayload) else put(k, v)
                }
            }
            AppJson.encodeToString(JsonObject.serializer(), redactedRoot)
        }.getOrDefault(rawJson)
    }

    /** 用户可读摘要：仅「动作 + 对象」，严禁包含正文、坐标、SSID 等原始隐私。 */
    private fun summaryFor(entity: OutboxEntity): String = when (entity.type) {
        "notify.raw" -> {
            val app = runCatching {
                AppJson.parseToJsonElement(entity.payloadJson)
                    .jsonObject["payload"]?.jsonObject?.get("app")?.jsonPrimitive?.content
            }.getOrNull()
            if (app.isNullOrBlank()) "上传白名单通知" else "上传白名单通知：$app"
        }

        "calendar.snapshot" -> {
            val count = runCatching {
                AppJson.parseToJsonElement(entity.payloadJson)
                    .jsonObject["payload"]?.jsonObject?.get("events")?.jsonArray?.size
            }.getOrNull()
            if (count == null) "上传日历快照" else "上传日历快照：$count 项"
        }

        "device.heartbeat" -> "上传设备心跳"
        "device.battery" -> "上传电量变化"
        "device.power" -> "上传充放电状态"
        "device.screen" -> "上传亮锁屏记录"
        "device.first_unlock" -> "上传首次解锁"
        "alarm.next" -> "上传闹钟信息"
        "net.wifi" -> "上传 Wi-Fi 变化"
        "bt.device" -> "上传蓝牙连接"
        "geo.point" -> "上传定位点"
        "geo.parked" -> "上传停车位置"
        "health.steps" -> "上传步数"
        "usage.daily" -> "上传使用时长"
        "app.paused" -> "上传暂停状态"
        else -> "上传事件"
    }

    // ---------- 照片上传 ----------

    private suspend fun uploadPhotos(): Outcome {
        val dao = db.photoQueueDao()
        var batches = 0
        while (batches < MAX_PHOTO_BATCHES) {
            batches++
            val pending = dao.pending(PHOTO_BATCH_LIMIT)
            if (pending.isEmpty()) return Outcome.Done

            var madeProgress = false
            for (photo in pending) {
                if (photo.attempts >= MAX_PHOTO_ATTEMPTS) {
                    dao.markFailed(photo.photoId, System.currentTimeMillis())
                    db.uploadLogDao().insert(errorLog(photo.photoId, "照片上传失败（重试超限）", localDate = photo.localDate))
                    madeProgress = true
                    continue
                }

                val file = File(photo.filePath)
                if (!file.exists()) {
                    dao.markFailed(photo.photoId, System.currentTimeMillis())
                    db.uploadLogDao().insert(errorLog(photo.photoId, "照片文件丢失", localDate = photo.localDate))
                    madeProgress = true
                    continue
                }

                when (val result = api.uploadPhoto(photo.photoId, photo.takenAt, photo.note, file)) {
                    is ApiResult.Success -> {
                        val now = System.currentTimeMillis()
                        val serverStatus = result.value.status.ifBlank { PhotoQueueEntity.STATUS_UPLOADED }
                        val sizeKb = ((file.length() + 1023L) / 1024L).toInt()
                        val photoDetailJson = AppJson.encodeToString(
                            JsonObject.serializer(),
                            buildJsonObject {
                                put("photo_id", JsonPrimitive(photo.photoId))
                                put("taken_at", JsonPrimitive(photo.takenAt))
                                put("note", JsonPrimitive(photo.note))
                                put("size_kb", JsonPrimitive(sizeKb))
                            }
                        )
                        withContext(NonCancellable) {
                            db.withTransaction {
                                dao.updateStatus(photo.photoId, serverStatus, photo.itemsCount, now)
                                db.uploadLogDao().insert(
                                    UploadLogEntity(
                                        eventId = photo.photoId,
                                        type = "todo.photo",
                                        summary = if (photo.note.isNotBlank()) "上传手写待办：${photo.note}".take(60) else "上传手写待办照片",
                                        detailJson = photoDetailJson,
                                        localDate = photo.localDate,
                                        createdAt = now
                                    )
                                )
                            }
                            prefs.setLastUploadOk(now)
                        }
                        madeProgress = true
                    }

                    is ApiResult.AuthInvalid -> {
                        prefs.setAuthInvalid(true)
                        return Outcome.AuthInvalid
                    }

                    ApiResult.NotConfigured, ApiResult.NotModified -> {
                        // 未配置凭证时直接结束，绝不虚增 attempts 或误标 failed
                        return Outcome.Done
                    }

                    is ApiResult.Fatal -> {
                        db.uploadLogDao().insert(errorLog(photo.photoId, result.message, localDate = photo.localDate))
                        return Outcome.Done
                    }

                    is ApiResult.Retryable -> {
                        val now = System.currentTimeMillis()
                        dao.bumpAttempts(photo.photoId, now)
                        if (photo.attempts + 1 >= MAX_PHOTO_ATTEMPTS) {
                            // 达重试上限即隔离标 failed 并继续处理后续正常照片，杜绝永久队头阻塞
                            dao.markFailed(photo.photoId, now)
                            db.uploadLogDao().insert(errorLog(photo.photoId, "照片重试超限：${result.message}", localDate = photo.localDate))
                            madeProgress = true
                            continue
                        }
                        return Outcome.Retry
                    }

                    is ApiResult.TooLarge, is ApiResult.BadRequest -> {
                        val now = System.currentTimeMillis()
                        dao.bumpAttempts(photo.photoId, now)
                        if (photo.attempts + 1 >= MAX_PHOTO_BAD_REQUEST_ATTEMPTS) {
                            dao.markFailed(photo.photoId, now)
                            db.uploadLogDao().insert(errorLog(photo.photoId, "照片参数异常或过大，已停止重试", localDate = photo.localDate))
                            madeProgress = true
                            continue
                        }
                        return Outcome.Retry
                    }
                }
            }
            if (!madeProgress) return Outcome.Done
        }
        return Outcome.Done
    }

    private fun errorLog(
        eventId: String,
        summary: String,
        localDate: String = TimeUtils.todayString()
    ): UploadLogEntity = UploadLogEntity(
        eventId = eventId,
        type = "error",
        summary = summary.take(60),
        localDate = localDate,
        createdAt = System.currentTimeMillis()
    )

    private companion object {
        const val PEEK_LIMIT = 200
        const val MAX_EVENT_LOOPS = 30
        const val MAX_EVENT_BYTES = 256 * 1024
        const val MAX_EVENT_ATTEMPTS = 20
        const val MAX_BAD_REQUEST_ATTEMPTS = 3
        const val MAX_PHOTO_ATTEMPTS = 20
        const val MAX_PHOTO_BAD_REQUEST_ATTEMPTS = 2
        const val PHOTO_BATCH_LIMIT = 10
        const val MAX_PHOTO_BATCHES = 10
        val SENSITIVE_LOG_TYPES = setOf("geo.point", "geo.parked", "net.wifi", "bt.device")
    }
}
