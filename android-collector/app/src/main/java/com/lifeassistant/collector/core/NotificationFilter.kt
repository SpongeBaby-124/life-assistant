package com.lifeassistant.collector.core

import com.lifeassistant.collector.data.prefs.NotificationGate
import com.lifeassistant.collector.data.prefs.RemoteConfig

/**
 * 通知采集四层决策引擎（纯逻辑，无 Android 依赖，便于全场景单元测试）：
 *
 * 1. 绝对硬黑名单（短信/微信/QQ/IM/银行/安全等）：直接丢弃，绝不放行、绝不上云
 *    （短信本地零原文抽码由 NotifyListenerService 独立走 SmsPickupExtractor，不经过本白名单）。
 * 2. 支付宝本地硬编码“超窄快递取件 + 外卖取餐 + 12306/航司出行 + 充电宝/票务续费特例”：
 *    服务器配置永远无法放宽，严禁验证码、登录、银行/支付账单、红包与广告词。
 * 3. 服务器热更新白名单：
 *    - trip / parcel / health：低噪专用 App，通过验证码检查后直接放行；
 *    - takeout：外卖与即时配送专用通道（与购物促销排除词解耦，防止“准时宝红包/满减单”误杀）；
 *    - shopping / lifestyle：购物与本地生活/澎湃智能助理 App，走双向门控（其中综合 App 命中强外卖特征优先分流至 takeout）。
 * 4. 全 App 泛物流/外卖/生活兜底：硬黑名单之外的任意新装/小众 App，强命中履约特征且无负向词即自动捕获。
 */
object NotificationFilter {

    sealed class Decision {
        data class Allow(val categoryHint: String, val label: String) : Decision()
        data class Drop(val reason: String) : Decision()
    }

    /** 综合购物/本地生活 App 中也会承接外卖或自提取餐的包名集合。 */
    private val HYBRID_TAKEOUT_PACKAGES: Set<String> = setOf(
        "com.sankuai.meituan",
        "com.sankuai.meituan.takeoutnew",
        "me.ele",
        "com.dada.mobile.android",
        "com.jingdong.app.mall",
        "com.taobao.taobao",
        "com.wudaokou.hippo",
        "com.yaya.zone",
        "cn.samsclub.app",
        "com.lucky.luckyclient",
        "com.heytea.app",
        "com.yumc.kfcsuperapp",
        "com.mcdonalds.gma.cn",
        "com.starbucks.cn"
    )

    /** 强外卖履约信号词：命中即可把美团/京东/淘宝等综合 App 的通知路由到独立外卖通道。 */
    private val STRONG_TAKEOUT_SIGNALS: List<String> = listOf(
        "外卖", "骑手", "全职骑手", "外卖柜", "取餐柜", "餐柜", "外卖驿站", "箱门号", "取餐码", "开柜码",
        "送餐", "送货中", "取货中", "餐品", "商家已接单", "备餐", "出餐", "骑手已取餐", "骑手已接单",
        "骑手正在", "正在赶往", "即将送达", "商品已送达", "已放门口", "秒送", "闪购"
    )

    /** 外卖/出行/快递实时进度条常驻通知放行信号词（兼容不带 miui.focus.param 的普通进度条通知）。 */
    private val ONGOING_PROGRESS_HINTS: List<String> = listOf(
        "骑手", "外卖", "配送中", "送餐", "备餐", "出餐", "取餐", "距你", "距您",
        "预计送达", "即将送达", "已送达", "外卖柜", "取餐柜",
        "待取件", "派送中", "正在派送", "取件码", "检票口", "登机口", "候车", "发车", "起飞", "顺风车", "司机"
    )

    /** 支付宝本地硬编码强快递特征词（单看即可确定为快递，不可由远程配置修改）。 */
    private val RESTRICTED_PARCEL_INCLUDE_WORDS: List<String> = listOf(
        "取件码", "提货码", "凭码", "菜鸟驿站", "菜鸟裹裹", "兔喜", "妈妈驿站",
        "近邻宝", "快递超市", "丰巢", "快递柜", "速递易", "代收点", "驿站",
        "快递取件", "取件通知", "取件提醒", "待取件", "待提货", "提货通知", "提货提醒",
        "待签收", "取快递", "已入柜", "已入库", "滞留提醒", "已出库", "取件成功",
        "快递已到", "快件已到", "包裹已到", "包裹已放", "快件已放",
        "正在派送", "派件中", "快递员", "上门取件", "已签收",
        "顺丰", "中通", "圆通", "申通", "韵达", "极兔", "京东快递", "京东物流",
        "德邦", "邮政ems", "ems快递", "跨越速运"
    )

    private val RESTRICTED_TAKEOUT_INCLUDE_WORDS: List<String> = listOf(
        "取餐码", "开柜码", "外卖柜", "取餐柜", "餐柜", "骑手已取餐", "骑手已接单", "外卖已送达", "餐品已送达"
    )

    private val PARCEL_SUBJECT_WORDS: List<String> = listOf(
        "快递", "快件", "包裹", "运单", "物流", "菜鸟"
    )

    private val PARCEL_ACTION_WORDS: List<String> = listOf(
        "取件", "提货", "领取", "待取", "待领", "待提", "待签", "签收",
        "派送", "派件", "揽收", "入柜", "入库", "出库", "到达", "已到", "已放",
        "已寄", "发出", "发货", "运输", "在途", "滞留", "超时", "退回",
        "通知", "提醒", "动态", "更新"
    )

    private val RESTRICTED_TRIP_SOURCE_WORDS: List<String> = listOf(
        "12306", "铁路12306", "检票口", "登机口", "航站楼", "候车室", "航班", "值机",
        "国航", "中国国航", "东航", "东方航空", "南航", "南方航空", "海航", "海南航空",
        "厦航", "厦门航空", "深航", "深圳航空", "川航", "四川航空", "吉祥航空",
        "春秋航空", "山东航空", "航旅纵横", "列车", "高铁", "动车"
    )

    private val RESTRICTED_TRIP_DETAIL_WORDS: List<String> = listOf(
        "检票口", "登机口", "候车室", "航站楼", "车厢", "座号", "乘车", "值机",
        "购票成功", "出票成功", "改签成功", "退票成功", "晚点", "延误", "停运", "取消通知", "起飞", "发车"
    )

    private val TRAIN_NO_REGEX = Regex("(?<![A-Za-z0-9])[GDCZTKLY]\\d{1,4}(?!\\d)")

    private val FLIGHT_NO_REGEX = Regex(
        "(?<![A-Za-z0-9])(CA|MU|CZ|HU|MF|ZH|3U|HO|9C|SC|FM|KN|GS|EU|TV|JD|PN|8L|G5|KY|NS|GJ|QW|DR|DZ|BK|JR|OQ|UQ|RY|AQ|9H|LT|Y8|GX|GT)\\d{3,4}(?!\\d)",
        RegexOption.IGNORE_CASE
    )

    private val RESTRICTED_PARCEL_EXCLUDE_WORDS: List<String> = listOf(
        "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
        "绑定", "解绑", "修改", "支付", "付款", "扣款", "收款", "转账", "余额",
        "账单", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条", "银行",
        "尾号", "卡号", "信用", "贷款", "理财", "基金", "股票", "红包", "立减",
        "优惠", "满减", "领券", "抽奖", "寄件券", "快递券", "运费券", "免单",
        "促销", "特惠", "大促", "秒杀", "福利", "积分", "蚂蚁森林", "庄园", "农场",
        "医保", "社保", "税务", "政务",
        "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
        "otp", "passcode", "verification"
    )

    private val RESTRICTED_TRIP_EXCLUDE_WORDS: List<String> = listOf(
        "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
        "绑定", "解绑", "付款", "支付", "支付成功", "免密", "实付", "扣款", "扣费", "收款", "转账", "余额",
        "账单", "支出", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条",
        "银行", "储蓄卡", "信用卡", "尾号", "卡号", "贷款", "理财", "基金", "股票",
        "红包", "立减", "优惠", "满减", "领券", "抽奖", "特价机票", "酒店优惠", "大促", "秒杀",
        "医保", "社保", "税务", "政务", "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
        "otp", "passcode", "verification"
    )

    private val RESTRICTED_LIFE_INCLUDE_WORDS: List<String> = listOf(
        "取票码", "演出", "演唱会", "音乐节", "话剧", "影院", "电影票", "大麦", "猫眼",
        "淘票票", "秀动", "纷玩岛", "入园", "景区预约", "博物馆预约",
        "挂号成功", "预约挂号", "就诊", "门诊", "诊室", "体检", "检查报告", "检验报告", "接种",
        "入住", "免费取消", "携程", "同程", "飞猪", "去哪儿", "华住", "亚朵",
        "自动续费", "即将续费", "即将扣费", "充电宝"
    )

    private val RESTRICTED_LIFE_EXCLUDE_WORDS: List<String> = listOf(
        "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
        "绑定", "解绑", "付款", "支付", "支付成功", "免密", "实付", "扣款", "扣费成功", "已扣费", "收款", "转账", "余额",
        "账单", "支出", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条",
        "银行", "储蓄卡", "信用卡", "尾号", "卡号", "贷款", "理财", "基金", "股票",
        "红包", "立减", "优惠", "满减", "领券", "抽奖", "特价", "大促", "秒杀",
        "话费", "流量", "欠费", "otp", "passcode", "verification"
    )

    /** 专用白名单（trip / parcel / health）的基础金融、账号安全与营销排除词，防止账单/签到/促销穿透。 */
    private val WHITELIST_SENSITIVE_EXCLUDE_WORDS: List<String> = listOf(
        "登录成功", "异地登录", "新设备登录", "授权登录", "实名认证", "密码修改", "重置密码",
        "支付密码", "登录密码", "付款成功", "支付成功", "扣费成功", "已扣费", "免密支付",
        "转账", "提现", "还款", "花呗", "借呗", "白条", "信用卡", "储蓄卡", "银行卡",
        "理财", "基金", "股票", "贷款", "额度", "otp", "passcode",
        "里程签到", "签到提醒", "抢购提醒", "门票促销", "促销中", "立即抢购", "百元好礼",
        "优惠资格", "速来领取", "商品未付款将失效"
    )

    /** 快递柜“取件密码/开箱密码”替换正则，避免安全词检查误杀合法取件密码。 */
    private val PICKUP_PASSWORD_RE = Regex("(取件|取货|提货|开箱|开柜|取餐)密码")

    private val UNIVERSAL_TAKEOUT_HINTS: List<String> = listOf(
        "外卖柜", "取餐柜", "餐柜", "取餐码", "开柜码", "骑手已接单", "骑手已取餐", "骑手正在", "商家已接单"
    )

    private val UNIVERSAL_LIFESTYLE_HINTS: List<String> = listOf(
        "取票码", "检票口", "登机口", "免费取消", "入住提醒", "抢票提醒", "即将开抢",
        "开售提醒", "排队提醒", "前方还有", "挂号成功", "就诊提醒", "体检报告", "检查报告",
        "充电宝", "租借成功", "归还成功", "自动续费", "即将扣费"
    )

    private val AMOUNT_REGEX = Regex(
        "(\\d+(?:\\.\\d{1,2})?\\s*元|[￥¥]\\s*\\d+|(?:rmb|cny|人民币)\\s*\\d+)",
        RegexOption.IGNORE_CASE
    )

    /** 对一条通知执行四层门控判定。 */
    fun evaluate(
        packageName: String,
        title: String,
        text: String,
        config: RemoteConfig
    ): Decision {
        // 第 1 层：绝对硬黑名单（短信/微信/QQ/钉钉/飞书/银行/系统安全）
        if (HardBlacklist.isAbsolutelyBlocked(packageName)) {
            return Decision.Drop("hard_blacklist")
        }

        val combined = "$title $text"
        val lower = combined.lowercase()

        // 第 2 层：支付宝本地硬编码超窄特例（快递取件 + 外卖取餐 + 12306/航司出行 + 票务续费）
        if (HardBlacklist.isRestrictedParcelOnly(packageName)) {
            return evaluateRestrictedMessage(combined, lower)
        }

        // 第 3 层：服务器热更新白名单（trip / parcel / takeout / health / shopping / lifestyle）
        val category = config.categoryFor(packageName)
            ?: if (packageName.equals("com.miui.personalassistant", ignoreCase = true)) "lifestyle" else null
        if (category != null) {
            if (Redactor.isVerificationCode(combined)) {
                return Decision.Drop("verification_code")
            }
            // 专用外卖渠道：独立排除词与正向词，免受购物促销排除词（如红包/满减）误杀
            if (category == "takeout") {
                return evaluateTakeout(lower, config)
            }
            // 综合购物/本地生活 App（美团、京东、淘宝、瑞幸等）若命中强外卖/取餐特征，优先分流至外卖通道
            if ((category == "shopping" || category == "lifestyle") &&
                HYBRID_TAKEOUT_PACKAGES.any { it.equals(packageName, ignoreCase = true) } &&
                matchesAny(lower, STRONG_TAKEOUT_SIGNALS)
            ) {
                val takeoutDecision = evaluateTakeout(lower, config)
                if (takeoutDecision is Decision.Allow) {
                    return takeoutDecision
                }
            }
            if (category == "shopping") {
                val gate = config.notification_gate
                if (matchesAny(lower, gate.effectiveShoppingExclude()) ||
                    matchesAny(lower, listOf("优惠资格", "速来领取", "商品未付款将失效", "优惠，到手"))
                ) {
                    return Decision.Drop("shopping_excluded")
                }
                if (!matchesAny(lower, gate.effectiveShoppingInclude())) {
                    return Decision.Drop("shopping_no_match")
                }
                return Decision.Allow("shopping", "购物物流")
            }
            if (category == "lifestyle") {
                val gate = config.notification_gate
                if (matchesAny(lower, gate.effectiveShoppingExclude())) {
                    return Decision.Drop("lifestyle_excluded")
                }
                if (!matchesAny(lower, gate.effectiveLifestyleInclude())) {
                    return Decision.Drop("lifestyle_no_match")
                }
                return Decision.Allow("lifestyle", "票务生活")
            }
            val sanitizedLower = PICKUP_PASSWORD_RE.replace(lower, "取件码")
            if (matchesAny(sanitizedLower, WHITELIST_SENSITIVE_EXCLUDE_WORDS)) {
                return Decision.Drop("whitelist_sensitive_excluded")
            }
            val label = when (category) {
                "trip" -> "出行白名单"
                "parcel" -> "快递白名单"
                "health" -> "健康白名单"
                else -> "白名单"
            }
            return Decision.Allow(category, label)
        }

        // 第 4 层：全 App 泛物流 / 外卖 / 强生活履约兜底
        val gate = config.notification_gate
        if (!gate.universal_parcel_fallback) {
            return Decision.Drop("not_in_whitelist")
        }
        if (Redactor.isVerificationCode(combined)) {
            return Decision.Drop("verification_code")
        }
        if (matchesAny(lower, UNIVERSAL_TAKEOUT_HINTS) &&
            !matchesAny(lower, NotificationGate.DEFAULT_TAKEOUT_EXCLUDE)
        ) {
            return Decision.Allow("takeout", "全App外卖兜底")
        }
        if (matchesAny(lower, gate.effectiveShoppingExclude())) {
            return Decision.Drop("universal_excluded")
        }
        if (matchesAny(lower, gate.effectiveUniversalInclude()) || matchesParcelSemantics(lower)) {
            val isLife = matchesAny(lower, UNIVERSAL_LIFESTYLE_HINTS)
            return if (isLife) {
                Decision.Allow("lifestyle", "全App生活兜底")
            } else {
                Decision.Allow("parcel", "全App物流兜底")
            }
        }
        return Decision.Drop("not_in_whitelist")
    }

    /**
     * 判断一条非焦点常驻/进度条通知（FLAG_ONGOING_EVENT 或 EXTRA_PROGRESS_MAX > 0）是否属于
     * 外卖/出行/快递实时履约进度条，允许其穿过普通常驻拦截屏障。
     */
    fun shouldAllowOngoingProgress(
        packageName: String,
        title: String,
        text: String,
        config: RemoteConfig
    ): Boolean {
        if (HardBlacklist.isAbsolutelyBlocked(packageName)) return false
        val cat = config.categoryFor(packageName)
        val eligible = cat in setOf("takeout", "trip", "parcel") ||
            HYBRID_TAKEOUT_PACKAGES.any { it.equals(packageName, ignoreCase = true) }
        if (!eligible) return false
        val lower = "$title $text".lowercase()
        return matchesAny(lower, ONGOING_PROGRESS_HINTS)
    }

    /**
     * 判断一条已入队通知是否属于“高时效关键履约事件”，应触发 15 秒防抖即时上传（不等 30 分钟整点）：
     * - 短信提取的取件码 / 取餐码；
     * - 外卖已送达 / 放外卖柜 / 取餐码 / 已取消；
     * - 快递带取件码或待取件提醒；
     * - 高铁 / 航班检票口、登机口、延误晚点或取消；
     * - 共享充电宝租借或归还。
     */
    fun isHighPriorityFulfillment(categoryHint: String, title: String, text: String): Boolean {
        val combined = "$title $text"
        if (categoryHint == SmsPickupExtractor.CATEGORY_PARCEL ||
            categoryHint == SmsPickupExtractor.CATEGORY_TAKEOUT
        ) {
            return !combined.contains("已出库") && !combined.contains("取件成功") && !combined.contains("已从丰巢取出")
        }
        if (categoryHint == "takeout") {
            return TakeoutStageTracker.isHighPriorityStage(title, text)
        }
        if (categoryHint in setOf("parcel", "parcel_restricted", "shopping")) {
            val isDeliveredFinal = combined.contains("已送达") &&
                !combined.contains("预计") &&
                !combined.contains("即将送达") &&
                !combined.contains("将送达")
            return combined.contains("取件码") ||
                combined.contains("提货码") ||
                combined.contains("开柜码") ||
                combined.contains("待取件") ||
                combined.contains("已入柜") ||
                combined.contains("已放驿站") ||
                combined.contains("外卖驿站") ||
                combined.contains("箱门号") ||
                combined.contains("滞留") ||
                combined.contains("已签收") ||
                combined.contains("已出库") ||
                combined.contains("取件成功") ||
                isDeliveredFinal
        }
        if (categoryHint in setOf("trip", "trip_restricted")) {
            return combined.contains("检票口") ||
                combined.contains("登机口") ||
                combined.contains("晚点") ||
                combined.contains("延误") ||
                combined.contains("停运") ||
                combined.contains("改签") ||
                combined.contains("取消")
        }
        if (categoryHint in setOf("lifestyle", "life_restricted")) {
            return combined.contains("取餐码") ||
                combined.contains("充电宝") ||
                combined.contains("检票口") ||
                combined.contains("登机口") ||
                combined.contains("叫号") ||
                combined.contains("即将开抢")
        }
        return false
    }

    private fun evaluateTakeout(lower: String, config: RemoteConfig): Decision {
        if (matchesAny(lower, NotificationGate.DEFAULT_TAKEOUT_EXCLUDE)) {
            return Decision.Drop("takeout_excluded")
        }
        if (!matchesAny(lower, config.notification_gate.effectiveTakeoutInclude())) {
            return Decision.Drop("takeout_no_match")
        }
        return Decision.Allow("takeout", "外卖履约")
    }

    /** 本地硬编码校验支付宝通知是否严格为纯快递取件/提货、外卖取餐、12306/航司出行或票务挂号续费预警通知。 */
    private fun evaluateRestrictedMessage(combined: String, lower: String): Decision {
        if (Redactor.isVerificationCode(combined)) {
            return Decision.Drop("verification_code")
        }

        // 0) 外卖取餐/外卖柜特例（支付宝内美团/饿了么/丰巢餐柜小程序提醒）
        if (!AMOUNT_REGEX.containsMatchIn(combined) &&
            !matchesAny(lower, RESTRICTED_PARCEL_EXCLUDE_WORDS) &&
            matchesAny(lower, RESTRICTED_TAKEOUT_INCLUDE_WORDS)
        ) {
            return Decision.Allow("takeout", "外卖取餐特例")
        }

        // 1) 纯快递取件/提货特例：严禁金额、金融、账单、福利营销与验证码词
        if (!AMOUNT_REGEX.containsMatchIn(combined) &&
            !matchesAny(lower, RESTRICTED_PARCEL_EXCLUDE_WORDS) &&
            (matchesAny(lower, RESTRICTED_PARCEL_INCLUDE_WORDS) || matchesParcelSemantics(lower))
        ) {
            return Decision.Allow("parcel_restricted", "快递取件特例")
        }

        // 2) 12306 / 航司出行特例
        if (!matchesAny(lower, RESTRICTED_TRIP_EXCLUDE_WORDS) &&
            matchesAny(lower, RESTRICTED_TRIP_SOURCE_WORDS) &&
            hasTripDetail(combined, lower)
        ) {
            return Decision.Allow("trip_restricted", "出行通知特例")
        }

        // 3) 票务 / 演出 / 酒店 / 就医挂号 / 自动续费 / 充电宝特例
        if (!matchesAny(lower, RESTRICTED_LIFE_EXCLUDE_WORDS) &&
            matchesAny(lower, RESTRICTED_LIFE_INCLUDE_WORDS)
        ) {
            return Decision.Allow("life_restricted", "票务生活特例")
        }

        return Decision.Drop("restricted_blocked")
    }

    private fun matchesParcelSemantics(lower: String): Boolean =
        matchesAny(lower, PARCEL_SUBJECT_WORDS) && matchesAny(lower, PARCEL_ACTION_WORDS)

    private fun hasTripDetail(combined: String, lower: String): Boolean =
        TRAIN_NO_REGEX.containsMatchIn(combined) ||
            FLIGHT_NO_REGEX.containsMatchIn(combined) ||
            matchesAny(lower, RESTRICTED_TRIP_DETAIL_WORDS)

    private fun matchesAny(lowerText: String, keywords: List<String>): Boolean =
        keywords.any { kw -> kw.isNotBlank() && lowerText.contains(kw.lowercase()) }
}
