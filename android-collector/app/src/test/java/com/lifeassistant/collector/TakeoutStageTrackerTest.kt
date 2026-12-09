package com.lifeassistant.collector

import com.lifeassistant.collector.core.TakeoutStageTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TakeoutStageTrackerTest {

    @Test
    fun `外卖6阶段精准识别与高优判定`() {
        assertEquals(
            TakeoutStageTracker.Stage.ACCEPTED,
            TakeoutStageTracker.detectStage("美团外卖", "商家已接单，正在准备制作")
        )
        assertEquals(
            TakeoutStageTracker.Stage.PREPARING,
            TakeoutStageTracker.detectStage("美团外卖", "商家正在备餐，预计12:20出餐")
        )
        assertEquals(
            TakeoutStageTracker.Stage.DELIVERING,
            TakeoutStageTracker.detectStage("饿了么", "骑手已取餐，距你1.2km")
        )
        assertEquals(
            TakeoutStageTracker.Stage.ARRIVING,
            TakeoutStageTracker.detectStage("美团外卖", "骑手距你 180m，预计2分钟送达")
        )
        assertEquals(
            TakeoutStageTracker.Stage.DELIVERED,
            TakeoutStageTracker.detectStage("美团外卖", "餐品已放入1号外卖柜，取餐码 8421")
        )
        assertEquals(
            TakeoutStageTracker.Stage.CANCELLED,
            TakeoutStageTracker.detectStage("饿了么", "您的外卖订单已取消并退款")
        )

        assertFalse(TakeoutStageTracker.isHighPriorityStage("饿了么", "骑手正在配送，距你800米"))
        assertTrue(TakeoutStageTracker.isHighPriorityStage("美团外卖", "已放入外卖柜，取餐码 8421"))
        assertTrue(TakeoutStageTracker.isHighPriorityStage("饿了么", "订单已取消"))
    }

    @Test
    fun `同一配送阶段距离跳动生成相同去重键而阶段跃迁或取餐码触发新键`() {
        val k1 = TakeoutStageTracker.buildStageDedupeSeed("com.sankuai.meituan.takeoutnew", "美团外卖", "骑手正在配送 · 距你 1.2km · 预计 12 分钟")
        val k2 = TakeoutStageTracker.buildStageDedupeSeed("com.sankuai.meituan.takeoutnew", "美团外卖", "骑手正在配送 · 距你 480m · 预计 5 分钟")
        assertEquals(k1, k2)

        val k3 = TakeoutStageTracker.buildStageDedupeSeed("com.sankuai.meituan.takeoutnew", "美团外卖", "已放入1号取餐柜 · 取餐码 8421")
        assertNotEquals(k2, k3)
        assertEquals("8421", TakeoutStageTracker.extractPickupCode("美团外卖", "已放入1号取餐柜 · 取餐码 8421"))
    }

    @Test
    fun `备餐中附带取餐码不提前判送达且同平台双单不同标题不互相碰撞`() {
        // 自提/咖啡单备餐期就带取餐码，不能提前判 DELIVERED 以免吞掉真正出餐送达通知
        assertEquals(
            TakeoutStageTracker.Stage.PREPARING,
            TakeoutStageTracker.detectStage("瑞幸咖啡", "商家正在制作中 · 取餐码 A028")
        )
        assertEquals(
            TakeoutStageTracker.Stage.DELIVERED,
            TakeoutStageTracker.detectStage("瑞幸咖啡", "饮品已备好，请凭取餐码 A028 取餐")
        )

        // 同平台同时点两单且无取餐码，靠商家/标题前缀区分避免去重碰撞丢单
        val mealSeed = TakeoutStageTracker.buildStageDedupeSeed("com.sankuai.meituan.takeoutnew", "老乡鸡(鼓楼店)", "商家正在备餐")
        val teaSeed = TakeoutStageTracker.buildStageDedupeSeed("com.sankuai.meituan.takeoutnew", "霸王茶姬(新街口店)", "商家正在备餐")
        assertNotEquals(mealSeed, teaSeed)
    }
}
