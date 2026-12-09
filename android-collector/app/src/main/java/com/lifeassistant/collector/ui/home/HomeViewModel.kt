package com.lifeassistant.collector.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lifeassistant.collector.collect.HyperOsAssistantAccessibilityService
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.AppPausedPayload
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.net.ApiResult
import com.lifeassistant.collector.work.HeartbeatScheduler
import com.lifeassistant.collector.work.UploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

enum class PauseOption { ONE_HOUR, TONIGHT, MANUAL }

data class PhotoUi(
    val photoId: String,
    val takenAtMs: Long,
    val note: String,
    val status: String,
    val itemsCount: Int
)

data class HomeUiState(
    val configured: Boolean = false,
    val deviceId: String = "",
    val authInvalid: Boolean = false,
    val pausedUntil: Long = 0L,
    val nowMs: Long = System.currentTimeMillis(),
    val lastUploadOk: Long = 0L,
    val outboxPending: Int = 0,
    val photoPending: Int = 0,
    val uploadIntervalMin: Int = SyncClock.DEFAULT_INTERVAL_MIN,
    val nextSyncHm: String = "--:--",
    val photos: List<PhotoUi> = emptyList(),
    val moduleStatuses: Map<String, ModuleStatus> = emptyMap(),
    val sharedMode: Boolean = false,
    val assistantName: String = "生活助手",
    val isPublicCleartext: Boolean = false,
    val refreshing: Boolean = false,
    val waitingForAssistant: Boolean = false,
    val message: String? = null
) {
    fun isPaused(currentMs: Long = nowMs): Boolean =
        pausedUntil == -1L || (pausedUntil > 0L && currentMs < pausedUntil)
}

class HomeViewModel(private val container: AppContainer) : ViewModel() {

    private val refreshing = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    private val clockTicker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(30_000L)
        }
    }

    private data class PrefsState(
        val pausedUntil: Long,
        val nowMs: Long,
        val lastUploadOk: Long,
        val authInvalid: Boolean,
        val intervalMin: Int,
        val nextSyncHm: String
    )
    private data class CountState(val outbox: Int, val photo: Int)
    private data class StatusState(
        val statuses: Map<String, ModuleStatus>,
        val sharedMode: Boolean,
        val assistantName: String
    )

    private val prefsState = combine(
        container.prefs.pausedUntilFlow,
        container.prefs.lastUploadOkFlow,
        container.prefs.authInvalidFlow,
        container.prefs.uploadIntervalMinFlow,
        clockTicker
    ) { paused, lastOk, authInvalid, interval, now ->
        PrefsState(
            pausedUntil = paused,
            nowMs = now,
            lastUploadOk = lastOk,
            authInvalid = authInvalid,
            intervalMin = interval,
            nextSyncHm = SyncClock.formatSlotHm(SyncClock.nextAlignedSlotMs(now, interval))
        )
    }

    private val countState = combine(
        container.db.outboxDao().countFlow(),
        container.db.photoQueueDao().pendingCountFlow()
    ) { outbox, photo -> CountState(outbox, photo) }

    private val statusState = combine(
        container.collectorManager.statuses,
        container.remoteConfigStore.config
    ) { statuses, config -> StatusState(statuses, config.sharedMode, config.displayAssistantName) }

    private val base = combine(
        container.secureStore.credentials,
        prefsState,
        countState
    ) { credentials, prefs, counts -> Triple(credentials, prefs, counts) }

    private val extras = combine(
        container.db.photoQueueDao().recentFlow(3),
        statusState,
        refreshing,
        HyperOsAssistantAccessibilityService.scanStatus,
        message
    ) { photos, statuses, refreshingNow, assistantScan, messageNow ->
        Extras(photos, statuses, refreshingNow, assistantScan.waitingForAssistant, messageNow)
    }

    private data class Extras(
        val photos: List<com.lifeassistant.collector.data.db.PhotoQueueEntity>,
        val statuses: StatusState,
        val refreshing: Boolean,
        val waitingForAssistant: Boolean,
        val message: String?
    )

    val state: StateFlow<HomeUiState> = combine(base, extras) { (credentials, prefs, counts), extrasNow ->
        HomeUiState(
            configured = credentials != null,
            deviceId = credentials?.device_id.orEmpty(),
            authInvalid = prefs.authInvalid,
            pausedUntil = prefs.pausedUntil,
            nowMs = prefs.nowMs,
            lastUploadOk = prefs.lastUploadOk,
            outboxPending = counts.outbox,
            photoPending = counts.photo,
            uploadIntervalMin = prefs.intervalMin,
            nextSyncHm = prefs.nextSyncHm,
            photos = extrasNow.photos.map {
                PhotoUi(
                    photoId = it.photoId,
                    takenAtMs = TimeUtils.epochMsOf(it.takenAt) ?: it.createdAt,
                    note = it.note,
                    status = it.status,
                    itemsCount = it.itemsCount
                )
            },
            moduleStatuses = extrasNow.statuses.statuses,
            sharedMode = extrasNow.statuses.sharedMode,
            assistantName = extrasNow.statuses.assistantName,
            isPublicCleartext = credentials != null && ApiClient.isPublicCleartextUrl(credentials.url),
            refreshing = extrasNow.refreshing,
            waitingForAssistant = extrasNow.waitingForAssistant,
            message = extrasNow.message
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    /** 更新数据上传间隔并立即重新按北京时间刻度排期。 */
    fun setUploadInterval(minutes: Int) {
        viewModelScope.launch {
            val clean = SyncClock.sanitizeInterval(minutes)
            container.prefs.setUploadIntervalMin(clean)
            HeartbeatScheduler.scheduleAligned(container.context, clean, resetPending = true)
            val nextHm = SyncClock.formatSlotHm(
                SyncClock.nextAlignedSlotMs(System.currentTimeMillis(), clean)
            )
            message.value = "同步周期已设为每 ${SyncClock.intervalLabel(clean)} · 下次 $nextHm"
        }
    }

    /** 手动立即同步当前全部待上传队列（自动附带最新设备心跳）。 */
    fun syncNow() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { container.deviceStateCollector.flushScreenBuffer() }
                runCatching { container.heartbeatEmitter.emit() }
            }
            UploadScheduler.scheduleAllNow(container.context, delaySeconds = 0)
            message.value = "已触发立即同步（含心跳）"
        }
    }

    /**
     * 一键存量扫描 & 读取负一屏：
     * 立即补扫通知栏/超级岛、日历、闹钟与连接状态，并激活澎湃负一屏全量读取。
     */
    fun scanInventoryAndAssistant(onNavigateToAssistant: (String) -> Unit) {
        viewModelScope.launch {
            val res = container.runInventoryScan()
            val parts = buildList {
                if (res.activeNotificationsScanned >= 0) add("通知栏(${res.activeNotificationsScanned})")
                if (res.calendarScanned) add("日历")
                if (res.alarmScanned) add("闹钟")
            }
            val baseTip = if (parts.isNotEmpty()) "已重扫${parts.joinToString("/")}" else "已刷新采集状态"

            when (val ar = res.assistantResult) {
                is HyperOsAssistantAccessibilityService.ManualScanResult.ImmediateScanned -> {
                    val cardTip = if (ar.enqueuedCards > 0) {
                        "负一屏新增 ${ar.enqueuedCards} 条快递/出行"
                    } else {
                        "负一屏已检出 ${ar.foundCards} 条快递/出行"
                    }
                    message.value = "$baseTip · $cardTip"
                }

                HyperOsAssistantAccessibilityService.ManualScanResult.ArmedWaiting -> {
                    onNavigateToAssistant("$baseTip；请右滑到负一屏停留 2 秒自动读取快递与行程")
                }

                HyperOsAssistantAccessibilityService.ManualScanResult.ServiceNotConnected -> {
                    val hint = if (res.assistantEnabled) {
                        "负一屏无障碍服务未响应，请在系统无障碍中关闭重开"
                    } else {
                        "如需读负一屏，请先开启「澎湃负一屏」无障碍"
                    }
                    message.value = "$baseTip · $hint"
                }
            }
        }
    }

    /** 进入首页 / 点击刷新：拉取照片处理状态（防并发重入）。 */
    fun refreshPhotoStatuses() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            try {
                when (val result = container.apiClient.fetchPhotoStatuses(10)) {
                    is ApiResult.Success -> {
                        val now = System.currentTimeMillis()
                        result.value.items.forEach { item ->
                            container.db.photoQueueDao().updateStatus(
                                item.photo_id, item.status, item.items_count, now
                            )
                        }
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        message.value = "鉴权失败，请点右上角设置检查配置"
                    }

                    is ApiResult.Retryable -> message.value = "刷新失败：${result.message}"
                    else -> Unit
                }
            } finally {
                refreshing.value = false
            }
        }
    }

    fun pauseFor(option: PauseOption) {
        viewModelScope.launch {
            val until = when (option) {
                PauseOption.ONE_HOUR -> System.currentTimeMillis() + 60L * 60_000L
                PauseOption.TONIGHT -> LocalDate.now()
                    .atTime(LocalTime.of(23, 59))
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()

                PauseOption.MANUAL -> -1L
            }
            container.prefs.setPausedUntil(until)
            enqueuePausedEvent(paused = true, untilMs = until)
            message.value = "已暂停采集（心跳保持）"
        }
    }

    fun resume() {
        viewModelScope.launch {
            container.prefs.setPausedUntil(0L)
            enqueuePausedEvent(paused = false, untilMs = null)
            message.value = "已恢复采集"
        }
    }

    fun retryPhoto(photoId: String) {
        viewModelScope.launch {
            container.db.photoQueueDao().markRetry(photoId, System.currentTimeMillis())
            UploadScheduler.schedulePhotosOnlyUrgent(container.context, delaySeconds = 1)
            message.value = "已重新加入照片即时上传队列"
        }
    }

    fun showMessage(text: String) {
        message.value = text
    }

    fun clearMessage() {
        message.value = null
    }

    private suspend fun enqueuePausedEvent(paused: Boolean, untilMs: Long?) {
        val payload = AppPausedPayload(
            scope = "all",
            paused = paused,
            until = untilMs?.takeIf { it > 0L }?.let { TimeUtils.iso(it) }
        )
        container.eventQueue.enqueue(
            "app.paused",
            AppJson.encodeToJsonElement(AppPausedPayload.serializer(), payload)
        )
        UploadScheduler.scheduleAllNow(container.context, delaySeconds = 1)
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeViewModel(container) }
        }
    }
}
