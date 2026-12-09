package com.lifeassistant.collector.ui.settings

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.core.ConfigRepository
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.secure.Credentials
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.net.ApiResult
import com.lifeassistant.collector.service.CollectorService
import com.lifeassistant.collector.work.ConfigScheduler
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

data class FormState(
    val url: String = "",
    val deviceId: String = "",
    val token: String = ""
)

data class SettingsUiState(
    val url: String = "",
    val deviceId: String = "",
    val token: String = "",
    val hasSavedToken: Boolean = false,
    val configured: Boolean = false,
    val authInvalid: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    val miHealthEnabled: Boolean = false,
    val assistantName: String = "生活助手",
    val busy: Boolean = false,
    val message: String? = null,
    val configVersion: Int = 0,
    val whitelistCount: Int = 0,
    val uploadIntervalMin: Int = SyncClock.DEFAULT_INTERVAL_MIN,
    val nextSyncHm: String = "--:--"
)

class SettingsViewModel(private val container: AppContainer) : ViewModel() {

    private val form = MutableStateFlow(FormState())
    private val busy = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)
    private val actionMutex = Mutex()

    private val clockTicker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(60_000L)
        }
    }

    private val baseMeta = combine(
        container.remoteConfigStore.config,
        container.prefs.authInvalidFlow,
        container.secureStore.credentials,
        container.prefs.uploadIntervalMinFlow,
        container.prefs.allowInsecureHttpFlow
    ) { config, authInvalid, credentials, intervalMin, allowHttp ->
        BaseMeta(
            version = config.version,
            whitelistCount = config.whitelistCount(),
            miHealthEnabled = config.miHealthEnabled,
            assistantName = config.displayAssistantName,
            authInvalid = authInvalid,
            configured = credentials != null,
            hasSavedToken = !credentials?.token.isNullOrBlank(),
            intervalMin = intervalMin,
            allowInsecureHttp = allowHttp
        )
    }

    private val configState = combine(baseMeta, clockTicker) { base, nowMs ->
        ConfigMeta(
            version = base.version,
            whitelistCount = base.whitelistCount,
            miHealthEnabled = base.miHealthEnabled,
            assistantName = base.assistantName,
            authInvalid = base.authInvalid,
            configured = base.configured,
            hasSavedToken = base.hasSavedToken,
            intervalMin = base.intervalMin,
            allowInsecureHttp = base.allowInsecureHttp,
            nextSyncHm = SyncClock.formatSlotHm(SyncClock.nextAlignedSlotMs(nowMs, base.intervalMin))
        )
    }

    private data class BaseMeta(
        val version: Int,
        val whitelistCount: Int,
        val miHealthEnabled: Boolean,
        val assistantName: String,
        val authInvalid: Boolean,
        val configured: Boolean,
        val hasSavedToken: Boolean,
        val intervalMin: Int,
        val allowInsecureHttp: Boolean
    )

    private data class ConfigMeta(
        val version: Int,
        val whitelistCount: Int,
        val miHealthEnabled: Boolean,
        val assistantName: String,
        val authInvalid: Boolean,
        val configured: Boolean,
        val hasSavedToken: Boolean,
        val intervalMin: Int,
        val allowInsecureHttp: Boolean,
        val nextSyncHm: String
    )

    val state: StateFlow<SettingsUiState> = combine(
        form,
        busy,
        message,
        configState
    ) { currentForm, busyNow, messageNow, meta ->
        SettingsUiState(
            url = currentForm.url,
            deviceId = currentForm.deviceId,
            token = currentForm.token,
            hasSavedToken = meta.hasSavedToken,
            configured = meta.configured,
            authInvalid = meta.authInvalid,
            allowInsecureHttp = meta.allowInsecureHttp,
            miHealthEnabled = meta.miHealthEnabled,
            assistantName = meta.assistantName,
            busy = busyNow,
            message = messageNow,
            configVersion = meta.version,
            whitelistCount = meta.whitelistCount,
            uploadIntervalMin = meta.intervalMin,
            nextSyncHm = meta.nextSyncHm
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    init {
        viewModelScope.launch {
            container.secureStore.ensureLoaded()
            container.secureStore.credentials.value?.let { credentials ->
                // 不向 UI 状态回填明文 Token，仅预填服务器地址和设备 ID，留空 Token 时沿用已加密凭据
                form.value = FormState(
                    url = credentials.url,
                    deviceId = credentials.device_id,
                    token = ""
                )
            }
        }
    }

    fun onUrlChange(value: String) {
        form.value = form.value.copy(url = value)
    }

    fun onDeviceIdChange(value: String) {
        form.value = form.value.copy(deviceId = value)
    }

    fun onTokenChange(value: String) {
        form.value = form.value.copy(token = value)
    }

    fun setAllowInsecureHttp(enabled: Boolean) {
        viewModelScope.launch {
            container.prefs.setAllowInsecureHttp(enabled)
        }
    }

    /** 检查当前待保存表单是否属于公网明文 HTTP（需由 UI 弹出二次风险确认）。 */
    fun needsPublicHttpWarning(): Boolean =
        ApiClient.isPublicCleartextUrl(form.value.url)

    fun setUploadInterval(minutes: Int) {
        viewModelScope.launch {
            val clean = SyncClock.sanitizeInterval(minutes)
            container.prefs.setUploadIntervalMin(clean)
            if (container.secureStore.credentials.value != null) {
                HeartbeatScheduler.scheduleAligned(container.context, clean, resetPending = true)
            }
            val nextHm = SyncClock.formatSlotHm(
                SyncClock.nextAlignedSlotMs(System.currentTimeMillis(), clean)
            )
            message.value = "同步间隔已改为每 ${SyncClock.intervalLabel(clean)} · 下次 $nextHm"
        }
    }

    fun save(onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) return@launch
            busy.value = true
            try {
                container.secureStore.ensureLoaded()
                val current = form.value
                val url = current.url.trim()
                val deviceId = current.deviceId.trim()
                val existingToken = container.secureStore.credentials.value?.token.orEmpty()
                val effectiveToken = current.token.trim().ifBlank { existingToken }

                val allowHttp = container.prefs.allowInsecureHttp()
                val urlError = ApiClient.validateServerUrl(url, allowInsecureHttp = allowHttp)
                val error = when {
                    urlError != null -> urlError
                    deviceId.isBlank() -> "设备 ID 不能为空"
                    !ApiClient.isSafeHeaderValue(deviceId) -> "设备 ID 仅支持可见英文数字与符号，不能含空格或换行"
                    effectiveToken.isBlank() -> "Token 不能为空"
                    !ApiClient.isSafeHeaderValue(effectiveToken) -> "Token 包含非法空白、换行或非 ASCII 字符"
                    else -> null
                }
                if (error != null) {
                    message.value = error
                    return@launch
                }

                val saved = runCatching {
                    container.secureStore.save(
                        Credentials(
                            url = url,
                            device_id = deviceId,
                            token = effectiveToken
                        )
                    )
                }
                if (saved.isFailure) {
                    message.value = "保存加密凭据失败，请稍后重试或重启应用"
                    return@launch
                }

                // 切换/更新服务器凭据后清空旧租户远程配置缓存与 ETag，确保立即拉取新租户规则
                container.prefs.setAuthInvalid(false)
                container.prefs.clearRemoteConfigCache()
                container.remoteConfigStore.reset()
                form.value = form.value.copy(url = url, deviceId = deviceId, token = "")

                runCatching { CollectorService.start(container.context) }
                val interval = container.prefs.uploadIntervalMin()
                HeartbeatScheduler.scheduleAligned(container.context, interval, resetPending = true)
                ConfigScheduler.schedulePeriodic(container.context)

                when (val fetchResult = container.configRepository.fetch(force = true)) {
                    ConfigRepository.FetchResult.Applied,
                    ConfigRepository.FetchResult.Unchanged -> {
                        UploadScheduler.scheduleAllNow(container.context, delaySeconds = 1)
                        message.value = "服务器配置已保存并连接"
                        onSaved()
                    }

                    is ConfigRepository.FetchResult.Failed -> {
                        message.value = "配置已保存，但首次连接失败：${fetchResult.message}"
                    }

                    else -> {
                        UploadScheduler.scheduleAllNow(container.context, delaySeconds = 1)
                        message.value = "服务器配置已保存"
                        onSaved()
                    }
                }
            } finally {
                busy.value = false
                actionMutex.unlock()
            }
        }
    }

    /**
     * 剪贴板一键导入：
     * 1. 支持服务端导出的配置 JSON：{"url":"https://...","device_id":"my-phone","token":"dt_..."}；
     * 2. 支持服务端生成的一次性阅后即焚配对链接：https://.../v1/pair/<code>。
     */
    fun importFromClipboard(
        text: String,
        onNeedPublicHttpConfirm: () -> Unit = {},
        onSaved: () -> Unit = {}
    ) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) {
            message.value = "剪贴板为空，请先复制配置 JSON 或配对链接"
            return
        }
        if ((trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) &&
            trimmed.contains("/v1/pair/")
        ) {
            viewModelScope.launch {
                if (!actionMutex.tryLock()) return@launch
                busy.value = true
                var fetched: FormState? = null
                try {
                    val allowHttp = container.prefs.allowInsecureHttp()
                    when (val res = container.apiClient.fetchPairConfig(trimmed, allowInsecureHttp = allowHttp)) {
                        is ApiResult.Success -> {
                            fetched = FormState(
                                url = res.value.url,
                                deviceId = res.value.device_id,
                                token = res.value.token
                            )
                        }
                        is ApiResult.BadRequest -> message.value = res.message
                        is ApiResult.Retryable -> message.value = "拉取配对信息失败：${res.message}"
                        else -> message.value = "拉取配对信息失败，请重试"
                    }
                } finally {
                    busy.value = false
                    actionMutex.unlock()
                }
                if (fetched != null) {
                    applyImportedForm(fetched, onNeedPublicHttpConfirm, onSaved)
                }
            }
            return
        }

        val parsed = runCatching {
            val obj = AppJson.parseToJsonElement(trimmed) as? JsonObject ?: return@runCatching null
            FormState(
                url = (obj["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                deviceId = (obj["device_id"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                token = (obj["token"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            )
        }.getOrNull()

        if (parsed == null || parsed.url.isBlank() || parsed.deviceId.isBlank() || parsed.token.isBlank()) {
            message.value = "导入失败：请检查剪贴板中的配置 JSON 或一次性配对链接"
            return
        }
        applyImportedForm(parsed, onNeedPublicHttpConfirm, onSaved)
    }

    private fun applyImportedForm(
        imported: FormState,
        onNeedPublicHttpConfirm: () -> Unit,
        onSaved: () -> Unit
    ) {
        form.value = imported
        if (ApiClient.isPublicCleartextUrl(imported.url)) {
            viewModelScope.launch {
                container.prefs.setAllowInsecureHttp(true)
                onNeedPublicHttpConfirm()
            }
            return
        }
        if (imported.url.trim().startsWith("http://", ignoreCase = true)) {
            viewModelScope.launch {
                container.prefs.setAllowInsecureHttp(true)
                save(onSaved)
            }
            return
        }
        save(onSaved)
    }

    fun testConnection() {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) return@launch
            busy.value = true
            try {
                when (val result = container.apiClient.ping()) {
                    is ApiResult.Success -> {
                        if (result.value.ok) {
                            // 连通性恢复时主动清除 authInvalid 标记，解除上传队列锁死状态
                            container.prefs.setAuthInvalid(false)
                            UploadScheduler.scheduleAllNow(container.context, delaySeconds = 1)
                            message.value = "连接正常：设备 ${result.value.device_id} · 模式 ${result.value.mode}"
                        } else {
                            message.value = "连接失败：${result.value.error ?: "未知错误"}"
                        }
                    }

                    ApiResult.NotConfigured -> message.value = "请先保存配置"
                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        message.value = "Token 无效或已吊销"
                    }

                    is ApiResult.BadRequest -> message.value = "连接失败：${result.message}"
                    is ApiResult.Retryable -> message.value = "连接失败：${result.message}"
                    else -> message.value = "连接失败"
                }
            } finally {
                busy.value = false
                actionMutex.unlock()
            }
        }
    }

    fun syncConfig() {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) return@launch
            busy.value = true
            try {
                message.value = when (val result = container.configRepository.fetch(force = true)) {
                    ConfigRepository.FetchResult.Applied -> {
                        container.prefs.setAuthInvalid(false)
                        val config = container.remoteConfigStore.config.value
                        "配置已更新：v${config.version} · 白名单 ${config.whitelistCount()} 个"
                    }

                    ConfigRepository.FetchResult.Unchanged -> {
                        container.prefs.setAuthInvalid(false)
                        "当前已是最新配置"
                    }

                    ConfigRepository.FetchResult.NotConfigured -> "请先保存配置"
                    ConfigRepository.FetchResult.Skipped -> "已跳过"
                    is ConfigRepository.FetchResult.Failed -> "同步失败：${result.message}"
                }
            } finally {
                busy.value = false
                actionMutex.unlock()
            }
        }
    }

    fun clearMessage() {
        message.value = null
    }

    fun deleteToday() {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) return@launch
            busy.value = true
            try {
                val today = TimeUtils.todayString()
                // 与 UploadExecutor 串行互斥，避免在途上传把今日数据回写到云端或日志表
                container.uploadExecutor.runExclusive {
                    when (val result = container.apiClient.deleteData(today)) {
                        is ApiResult.Success -> {
                            withContext(Dispatchers.IO) {
                                val photos = container.db.photoQueueDao().byDate(today)
                                photos.forEach { runCatching { File(it.filePath).delete() } }
                                container.db.photoQueueDao().deleteByDate(today)
                                container.db.outboxDao().deleteByDate(today)
                                container.db.uploadLogDao().deleteByDate(today)
                            }
                            message.value =
                                "已删除今日数据：服务器 ${result.value.deleted_events} 条事件 / ${result.value.deleted_photos} 张照片"
                        }

                        is ApiResult.AuthInvalid -> {
                            container.prefs.setAuthInvalid(true)
                            message.value = "鉴权失败，无法删除"
                        }

                        is ApiResult.BadRequest -> message.value = "删除失败：${result.message}"
                        is ApiResult.Retryable -> message.value = "删除失败：${result.message}"
                        else -> message.value = "删除失败，请稍后重试"
                    }
                }
            } finally {
                busy.value = false
                actionMutex.unlock()
            }
        }
    }

    fun unbind() {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) return@launch
            busy.value = true
            try {
                container.uploadExecutor.runExclusive {
                    withContext(Dispatchers.IO) {
                        // 彻底取消所有精确闹钟与后台 Worker，杜绝解绑后周期性唤醒写入脏数据
                        HeartbeatScheduler.cancelAll(container.context)
                        UploadScheduler.cancelAll(container.context)
                        ConfigScheduler.cancel(container.context)
                        runCatching {
                            container.context.stopService(
                                Intent(container.context, CollectorService::class.java)
                            )
                        }
                        container.secureStore.clear()
                        container.remoteConfigStore.reset()
                        container.db.clearAllTables()
                        container.prefs.clearAll()
                        container.maintenance.clearPhotoFiles()
                        container.appUpdateManager.clearAllCached()
                    }
                }
                form.value = FormState()
                message.value = "已解绑并清空全部本地数据"
            } finally {
                busy.value = false
                actionMutex.unlock()
            }
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { SettingsViewModel(container) }
        }
    }
}
