package com.lifeassistant.collector

import com.lifeassistant.collector.core.HardBlacklist
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardBlacklistTest {

    @Test
    fun `短信与聊天应用被拦截`() {
        listOf(
            "com.android.mms",
            "com.miui.mms",
            "com.google.android.apps.messaging",
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.tencent.tim",
            "com.tencent.wework",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
            "org.telegram.messenger",
            "com.whatsapp"
        ).forEach { assertTrue(it, HardBlacklist.isBlocked(it)) }
    }

    @Test
    fun `支付与银行应用被拦截`() {
        listOf(
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "cn.gov.pbc.dcep",
            "com.chinamworld.main",
            "com.icbc",
            "com.android.bankabc",
            "com.chinamworld.bocmbci",
            "cmb.pb",
            "com.bankcomm.Bankcomm",
            "com.pingan.paces.ccms"
        ).forEach { assertTrue(it, HardBlacklist.isBlocked(it)) }
    }

    @Test
    fun `关键字变体被拦截`() {
        listOf(
            "com.example.mybank.app",
            "com.foo.pay",
            "com.bar.wallet",
            "org.sms.client",
            "com.x.authenticator",
            "com.y.otp"
        ).forEach { assertTrue(it, HardBlacklist.isBlocked(it)) }
    }

    @Test
    fun `白名单出行快递应用不被硬黑名单拦截`() {
        listOf(
            "com.MobileTicket",
            "com.umetrip.android.msky.app",
            "ctrip.android.view",
            "com.taobao.trip",
            "com.cainiao.wireless",
            "com.sf.activity",
            "com.jingdong.app.mall"
        ).forEach { assertFalse(it, HardBlacklist.isBlocked(it)) }
    }

    @Test
    fun `大小写变体同样拦截`() {
        assertTrue(HardBlacklist.isBlocked("COM.EG.ANDROID.ALIPAYGPHONE"))
        assertTrue(HardBlacklist.isBlocked("com.example.BANK"))
        assertTrue(HardBlacklist.isBlocked("com.example.Pay"))
    }

    @Test
    fun `空包名安全拦截`() {
        assertTrue(HardBlacklist.isBlocked(""))
        assertTrue(HardBlacklist.isBlocked("   "))
    }

    @Test
    fun `短信绝对阻断而支付宝仅开放本地超窄特例`() {
        listOf("com.android.mms", "com.miui.mms", "com.google.android.apps.messaging", "com.android.messaging")
            .forEach { pkg ->
                assertTrue("$pkg 必须绝对拦截", HardBlacklist.isAbsolutelyBlocked(pkg))
                assertFalse("$pkg 严禁进入受限特例", HardBlacklist.isRestrictedParcelOnly(pkg))
            }
        assertTrue(HardBlacklist.isRestrictedParcelOnly("com.eg.android.AlipayGphone"))
        assertFalse(HardBlacklist.isAbsolutelyBlocked("com.eg.android.AlipayGphone"))
    }

    @Test
    fun `邮件密码管理器与更多银行券商绝对拦截且不误杀共享充电宝`() {
        listOf(
            "com.google.android.gm",
            "com.tencent.androidqqmail",
            "com.netease.mail",
            "com.microsoft.office.outlook",
            "com.x8bit.bitwarden",
            "com.onepassword.android",
            "com.cib.cibmb",
            "com.cgbchina.xpt",
            "com.jd.jrapp",
            "com.hexin.plat.android",
            "com.eastmoney.android.berlin"
        ).forEach { assertTrue("$it 应被绝对拦截", HardBlacklist.isAbsolutelyBlocked(it)) }

        assertFalse("共享充电宝不能被 bank 关键字误杀", HardBlacklist.isBlocked("com.monster.powerbank"))
    }
}
