package com.lifeassistant.collector.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifeassistant.collector.BuildConfig
import com.lifeassistant.collector.core.AppUpdateManager
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.ui.theme.AppPalette
import com.lifeassistant.collector.ui.update.AppUpdateDialog

/**
 * 精简设置二级页：
 * - 服务器配置完成后默认折叠为一行状态卡片，仅在点「修改配置」时才展开表单；
 * - 集中管理同步周期、澎湃 OS 保活入口与隐私清除。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    updateManager: AppUpdateManager,
    onBack: () -> Unit,
    onOpenKeepAlive: () -> Unit,
    onOpenMiHealth: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val updateState by updateManager.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    // 已配置且鉴权正常时默认折叠表单，不常驻占地
    var editServerExpanded by remember { mutableStateOf(false) }
    var confirmDeleteToday by remember { mutableStateOf(false) }
    var confirmUnbind by remember { mutableStateOf(false) }
    var confirmPublicHttp by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }

    val availableRelease = updateState.release?.takeIf { updateState.hasNewVersion }

    fun openUpdateChecker() {
        showUpdateDialog = true
        if (updateState.phase != AppUpdateManager.Phase.DOWNLOADING &&
            updateState.phase != AppUpdateManager.Phase.READY_TO_INSTALL
        ) {
            updateManager.checkForUpdate(force = true)
        }
    }

    val showForm = editServerExpanded || !state.configured || state.authInvalid

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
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
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 服务器连接（配置完自动收起）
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
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (state.configured && !state.authInvalid) AppPalette.successSoft()
                                        else MaterialTheme.colorScheme.primaryContainer
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Rounded.CloudDone,
                                    contentDescription = null,
                                    tint = if (state.configured && !state.authInvalid) AppPalette.successOnSoft()
                                    else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (state.configured && !state.authInvalid) {
                                        "服务器已连接 · ${state.deviceId}"
                                    } else if (state.authInvalid) {
                                        "服务器鉴权失败"
                                    } else {
                                        "配置服务器连接"
                                    },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    if (state.configured) {
                                        "配置 v${state.configVersion} · 白名单 ${state.whitelistCount} 个 · Token 已加密"
                                    } else {
                                        "支持粘贴配置 JSON 或一次性配对链接"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (state.configured && !state.authInvalid) {
                                TextButton(onClick = { editServerExpanded = !editServerExpanded }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (editServerExpanded) "收起" else "修改")
                                }
                            }
                        }

                        // 已连接状态下的紧凑快捷按钮栏
                        if (state.configured && !showForm) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = viewModel::testConnection,
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) { Text("测试连接") }
                                OutlinedButton(
                                    onClick = viewModel::syncConfig,
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) { Text("同步白名单") }
                            }
                        }

                        // 仅在未配置或用户主动点“修改”时展开表单
                        AnimatedVisibility(visible = showForm) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                OutlinedButton(
                                    onClick = {
                                        val text = clipboard.getText()?.text.orEmpty()
                                        viewModel.importFromClipboard(
                                            text = text,
                                            onNeedPublicHttpConfirm = { confirmPublicHttp = true },
                                            onSaved = { editServerExpanded = false }
                                        )
                                    },
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("粘贴配置 JSON 或配对链接导入")
                                }
                                OutlinedTextField(
                                    value = state.url,
                                    onValueChange = viewModel::onUrlChange,
                                    label = {
                                        Text(
                                            if (state.allowInsecureHttp) {
                                                "服务器地址（https:// 或 http://IP:端口）"
                                            } else {
                                                "服务器地址（https://...）"
                                            }
                                        )
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = state.deviceId,
                                    onValueChange = viewModel::onDeviceIdChange,
                                    label = { Text("设备 ID（如 my-phone）") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = state.token,
                                    onValueChange = viewModel::onTokenChange,
                                    label = { Text("设备 Token") },
                                    placeholder = {
                                        if (state.hasSavedToken) {
                                            Text("已加密保存（留空则保持不变）")
                                        }
                                    },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "允许非 HTTPS（IP / 局域网 / Tailscale 直连）",
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            "无域名时可直连内网或 Tailscale IP；公网建议配合 sslip.io / Tailscale Funnel 使用 HTTPS",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Switch(
                                        checked = state.allowInsecureHttp,
                                        onCheckedChange = viewModel::setAllowInsecureHttp
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(
                                        onClick = {
                                            if (state.allowInsecureHttp && viewModel.needsPublicHttpWarning()) {
                                                confirmPublicHttp = true
                                            } else {
                                                viewModel.save { editServerExpanded = false }
                                            }
                                        },
                                        enabled = !state.busy,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) { Text("保存并连接") }
                                    OutlinedButton(
                                        onClick = viewModel::testConnection,
                                        enabled = !state.busy,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) { Text("测试连接") }
                                }
                            }
                        }
                    }
                }
            }

            // 2. 数据同步间隔设置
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
                        Text("设备数据同步周期", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${SyncClock.intervalHint(state.uploadIntervalMin)} · 下次同步 ${state.nextSyncHm}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SyncClock.ALLOWED_INTERVALS.forEach { min ->
                                FilterChip(
                                    selected = state.uploadIntervalMin == min,
                                    onClick = { viewModel.setUploadInterval(min) },
                                    label = { Text("每 ${SyncClock.intervalLabel(min)}") },
                                    shape = RoundedCornerShape(12.dp)
                                )
                            }
                        }
                        Text(
                            "注：拍手写待办不受周期限制，拍照后会立即上传并触发${state.assistantName}识别；外卖放柜/送达与快递取件码亦会自动快传。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 3. 系统与隐私管理
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        if (state.miHealthEnabled) {
                            SettingsActionRow(
                                icon = Icons.Rounded.Watch,
                                iconTint = AppPalette.Success,
                                title = "小米运动健康（实验性手环同步）",
                                subtitle = "非官方可选模块：绑定后云端同步手环睡眠、心率与步数",
                                enabled = state.configured,
                                onClick = onOpenMiHealth
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                            )
                        }
                        SettingsActionRow(
                            icon = Icons.Rounded.Shield,
                            iconTint = MaterialTheme.colorScheme.primary,
                            title = "后台保活检查（含澎湃 OS 引导）",
                            subtitle = "自启动、省电策略、通知受限设置一键引导",
                            onClick = onOpenKeepAlive
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )
                        SettingsActionRow(
                            icon = Icons.Rounded.SystemUpdate,
                            iconTint = if (availableRelease != null) AppPalette.Success else MaterialTheme.colorScheme.primary,
                            title = "检查应用更新",
                            subtitle = when {
                                updateState.phase == AppUpdateManager.Phase.DOWNLOADING ->
                                    "正在下载 v${availableRelease?.version_name.orEmpty()}（${(updateState.progressFraction * 100f).toInt()}%）…"
                                updateState.phase == AppUpdateManager.Phase.READY_TO_INSTALL && availableRelease != null ->
                                    "新版本 v${availableRelease.version_name} 已下载，点击立即安装"
                                availableRelease != null ->
                                    "发现新版本 v${availableRelease.version_name}（${AppUpdateManager.formatBytes(availableRelease.size_bytes)}）· 点击更新"
                                else -> "当前版本 v${BuildConfig.VERSION_NAME} · 点击检查云端新版本"
                            },
                            badgeText = availableRelease?.let { "v${it.version_name}" },
                            enabled = state.configured,
                            onClick = ::openUpdateChecker
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )
                        SettingsActionRow(
                            icon = Icons.Rounded.DeleteForever,
                            iconTint = AppPalette.Danger,
                            title = "删除今天的数据",
                            subtitle = "同步清空手机本地与云端今日全部记录和照片",
                            titleColor = AppPalette.Danger,
                            enabled = !state.busy && state.configured,
                            onClick = { confirmDeleteToday = true }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )
                        SettingsActionRow(
                            icon = Icons.Rounded.LinkOff,
                            iconTint = AppPalette.Danger,
                            title = "解绑并清空全部本地数据",
                            subtitle = "停止后台服务、清除密钥、数据库和本地缓存",
                            titleColor = AppPalette.Danger,
                            enabled = !state.busy,
                            onClick = { confirmUnbind = true }
                        )
                    }
                }
            }

            // 4. 低调版本号脚标（方便随时确认版本又不显眼，轻点可检查更新）
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "生活助手 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = state.configured, onClick = ::openUpdateChecker)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }

    if (showUpdateDialog) {
        AppUpdateDialog(
            updateState = updateState,
            updateManager = updateManager,
            onDismiss = { showUpdateDialog = false }
        )
    }

    if (confirmPublicHttp) {
        AlertDialog(
            onDismissRequest = { confirmPublicHttp = false },
            title = { Text("确认使用未加密公网 HTTP 连接？") },
            text = {
                Text(
                    "检测到你填写的不是局域网/Tailscale 私网地址，明文 HTTP 会在公网暴露设备 Token、通知摘要和照片。\n\n" +
                        "强烈建议改用免费 HTTPS 方案（如 <IP>.sslip.io + Caddy 或 Tailscale Funnel）。确定仍要继续吗？"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        confirmPublicHttp = false
                        viewModel.save { editServerExpanded = false }
                    }
                ) { Text("知悉风险，继续连接", color = AppPalette.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmPublicHttp = false }) { Text("取消") }
            }
        )
    }

    if (confirmDeleteToday) {
        AlertDialog(
            onDismissRequest = { confirmDeleteToday = false },
            title = { Text("确认删除今日数据？") },
            text = { Text("将同时删除云端和手机本地今天的全部采集事件、通知与照片，不可恢复。") },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        confirmDeleteToday = false
                        viewModel.deleteToday()
                    }
                ) { Text("确认删除", color = AppPalette.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteToday = false }) { Text("取消") }
            }
        )
    }

    if (confirmUnbind) {
        AlertDialog(
            onDismissRequest = { confirmUnbind = false },
            title = { Text("确认解绑设备？") },
            text = { Text("将停止后台采集，并清空本地所有配置、Token、缓存队列与照片文件。") },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        confirmUnbind = false
                        viewModel.unbind()
                    }
                ) { Text("确认解绑", color = AppPalette.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnbind = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SettingsActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    badgeText: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) iconTint else iconTint.copy(alpha = 0.4f),
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (enabled) titleColor else titleColor.copy(alpha = 0.4f)
                )
                if (!badgeText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = AppPalette.successSoft()
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = AppPalette.successOnSoft(),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}
