package com.baqian.jmcomic.api

import android.util.Log
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * 本地 CDN 拦截器：把图片请求改写成本地加密链接，失败自动回落。
 *
 * 挂在 Coil 的 OkHttpClient 上，顺序是 **LocalCdnInterceptor → ImageRetryInterceptor**：
 * 前者决定「这一跳打不打本地」，后者负责「打到公网/JM 之后换线路自愈」。
 *
 * ## 判定
 *  - 只处理 GET，且只处理图片请求：路径含 `/media/`，或 host 命中 JM 图片线路池
 *    （`JMComicAPI.isImageRequest`，与 ImageRetryInterceptor 同一套判定）；
 *  - 已经是本地链接（路径以 `/i/` 开头）→ 直接放行，不重复改写；
 *  - `localCdnEnabled == false` / 地址为空 → 放行；
 *  - 内网地址被判定为 down → 放行（走公开 CDN / JM 直连）。
 *
 * ## 回落策略（本次进程内）
 * 失败定义与服务端约定一致：**连接异常 / 5xx / 200 但 0 字节**。
 *  - 连续 2 次失败 → `localDown`，之后所有图片请求直接放行原 URL；
 *  - 同时记一个 60 秒冷却截止时间，到点后允许再试一次（试成功就清空失败计数）；
 *  - 4xx（400 token 错 / 410 过期 / 404 没这张图）**不算**本地不可用：只让**本次请求**
 *    回落（400/410 说明服务在线，只是这条链接不对；404 说明图本来就没有）；
 *  - 配置改动（开关/地址）会重置失败计数，用户在设置页点「测试连接」成功后也会重置。
 *
 * ## 性能
 * `prefs` 只在 Application 初始化时读一次、之后靠 Flow 更新到这里的 @Volatile 字段，
 * `intercept()` 里绝不做磁盘 IO / suspend 调用。
 */
class LocalCdnInterceptor(
    private val apiProvider: () -> JMComicAPI? = { null },
) : Interceptor {

    companion object {
        private const val TAG = "LocalCdnIcp"

        /** 连续失败多少次判定本地 CDN 不可用 */
        private const val MAX_FAILS = 2

        /** 判定不可用后的冷却时间（毫秒） */
        private const val COOLDOWN_MS = 60_000L

        @Volatile private var enabled: Boolean = false

        @Volatile private var base: String = ""

        /**
         * 熔断状态机（计数 / 冷却截止时间）。纯 Kotlin，见 [LocalCdnCircuit]。
         * v1.2.6 起「调用方取消」不再计入失败，只有真实的连接失败 / 超时 / 空 body 才计数。
         */
        private val circuit = LocalCdnCircuit(MAX_FAILS, COOLDOWN_MS)

        /** Application 初始化 / Flow 变化时调用；配置变了就重置失败状态 */
        /**
     * 本地 CDN 是否「确认可达」。
     *
     * 为什么需要它：拦截器在图片请求路径上，一旦本地机器不在同一网络，
     * 每张图都要等到连接超时（图片 loader 的 connectTimeout 是 15s）才回落，
     * 表现为「大部分图片加载不出来 / 页面像卡死」。这里由后台探活（1.2s 短超时）
     * 决定是否改写 URL：不可达就直接走公开 CDN，代价只有一次探活。
     */
    @Volatile private var available = false
    fun setAvailable(ok: Boolean) { available = ok }
    fun isAvailable(): Boolean = available

    fun updateConfig(url: String, on: Boolean) {
            val nb = LocalCdn.normalizeBase(url)
            if (nb != base || on != enabled) {
                Log.i(TAG, "本地 CDN 配置：enabled=$on base=${if (nb.isEmpty()) "<空>" else nb}")
                circuit.reset()
            }
            base = nb
            enabled = on
        }

        /** 当前是否处于「判定不可用 + 冷却中」 */
        fun isDown(nowMs: Long = System.currentTimeMillis()): Boolean =
            circuit.isOpen(nowMs)

        /** 设置页「测试连接」成功后调用：清空失败计数，立刻恢复走本地 */
        fun reset() {
            circuit.reset()
        }

        /** 记录一次成功（清空失败计数） */
        fun noteSuccess() {
            circuit.onSuccess()
        }

        /**
         * 记录一次**真实失败**（连接失败 / 超时 / 200 但 0 字节）；达到阈值就进入 60 秒冷却。
         * 调用方主动取消不要走这里，走 [noteCanceled]。
         */
        fun noteFailure(nowMs: Long = System.currentTimeMillis()) {
            if (circuit.onFailure(nowMs)) {
                Log.w(TAG, "本地 CDN 连续失败 ${circuit.failures()} 次 → 回落原地址，${COOLDOWN_MS / 1000}s 后再试")
            }
        }

        /** 记录一次调用方取消：Coil 取消在飞请求不是本地 CDN 故障，不计失败、不触发冷却。 */
        fun noteCanceled() {
            circuit.onCanceled()
        }

        fun currentBase(): String = base

        fun isEnabled(): Boolean = enabled

        /** 调试/诊断用 */
        fun statusText(): String = buildString {
            append("enabled=").append(enabled)
            append(" base=").append(base.ifEmpty { "<未设置>" })
            append(" fails=").append(circuit.failures())
            if (isDown()) append(" (冷却中)")
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET") return chain.proceed(request)

        // 快照一次，避免判断与改写之间被别的线程改掉
        val cfgBase = base
        if (!enabled || cfgBase.isEmpty()) return chain.proceed(request)
        // 尚未确认可达（手机不在家里局域网 / 机器关机）→ 不改写，直接走公开 CDN。
        // 这一步把「每张图等 15s 连接超时」降级成「后台 2s 探活失败后完全不走本地」。
        if (!available) return chain.proceed(request)

        val url = request.url
        if (url.encodedPath.startsWith("/i/")) return chain.proceed(request)
        if (!isImageRequest(url)) return chain.proceed(request)
        if (isDown()) return chain.proceed(request)

        val path = LocalCdn.pathOf(url.toString()) ?: return chain.proceed(request)
        // 收藏页的封面请求带 X-Pin: 1 → 这一张首次加载就 pin 住（服务端 pinned=1 永不淘汰）。
        // 头只在改写这一步读，改写后的请求会把头剥掉，别让它跑到服务端/官方 CDN 上。
        val pin = request.header(LocalCdn.PIN_HEADER) == "1"
        val localUrl = LocalCdn.urlFor(cfgBase, path, pin = pin)
        if (localUrl.isEmpty()) return chain.proceed(request)

        val rewritten: Request = request.newBuilder()
            .url(localUrl)
            .removeHeader(LocalCdn.PIN_HEADER)
            .build()

        val local: Response = try {
            chain.proceed(rewritten)
        } catch (e: IOException) {
            // 调用方主动取消（翻页 / 预加载重启 / 滑出屏幕时 Coil 会 cancel 在飞请求）不是
            // 本地 CDN 的故障：OkHttp 对已取消的调用抛 IOException("Canceled")。旧实现把它
            // 计入 fails，两次取消就触发 60s 冷却，整段页面直连官方、从不进本地缓存。
            if (chain.call().isCanceled()) {
                Log.d(TAG, "本地 CDN 请求被调用方取消（不计失败）")
                noteCanceled()
                throw e
            }
            // 连接层失败（拒绝连接/超时/DNS）—— 本地机器没开或不在同一网络
            Log.w(TAG, "本地 CDN 连接失败(${e.javaClass.simpleName})，回落 ${url.host}")
            noteFailure()
            return chain.proceed(request)
        }

        if (local.code == 304) {
            // 服务端 ETag 命中：正常结果，不算失败
            noteSuccess()
            return local
        }
        if (!local.isSuccessful) {
            // 5xx 与 4xx 都只影响「这一张图」，不判定本地 CDN 不可用：
            // 服务端对「上游这条线路 502/确实没有这张图」都会透传 5xx/404，
            // 若按失败计数，连续两张坏图就会让整个本地 CDN 冷却 60s（AUDIT-v1.1.1 P1-3）。
            Log.w(TAG, "本地 CDN ${local.code}，本次回落 ${url.host}（不影响本地可用状态）")
            local.close()
            return chain.proceed(request)
        }
        if (isEmpty(local)) {
            // 200 但 0 字节：JM 线路上偶发的坏响应，本地也会透传出来
            Log.w(TAG, "本地 CDN 返回空 body，回落 ${url.host}")
            noteFailure()
            local.close()
            return chain.proceed(request)
        }

        noteSuccess()
        return local
    }

    /** 图片请求判定：与 ImageRetryInterceptor 一致（/media/ 或命中线路池） */
    private fun isImageRequest(url: HttpUrl): Boolean {
        if (url.encodedPath.contains("/media/")) return true
        return try {
            apiProvider()?.isImageRequest(url) == true
        } catch (e: Exception) {
            false
        }
    }

    /** 200 但 0 字节 / 读不到内容 */
    private fun isEmpty(resp: Response): Boolean {
        val body = resp.body ?: return true
        if (body.contentLength() == 0L) return true
        return try {
            resp.peekBody(1).bytes().isEmpty()
        } catch (e: Exception) {
            false
        }
    }
}
