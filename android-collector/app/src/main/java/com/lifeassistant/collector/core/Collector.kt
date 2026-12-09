package com.lifeassistant.collector.core

/** 模块运行状态（与心跳 payload 中的枚举字符串一一对应）。 */
enum class ModuleStatus {
    OK,
    DISABLED,
    NO_PERMISSION,
    SHARED_BLOCKED,
    ERROR;

    val wireValue: String
        get() = name.lowercase()
}

/**
 * 采集器统一接口。所有采集模块必须实现该接口。
 */
interface Collector {
    /** 模块 ID，如 "calendar"。 */
    val id: String

    /** 平板共享模式（shared）下是否允许运行。 */
    val allowedInSharedMode: Boolean

    fun hasRequiredPermissions(): Boolean

    fun currentStatus(enabled: Boolean, sharedMode: Boolean): ModuleStatus

    fun start()

    fun stop()
}
