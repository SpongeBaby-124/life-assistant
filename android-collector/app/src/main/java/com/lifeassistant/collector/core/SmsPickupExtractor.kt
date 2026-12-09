package com.lifeassistant.collector.core

/**
 * 短信本地门控过滤器（仅做严格本地拦截，放行脱敏后的快递取件与外卖取餐短信原文）。
 *
 * 隐私安全红线：
 * 1. 一票否决：验证码、账号登录密码、银行/金融/支付账单、金额（元/¥/RMB）、政务与促销广告 100% 本地拦截；
 * 2. 正向门控：仅放行明确命中「外卖取餐/放柜/送达」或「快递取件码/待取件/驿站出库」的短信，私人聊天 100% 拦截；
 * 3. 放行时保留自然语言原文供云端大模型精准理解（如驿站位置、取件码、营业时间、外卖柜楼层），
 *    仅做标准脱敏打码（手机号 [PHONE] / 身份证 [ID] / 12位以上长数字 [NUM]）与长度截断；
 * 4. 服务端 privacy.py 对合成通道 local.sms.extractor 执行同样的二次安全拦截与脱敏兜底。
 */
object SmsPickupExtractor {

    const val SYNTHETIC_PACKAGE = "local.sms.extractor"
    const val CATEGORY_PARCEL = "sms_parcel"
    const val CATEGORY_TAKEOUT = "sms_takeout"

    data class ExtractedRecord(
        val categoryHint: String, // CATEGORY_PARCEL | CATEGORY_TAKEOUT
        val appName: String,
        val title: String,
        val text: String,
        val highPriority: Boolean = true
    )

    /** 一票否决敏感词：验证码、账号安全、银行金融、账单、政务与营销推广。 */
    private val HARD_EXCLUDE_WORDS: List<String> = listOf(
        "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
        "绑定", "解绑", "修改", "注销", "注册", "支付", "付款", "扣款", "收款",
        "转账", "入账", "支出", "余额", "账单", "消费", "充值", "提现", "还款",
        "花呗", "借呗", "白条", "银行", "储蓄卡", "信用卡", "卡号", "信用",
        "贷款", "理财", "基金", "股票", "分期", "额度", "红包", "立减", "优惠",
        "满减", "领券", "抽奖", "寄件券", "快递券", "运费券", "免单", "促销",
        "特惠", "大促", "秒杀", "福利", "积分", "医保", "社保", "税务", "政务",
        "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
        "otp", "passcode", "verification"
    )

    private val AMOUNT_REGEX = Regex(
        "(\\d+(?:\\.\\d{1,2})?\\s*元|[￥¥]\\s*\\d+|(?:rmb|cny|人民币)\\s*\\d+)",
        RegexOption.IGNORE_CASE
    )

    /** 丰巢/菜鸟/外卖柜常见超时保管费说明（剥离后再做金额拦截，避免误杀真实取件/取餐码短信）。 */
    private val OVERDUE_FEE_CLAUSE_RE = Regex(
        "(?:免费保管|超时|超期|逾期|滞留|保管费|存放超)[^。！!；;\n]{0,36}(?:元|封顶)",
        RegexOption.IGNORE_CASE
    )

    /** 取件/开箱/开柜/取餐密码短语（属于取物凭据而非账号登录密码，校验安全词前剥离）。 */
    private val PICKUP_PASSWORD_RE = Regex("(?:取件|取货|提货|开箱|开柜|取餐)密码")

    // ---------- 外卖取餐/送达短信门控 ----------

    private val TAKEOUT_SUBJECT_WORDS: List<String> = listOf(
        "美团外卖", "饿了么", "京东外卖", "京东秒送", "淘宝闪购",
        "外卖柜", "取餐柜", "智能取餐柜", "保温餐柜", "餐柜", "外卖", "餐品", "送餐"
    )

    private val TAKEOUT_ACTION_WORDS: List<String> = listOf(
        "取餐码", "开柜码", "凭码", "已放入", "已放至", "已存入", "已送达",
        "已放门口", "放至门口", "请及时取餐", "请尽快取餐", "待取餐"
    )

    // ---------- 快递取件/出库短信门控 ----------

    /** 真实快递承运商关键词（与运单尾号共同构成有效快递身份，拦截无归属“未知件”提醒短信）。 */
    private val PARCEL_CARRIER_WORDS: List<String> = listOf(
        "中国邮政EMS", "邮政EMS", "中国邮政", "顺丰速运", "顺丰同城", "顺丰",
        "韵达快递", "韵达速递", "韵达", "中通快递", "中通", "圆通速递", "圆通快递", "圆通",
        "申通快递", "申通", "极兔速递", "极兔", "京东快递", "京东物流",
        "德邦快递", "德邦", "百世快递", "天天快递", "跨越速运", "菜鸟速递", "丹鸟", "安能", "宅急送"
    )

    private val PARCEL_STATION_WORDS: List<String> = listOf(
        "菜鸟驿站", "菜鸟裹裹", "丰巢", "兔喜生活", "兔喜驿站", "兔喜", "妈妈驿站",
        "近邻宝", "速递易", "快递柜", "驿站", "代收点", "快递超市", "小兵驿站",
        "包裹", "快件", "快递"
    )

    private val PARCEL_WAYBILL_TAIL_RE = Regex(
        "(?:运单号?|快递单号|单号|尾号)[：:\\s为是]*([A-Za-z0-9]{4,24})",
        RegexOption.IGNORE_CASE
    )

    private val PARCEL_PICKUP_ACTION_WORDS: List<String> = listOf(
        "取件码", "提货码", "取货码", "开柜码", "凭码",
        "待取件", "待提货", "待领取", "已入柜", "已入库", "已放驿站", "已放快递柜",
        "滞留", "请凭", "取件通知", "提货通知"
    )

    private val PARCEL_PICKED_VERIFIED_WORDS: List<String> = listOf(
        "已出库", "出库成功", "已取件", "取件成功", "已从丰巢取出", "已从快递柜取出", "已自提成功", "已成功取出"
    )

    private val PARCEL_NOT_PICKED_WORDS: List<String> = listOf(
        "待取", "待领", "待提", "滞留", "超时", "未取", "请凭", "请及时", "请尽快"
    )

    private val PARCEL_CODE_RE = Regex(
        "(?:(?:取件码|提货码|取货码|开柜码|凭码|取件密码|开箱密码|开柜密码)[：:\\s为是【「\\[(]*([A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){1,3}|[A-Za-z0-9]{3,10})|请凭[\\s【「\\[(]*([A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){1,3}|\\d{4,8}))(?![A-Za-z0-9\\-])",
        RegexOption.IGNORE_CASE
    )

    /**
     * 对短信通知执行本地严苛拦截；放行时保留脱敏后的原始短信标题与正文，不做格式化改写。
     */
    fun extract(title: String, text: String): ExtractedRecord? {
        val cleanTitle = title.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()
        val cleanText = text.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()
        val combined = "$cleanTitle $cleanText".trim()
        if (combined.length < 6) return null

        // 第 1 道门控：验证码、真实交易金额、金融/银行/安全/促销一票否决
        // 先剥离丰巢/菜鸟超时保管费子句与“取件密码/开箱密码”短语，防止误杀正常取件短信
        val combinedForAmount = OVERDUE_FEE_CLAUSE_RE.replace(combined, " ")
        val combinedForWords = PICKUP_PASSWORD_RE.replace(combinedForAmount, " 取件码 ")
        if (Redactor.isVerificationCode(combinedForWords)) return null
        if (AMOUNT_REGEX.containsMatchIn(combinedForAmount)) return null
        val lower = combinedForWords.lowercase()
        if (HARD_EXCLUDE_WORDS.any { lower.contains(it) }) return null

        // 第 2 道门控：外卖取餐/放柜/送达短信 -> 原文脱敏放行
        val hasTakeoutSubject = TAKEOUT_SUBJECT_WORDS.any { lower.contains(it.lowercase()) }
        val hasTakeoutAction = TAKEOUT_ACTION_WORDS.any { lower.contains(it.lowercase()) }
        if (hasTakeoutSubject && hasTakeoutAction) {
            return ExtractedRecord(
                categoryHint = CATEGORY_TAKEOUT,
                appName = "短信·外卖",
                title = Redactor.redactTitle(cleanTitle.ifBlank { "外卖短信" }),
                text = Redactor.redactText(cleanText.ifBlank { cleanTitle }),
                highPriority = true
            )
        }

        // 第 3 道门控：快递取件/出库短信 -> 严苛拒绝无快递公司、无尾号且无取件码的“未知件”短信
        val hasCarrier = PARCEL_CARRIER_WORDS.any { lower.contains(it.lowercase()) }
        val hasWaybillTail = PARCEL_WAYBILL_TAIL_RE.containsMatchIn(combined)
        val hasStationOrParcel = PARCEL_STATION_WORDS.any { lower.contains(it.lowercase()) }
        if (!hasCarrier && !hasStationOrParcel) return null

        val hasExplicitCode = PARCEL_CODE_RE.containsMatchIn(combined)
        val isPickedVerified = PARCEL_PICKED_VERIFIED_WORDS.any { combined.contains(it) } &&
            PARCEL_NOT_PICKED_WORDS.none { combined.contains(it) }
        if (isPickedVerified) {
            // 出库确认短信必须能对应到具体快递公司、运单尾号或取件码，否则直接拦截
            if (!hasCarrier && !hasWaybillTail && !hasExplicitCode) return null
            return ExtractedRecord(
                categoryHint = CATEGORY_PARCEL,
                appName = "短信·快递",
                title = Redactor.redactTitle(cleanTitle.ifBlank { "快递短信" }),
                text = Redactor.redactText(cleanText.ifBlank { cleanTitle }),
                highPriority = false
            )
        }

        val hasPickupAction = hasExplicitCode || PARCEL_PICKUP_ACTION_WORDS.any { combined.contains(it) }
        if (!hasPickupAction) return null
        // 既无快递公司又无运单尾号时，必须带有明确取件码（供云端关联已有包裹；匹配不上由云端丢弃，绝不建未知件）
        if (!hasCarrier && !hasWaybillTail && !hasExplicitCode) return null

        return ExtractedRecord(
            categoryHint = CATEGORY_PARCEL,
            appName = "短信·快递",
            title = Redactor.redactTitle(cleanTitle.ifBlank { "快递短信" }),
            text = Redactor.redactText(cleanText.ifBlank { cleanTitle }),
            highPriority = true
        )
    }
}
