package com.lifeassistant.collector.ui.update

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.lifeassistant.collector.BuildConfig
import com.lifeassistant.collector.core.AppUpdateManager
import com.lifeassistant.collector.ui.theme.AppPalette

/**
 * 统一的远程一键更新弹窗（首页提示条与设置页共用）：
 * - 展示版本升级对照、包体大小与更新日志；
 * - 下载时显示实时进度与字节数，支持随时取消；
 * - 首次未授权「安装未知应用」时清晰引导跳转，授权返回后 ON_RESUME 自动续装。
 */
@Composable
fun AppUpdateDialog(
    updateState: AppUpdateManager.UpdateState,
    updateManager: AppUpdateManager,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    fun launchInstallFlow(ctx: Context) {
        when (val action = updateManager.prepareInstallAction(ctx)) {
            is AppUpdateManager.InstallAction.NeedPermission -> {
                Toast.makeText(
                    ctx,
                    "请开启「允许来自此来源的应用」，返回后将自动继续安装",
                    Toast.LENGTH_LONG
                ).show()
                runCatching { ctx.startActivity(action.settingsIntent) }.onFailure {
                    Toast.makeText(ctx, "无法打开系统安装权限页，请在系统设置中开启", Toast.LENGTH_LONG).show()
                }
            }

            is AppUpdateManager.InstallAction.LaunchInstaller -> {
                runCatching { ctx.startActivity(action.installIntent) }.onFailure {
                    Toast.makeText(ctx, "拉起系统安装器失败，请稍后重试", Toast.LENGTH_LONG).show()
                }
            }

            is AppUpdateManager.InstallAction.Failed -> {
                Toast.makeText(ctx, action.reason, Toast.LENGTH_LONG).show()
            }
        }
    }

    // 用户从系统「允许安装未知应用」开关页返回后，若已授权则自动继续弹出系统安装器
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (updateState.waitingInstallPermission &&
            updateState.phase == AppUpdateManager.Phase.READY_TO_INSTALL
        ) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
                context.packageManager.canRequestPackageInstalls()
            ) {
                launchInstallFlow(context)
            } else {
                updateManager.clearWaitingInstallPermission()
            }
        }
    }

    val rel = updateState.release
    val canDismiss = updateState.phase != AppUpdateManager.Phase.DOWNLOADING && !updateState.isForceUpdate

    AlertDialog(
        onDismissRequest = { if (canDismiss) onDismiss() },
        icon = {
            when (updateState.phase) {
                AppUpdateManager.Phase.UP_TO_DATE -> Icon(
                    Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = AppPalette.Success,
                    modifier = Modifier.size(28.dp)
                )
                AppUpdateManager.Phase.ERROR -> Icon(
                    Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = AppPalette.Danger,
                    modifier = Modifier.size(28.dp)
                )
                else -> Icon(
                    Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
        },
        title = {
            Text(
                text = when (updateState.phase) {
                    AppUpdateManager.Phase.CHECKING -> "正在检查更新"
                    AppUpdateManager.Phase.UP_TO_DATE -> "已是最新版本"
                    AppUpdateManager.Phase.DOWNLOADING -> "正在下载 v${rel?.version_name.orEmpty()}"
                    AppUpdateManager.Phase.READY_TO_INSTALL -> "新版本已就绪"
                    AppUpdateManager.Phase.ERROR -> "检查或下载失败"
                    else -> if (rel != null) "发现新版本 v${rel.version_name}" else "应用更新"
                },
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (updateState.phase) {
                    AppUpdateManager.Phase.CHECKING -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
                            Text(
                                "正在向服务器查询最新版本信息…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    AppUpdateManager.Phase.UP_TO_DATE -> {
                        Text(
                            "当前版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) 已是最新，无需更新。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AppUpdateManager.Phase.ERROR -> {
                        Text(
                            updateState.errorMessage ?: "网络请求异常，请稍后重试。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = AppPalette.Danger
                        )
                    }

                    else -> {
                        if (rel != null) {
                            Text(
                                text = "当前 v${BuildConfig.VERSION_NAME} → 最新 v${rel.version_name} · ${AppUpdateManager.formatBytes(rel.size_bytes)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            if (rel.published_at.isNotBlank()) {
                                Text(
                                    text = "发布时间：${rel.published_at.take(16).replace("T", " ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (rel.changelog.isNotBlank()) {
                                Text(
                                    text = rel.changelog,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (updateState.phase == AppUpdateManager.Phase.DOWNLOADING) {
                                Spacer(Modifier.height(4.dp))
                                if (updateState.totalBytes > 0L) {
                                    LinearProgressIndicator(
                                        progress = { updateState.progressFraction },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                                val pct = (updateState.progressFraction * 100f).toInt()
                                Text(
                                    text = "已下载 ${AppUpdateManager.formatBytes(updateState.downloadedBytes)} / ${AppUpdateManager.formatBytes(updateState.totalBytes)} ($pct%)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else if (updateState.phase == AppUpdateManager.Phase.READY_TO_INSTALL) {
                                Text(
                                    text = "安装包已通过 SHA-256 完整性校验，点击下方按钮将调起系统覆盖安装，原有配置与数据不会丢失。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppPalette.Success
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (updateState.phase) {
                AppUpdateManager.Phase.AVAILABLE -> {
                    Button(
                        onClick = { updateManager.startDownload() },
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("立即更新") }
                }

                AppUpdateManager.Phase.READY_TO_INSTALL -> {
                    Button(
                        onClick = { launchInstallFlow(context) },
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("立即安装") }
                }

                AppUpdateManager.Phase.ERROR -> {
                    Button(
                        onClick = {
                            if (rel != null) updateManager.startDownload()
                            else updateManager.checkForUpdate(force = true)
                        },
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("重试") }
                }

                AppUpdateManager.Phase.UP_TO_DATE -> {
                    TextButton(onClick = onDismiss) { Text("知道了") }
                }

                else -> {}
            }
        },
        dismissButton = {
            when (updateState.phase) {
                AppUpdateManager.Phase.DOWNLOADING -> {
                    TextButton(onClick = { updateManager.cancelDownload() }) { Text("取消下载") }
                }

                AppUpdateManager.Phase.AVAILABLE -> {
                    if (!updateState.isForceUpdate) {
                        TextButton(
                            onClick = {
                                updateManager.dismissBannerForCurrentRelease()
                                onDismiss()
                            }
                        ) { Text("稍后再说") }
                    }
                }

                AppUpdateManager.Phase.READY_TO_INSTALL,
                AppUpdateManager.Phase.ERROR,
                AppUpdateManager.Phase.CHECKING -> {
                    if (!updateState.isForceUpdate) {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }

                else -> {}
            }
        }
    )
}
