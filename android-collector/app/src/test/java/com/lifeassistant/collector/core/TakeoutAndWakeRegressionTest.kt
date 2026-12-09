package com.lifeassistant.collector.core

import com.lifeassistant.collector.data.prefs.NotificationGate
import com.lifeassistant.collector.data.prefs.NotificationWhitelist
import com.lifeassistant.collector.data.prefs.RemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 外卖阶段防刷屏、外卖驿站取件码高优唤醒与营销广告拦截回归单元测试。
 */
class TakeoutAndWakeRegressionTest {

    private val defaultConfig = RemoteConfig(
        version = 1,
        notification_whitelist = NotificationWhitelist(
            trip = listOf("com.taobao.trip"),
            parcel = listOf("com.cainiao.wireless"),
            takeout = listOf("com.sankuai.meituan.takeoutnew", "me.ele"),
            shopping = listOf("com.sankuai.meituan", "com.jingdong.app.mall", "com.shizhuang.duapp"),
            lifestyle = emptyList(),
            health = emptyList()
        ),
        notification_gate = NotificationGate()
    )

    @Test
    fun meituanIslandCountdownDeduplicatesToSingleDeliveringSeed() {
        val seed1 = TakeoutStageTracker.buildStageDedupeSeed(
            "com.sankuai.meituan",
            "您的外卖订单正在进行中",
            "您可前往订单详情页查看具体进展 · 送货中 · 10分钟 · 送达 · 预计10分钟后送达 · 示例肉夹馍（中心店）"
        )
        val seed2 = TakeoutStageTracker.buildStageDedupeSeed(
            "com.sankuai.meituan",
            "您的外卖订单正在进行中",
            "您可前往订单详情页查看具体进展 · 送货中 · 4分钟 · 送达 · 预计4分钟后送达 · 示例肉夹馍（中心店）"
        )
        assertEquals(seed1, seed2)
        assertEquals(
            TakeoutStageTracker.Stage.DELIVERING,
            TakeoutStageTracker.detectStage(
                "您的外卖订单正在进行中",
                "您可前往订单详情页查看具体进展 · 送货中 · 10分钟 · 送达"
            )
        )
        assertFalse(
            TakeoutStageTracker.isHighPriorityStage(
                "您的外卖订单正在进行中",
                "您可前往订单详情页查看具体进展 · 送货中 · 10分钟 · 送达"
            )
        )
    }

    @Test
    fun meituanTakeoutStationPickupCodeTriggersHighPriority() {
        val title = "骑手给您发送了消息"
        val text = "张师傅：您的物品已送至示例大学东区外卖驿站3号柜，箱门号：144，取件码：7015，请及时取件！"
        assertEquals(TakeoutStageTracker.Stage.DELIVERED, TakeoutStageTracker.detectStage(title, text))
        assertEquals("7015", TakeoutStageTracker.extractPickupCode(title, text))
        assertTrue(TakeoutStageTracker.isHighPriorityStage(title, text))
        assertTrue(NotificationFilter.isHighPriorityFulfillment("takeout", title, text))
    }

    @Test
    fun jdSecondDeliveryCompletedTriggersHighPriority() {
        assertTrue(
            NotificationFilter.isHighPriorityFulfillment(
                "parcel",
                "订单已完成",
                "期待您的再次光临 · 已送达 · 完成"
            )
        )
        // 配送中含“预计18:33送达”不应误判为已送达高优
        assertFalse(
            NotificationFilter.isHighPriorityFulfillment(
                "parcel",
                "预计18:33送达",
                "全职骑手正在按序送餐 · 预计18:33送达 · 配送中"
            )
        )
    }

    @Test
    fun fliggyCheckinAndDewuCouponAdsAreBlocked() {
        val fliggyCheckin = NotificationFilter.evaluate(
            "com.taobao.trip",
            "里程签到提醒",
            "亲，签到时间到啦~1里程即可抽百元好礼！点击前往签到>>",
            defaultConfig
        )
        assertTrue(fliggyCheckin is NotificationFilter.Decision.Drop)

        val fliggyPromo = NotificationFilter.evaluate(
            "com.taobao.trip",
            "抢购提醒",
            "你感兴趣的北京环球度假区门票促销中，立即抢购>>",
            defaultConfig
        )
        assertTrue(fliggyPromo is NotificationFilter.Decision.Drop)

        val dewuAd = NotificationFilter.evaluate(
            "com.shizhuang.duapp",
            "别眨眼",
            "您的账户于15:14获得酷态科充电宝优惠资格，速来领取>>>",
            defaultConfig
        )
        assertTrue(dewuAd is NotificationFilter.Decision.Drop)
    }
}
