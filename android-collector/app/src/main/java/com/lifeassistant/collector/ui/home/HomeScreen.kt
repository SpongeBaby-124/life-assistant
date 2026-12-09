package com.lifeassistant.collector.ui.home

import android.content.Context
import android.content.Intent
import android.widget.Toast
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
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifeassistant.collector.core.AppUpdateManager
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.core.SyncClock
import com.lifeassistant.collector.data.db.PhotoQueueEntity
import com.lifeassistant.collector.ui.collect.CollectSheet
import com.lifeassistant.collector.ui.collect.CollectViewModel
import com.lifeassistant.collector.ui.theme.AppPalette
import com.lifeassistant.collector.ui.update.AppUpdateDialog
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    collectViewModel: CollectViewModel,
    updateManager: AppUpdateManager,
    dismissedUpdateCodeFlow: Flow<Int>,
    onOpenCamera: () -> Unit,
    onOpenKeepAlive: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenData: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val updateState by updateManager.state.collectAsStateWithLifecycle()
    val dismissedUpdateCode by dismissedUpdateCodeFlow.collectAsStateWithLifecycle(initialValue = 0)
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showPauseDialog by remember { mutableStateOf(false) }
    var showCollectSheet by remember { mutableStateOf(false) }
    var showIntervalSheet by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }

    val availableRelease = updateState.release?.takeIf { updateState.hasNewVersion }
    val showUpdateBanner = availableRelease != null &&
        (updateState.isForceUpdate || availableRelease.version_code != dismissedUpdateCode)

    fun triggerInventoryAndAssistantScan() {
        viewModel.scanInventoryAndAssistant { toastMsg ->
            Toast.makeText(context, toastMsg, Toast.LENGTH_LONG).show()
            openHyperOsAssistantOrHome(context)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        collectViewModel.refresh()
        if (state.configured && !state.authInvalid) {
            viewModel.refreshPhotoStatuses()
        }
    }

    // 冷启动时 ON_RESUME 可能早于 SecureStore 加载完成，凭证首次就绪时自动补拉一次照片状态并静默检查更新（12h 节流）
    LaunchedEffect(state.configured, state.authInvalid) {
        if (state.configured && !state.authInvalid) {
            viewModel.refreshPhotoStatuses()
            updateManager.checkForUpdate(force = false)
        }
    }

    LaunchedEffect(updateState.isForceUpdate) {
        if (updateState.isForceUpdate) {
            showUpdateDialog = true
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 精致顶栏：标题 + 连接状态胶囊 + 存量读负一屏 / 保活 / 设置图标按钮
            item {
                TopHeaderBar(
                    state = state,
                    hasAppUpdate = availableRelease != null,
                    onScanInventory = ::triggerInventoryAndAssistantScan,
                    onOpenKeepAlive = onOpenKeepAlive,
                    onOpenSettings = onOpenSettings
                )
            }

            // 有新版本且未被用户忽略时，展示克制的单行升级提示条（不主动弹窗挡路）
            val bannerRelease = availableRelease.takeIf { showUpdateBanner }
            if (bannerRelease != null) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { showUpdateDialog = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (updateState.phase == AppUpdateManager.Phase.READY_TO_INSTALL) {
                                        "新版本 v${bannerRelease.version_name} 已下载，点击安装"
                                    } else {
                                        "发现新版本 v${bannerRelease.version_name}（${AppUpdateManager.formatBytes(bannerRelease.size_bytes)}）"
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "点击查看更新说明并一键升级",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                )
                            }
                            if (!updateState.isForceUpdate) {
                                IconButton(
                                    onClick = { updateManager.dismissBannerForCurrentRelease() },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "暂不提醒此版本",
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 公网明文 HTTP 连接时的安全提醒条（内网/Tailscale 私网直连不显示）
            if (state.configured && state.isPublicCleartext) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = AppPalette.warningSoft(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenSettings)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "当前为未加密公网连接（HTTP）",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = AppPalette.warningOnSoft()
                                )
                                Text(
                                    "设备 Token 与通知原文在公网明文传输，建议升级 HTTPS（sslip.io / Tailscale Funnel）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppPalette.warningOnSoft().copy(alpha = 0.85f)
                                )
                            }
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = AppPalette.warningOnSoft()
                            )
                        }
                    }
                }
            }

            // 未配置或鉴权异常时的醒目引导
            if (!state.configured || state.authInvalid) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = if (state.authInvalid) AppPalette.dangerSoft() else MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = onOpenSettings)
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (state.authInvalid) "服务器鉴权已失效" else "尚未连接服务器",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (state.authInvalid) AppPalette.dangerOnSoft() else MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    "点击此处粘贴服务器配置 JSON，配置后即可自动隐藏表单",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (state.authInvalid) {
                                        AppPalette.dangerOnSoft().copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                    }
                                )
                            }
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = if (state.authInvalid) AppPalette.dangerOnSoft() else MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }

            // 2. Hero 主卡片：拍照速记（拍照立即触发 AI 助手识别）
            if (!state.sharedMode) {
                item {
                    PhotoTodoHeroCard(
                        assistantName = state.assistantName,
                        photos = state.photos,
                        refreshing = state.refreshing,
                        onTakePhoto = onOpenCamera,
                        onRefresh = viewModel::refreshPhotoStatuses,
                        onRetry = viewModel::retryPhoto
                    )
                }
            }

            // 3. 双联控制卡片：同步周期（点击可改） + 运行状态与立即同步
            item {
                val paused = state.isPaused()
                val totalPending = state.outboxPending + state.photoPending
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 左卡：同步周期与下次对齐时间
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(20.dp))
                            .clickable { showIntervalSheet = true }
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.Schedule,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    "调整 ›",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                SyncClock.intervalLabel(state.uploadIntervalMin),
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                "下次同步 ${state.nextSyncHm}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // 右卡：采集状态 + 待传数 + 暂停/立即上传
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    if (paused) Icons.Rounded.PauseCircleOutline else Icons.Rounded.PlayCircleOutline,
                                    contentDescription = null,
                                    tint = if (paused) AppPalette.Warning else AppPalette.Success,
                                    modifier = Modifier.size(20.dp)
                                )
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            if (paused) viewModel.resume() else showPauseDialog = true
                                        }
                                ) {
                                    Text(
                                        if (paused) "恢复" else "暂停",
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (paused) "已暂停" else "运行中",
                                style = MaterialTheme.typography.titleLarge,
                                color = if (paused) AppPalette.Warning else MaterialTheme.colorScheme.onSurface
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "待传 $totalPending 条",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.clickable(onClick = onOpenData)
                                )
                                if (totalPending > 0) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(onClick = viewModel::syncNow)
                                            .padding(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Sync,
                                            contentDescription = "立即同步",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Text(
                                            "同步",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. 紧凑「采集项目」摘要卡（不单独占一整页 Tab，点开弹窗随时开关与授权）
            item {
                CompactModulesCard(
                    statuses = state.moduleStatuses,
                    onManage = { showCollectSheet = true }
                )
            }
        }
    }

    if (showPauseDialog) {
        PauseDialog(
            onSelect = {
                viewModel.pauseFor(it)
                showPauseDialog = false
            },
            onDismiss = { showPauseDialog = false }
        )
    }

    if (showIntervalSheet) {
        IntervalPickerSheet(
            assistantName = state.assistantName,
            currentMin = state.uploadIntervalMin,
            onSelect = {
                viewModel.setUploadInterval(it)
                showIntervalSheet = false
            },
            onDismiss = { showIntervalSheet = false }
        )
    }

    if (showCollectSheet) {
        CollectSheet(
            viewModel = collectViewModel,
            onOpenKeepAlive = {
                showCollectSheet = false
                onOpenKeepAlive()
            },
            onScanAssistant = {
                showCollectSheet = false
                triggerInventoryAndAssistantScan()
            },
            onToast = viewModel::showMessage,
            onDismiss = { showCollectSheet = false }
        )
    }

    if (showUpdateDialog) {
        AppUpdateDialog(
            updateState = updateState,
            updateManager = updateManager,
            onDismiss = { showUpdateDialog = false }
        )
    }
}

@Composable
private fun TopHeaderBar(
    state: HomeUiState,
    hasAppUpdate: Boolean,
    onScanInventory: () -> Unit,
    onOpenKeepAlive: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val (dotColor, statusLabel) = when {
        !state.configured -> Color.Gray to "未配置服务器"
        state.authInvalid -> AppPalette.Danger to "鉴权失效"
        state.isPaused() -> AppPalette.Warning to "已暂停 · ${state.deviceId}"
        else -> AppPalette.Success to "已连接 · ${state.deviceId}"
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Text("生活助手", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "$statusLabel · ${formatLastUpload(state.lastUploadOk, state.nowMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!state.sharedMode) {
                Surface(
                    shape = CircleShape,
                    color = if (state.waitingForAssistant) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    border = BorderStroke(
                        1.dp,
                        if (state.waitingForAssistant) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    IconButton(onClick = onScanInventory, modifier = Modifier.size(40.dp)) {
                        BadgedBox(
                            badge = {
                                if (state.waitingForAssistant) {
                                    Badge(containerColor = MaterialTheme.colorScheme.primary)
                                }
                            }
                        ) {
                            Icon(
                                Icons.Rounded.DocumentScanner,
                                contentDescription = "读取负一屏与存量数据",
                                tint = if (state.waitingForAssistant) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                IconButton(onClick = onOpenKeepAlive, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Rounded.Shield,
                        contentDescription = "保活体检",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(40.dp)) {
                    BadgedBox(
                        badge = {
                            if (!state.configured || state.authInvalid) {
                                Badge(containerColor = AppPalette.Danger)
                            } else if (hasAppUpdate) {
                                Badge(containerColor = MaterialTheme.colorScheme.primary)
                            }
                        }
                    ) {
                        Icon(
                            Icons.Rounded.Settings,
                            contentDescription = "设置与服务器",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoTodoHeroCard(
    assistantName: String,
    photos: List<PhotoUi>,
    refreshing: Boolean,
    onTakePhoto: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: (String) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            // 顶部靛蓝渐变拍照主入口
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.linearGradient(
                            colors = listOf(AppPalette.IndigoStart, AppPalette.IndigoEnd)
                        )
                    )
                    .clickable(onClick = onTakePhoto)
                    .padding(horizontal = 20.dp, vertical = 20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "拍照速记",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "拍手写清单、车位柱子、票据或挂号单，立即传给${assistantName}识别",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.88f)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.CameraAlt,
                            contentDescription = "拍照",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }

            // 近期拍照状态精简条
            if (photos.isNotEmpty()) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "最近拍照速记",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = !refreshing, onClick = onRefresh)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Refresh,
                                contentDescription = "刷新",
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                if (refreshing) "刷新中" else "刷新状态",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))

                    photos.forEachIndexed { idx, photo ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${formatTime(photo.takenAtMs)}  ${photo.note.ifBlank { "拍照速记" }}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                photoStatusLabel(photo.status, photo.itemsCount),
                                style = MaterialTheme.typography.labelSmall,
                                color = photoStatusColor(photo.status)
                            )
                            if (photo.status == PhotoQueueEntity.STATUS_FAILED) {
                                TextButton(
                                    onClick = { onRetry(photo.photoId) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) {
                                    Text("重试", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        if (idx < photos.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactModulesCard(
    statuses: Map<String, ModuleStatus>,
    onManage: () -> Unit
) {
    val activeCount = ModuleIds.ALL.count { statuses[it] == ModuleStatus.OK }
    val missingCount = ModuleIds.ALL.count { statuses[it] == ModuleStatus.NO_PERMISSION }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onManage)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "采集项目 · 已开 $activeCount/${ModuleIds.ALL.size}",
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Text(
                    "开关与权限 ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (missingCount > 0) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = AppPalette.warningSoft(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "有 $missingCount 个已开启项目缺少系统权限，点此快速授权",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppPalette.warningOnSoft(),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ModuleIds.ALL.forEach { id ->
                    val status = statuses[id] ?: ModuleStatus.DISABLED
                    val (dot, bg, textColor) = when (status) {
                        ModuleStatus.OK -> Triple(AppPalette.Success, AppPalette.successSoft(), AppPalette.successOnSoft())
                        ModuleStatus.NO_PERMISSION -> Triple(AppPalette.Warning, AppPalette.warningSoft(), AppPalette.warningOnSoft())
                        ModuleStatus.ERROR -> Triple(AppPalette.Danger, AppPalette.dangerSoft(), AppPalette.dangerOnSoft())
                        else -> Triple(
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = bg
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(dot)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                ModuleIds.displayName(id),
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IntervalPickerSheet(
    assistantName: String,
    currentMin: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("选择设备数据上传间隔", style = MaterialTheme.typography.titleLarge)
            Text(
                "设备数据按北京时间整点/半点刻度批量上传（与${assistantName}巡检错峰 5 分钟）；手写待办照片不受限制，拍完立即上传。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))

            SyncClock.ALLOWED_INTERVALS.forEach { minutes ->
                val selected = minutes == currentMin
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onSelect(minutes) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "每 ${SyncClock.intervalLabel(minutes)}",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                                )
                                if (minutes == SyncClock.DEFAULT_INTERVAL_MIN) {
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            "推荐",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                SyncClock.intervalHint(minutes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (selected) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = "已选",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PauseDialog(onSelect: (PauseOption) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("暂停采集") },
        text = { Text("暂停期间不再采集业务数据，但心跳会保持上报（标记为已暂停）以避免误报离线。") },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { onSelect(PauseOption.ONE_HOUR) }) { Text("暂停 1 小时") }
                TextButton(onClick = { onSelect(PauseOption.TONIGHT) }) { Text("暂停到今晚 23:59") }
                TextButton(onClick = { onSelect(PauseOption.MANUAL) }) { Text("暂停直到手动恢复") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun formatLastUpload(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0L) return "尚未同步"
    val diffMin = ((nowMs - epochMs).coerceAtLeast(0L)) / 60_000L
    return when {
        diffMin < 1 -> "刚刚同步"
        diffMin < 60 -> "${diffMin} 分钟前同步"
        else -> "${diffMin / 60} 小时前同步"
    }
}

private fun formatTime(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

private fun photoStatusLabel(status: String, itemsCount: Int): String = when (status) {
    PhotoQueueEntity.STATUS_PENDING -> "⏳ 上传中"
    PhotoQueueEntity.STATUS_UPLOADED -> "☁️ 识别中"
    PhotoQueueEntity.STATUS_CONFIRMING -> "💬 待 QQ 确认"
    PhotoQueueEntity.STATUS_DONE -> if (itemsCount > 0) "✅ 已入库 $itemsCount 项" else "✅ 已处理"
    PhotoQueueEntity.STATUS_FAILED -> "❌ 失败"
    else -> status
}

@Composable
private fun photoStatusColor(status: String): Color = when (status) {
    PhotoQueueEntity.STATUS_DONE -> AppPalette.Success
    PhotoQueueEntity.STATUS_FAILED -> AppPalette.Danger
    PhotoQueueEntity.STATUS_CONFIRMING -> AppPalette.Warning
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** 优先尝试直接拉起小米智能助理/负一屏，若系统未开放独立入口则回退到桌面方便用户直接右滑。 */
private fun openHyperOsAssistantOrHome(context: Context) {
    val assistantLaunch = runCatching {
        context.packageManager.getLaunchIntentForPackage("com.miui.personalassistant")
    }.getOrNull()
    if (assistantLaunch != null) {
        assistantLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(assistantLaunch) }.isSuccess) return
    }
    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(homeIntent) }
}
