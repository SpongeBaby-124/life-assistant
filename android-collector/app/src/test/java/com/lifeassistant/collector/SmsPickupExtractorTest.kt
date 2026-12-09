package com.lifeassistant.collector

import com.lifeassistant.collector.core.SmsPickupExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsPickupExtractorTest {

    @Test
    fun `放行脱敏后的菜鸟驿站和丰巢取件短信原文且打码手机号`() {
        val cainiao = SmsPickupExtractor.extract(
            title = "106901234567",
            text = "【菜鸟驿站】您的极兔包裹已到南门菜鸟驿站，请凭28-3-1024到店领取，联系13812345678，21点前有效"
        )
        assertNotNull(cainiao)
        assertEquals(SmsPickupExtractor.CATEGORY_PARCEL, cainiao!!.categoryHint)
        assertEquals("短信·快递", cainiao.appName)
        assertTrue(cainiao.highPriority)
        // 保留完整自然语言原文细节（驿站、取件码、营业时间），同时自动打码手机号
        assertTrue(cainiao.text.contains("南门菜鸟驿站"))
        assertTrue(cainiao.text.contains("28-3-1024"))
        assertTrue(cainiao.text.contains("21点前有效"))
        assertTrue(cainiao.text.contains("[PHONE]"))
        assertFalse(cainiao.text.contains("13812345678"))

        val hivebox = SmsPickupExtractor.extract(
            title = "丰巢",
            text = "【丰巢】请凭取件码 847291 至阳光小区3号丰巢柜取韵达快递(尾号5427)"
        )
        assertNotNull(hivebox)
        assertTrue(hivebox!!.text.contains("847291"))
        assertTrue(hivebox.text.contains("3号丰巢柜"))
        assertTrue(hivebox.text.contains("5427"))
    }

    @Test
    fun `放行驿站明确出库取件确认短信且不触发高频快传`() {
        val picked = SmsPickupExtractor.extract(
            title = "菜鸟驿站",
            text = "【菜鸟驿站】您的顺丰快递(尾号1420)已从南门菜鸟驿站出库成功，感谢使用"
        )
        assertNotNull(picked)
        assertEquals(SmsPickupExtractor.CATEGORY_PARCEL, picked!!.categoryHint)
        assertFalse(picked.highPriority)
        assertTrue(picked.text.contains("出库成功"))
        assertTrue(picked.text.contains("1420"))
    }

    @Test
    fun `放行脱敏后的外卖取餐柜取餐码与已送达短信原文`() {
        val meituan = SmsPickupExtractor.extract(
            title = "10691234",
            text = "【美团外卖】骑手(13900001111)已将您的餐品放入研发楼1号取餐柜3层，取餐码 8421，请及时取餐"
        )
        assertNotNull(meituan)
        assertEquals(SmsPickupExtractor.CATEGORY_TAKEOUT, meituan!!.categoryHint)
        assertEquals("短信·外卖", meituan.appName)
        assertTrue(meituan.highPriority)
        assertTrue(meituan.text.contains("研发楼1号取餐柜3层"))
        assertTrue(meituan.text.contains("8421"))
        assertFalse(meituan.text.contains("13900001111"))

        val ele = SmsPickupExtractor.extract(
            title = "饿了么",
            text = "【饿了么】您的外卖已送达，骑手已放至门口，祝您用餐愉快"
        )
        assertNotNull(ele)
        assertEquals(SmsPickupExtractor.CATEGORY_TAKEOUT, ele!!.categoryHint)
        assertTrue(ele.text.contains("已送达"))
        assertTrue(ele.text.contains("放至门口"))
    }

    @Test
    fun `验证码银行金融金额与普通营销或私聊及未知件短信全部拒绝`() {
        val blockedCases = listOf(
            "1069" to "【菜鸟】您的登录验证码 847291，5分钟内有效",
            "招商银行" to "您尾号5427信用卡消费128.00元，当前余额1000元",
            "菜鸟寄件" to "【菜鸟裹裹】送您5元快递寄件券，领券立减优惠，取件码式活动",
            "快递营销" to "【顺丰】您的快递已发出，正在运输中",
            "妈妈驿站" to "【妈妈驿站】您的包裹已到东柏果园妈妈驿站，待取件",
            "菜鸟驿站" to "【菜鸟驿站】您有包裹滞留驿站，请尽快前往领取",
            "妈妈" to "晚上回家吃饭吗，记得买点水果",
            "中国移动" to "您本月话费余额不足，请及时充值"
        )
        blockedCases.forEach { (title, text) ->
            assertNull("应严格拒绝短信：$title / $text", SmsPickupExtractor.extract(title, text))
        }
    }

    @Test
    fun `放行含丰巢超时保管费提示和取件密码以及括号包裹取件码的真实短信`() {
        val hiveboxFee = SmsPickupExtractor.extract(
            title = "丰巢",
            text = "【丰巢】您的中通包裹已入柜，取件码【12-3-4056】，免费保管18小时，超时0.5元/12小时，3元封顶"
        )
        assertNotNull("丰巢超时保管费不应被金额正则误杀", hiveboxFee)
        assertEquals(SmsPickupExtractor.CATEGORY_PARCEL, hiveboxFee!!.categoryHint)
        assertTrue(hiveboxFee.text.contains("12-3-4056"))

        val hiveboxPwd = SmsPickupExtractor.extract(
            title = "丰巢",
            text = "【丰巢】顺丰快递已存至3号柜，请凭开箱密码「852410」尽快取件"
        )
        assertNotNull("取件/开箱密码不应被安全词密码误杀", hiveboxPwd)
        assertTrue(hiveboxPwd!!.text.contains("852410"))

        // 真实运费/消费扣款仍须严格拒绝
        val realCharge = SmsPickupExtractor.extract(
            title = "丰巢",
            text = "【丰巢】您本次寄件已实付12.00元，运单号SF1234567890"
        )
        assertNull("含真实消费金额的寄件账单必须拒绝", realCharge)
    }
}
