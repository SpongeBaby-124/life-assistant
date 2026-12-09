package com.lifeassistant.collector.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 事件可视化解析工具：将原始 EventEnvelope / Payload JSON 转换为用户易懂的中文标题、摘要与详情键值列表。
 * 所有 JSON 字段读取均采用安全转型与异常兜底，防止畸形日志导致界面崩溃。
 */
object EventFormatter {

    private val PrettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

    data class DetailRow(val label: String, val value: String)

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.boolVal(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    /** 人类可读的事件类别标题。 */
    fun titleOf(type: String): String = when (type) {
        "device.heartbeat" -> "设备心跳"
        "device.battery" -> "电量变化"
        "device.power" -> "充放电状态"
        "device.screen" -> "亮/锁屏记录"
        "device.first_unlock" -> "今日首次解锁"
        "alarm.next" -> "下一个闹钟"
        "calendar.snapshot" -> "日历快照"
        "net.wifi" -> "Wi-Fi 切换"
        "bt.device" -> "蓝牙连接"
        "geo.point" -> "低频位置点"
        "geo.parked" -> "停车位置"
        "notify.raw" -> "白名单通知"
        "health.steps" -> "步数统计"
        "usage.daily" -> "应用使用时长"
        "app.paused" -> "采集暂停状态"
        "todo.photo" -> "拍照速记"
        "error" -> "异常记录"
        else -> "系统事件 ($type)"
    }

    /** 列表卡片的单行摘要预览。 */
    fun previewOf(type: String, rawJson: String): String = runCatching {
        val payload = extractPayload(rawJson) ?: return titleOf(type)
        when (type) {
            "device.heartbeat" -> {
                val bat = payload.intVal("battery")
                val net = payload.str("network")
                val paused = payload.boolVal("paused") == true
                buildString {
                    if (bat != null) append("电量 $bat%")
                    if (!net.isNullOrBlank()) append(" · ${networkLabel(net)}")
                    if (paused) append(" · 已暂停")
                }.ifBlank { "在线状态正常" }
            }

            "device.battery" -> {
                val level = payload.intVal("level")
                val band = payload.str("band")
                "电量 ${level ?: "--"}%（${bandLabel(band)}）"
            }

            "device.power" -> {
                val charging = payload.boolVal("charging") == true
                val level = payload.intVal("level")
                "${if (charging) "开始充电" else "断开充电"} · ${level ?: "--"}%"
            }

            "device.screen" -> {
                val count = payload.arr("transitions")?.size ?: 0
                "记录 $count 次亮/锁屏切换"
            }

            "device.first_unlock" -> {
                val date = payload.str("logical_date").orEmpty()
                "日期 $date 首次解锁"
            }

            "alarm.next" -> {
                val trigger = payload.str("trigger_at")
                val src = payload.str("source_pkg")
                if (trigger.isNullOrBlank()) {
                    "当前无启用闹钟"
                } else {
                    val timePart = trigger.take(16).replace('T', ' ')
                    if (src.isNullOrBlank()) "下次闹钟：$timePart" else "下次闹钟：$timePart · $src"
                }
            }

            "calendar.snapshot" -> {
                val count = payload.arr("events")?.size ?: 0
                "未来 7 天共 $count 条日程"
            }

            "net.wifi" -> {
                val state = payload.str("state")
                val action = if (state == "connected") "已连接" else "已断开"
                "$action Wi-Fi（网络名已脱敏）"
            }

            "bt.device" -> {
                val state = payload.str("state")
                val action = if (state == "connected") "已连接" else "已断开"
                "$action 蓝牙设备（名称已脱敏）"
            }

            "geo.point" -> {
                val moving = payload.boolVal("moving") == true
                val acc = payload.str("accuracy_m")
                "${if (moving) "移动中" else "静止"} · 精度 ${acc ?: "--"}m（坐标已脱敏，服务器算完围栏即毁）"
            }

            "geo.parked" -> "车载蓝牙断开后记录停车点（坐标已脱敏）"

            "notify.raw" -> {
                val app = payload.str("app").orEmpty()
                val title = payload.str("title").orEmpty()
                listOf(app, title).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "白名单脱敏通知" }
            }

            "health.steps" -> {
                val steps = payload.intVal("steps") ?: 0
                val total = payload.intVal("day_total") ?: 0
                "本时段 +$steps 步 · 今日累计 $total 步"
            }

            "usage.daily" -> {
                val totalMin = payload.intVal("total_min") ?: 0
                val unlocks = payload.intVal("unlocks") ?: 0
                "屏幕使用 ${totalMin / 60}小时${totalMin % 60}分 · 解锁 $unlocks 次"
            }

            "app.paused" -> {
                val paused = payload.boolVal("paused") == true
                if (paused) "已暂停业务采集" else "已恢复业务采集"
            }

            "todo.photo" -> {
                val note = payload.str("note").orEmpty()
                if (note.isNotBlank()) "备注：$note" else "生活速记照片（已去 GPS）"
            }

            else -> titleOf(type)
        }
    }.getOrDefault(titleOf(type))

    /** 详情弹窗中的结构化中文键值对列表。 */
    fun detailRowsOf(type: String, rawJson: String): List<DetailRow> = runCatching {
        val payload = extractPayload(rawJson) ?: return emptyList()
        val rows = mutableListOf<DetailRow>()
        when (type) {
            "device.heartbeat" -> {
                payload.intVal("battery")?.let { rows += DetailRow("当前电量", "$it%") }
                payload.boolVal("charging")?.let { rows += DetailRow("充电状态", if (it) "充电中" else "未充电") }
                payload.str("network")?.let { rows += DetailRow("网络类型", networkLabel(it)) }
                payload.boolVal("paused")?.let { rows += DetailRow("采集暂停", if (it) "是" else "否") }
                payload.str("app_version")?.let { rows += DetailRow("App 版本", it) }
                val mods = payload.obj("modules")
                if (mods != null) {
                    val okCount = mods.values.count { (it as? JsonPrimitive)?.contentOrNull == "ok" }
                    val noPerm = mods.filterValues { (it as? JsonPrimitive)?.contentOrNull == "no_permission" }.keys
                    rows += DetailRow("正常模块", "$okCount / ${mods.size} 项")
                    if (noPerm.isNotEmpty()) {
                        rows += DetailRow("缺少权限", noPerm.joinToString(", ") { ModuleIds.displayName(it) })
                    }
                }
            }

            "notify.raw" -> {
                payload.str("app")?.let { rows += DetailRow("来源应用", it) }
                payload.str("package")?.let { rows += DetailRow("应用包名", it) }
                payload.str("category_hint")?.let { rows += DetailRow("采集通道", categoryLabel(it)) }
                payload.str("title")?.let { rows += DetailRow("通知标题", it) }
                payload.str("text")?.let { rows += DetailRow("脱敏正文", it) }
                payload.str("posted_at")?.let { rows += DetailRow("到达时间", it) }
            }

            "calendar.snapshot" -> {
                val start = payload.str("range_start").orEmpty()
                val end = payload.str("range_end").orEmpty()
                val events = payload.arr("events")
                rows += DetailRow("同步范围", "$start 至 $end")
                rows += DetailRow("日程数量", "${events?.size ?: 0} 项")
                events?.take(5)?.forEachIndexed { idx, el ->
                    val obj = el as? JsonObject ?: return@forEachIndexed
                    val t = obj.str("title").orEmpty()
                    val st = obj.str("start").orEmpty().take(16).replace('T', ' ')
                    rows += DetailRow("日程 ${idx + 1}", "$st · $t")
                }
            }

            "health.steps" -> {
                payload.str("date")?.let { rows += DetailRow("日期", it) }
                payload.intVal("hour")?.let { rows += DetailRow("时段", "${it}:00") }
                payload.intVal("steps")?.let { rows += DetailRow("时段步数", "$it 步") }
                payload.intVal("day_total")?.let { rows += DetailRow("今日累计", "$it 步") }
            }

            "usage.daily" -> {
                payload.str("date")?.let { rows += DetailRow("日期", it) }
                payload.intVal("total_min")?.let { rows += DetailRow("总使用时长", "${it / 60} 小时 ${it % 60} 分钟") }
                payload.intVal("unlocks")?.let { rows += DetailRow("解锁次数", "$it 次") }
                val pkgs = payload.arr("by_package")
                pkgs?.take(5)?.forEachIndexed { idx, el ->
                    val obj = el as? JsonObject ?: return@forEachIndexed
                    val app = obj.str("app") ?: obj.str("package").orEmpty()
                    val mins = obj.intVal("minutes") ?: 0
                    rows += DetailRow("常用 ${idx + 1}", "$app（${mins} 分钟）")
                }
            }

            "todo.photo" -> {
                payload.str("taken_at")?.let { rows += DetailRow("拍摄时间", it) }
                payload.str("note")?.takeIf { it.isNotBlank() }?.let { rows += DetailRow("备注说明", it) }
                payload.intVal("size_kb")?.let { rows += DetailRow("压缩大小", "${it} KB（已移除 GPS）") }
                payload.str("photo_id")?.let { rows += DetailRow("照片编号", it) }
            }

            else -> {
                payload.entries.forEach { (k, v) ->
                    rows += DetailRow(fieldLabel(k), renderValue(v))
                }
            }
        }
        rows
    }.getOrDefault(emptyList())

    /** 美化原始 JSON 方便查看完整字段。 */
    fun prettyJson(rawJson: String): String {
        if (rawJson.isBlank()) return ""
        return runCatching {
            val element = AppJson.parseToJsonElement(rawJson)
            PrettyJson.encodeToString(JsonElement.serializer(), element)
        }.getOrDefault(rawJson)
    }

    private fun categoryLabel(category: String): String = when (category) {
        "trip" -> "出行行程"
        "trip_restricted" -> "出行通知（特例通道）"
        "parcel" -> "快递物流"
        "takeout" -> "外卖履约"
        "shopping" -> "购物履约"
        "lifestyle" -> "票务与生活"
        "parcel_restricted" -> "快递取件（特例通道）"
        "life_restricted" -> "票务生活（特例通道）"
        "sms_parcel" -> "短信·快递取件"
        "sms_takeout" -> "短信·外卖取餐"
        "sms_parcel_struct" -> "短信·快递取件"
        "sms_takeout_struct" -> "短信·外卖取餐"
        "health" -> "健康摘要"
        else -> category
    }

    private fun extractPayload(rawJson: String): JsonObject? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val root = AppJson.parseToJsonElement(rawJson) as? JsonObject ?: return null
            (root["payload"] as? JsonObject) ?: root
        }.getOrNull()
    }

    private fun renderValue(v: JsonElement): String = when (v) {
        is JsonPrimitive -> v.contentOrNull ?: "null"
        is JsonArray -> "共 ${v.size} 项"
        is JsonObject -> "{${v.size} 个字段}"
    }

    private fun networkLabel(net: String): String = when (net) {
        "wifi" -> "Wi-Fi"
        "cellular" -> "移动网络"
        "none" -> "无网络"
        else -> net
    }

    private fun bandLabel(band: String?): String = when (band) {
        "critical" -> "极低电量"
        "low" -> "低电量"
        "full" -> "已充满"
        "normal" -> "正常"
        else -> band ?: "--"
    }

    private fun fieldLabel(key: String): String = when (key) {
        "level" -> "电量"
        "band" -> "电量档位"
        "charging" -> "充电中"
        "state" -> "状态"
        "ssid" -> "Wi-Fi 名称"
        "name" -> "蓝牙名称"
        "lat" -> "纬度"
        "lng" -> "经度"
        "accuracy_m" -> "精度（米）"
        "provider" -> "定位源"
        "moving" -> "是否移动"
        "bt_name" -> "车载蓝牙"
        "trigger_at" -> "触发时间"
        "source_pkg" -> "来源应用"
        "logical_date" -> "逻辑日期"
        "unlocked_at" -> "解锁时间"
        "scope" -> "范围"
        "paused" -> "是否暂停"
        "until" -> "暂停截止"
        "transitions" -> "切换明细"
        else -> key
    }
}
