package com.lifeassistant.collector.collect

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.lifeassistant.collector.core.Collector
import com.lifeassistant.collector.core.ModuleIds
import com.lifeassistant.collector.core.ModuleStatus

/**
 * 澎湃负一屏卡片（快递/出行）状态提供者（实际采集由极窄单包名无障碍服务完成）。
 */
class HyperOsAssistantCollector(private val context: Context) : Collector {

    override val id: String = ModuleIds.HYPEROS_ASSISTANT
    override val allowedInSharedMode: Boolean = false

    override fun hasRequiredPermissions(): Boolean {
        val enabled = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        }.getOrDefault(0)
        if (enabled != 1) return false

        val flat = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull() ?: return false

        val expected = ComponentName(context, HyperOsAssistantAccessibilityService::class.java)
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

    override fun start() {
        // 由系统绑定无障碍服务，无需主动启动
    }

    override fun stop() {
        // no-op
    }
}
