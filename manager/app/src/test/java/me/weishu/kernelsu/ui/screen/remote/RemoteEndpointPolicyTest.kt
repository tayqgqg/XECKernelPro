package me.weishu.kernelsu.ui.screen.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 凭据端点策略测试：只有显式配置的 HTTPS 基址能通过；
 * 空、明文、畸形地址一律在建立连接前抛 IOException。
 */
class RemoteEndpointPolicyTest {
    private fun require(raw: String): String =
        RemoteEndpointPolicy.requireHttpsBase(raw, "测试服务", "XEC_TEST_BASE")

    @Test
    fun acceptsValidHttpsBaseAndNormalizes() {
        assertEquals("https://hub.example.com", require("https://hub.example.com"))
        assertEquals("https://hub.example.com", require("  https://hub.example.com/  "))
        assertEquals("https://hub.example.com:8443/hub", require("https://hub.example.com:8443/hub/"))
        assertEquals("https://42.193.123.248", require("https://42.193.123.248"))
        assertEquals("https://HOST:8443", require("HTTPS://HOST:8443/"))
    }

    @Test
    fun rejectsPlaintextHttpAndNonHttpsSchemes() {
        for (raw in listOf(
            "http://hub.example.com",
            "http://42.193.123.248:8010",
            "HTTP://hub.example.com",
            "ftp://hub.example.com",
            "javascript:alert(1)",
        )) {
            val e = assertThrows(IOException::class.java) { require(raw) }
            assertTrue("$raw -> ${e.message}", e.message!!.contains("HTTPS"))
        }
    }

    @Test
    fun rejectsEmptyOrBlankBase() {
        for (raw in listOf("", "   ", "\t\n")) {
            val e = assertThrows(IOException::class.java) { require(raw) }
            assertTrue("$raw -> ${e.message}", e.message!!.contains("not configured"))
            assertTrue("$raw -> ${e.message}", e.message!!.contains("XEC_TEST_BASE"))
        }
    }

    @Test
    fun rejectsMalformedBase() {
        for (raw in listOf(
            "hub.example.com",
            "//hub.example.com",
            "https://",
            "https:///hub",
            "https://exa mple.com",
            "not a url",
            "https://user:pass@hub.example.com",
            "https://hub.example.com?x=1",
            "https://hub.example.com#frag",
            "https://hub.example.com:99999",
            "https://hub.example.com:0",
            "https://hub.example.com:abc",
            "https://hub.example.com:/x",
            "https://host\\@evil.com",
        )) {
            val e = assertThrows(IOException::class.java) { require(raw) }
            assertTrue("$raw -> ${e.message}", e.message!!.contains("Invalid"))
        }
    }

    @Test
    fun booleanHelperMatchesRequireSemantics() {
        assertTrue(RemoteEndpointPolicy.isHttpsBase("https://hub.example.com", "测试服务", "XEC_TEST_BASE"))
        assertFalse(RemoteEndpointPolicy.isHttpsBase("http://hub.example.com", "测试服务", "XEC_TEST_BASE"))
        assertFalse(RemoteEndpointPolicy.isHttpsBase("", "测试服务", "XEC_TEST_BASE"))
        assertFalse(RemoteEndpointPolicy.isHttpsBase("not a url", "测试服务", "XEC_TEST_BASE"))
    }
}
