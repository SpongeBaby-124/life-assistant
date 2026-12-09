package com.lifeassistant.collector

import com.lifeassistant.collector.core.NotificationFilter
import com.lifeassistant.collector.data.prefs.NotificationGate
import com.lifeassistant.collector.data.prefs.NotificationWhitelist
import com.lifeassistant.collector.data.prefs.RemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {

    private val defaultConfig = RemoteConfig(
        version = 3,
        notification_whitelist = NotificationWhitelist(
            trip = listOf("com.MobileTicket"),
            parcel = listOf("com.cainiao.wireless", "com.sf.activity"),
            takeout = listOf("com.sankuai.meituan.takeoutnew", "me.ele"),
            shopping = listOf(
                "com.taobao.taobao",
                "com.jingdong.app.mall",
                "com.xunmeng.pinduoduo",
                "com.ss.android.ugc.aweme",
                "com.shizhuang.duapp",
                "com.xingin.xhs",
                "com.taobao.idlefish",
                "com.sankuai.meituan"
            ),
            lifestyle = listOf(
                "ctrip.android.view",
                "com.tongcheng.android",
                "cn.damai",
                "com.sankuai.movie",
                "com.dianping.v1",
                "com.miui.personalassistant",
                "com.android.calendar"
            ),
            health = listOf("com.mi.health")
        ),
        notification_gate = NotificationGate(universal_parcel_fallback = true)
    )

    @Test
    fun `短信微信QQ银行即使含取件码或被塞进白名单也绝对拦截`() {
        val maliciousConfig = defaultConfig.copy(
            notification_whitelist = defaultConfig.notification_whitelist.copy(
                parcel = listOf("com.tencent.mm", "com.tencent.mobileqq", "com.icbc", "com.android.mms", "com.miui.mms")
            )
        )
        listOf(
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.icbc",
            "com.example.mybank",
            "com.android.mms",
            "com.miui.mms",
            "com.google.android.apps.messaging",
            "com.android.messaging"
        ).forEach { pkg ->
            val d = NotificationFilter.evaluate(
                packageName = pkg,
                title = "菜鸟驿站",
                text = "您的圆通包裹已到达阳光花园南门菜鸟驿站，取件码 28-3-1024",
                config = maliciousConfig
            )
            assertTrue("$pkg 应被绝对硬拦截", d is NotificationFilter.Decision.Drop)
        }
    }

    @Test
    fun `支付宝纯快递取件与出行和充电宝特例放行且金融账单严格拦截`() {
        val dAlipayParcel = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "快递通知",
            text = "你的顺丰快件已放至丰巢快递柜，取件码 852410",
            config = defaultConfig
        )
        assertTrue(dAlipayParcel is NotificationFilter.Decision.Allow)
        assertEquals("parcel_restricted", (dAlipayParcel as NotificationFilter.Decision.Allow).categoryHint)

        val dAlipayTrip = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "铁路12306行程提醒",
            text = "您购买的G123次列车10:20发车，检票口B12",
            config = defaultConfig
        )
        assertTrue(dAlipayTrip is NotificationFilter.Decision.Allow)
        assertEquals("trip_restricted", (dAlipayTrip as NotificationFilter.Decision.Allow).categoryHint)

        val dAlipayPb = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "怪兽充电宝",
            text = "充电宝租借成功，请使用完毕后及时归还",
            config = defaultConfig
        )
        assertTrue(dAlipayPb is NotificationFilter.Decision.Allow)
        assertEquals("life_restricted", (dAlipayPb as NotificationFilter.Decision.Allow).categoryHint)

        val blockedCases = listOf(
            Triple("com.eg.android.AlipayGphone", "菜鸟驿站", "你向菜鸟驿站付款 12.00元"),
            Triple("com.eg.android.AlipayGphone", "支付宝", "花呗本月账单已出，应还 1234.56 元"),
            Triple("com.eg.android.AlipayGphone", "余额宝", "昨日收益到账 ¥1.25"),
            Triple("com.eg.android.AlipayGphone", "支付宝", "你向中国铁路网络有限公司付款 553.00元"),
            Triple("com.eg.android.AlipayGphone", "安全中心", "您的登录验证码为 492817，5分钟内有效")
        )
        blockedCases.forEach { (pkg, title, text) ->
            val d = NotificationFilter.evaluate(pkg, title, text, defaultConfig)
            assertTrue("应拦截 [$pkg] $title - $text", d is NotificationFilter.Decision.Drop)
        }
    }

    @Test
    fun `即使服务器把支付宝或短信放进白名单也不能绕过本地防线`() {
        val maliciousConfig = defaultConfig.copy(
            notification_whitelist = defaultConfig.notification_whitelist.copy(
                parcel = listOf("com.eg.android.AlipayGphone", "com.android.mms")
            )
        )
        val d = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "收款通知",
            text = "收到转账 200.00元",
            config = maliciousConfig
        )
        assertTrue(d is NotificationFilter.Decision.Drop)

        val dSms = NotificationFilter.evaluate(
            packageName = "com.android.mms",
            title = "铁路12306",
            text = "您购买的G123次列车10:20发车，检票口B12",
            config = maliciousConfig
        )
        assertTrue(dSms is NotificationFilter.Decision.Drop)
    }

    @Test
    fun `澎湃智能助理与小米运动健康通知精准放行并拦截广告`() {
        val assistantParcel = NotificationFilter.evaluate(
            packageName = "com.miui.personalassistant",
            title = "待取件",
            text = "圆通包裹已到达南门菜鸟驿站，取件码 28-3-1024",
            config = defaultConfig
        )
        assertTrue(assistantParcel is NotificationFilter.Decision.Allow)
        assertEquals("lifestyle", (assistantParcel as NotificationFilter.Decision.Allow).categoryHint)

        val assistantTrip = NotificationFilter.evaluate(
            packageName = "com.miui.personalassistant",
            title = "高铁出行",
            text = "G123 南京南-北京南 检票口 B12 候车",
            config = defaultConfig
        )
        assertTrue(assistantTrip is NotificationFilter.Decision.Allow)

        val assistantAd = NotificationFilter.evaluate(
            packageName = "com.miui.personalassistant",
            title = "每日福利",
            text = "领券满减限时特惠大促",
            config = defaultConfig
        )
        assertTrue(assistantAd is NotificationFilter.Decision.Drop)

        val miHealthAlert = NotificationFilter.evaluate(
            packageName = "com.mi.health",
            title = "心率异常预警",
            text = "静息心率连续 10 分钟高于 110 次/分，请注意休息",
            config = defaultConfig
        )
        assertTrue(miHealthAlert is NotificationFilter.Decision.Allow)
        assertEquals("health", (miHealthAlert as NotificationFilter.Decision.Allow).categoryHint)
    }

    @Test
    fun `国内主流购物App物流与订单履约通知放行`() {
        val allowCases = listOf(
            Triple("com.taobao.taobao", "淘宝物流", "您购买的耳机已发货，圆通快递已揽收"),
            Triple("com.jingdong.app.mall", "京东物流", "您的包裹正在派送中，请保持电话畅通"),
            Triple("com.xunmeng.pinduoduo", "拼多多", "您的快件已到达菜鸟驿站，请及时取件"),
            Triple("com.ss.android.ugc.aweme", "抖音商城", "您的订单已由极兔速递签收"),
            Triple("com.shizhuang.duapp", "得物", "您购买的球鞋已通过鉴别并已发货"),
            Triple("com.taobao.taobao", "预售提醒", "您收藏的预售商品今晚 20:00 开始付尾款"),
            Triple("com.xingin.xhs", "售后进度", "您的退货退款申请已通过，请按地址寄回")
        )
        allowCases.forEach { (pkg, title, text) ->
            val d = NotificationFilter.evaluate(pkg, title, text, defaultConfig)
            assertTrue("应放行 [$pkg] $title - $text", d is NotificationFilter.Decision.Allow)
            assertEquals("shopping", (d as NotificationFilter.Decision.Allow).categoryHint)
        }
    }

    @Test
    fun `购物App的私信聊天点赞与营销广告全部拦截`() {
        val dropCases = listOf(
            Triple("com.ss.android.ugc.aweme", "抖音", "张三给你发来一条私信：你快递到了吗"),
            Triple("com.xingin.xhs", "小红书", "李四评论了你的笔记：这个快递包装好好看"),
            Triple("com.taobao.idlefish", "闲鱼", "买家发来新消息：包邮吗"),
            Triple("com.taobao.taobao", "淘宝", "你关注的主播正在直播间发放限时特惠领券"),
            Triple("com.xunmeng.pinduoduo", "拼多多", "现金红包待领取，砍一刀免费领好物"),
            Triple("com.shizhuang.duapp", "得物", "限量球鞋今日开抢，领券满减立省 200"),
            Triple("com.jingdong.app.mall", "京东", "白条账单提醒，请按时还款")
        )
        dropCases.forEach { (pkg, title, text) ->
            val d = NotificationFilter.evaluate(pkg, title, text, defaultConfig)
            assertTrue("应拦截 [$pkg] $title - $text", d is NotificationFilter.Decision.Drop)
        }
    }

    @Test
    fun `全App泛物流兜底可捕获未列入名单的小众购物App且不误抓普通App`() {
        val unknownMallAllow = NotificationFilter.evaluate(
            packageName = "com.brand.unknownmall",
            title = "发货通知",
            text = "您的包裹已到达丰巢快递柜，取件码 991822",
            config = defaultConfig
        )
        assertTrue(unknownMallAllow is NotificationFilter.Decision.Allow)
        assertEquals("parcel", (unknownMallAllow as NotificationFilter.Decision.Allow).categoryHint)

        val unknownMallAd = NotificationFilter.evaluate(
            packageName = "com.brand.unknownmall",
            title = "大促福利",
            text = "已发货好物限时特惠领券",
            config = defaultConfig
        )
        assertTrue(unknownMallAd is NotificationFilter.Decision.Drop)

        val newsApp = NotificationFilter.evaluate(
            packageName = "com.example.news",
            title = "热点快讯",
            text = "某科技公司今日发布季度财报",
            config = defaultConfig
        )
        assertTrue(newsApp is NotificationFilter.Decision.Drop)

        // 关闭兜底时，未列入名单的 App 不再捕获
        val disabledFallbackConfig = defaultConfig.copy(
            notification_gate = NotificationGate(universal_parcel_fallback = false)
        )
        val afterDisable = NotificationFilter.evaluate(
            packageName = "com.brand.unknownmall",
            title = "发货通知",
            text = "您的包裹已到达丰巢快递柜，取件码 991822",
            config = disabledFallbackConfig
        )
        assertTrue(afterDisable is NotificationFilter.Decision.Drop)
    }

    @Test
    fun `携程同程大麦猫眼点评走生活正向门控且屏蔽特惠广告`() {
        val allowCases = listOf(
            Triple("ctrip.android.view", "酒店预订确认", "南京新街口亚朵酒店12月12日入住，当日18:00前免费取消"),
            Triple("com.tongcheng.android", "出票成功", "您预订的G123次高铁已出票，检票口B12"),
            Triple("cn.damai", "抢票提醒", "您预约的演唱会将于今日12:18开抢，请提前准备"),
            Triple("com.sankuai.movie", "观影提醒", "今晚19:30电影放映，取票码 884210"),
            Triple("com.dianping.v1", "排队提醒", "海底捞排队中，前方还有3桌即将叫号")
        )
        allowCases.forEach { (pkg, title, text) ->
            val d = NotificationFilter.evaluate(pkg, title, text, defaultConfig)
            assertTrue("应放行 [$pkg] $title - $text", d is NotificationFilter.Decision.Allow)
            assertEquals("lifestyle", (d as NotificationFilter.Decision.Allow).categoryHint)
        }

        val dropCases = listOf(
            Triple("ctrip.android.view", "周末去哪玩", "特价机票与酒店优惠大促来袭，领券立减"),
            Triple("cn.damai", "演出推荐", "热门剧目限时特惠领券满减"),
            Triple("com.dianping.v1", "互动消息", "小红赞了你的评价并关注了你")
        )
        dropCases.forEach { (pkg, title, text) ->
            val d = NotificationFilter.evaluate(pkg, title, text, defaultConfig)
            assertTrue("应拦截 [$pkg] $title - $text", d is NotificationFilter.Decision.Drop)
        }
    }

    @Test
    fun `短信演出挂号彻底拦截而支付宝续费特例与全App充电宝兜底放行`() {
        val damaiSms = NotificationFilter.evaluate(
            packageName = "com.android.mms",
            title = "大麦网",
            text = "购票成功！您购买的演唱会12月20日19:30奥体中心，请携带身份证入场。",
            config = defaultConfig
        )
        assertTrue(damaiSms is NotificationFilter.Decision.Drop)

        val hospitalSms = NotificationFilter.evaluate(
            packageName = "com.miui.mms",
            title = "鼓楼医院",
            text = "挂号成功：12月8日08:30内科门诊3诊室，请携带医保卡候诊。",
            config = defaultConfig
        )
        assertTrue(hospitalSms is NotificationFilter.Decision.Drop)

        val alipayRenew = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "自动续费提醒",
            text = "您的视频VIP会员将于3天后自动续费，如需取消请前往管理。",
            config = defaultConfig
        )
        assertTrue(alipayRenew is NotificationFilter.Decision.Allow)
        assertEquals("life_restricted", (alipayRenew as NotificationFilter.Decision.Allow).categoryHint)

        val alipayDamaiPay = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "支付宝",
            text = "你向大麦网付款 680.00元",
            config = defaultConfig
        )
        assertTrue(alipayDamaiPay is NotificationFilter.Decision.Drop)

        // 未列白名单的共享充电宝 App 通过全 App 泛生活兜底捕获
        val pbUnknown = NotificationFilter.evaluate(
            packageName = "com.monster.powerbank",
            title = "租借成功",
            text = "充电宝租借成功，请使用完毕后及时归还",
            config = defaultConfig
        )
        assertTrue(pbUnknown is NotificationFilter.Decision.Allow)
        assertEquals("lifestyle", (pbUnknown as NotificationFilter.Decision.Allow).categoryHint)
    }

    @Test
    fun `hyperos personalassistant parcel allowed even on legacy server config while ads blocked`() {
        // 模拟服务端还是旧版白名单（未含 com.miui.personalassistant）
        val legacyConfig = defaultConfig
        val parcel = NotificationFilter.evaluate(
            packageName = "com.miui.personalassistant",
            title = "韵达快递 · 待取件",
            text = "运单号尾号5427已到达，请及时取件",
            config = legacyConfig
        )
        assertTrue(parcel is NotificationFilter.Decision.Allow)
        assertEquals("lifestyle", (parcel as NotificationFilter.Decision.Allow).categoryHint)

        val ad = NotificationFilter.evaluate(
            packageName = "com.miui.personalassistant",
            title = "限时特惠",
            text = "领取大额优惠券立享满减",
            config = legacyConfig
        )
        assertTrue(ad is NotificationFilter.Decision.Drop)
    }

    @Test
    fun `alipay concise parcel pickup and pickup-delivery variants allowed while perk and promo blocked`() {
        val allowed = listOf(
            "快递取件通知" to "你有快递待领取，点击查看详情>>>",
            "包裹待提货通知" to "你有 1 个包裹待提货，请及时前往领取",
            "包裹状态更新" to "您的快件已入库超时，请尽快取走",
            "物流提醒" to "您有快件正在在途运输，预计今日送达"
        )
        allowed.forEach { (title, text) ->
            val d = NotificationFilter.evaluate(
                packageName = "com.eg.android.AlipayGphone",
                title = title,
                text = text,
                config = defaultConfig
            )
            assertTrue("应放行支付宝纯快递通知: $title / $text", d is NotificationFilter.Decision.Allow)
            assertEquals("parcel_restricted", (d as NotificationFilter.Decision.Allow).categoryHint)
        }

        // 绝不误放支付宝福利、蚂蚁森林、寄件优惠券、扣款账单
        val blocked = listOf(
            "蚂蚁森林" to "你有绿色能量待领取，点击查看详情>>>",
            "菜鸟寄件福利" to "领寄件券立减 5 元，寄快递限时特惠",
            "快递运费账单" to "你向顺丰速运付款 18.00 元",
            "支付宝会员" to "你有 100 积分待领取，点击查看"
        )
        blocked.forEach { (title, text) ->
            val d = NotificationFilter.evaluate(
                packageName = "com.eg.android.AlipayGphone",
                title = title,
                text = text,
                config = defaultConfig
            )
            assertTrue("应严格拦截支付宝非快递/营销通知: $title / $text", d is NotificationFilter.Decision.Drop)
        }

        // 全 App 兜底也能直接通过双因子语义捕获未知小众 App 的“包裹待提货通知”
        val unknownAppPickup = NotificationFilter.evaluate(
            packageName = "com.custom.campus.locker",
            title = "包裹待提货通知",
            text = "您的包裹已入柜，请及时前往领取",
            config = defaultConfig
        )
        assertTrue(unknownAppPickup is NotificationFilter.Decision.Allow)
        assertEquals("parcel", (unknownAppPickup as NotificationFilter.Decision.Allow).categoryHint)
    }

    @Test
    fun `外卖独立通道免受红包满减误杀且正确识别进度条放行与高时效快传`() {
        val mtTakeout = NotificationFilter.evaluate(
            packageName = "com.sankuai.meituan.takeoutnew",
            title = "美团外卖",
            text = "您的满减外卖已接单，商家正在备餐，超时享准时宝红包赔付",
            config = defaultConfig
        )
        assertTrue(mtTakeout is NotificationFilter.Decision.Allow)
        assertEquals("takeout", (mtTakeout as NotificationFilter.Decision.Allow).categoryHint)

        val mtHybrid = NotificationFilter.evaluate(
            packageName = "com.sankuai.meituan",
            title = "美团",
            text = "骑手已将您的餐品放入1号外卖柜，取餐码 8421",
            config = defaultConfig
        )
        assertTrue(mtHybrid is NotificationFilter.Decision.Allow)
        assertEquals("takeout", (mtHybrid as NotificationFilter.Decision.Allow).categoryHint)

        val mtAd = NotificationFilter.evaluate(
            packageName = "com.sankuai.meituan.takeoutnew",
            title = "神券来袭",
            text = "领神券限时抢购抽奖赢好礼",
            config = defaultConfig
        )
        assertTrue(mtAd is NotificationFilter.Decision.Drop)

        // 外卖常驻进度条放行，普通下载进度条拦截
        assertTrue(
            NotificationFilter.shouldAllowOngoingProgress(
                "me.ele", "饿了么", "骑手正在送餐，距你500m", defaultConfig
            )
        )
        assertFalse(
            NotificationFilter.shouldAllowOngoingProgress(
                "com.android.providers.downloads", "系统更新", "正在下载 60%", defaultConfig
            )
        )

        // 高时效快传判定
        assertTrue(NotificationFilter.isHighPriorityFulfillment("takeout", "美团外卖", "餐品已放入1号外卖柜，取餐码 8421"))
        assertFalse(NotificationFilter.isHighPriorityFulfillment("takeout", "美团外卖", "骑手正在赶往商家"))
        assertTrue(NotificationFilter.isHighPriorityFulfillment("parcel", "菜鸟", "包裹已到达驿站，取件码 28-3-1024"))
        assertFalse(NotificationFilter.isHighPriorityFulfillment("parcel", "顺丰", "快件运输中，已到达南京转运中心"))
        assertTrue(NotificationFilter.isHighPriorityFulfillment("parcel", "韵达快递 · 已签收", "状态：已签收"))
        assertTrue(NotificationFilter.isHighPriorityFulfillment("parcel", "菜鸟", "包裹已出库"))
    }

    @Test
    fun `支付宝免密已扣费与白名单账号安全通知严格拦截且保留即将扣费预告`() {
        val alipayCharged = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "自动续费扣费通知",
            text = "已扣费 25.00元，免密支付成功",
            config = defaultConfig
        )
        assertTrue(alipayCharged is NotificationFilter.Decision.Drop)

        val alipayUpcoming = NotificationFilter.evaluate(
            packageName = "com.eg.android.AlipayGphone",
            title = "自动续费提醒",
            text = "您的会员将于明天即将扣费，如需关闭请管理",
            config = defaultConfig
        )
        assertTrue(alipayUpcoming is NotificationFilter.Decision.Allow)

        val parcelSecurity = NotificationFilter.evaluate(
            packageName = "com.sf.activity",
            title = "安全提醒",
            text = "您的账号在新设备登录，如非本人操作请修改密码",
            config = defaultConfig
        )
        assertTrue(parcelSecurity is NotificationFilter.Decision.Drop)

        val parcelPickupPwd = NotificationFilter.evaluate(
            packageName = "com.sf.activity",
            title = "丰巢取件",
            text = "顺丰包裹已入柜，请凭取件密码 852410 取件",
            config = defaultConfig
        )
        assertTrue(parcelPickupPwd is NotificationFilter.Decision.Allow)
    }
}
