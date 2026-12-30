package com.baqian.jmcomic.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ImageHostPool] 的单元测试（纯 JVM；`android.util.Log` 由
 * `testOptions.unitTests.isReturnDefaultValues = true` 打桩）。
 *
 * v1.2.7 关注点：云端清单作为独立一层参与轮换，且「清不掉、坏不了」——
 * 非法/空清单不能把已知可用线路清空，`/setting` 与 `forceSet` 也不能顶掉云端层。
 */
class ImageHostPoolTest {

    private fun builtinAll() = ImageHostPool.BUILTIN.map { "https://$it" }

    @Test
    fun all_initially_builtin_only() {
        val p = ImageHostPool()
        assertEquals(builtinAll(), p.all())
        assertEquals(ImageHostPool.BUILTIN.size, p.all().size)
    }

    @Test
    fun setCloudHosts_puts_new_hosts_before_builtin() {
        val p = ImageHostPool()
        assertEquals(1, p.setCloudHosts(listOf("https://cdn-msp9.jmapiproxy1.cc")))
        val all = p.all()
        assertEquals("https://cdn-msp9.jmapiproxy1.cc", all[0])
        assertEquals("https://${ImageHostPool.BUILTIN[0]}", all[1])
        assertEquals(ImageHostPool.BUILTIN.size + 1, all.size)
    }

    @Test
    fun setCloudHosts_dedupes_and_caps() {
        val p = ImageHostPool()
        assertEquals(1, p.setCloudHosts(listOf("https://cdn-x.jmdanjonproxy.vip", "https://cdn-x.jmdanjonproxy.vip")))
        // 上限：超过 MAX_CLOUD 只保留前 MAX_CLOUD 条
        val many = (0 until ImageHostPool.MAX_CLOUD + 10).map { "https://h$it.jmdanjonproxy.vip" }
        assertEquals(ImageHostPool.MAX_CLOUD, p.setCloudHosts(many))
        assertEquals(ImageHostPool.MAX_CLOUD + ImageHostPool.BUILTIN.size, p.all().size)
    }

    @Test
    fun setCloudHosts_invalid_or_empty_keeps_old_layer() {
        val p = ImageHostPool()
        p.setCloudHosts(listOf("https://cdn-msp9.jmapiproxy1.cc"))
        assertEquals(0, p.setCloudHosts(emptyList()))
        assertEquals(0, p.setCloudHosts(listOf("", "   ")))
        assertTrue(p.all().contains("https://cdn-msp9.jmapiproxy1.cc"))
    }

    @Test
    fun setFromSetting_and_forceSet_and_leaveProxy_keep_cloud_layer() {
        val p = ImageHostPool()
        p.setCloudHosts(listOf("https://cdn-new.jmdanjonproxy.xyz"))
        p.setFromSetting(listOf("cdn-msp7.jmdanjonproxy.vip"))
        assertTrue(p.all().contains("https://cdn-new.jmdanjonproxy.xyz"))
        p.forceSet("https://cdn-msp3.jmapiproxy3.cc")
        assertTrue(p.all().contains("https://cdn-new.jmdanjonproxy.xyz"))
        p.leaveProxy()
        assertTrue(p.all().contains("https://cdn-new.jmdanjonproxy.xyz"))
    }

    @Test
    fun rotate_visits_cloud_host_then_wraps_to_setting() {
        val p = ImageHostPool()
        val setting = "cdn-msp7.jmdanjonproxy.vip"      // 刻意不在 BUILTIN 里
        val cloud = "https://cdn-new.jmdanjonproxy.xyz"
        p.setFromSetting(listOf(setting))
        p.setCloudHosts(listOf(cloud))
        val total = p.all().size                          // 设置 1 + 云端 1 + 内置 6
        assertEquals(ImageHostPool.BUILTIN.size + 2, total)

        val order = generateSequence { p.rotate() }.take(total).toList()
        // 顺序：设置值 → 云端新域 → 内置 6 条 → 回绕到设置值
        assertEquals(cloud, order[0])
        assertEquals("https://$setting", order[total - 1])
        assertEquals(total, order.toSet().size)           // 一轮内不重复
        assertEquals(cloud, p.all()[1])                   // 云端层稳定在第二位
    }

    @Test
    fun rotate_from_fresh_pool_starts_inside_builtin() {
        val p = ImageHostPool()
        val first = p.rotate()
        assertTrue(builtinAll().contains(first))
    }

    @Test
    fun containsHost_matches_cloud_host_without_scheme() {
        val p = ImageHostPool()
        p.setCloudHosts(listOf("https://cdn-new.jmdanjonproxy.xyz"))
        assertTrue(p.containsHost("cdn-new.jmdanjonproxy.xyz"))
        assertTrue(!p.containsHost("cdn-unknown.jmdanjonproxy.xyz"))
    }
}
