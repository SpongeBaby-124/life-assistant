package com.lifeassistant.collector.core

/**
 * 模块 ID、默认开关与 UI 文案的统一来源（第 8.1 节）。
 */
object ModuleIds {
    const val DEVICE_STATE = "device_state"
    const val ALARM = "alarm"
    const val CALENDAR = "calendar"
    const val CONNECTIVITY = "connectivity"
    const val LOCATION = "location"
    const val NOTIFICATION = "notification"
    const val HYPEROS_ASSISTANT = "hyperos_assistant"
    const val STEPS = "steps"
    const val USAGE = "usage"

    val ALL = listOf(
        DEVICE_STATE, ALARM, CALENDAR, CONNECTIVITY,
        LOCATION, NOTIFICATION, HYPEROS_ASSISTANT, STEPS, USAGE
    )

    /** v1 模块（v2 模块在 UI 中标注「v2」）。 */
    val V1 = setOf(DEVICE_STATE, ALARM, CALENDAR, CONNECTIVITY, LOCATION, NOTIFICATION, HYPEROS_ASSISTANT)

    fun defaultEnabled(id: String): Boolean = when (id) {
        DEVICE_STATE, ALARM, CALENDAR, CONNECTIVITY -> true
        else -> false
    }

    fun displayName(id: String): String = when (id) {
        DEVICE_STATE -> "设备状态"
        ALARM -> "下一个闹钟"
        CALENDAR -> "日历快照"
        CONNECTIVITY -> "Wi-Fi 与蓝牙"
        LOCATION -> "低频位置"
        NOTIFICATION -> "通知白名单"
        HYPEROS_ASSISTANT -> "澎湃负一屏卡片（快递/出行）"
        STEPS -> "每日步数（v2）"
        USAGE -> "App 使用时长（v2）"
        else -> id
    }

    fun description(id: String): String = when (id) {
        DEVICE_STATE -> "仅上报电量、充放电、亮锁屏与每日首次解锁时间。"
        ALARM -> "仅读取系统下一个已启用闹钟的触发时间与来源应用。"
        CALENDAR -> "仅上报未来 7 天日程的标题、时间与地点，不上传描述与参与者。"
        CONNECTIVITY -> "仅上报 Wi-Fi 名称与蓝牙设备名（服务器映射后立即丢弃原名）。"
        LOCATION -> "仅在离开家/公司 Wi-Fi 时低频上报网络定位点，服务器算完围栏立即销毁坐标。"
        NOTIFICATION -> "采集出行、快递、购物履约、票务演出、酒店、就医挂号、充电宝及续费预警脱敏通知，严禁聊天、已支付账单与验证码。"
        HYPEROS_ASSISTANT -> "仅监听小米澎湃负一屏（智能助理）单应用，右滑查看负一屏时自动同步待取快递与高铁/航班卡片，严禁读取其他任何应用。"
        STEPS -> "每小时上报步数增量与当日累计。"
        USAGE -> "每日上报各 App 前台使用时长汇总（不含内容）。"
        else -> ""
    }
}
