package com.lifeassistant.collector.ui.collect

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus
import com.lifeassistant.collector.ui.theme.AppPalette
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 紧凑的采集开关弹窗（ModalBottomSheet）：
 * 替代原来占满整个 Tab 的采集页，随用随开、滑下即关。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CollectSheet(
    viewModel: CollectViewModel,
    onOpenKeepAlive: () -> Unit,
    onScanAssistant: () -> Unit = {},
    onToast: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var lastRequestedPermissions by remember { mutableStateOf<List<String>>(emptyList()) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.refresh()
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            val activity = context.findActivity()
            val permanentlyDenied = activity != null && denied.all { perm ->
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
            }
            if (permanentlyDenied) {
                onToast("权限已被系统拒绝，正在打开应用权限设置页")
                openAppDetailsOrToast(context, onToast)
            }
        }
    }

    fun requestPermission(moduleId: String) {
        when (moduleId) {
            ModuleIds.CALENDAR -> {
                val perms = arrayOf(Manifest.permission.READ_CALENDAR)
                lastRequestedPermissions = perms.toList()
                permissionLauncher.launch(perms)
            }
            ModuleIds.LOCATION -> {
                val perms = arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
                lastRequestedPermissions = perms.toList()
                permissionLauncher.launch(perms)
            }
            ModuleIds.CONNECTIVITY -> {
                val perms = mutableListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
                if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.BLUETOOTH_CONNECT)
                lastRequestedPermissions = perms
                permissionLauncher.launch(perms.toTypedArray())
            }
            ModuleIds.STEPS -> {
                val perms = arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)
                lastRequestedPermissions = perms.toList()
                permissionLauncher.launch(perms)
            }
            ModuleIds.NOTIFICATION -> openSettingsOrFallback(
                context,
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                "无法直接打开通知使用权设置，请在系统设置中手动开启",
                onToast
            )
            ModuleIds.HYPEROS_ASSISTANT -> openSettingsOrFallback(
                context,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                "无法直接打开无障碍设置，请在系统设置中手动开启",
                onToast
            )
            ModuleIds.USAGE -> openSettingsOrFallback(
                context,
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                "无法直接打开使用情况访问权限页，请在系统设置中手动开启",
                onToast
            )
            else -> onOpenKeepAlive()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("采集项目管理", style = MaterialTheme.typography.titleLarge)
            Text(
                "微信/QQ/银行/聊天/付款与验证码在代码层硬性拦截；支持快递/外卖超级岛与履约门控，以及短信取件/取餐本地过滤上传。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(2.dp))

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    state.modules.forEachIndexed { idx, module ->
                        Column(modifier = Modifier.padding(vertical = 10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(module.name, style = MaterialTheme.typography.titleSmall)
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            sheetStatusText(module.status),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = sheetStatusColor(module.status)
                                        )
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        module.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = module.enabled,
                                    onCheckedChange = { viewModel.setModuleEnabled(module.id, it) }
                                )
                            }
                            if (module.enabled && module.status == ModuleStatus.NO_PERMISSION) {
                                TextButton(onClick = { requestPermission(module.id) }) {
                                    Text("去授予权限")
                                }
                            } else if (module.enabled && module.status == ModuleStatus.OK && module.id == ModuleIds.HYPEROS_ASSISTANT) {
                                TextButton(onClick = onScanAssistant) {
                                    Text("立即读取负一屏")
                                }
                            }
                        }
                        if (idx < state.modules.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        }
                    }
                }
            }

            // 独立隐私子开关：短信取件/取餐码本地零原文提取
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("短信快递 / 外卖通知采集", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "在手机本地硬性拦截验证码、银行、金融、促销与私聊短信，仅将脱敏后的快递取件与外卖取餐短信上传云端解析（依赖通知使用权）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = state.smsPickupExtractEnabled,
                        onCheckedChange = viewModel::setSmsPickupExtractEnabled
                    )
                }
            }

            // 紧凑折叠区：通知探针调试
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("通知探针（调试工具）", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (state.probe.enabled) {
                                    "剩余 ${state.probe.remainingMinutes} 分钟自动关闭 · 仅内存查看不上传"
                                } else {
                                    "查看哪些 App 在发通知及包名，不上传"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.probe.enabled,
                            onCheckedChange = { if (it) viewModel.enableProbe() else viewModel.disableProbe() }
                        )
                    }

                    if (state.probe.enabled) {
                        if (state.probe.entries.isEmpty()) {
                            Text(
                                "暂未捕获到非黑名单通知，请等待应用弹通知后刷新查看。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            state.probe.entries.take(15).forEach { entry ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "${formatShortTime(entry.timeMs)} ${entry.appName} (${entry.matchLabel.ifBlank { if (entry.matchedWhitelist) "白名单" else "未匹配" }})",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (entry.matchedWhitelist) AppPalette.Success else MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            "${entry.packageName} · ${entry.title}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = {
                                        clipboard.setText(AnnotatedString(entry.packageName))
                                        onToast("已复制包名：${entry.packageName}")
                                    }) {
                                        Text("复制")
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun sheetStatusText(status: ModuleStatus): String = when (status) {
    ModuleStatus.OK -> "运行中"
    ModuleStatus.NO_PERMISSION -> "缺少权限"
    ModuleStatus.SHARED_BLOCKED -> "共享模式禁用"
    ModuleStatus.ERROR -> "异常"
    ModuleStatus.DISABLED -> "已关闭"
}

@Composable
private fun sheetStatusColor(status: ModuleStatus): Color = when (status) {
    ModuleStatus.OK -> AppPalette.Success
    ModuleStatus.NO_PERMISSION -> AppPalette.Warning
    ModuleStatus.ERROR -> AppPalette.Danger
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun formatShortTime(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm:ss"))

private fun openSettingsOrFallback(
    context: Context,
    intent: Intent,
    fallbackMsg: String,
    onToast: (String) -> Unit
) {
    val opened = runCatching { context.startActivity(intent) }.isSuccess
    if (!opened) {
        val detailsOpened = runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                )
            )
        }.isSuccess
        if (!detailsOpened) {
            onToast(fallbackMsg)
        }
    }
}

private fun openAppDetailsOrToast(context: Context, onToast: (String) -> Unit) {
    val opened = runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
    }.isSuccess
    if (!opened) {
        onToast("无法打开应用详情页，请手动前往系统设置开启权限")
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
