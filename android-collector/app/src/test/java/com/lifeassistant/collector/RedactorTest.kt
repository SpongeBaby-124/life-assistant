package com.lifeassistant.collector

import com.lifeassistant.collector.core.Redactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactorTest {

    @Test
    fun `中文验证码被判定并整条丢弃`() {
        assertTrue(Redactor.isVerificationCode("您的验证码是 123456，5 分钟内有效"))
        assertTrue(Redactor.isVerificationCode("动态口令 87654321"))
        assertTrue(Redactor.isVerificationCode("校验码 4321"))
        assertTrue(Redactor.isVerificationCode("安全码 11223344"))
    }

    @Test
    fun `英文验证码被判定`() {
        assertTrue(Redactor.isVerificationCode("Your verification code is 654321"))
        assertTrue(Redactor.isVerificationCode("OTP: 112233"))
        assertTrue(Redactor.isVerificationCode("passcode 9988"))
    }

    @Test
    fun `航班号与取件码和快递签收确认码不被误杀`() {
        assertFalse(Redactor.isVerificationCode("您乘坐的 CA1234 航班登机口已变更为 E12"))
        assertFalse(Redactor.isVerificationCode("取件码 3-2-1103，请到菜鸟驿站领取"))
        assertFalse(Redactor.isVerificationCode("快递已到，取件码 8-2-2048"))
        assertFalse(Redactor.isVerificationCode("您的快递已放至丰巢柜，单号 SF1234567890"))
        assertFalse(Redactor.isVerificationCode("您的顺丰快递正在派送，签收确认码 5678"))
        assertTrue(Redactor.isVerificationCode("您的登录确认码是 5678"))
        assertTrue(Redactor.isVerificationCode("转账确认码 9988，请核对金额"))
    }

    @Test
    fun `身份证手机号长数字被打码`() {
        val input = "身份证 110101199003071234 手机 13800138000 订单 202612011234567890"
        val redacted = Redactor.redact(input)
        assertTrue(redacted.contains("[ID]"))
        assertTrue(redacted.contains("[PHONE]"))
        assertTrue(redacted.contains("[NUM]"))
        assertFalse(redacted.contains("110101199003071234"))
        assertFalse(redacted.contains("13800138000"))
        assertFalse(redacted.contains("202612011234567890"))
    }

    @Test
    fun `普通航班号与短数字不被误打码`() {
        val redacted = Redactor.redact("CA1234 航班 08:30 起飞，登机口 E12")
        assertEquals("CA1234 航班 08:30 起飞，登机口 E12", redacted)
    }

    @Test
    fun `标题截断 100 字正文截断 300 字`() {
        val longTitle = "标".repeat(200)
        val longText = "文".repeat(500)
        assertEquals(100, Redactor.redactTitle(longTitle).length)
        assertEquals(300, Redactor.redactText(longText).length)
    }

    @Test
    fun `分隔验证码与字母数字混合码及登录码全部拦截且分隔手机号分组卡号被打码`() {
        assertTrue(Redactor.isVerificationCode("您的登录码是 123 456，切勿泄露"))
        assertTrue(Redactor.isVerificationCode("授权码：123-456"))
        assertTrue(Redactor.isVerificationCode("2FA code: A3K9B2"))
        assertTrue(Redactor.isVerificationCode("Security code is 987654"))
        assertTrue(Redactor.isVerificationCode("Your PIN is 4829"))

        val masked = Redactor.redact("联系 138-1234-5678 或 139 0000 1111，卡号 6222 0212 3456 7890")
        assertFalse(masked.contains("138-1234-5678"))
        assertFalse(masked.contains("139 0000 1111"))
        assertFalse(masked.contains("6222 0212 3456 7890"))
        assertTrue(masked.contains("[PHONE]"))
        assertTrue(masked.contains("[NUM]"))
    }
}
