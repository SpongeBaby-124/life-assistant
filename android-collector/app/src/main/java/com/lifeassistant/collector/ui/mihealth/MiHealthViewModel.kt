package com.lifeassistant.collector.ui.mihealth

import android.content.ContentValues
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lifeassistant.collector.core.AppContainer
import com.lifeassistant.collector.net.ApiResult
import com.lifeassistant.collector.net.MiHealthDailySummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MiHealthUiState(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val bound: Boolean = false,
    val status: String = "unbound", // unbound | bound | expired
    val userIdMasked: String = "",
    val lastSyncAt: String? = null,
    val lastError: String = "",
    val latestDaily: MiHealthDailySummary? = null,
    // 扫码登录会话态
    val qrSessionId: String? = null,
    val qrImageBytes: ByteArray? = null,
    val qrLoginUrl: String = "",
    val qrTips: String = "",
    val qrPolling: Boolean = false,
    val qrStatusHint: String = "",
    // 内置小米官方网页登录弹窗开关
    val showWebLogin: Boolean = false,
    val message: String? = null
)

class MiHealthViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(MiHealthUiState(loading = true))
    val state: StateFlow<MiHealthUiState> = _state.asStateFlow()

    private var pollJob: Job? = null
    private var startQrJob: Job? = null
    private var refreshJob: Job? = null
    private var actionJob: Job? = null
    @Volatile
    private var qrGeneration: Long = 0L

    init {
        refreshStatus()
    }

    fun refreshStatus() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            try {
                when (val res = container.apiClient.fetchMiHealthStatus()) {
                    is ApiResult.Success -> {
                        val v = res.value
                        _state.update {
                            it.copy(
                                loading = false,
                                bound = v.bound,
                                status = v.status,
                                userIdMasked = v.mi_user_id_masked,
                                lastSyncAt = v.last_sync_at,
                                lastError = v.last_error,
                                latestDaily = v.latest_daily
                            )
                        }
                    }

                    ApiResult.NotConfigured -> _state.update {
                        it.copy(loading = false, message = "请先在设置中配置并连接云端")
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update {
                            it.copy(loading = false, message = "设备鉴权失败，请检查服务器配置")
                        }
                    }

                    is ApiResult.BadRequest -> _state.update {
                        it.copy(loading = false, message = res.message)
                    }

                    is ApiResult.Retryable -> _state.update {
                        it.copy(loading = false, message = "获取状态失败：${res.message}")
                    }

                    else -> _state.update { it.copy(loading = false, message = "获取小米健康状态失败") }
                }
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    /** 向云端申请小米官方扫码登录二维码，并自动每 3 秒轮询授权状态（带超时与失败上限）。 */
    fun startQrLogin() {
        stopPolling()
        val generation = ++qrGeneration
        startQrJob = viewModelScope.launch {
            _state.update { it.copy(busy = true, qrStatusHint = "正在向小米官方申请登录二维码…") }
            try {
                when (val res = container.apiClient.startMiHealthQr()) {
                    is ApiResult.Success -> {
                        if (generation != qrGeneration) return@launch
                        val v = res.value
                        val bytes = withContext(Dispatchers.Default) {
                            decodeValidatedQrBytes(v.qr_image_base64)
                        }
                        if (generation != qrGeneration) return@launch
                        if (!v.ok || bytes == null || v.session_id.isBlank()) {
                            _state.update {
                                it.copy(
                                    busy = false,
                                    qrStatusHint = "",
                                    message = "生成二维码失败，请稍后重试"
                                )
                            }
                            return@launch
                        }
                        _state.update {
                            it.copy(
                                busy = false,
                                qrSessionId = v.session_id,
                                qrImageBytes = bytes,
                                qrLoginUrl = v.login_url,
                                qrTips = v.qr_tips,
                                qrPolling = true,
                                qrStatusHint = "等待扫码确认中（每 3 秒自动检测）…"
                            )
                        }
                        beginPolling(v.session_id, v.expires_in, generation)
                    }

                    ApiResult.NotConfigured -> _state.update {
                        it.copy(busy = false, qrStatusHint = "", message = "请先配置云端连接")
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update {
                            it.copy(busy = false, qrStatusHint = "", message = "设备鉴权失败，请检查设置中的服务器配置")
                        }
                    }

                    is ApiResult.BadRequest -> _state.update {
                        it.copy(busy = false, qrStatusHint = "", message = "申请二维码失败：${res.message}")
                    }

                    is ApiResult.Retryable -> _state.update {
                        it.copy(busy = false, qrStatusHint = "", message = "申请二维码失败：${res.message}")
                    }

                    else -> _state.update {
                        it.copy(busy = false, qrStatusHint = "", message = "申请二维码失败，请重试")
                    }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun beginPolling(sessionId: String, expiresInSec: Int, generation: Long) {
        pollJob?.cancel()
        val ttlSec = expiresInSec.coerceIn(MIN_QR_TTL_SEC, MAX_QR_TTL_SEC)
        val deadlineMs = System.currentTimeMillis() + ttlSec * 1000L
        pollJob = viewModelScope.launch {
            var consecutiveFailures = 0
            while (isActive && generation == qrGeneration) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    _state.update {
                        it.copy(
                            qrPolling = false,
                            qrStatusHint = "二维码已超时，请点击刷新重新生成"
                        )
                    }
                    break
                }
                delay(POLL_INTERVAL_MS)
                if (!isActive || generation != qrGeneration) break
                when (val res = container.apiClient.pollMiHealthQr(sessionId)) {
                    is ApiResult.Success -> {
                        consecutiveFailures = 0
                        val v = res.value
                        when (v.status) {
                            "success" -> {
                                _state.update {
                                    it.copy(
                                        qrPolling = false,
                                        qrSessionId = null,
                                        qrImageBytes = null,
                                        qrLoginUrl = "",
                                        qrStatusHint = "",
                                        message = "绑定成功（账号 ${v.mi_user_id_masked}），已同步 ${v.synced_days} 天手环数据"
                                    )
                                }
                                refreshStatus()
                                break
                            }

                            "expired" -> {
                                _state.update {
                                    it.copy(
                                        qrPolling = false,
                                        qrStatusHint = "二维码已过期，请点击刷新重新生成"
                                    )
                                }
                                break
                            }

                            "error" -> {
                                _state.update {
                                    it.copy(
                                        qrPolling = false,
                                        qrStatusHint = v.message.ifBlank { "扫码授权失败，请重试" }
                                    )
                                }
                                break
                            }

                            else -> {
                                _state.update {
                                    it.copy(qrStatusHint = v.message.ifBlank { "等待扫码确认…" })
                                }
                            }
                        }
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update {
                            it.copy(qrPolling = false, message = "设备鉴权失败，停止轮询")
                        }
                        break
                    }

                    ApiResult.NotConfigured,
                    is ApiResult.BadRequest,
                    is ApiResult.Fatal,
                    is ApiResult.TooLarge -> {
                        val hint = when (res) {
                            ApiResult.NotConfigured -> "尚未配置云端连接，停止轮询"
                            is ApiResult.BadRequest -> "扫码会话无效：${res.message}"
                            is ApiResult.Fatal -> "服务端接口异常：${res.message}"
                            is ApiResult.TooLarge -> "请求异常，停止轮询"
                            else -> "轮询异常，请刷新二维码"
                        }
                        _state.update { it.copy(qrPolling = false, qrStatusHint = hint) }
                        break
                    }

                    is ApiResult.Retryable -> {
                        consecutiveFailures++
                        if (consecutiveFailures >= MAX_CONSECUTIVE_POLL_FAILURES) {
                            _state.update {
                                it.copy(
                                    qrPolling = false,
                                    qrStatusHint = "连续多次连接失败，已停止自动检测，请刷新重试"
                                )
                            }
                            break
                        }
                    }

                    ApiResult.NotModified -> Unit
                }
            }
        }
    }

    /** 停止轮询并递增代次令牌，彻底防止在途申请二维码回调反向复活轮询。 */
    fun stopPolling() {
        qrGeneration++
        startQrJob?.cancel()
        startQrJob = null
        pollJob?.cancel()
        pollJob = null
        _state.update { it.copy(qrPolling = false, busy = false) }
    }

    /** 将官方二维码 PNG 保存至系统相册 Pictures/LifeAssistant，写盘失败自动删除空占位记录。 */
    fun saveQrToGallery() {
        val bytes = _state.value.qrImageBytes ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val resolver = container.context.contentResolver
                var insertedUri: android.net.Uri? = null
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "mi_health_qr_${System.currentTimeMillis()}.png")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LifeAssistant")
                    }
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return@withContext false
                    insertedUri = uri
                    val stream = resolver.openOutputStream(uri)
                        ?: throw IllegalStateException("open_output_failed")
                    stream.use { it.write(bytes) }
                    true
                } catch (_: Throwable) {
                    insertedUri?.let { runCatching { resolver.delete(it, null, null) } }
                    false
                }
            }
            _state.update {
                it.copy(
                    message = if (ok) {
                        "二维码已保存到相册，可去「设置 → 小米账号 → 扫一扫 → 相册」直接扫码确认"
                    } else {
                        "保存相册失败，请直接用另一台设备扫码或使用本机官网直登"
                    }
                )
            }
        }
    }

    fun openWebLogin() {
        stopPolling()
        _state.update { it.copy(showWebLogin = true) }
    }

    fun closeWebLogin() {
        _state.update { it.copy(showWebLogin = false) }
    }

    /** 提交本机内置小米官方网页登录提取的 userId + passToken 到私有云端。 */
    fun submitWebViewCookies(userId: String, passToken: String) {
        if (actionJob?.isActive == true || _state.value.busy) return
        stopPolling()
        actionJob = viewModelScope.launch {
            _state.update { it.copy(busy = true, showWebLogin = false) }
            try {
                when (val res = container.apiClient.submitMiHealthCredentials(userId, passToken)) {
                    is ApiResult.Success -> {
                        val v = res.value
                        _state.update {
                            it.copy(
                                busy = false,
                                message = "小米健康绑定成功（${v.mi_user_id_masked}），已同步 ${v.synced_days} 天数据"
                            )
                        }
                        refreshStatus()
                    }

                    is ApiResult.BadRequest -> _state.update {
                        it.copy(busy = false, message = "提交失败：${res.message}")
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update {
                            it.copy(busy = false, message = "设备鉴权失败，请检查设置中的服务器配置")
                        }
                    }

                    is ApiResult.Retryable -> _state.update {
                        it.copy(busy = false, message = "提交失败：${res.message}")
                    }

                    else -> _state.update {
                        it.copy(busy = false, message = "提交授权失败，请重试")
                    }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun syncNow() {
        if (actionJob?.isActive == true || _state.value.busy) return
        actionJob = viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                when (val res = container.apiClient.syncMiHealthNow(days = 3)) {
                    is ApiResult.Success -> {
                        val v = res.value
                        val msg = when {
                            v.ok && v.skipped -> "尚未绑定小米健康账号"
                            v.ok -> "同步成功：已更新最近 ${v.synced_days} 天手环数据"
                            v.expired -> "小米登录态已过期，请重新扫码授权"
                            else -> "同步失败：${v.error ?: "请稍后重试"}"
                        }
                        _state.update { it.copy(busy = false, message = msg) }
                        refreshStatus()
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update { it.copy(busy = false, message = "设备鉴权失败，请检查设置中的服务器配置") }
                    }

                    is ApiResult.BadRequest -> _state.update {
                        it.copy(busy = false, message = "同步失败：${res.message}")
                    }

                    is ApiResult.Retryable -> _state.update {
                        it.copy(busy = false, message = "同步失败：${res.message}")
                    }

                    else -> _state.update { it.copy(busy = false, message = "同步失败，请稍后重试") }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun unbind() {
        if (actionJob?.isActive == true || _state.value.busy) return
        stopPolling()
        actionJob = viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                when (val res = container.apiClient.unbindMiHealth()) {
                    is ApiResult.Success -> {
                        _state.update {
                            it.copy(
                                busy = false,
                                bound = false,
                                status = "unbound",
                                userIdMasked = "",
                                lastError = "",
                                qrSessionId = null,
                                qrImageBytes = null,
                                qrLoginUrl = "",
                                qrStatusHint = "",
                                message = "已解绑并删除云端上的小米账号凭据"
                            )
                        }
                    }

                    is ApiResult.AuthInvalid -> {
                        container.prefs.setAuthInvalid(true)
                        _state.update { it.copy(busy = false, message = "设备鉴权失败，请检查设置中的服务器配置") }
                    }

                    is ApiResult.Retryable -> _state.update {
                        it.copy(busy = false, message = "解绑失败：${res.message}")
                    }

                    else -> _state.update { it.copy(busy = false, message = "解绑失败") }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }

    /** 剥离可选 data URI 前缀、解码 Base64 并通过 inJustDecodeBounds 校验图片尺寸与大小，防畸形负载 OOM。 */
    private fun decodeValidatedQrBytes(rawBase64: String): ByteArray? {
        val cleaned = rawBase64.trim().substringAfter("base64,", rawBase64.trim()).trim()
        if (cleaned.isEmpty() || cleaned.length > MAX_QR_BASE64_CHARS) return null
        val bytes = runCatching { Base64.decode(cleaned, Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_QR_IMAGE_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
        if (bounds.outWidth !in 1..MAX_QR_DIMENSION || bounds.outHeight !in 1..MAX_QR_DIMENSION) {
            return null
        }
        return bytes
    }

    companion object {
        private const val POLL_INTERVAL_MS = 3_000L
        private const val MIN_QR_TTL_SEC = 60
        private const val MAX_QR_TTL_SEC = 600
        private const val MAX_CONSECUTIVE_POLL_FAILURES = 10
        private const val MAX_QR_BASE64_CHARS = 2 * 1024 * 1024
        private const val MAX_QR_IMAGE_BYTES = 1 * 1024 * 1024
        private const val MAX_QR_DIMENSION = 2048

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { MiHealthViewModel(container) }
        }
    }
}
