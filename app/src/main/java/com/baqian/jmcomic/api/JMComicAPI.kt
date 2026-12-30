package com.baqian.jmcomic.api

import android.content.Context
import android.util.Log
import com.baqian.jmcomic.data.local.PreferenceManager
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * JMComic API 层（v1.1 双模式）。
 *
 * ┌ PROXY（默认）：GET {serverUrl}/jm/jm/{endpoint} → 明文 JSON。
 * │   服务端负责 ts/Token/AES 解密、host 轮换，并把 img_host / images[].image 改写到本机。
 * └ DIRECT（兜底）：原逻辑直连 JM 官方 host：配置下发 → 随机 host → Token/AES 解密。
 *
 * 对外方法签名全部保持不变（UI 层大量调用），模式切换完全藏在内部：
 *  - bootstrap() 在 3.5s 预算内决定模式，失败也能进 DIRECT；
 *  - PROXY 连续失败 2 次自动降级 DIRECT（并打日志），当次请求就地用 DIRECT 重试；
 *  - 降级后（超过 60s 且 DIRECT 有请求成功）在后台回探一次 /jm/health，恢复即切回 PROXY（审计 P1-2）；
 *  - DIRECT 遇 403 / 非 JSON / 超时 → 立刻换 host，最多 3 条线路。
 */
class JMComicAPI(app: Context? = null) {

    enum class ApiMode { PROXY, DIRECT }

    companion object {
        private const val TAG = "JMComicAPI"

        /** 搜索每页 80 条（与官方一致，必须用它算总页数） */
        const val SEARCH_PAGE_SIZE = 80

        /** 广告端点 key 不含 ts（报告第 2 节） */
        private val AD_ENDPOINTS = setOf("ad_content_all", "advertise_all")

        /**
         * DIRECT 降级后多久允许回探服务端（审计 P1-2：降级原本是单向的）。
         * 60s：既不会因为服务端重启 5 秒就把整场会话判死，也不会太频繁地打扰服务端。
         */
        private const val RECOVER_PROBE_INTERVAL_MS = 60_000L

        private val ENDPOINTS = mapOf(
            "promote" to "promote", "latest" to "latest", "promote_list" to "promote_list",
            "search" to "search", "album" to "album", "comic_read" to "comic_read",
            "chapter" to "chapter", "hot_tags" to "hot_tags", "random_recommend" to "random_recommend",
            "serialization" to "serialization", "categories" to "categories",
            "categories/filter" to "categories/filter", "favorite" to "favorite",
            "favorite_folder" to "favorite_folder", "tags_favorite" to "tags_favorite",
            "tags_favorite_update" to "tags_favorite_update", "like" to "like",
            "watch_list" to "watch_list", "login" to "login", "register" to "register",
            "forgot" to "forgot", "logout" to "logout", "useredit" to "useredit",
            "blogs" to "blogs", "blog" to "blog", "novels" to "novels", "novel" to "novel",
            "novelchapters" to "novelchapters", "search_novels" to "search_novels",
            "videos" to "videos", "video" to "video", "latest_hanime" to "latest_hanime",
            "allgames" to "allgames", "game" to "game", "daily" to "daily",
            "daily_chk" to "daily_chk", "daily_list" to "daily_list",
            "daily_list/filter" to "daily_list/filter", "week" to "week",
            "week/filter" to "week/filter", "setting" to "setting",
            "album_download_2" to "album_download_2",
        )

        /** 获取可用 host 列表（供 Splash 使用）。刷新失败也能拿到内置池，永远非空。 */
        suspend fun getAvailableHosts(api: JMComicAPI): List<String> {
            api.hostPool.refresh()
            return api.hostPool.bareHosts()
        }
    }

    // ── 运行态 ──
    @Volatile
    var mode: ApiMode = ApiMode.DIRECT
        private set

    val isProxyMode: Boolean get() = mode == ApiMode.PROXY

    private val gson = Gson()
    private var host: String? = null
    private var jwtToken: String? = null
    private var avsCookie: String? = null

    /** 最近一次登录的用户名（推 token 给服务端时需要） */
    @Volatile private var lastUsername: String = ""

    /** 当前图片线路（封面/内容图前缀）；PROXY 模式下固定为 {server}/jm/img */
    internal var imgHost: String? = null

    private val hostPool = HostPool()
    private val imgPool = ImageHostPool()

    /** PROXY 连续失败计数：>=2 次自动降级 DIRECT */
    @Volatile private var proxyFailStreak = 0

    /**
     * 最近一次「被降级进 DIRECT」的时间戳（毫秒，0 = 没降过）。
     * 用途见 [maybeRecoverProxy]：降级超过 [RECOVER_PROBE_INTERVAL_MS] 后尝试回探服务端。
     */
    @Volatile private var degradedAt = 0L

    /** 上次恢复探测的时间（节流用，避免每个成功请求都去打一次 /jm/health） */
    @Volatile private var lastRecoveryProbeAt = 0L

    /** 恢复探测是否在飞：并发请求只允许一个探测，避免探测风暴 */
    private val recoveryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val serverClient = ServerClient(
        client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()
    ) {
        // 日志/收藏/阅读都需要身份：代理层会把这两个头透传给上游。
        // X-JM-Key 是 `/jm/api/…`（token/status/favorites/sync）的共享密钥：
        // 服务端配置 api_key 后不带它会被 401 打回；空值由 ServerClient 过滤掉。
        buildMap {
            jwtToken?.let { put("Authorization", "Bearer $it") }
            avsCookie?.let { put("Cookie", "AVS=$it") }
            if (SERVER_API_KEY.isNotEmpty()) put("X-JM-Key", SERVER_API_KEY)
        }
    }

    /** 探测/健康检查专用：必须短超时，bootstrap 只有 2.5s 预算 */
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(1200, TimeUnit.MILLISECONDS)
        .callTimeout(1200, TimeUnit.MILLISECONDS)
        .build()

    /** 业务请求客户端；callTimeout 收紧到 12s，避免 3 条线路重试把 UI 拖死 */
    internal val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** 后台任务（配置刷新、/setting 预热、token 上报）不占用调用方协程 */
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** bootstrap 串行化：App 与 Splash 可能同时触发，避免重复探测/重复切换 */
    private val bootstrapMutex = Mutex()

    @Volatile private var bootstrappedAt = 0L

    /** 上次 bootstrap 用的配置指纹（enabled + 地址）；设置页改了任一项就必须重新探测 */
    @Volatile private var bootstrapKey = ""

    private var prefsRef: PreferenceManager? = app?.let { PreferenceManager(it) }

    init {
        // 构造即给一套可用的默认线路，保证 bootstrap 之前的调用也不会「没有 host」
        host = hostPool.random()
        imgHost = imgPool.pickRandom()
    }

    fun bindContext(ctx: Context) { prefsRef = PreferenceManager(ctx) }

    // ─────────────────────────── 基础访问器（对外契约） ───────────────────────────

    /** 设置直连 host；裸域名自动补 https://（Splash 两种传法都兼容） */
    fun setHost(h: String) {
        var s = h.trim().trimEnd('/')
        if (s.isEmpty()) return
        if (!s.startsWith("http")) s = "https://$s"
        s = s.replace("https://https://", "https://").replace("http://https://", "https://")
        host = s
    }

    fun getHost() = host
    fun setImgHost(h: String) {
        val clean = h.trim().trimEnd('/')
        imgHost = clean
        // 代理地址不进图片池（换线逻辑由服务端做）
        if (clean.isNotEmpty() && !clean.endsWith(ImageHostPool.PROXY_SUFFIX)) imgPool.forceSet(clean)
    }
    fun getImgHost() = imgHost
    fun setJwtToken(t: String?) { jwtToken = t }
    fun setAvsCookie(c: String?) { avsCookie = c }
    fun getJwtToken() = jwtToken
    fun getAvsCookie() = avsCookie

    // ─────────────────────────── 启动引导 ───────────────────────────

    /**
     * 启动引导：决定 PROXY / DIRECT。
     *
     * 硬性约束：整体不阻塞超过 3.5s。
     *  - 有 serverUrl 且 {serverUrl}/jm/health 2.5s 内 200 → PROXY；
     *  - 否则立刻进 DIRECT（host/图片线路直接用内置池就绪），远端配置与 /setting
     *    在后台协程补齐 —— 这样即使配置源/官方站很慢，也绝不会卡住启动页。
     *
     * 幂等：同一配置（启用状态 + 地址）30s 内重复调用直接返回当前模式；
     * 配置一变（用户改地址/关开关）指纹就变，必须重新探测。
     * 并发调用由互斥锁串行化。
     */
    suspend fun bootstrap(): ApiMode = bootstrapMutex.withLock {
        val p = prefsRef
        val enabled = try { p?.serverEnabled?.first() ?: true } catch (_: Exception) { true }
        val configured = try {
            val saved = p?.getServerUrl()?.trim()?.trimEnd('/') ?: ""
            // 一次性迁移：设备上存的是已失效的旧地址时，直接换成新默认值并落盘，
            // 否则老用户升级后仍然对着一个打不通的域名，表现为「全部图片/详情都加载不出来」。
            if (saved in PreferenceManager.LEGACY_SERVER_URLS) {
                // 这些地址对应的公网代理已下线，清空 → 直连 JM（图片只走本地缓存/本地 CDN/官方 CDN）
                runCatching { p?.setServerUrl("") }
                ""
            } else saved
        } catch (_: Exception) { "" }
        val key = "$enabled|$configured"
        val fresh = bootstrappedAt > 0 && System.currentTimeMillis() - bootstrappedAt < 30_000L
        if (fresh && key == bootstrapKey) return@withLock mode
        // 探测是阻塞式 OkHttp 调用，必须切到 IO，绝不能跑在启动页的 Main 上
        val result = withContext(Dispatchers.IO) { runBootstrap(enabled, configured) }
        bootstrapKey = key
        bootstrappedAt = System.currentTimeMillis()
        result
    }

    private suspend fun runBootstrap(enabled: Boolean, configured: String): ApiMode {
        val t0 = System.currentTimeMillis()

        if (enabled && configured.isNotEmpty() && configured != "-") {
            val ok = withTimeoutOrNull(2500) { probeServer(configured) } ?: false
            if (ok) {
                enterProxy(configured)
                Log.i(TAG, "bootstrap → PROXY ($configured) 用时 ${System.currentTimeMillis() - t0}ms")
                return ApiMode.PROXY
            }
            Log.w(TAG, "bootstrap → 服务端不可用，回退 DIRECT 用时 ${System.currentTimeMillis() - t0}ms")
        } else {
            Log.i(TAG, "bootstrap → 未启用/未配置服务端，直接 DIRECT")
        }

        enterDirect("bootstrap")
        return ApiMode.DIRECT
    }

    /**
     * 健康检查：地址允许写成 `http://host` 或 `http://host/jm`（两种都归一成站点根），
     * 依次试 {root}/jm/health 与 {root}/health，任一 200 即视为可用。
     */
    suspend fun probeServer(url: String): Boolean = withContext(Dispatchers.IO) {
        for (cand in UrlRules.healthCandidates(url)) {
            try {
                probeClient.newCall(Request.Builder().url(cand).get().build()).execute().use {
                    if (it.code == 200) return@withContext true
                }
            } catch (_: Exception) { /* 换下一个候选 */ }
        }
        false
    }

    /** 设置页「测试连接」用；成功后立刻切到 PROXY，失败保持现状（并让下次 bootstrap 重新判定） */
    /**
     * 图片 token 模式：`off` / `optional` / `required` / `unknown`（还没问过服务端）。
     *
     * 由 [signImageUrls] 第一次调用时从服务端响应里学到并缓存：
     *  - `off`：服务端没开加密 → 以后不再白问一次；
     *  - 老服务端没有这个端点（404）也记 `off`，退回明文 imgHost+path。
     */
    @Volatile private var imgTokenMode: String = "unknown"
    fun imgTokenMode(): String = imgTokenMode

    /**
     * 把一批图片地址换成**服务端签发的加密 token** 地址。
     *
     * 为什么让服务端签、而不是 App 自己算：密钥只存在服务端。
     * App 只拿到"就这批路径、就这段时间"有效的 token，拿不到能签任意路径的钥匙
     * （本地 CDN 那种把 secret 打进 APK 的做法放在公网服务上不安全）。
     *
     * 返回 old→new 映射；空表表示"保持原地址"：非 PROXY、路径不是自家、
     * 服务端不支持（老版本 404）、或服务端明确关闭了加密。
     */
    suspend fun signImageUrls(urls: List<String>): Map<String, String> {
        if (mode != ApiMode.PROXY || imgTokenMode == "off") return emptyMap()
        val root = serverClient.baseUrl()
        if (root.isEmpty()) return emptyMap()
        val restByUrl = LinkedHashMap<String, String>()
        val paths = LinkedHashSet<String>()
        for (u in urls) {
            if (u.isEmpty()) continue
            val rest = UrlRules.restOfProxyImage(u, root) ?: continue
            restByUrl[u] = rest
            paths += rest
        }
        if (paths.isEmpty()) return emptyMap()

        val res = serverClient.postApiAction("imgtok", mapOf("paths" to paths.toList()))
        val text = (res as? ProxyResult.Ok)?.text
        if (text == null) {
            // Rejected（老服务端/未实现）与 Down 都按"没开"处理，避免每章都白问一次
            imgTokenMode = "off"
            if (res is ProxyResult.Down) Log.w(TAG, "imgtok 不可用，图片继续用明文路径")
            return emptyMap()
        }
        val parsed = try {
            Gson().fromJson(text, Map::class.java) as? Map<*, *>
        } catch (_: Exception) {
            null
        }
        val modeStr = parsed?.get("mode")?.toString()?.lowercase().orEmpty()
        imgTokenMode = if (modeStr in setOf("off", "optional", "required")) modeStr else "off"
        val tokensRaw = parsed?.get("tokens") as? Map<*, *>
        if (tokensRaw.isNullOrEmpty()) return emptyMap()
        val out = HashMap<String, String>(restByUrl.size)
        for ((u, rest) in restByUrl) {
            val tok = tokensRaw[rest]?.toString()?.takeIf { it.isNotBlank() } ?: continue
            out[u] = UrlRules.tokenImageUrl(root, tok, rest)
        }
        if (out.isNotEmpty()) Log.i(TAG, "imgtok: ${out.size} 个图片地址已换成 token（$imgTokenMode）")
        return out
    }

    suspend fun applyServerUrl(url: String): Boolean {
        val base = url.trim().trimEnd('/')
        if (base.isEmpty()) { enterDirect("用户清空服务端"); return false }
        val ok = probeServer(base)
        if (ok) enterProxy(base) else { bootstrappedAt = 0; Log.w(TAG, "测试连接失败: $base") }
        return ok
    }

    /** 与 applyServerUrl 同义（给不同命名的调用方留的别名） */
    suspend fun testServer(url: String): Boolean = applyServerUrl(url)

    private fun enterProxy(url: String) {
        val raw = url.trim().trimEnd('/')
        if (raw.isEmpty()) { enterDirect("服务端地址为空"); return }
        mode = ApiMode.PROXY
        proxyFailStreak = 0
        degradedAt = 0L        // 已回到 PROXY：清掉降级标记，不再触发恢复探测
        serverClient.setBase(raw)               // 内部会把结尾的 /jm 去掉，存成站点根
        val root = serverClient.baseUrl()
        // 图片统一走服务端：{root}/jm/img（服务端做 CDN failover + 落盘缓存）
        imgHost = UrlRules.imageHost(root)
        Log.i(TAG, "进入 PROXY：root=$root img=$imgHost")
    }

    /** 进 DIRECT：立刻可用（内置池），远端配置与 img_host 后台补 */
    private fun enterDirect(reason: String) {
        mode = ApiMode.DIRECT
        proxyFailStreak = 0
        // 记录降级时刻：DIRECT 期间每次请求成功后会据此判断是否该回探服务端（见 maybeRecoverProxy）
        degradedAt = System.currentTimeMillis()
        serverClient.setBase("")
        imgPool.leaveProxy()
        val cur = host
        if (cur.isNullOrEmpty() || cur.contains(ImageHostPool.PROXY_SUFFIX) || cur !in hostPool.candidates()) {
            setHost(hostPool.random())
        }
        if (imgHost.isNullOrEmpty() || imgHost!!.endsWith(ImageHostPool.PROXY_SUFFIX)) {
            setImgHost(imgPool.pickRandom())
        }
        Log.i(TAG, "进入 DIRECT（$reason）：host=$host img=$imgHost")
        // 预热永远放后台，绝不占用 bootstrap 的 3.5s 预算
        ioScope.launch { runCatching { warmUpDirect() } }
    }

    /** PROXY 判死 → 降级；同一轮只降一次 */
    private fun switchToDirect(reason: String) {
        if (mode == ApiMode.DIRECT) return
        Log.w(TAG, "PROXY 降级为 DIRECT：$reason")
        enterDirect(reason)
    }

    /**
     * DIRECT 期间周期性回探服务端（审计 P1-2：「PROXY→DIRECT 是单向的」修复）。
     *
     * 为什么需要：`proxyFailStreak >= 2` 一次性降级后，只有 bootstrap（启动页/设置页）会重新探测，
     * 于是「服务端重启 5 秒」就能让本次会话永久直连 —— 本地 CDN 缓存明明可用却再也用不上。
     *
     * 触发时机刻意放在「DIRECT 请求刚成功」之后：此刻网络证明是通的，探测代价最低，
     * 且不会与失败态抢带宽。整段跑在 ioScope，绝不阻塞当前请求。
     * 成功 → 切回 PROXY 并清空降级标记；失败 → 什么都不做（下次成功请求再试，天然退避）。
     */
    private fun maybeRecoverProxy() {
        if (mode != ApiMode.DIRECT) return
        val now = System.currentTimeMillis()
        if (degradedAt == 0L) return                                   // 不是被降级进来的
        if (now - degradedAt < RECOVER_PROBE_INTERVAL_MS) return        // 刚降级，先让直连跑一会儿
        if (now - lastRecoveryProbeAt < RECOVER_PROBE_INTERVAL_MS) return  // 探测节流
        if (!recoveryInFlight.compareAndSet(false, true)) return        // 已有探测在飞
        lastRecoveryProbeAt = now
        ioScope.launch {
            try {
                val p = prefsRef
                // 用户关掉服务端开关 / 没配地址时不该回探（否则「永远直连」变成「永远探测」）
                val enabled = try { p?.serverEnabled?.first() ?: true } catch (_: Exception) { true }
                val url = try { p?.getServerUrl()?.trim()?.trimEnd('/') ?: "" } catch (_: Exception) { "" }
                if (!enabled || url.isEmpty() || url == "-") return@launch
                val ok = try { probeServer(url) } catch (_: Exception) { false }
                if (ok) {
                    enterProxy(url)
                    degradedAt = 0L
                    Log.i(TAG, "恢复探测成功，DIRECT → PROXY：$url")
                } else {
                    Log.i(TAG, "恢复探测失败，继续 DIRECT：$url")
                }
            } finally {
                recoveryInFlight.set(false)
            }
        }
    }

    /** DIRECT 预热：拉官方配置（随机 host）+ /setting 取 img_host；全部失败也能用内置池 */
    private suspend fun warmUpDirect() {
        hostPool.refresh()
        val cur = host
        if (cur.isNullOrEmpty() || cur !in hostPool.candidates()) setHost(hostPool.random())
        ensureImgHost()
        // /setting 的 img_host 每次随机下发一条线路，拿到就换
        val setting = rawGet("setting", mapOf("app_img_shunt" to "1", "express" to "", "t" to (System.currentTimeMillis() / 1000)))
        applyImgHostFromSetting(parse<Map<String, Any?>>(setting))
    }

    private fun ensureImgHost() {
        val cur = imgHost
        if (cur.isNullOrEmpty() || (mode == ApiMode.DIRECT && cur.endsWith(ImageHostPool.PROXY_SUFFIX))) {
            setImgHost(imgPool.pickRandom())
        }
    }

    /** /setting 下发值归一：DIRECT 取 img_host 直接当当前线路（官方随机），PROXY 固定服务端 */
    private fun applyImgHostFromSetting(d: Map<String, Any?>?) {
        if (mode == ApiMode.PROXY) {
            serverClient.baseUrl().takeIf { it.isNotEmpty() }?.let { imgHost = "$it${ImageHostPool.PROXY_SUFFIX}" }
            return
        }
        val ih = d?.get("img_host")?.toString()?.trim().orEmpty()
        if (ih.isEmpty()) return
        imgPool.setFromSetting(listOf(ih))
        setImgHost(ih)
    }

    /** 初始化 host（兼容旧调用）：官方是随机挑一条，idx 只为签名兼容保留 */
    suspend fun initHost(idx: Int = 0): String = withContext(Dispatchers.IO) {
        hostPool.refresh()
        setHost(hostPool.random())
        ensureImgHost()
        host ?: HostPool.norm(HostPool.BUILTIN[0])
    }

    // ─────────────────────────── 图片线路 ───────────────────────────

    /**
     * 换图片线路并更新 imgHost（封面加载失败时由 Coil 拦截器 / UI 调用）。
     * PROXY 模式固定走服务端，不做轮换（服务端自己 failover），直接返回当前值。
     */
    fun rotateImgHost(): String {
        if (mode == ApiMode.PROXY) {
            val base = serverClient.baseUrl()
            if (base.isNotEmpty()) {
                val fixed = "$base${ImageHostPool.PROXY_SUFFIX}"
                imgHost = fixed
                return fixed
            }
        }
        val next = imgPool.rotate()
        imgHost = next
        Log.i(TAG, "换图片线路 → $next")
        return next
    }

    /** 这条请求是不是图片请求（拦截器只对图片做换线路重试） */
    fun isImageRequest(url: HttpUrl): Boolean {
        if (url.encodedPath.contains("/media/")) return true
        if (imgPool.containsHost(url.host)) return true
        val base = serverClient.baseUrl()
        if (base.isNotEmpty()) {
            val bh = base.toHttpUrlOrNull()?.host
            if (bh != null && bh.equals(url.host, ignoreCase = true) && url.encodedPath.startsWith(ImageHostPool.PROXY_SUFFIX)) return true
        }
        return false
    }

    /**
     * 应用 JM3 云端下发的图片线路（v1.2.7，登录服 `/api/jm3/cdn-pool` 的清单）。
     *
     * 只更新 [ImageHostPool] 的**云端层**，刻意不动 `imgHost` 与 mode：
     *  - 当前线路由 `/setting` 与 rotate() 决定，云端清单只是多几条可轮换的候选；
     *  - PROXY 模式下 `imgHost` 固定为 `{server}/jm/img`（服务端自己 failover），这里同样不碰。
     * 返回生效条数；0 表示这批一条都不合法，池子保持原样。
     */
    internal fun applyJm3ServerHosts(hosts: List<String>): Int {
        val n = imgPool.setCloudHosts(hosts)
        if (n > 0) Log.i(TAG, "JM3 云端图片线路入池：$n 条（池 ${imgPool.all().size} 条）")
        return n
    }

    /** 生成「同 path 换一条图片线路」的 URL；换不动（代理模式/解析失败）返回 null */
    fun alternateImageUrl(url: HttpUrl): HttpUrl? {
        val before = imgHost
        val base = rotateImgHost().takeIf { it.isNotEmpty() } ?: return null
        if (base == before) return null
        val nb = base.toHttpUrlOrNull() ?: return null
        return url.newBuilder()
            .scheme(nb.scheme)
            .host(nb.host)
            .port(nb.port)
            .build()
    }

    // ─────────────────────────── 请求核心 ───────────────────────────

    private fun buildQuery(url: String, params: Map<String, Any?>?): String {
        if (params.isNullOrEmpty()) return url
        val ub = url.toHttpUrl().newBuilder()
        params.forEach { (k, v) -> if (v != null) ub.addQueryParameter(k, v.toString()) }
        return ub.build().toString()
    }

    private fun authHeaders(): Map<String, String> = buildMap {
        jwtToken?.takeIf { it.isNotEmpty() }?.let { put("Authorization", "Bearer $it") }
        avsCookie?.takeIf { it.isNotEmpty() }?.let { put("Cookie", "AVS=$it") }
    }

    /**
     * 统一请求入口：按模式分发 + 运行期降级。
     * 返回「负载 JSON 文本」，失败返回 null（绝不抛给 UI）。
     */
    private suspend fun req(
        method: String,
        endpoint: String,
        params: Map<String, Any?>? = null,
        data: Map<String, Any?>? = null,
        formData: Map<String, String>? = null,
    ): String? = withContext(Dispatchers.IO) {
        if (mode == ApiMode.PROXY) {
            when (val r = serverClient.request(method, endpoint, params, data, formData)) {
                is ProxyResult.Ok -> {
                    proxyFailStreak = 0
                    return@withContext r.text
                }
                ProxyResult.Unauthorized -> {
                    // 401 = 需要登录（服务端全线路空页的统一语义）。
                    // 这里**不回退直连**：直连同样 401、同样没有内容，回退只会白等一次 12s 超时；
                    // 服务端既然回了 401 就说明它还活着，所以顺手把失败计数清零，避免误降级。
                    // 返回 null 交给阅读页走「内容为空 → 请先登录」的提示。
                    proxyFailStreak = 0
                    Log.w(TAG, "PROXY 401 需要登录（不回退直连）：$endpoint")
                    return@withContext null
                }
                ProxyResult.Rejected -> {
                    // 服务端在线，只是这个端点被拒/没实现（404/405 等）：不降级，本次用直连兜住数据
                    Log.w(TAG, "PROXY 端点被拒（不降级）：$endpoint")
                    val text = directRequest(method, endpoint, params, data, formData)
                    if (text != null) maybeRecoverProxy()
                    return@withContext text
                }
                ProxyResult.Down -> {
                    proxyFailStreak++
                    Log.w(TAG, "PROXY 失败 ${proxyFailStreak}/2：$endpoint")
                    if (proxyFailStreak >= 2) switchToDirect("PROXY 连续 2 次失败")
                    // 降级/计数后立刻用 DIRECT 兜一次，避免用户看到空白
                    val text = directRequest(method, endpoint, params, data, formData)
                    if (text != null) maybeRecoverProxy()
                    return@withContext text
                }
            }
        }
        // 已经在 DIRECT：请求成功说明网络可用，顺带做一次「是否该切回 PROXY」的回探（后台、不阻塞）
        val text = directRequest(method, endpoint, params, data, formData)
        if (text != null) maybeRecoverProxy()
        text
    }

    private sealed class DirectResult {
        data class Ok(val text: String) : DirectResult()
        /** 鉴权类错误（换线路没用，直接失败） */
        object Auth : DirectResult()
        /** 换一条线路再试（403 / 非 JSON / 超时 / 空 body） */
        object Fail : DirectResult()
    }

    /**
     * DIRECT：最多 3 条线路，403 / 非 JSON / 空 body / 异常都立即换线。
     */
    private suspend fun directRequest(
        method: String,
        endpoint: String,
        params: Map<String, Any?>?,
        data: Map<String, Any?>?,
        formData: Map<String, String>?,
    ): String? {
        val tried = LinkedHashSet<String>()
        for (i in 0 until HostPool.MAX_TRIES) {
            val baseUrl = hostPool.pick(tried) ?: break
            tried.add(baseUrl)
            when (val r = directOnce(method, baseUrl, endpoint, params, data, formData)) {
                is DirectResult.Ok -> {
                    hostPool.markOk(baseUrl)
                    if (host != baseUrl) setHost(baseUrl)
                    return r.text
                }
                DirectResult.Auth -> return null
                DirectResult.Fail -> {
                    hostPool.markBad(baseUrl)
                    if (host == baseUrl) setHost(hostPool.random())
                    Log.w(TAG, "线路失败，换线重试：$baseUrl（$endpoint）")
                }
            }
        }
        // 一轮全挂：清空坏线记录，下一轮重新随机（否则会永久退化成单线路）
        hostPool.clearBad()
        Log.e(TAG, "DIRECT 全部线路失败：$endpoint")
        return null
    }

    private fun directOnce(
        method: String,
        baseUrl: String,
        endpoint: String,
        params: Map<String, Any?>?,
        data: Map<String, Any?>?,
        formData: Map<String, String>?,
    ): DirectResult {
        val ts = System.currentTimeMillis() / 1000
        val builder = try {
            val url = buildQuery("$baseUrl/${endpoint.trimStart('/')}", params)
            Request.Builder().url(url)
                .header("Tokenparam", "$ts,${CryptoUtils.getVersion()}")
                .header("Token", CryptoUtils.makeToken(ts))
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 JMComic/${CryptoUtils.getVersion()}")
        } catch (e: Exception) {
            Log.w(TAG, "URL 非法 $baseUrl/$endpoint: ${e.message}")
            return DirectResult.Fail
        }
        authHeaders().forEach { (k, v) -> builder.header(k, v) }
        when (method.uppercase()) {
            "POST" -> when {
                formData != null -> {
                    val fb = FormBody.Builder()
                    formData.forEach { (k, v) -> fb.add(k, v) }
                    builder.post(fb.build())
                }
                data != null -> builder.post(Gson().toJson(data).toRequestBody("application/json".toMediaType()))
                else -> builder.post(ByteArray(0).toRequestBody(null))
            }
            else -> {}
        }

        return try {
            client.newCall(builder.build()).execute().use { resp ->
                // 401：登录态问题，换线路无意义
                if (resp.code == 401) { Log.w(TAG, "401 需要登录：$endpoint"); return@use DirectResult.Auth }
                if (!resp.isSuccessful) {
                    Log.w(TAG, "HTTP ${resp.code}：$baseUrl/$endpoint")
                    return@use DirectResult.Fail
                }
                val body = resp.body?.string()
                if (body.isNullOrBlank()) return@use DirectResult.Fail
                val trimmed = body.trim()

                val map = try {
                    Gson().fromJson(trimmed, Map::class.java) as? Map<*, *>
                } catch (_: Exception) {
                    null   // 非 JSON（HTML 错误页/空快照）→ 换线
                }
                if (map == null) {
                    // 裸 JSON 数组（如 /latest）也算正常响应
                    return@use if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                        DirectResult.Ok(trimmed)
                    } else DirectResult.Fail
                }

                val code = (map["code"] as? Number)?.toInt() ?: 200
                if (code != 200) {
                    // 业务错误：原样返回，让上层读到 errorMsg（如密码错误）
                    Log.w(TAG, "业务错误 code=$code：$endpoint ${map["errorMsg"] ?: ""}")
                    return@use DirectResult.Ok(trimmed)
                }
                val d = map["data"]
                val text = when {
                    d is String -> when {
                        d.isEmpty() -> "{}"
                        endpoint in AD_ENDPOINTS -> CryptoUtils.decryptAdResponse(d)
                        else -> CryptoUtils.decryptResponse(d, ts)
                    }
                    d != null -> Gson().toJson(d)
                    // 没有 data 包裹时，body 本身就是负载
                    else -> trimmed
                }
                if (text.isBlank()) DirectResult.Fail else DirectResult.Ok(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "请求异常 $baseUrl/$endpoint: ${e.javaClass.simpleName}: ${e.message}")
            DirectResult.Fail
        }
    }

    // ── 便捷包装（signature 与旧实现一致） ──
    private suspend fun rawGet(ep: String, p: Map<String, Any?>? = null) = req("GET", ep, params = p)
    private suspend fun get(ep: String, p: Map<String, Any?>? = null) = req("GET", ep, params = p)
    private suspend fun post(ep: String, d: Map<String, Any?>? = null) = req("POST", ep, data = d)
    private suspend fun postForm(ep: String, fd: Map<String, String>) = req("POST", ep, formData = fd)

    private inline fun <reified T> parse(json: String?): T? {
        if (json.isNullOrEmpty()) return null
        val trimmed = json.trim()
        // 解密结果是 JSON 数组时包装成 {"list": ...}，与 Map 型返回值兼容
        val wrapped = if (trimmed.startsWith("[")) "{\"list\":$trimmed}" else trimmed
        return try {
            Gson().fromJson(wrapped, T::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Parse err: ${e.message}"); null
        }
    }

    // ─────────────────────────── 账号 ───────────────────────────

    suspend fun login(u: String, p: String): Map<String, Any?>? {
        val r = parse<Map<String, Any?>>(postForm("login", mapOf("username" to u, "password" to p)))
        r?.let {
            it["jwttoken"]?.toString()?.let { t -> jwtToken = t }
            it["s"]?.toString()?.let { s -> avsCookie = s }
        }
        if (r != null) {
            lastUsername = u
            // 代理模式：把登录态推给服务端，供它做图片同步/代取 comic_read
            pushToken(u)
        }
        return r
    }

    suspend fun logout(): Map<String, Any?>? {
        val r = parse<Map<String, Any?>>(get("logout"))
        jwtToken = null; avsCookie = null
        return r
    }

    /**
     * 把登录态推给自建服务端（DESIGN B.2 / 服务端已实现）：
     *   POST {serverUrl}/jm/api/token
     *   {"jwttoken": "...", "s": "...", "username": "..."}
     *
     * 只在 PROXY 模式且已有 jwt 时发；任何失败都静默（不影响登录/恢复流程）。
     * login() 与 DataRepository.restoreLogin() 都会调用。
     */
    suspend fun pushToken(username: String? = null): Boolean = withContext(Dispatchers.IO) {
        if (mode != ApiMode.PROXY) return@withContext false
        val base = serverClient.baseUrl()   // 站点根，已去掉 /jm 后缀
        val jwt = jwtToken
        if (base.isEmpty() || jwt.isNullOrEmpty()) return@withContext false
        val payload = gson.toJson(
            mapOf(
                "jwttoken" to jwt,
                "s" to (avsCookie ?: ""),
                "username" to (username ?: lastUsername).orEmpty(),
            )
        )
        try {
            // 超时兜底：这个调用不能拖慢登录
            val ok = withTimeoutOrNull(3000) {
                client.newCall(
                    Request.Builder().url(UrlRules.apiActionUrl(base, "token"))
                        .header("Accept", "application/json")
                        // 服务端配置 api_key 后 /jm/api/… 需要共享密钥，否则 401（本调用失败静默，不影响登录）
                        .apply { if (SERVER_API_KEY.isNotEmpty()) header("X-JM-Key", SERVER_API_KEY) }
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use {
                    Log.i(TAG, "pushToken → HTTP ${it.code}")
                    it.isSuccessful
                }
            } ?: false
            ok
        } catch (e: Exception) {
            Log.w(TAG, "pushToken 失败（忽略）：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    // ─────────────────────────── 数据接口（签名不变） ───────────────────────────

    suspend fun getComicPromote() = parse<Map<String, Any?>>(get("promote"))
    suspend fun getComicLatest(p: Int = 1) = parse<Map<String, Any?>>(get("latest", mapOf("page" to p)))

    suspend fun getComicPromoteList(p: Int = 1, id: String = "") = parse<Map<String, Any?>>(
        get("promote_list", mutableMapOf<String, Any?>("page" to p).apply { if (id.isNotEmpty()) put("id", id) })
    )

    /**
     * 搜索（报告第 5 节）。
     * 只发 search_query / page / o，o 仅在非空时发；**永远不发 t**。
     * sort 值经 normalizeSearchSort 收敛，非法值（老 UI 的 mr/md）回落最新。
     * t 参数为兼容旧调用保留，实际被忽略。
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun searchComic(q: String, p: Int = 1, s: String = "", t: String = ""): Map<String, Any?>? {
        val sort = normalizeSearchSort(s)
        val params = mutableMapOf<String, Any?>("search_query" to q, "page" to p)
        if (sort.isNotEmpty()) params["o"] = sort
        return parse<Map<String, Any?>>(get("search", params))
    }

    /**
     * 搜索结果：`content` 解析结果 + `total` + `redirect_aid`。
     *
     * [redirectAid] 非空表示「服务端认定这是一个本子号，直接给出 id」，
     * App 应当直接跳详情页（**不要**再读 content）。
     */
    data class SearchResult(
        val list: List<Map<String, Any?>>,
        val total: Int,
        val redirectAid: String,
    )

    /**
     * 搜索（带本子号重定向信息）。**不改变 [searchComic] 的行为**，两者复用同一套链路。
     *
     * 为什么必须单开一个入口：官方 `/search` 对「本子号」查询
     * （实测 `1494625` / `jm1494625` / `JM1494625` 三种写法都一样）返回
     * `{total:1, content:[], redirect_aid:"1494625"}` —— 内容列表**是空的**，
     * 真正的结果只在 redirect_aid 里。
     *
     * 老 [searchComic] 只认 content，于是用户搜本子号永远得到「无搜索结果」，
     * 只能自己猜 id 去点。这里把 redirect_aid 一并取出来交给 UI 层判断。
     *
     * 另外 redirect_aid 的实际取值有坑：空值可能是 `""`、`"0"`、null 或数字 0，
     * 直接 `isNotEmpty()` 会把 `"0"` 当成有效 id 跳到一个不存在的详情页，
     * 所以统一归一成「只认正数 id」。
     */
    suspend fun searchComicEx(q: String, p: Int = 1, s: String = ""): SearchResult? {
        // 直接复用 searchComic 的请求/签名/排序收敛/解密链路（它返回的 Map 里本来就带 redirect_aid），
        // 不另写一份 URL 拼接 —— 否则两处一旦漂移（比如以后又加参数），本子号搜索就会静默失灵。
        val data = searchComic(q, p, s) ?: return null

        val raw = data["content"] as? List<*>
        val list = raw?.filterIsInstance<Map<String, Any?>>() ?: emptyList()

        val total = when (val v = data["total"] ?: data["count"]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: 0
            else -> 0
        }

        // "1494625.0" / 1494625 / "0" / "" 全部归一；只放行纯数字且 > 0 的 id
        val redirectRaw = data["redirect_aid"]?.toString()?.substringBefore('.')?.trim().orEmpty()
        val redirectAid = if (redirectRaw.isNotEmpty() && redirectRaw.toLongOrNull()?.let { it > 0 } == true) {
            redirectRaw
        } else ""

        return SearchResult(
            list = list,
            total = if (total > 0) total else list.size,
            redirectAid = redirectAid,
        )
    }

    suspend fun getComicDetail(id: String) = parse<Map<String, Any?>>(get("album", mapOf("id" to id)))
    suspend fun getComicRead(id: String) = parse<Map<String, Any?>>(get("comic_read", mapOf("id" to id)))
    suspend fun getComicChapters(id: String) = parse<Map<String, Any?>>(get("chapter", mapOf("id" to id)))
    suspend fun getHotTags() = parse<Map<String, Any?>>(get("hot_tags"))
    suspend fun getRandomRecommend() = parse<Map<String, Any?>>(get("random_recommend"))

    suspend fun getSerialization(p: Int = 1, f: String = "") = parse<Map<String, Any?>>(
        get("serialization", mutableMapOf<String, Any?>("page" to p).apply { if (f.isNotEmpty()) put("filter", f) })
    )

    suspend fun getCategories() = parse<Map<String, Any?>>(get("categories"))

    /**
     * 分类/标签筛选（审计 P1-7：4 个排序芯片原本是纯空操作）。
     *
     * 排序必须走**独立的 `o` 参数**：服务端只认 `o`，把 ",mv" 拼进 filter 会被静默忽略
     * （实测 `filter=5` 与 `filter=5,mv` 返回的首条 id 完全相同）。
     * s 经 [normalizeSearchSort] 收敛（只放行 mv/mp/tf），空值不下发；
     * f/p 两参调用保持兼容（默认参数，老调用点无需改动）。
     */
    suspend fun getCategoriesFilter(f: String = "", p: Int = 1, s: String = ""): Map<String, Any?>? {
        val sort = normalizeSearchSort(s)
        val params = mutableMapOf<String, Any?>("filter" to f, "page" to p)
        if (sort.isNotEmpty()) params["o"] = sort
        return parse<Map<String, Any?>>(get("categories/filter", params))
    }

    suspend fun getFavorites(p: Int = 1) = parse<Map<String, Any?>>(get("favorite", mapOf("page" to p)))
    suspend fun getFavoriteFolders() = parse<Map<String, Any?>>(get("favorite_folder"))
    suspend fun getTagsFavorite() = parse<Map<String, Any?>>(get("tags_favorite"))
    suspend fun getHistory(p: Int = 1) = parse<Map<String, Any?>>(get("watch_list", mapOf("page" to p)))

    suspend fun getDailyList(p: Int = 1, f: String = "") = parse<Map<String, Any?>>(
        get(
            if (f.isNotEmpty()) "daily_list/filter" else "daily_list",
            mutableMapOf<String, Any?>("page" to p).apply { if (f.isNotEmpty()) put("filter", f) }
        )
    )

    suspend fun getWeekly(f: String = "") = parse<Map<String, Any?>>(
        get(if (f.isNotEmpty()) "week/filter" else "week", if (f.isNotEmpty()) mapOf("filter" to f) else null)
    )

    suspend fun getNovels(p: Int = 1) = parse<Map<String, Any?>>(get("novels", mapOf("page" to p)))
    suspend fun getLatestHanime() = parse<Map<String, Any?>>(get("latest_hanime"))
    suspend fun getDailyCheck() = parse<Map<String, Any?>>(get("daily_chk"))

    /**
     * /setting：拿 img_host / base_url / app_shunts。
     * 这里顺手把 img_host 应用到图片线路（DIRECT 直接换线，PROXY 固定服务端），
     * 老 Splash 再手动 setImgHost 也不冲突。
     */
    suspend fun getAppSetting(shunt: String = "1", express: String = ""): Map<String, Any?>? {
        val d = parse<Map<String, Any?>>(
            get("setting", mapOf("app_img_shunt" to shunt, "express" to express, "t" to (System.currentTimeMillis() / 1000)))
        )
        applyImgHostFromSetting(d)
        return d
    }
}
