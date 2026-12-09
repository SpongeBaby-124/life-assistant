package com.lifeassistant.collector

import com.lifeassistant.collector.net.ApiClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiClientValidationTest {

    @Test
    fun `合法HTTPS地址通过校验而非法协议空主机空白和非法端口被拒绝`() {
        assertNull(ApiClient.validateServerUrl("https://api.example.com"))
        assertNull(ApiClient.validateServerUrl("https://192.168.1.10:8443/prefix"))

        assertNotNull(ApiClient.validateServerUrl(""))
        assertNotNull(ApiClient.validateServerUrl("http://api.example.com"))
        assertNotNull(ApiClient.validateServerUrl("https://"))
        assertNotNull(ApiClient.validateServerUrl("https://api.example.com/path with space"))
        assertNotNull(ApiClient.validateServerUrl("https://api.example.com:99999"))
        assertNotNull(ApiClient.validateServerUrl("https://api.example.com?a=1"))
        assertNotNull(ApiClient.validateServerUrl("https://测试.example.com"))
    }

    @Test
    fun `HTTP头值严格禁止空白换行控制字符与非ASCII字符`() {
        assertTrue(ApiClient.isSafeHeaderValue("phone-a"))
        assertTrue(ApiClient.isSafeHeaderValue("dt_AbC123-_.~"))

        assertFalse(ApiClient.isSafeHeaderValue(""))
        assertFalse(ApiClient.isSafeHeaderValue("tok_123\r\nX-Inject: 1"))
        assertFalse(ApiClient.isSafeHeaderValue("tok 123"))
        assertFalse(ApiClient.isSafeHeaderValue("设备一"))
    }
}
