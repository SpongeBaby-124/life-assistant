package com.lifeassistant.collector.collect

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus

/**
 * 通知模块状态提供者（实际采集在 NotifyListenerService 中完成）。
 * 「有权限」= 本应用已出现在系统通知使用权列表中。
 */
class NotificationCollector(private val context: Context) : Collector {

    override val id: String = ModuleIds.NOTIFICATION
    override val allowedInSharedMode: Boolean = false

    override fun hasRequiredPermissions(): Boolean {
        val flat = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull() ?: return false
        val expected = ComponentName(context, NotifyListenerService::class.java)
        return flat.split(':')
            .mapNotNull { ComponentName.unflattenFromString(it) }
            .any { it == expected }
    }

    override fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus = when {
        !enabled -> ModuleStatus.DISABLED
        sharedMode && !allowedInSharedMode -> ModuleStatus.SHARED_BLOCKED
        !hasRequiredPermissions() -> ModuleStatus.NO_PERMISSION
        else -> ModuleStatus.OK
    }

    @Volatile
    private var started = false

    @Synchronized
    override fun start() {
        if (started) return
        started = true
        // 仅在首次启用时补齐冷启动存量盲区，避免 CollectorManager.refresh() 每次回前台重复全扫
        NotifyListenerService.rescanActiveNotifications(bypassDedupe = false)
    }

    @Synchronized
    override fun stop() {
        started = false
    }
}
