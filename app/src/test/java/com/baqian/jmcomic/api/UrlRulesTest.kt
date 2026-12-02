package com.baqian.jmcomic.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UrlRules 的单元测试（纯 JVM，不依赖 Android）。
 *
 * 这些规则曾经出过一个线上事故：`serverUrl` 结尾带 `/jm` 时，
 * API 被拼成 `/jm/jm/jm/xxx`，全站 404、静默降级直连。所以这里把边界全部钉住。
 */
class UrlRulesTest {

    @Test
    fun normalizeBase_acceptsRootAndJmSuffix() {
        assertEquals("http://h:8080", UrlRules.normalizeBase("http://h:8080"))
        assertEquals("http://h:8080", UrlRules.normalizeBase("http://h:8080/"))
        assertEquals("http://h:8080", UrlRules.normalizeBase(" http://h:8080/jm "))
        assertEquals("http://h:8080", UrlRules.normalizeBase("http://h:8080/jm/"))
        // 重复后缀也要收敛，避免用户手动贴了两次
        assertEquals("http://h:8080", UrlRules.normalizeBase("http://h:8080/jm/jm/"))
        assertEquals("", UrlRules.normalizeBase("   "))
    }

    @Test
    fun apiUrl_never_doubles_jm_prefix() {
        assertEquals("http://h/jm/jm/promote", UrlRules.apiUrl("http://h/jm", "promote"))
        assertEquals("http://h/jm/jm/promote", UrlRules.apiUrl("http://h", "promote"))
        assertEquals("http://h/jm/jm/categories/filter", UrlRules.apiUrl("http://h/jm", "/categories/filter"))
    }

    @Test
    fun healthCandidates_use_prefixed_then_bare() {
        assertEquals(
            listOf("http://h/jm/health", "http://h/health"),
            UrlRules.healthCandidates("http://h/jm")
        )
        assertTrue(UrlRules.healthCandidates("").isEmpty())
    }

    @Test
    fun imageHost_is_prefixed_once() {
        assertEquals("http://h/jm/img", UrlRules.imageHost("http://h/jm"))
        assertEquals("http://h/jm/img", UrlRules.imageHost("http://h"))
    }

    @Test
    fun apiActionUrl_points_to_api_namespace() {
        assertEquals("http://h/jm/api/token", UrlRules.apiActionUrl("http://h/jm", "token"))
        assertEquals("http://h/jm/api/status", UrlRules.apiActionUrl("http://h", "/status"))
    }

    @Test
    fun coverUrl_variants() {
        assertEquals(
            "https://cdn/media/albums/123_3x4.jpg",
            UrlRules.coverUrl("https://cdn/", "123")
        )
        assertEquals(
            "https://cdn/media/albums/123_3x4.jpg?v=1796171472",
            UrlRules.coverUrl("https://cdn", "123", "1796171472")
        )
        // 没有图片线路或没有 id → 空串，UI 显示占位而不是发一个必然 404 的请求
        assertEquals("", UrlRules.coverUrl("", "123"))
        assertEquals("", UrlRules.coverUrl("https://cdn", "  "))
    }

    @Test
    fun coverUrl_proxy_mode_host() {
        // PROXY 模式下 imgHost 来自服务端改写，封面必须仍然指向本机 /jm/img
        assertEquals(
            "http://h/jm/img/media/albums/1494625_3x4.jpg?v=1796116856",
            UrlRules.coverUrl(UrlRules.imageHost("http://h/jm"), "1494625", "1796116856")
        )
    }
}
