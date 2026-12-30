package com.baqian.jmcomic.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地 CDN 熔断状态机的回归测试（v1.2.6）。
 *
 * 重点钉住 2026-12-30 日志取证的缺陷：Coil 取消在飞请求（OkHttp IOException("Canceled")）
 * 曾经被当成「本地 CDN 挂了」，两次就触发 60 秒冷却，整段阅读绕开本地缓存。
 * 取消走 [LocalCdnCircuit.onCanceled]，绝不能再改变计数或冷却窗口。
 */
class LocalCdnCircuitTest {

    private val t0 = 1_000_000L

    @Test
    fun first_real_failure_does_not_open() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        assertFalse(c.onFailure(t0))
        assertEquals(1, c.failures())
        assertFalse(c.isOpen(t0))
    }

    @Test
    fun second_real_failure_opens_for_exactly_the_cooldown() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        assertFalse(c.onFailure(t0))
        assertTrue(c.onFailure(t0 + 1_000L))
        assertEquals(2, c.failures())
        assertTrue(c.isOpen(t0 + 1_000L))
        assertTrue(c.isOpen(t0 + 1_000L + 59_999L))
        // 到期那一刻就允许再试一次（与原实现 nowMs < downUntil 一致）
        assertFalse(c.isOpen(t0 + 1_000L + 60_000L))
    }

    @Test
    fun default_parameters_are_two_failures_and_sixty_seconds() {
        val c = LocalCdnCircuit()
        c.onFailure(t0)
        c.onFailure(t0)
        assertTrue(c.isOpen(t0 + 59_999L))
        assertFalse(c.isOpen(t0 + 60_000L))
    }

    @Test
    fun cancellations_never_count_as_failures() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        repeat(50) { c.onCanceled() }
        assertEquals(0, c.failures())
        assertFalse(c.isOpen(t0))
        // 一次真实失败 + 任意多次取消：仍不应触发冷却
        c.onFailure(t0)
        repeat(50) { c.onCanceled() }
        assertEquals(1, c.failures())
        assertFalse(c.isOpen(t0))
    }

    @Test
    fun cancellation_after_one_failure_does_not_complete_the_breaker() {
        // 旧实现：失败 1 次，再取消 1 次（也走 noteFailure）→ fails=2 → 冷却。
        // 新实现：取消不计数，只有第二次真实失败才开闸。
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        c.onFailure(t0)
        c.onCanceled()
        c.onCanceled()
        assertFalse(c.isOpen(t0))
        assertEquals(1, c.failures())
        assertTrue(c.onFailure(t0))
        assertTrue(c.isOpen(t0))
    }

    @Test
    fun cancellation_during_cooldown_does_not_extend_it() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        c.onFailure(t0)
        c.onFailure(t0)
        val expiry = t0 + 60_000L
        // 冷却期间被取消多次：不得续期
        repeat(10) { c.onCanceled() }
        assertFalse(c.isOpen(expiry))
    }

    @Test
    fun success_resets_failures_and_lifts_cooldown() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        c.onFailure(t0)
        c.onFailure(t0)
        assertTrue(c.isOpen(t0 + 1L))
        c.onSuccess()
        assertEquals(0, c.failures())
        assertFalse(c.isOpen(t0 + 1L))
        // 清零后要重新累计两次真实失败才会再次开闸
        assertFalse(c.onFailure(t0 + 2L))
        assertFalse(c.isOpen(t0 + 2L))
        assertTrue(c.onFailure(t0 + 3L))
        assertTrue(c.isOpen(t0 + 3L))
    }

    @Test
    fun reset_clears_everything() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        c.onFailure(t0)
        c.onFailure(t0)
        c.reset()
        assertEquals(0, c.failures())
        assertFalse(c.isOpen(t0))
    }

    @Test
    fun real_failure_after_expiry_reopens_for_a_fresh_window() {
        val c = LocalCdnCircuit(maxFails = 2, cooldownMs = 60_000L)
        c.onFailure(t0)
        c.onFailure(t0)
        val afterExpiry = t0 + 60_000L + 123L
        assertFalse(c.isOpen(afterExpiry))
        // 到期后的真实失败（未先成功）会刷新冷却窗口
        assertTrue(c.onFailure(afterExpiry))
        assertTrue(c.isOpen(afterExpiry + 59_999L))
        assertFalse(c.isOpen(afterExpiry + 60_000L))
        assertEquals(3, c.failures())
    }
}
