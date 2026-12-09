package com.lifeassistant.collector.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.lifeassistant.collector.BuildConfig
import com.lifeassistant.collector.data.prefs.PrefsRepository
import com.lifeassistant.collector.net.ApiClient
import com.lifeassistant.collector.net.ApiResult
import com.lifeassistant.collector.net.AppReleaseResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * 客户端远程一键更新管理器（进程级单例，首页与设置页共享实时进度）：
 * - 自动检查默认 12 小时节流，静默无打扰；手动检查随时触发；
 * - 下载强制携带设备 Bearer Token + SHA-256 完整性校验，复用已下好的同版本缓存零重复流量；
 * - 兼容 Android 8+「安装未知应用」权限闭环：未授权时引导至本应用专属设置页，返回后自动续装。
 */
class AppUpdateManager(
    private val context: Context,
    private val api: ApiClient,
    private val prefs: PrefsRepository,
    private val scope: CoroutineScope
) {
    enum class Phase {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        AVAILABLE,
        DOWNLOADING,
        READY_TO_INSTALL,
        ERROR
    }

    data class UpdateState(
        val phase: Phase = Phase.IDLE,
        val release: AppReleaseResponse? = null,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val downloadedFilePath: String? = null,
        val errorMessage: String? = null,
        val waitingInstallPermission: Boolean = false
    ) {
        /** 云端是否存在比当前安装版本更高的新版本。 */
        val hasNewVersion: Boolean
            get() = release != null &&
                release.has_release &&
                release.version_code > BuildConfig.VERSION_CODE

        val isForceUpdate: Boolean
            get() = hasNewVersion && (
                release?.force == true ||
                    (release?.min_supported_code ?: 0) > BuildConfig.VERSION_CODE
                )

        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
    }

    sealed class InstallAction {
        data class NeedPermission(val settingsIntent: Intent) : InstallAction()
        data class LaunchInstaller(val installIntent: Intent) : InstallAction()
        data class Failed(val reason: String) : InstallAction()
    }

    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val checkMutex = Mutex()
    @Volatile
    private var downloadJob: Job? = null

    private fun updatesDir(): File = File(context.cacheDir, "updates").apply { mkdirs() }

    private fun apkFileFor(versionCode: Int): File =
        File(updatesDir(), "life-assistant-$versionCode.apk")

    /**
     * 检查云端最新版本：
     * - force = false：12 小时内已自动检查过则跳过，网络异常静默保持现状不打扰用户；
     * - force = true：用户主动点击「检查更新」，立即请求并展示明确状态。
     */
    fun checkForUpdate(force: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (!checkMutex.tryLock()) return@launch
            try {
                val cur = _state.value
                if (cur.phase == Phase.DOWNLOADING) return@launch

                val nowMs = System.currentTimeMillis()
                if (!force) {
                    val lastCheck = runCatching { prefs.lastUpdateCheckAt() }.getOrDefault(0L)
                    if (lastCheck > 0L && nowMs - lastCheck < AUTO_CHECK_INTERVAL_MS) {
                        return@launch
                    }
                } else {
                    _state.update {
                        it.copy(phase = Phase.CHECKING, errorMessage = null, waitingInstallPermission = false)
                    }
                }

                when (val res = api.fetchLatestRelease()) {
                    is ApiResult.Success -> {
                        runCatching { prefs.setLastUpdateCheckAt(nowMs) }
                        val rel = res.value
                        if (rel.has_release && rel.version_code > BuildConfig.VERSION_CODE) {
                            val cached = apkFileFor(rel.version_code)
                            val cachedReady = cached.isFile && verifyFileSha256(cached, rel.sha256)
                            if (cachedReady) {
                                _state.value = UpdateState(
                                    phase = Phase.READY_TO_INSTALL,
                                    release = rel,
                                    downloadedBytes = cached.length(),
                                    totalBytes = cached.length(),
                                    downloadedFilePath = cached.absolutePath
                                )
                            } else {
                                _state.value = UpdateState(
                                    phase = Phase.AVAILABLE,
                                    release = rel,
                                    totalBytes = rel.size_bytes
                                )
                            }
                        } else {
                            _state.value = UpdateState(
                                phase = if (force) Phase.UP_TO_DATE else Phase.IDLE,
                                release = null
                            )
                        }
                    }

                    ApiResult.NotConfigured -> {
                        if (force) {
                            _state.update {
                                it.copy(phase = Phase.ERROR, errorMessage = "尚未配置服务器连接")
                            }
                        }
                    }

                    is ApiResult.AuthInvalid -> {
                        runCatching { prefs.setAuthInvalid(true) }
                        if (force) {
                            _state.update {
                                it.copy(phase = Phase.ERROR, errorMessage = "设备鉴权失败，请检查 Token")
                            }
                        }
                    }

                    is ApiResult.BadRequest -> {
                        if (force) {
                            _state.update { it.copy(phase = Phase.ERROR, errorMessage = res.message) }
                        }
                    }

                    is ApiResult.Retryable -> {
                        if (force) {
                            _state.update { it.copy(phase = Phase.ERROR, errorMessage = res.message) }
                        }
                    }

                    else -> {
                        if (force) {
                            _state.update { it.copy(phase = Phase.ERROR, errorMessage = "检查更新失败，请稍后重试") }
                        }
                    }
                }
            } finally {
                checkMutex.unlock()
            }
        }
    }

    /** 开始流式下载当前发现的新版本 APK，支持实时进度与 SHA-256 强制校验。 */
    fun startDownload() {
        val rel = _state.value.release ?: return
        if (!rel.has_release || rel.version_code <= BuildConfig.VERSION_CODE) return
        if (downloadJob?.isActive == true) return

        val target = apkFileFor(rel.version_code)
        downloadJob = scope.launch(Dispatchers.IO) {
            // 若已有校验通过的本地缓存，直接秒进待安装，零重复流量
            if (target.isFile && verifyFileSha256(target, rel.sha256)) {
                _state.value = UpdateState(
                    phase = Phase.READY_TO_INSTALL,
                    release = rel,
                    downloadedBytes = target.length(),
                    totalBytes = target.length(),
                    downloadedFilePath = target.absolutePath
                )
                return@launch
            }

            _state.value = UpdateState(
                phase = Phase.DOWNLOADING,
                release = rel,
                downloadedBytes = 0L,
                totalBytes = rel.size_bytes,
                errorMessage = null
            )

            try {
                val res = api.downloadReleaseApk(
                    versionCode = rel.version_code,
                    downloadPath = rel.download_path,
                    targetFile = target,
                    expectedSha256 = rel.sha256,
                    expectedSizeBytes = rel.size_bytes
                ) { downloaded, total ->
                    _state.update { cur ->
                        if (cur.phase == Phase.DOWNLOADING) {
                            cur.copy(downloadedBytes = downloaded, totalBytes = total)
                        } else {
                            cur
                        }
                    }
                }

                when (res) {
                    is ApiResult.Success -> {
                        _state.value = UpdateState(
                            phase = Phase.READY_TO_INSTALL,
                            release = rel,
                            downloadedBytes = res.value.length(),
                            totalBytes = res.value.length(),
                            downloadedFilePath = res.value.absolutePath
                        )
                    }

                    is ApiResult.AuthInvalid -> {
                        runCatching { prefs.setAuthInvalid(true) }
                        _state.update {
                            it.copy(phase = Phase.ERROR, errorMessage = "设备鉴权失败，无法下载")
                        }
                    }

                    is ApiResult.BadRequest -> {
                        _state.update { it.copy(phase = Phase.ERROR, errorMessage = res.message) }
                    }

                    is ApiResult.Retryable -> {
                        _state.update { it.copy(phase = Phase.ERROR, errorMessage = res.message) }
                    }

                    is ApiResult.TooLarge -> {
                        _state.update { it.copy(phase = Phase.ERROR, errorMessage = res.message) }
                    }

                    else -> {
                        _state.update { it.copy(phase = Phase.ERROR, errorMessage = "下载失败，请稍后重试") }
                    }
                }
            } catch (e: CancellationException) {
                _state.update {
                    if (it.release != null) {
                        UpdateState(
                            phase = Phase.AVAILABLE,
                            release = it.release,
                            totalBytes = it.release.size_bytes
                        )
                    } else {
                        UpdateState()
                    }
                }
                throw e
            }
        }
    }

    /** 取消正在进行的 APK 下载并回退到待更新态。 */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    /** 记录用户暂时忽略当前版本的首页提示条（不影响手动进设置页更新）。 */
    fun dismissBannerForCurrentRelease() {
        val rel = _state.value.release ?: return
        if (_state.value.isForceUpdate) return
        scope.launch(Dispatchers.IO) {
            runCatching { prefs.setDismissedUpdateCode(rel.version_code) }
        }
    }

    /** 校验「安装未知应用」权限并生成系统安装器 Intent。 */
    fun prepareInstallAction(activityContext: Context): InstallAction {
        val cur = _state.value
        val filePath = cur.downloadedFilePath
            ?: cur.release?.let { apkFileFor(it.version_code).absolutePath }
        val apkFile = filePath?.let { File(it) }
        if (apkFile == null || !apkFile.isFile) {
            _state.update {
                it.copy(
                    phase = if (it.release != null) Phase.AVAILABLE else Phase.ERROR,
                    downloadedFilePath = null,
                    errorMessage = "安装包缓存已失效，请重新下载"
                )
            }
            return InstallAction.Failed("安装包缓存已失效，请重新下载")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activityContext.packageManager.canRequestPackageInstalls()
        ) {
            _state.update { it.copy(waitingInstallPermission = true) }
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activityContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return InstallAction.NeedPermission(settingsIntent)
        }

        _state.update { it.copy(waitingInstallPermission = false) }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                activityContext,
                "${activityContext.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            InstallAction.LaunchInstaller(installIntent)
        }.getOrElse { e ->
            InstallAction.Failed("无法唤起系统安装器：${e.message.orEmpty()}")
        }
    }

    fun clearWaitingInstallPermission() {
        _state.update { it.copy(waitingInstallPermission = false) }
    }

    /** 清理小于等于当前运行版本的历史 APK 缓存和未完成 `.part` 文件，绝不堆积存储。 */
    suspend fun cleanupStaleApks() = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates")
        if (!dir.isDirectory) return@withContext
        val currentCode = BuildConfig.VERSION_CODE
        dir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            if (f.name.endsWith(".part")) {
                if (downloadJob?.isActive != true) runCatching { f.delete() }
                return@forEach
            }
            val code = APK_FILE_RE.matchEntire(f.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (code == null || code <= currentCode) {
                runCatching { f.delete() }
            }
        }
    }

    /** 解绑时清空所有缓存安装包与内存态。 */
    fun clearAllCached() {
        cancelDownload()
        runCatching { File(context.cacheDir, "updates").deleteRecursively() }
        _state.value = UpdateState()
    }

    private fun verifyFileSha256(file: File, expectedHex: String): Boolean {
        val expected = expectedHex.trim().lowercase()
        if (expected.isEmpty()) return file.length() > 0L
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) } == expected
        }.getOrDefault(false)
    }

    companion object {
        private const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private val APK_FILE_RE = Regex("^life-assistant-(\\d+)\\.apk$")

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "未知大小"
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1.0) {
                String.format("%.1f MB", mb)
            } else {
                String.format("%.0f KB", bytes / 1024.0)
            }
        }
    }
}
