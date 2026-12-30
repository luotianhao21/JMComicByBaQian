package com.baqian.jmcomic.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Jm3CdnPool] 的单元测试（纯 JVM）。
 *
 * 这层是 v1.2.7 的安全边界：清单来自网络，校验一旦漏一个口子，
 * 「官方换域热更新」就会变成「任意域名接管图片请求」。所以每条拒绝规则都单独钉住。
 */
class Jm3CdnPoolTest {

    private fun body(
        code: String = "200",
        revision: String = "7",
        hosts: String = """["https://cdn-msp.jmdanjonproxy.vip","https://cdn-msp9.jmapiproxy1.cc"]""",
    ) = """{"code":$code,"data":{"schema":1,"revision":$revision,"updated_at":"2026-12-30T10:00:00Z",""" +
        """"hosts":$hosts,"official_version":"2.1.17"}}"""

    // ───────────── 合法 ─────────────

    @Test
    fun parse_accepts_valid_pool() {
        val p = Jm3CdnPool.parse(body())
        assertNotNull(p)
        assertEquals(7, p!!.revision)
        assertEquals(
            listOf("https://cdn-msp.jmdanjonproxy.vip", "https://cdn-msp9.jmapiproxy1.cc"),
            p.hosts
        )
        assertEquals("2026-12-30T10:00:00Z", p.updatedAt)
        assertEquals("2.1.17", p.officialVersion)
    }

    @Test
    fun parse_accepts_all_official_families_and_sublabels() {
        val p = Jm3CdnPool.parse(
            body(hosts = """["https://cdn-msp.jmdanjonproxy.xyz","https://jmdanjonproxy.vip","https://a.b.jmapiproxy42.cc"]""")
        )
        assertEquals(3, p!!.hosts.size)
    }

    @Test
    fun parse_lowercases_hosts() {
        val p = Jm3CdnPool.parse(body(hosts = """["https://CDN-MSP.JMDanjonProxy.VIP"]"""))
        assertEquals(listOf("https://cdn-msp.jmdanjonproxy.vip"), p!!.hosts)
    }

    @Test
    fun parse_dedupes_and_caps_at_max() {
        val dup = """["https://cdn-msp.jmdanjonproxy.vip","https://cdn-msp.jmdanjonproxy.vip"]"""
        assertEquals(1, Jm3CdnPool.parse(body(hosts = dup))!!.hosts.size)

        val many = (0 until Jm3CdnPool.MAX_HOSTS + 20).joinToString(",", "[", "]") {
            "\"https://h$it.jmdanjonproxy.vip\""
        }
        val p = Jm3CdnPool.parse(body(hosts = many))!!
        assertEquals(Jm3CdnPool.MAX_HOSTS, p.hosts.size)
        assertEquals(p.hosts.size, p.hosts.toSet().size)
    }

    // ───────────── 整份无效 ─────────────

    @Test
    fun parse_rejects_empty_hosts() {
        assertNull(Jm3CdnPool.parse(body(hosts = "[]")))
    }

    @Test
    fun parse_rejects_non_200_code() {
        assertNull(Jm3CdnPool.parse(body(code = "500")))
        assertNull(Jm3CdnPool.parse(body(code = "404")))
        // 字符串 "200" 不算：类型不符就是契约不符
        assertNull(Jm3CdnPool.parse(body(code = "\"200\"")))
    }

    @Test
    fun parse_rejects_bad_revision() {
        assertNull(Jm3CdnPool.parse(body(revision = "-1")))
        assertNull(Jm3CdnPool.parse(body(revision = "\"-3\"")))
        assertNull(Jm3CdnPool.parse(body(revision = "null")))
        assertNull(Jm3CdnPool.parse(body(revision = "1.5")))
        assertNull(Jm3CdnPool.parse(body(revision = "\"7\"")))
    }

    @Test
    fun parse_rejects_hosts_not_array() {
        assertNull(Jm3CdnPool.parse(body(hosts = "\"https://cdn-msp.jmdanjonproxy.vip\"")))
        assertNull(Jm3CdnPool.parse(body(hosts = """{"h":"https://cdn-msp.jmdanjonproxy.vip"}""")))
        assertNull(Jm3CdnPool.parse("""{"code":200,"data":{"revision":7}}"""))
    }

    @Test
    fun parse_rejects_missing_data_and_garbage() {
        assertNull(Jm3CdnPool.parse("""{"code":200}"""))
        assertNull(Jm3CdnPool.parse(""))
        assertNull(Jm3CdnPool.parse("   "))
        assertNull(Jm3CdnPool.parse("not json"))
        assertNull(Jm3CdnPool.parse("[1,2,3]"))
    }

    // ───────────── 单条 host 拒绝规则 ─────────────

    @Test
    fun parse_rejects_non_https_host() {
        assertNull(Jm3CdnPool.parse(body(hosts = """["http://cdn-msp.jmdanjonproxy.vip"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["cdn-msp.jmdanjonproxy.vip"]""")))
        // 混合时只丢非法那条，合法的仍生效
        val p = Jm3CdnPool.parse(
            body(hosts = """["http://cdn-msp.jmdanjonproxy.vip","https://cdn-msp.jmdanjonproxy.xyz"]""")
        )
        assertEquals(listOf("https://cdn-msp.jmdanjonproxy.xyz"), p!!.hosts)
    }

    @Test
    fun parse_rejects_host_with_path_port_or_userinfo() {
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn-msp.jmdanjonproxy.vip/media/albums/1_3x4.jpg"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn-msp.jmdanjonproxy.vip/"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn-msp.jmdanjonproxy.vip:8443"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://user:pw@cdn-msp.jmdanjonproxy.vip"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn-msp.jmdanjonproxy.vip?x=1"]""")))
    }

    @Test
    fun parse_rejects_non_official_family() {
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn.example.com"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn.jmdanjonproxy.vip.evil.com"]""")))
        // 后缀必须是完整 label：eviljmdanjonproxy.vip 不属于官方族
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://eviljmdanjonproxy.vip"]""")))
        // jmapiproxy 族必须带数字段
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn.jmapiproxy.cc"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://cdn.jmapiproxyX1.cc"]""")))
    }

    @Test
    fun parse_rejects_illegal_dns_labels() {
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://-bad.jmdanjonproxy.vip"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://bad-.jmdanjonproxy.vip"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://bad_host.jmdanjonproxy.vip"]""")))
        assertNull(Jm3CdnPool.parse(body(hosts = """["https://jmdanjonproxy.vip."]""")))
    }

    @Test
    fun parse_skips_non_string_entries() {
        val p = Jm3CdnPool.parse(
            body(hosts = """[null,1,true,{"h":"x"},"https://cdn-msp.jmdanjonproxy.vip"]""")
        )
        assertEquals(listOf("https://cdn-msp.jmdanjonproxy.vip"), p!!.hosts)
    }

    @Test
    fun normalizeHost_is_strict_and_idempotent() {
        assertEquals("https://cdn-msp.jmdanjonproxy.vip", Jm3CdnPool.normalizeHost("https://cdn-msp.jmdanjonproxy.vip"))
        assertEquals("https://cdn-msp.jmdanjonproxy.vip", Jm3CdnPool.normalizeHost("  https://CDN-msp.jmdanjonproxy.vip "))
        assertNull(Jm3CdnPool.normalizeHost(null))
        assertNull(Jm3CdnPool.normalizeHost(""))
    }

    @Test
    fun isOfficialImageHost_matches_families_only() {
        assertTrue(Jm3CdnPool.isOfficialImageHost("cdn-msp.jmdanjonproxy.vip"))
        assertTrue(Jm3CdnPool.isOfficialImageHost("jmdanjonproxy.xyz"))
        assertTrue(Jm3CdnPool.isOfficialImageHost("cdn-msp2.jmapiproxy1.cc"))
        assertFalse(Jm3CdnPool.isOfficialImageHost("cdn-msp.jmapiproxy1.cc.evil.com"))
        assertFalse(Jm3CdnPool.isOfficialImageHost("jmapiproxy.cc"))
        assertFalse(Jm3CdnPool.isOfficialImageHost("localhost"))
    }

    // ───────────── 缓存往返 ─────────────

    @Test
    fun cache_json_roundtrip() {
        val pool = Jm3CdnPool.parse(body())!!
        val json = Jm3CdnPool.toCacheJson(pool)
        val back = Jm3CdnPool.parseCached(json)
        assertEquals(pool, back)
    }

    @Test
    fun parseCached_accepts_wrapped_and_bare_shapes() {
        // 裸 {revision,hosts}
        val bare = """{"revision":3,"hosts":["https://cdn-msp.jmdanjonproxy.vip"]}"""
        assertEquals(3, Jm3CdnPool.parseCached(bare)!!.revision)
        // 外面再包一层 {code,data}（历史上可能被整份响应直接落盘）
        assertEquals(7, Jm3CdnPool.parseCached(body())!!.revision)
        // 坏缓存一律 null，绝不半信半疑地用
        assertNull(Jm3CdnPool.parseCached(""))
        assertNull(Jm3CdnPool.parseCached("""{"revision":1,"hosts":[]}"""))
        assertNull(Jm3CdnPool.parseCached("""{"hosts":["https://cdn-msp.jmdanjonproxy.vip"]}"""))
    }
}
