package com.lifeassistant.collector.ui.keepalive

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.lifeassistant.collector.work.HeartbeatScheduler

private data class KeepAliveCheck(
    val index: Int,
    val title: String,
    val detail: String,
    val ok: Boolean,
    val actionLabel: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeepAliveScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var refreshTick by remember { mutableIntStateOf(0) }
    var notifPermissionRequested by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refreshTick++ }
    val checks = remember(refreshTick) { computeChecks(context) }

    fun notifyOpenFailed(hint: String = "无法直接打开该系统设置页，请手动在系统设置中调整") {
        scope.launch { snackbarHostState.showSnackbar(hint) }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            // 系统弹窗被拒后直接引导到应用通知设置页，避免再次点击没反应
            openIntent(
                context,
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            )
        }
        refreshTick++
    }

    fun performAction(index: Int) {
        when (index) {
            0 -> {
                val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
                if (!enabled && Build.VERSION.SDK_INT >= 33 && notifPermissionRequested == 0) {
                    notifPermissionRequested++
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openIntent(
                        context,
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    )
                }
            }

            1 -> {
                val request = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                )
                if (!openIntent(context, request)) {
                    openIntent(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }

            2 -> {
                val miuiAutostart = Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                )
                if (!openIntent(context, miuiAutostart)) openAppDetails(context)
            }

            3 -> Unit // 手动操作，无跳转

            4 -> {
                if (!openIntent(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) {
                    if (!openAppDetails(context)) notifyOpenFailed()
                }
            }

            5 -> if (!openAppDetails(context)) notifyOpenFailed()

            6 -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:${context.packageName}")
                    )
                    if (!openIntent(context, intent) && !openAppDetails(context)) {
                        notifyOpenFailed()
                    }
                } else {
                    if (!openAppDetails(context)) notifyOpenFailed()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("澎湃 OS 保活检查") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    "小米澎湃 OS 对后台限制严格，请逐项确认以下 7 项设置。",
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            items(checks, key = { it.index }) { check ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (check.ok) Icons.Filled.CheckCircle
                                else Icons.Filled.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (check.ok) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(check.title, style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            check.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { performAction(check.index) }) {
                            Text(check.actionLabel)
                        }
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "提示：侧载 APK 装好后，通知使用权和使用时长开关可能默认灰色。请进「应用详情 → 右上角更多 → 允许受限设置」；或使用电脑 adb install 安装。\n\n" +
                            "另外，请勿对白名单内的 12306 / 航旅纵横 / 菜鸟开启小米应用锁的「隐藏通知内容」，否则无法读取正文。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

private fun computeChecks(context: Context): List<KeepAliveCheck> {
    val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()

    val powerManager = context.getSystemService(PowerManager::class.java)
    val ignoringBattery =
        powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true

    val listenerEnabled = runCatching {
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }.getOrDefault(false)

    val backgroundLocation = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    return listOf(
        KeepAliveCheck(
            index = 0,
            title = "通知权限",
            detail = if (notificationsEnabled) "已开启" else "未开启，常驻通知无法显示",
            ok = notificationsEnabled,
            actionLabel = if (notificationsEnabled) "打开通知设置" else "去开启"
        ),
        KeepAliveCheck(
            index = 1,
            title = "忽略电池优化 / 省电无限制",
            detail = if (ignoringBattery) {
                "原生电池优化已忽略；建议同时在「应用信息 → 省电策略」确认已选「无限制」"
            } else {
                "请先忽略电池优化，并在「应用信息 → 省电策略」设置为「无限制」"
            },
            ok = ignoringBattery,
            actionLabel = "去设置"
        ),
        KeepAliveCheck(
            index = 2,
            title = "小米自启动",
            detail = "需手动在安全中心勾选「自启动」（无法自动检测）",
            ok = false,
            actionLabel = "去设置"
        ),
        KeepAliveCheck(
            index = 3,
            title = "多任务卡片加锁",
            detail = "上滑进入最近任务 → 长按本应用 → 点击小锁图标",
            ok = false,
            actionLabel = "我知道了"
        ),
        KeepAliveCheck(
            index = 4,
            title = "通知使用权",
            detail = if (listenerEnabled) {
                "已授权"
            } else {
                "未授权。若通知使用权页开关灰色，请先进入系统「应用详情 → 右上角更多 → 允许受限设置」后再开启"
            },
            ok = listenerEnabled,
            actionLabel = "去设置"
        ),
        KeepAliveCheck(
            index = 5,
            title = "定位「始终允许」",
            detail = if (backgroundLocation) "已授权" else "未授权（使用低频位置时需要）",
            ok = backgroundLocation,
            actionLabel = "去设置"
        ),
        KeepAliveCheck(
            index = 6,
            title = "精准整点闹钟权限（闹钟和提醒）",
            detail = if (HeartbeatScheduler.canScheduleExactAlarms(context)) {
                "已授权，可按北京时间 :00 / :30 准点唤醒上传"
            } else {
                "未授权，锁屏休眠时上传时间可能会被系统延后漂移"
            },
            ok = HeartbeatScheduler.canScheduleExactAlarms(context),
            actionLabel = "去开启"
        )
    )
}

private fun openIntent(context: Context, intent: Intent): Boolean =
    runCatching { context.startActivity(intent) }.isSuccess

private fun openAppDetails(context: Context): Boolean =
    openIntent(
        context,
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
    )
