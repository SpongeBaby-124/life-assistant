package com.lifeassistant.collector.data.prefs

import kotlinx.serialization.Serializable

/**
 * 远程配置（GET /v1/config 响应体），同时用于本地缓存。
 */
@Serializable
data class NotificationWhitelist(
    val trip: List<String> = emptyList(),
    val parcel: List<String> = emptyList(),
    val takeout: List<String> = emptyList(),
    val shopping: List<String> = emptyList(),
    val lifestyle: List<String> = emptyList(),
    val health: List<String> = emptyList()
)

/**
 * 通知正向门控与全 App 泛生活兜底配置（由 GET /v1/config 热更新下发）。
 * 若服务器尚未下发新字段，客户端自动回退到本地内置默认词表。
 */
@Serializable
data class NotificationGate(
    val shopping_include: List<String> = emptyList(),
    val takeout_include: List<String> = emptyList(),
    val lifestyle_include: List<String> = emptyList(),
    val shopping_exclude: List<String> = emptyList(),
    val universal_parcel_fallback: Boolean = true,
    val universal_include: List<String> = emptyList()
) {
    fun effectiveShoppingInclude(): List<String> =
        shopping_include.ifEmpty { DEFAULT_SHOPPING_INCLUDE }

    fun effectiveTakeoutInclude(): List<String> =
        takeout_include.ifEmpty { DEFAULT_TAKEOUT_INCLUDE }

    fun effectiveLifestyleInclude(): List<String> =
        lifestyle_include.ifEmpty { DEFAULT_LIFESTYLE_INCLUDE }

    fun effectiveShoppingExclude(): List<String> =
        shopping_exclude.ifEmpty { DEFAULT_SHOPPING_EXCLUDE }

    fun effectiveUniversalInclude(): List<String> =
        universal_include.ifEmpty { DEFAULT_UNIVERSAL_INCLUDE }

    companion object {
        /** 专用外卖/即时配送包名（兼容旧版服务端未下发 takeout 字段前的本地回退）。 */
        val DEFAULT_TAKEOUT_PACKAGES: Set<String> = setOf(
            "com.sankuai.meituan.takeoutnew",
            "me.ele",
            "com.dada.mobile.android"
        )

        val DEFAULT_TAKEOUT_INCLUDE: List<String> = listOf(
            "外卖", "骑手", "配送", "送餐", "送货中", "取货中", "餐品", "接单", "已接单", "备餐", "出餐",
            "制作中", "取餐", "取餐码", "取件码", "开柜码", "外卖柜", "取餐柜", "餐柜", "外卖驿站", "箱门号",
            "正在赶往", "即将送达", "已送达", "已送至", "已放入", "已放至", "已存入", "放门口",
            "预计送达", "距你", "距您", "准时达", "闪购", "秒送", "已取消", "已退款", "自提"
        )

        /** 外卖专用负向词：仅拦纯粹广告/社交互动/金融借贷，绝不把“红包/满减/补贴”当排除词，防止误杀准时宝或满减外卖单。 */
        val DEFAULT_TAKEOUT_EXCLUDE: List<String> = listOf(
            "私信", "评论了你", "赞了你", "点赞", "关注了你", "@了你", "回复了你",
            "新消息", "好友", "粉丝", "直播间", "开播", "抽奖", "签到", "砍一刀",
            "助力", "金币", "猜你喜欢", "好物推荐", "逛一逛", "借钱", "贷款",
            "理财", "分期", "信用卡", "领神券", "神券来袭", "限时抢购", "膨胀神券"
        )

        val DEFAULT_SHOPPING_INCLUDE: List<String> = listOf(
            "快递", "包裹", "快件", "运单", "物流", "取件", "提货码", "驿站", "快递柜",
            "代收点", "丰巢", "菜鸟", "兔喜", "妈妈驿站", "近邻宝", "派送", "派件",
            "揽收", "发货", "签收", "送达", "骑手", "配送", "上门取件", "自提",
            "外卖", "取餐", "取餐码", "开柜码", "外卖柜", "取餐柜", "备餐", "出餐", "接单",
            "退货", "退款", "售后", "换货", "寄回", "尾款", "定金", "预售", "补发",
            "订单", "充电宝", "自动续费"
        )

        val DEFAULT_LIFESTYLE_INCLUDE: List<String> = listOf(
            "出票", "购票", "订票", "车次", "航班", "检票口", "登机口", "值机", "候车",
            "航站楼", "改签", "退票", "晚点", "延误", "入住", "退房", "免费取消", "酒店",
            "房型", "预约", "抢票", "开票", "开抢", "开售", "演出", "演唱会", "音乐节",
            "话剧", "电影", "影院", "放映", "取票码", "选座", "入场", "入园", "门票",
            "景区", "博物馆", "排队", "排号", "等位", "叫号", "订座", "取餐", "取餐码", "挂号",
            "就诊", "诊室", "复诊", "体检", "报告已出", "检验报告", "接种", "政务", "年检",
            "充电宝", "租借", "归还", "自动续费", "即将续费", "即将扣费",
            "顺风车", "接单", "司机", "上车点", "发货", "快递", "包裹",
            "快件", "物流", "运单", "待取件", "待提货", "待领取", "取件", "提货", "取件码", "提货码",
            "运输中", "派送", "派件", "已入柜", "已入库", "滞留", "驿站", "快递柜", "丰巢", "菜鸟",
            "顺丰", "韵达", "中通", "圆通", "申通", "极兔", "京东快递", "签收", "已到达", "已出库"
        )

        val DEFAULT_SHOPPING_EXCLUDE: List<String> = listOf(
            // 社交与聊天
            "私信", "评论了你", "赞了你", "点赞", "关注了你", "@了你", "回复了你",
            "新消息", "好友", "粉丝",
            // 金融与支付
            "支付成功", "付款成功", "扣款", "收款", "转账", "余额", "账单",
            "花呗", "借呗", "白条", "贷款", "还款", "提现", "充值",
            // 营销与广告
            "直播间", "开播", "领券", "优惠券", "满减", "秒杀", "百亿补贴", "红包",
            "签到", "砍一刀", "抽奖", "福利", "限时特惠", "免费领", "免单", "助力",
            "金币", "补贴", "大促", "猜你喜欢", "好物推荐", "上新", "促销", "拼单返现",
            "逛一逛", "特价机票", "酒店优惠", "周边游特惠"
        )

        val DEFAULT_UNIVERSAL_INCLUDE: List<String> = listOf(
            "取件码", "提货码", "凭码", "菜鸟驿站", "兔喜生活", "兔喜驿站", "妈妈驿站",
            "近邻宝", "丰巢", "快递柜", "速递易", "代收点",
            "待取件", "待提货", "待领取", "提货通知", "快递待领", "运单号", "运输中", "已入柜", "已入库",
            "快递已到达", "快递已到", "快件已到", "快件已放", "包裹已到达", "包裹已到", "包裹已放",
            "正在派送", "派件中", "已由快递", "已发货", "已签收", "已揽收", "已出库", "取件成功",
            "上门取件", "骑手已接单", "骑手已取餐", "骑手正在", "已送达",
            "外卖柜", "取餐柜", "取餐码", "开柜码", "商家已接单",
            "取票码", "检票口", "登机口", "免费取消", "入住提醒", "抢票提醒", "即将开抢",
            "开售提醒", "排队提醒", "前方还有", "挂号成功", "就诊提醒", "体检报告", "检查报告",
            "充电宝租借", "租借成功", "归还成功", "自动续费", "即将扣费"
        )
    }
}

/** 服务端按环境开关下发的可选功能标志。 */
@Serializable
data class RemoteFeatures(
    val mi_health: Boolean = false
)

@Serializable
data class RemoteConfig(
    val version: Int = 0,
    val heartbeat_min: Int = 30,
    val mode: String = "full",
    val assistant_name: String = "生活助手",
    val features: RemoteFeatures = RemoteFeatures(),
    val known_wifi_ssids: List<String> = emptyList(),
    val car_bt_names: List<String> = emptyList(),
    val notification_whitelist: NotificationWhitelist = NotificationWhitelist(),
    val notification_gate: NotificationGate = NotificationGate()
) {
    val sharedMode: Boolean get() = mode == "shared"

    val displayAssistantName: String get() = assistant_name.trim().ifBlank { "生活助手" }

    val miHealthEnabled: Boolean get() = features.mi_health

    /** 命中白名单时返回分组名（trip / parcel / takeout / shopping / lifestyle / health），否则 null。 */
    fun categoryFor(packageName: String): String? = when {
        notification_whitelist.trip.contains(packageName) -> "trip"
        notification_whitelist.parcel.contains(packageName) -> "parcel"
        notification_whitelist.takeout.contains(packageName) -> "takeout"
        NotificationGate.DEFAULT_TAKEOUT_PACKAGES.any { it.equals(packageName, ignoreCase = true) } -> "takeout"
        notification_whitelist.shopping.contains(packageName) -> "shopping"
        notification_whitelist.lifestyle.contains(packageName) -> "lifestyle"
        notification_whitelist.health.contains(packageName) -> "health"
        else -> null
    }

    fun whitelistCount(): Int =
        notification_whitelist.trip.size +
            notification_whitelist.parcel.size +
            notification_whitelist.takeout.size +
            notification_whitelist.shopping.size +
            notification_whitelist.lifestyle.size +
            notification_whitelist.health.size
}
