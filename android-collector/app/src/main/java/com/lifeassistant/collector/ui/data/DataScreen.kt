package com.lifeassistant.collector.ui.data

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifeassistant.collector.ui.theme.AppPalette
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun DataScreen(viewModel: DataViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) } // 0 = 待上传, 1 = 已上传(24h)
    var inspectingItem by remember { mutableStateOf<EventDetailUi?>(null) }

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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(14.dp))

            // 顶部标题
            Text("数据传输", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(2.dp))
            Text(
                "点击任意条目查看完整内容 · 已上传仅保留 24 小时",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(14.dp))

            // 胶囊双段切换条：待上传 / 已上传 (24h)
            SegmentedTabs(
                selectedIndex = selectedTab,
                pendingCount = state.totalPendingCount,
                uploadedCount = state.uploadedItems.size,
                onSelect = { selectedTab = it }
            )

            Spacer(Modifier.height(12.dp))

            if (selectedTab == 0) {
                PendingTabContent(
                    items = state.pendingItems,
                    nextSyncHm = state.nextSyncHm,
                    uploading = state.uploadingNow,
                    onUploadNow = viewModel::uploadNow,
                    onClickItem = { inspectingItem = it },
                    onDeleteItem = viewModel::deletePending
                )
            } else {
                UploadedTabContent(
                    items = state.uploadedItems,
                    filter = state.uploadedFilter,
                    onFilterChange = viewModel::setUploadedFilter,
                    onClickItem = { inspectingItem = it }
                )
            }
        }
    }

    inspectingItem?.let { detail ->
        EventDetailSheet(
            item = detail,
            onDismiss = { inspectingItem = null },
            onDeletePending = if (detail.isPending) viewModel::deletePending else null
        )
    }
}

@Composable
private fun SegmentedTabs(
    selectedIndex: Int,
    pendingCount: Int,
    uploadedCount: Int,
    onSelect: (Int) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SegmentButton(
                label = "待上传 ($pendingCount)",
                selected = selectedIndex == 0,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(0) }
            )
            SegmentButton(
                label = "已上传 · 24h ($uploadedCount)",
                selected = selectedIndex == 1,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(1) }
            )
        }
    }
}

@Composable
private fun SegmentButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        shadowElevation = if (selected) 1.dp else 0.dp,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier.padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PendingTabContent(
    items: List<EventDetailUi>,
    nextSyncHm: String,
    uploading: Boolean,
    onUploadNow: () -> Unit,
    onClickItem: (EventDetailUi) -> Unit,
    onDeleteItem: (EventDetailUi) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 下次同步提示条
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "下次自动同步：$nextSyncHm（北京时间）",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            "上传前可点右侧删除不想传的条目；上传后自动归入「已上传」",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                    }
                    if (items.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = onUploadNow,
                            enabled = !uploading,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(if (uploading) "同步中" else "立即上传", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        if (items.isEmpty()) {
            item {
                EmptyDataPlaceholder(
                    icon = Icons.Rounded.CheckCircleOutline,
                    title = "当前没有待上传数据",
                    subtitle = "新采集的记录会先暂存在这里，到了 $nextSyncHm 自动打包上传"
                )
            }
        } else {
            items(items, key = { "${it.isPhoto}_${it.id}" }) { entry ->
                DataEventCard(
                    item = entry,
                    onClick = { onClickItem(entry) },
                    onDelete = { onDeleteItem(entry) }
                )
            }
        }
    }
}

@Composable
private fun UploadedTabContent(
    items: List<EventDetailUi>,
    filter: String,
    onFilterChange: (String) -> Unit,
    onClickItem: (EventDetailUi) -> Unit
) {
    val filters = listOf("all" to "全部", "notify" to "通知", "photo" to "照片", "error" to "异常")

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                filters.forEach { (key, label) ->
                    FilterChip(
                        selected = filter == key,
                        onClick = { onFilterChange(key) },
                        label = { Text(label) },
                        shape = RoundedCornerShape(12.dp)
                    )
                }
            }
        }

        if (items.isEmpty()) {
            item {
                EmptyDataPlaceholder(
                    icon = Icons.Rounded.CloudDone,
                    title = "最近 24 小时暂无已上传记录",
                    subtitle = "待上传内容同步到服务器后会自动归类到这里"
                )
            }
        } else {
            items(items, key = { it.id }) { entry ->
                DataEventCard(
                    item = entry,
                    onClick = { onClickItem(entry) },
                    onDelete = null
                )
            }
        }
    }
}

@Composable
private fun DataEventCard(
    item: EventDetailUi,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val (icon, tint, bg) = iconStyleOf(item.type)

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(bg),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        item.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        formatTime(item.timeMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    item.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = "删除不上传",
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyDataPlaceholder(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                modifier = Modifier.size(40.dp)
            )
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun iconStyleOf(type: String): Triple<ImageVector, Color, Color> {
    val dark = isSystemInDarkTheme()
    val (icon, tint, lightBg) = when (type) {
        "todo.photo" -> Triple(Icons.Rounded.PhotoCamera, Color(0xFF3B5BDB), Color(0xFFEDF2FF))
        "notify.raw" -> Triple(Icons.Rounded.NotificationsActive, Color(0xFFE67700), Color(0xFFFFF4E6))
        "calendar.snapshot" -> Triple(Icons.Rounded.CalendarMonth, Color(0xFF7048E8), Color(0xFFF3F0FF))
        "device.heartbeat" -> Triple(Icons.Rounded.FavoriteBorder, Color(0xFF0CA678), Color(0xFFE6FCF5))
        "device.battery", "device.power" -> Triple(Icons.Rounded.BatteryChargingFull, Color(0xFF2B8A3E), Color(0xFFEBFBEE))
        "alarm.next" -> Triple(Icons.Rounded.Alarm, Color(0xFFD9480F), Color(0xFFFFF4E6))
        "net.wifi" -> Triple(Icons.Rounded.Wifi, Color(0xFF1C7ED6), Color(0xFFE7F5FF))
        "bt.device" -> Triple(Icons.Rounded.Bluetooth, Color(0xFF1971C2), Color(0xFFE7F5FF))
        "geo.point", "geo.parked" -> Triple(Icons.Rounded.LocationOn, Color(0xFF0B7285), Color(0xFFE3FAFC))
        "health.steps" -> Triple(Icons.AutoMirrored.Rounded.DirectionsWalk, Color(0xFF2F9E44), Color(0xFFEBFBEE))
        "error" -> Triple(Icons.Rounded.ErrorOutline, Color(0xFFE03131), Color(0xFFFFF5F5))
        "device.screen", "device.first_unlock", "usage.daily" -> Triple(Icons.Rounded.Smartphone, Color(0xFF495057), Color(0xFFF1F3F5))
        else -> Triple(Icons.Rounded.CloudUpload, Color(0xFF3B5BDB), Color(0xFFEDF2FF))
    }
    return if (dark) {
        val adaptedTint = if (type in setOf("device.screen", "device.first_unlock", "usage.daily")) {
            Color(0xFFB4BFCE)
        } else {
            tint
        }
        Triple(icon, adaptedTint, adaptedTint.copy(alpha = 0.2f))
    } else {
        Triple(icon, tint, lightBg)
    }
}

private fun formatTime(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm:ss"))
