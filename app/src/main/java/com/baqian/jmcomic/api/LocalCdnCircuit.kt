package com.baqian.jmcomic.api

/**
 * 本地 CDN 的熔断状态机（v1.2.6 从 [LocalCdnInterceptor] 里抽出来的纯 Kotlin 逻辑，零 Android 依赖）。
 *
 * 规则与旧实现一致：连续 [maxFails] 次**真实失败**后进入 [cooldownMs] 毫秒冷却；冷却期内
 * [isOpen] 为 true，拦截器直接把图片放行到原地址；一次成功或 [reset] 清零。
 *
 * 为什么要单独成类：2026-12-30 对局域网 CDN 的取证发现「连续失败」把**调用方取消**也算了进去——
 * 阅读页预加载随翻页重启、展示中的图滑出屏幕，Coil 都会 cancel 在飞请求，OkHttp 抛
 * `IOException("Canceled")`。两次取消就触发 60 秒冷却，导致整段页面直连官方 CDN、从不进本地缓存。
 * 取消不是本地 CDN 的故障：必须走 [onCanceled]（不改变任何计数），只有连接失败 / 超时 / 空 body
 * 才走 [onFailure]。做成纯状态机后这条规则可以用 JVM 单测钉住，不再只靠真机日志发现回归。
 *
 * 线程安全：OkHttp 的多个分发线程会并发上报，所有读写都在实例锁内。
 */
class LocalCdnCircuit(
    private val maxFails: Int = 2,
    private val cooldownMs: Long = 60_000L
) {
    private var failures: Int = 0
    private var downUntilMs: Long = 0L

    /** 当前是否处于冷却中（失败数已达阈值且未到期）。 */
    @Synchronized
    fun isOpen(nowMs: Long): Boolean = failures >= maxFails && nowMs < downUntilMs

    /** 当前连续失败计数（诊断/状态文本用）。 */
    @Synchronized
    fun failures(): Int = failures

    /** 一次真实成功：清零失败计数并解除冷却。 */
    @Synchronized
    fun onSuccess() {
        failures = 0
        downUntilMs = 0L
    }

    /**
     * 一次真实失败（连接异常 / 超时 / 200 但 0 字节）。
     *
     * @return true 表示本次失败让熔断器进入或刷新了冷却（调用方据此打日志）。
     */
    @Synchronized
    fun onFailure(nowMs: Long): Boolean {
        failures += 1
        if (failures >= maxFails) {
            downUntilMs = nowMs + cooldownMs
            return true
        }
        return false
    }

    /**
     * 调用方主动取消：不是本地 CDN 的故障，不计失败、不影响冷却。
     *
     * 保留这个方法而不是让调用方直接忽略，是为了把「取消属于哪一类」写在状态机的 API 里，
     * 后来者不会再顺手把它并进 [onFailure]。
     */
    fun onCanceled() {
        // 故意为空：取消只结束这一次请求，不改变熔断状态。
    }

    /** 配置变化 / 设置页「测试连接」成功后调用：清空失败计数并立即解除冷却。 */
    @Synchronized
    fun reset() {
        failures = 0
        downUntilMs = 0L
    }
}
