package com.lifeassistant.collector.core

import com.lifeassistant.collector.data.prefs.RemoteConfig
import com.lifeassistant.collector.net.ApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开源版网络策略与远程配置动态特性回归测试：
 * - 默认强制 HTTPS，未开开关拒绝 http://；
 * - 开启受控 HTTP/IP 直连后区分私网/Tailscale 与公网明文连接；
 * - RemoteConfig 兼容解析 features.mi_health 与 assistant_name。
 */
class OpenSourceNetworkingTest {

    @Test
    fun defaultPolicyRequiresHttpsAndBlocksCleartext() {
        assertNull(ApiClient.validateServerUrl("https://1-2-3-4.sslip.io"))
        assertNull(ApiClient.validateServerUrl("https://my-host.tail1234.ts.net"))
        assertNotNull(ApiClient.validateServerUrl("http://192.168.1.10:8000", allowInsecureHttp = false))
        assertNotNull(ApiClient.validateServerUrl("http://1.2.3.4:18000", allowInsecureHttp = false))
    }

    @Test
    fun controlledHttpDistinguishesPrivateAndPublicHosts() {
        assertNull(ApiClient.validateServerUrl("http://192.168.1.10:8000", allowInsecureHttp = true))
        assertNull(ApiClient.validateServerUrl("http://100.88.12.34:8000", allowInsecureHttp = true))
        assertNull(ApiClient.validateServerUrl("http://1.2.3.4:18000", allowInsecureHttp = true))

        // 私网/局域网/Tailscale 网段不视为公网明文
        assertTrue(ApiClient.isPrivateOrLocalHost("192.168.31.10"))
        assertTrue(ApiClient.isPrivateOrLocalHost("10.0.0.5"))
        assertTrue(ApiClient.isPrivateOrLocalHost("172.20.1.8"))
        assertTrue(ApiClient.isPrivateOrLocalHost("100.100.12.34"))
        assertTrue(ApiClient.isPrivateOrLocalHost("localhost"))
        assertFalse(ApiClient.isPublicCleartextUrl("http://192.168.31.10:8000"))
        assertFalse(ApiClient.isPublicCleartextUrl("http://100.100.12.34:8000"))
        assertFalse(ApiClient.isPublicCleartextUrl("https://1.2.3.4:8443"))

        // 公网 IP / 公网域名走明文 http:// 必须触发公网风险警示
        assertFalse(ApiClient.isPrivateOrLocalHost("1.2.3.4"))
        assertFalse(ApiClient.isPrivateOrLocalHost("100.63.0.1"))
        assertTrue(ApiClient.isPublicCleartextUrl("http://1.2.3.4:18000"))
        assertTrue(ApiClient.isPublicCleartextUrl("http://example.com:8000"))
    }

    @Test
    fun remoteConfigParsesFeaturesAndAssistantNameWithSafeDefaults() {
        val legacy = AppJson.decodeFromString(
            RemoteConfig.serializer(),
            """{"version":8,"heartbeat_min":30,"mode":"full"}"""
        )
        assertEquals("生活助手", legacy.displayAssistantName)
        assertFalse(legacy.miHealthEnabled)

        val modern = AppJson.decodeFromString(
            RemoteConfig.serializer(),
            """{"version":9,"heartbeat_min":30,"mode":"full","assistant_name":"小管家","features":{"mi_health":true}}"""
        )
        assertEquals("小管家", modern.displayAssistantName)
        assertTrue(modern.miHealthEnabled)
    }
}
