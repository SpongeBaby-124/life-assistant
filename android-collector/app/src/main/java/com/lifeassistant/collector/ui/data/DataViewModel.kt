package com.lifeassistant.collector.ui.data

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.EventFormatter
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.work.UploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File

data class DataCenterUiState(
    val pendingItems: List<EventDetailUi> = emptyList(),
    val totalPendingCount: Int = 0,
    val uploadedItems: List<EventDetailUi> = emptyList(),
    val uploadedFilter: String = "all",
    val intervalMin: Int = SyncClock.DEFAULT_INTERVAL_MIN,
    val nextSyncHm: String = "--:--",
    val uploadingNow: Boolean = false,
    val message: String? = null
)

class DataViewModel(private val container: AppContainer) : ViewModel() {

    private val uploadedFilter = MutableStateFlow("all")
    private val uploadingNow = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    /** 每分钟推进一次当前时间戳，确保 24 小时展示窗口和下次同步时间实时准确。 */
    private val tickerMs = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(60_000L)
        }
    }

    private val pendingFlow = combine(
        container.db.outboxDao().allFlow(200),
        container.db.photoQueueDao().pendingFlow(50)
    ) { outboxList, pendingPhotos ->
        val photoItems = pendingPhotos.map { p ->
            val sizeKb = runCatching { ((File(p.filePath).length() + 1023L) / 1024L).toInt() }.getOrDefault(0)
            val json = AppJson.encodeToString(
                JsonObject.serializer(),
                buildJsonObject {
                    put("photo_id", JsonPrimitive(p.photoId))
                    put("taken_at", JsonPrimitive(p.takenAt))
                    put("note", JsonPrimitive(p.note))
                    put("size_kb", JsonPrimitive(sizeKb))
                }
            )
            EventDetailUi(
                id = p.photoId,
                type = "todo.photo",
                title = "手写待办照片",
                summary = if (p.note.isNotBlank()) "备注：${p.note}" else "待上传手写清单照片（已去除 GPS）",
                timeMs = p.createdAt,
                rawJson = json,
                isPending = true,
                isPhoto = true,
                attempts = p.attempts
            )
        }
        val eventItems = outboxList.map { e ->
            EventDetailUi(
                id = e.eventId,
                type = e.type,
                title = EventFormatter.titleOf(e.type),
                summary = EventFormatter.previewOf(e.type, e.payloadJson),
                timeMs = e.tsEpochMs,
                rawJson = e.payloadJson,
                isPending = true,
                isPhoto = false,
                attempts = e.attempts
            )
        }
        (photoItems + eventItems).sortedByDescending { it.timeMs }
    }.flowOn(Dispatchers.IO)

    private val totalPendingCountFlow = combine(
        container.db.outboxDao().countFlow(),
        container.db.photoQueueDao().pendingCountFlow()
    ) { outbox, photos -> outbox + photos }

    private val uploaded24hFlow = combine(
        container.db.uploadLogDao().recentFlow(300),
        uploadedFilter,
        tickerMs
    ) { logs, filter, nowMs ->
        val cutoff = nowMs - ONE_DAY_MS
        val in24h = logs.filter { it.createdAt >= cutoff }
        val filtered = when (filter) {
            "notify" -> in24h.filter { it.type == "notify.raw" }
            "photo" -> in24h.filter { it.type == "todo.photo" }
            "error" -> in24h.filter { it.type == "error" }
            else -> in24h
        }
        filtered.map { log ->
            EventDetailUi(
                id = "${log.id}_${log.eventId}",
                type = log.type,
                title = EventFormatter.titleOf(log.type),
                summary = if (log.detailJson.isNotBlank()) {
                    EventFormatter.previewOf(log.type, log.detailJson)
                } else {
                    log.summary
                },
                timeMs = log.createdAt,
                rawJson = log.detailJson,
                isPending = false,
                isPhoto = log.type == "todo.photo"
            )
        }
    }.flowOn(Dispatchers.Default)

    private val metaFlow = combine(
        container.prefs.uploadIntervalMinFlow,
        tickerMs,
        uploadingNow,
        message
    ) { interval, now, busy, msg ->
        Meta(
            interval = interval,
            nextHm = SyncClock.formatSlotHm(SyncClock.nextAlignedSlotMs(now, interval)),
            busy = busy,
            msg = msg
        )
    }

    private data class Meta(val interval: Int, val nextHm: String, val busy: Boolean, val msg: String?)

    val state: StateFlow<DataCenterUiState> = combine(
        pendingFlow,
        totalPendingCountFlow,
        uploaded24hFlow,
        uploadedFilter,
        metaFlow
    ) { pending, totalPending, uploaded, filter, meta ->
        DataCenterUiState(
            pendingItems = pending,
            totalPendingCount = totalPending,
            uploadedItems = uploaded,
            uploadedFilter = filter,
            intervalMin = meta.interval,
            nextSyncHm = meta.nextHm,
            uploadingNow = meta.busy,
            message = meta.msg
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DataCenterUiState())

    fun setUploadedFilter(filter: String) {
        uploadedFilter.value = filter
    }

    /** 删除单条待上传记录，使其永远不会被发往服务器（按主键精准定位照片文件，防残留孤儿）。 */
    fun deletePending(item: EventDetailUi) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (item.isPhoto) {
                    val photo = container.db.photoQueueDao().byId(item.id)
                    photo?.let { runCatching { File(it.filePath).delete() } }
                    container.db.photoQueueDao().deleteById(item.id)
                } else {
                    container.db.outboxDao().deleteById(item.id)
                }
            }
            message.value = "已删除「${item.title}」，不会上传"
        }
    }

    /** 用户手动触发立即上传当前队列（自动附带最新设备心跳，防并发重入）。 */
    fun uploadNow() {
        if (uploadingNow.value) return
        uploadingNow.value = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { container.deviceStateCollector.flushScreenBuffer() }
                    runCatching { container.heartbeatEmitter.emit() }
                }
                UploadScheduler.scheduleAllNow(container.context, delaySeconds = 0)
                message.value = "已开始同步待上传数据（含心跳）"
            } finally {
                delay(800)
                uploadingNow.value = false
            }
        }
    }

    fun clearMessage() {
        message.value = null
    }

    companion object {
        private const val ONE_DAY_MS = 24L * 60 * 60 * 1000

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { DataViewModel(container) }
        }
    }
}
