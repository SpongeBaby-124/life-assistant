package com.lifeassistant.collector.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 小米澎湃 OS（HyperOS 2/3/4）焦点通知 / 超级岛（extras["miui.focus.param"]）纯逻辑解析器。
 *
 * 澎湃 OS 将快递待取/派送、外卖配送/取餐码、高铁检票口、航班登机口、打车、排号等高价值履约卡片
 * 收口至 miui.focus.param JSON（常附带 FLAG_ONGOING_EVENT 且标准 EXTRA_TEXT 可能为空）。
 * 支持任意深度的 param_v2 / param_island 嵌套节点安全递归提取，零 Android 依赖，便于纯 JVM 单测。
 */
object HyperOsFocusParser {

    data class FocusExtract(
        val business: String,
        val title: String,
        val text: String
    )

    private val COLOR_HEX_RE = Regex("^#[0-9A-Fa-f]{6,8}$")
    private val URL_OR_URI_RE = Regex("^(?:https?://|intent:|miui:|content:|android\\.)", RegexOption.IGNORE_CASE)
    private val TECH_TOKEN_RE = Regex("^[a-z0-9_\\.\\-/]+$")

    private val DYNAMIC_METRIC_RE = Regex(
        "((?:预计|约)\\s*\\d+(?:\\.\\d+)?\\s*(?:分钟|小时|秒)(?:后)?(?:送达|到达)?|" +
            "预计\\s*\\d{1,2}:\\d{2}(?:-\\d{1,2}:\\d{2})?(?:\\s*(?:送达|到达))?|" +
            "距(?:您|你|离)?\\s*\\d+(?:\\.\\d+)?\\s*(?:米|公里|km|m)|" +
            "剩余\\s*\\d{1,2}:\\d{2}(?::\\d{2})?|" +
            "还有\\s*\\d+(?:\\.\\d+)?\\s*(?:分钟|秒|米|公里|km|m)|" +
            "(?<!\\d)\\d{1,3}\\s*分钟|" +
            "\\b\\d{1,3}%)",
        RegexOption.IGNORE_CASE
    )

    /** 递归提取时优先读取的人类可读文案字段名。 */
    private val READABLE_KEYS: Set<String> = setOf(
        "specialTitle", "title", "subTitle", "content", "subContent",
        "narrowFont", "text", "frontTitle", "backTitle", "digit",
        "unit", "actionTitle", "ticker", "desc", "description", "summary"
    )

    /** 跳过明显属于视觉配置/图标/跳转协议的技术子树，防止把内部枚举混入正文。 */
    private val IGNORED_KEYS: Set<String> = setOf(
        "business", "template", "type", "islandProperty", "protocol",
        "colorTitle", "colorContent", "colorSubTitle", "colorSubContent",
        "colorTitleDark", "colorContentDark", "colorBg", "colorBgDark",
        "pic", "picInfo", "icon", "iconInfo", "picFunction", "picFunctionDark",
        "picProfile", "picProfileDark", "actionIntent", "intent", "uri", "url",
        "pkgName", "packageName", "channelId", "tag", "scene", "aodTitle"
    )

    private const val MAX_RECURSION_DEPTH = 8

    /** 从 miui.focus.param 原始 JSON 提取结构化标题与正文；非法 JSON 返回 null。 */
    fun extract(focusParamJson: String?, extraTicker: String? = null): FocusExtract? {
        if (focusParamJson.isNullOrBlank()) return null
        val root = runCatching {
            AppJson.parseToJsonElement(focusParamJson).jsonObject
        }.getOrNull() ?: return null

        val v2 = root["param_v2"]?.asObjectOrNull() ?: root
        val business = v2["business"]?.asTextOrNull().orEmpty()
        val ticker = v2["ticker"]?.asTextOrNull().orEmpty().ifBlank { extraTicker?.trim().orEmpty() }

        val baseInfo = v2["baseInfo"]?.asObjectOrNull()
        val highlightInfo = v2["highlightInfo"]?.asObjectOrNull()
        val hintInfo = v2["hintInfo"]?.asObjectOrNull()
        val progressInfo = v2["progressInfo"]?.asObjectOrNull()
        val multiProgressInfo = v2["multiProgressInfo"]?.asObjectOrNull()
        val chatInfo = v2["chatInfo"]?.asObjectOrNull()
        val animTextInfo = v2["animTextInfo"]?.asObjectOrNull()
        val island = v2["param_island"]?.asObjectOrNull()

        val primaryTitle = listOfNotNull(
            baseInfo?.get("title")?.asTextOrNull(),
            highlightInfo?.get("title")?.asTextOrNull(),
            chatInfo?.get("title")?.asTextOrNull(),
            ticker.takeIf { it.isNotBlank() }
        ).firstOrNull { isReadableText(it) }.orEmpty()

        val parts = LinkedHashSet<String>()
        fun addIfUseful(raw: String?) {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty() || s == primaryTitle) return
            if (!isReadableText(s)) return
            // 避免把已有长句的子串重复加入
            if (parts.any { it.contains(s) }) return
            parts.add(s)
        }

        // 1) 按语义重要度优先提取核心组件文案（记录已遍历顶层键，避免对同一子树重复递归）
        val visitedTopKeys = HashSet<String>()
        listOf(
            "baseInfo" to baseInfo,
            "highlightInfo" to highlightInfo,
            "hintInfo" to hintInfo,
            "progressInfo" to progressInfo,
            "multiProgressInfo" to multiProgressInfo,
            "chatInfo" to chatInfo,
            "animTextInfo" to animTextInfo
        ).forEach { (k, obj) ->
            if (obj != null) {
                visitedTopKeys.add(k)
                collectObjectTextRecursive(obj, depth = 0, sink = ::addIfUseful)
            }
        }

        // 2) 全深度递归提取超级岛展开/折叠区域（兼容澎湃 OS 2/3/4 任意层嵌套，不重复扫已访子树）
        if (island != null) {
            visitedTopKeys.add("param_island")
            collectObjectTextRecursive(island["bigIslandArea"], depth = 0, sink = ::addIfUseful)
            collectObjectTextRecursive(island["smallIslandArea"], depth = 0, sink = ::addIfUseful)
            for ((k, v) in island.entries) {
                if (k == "bigIslandArea" || k == "smallIslandArea" || k in IGNORED_KEYS) continue
                collectObjectTextRecursive(v, depth = 1, sink = ::addIfUseful)
            }
        }

        // 3) 兜底扫描 v2 下其余未访问扩展组件（如外卖/打车自定义块）
        for ((k, v) in v2.entries) {
            if (k in visitedTopKeys || k in IGNORED_KEYS) continue
            if (k.startsWith("color", ignoreCase = true) ||
                k.startsWith("pic", ignoreCase = true) ||
                k.startsWith("icon", ignoreCase = true)
            ) continue
            when (v) {
                is JsonPrimitive -> if (k in READABLE_KEYS) addIfUseful(v.asTextOrNull())
                is JsonObject, is JsonArray -> collectObjectTextRecursive(v, depth = 1, sink = ::addIfUseful)
            }
        }
        addIfUseful(ticker)

        if (primaryTitle.isBlank() && parts.isEmpty()) return null
        return FocusExtract(
            business = business,
            title = primaryTitle.take(100),
            text = parts.joinToString(" · ").take(300)
        )
    }

    /** 将标准通知标题/正文与焦点通知解析结果融合去重，避免同一句话重复拼接。 */
    fun mergeWithStandard(
        stdTitle: String,
        stdText: String,
        focus: FocusExtract?
    ): Pair<String, String> {
        if (focus == null) return stdTitle to stdText
        val mergedTitle = when {
            stdTitle.isNotBlank() -> stdTitle
            focus.title.isNotBlank() -> focus.title
            else -> ""
        }
        val pieces = LinkedHashSet<String>()
        if (stdText.isNotBlank()) pieces.add(stdText.trim())
        if (focus.title.isNotBlank() && focus.title != mergedTitle && !stdText.contains(focus.title)) {
            pieces.add(focus.title.trim())
        }
        if (focus.text.isNotBlank()) {
            focus.text.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }.forEach { seg ->
                if (seg != mergedTitle && pieces.none { it.contains(seg) }) {
                    pieces.add(seg)
                }
            }
        }
        return mergedTitle to pieces.joinToString(" · ").take(300)
    }

    /**
     * 对焦点通知文本做动态跳动数字归一化（如“预计 4 分钟 / 距你 320 米 / 预计 12:35 送达 / 65%”），
     * 防止外卖/打车实时定位刷新导致同一状态重复入队，仅在状态跃迁时触发新事件。
     */
    fun normalizeForDedupe(text: String): String =
        DYNAMIC_METRIC_RE.replace(text, "<dyn>").replace(Regex("\\s+"), " ").trim()

    private fun collectObjectTextRecursive(
        element: JsonElement?,
        depth: Int,
        sink: (String?) -> Unit
    ) {
        if (element == null || depth > MAX_RECURSION_DEPTH) return
        when (element) {
            is JsonObject -> {
                // 若同层同时存在 digit（支持数值型/字符串）与 unit，先合并为有意义的带单位数值（如 "5分钟"、"300米"）
                val digitText = element["digit"]?.asScalarTextOrNull()
                val unitText = element["unit"]?.asTextOrNull()
                val pairedDigitUnit = !digitText.isNullOrEmpty() && !unitText.isNullOrEmpty()
                if (pairedDigitUnit) {
                    sink("$digitText$unitText")
                }

                // 先读当前层明确的可读字段
                listOf(
                    "specialTitle", "title", "subTitle", "content", "subContent",
                    "frontTitle", "backTitle", "narrowFont", "text", "desc", "summary"
                ).forEach { key ->
                    sink(element[key]?.asTextOrNull())
                }
                // 再递归探索嵌套子对象与数组
                for ((key, value) in element.entries) {
                    if (key in IGNORED_KEYS) continue
                    if (pairedDigitUnit && (key == "digit" || key == "unit")) continue
                    if (key.startsWith("color", ignoreCase = true) ||
                        key.startsWith("pic", ignoreCase = true) ||
                        key.startsWith("icon", ignoreCase = true)
                    ) continue
                    when (value) {
                        is JsonPrimitive -> if (key in READABLE_KEYS) {
                            sink(if (key == "digit") value.asScalarTextOrNull() else value.asTextOrNull())
                        }
                        is JsonObject, is JsonArray -> collectObjectTextRecursive(value, depth + 1, sink)
                    }
                }
            }

            is JsonArray -> {
                element.forEach { item ->
                    when (item) {
                        is JsonPrimitive -> {
                            val s = item.asTextOrNull()
                            // 数组里的纯英文小写单词通常是技术枚举（如 click/island），仅收含中文或数字的可读项
                            if (s != null && (s.any { it.code in 0x4E00..0x9FFF } || s.any { it.isDigit() })) {
                                sink(s)
                            }
                        }
                        is JsonObject, is JsonArray -> collectObjectTextRecursive(item, depth + 1, sink)
                    }
                }
            }

            is JsonPrimitive -> sink(element.asTextOrNull())
        }
    }

    /** 过滤色值、资源键、URI 和纯英文小写技术标识符，只保留人类可读文本。 */
    private fun isReadableText(s: String): Boolean {
        if (s.isBlank()) return false
        if (COLOR_HEX_RE.matches(s)) return false
        if (s.startsWith("miui.focus.", ignoreCase = true)) return false
        if (URL_OR_URI_RE.containsMatchIn(s)) return false
        // 含中文字符且长度 >= 2（避免单字单位“米/分”孤立残留）视为可读文案
        if (s.any { it.code in 0x4E00..0x9FFF }) return s.length >= 2
        // 纯英文小写/下划线/点号组合且不含空格大概率是技术 key（如 delivery_card、focus_pic_1）
        if (s.length >= 4 && !s.contains(' ') && TECH_TOKEN_RE.matches(s) && s.any { it == '_' || it == '.' }) {
            return false
        }
        // 允许车次/航班/取件码/时间/距离等短数字字母串（如 G123、A12、28-3-1024、12:35、300m）
        return s.length in 2..60 && s.any { it.isLetterOrDigit() }
    }

    private fun JsonElement.asObjectOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement.asTextOrNull(): String? {
        val prim = this as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        val v = prim.content.trim()
        return v.takeIf { it.isNotEmpty() }
    }

    /** 支持读取数值型或字符串型的 digit 标量（排除布尔与 null）。 */
    private fun JsonElement.asScalarTextOrNull(): String? {
        val prim = this as? JsonPrimitive ?: return null
        val v = prim.content.trim()
        if (v.isEmpty() || v == "null" || v == "true" || v == "false") return null
        return v
    }
}
