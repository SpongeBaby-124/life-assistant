package com.lifeassistant.collector.core

import java.security.MessageDigest

/**
 * 小米澎湃 OS 负一屏 / 智能助理（com.miui.personalassistant）卡片纯逻辑解析器。
 *
 * 设计红线：
 * - 仅从小米负一屏节点文本中提取两类高价值履约卡片：快递卡片（parcel）与出行行程卡片（trip）；
 * - 忽略屏幕使用时间、日历、新建日程、天气、资讯、步数、股票、广告等其他一切负一屏卡片；
 * - 运单号自动脱敏为仅保留尾号后 4 位（如「运单尾号：5427」），绝不暴露完整单号/手机号；
 * - 支持按视觉卡片容器分块解析（杜绝跨卡片文本粘连）及双向状态提取（状态在承运商前/后均可命中）；
 * - 严格区分「待取件 / 派送中 / 运输中 / 已出库取件 / 物流显示已签收」，防止驿站代签被误判已取。
 * 本模块零 Android 依赖，便于纯 JVM 单元测试。
 */
object HyperOsAssistantParser {

    data class AssistantCard(
        val categoryHint: String, // "parcel" | "trip"
        val title: String,
        val text: String,
        val dedupeHash: String,
        val highPriority: Boolean = false
    )

    /** 已知真实快递承运商（按长度降序，避免短名抢先匹配）。 */
    private val REAL_CARRIER_NAMES: List<String> = listOf(
        "中国邮政EMS", "邮政EMS", "中国邮政", "顺丰速运", "顺丰同城", "韵达快递", "韵达速递",
        "中通快递", "圆通速递", "圆通快递", "申通快递", "极兔速递", "京东快递", "京东物流",
        "德邦快递", "百世快递", "天天快递", "跨越速运", "菜鸟速递", "安能物流", "宅急送",
        "顺丰", "韵达", "中通", "圆通", "申通", "极兔", "德邦", "丹鸟", "EMS"
    )

    /** 驿站/快递柜品牌（仅作为辅助定位词，若无真实承运商且无运单尾号则不生成未知快递卡片）。 */
    private val STATION_BRAND_NAMES: List<String> = listOf(
        "菜鸟驿站", "菜鸟裹裹", "兔喜生活", "兔喜驿站", "妈妈驿站", "丰巢快递柜", "近邻宝", "速递易",
        "菜鸟", "丰巢", "兔喜"
    )

    private val CARRIER_NAMES: List<String> = REAL_CARRIER_NAMES + STATION_BRAND_NAMES

    /** 明确已扫码出库/开柜取出（强已取凭据，优先于普通签收）。 */
    private val PARCEL_PICKED_WORDS: List<String> = listOf(
        "已出库", "出库成功", "已取件", "取件成功", "已从丰巢取出", "已从快递柜取出", "已自提成功"
    )

    /** 待取件/已到驿站/快递柜状态（若同时出现“已签收”，说明是驿站/柜机代签，仍归为待取件）。 */
    private val PARCEL_READY_WORDS: List<String> = listOf(
        "待取件", "待提货", "待领取", "待取", "已放驿站", "已放快递柜", "已入柜", "已入库",
        "已代收", "已到达驿站", "已到驿站", "已到站", "滞留", "超时未取", "凭码取件", "凭码领取"
    )

    /** 代签/驿站/快递柜语境词：与“已签收”并存时强制判为待取件而非已取。 */
    private val PARCEL_PROXY_SIGN_HINTS: List<String> = listOf(
        "驿站", "快递柜", "丰巢", "菜鸟", "兔喜", "妈妈驿站", "近邻宝", "速递易",
        "代收", "代签", "放至", "存放", "门卫", "物业", "前台", "取件码", "提货码", "凭码"
    )

    private val PARCEL_DELIVERING_WORDS: List<String> = listOf(
        "正在派送", "派送中", "派件中", "正在派件", "快递员正在"
    )

    private val PARCEL_IN_TRANSIT_WORDS: List<String> = listOf(
        "运输中", "已到达", "已到", "已揽收", "已揽件", "已发出", "已发货", "待签收", "在途"
    )

    private val PARCEL_SIGNED_WORDS: List<String> = listOf(
        "已签收", "本人签收", "签收成功"
    )

    private val PARCEL_CONTEXT_HINTS: List<String> = listOf(
        "快递", "包裹", "快件", "运单", "取件码", "提货码", "驿站", "快递柜", "代收点", "物流"
    )

    private val PICKUP_CODE_RE = Regex(
        "(?:取件码|提货码|取货码|开柜码|凭码)[：:\\s]*([A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){0,3})",
        RegexOption.IGNORE_CASE
    )
    private val WAYBILL_RE = Regex(
        "(?:运单号|快递单号|单号|尾号)[：:\\s]*([A-Za-z0-9]{4,24})",
        RegexOption.IGNORE_CASE
    )
    /** 行内带主流承运商前缀的运单号（如 YT7482910293、SF123456789012、JT501234562508、EA123456789CN）。 */
    private val INLINE_CARRIER_WAYBILL_RE = Regex(
        "(?<![A-Za-z0-9])((?:SF|YT|JT|ZTO|STO|YD|JD[VA0]?|KY|DP|EA|EB|EY)\\d{8,16}[A-Za-z]{0,2})(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    private val STANDALONE_WAYBILL_RE = Regex("^[A-Z]{0,3}\\d{10,18}[A-Z]{0,2}$")
    private val SUMMARY_HEADER_RE = Regex("^(\\d+)\\s*个快递(待领取|待取件|待提货|运输中|派送中)?")
    private val STATION_EXTRACT_RE = Regex(
        "([\\u4e00-\\u9fa5A-Za-z0-9()（）·\\-]{2,24}(?:菜鸟驿站|兔喜生活|兔喜驿站|妈妈驿站|近邻宝|丰巢快递柜|丰巢柜|丰巢|快递柜|速递易|驿站|代收点|快递超市))"
    )

    private val TRAIN_NO_RE = Regex("(?<![A-Za-z0-9])[GDCZTKLY]\\d{1,4}(?!\\d)")
    private val NON_TRAIN_PREFIX_RE = Regex(
        "(?:机场|航站楼|登机口|检票口|出口|入口|站台|柜台|通道|门|取件码|提货码|取货码|开柜码|凭码|货架|栋|楼|单元)[：:\\s]*$"
    )
    private val FLIGHT_NO_RE = Regex(
        "(?<![A-Za-z0-9])(CA|MU|CZ|HU|MF|ZH|3U|HO|9C|SC|FM|KN|GS|EU|TV|JD|PN|8L|G5|KY|NS|GJ|QW|DR|DZ|BK|JR|OQ|UQ|RY|AQ|9H|LT|Y8|GX|GT)\\d{3,4}(?!\\d)",
        RegexOption.IGNORE_CASE
    )
    /** 行程强语境词：去掉孤立单字“站/座”，杜绝快递“菜鸟驿站/3号楼A座/已到达”误判成高铁或航班。 */
    private val TRIP_CONTEXT_WORDS: List<String> = listOf(
        "检票口", "登机口", "航站楼", "候车", "发车", "起飞", "列车",
        "高铁", "动车", "航班", "值机", "车厢", "座位", "座号", "晚点", "延误",
        "机场", "火车站", "高铁站", "动车站", "南站", "北站", "东站", "西站", "12306"
    )
    /** 强快递互斥词：含此类词的行绝不进入行程识别。 */
    private val PARCEL_EXCLUSIVE_TRIP_BLOCKERS: List<String> = listOf(
        "驿站", "快递柜", "丰巢", "菜鸟", "兔喜", "取件码", "提货码", "运单号", "运单尾号", "包裹", "快递"
    )
    /** 物流分拨出库在途词：与“已出库”同句出现时表示分拨发出而非本人取走。 */
    private val TRANSIT_OUTBOUND_HINTS: List<String> = listOf(
        "分拨", "转运", "中心", "发往", "发出", "装车", "运输", "在途", "派送", "待取件", "取件码", "提货码"
    )
    private val CARD_BOUNDARY_RE = Regex(
        "(\\d+小时\\d+分钟|今日无日程|临近日程|日程提醒|我的日程|新建日程|添加日程|今日日程|待办事项|便签|" +
            "管理卡片|编辑卡片|我的卡片|添加卡片|推荐服务|生活服务|全部服务|更多服务|快捷功能|应用建议|常用应用|" +
            "扫一扫|付款码|乘车码|通勤路况|小米运动健康|手机使用|热门资讯|新闻资讯|天气预报|展开全部|查看更多|" +
            "大雪|小寒|大寒|节气|纪念日|屏幕使用时间|今日天气|空气质量|运动健康|^\\d{1,2}月$|^[一二三四五六日]$)"
    )
    private val CLICK_NOISE_RE = Regex("[,，\\s]*(?:点击查看|查看详情|去查看|立即查看|查看物流|复制单号|复制取件码)[>》]*$")
    private val UI_BUTTON_NOISE: Set<String> = setOf(
        "查看", "详情", "更多", "展开", "收起", "复制", "刷新", "新建日程", "添加日程", "临近日程", "我的日程",
        "快递", "我的快递", "全部快递", "查看全部", "去取件", "取件码", "运单号"
    )

    /**
     * 按视觉卡片容器分块解析（推荐主入口）：
     * 每个 block 代表同一视觉卡片子树内的前序 DFS 文本，彻底避免邻近卡片（如日程卡「新建日程」）串入。
     */
    fun extractCardsFromBlocks(rawBlocks: List<List<String>>): List<AssistantCard> {
        if (rawBlocks.isEmpty()) return emptyList()
        val cards = mutableListOf<AssistantCard>()
        val seenKeys = LinkedHashSet<String>()

        for (rawBlock in rawBlocks) {
            val lines = normalizeLines(rawBlock)
            if (lines.isEmpty()) continue
            val beforeCount = cards.size
            extractParcelCards(lines, cards, seenKeys)
            // 已确认为快递卡片的视觉块不再跑行程提取，彻底杜绝取件码/单号被误判成高铁或航班
            if (cards.size == beforeCount) {
                extractTripCards(lines, cards, seenKeys)
            }
        }
        return cards
    }

    /** 从扁平文本列表解析去重后的快递与出行卡片（兼容旧单测与整树回退）。 */
    fun extractCards(rawLines: List<String>): List<AssistantCard> {
        val lines = normalizeLines(rawLines)
        if (lines.isEmpty()) return emptyList()

        val cards = mutableListOf<AssistantCard>()
        val seenKeys = LinkedHashSet<String>()

        extractParcelCards(lines, cards, seenKeys)
        extractTripCards(lines, cards, seenKeys)

        return cards
    }

    private fun normalizeLines(rawLines: List<String>): List<String> =
        rawLines
            .asSequence()
            .flatMap { it.split('\n', '\r').asSequence() }
            .map { it.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim() }
            .filter { it.length in 2..160 }
            .distinctUntilChangedConsecutive()
            .toList()

    /** 折叠相邻完全重复行（例如节点 text 与 contentDescription 相同），保留不同包裹的同名行。 */
    private fun Sequence<String>.distinctUntilChangedConsecutive(): Sequence<String> = sequence {
        var prev: String? = null
        for (item in this@distinctUntilChangedConsecutive) {
            if (item != prev) {
                yield(item)
                prev = item
            }
        }
    }

    private fun extractParcelCards(
        lines: List<String>,
        out: MutableList<AssistantCard>,
        seenKeys: MutableSet<String>
    ) {
        val claimedIndices = HashSet<Int>()
        // 若块顶部有「N个快递待领取/待取件」总览头，记录其提示供单卡片缺失状态时兜底参考
        val blockSummaryStatus = detectBlockSummaryStatus(lines)
        val carrierHitCount = lines.count { matchCarrier(it) != null && !looksLikeDetailLine(it) }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val carrier = matchCarrier(line)
            if (carrier == null || CARD_BOUNDARY_RE.containsMatchIn(line)) {
                i++
                continue
            }

            // 1) 向前看 1~2 行：捕获写在承运商上方/左侧的状态标签、取件码或驿站名
            val segment = mutableListOf<String>()
            val used = mutableListOf<Int>()
            val backCandidates = mutableListOf<Int>()
            var backIdx = i - 1
            while (backIdx >= 0 && backCandidates.size < 2) {
                if (backIdx in claimedIndices) break
                val prev = lines[backIdx]
                if (CARD_BOUNDARY_RE.containsMatchIn(prev)) break
                if (SUMMARY_HEADER_RE.containsMatchIn(prev)) break
                if (matchRealCarrier(prev) != null && !looksLikeDetailLine(prev)) break
                if (isParcelAuxiliaryLine(prev)) {
                    backCandidates.add(backIdx)
                    backIdx--
                } else {
                    break
                }
            }
            backCandidates.asReversed().forEach { idx ->
                segment.add(lines[idx])
                used.add(idx)
            }

            // 2) 当前承运商行
            segment.add(line)
            used.add(i)

            // 3) 向后扫描紧邻 1~5 行，收集状态、取件码、驿站、运单号与简要物流描述
            var nextIdx = i + 1
            while (nextIdx < lines.size && (nextIdx - i) <= 5) {
                val cand = lines[nextIdx]
                if (CARD_BOUNDARY_RE.containsMatchIn(cand)) break
                if (SUMMARY_HEADER_RE.containsMatchIn(cand)) break
                // 遇到下一家真实快递公司标题时截断（单行驿站地址属于本卡明细，不截断）
                if (matchRealCarrier(cand) != null && !looksLikeDetailLine(cand)) break
                // 若当前行为独立短状态标签且紧接着下一行是新的真实承运商标题，且本卡已有状态或运单号，
                // 说明该状态标签属于下一张包裹卡片的前置头，立刻截断不抢吞！
                if (nextIdx + 1 < lines.size &&
                    matchRealCarrier(lines[nextIdx + 1]) != null &&
                    !looksLikeDetailLine(lines[nextIdx + 1]) &&
                    cand.length <= 10 &&
                    resolveParcelStatus(cand).isNotEmpty() &&
                    (resolveParcelStatus(segment.joinToString(" ")).isNotEmpty() ||
                        WAYBILL_RE.containsMatchIn(segment.joinToString(" ")))
                ) {
                    break
                }
                // 若后方出现明显行程车次/航班，截断避免串卡
                if (findTrainCode(cand) != null || FLIGHT_NO_RE.find(cand) != null) break
                segment.add(cand)
                used.add(nextIdx)
                nextIdx++
            }

            val joined = segment.joinToString(" ")
            var status = resolveParcelStatus(joined)
            val pickupCode = PICKUP_CODE_RE.find(joined)?.groupValues?.getOrNull(1).orEmpty()
            val waybill = WAYBILL_RE.find(joined)?.groupValues?.getOrNull(1)
                ?: INLINE_CARRIER_WAYBILL_RE.find(joined)?.groupValues?.getOrNull(1)
                ?: segment.firstOrNull { STANDALONE_WAYBILL_RE.matches(it) }.orEmpty()
            val station = STATION_EXTRACT_RE.find(joined)?.groupValues?.getOrNull(1).orEmpty()

            // 当卡片本身没扫出状态、但本块仅有唯一总览头且该块内所有包裹数匹配时，补充总览待取提示
            if (status.isEmpty() && blockSummaryStatus != null && carrierHitCount == 1) {
                status = blockSummaryStatus
            }

            val hasParcelHint = status.isNotEmpty() ||
                pickupCode.isNotEmpty() ||
                waybill.isNotEmpty() ||
                station.isNotEmpty() ||
                PARCEL_CONTEXT_HINTS.any { joined.contains(it) }

            // 必须同时具备有效身份（真实快递公司或运单尾号）及明确快递状态/单号/取件码/驿站，绝不生成“未知件”
            val hasRealCarrier = REAL_CARRIER_NAMES.any { joined.contains(it, ignoreCase = true) }
            val tail4 = if (waybill.length >= 4) waybill.takeLast(4) else ""
            if (hasParcelHint &&
                (hasRealCarrier || tail4.isNotEmpty()) &&
                (status.isNotEmpty() || pickupCode.isNotEmpty() || waybill.isNotEmpty() || station.isNotEmpty())
            ) {
                claimedIndices.addAll(used)
                val displayCarrier = REAL_CARRIER_NAMES.firstOrNull { joined.contains(it, ignoreCase = true) } ?: carrier
                val title = buildString {
                    append(displayCarrier)
                    if (status.isNotEmpty()) append(" · $status")
                }.take(100)

                val details = LinkedHashSet<String>()
                if (status.isNotEmpty()) details.add("状态：$status")
                if (station.isNotEmpty()) details.add("驿站：$station")
                if (pickupCode.isNotEmpty()) details.add("取件码：$pickupCode")
                if (tail4.isNotEmpty()) details.add("运单尾号：$tail4")

                for (seg in segment) {
                    if (seg == line && matchCarrier(seg) == seg) continue
                    val cleaned = cleanDetailLine(seg)
                    if (cleaned.isEmpty()) continue
                    if (cleaned == status || cleaned == carrier || cleaned == displayCarrier || cleaned == station) continue
                    if (cleaned in UI_BUTTON_NOISE) continue
                    if (cleaned.length >= 2) {
                        details.add(Redactor.redact(cleaned))
                    }
                }
                val text = details.joinToString(" · ")
                    .ifBlank { "$displayCarrier 包裹动态" }
                    .take(300)

                // 若无尾号且无取件码，附加正文前 24 字区分同承运商的多件在途包裹
                val extraSeed = if (tail4.isEmpty() && pickupCode.isEmpty()) text.take(24) else ""
                val keySeed = "parcel|$displayCarrier|$status|$station|$pickupCode|$tail4|$extraSeed"
                val hash = sha256Short(keySeed)
                // 待取件/取件码以及负一屏已签收/已出库均走 2 分钟合并快传，确保用户取件后云端迅速同步消单
                val isHighPriority = pickupCode.isNotEmpty() ||
                    status == "待取件" ||
                    status == "已签收" ||
                    status == "已出库取件"
                if (seenKeys.add(hash)) {
                    out.add(
                        AssistantCard(
                            categoryHint = "parcel",
                            title = title,
                            text = text,
                            dedupeHash = hash,
                            highPriority = isHighPriority
                        )
                    )
                }
                i = nextIdx
            } else {
                i++
            }
        }
    }

    /**
     * 规范化负一屏快递卡片状态：
     * - 仅当无分拨/发往/待取/取件码冲突上下文时，“已出库”才判为「已出库取件」；
     * - 含驿站/快递柜/代签/取件码线索时一律判为「待取件」（防止驿站代签误判）；
     * - 澎湃负一屏自身干净地显示「已签收」（不含代签/待取字样）代表用户已实际取走，保留「已签收」由服务端权威完结。
     */
    private fun resolveParcelStatus(joined: String): String {
        val isTransitOutbound = TRANSIT_OUTBOUND_HINTS.any { joined.contains(it) }
        val explicitPicked = PARCEL_PICKED_WORDS.any { word ->
            if (!joined.contains(word)) false
            else if (word == "已出库" && isTransitOutbound) false
            else true
        }
        if (explicitPicked) return "已出库取件"
        val hasProxyHint = PARCEL_PROXY_SIGN_HINTS.any { joined.contains(it) } ||
            PICKUP_CODE_RE.containsMatchIn(joined)
        if (PARCEL_READY_WORDS.any { joined.contains(it) }) return "待取件"
        if (hasProxyHint && (joined.contains("签收") || joined.contains("代签"))) {
            return "待取件"
        }
        if (PARCEL_SIGNED_WORDS.any { joined.contains(it) }) {
            return if (hasProxyHint) "待取件" else "已签收"
        }
        if (PARCEL_DELIVERING_WORDS.any { joined.contains(it) }) return "派送中"
        if (PARCEL_IN_TRANSIT_WORDS.any { joined.contains(it) }) {
            return if (joined.contains("已到达") || joined.contains("已到")) {
                if (hasProxyHint) "待取件" else "运输中"
            } else {
                "运输中"
            }
        }
        if (PICKUP_CODE_RE.containsMatchIn(joined)) return "待取件"
        return ""
    }

    private fun detectBlockSummaryStatus(lines: List<String>): String? {
        for (line in lines.take(3)) {
            val m = SUMMARY_HEADER_RE.find(line) ?: continue
            val tag = m.groupValues.getOrNull(2).orEmpty()
            return when {
                tag.contains("待领") || tag.contains("待取") || tag.contains("待提") -> "待取件"
                tag.contains("派送") -> "派送中"
                tag.contains("运输") -> "运输中"
                else -> null
            }
        }
        return null
    }

    private fun isParcelAuxiliaryLine(line: String): Boolean {
        if (line in UI_BUTTON_NOISE) return false
        return resolveParcelStatus(line).isNotEmpty() ||
            PICKUP_CODE_RE.containsMatchIn(line) ||
            STATION_EXTRACT_RE.containsMatchIn(line) ||
            WAYBILL_RE.containsMatchIn(line) ||
            STANDALONE_WAYBILL_RE.matches(line)
    }

    /**
     * 清洗明细行：仅剥离完整运单号与引导点击噪声，保留同行的驿站名/商品描述/最新物流状态。
     */
    private fun cleanDetailLine(raw: String): String {
        var s = CLICK_NOISE_RE.replace(raw, "").trim()
        if (STANDALONE_WAYBILL_RE.matches(s)) return ""
        s = WAYBILL_RE.replace(s, "").trim()
        s = INLINE_CARRIER_WAYBILL_RE.replace(s, "").trim()
        s = PICKUP_CODE_RE.replace(s, "").trim()
        s = s.trim(' ', '·', '，', ',', '：', ':', '|', '/', '-', '>')
        return s
    }

    /** 提取真实列车车次，自动排除 T3 航站楼、C18 登机口、D5 检票口等误匹配。 */
    private fun findTrainCode(line: String): String? {
        for (m in TRAIN_NO_RE.findAll(line)) {
            val prefix = line.substring(0, m.range.first)
            if (NON_TRAIN_PREFIX_RE.containsMatchIn(prefix)) continue
            val code = m.value
            if (code.length <= 3 &&
                (line.contains("机场") || line.contains("航站楼") || line.contains("登机口")) &&
                !line.contains("高铁") && !line.contains("动车") && !line.contains("列车")
            ) {
                continue
            }
            return code
        }
        return null
    }

    private fun extractTripCards(
        lines: List<String>,
        out: MutableList<AssistantCard>,
        seenKeys: MutableSet<String>
    ) {
        val claimedIndices = HashSet<Int>()
        for (i in lines.indices) {
            if (i in claimedIndices) continue
            val line = lines[i]
            if (PARCEL_EXCLUSIVE_TRIP_BLOCKERS.any { line.contains(it) }) continue
            val trainCode = findTrainCode(line)
            val flightCode = if (trainCode == null) FLIGHT_NO_RE.find(line)?.value?.uppercase() else null
            val code = trainCode ?: flightCode ?: continue

            val window = mutableListOf<String>()
            if (i > 0 && (i - 1) !in claimedIndices) {
                val prev = lines[i - 1]
                if (!CARD_BOUNDARY_RE.containsMatchIn(prev) &&
                    findTrainCode(prev) == null &&
                    FLIGHT_NO_RE.find(prev) == null &&
                    prev.length <= 16 &&
                    (prev.contains("行程") || prev.contains("12306") || prev.contains("航空") || prev.contains("高铁") || prev.contains("航班"))
                ) {
                    window.add(prev)
                }
            }

            window.add(line)
            val used = mutableListOf(i)
            var nextIdx = i + 1
            while (nextIdx < lines.size && used.size < 4) {
                val cand = lines[nextIdx]
                if (CARD_BOUNDARY_RE.containsMatchIn(cand)) break
                if (findTrainCode(cand) != null || FLIGHT_NO_RE.find(cand) != null) break
                if (TRIP_CONTEXT_WORDS.none { cand.contains(it) } &&
                    !cand.contains("→") &&
                    !Regex("\\d{1,2}:\\d{2}").containsMatchIn(cand)
                ) break
                window.add(cand)
                used.add(nextIdx)
                nextIdx++
            }

            val combined = window.joinToString(" · ")
            if (PARCEL_EXCLUSIVE_TRIP_BLOCKERS.any { combined.contains(it) }) continue
            if (TRIP_CONTEXT_WORDS.none { combined.contains(it) }) continue

            claimedIndices.addAll(used)
            val kindLabel = if (trainCode != null) "列车行程" else "航班行程"
            val title = "$kindLabel · $code".take(100)
            val text = Redactor.redact(combined).take(300)
            val keySeed = "trip|$code|${text.take(60)}"
            val hash = sha256Short(keySeed)
            val isHighPriority = combined.contains("检票口") ||
                combined.contains("登机口") ||
                combined.contains("晚点") ||
                combined.contains("延误")
            if (seenKeys.add(hash)) {
                out.add(
                    AssistantCard(
                        categoryHint = "trip",
                        title = title,
                        text = text,
                        dedupeHash = hash,
                        highPriority = isHighPriority
                    )
                )
            }
        }
    }

    private fun matchRealCarrier(line: String): String? {
        if (SUMMARY_HEADER_RE.containsMatchIn(line)) return null
        return REAL_CARRIER_NAMES.firstOrNull { carrier ->
            line.contains(carrier, ignoreCase = true)
        }
    }

    private fun matchCarrier(line: String): String? {
        if (SUMMARY_HEADER_RE.containsMatchIn(line)) return null
        return CARRIER_NAMES.firstOrNull { carrier ->
            line.contains(carrier, ignoreCase = true)
        }
    }

    private fun looksLikeDetailLine(line: String): Boolean =
        line.contains("运单号") ||
            line.contains("取件码") ||
            line.contains("提货码") ||
            line.contains("快递状态") ||
            line.contains("点击查看") ||
            line.contains("已由") ||
            line.contains("放至") ||
            line.contains("到达") ||
            line.contains("签收")

    private fun sha256Short(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
}
