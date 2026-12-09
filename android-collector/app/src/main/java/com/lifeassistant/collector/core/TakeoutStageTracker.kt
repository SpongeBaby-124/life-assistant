package com.lifeassistant.collector.core

/**
 * 外卖实时履约 6 阶段识别与防刷屏去重器（纯逻辑，零 Android 依赖）。
 *
 * 解决澎湃超级岛外卖卡片 30 分钟内频繁刷新距离/倒计时（如 1.2km -> 800m -> 300m）导致的刷屏问题：
 * - 同一平台同一阶段在 45 分钟窗口内仅入队一次；
 * - 一旦发生阶段跃迁（如 delivering -> delivered）或首次出现取餐码/外卖柜位置，立即生成新键放行入队。
 */
object TakeoutStageTracker {

    enum class Stage(val code: String) {
        CANCELLED("cancelled"),
        DELIVERED("delivered"),
        ARRIVING("arriving"),
        DELIVERING("delivering"),
        PREPARING("preparing"),
        ACCEPTED("accepted"),
        UNKNOWN("unknown")
    }

    private val PICKUP_CODE_RE = Regex(
        "(?:取餐码|开柜码|提货码|取件码|凭码)[：:\\s为是]*([A-Za-z0-9]{2,12}(?:-[A-Za-z0-9]{1,8})?)(?![A-Za-z0-9\\-])",
        RegexOption.IGNORE_CASE
    )
    private val NEAR_METERS_RE = Regex("距(?:您|你|离)?\\s*(\\d{1,3})\\s*(?:米|m)(?![a-z])", RegexOption.IGNORE_CASE)

    /** 判断文本当前所属的外卖履约阶段（避免自提备餐/配送中提早出现“取餐码/外卖柜”误判为已送达）。 */
    fun detectStage(title: String, text: String): Stage {
        val combined = "$title $text"
        val hasHardDelivered = combined.contains("已送达") || combined.contains("已送至") ||
            combined.contains("商品已送达") || combined.contains("订单已完成") ||
            combined.contains("已放入") || combined.contains("已放至") || combined.contains("已存入") ||
            combined.contains("外卖驿站") || combined.contains("箱门号") ||
            combined.contains("待取餐") || combined.contains("请取餐") ||
            combined.contains("请及时取餐") || combined.contains("请尽快取餐") ||
            combined.contains("请及时取件") || combined.contains("请尽快取件") ||
            combined.contains("放门口") || combined.contains("放至门口")
        val hasInProgress = combined.contains("备餐") || combined.contains("制作中") ||
            combined.contains("骑手已取餐") || combined.contains("骑手正在") ||
            combined.contains("正在赶往") || combined.contains("配送中") ||
            combined.contains("派送中") || combined.contains("送餐中") ||
            combined.contains("送货中") || combined.contains("取货中") ||
            combined.contains("已到店") || combined.contains("召唤骑手") ||
            combined.contains("骑手已接单") || combined.contains("商家已接单")

        return when {
            combined.contains("已取消") || combined.contains("已退款") || combined.contains("订单取消") -> Stage.CANCELLED
            hasHardDelivered -> Stage.DELIVERED
            !hasInProgress && (combined.contains("取餐码") || combined.contains("取件码") ||
                combined.contains("开柜码") || combined.contains("外卖柜") || combined.contains("取餐柜")) -> Stage.DELIVERED
            combined.contains("即将送达") || combined.contains("马上送达") || isWithinArrivingMeters(combined) -> Stage.ARRIVING
            combined.contains("骑手已取餐") || combined.contains("骑手正在") || combined.contains("正在赶往") ||
                combined.contains("配送中") || combined.contains("派送中") || combined.contains("送餐中") ||
                combined.contains("送货中") || combined.contains("取货中") || combined.contains("已到店") ||
                combined.contains("骑手已接单") || combined.contains("已取餐") -> Stage.DELIVERING
            combined.contains("备餐") || combined.contains("出餐") || combined.contains("制作中") ||
                combined.contains("召唤骑手") -> Stage.PREPARING
            combined.contains("商家已接单") || combined.contains("已接单") ||
                combined.contains("待接单") || combined.contains("下单成功") -> Stage.ACCEPTED
            else -> Stage.UNKNOWN
        }
    }

    /** 提取外卖取餐码/开柜码（若存在）。 */
    fun extractPickupCode(title: String, text: String): String =
        PICKUP_CODE_RE.find("$title $text")?.groupValues?.getOrNull(1)?.trim().orEmpty()

    /** 是否属于需要触发高时效加急快传的外卖关键阶段（放柜/外卖驿站/已送达/带终态取餐码/取消）。 */
    fun isHighPriorityStage(title: String, text: String): Boolean {
        val stage = detectStage(title, text)
        return stage == Stage.DELIVERED || stage == Stage.CANCELLED
    }

    /**
     * 生成外卖阶段级去重种子：
     * - 同一订单同一阶段生成相同去重键，屏蔽骑手距离/预计分钟刷新；
     * - 无取餐码时纳入归一化后的稳定标题前缀，防止同平台 45 分钟内同时点两单（如午饭+奶茶）互相吞并。
     */
    fun buildStageDedupeSeed(packageName: String, title: String, text: String): String {
        val stage = detectStage(title, text)
        val code = extractPickupCode(title, text)
        if (stage == Stage.UNKNOWN && code.isEmpty()) {
            val norm = HyperOsFocusParser.normalizeForDedupe("$title|$text")
            return "takeout|$packageName|raw|$norm"
        }
        val orderHint = if (code.isNotEmpty()) {
            code
        } else {
            extractOrderHint(title)
        }
        return "takeout|$packageName|${stage.code}|$orderHint"
    }

    private fun extractOrderHint(title: String): String {
        val norm = HyperOsFocusParser.normalizeForDedupe(title)
            .replace(GENERIC_TITLE_NOISE_RE, "")
            .replace(Regex("\\s+"), "")
            .take(16)
        return norm
    }

    private val GENERIC_TITLE_NOISE_RE = Regex(
        "(?:您的外卖订单正在进行中|美团外卖|美团|饿了么|京东秒送|京东外卖|淘宝闪购|外卖|骑手已接单|骑手已取餐|骑手正在送餐|正在配送|配送中|送货中|取货中|已到店|召唤骑手|待接单|已接单|即将送达|已送达|商家已接单|备餐中|制作中|<dyn>|[·:：\\-|()（）])"
    )

    private fun isWithinArrivingMeters(combined: String): Boolean {
        val m = NEAR_METERS_RE.find(combined) ?: return false
        val meters = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return false
        return meters in 1..300
    }
}
