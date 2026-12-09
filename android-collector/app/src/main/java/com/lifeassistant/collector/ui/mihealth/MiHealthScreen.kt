package com.lifeassistant.collector.ui.mihealth

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifeassistant.collector.ui.theme.AppPalette

private const val MI_LOGIN_WEB_URL =
    "https://account.xiaomi.com/pass/serviceLogin?sid=miothealth"

/**
 * 小米运动健康（手环云端同步）绑定与管理页：
 * - 方式 1：小米官方扫码登录（云端代理申请官方二维码 PNG + 每 3 秒自动轮询确认 + 支持保存相册/外部打开）；
 * - 方式 2：本机内置小米官方网页直登（仅提取 userId + passToken 直传私有云端并立即销毁本地 Cookie）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiHealthScreen(
    viewModel: MiHealthViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var confirmUnbind by remember { mutableStateOf(false) }

    // 切后台或退出页面立即停止轮询，防止后台持续耗电与协程泄漏
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.stopPolling()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopPolling()
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    if (state.showWebLogin) {
        MiOfficialWebLoginPage(
            onBack = viewModel::closeWebLogin,
            onCookiesCaptured = { uid, passToken ->
                viewModel.submitWebViewCookies(uid, passToken)
            }
        )
        return
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("小米运动健康") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refreshStatus, enabled = !state.loading && !state.busy) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 当前绑定状态与手环最新数据卡片
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val badgeBg = when {
                                state.bound -> AppPalette.successSoft()
                                state.status == "expired" -> AppPalette.warningSoft()
                                else -> MaterialTheme.colorScheme.primaryContainer
                            }
                            val badgeTint = when {
                                state.bound -> AppPalette.successOnSoft()
                                state.status == "expired" -> AppPalette.warningOnSoft()
                                else -> MaterialTheme.colorScheme.primary
                            }
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(badgeBg),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Rounded.Watch,
                                    contentDescription = null,
                                    tint = badgeTint,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    when {
                                        state.loading -> "正在查询手环同步状态…"
                                        state.bound -> "已绑定小米账号 · ${state.userIdMasked}"
                                        state.status == "expired" -> "登录态已过期，请重新扫码"
                                        else -> "尚未绑定小米运动健康"
                                    },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    when {
                                        state.bound -> "上次同步：${state.lastSyncAt ?: "等待首次同步"}"
                                        state.status == "expired" -> state.lastError.ifBlank { "重新扫码即可恢复睡眠/心率同步" }
                                        else -> "绑定后云端将定时拉取手环睡眠、心率、血氧与精准步数"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // 展示最新一天手环实测指标
                        val daily = state.latestDaily
                        if (daily != null && daily.local_date.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                            Text(
                                "最近手环数据（${daily.local_date}）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                MetricChip(
                                    label = "睡眠",
                                    value = daily.sleep_duration_min?.let {
                                        "${it / 60}h${it % 60}m"
                                    } ?: "--",
                                    modifier = Modifier.weight(1f)
                                )
                                MetricChip(
                                    label = "静息心率",
                                    value = daily.resting_hr?.let { "${it}次/分" } ?: "--",
                                    modifier = Modifier.weight(1f)
                                )
                                MetricChip(
                                    label = "手环步数",
                                    value = daily.steps?.toString() ?: "--",
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        if (state.bound) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = viewModel::syncNow,
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("立即同步")
                                }
                                OutlinedButton(
                                    onClick = { confirmUnbind = true },
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.LinkOff,
                                        contentDescription = null,
                                        tint = AppPalette.Danger,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("解绑", color = AppPalette.Danger)
                                }
                            }
                        }
                    }
                }
            }

            // 2. 扫码登录卡片（主授权方式）
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.QrCode2,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (state.bound) "扫码重新授权 / 续期" else "小米官方扫码登录",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        val qrBytes = state.qrImageBytes
                        var qrBitmap by remember(qrBytes) {
                            mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
                        }
                        LaunchedEffect(qrBytes) {
                            val bytes = qrBytes
                            qrBitmap = if (bytes == null) {
                                null
                            } else {
                                withContext(Dispatchers.Default) {
                                    runCatching {
                                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
                                        if (longEdge <= 0) return@runCatching null
                                        var sample = 1
                                        while (longEdge / sample > 1024) sample *= 2
                                        BitmapFactory.decodeByteArray(
                                            bytes,
                                            0,
                                            bytes.size,
                                            BitmapFactory.Options().apply { inSampleSize = sample }
                                        )?.asImageBitmap()
                                    }.getOrNull()
                                }
                            }
                        }

                        if (qrBitmap != null) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color.White,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Image(
                                    bitmap = qrBitmap!!,
                                    contentDescription = "小米官方登录二维码",
                                    modifier = Modifier
                                        .size(210.dp)
                                        .padding(12.dp)
                                )
                            }

                            if (state.qrStatusHint.isNotBlank()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (state.qrPolling) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp
                                        )
                                    }
                                    Text(
                                        state.qrStatusHint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }

                            if (state.qrTips.isNotBlank()) {
                                Text(
                                    state.qrTips,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = viewModel::saveQrToGallery,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("存相册扫码")
                                }
                                if (state.qrLoginUrl.startsWith("https://", ignoreCase = true)) {
                                    OutlinedButton(
                                        onClick = {
                                            val ok = runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(state.qrLoginUrl))
                                                )
                                            }.isSuccess
                                            if (!ok) {
                                                scope.launch {
                                                    snackbarHostState.showSnackbar("未能打开外部浏览器，请尝试保存相册扫码")
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.OpenInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("外部打开")
                                    }
                                }
                            }

                            TextButton(
                                onClick = viewModel::startQrLogin,
                                enabled = !state.busy
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("刷新二维码")
                            }
                        } else {
                            Text(
                                "由你的私有云端向小米官方申请一次性登录二维码，扫码确认后凭据仅以 0600 隔离文件保存在云端，手机本地不留存明文密码。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = viewModel::startQrLogin,
                                enabled = !state.busy,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (state.busy) "正在生成二维码…" else "生成小米官方登录二维码")
                            }
                        }
                    }
                }
            }

            // 3. 单手机便捷方式：内置小米官方网页一键直登
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("单手机快捷方式", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "手边没有第二台设备扫码时，可直接在小米官方登录页完成验证；登录成功后自动提取授权票据直传云端，并立即清空本机浏览器缓存。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = viewModel::openWebLogin,
                            enabled = !state.busy,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("打开小米官方登录页授权")
                        }
                    }
                }
            }
        }
    }

    if (confirmUnbind) {
        AlertDialog(
            onDismissRequest = { confirmUnbind = false },
            title = { Text("确认解绑小米运动健康？") },
            text = { Text("将立即删除云端保存的小米账号凭据并停止拉取手环云端数据，已同步的历史睡眠汇总保留。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnbind = false
                    viewModel.unbind()
                }) { Text("确认解绑", color = AppPalette.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnbind = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun MetricChip(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                value,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 内置小米官方登录页（仅加载小米官方域），
 * 修复 Compose AndroidView 布局高度塌陷、异步清 Cookie 竞态、WebView UA 检测与 SPA 登录后 Cookie 捕获问题；
 * 登录完成后提取 userId + passToken 直传云端并立即清除本机 Cookie。
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MiOfficialWebLoginPage(
    onBack: () -> Unit,
    onCookiesCaptured: (userId: String, passToken: String) -> Unit
) {
    var submitted by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var currentUrl by remember { mutableStateOf(MI_LOGIN_WEB_URL) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    var manualHint by remember { mutableStateOf<String?>(null) }

    fun clearAllWebCookies() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    fun tryExtractCookies(extraUrl: String? = null): Boolean {
        if (submitted) return true
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val domains = linkedSetOf(
            "https://account.xiaomi.com",
            "https://cn.account.xiaomi.com",
            "https://id.mi.com",
            currentUrl
        )
        if (!extraUrl.isNullOrBlank() && extraUrl.startsWith("https://")) {
            domains.add(extraUrl)
        }
        val merged = LinkedHashMap<String, String>()
        for (domain in domains) {
            val raw = runCatching { cm.getCookie(domain) }.getOrNull().orEmpty()
            if (raw.isBlank()) continue
            raw.split(";").forEach { seg ->
                val idx = seg.indexOf('=')
                if (idx > 0) {
                    val k = seg.substring(0, idx).trim()
                    val v = seg.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty() && !merged.containsKey(k)) {
                        merged[k] = v
                    }
                }
            }
        }
        val uid = merged["userId"].orEmpty()
        val passToken = merged["passToken"].orEmpty()
        if (uid.isNotBlank() && passToken.isNotBlank()) {
            submitted = true
            // 立即清除本机 WebView 全部 Cookie，不在手机端留存明文凭证
            clearAllWebCookies()
            onCookiesCaptured(uid, passToken)
            return true
        }
        return false
    }

    // 退出内置登录页时销毁 WebView 实例并彻底清空本地 Cookie，防止内存与凭据泄漏
    DisposableEffect(Unit) {
        onDispose {
            clearAllWebCookies()
            val wv = webViewRef
            webViewRef = null
            if (wv != null) {
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearHistory()
                    wv.removeAllViews()
                    wv.destroy()
                }
            }
        }
    }

    // 小米 SPA 登录后常通过 XHR 写入 Cookie 而不触发新页面加载，温和轮询确保第一时间捕获
    LaunchedEffect(submitted) {
        while (!submitted) {
            delay(1_500L)
            if (tryExtractCookies()) break
        }
    }

    LaunchedEffect(manualHint) {
        manualHint?.let {
            snackbarHostState.showSnackbar(it)
            manualHint = null
        }
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            clearAllWebCookies()
            onBack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("小米官方账号登录") },
                navigationIcon = {
                    IconButton(onClick = {
                        clearAllWebCookies()
                        onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        if (!tryExtractCookies()) {
                            manualHint = "暂未检测到登录完成状态，请先输入账号密码或短信完成登录"
                        }
                    }) {
                        Text("检测登录")
                    }
                    IconButton(onClick = {
                        loadError = null
                        webViewRef?.loadUrl(MI_LOGIN_WEB_URL)
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (!loadError.isNullOrBlank()) {
                Surface(
                    color = AppPalette.warningSoft(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            loadError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = AppPalette.warningOnSoft(),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            loadError = null
                            webViewRef?.loadUrl(MI_LOGIN_WEB_URL)
                        }) { Text("重试") }
                    }
                }
            }

            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                factory = { ctx ->
                    val cm = runCatching { CookieManager.getInstance() }.getOrNull()
                    runCatching { cm?.setAcceptCookie(true) }
                    WebView(ctx).apply {
                        // 显式 MATCH_PARENT，避免在 Compose AndroidView 中高度塌陷成空白
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.setSupportMultipleWindows(false)
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        // 去除 Android WebView 的 "; wv)" 标记，避免小米 H5 误判为内嵌容器并尝试调起外部协议
                        val cleanedUa = settings.userAgentString
                            .replace("; wv)", ")")
                            .replace("Version/4.0 ", "")
                        settings.userAgentString = cleanedUa
                        runCatching { cm?.setAcceptThirdPartyCookies(this, true) }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val uri = request?.url ?: return false
                                val scheme = uri.scheme.orEmpty().lowercase()
                                val urlStr = uri.toString()
                                currentUrl = urlStr
                                tryExtractCookies(urlStr)

                                // 仅允许 HTTPS，阻断 http 明文与 miaccount:// / intent:// 等外部协议
                                if (scheme != "https") {
                                    return true
                                }
                                val host = uri.host.orEmpty().lowercase()
                                val allowed = host == "xiaomi.com" ||
                                    host.endsWith(".xiaomi.com") ||
                                    host == "mi.com" ||
                                    host.endsWith(".mi.com") ||
                                    host == "xiaomi.net" ||
                                    host.endsWith(".xiaomi.net") ||
                                    host == "mi-img.com" ||
                                    host.endsWith(".mi-img.com") ||
                                    host == "geetest.com" ||
                                    host.endsWith(".geetest.com") ||
                                    host == "captcha.gtimg.com" ||
                                    host == "hcaptcha.com" ||
                                    host.endsWith(".hcaptcha.com") ||
                                    host == "recaptcha.net" ||
                                    host.endsWith(".recaptcha.net")
                                return !allowed
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (!url.isNullOrBlank()) currentUrl = url
                                tryExtractCookies(url)
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                super.onReceivedError(view, request, error)
                                if (request?.isForMainFrame == true) {
                                    loadError = "页面加载失败：${error?.description ?: "请检查网络后重试"}"
                                }
                            }
                        }

                        webViewRef = this
                        // 必须等待旧 Cookie 异步清理完毕后再加载小米登录页，避免竞态抹掉初始会话 Cookie
                        if (cm != null) {
                            runCatching {
                                cm.removeAllCookies {
                                    runCatching { cm.flush() }
                                    post { loadUrl(MI_LOGIN_WEB_URL) }
                                }
                            }.onFailure {
                                post { loadUrl(MI_LOGIN_WEB_URL) }
                            }
                        } else {
                            post { loadUrl(MI_LOGIN_WEB_URL) }
                        }
                    }
                }
            )
        }
    }
}
