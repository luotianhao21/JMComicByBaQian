package com.baqian.jmcomic.api

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地 CDN（`server-local-cdn/`）的客户端：加密 token、URL 拼接、健康检查。
 *
 * ## 链接格式
 * ```
 * GET {base}/i/{token}
 * token = base64url( iv(12) || AES-256-GCM(payload) || tag(16) )   // 去掉 '=' 填充
 * payload = {"e":<exp 秒>,"p":"media/photos/1494625/00002.webp","pin":0}
 * key     = sha256(LOCAL_CDN_SECRET)                                // 32 字节
 * ```
 * URL 里**不含扩展名**；服务端按 payload 里 `p` 的后缀推断 Content-Type。
 *
 * ## 两端逐字节一致（关键，改这里必须同步改 server-local-cdn/cdn.py）
 * 服务端明文是 `json.dumps(payload, separators=(",", ":"), sort_keys=True)`，即
 * **紧凑分隔符 + 键按字典序**。`e < p < pin`（`"p"` 比 `"pin"` 短，排序在前），
 * 所以这里手工拼成 `{"e":…,"p":"…","pin":…}` —— 字段顺序与空格都被钉死，
 * 不用 Gson/org.json（它们不保证键序，一旦顺序变了服务端 GCM 解出来就是另一串字节）。
 * 服务端 `tests/test_token.py::test_payload_bytes_matches_app_side` 把这条不变量钉在测试里。
 *
 * ## 每次请求都是新 token，为什么不影响缓存
 * IV 是随机的，所以同一个 path 每次生成的 token 都不同（URL 看起来一直在变）。
 * 这不影响 Coil 的缓存：Coil 的 memory/DiskCache key 取自**原始请求 URL**
 * （`ImageRequest.data`），而这个拦截器改写发生在 Coil 缓存层之下（OkHttp 层），
 * 原始 `.../media/photos/...?dv=` 一直没变。服务端也只按 payload 里的 `p` 命中，
 * 与 token 字面量无关。
 *
 * 顺带：token 里**只带路径 + 过期时间**，不带任何用户/设备信息，泄露一条链接只能取那一张图，
 * 且在 `e + 300s` 之后自动失效。
 */
object LocalCdn {

    private const val TAG = "LocalCdn"

    /** GCM IV 长度（字节），必须与服务端 `cdn.IV_LEN` 一致 */
    private const val IV_LEN = 12

    /** GCM tag 长度（字节），必须与服务端 `cdn.TAG_LEN` 一致 */
    private const val TAG_LEN = 16

    /** GCM tag 位数（128 bit = 16 字节） */
    private const val GCM_TAG_BITS = TAG_LEN * 8

    private const val PATH_PREFIX = "media/"

    /**
     * 请求头名：值为 `"1"` 时，[LocalCdnInterceptor] 会给这一张图的 token 打上 `pin`
     * （服务端 `pinned=1` 的条目永不参与 LRU 淘汰）。
     *
     * 收藏页的封面用它：首屏第一次加载就 pin 住，不必等下一轮 `/admin/pin` 补。
     */
    const val PIN_HEADER = "X-Pin"

    /** `/admin/pin` 一次最多带多少条（服务端 MAX_PIN_PATHS=1000，这里按 300 分片） */
    private const val PIN_CHUNK = 300

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** 进程内已 pin 成功的路径：收藏页反复重组时不重复发请求 */
    private val pinnedOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // 路径字符白名单：与服务端 cdn._SEG_RE 对齐（JM 的路径只用这些字符）
    private val SEGMENT_RE = Regex("^[A-Za-z0-9._-]{1,160}$")

    private val random = SecureRandom()

    /** sha256(secret) 作为 AES-256 密钥（服务端 derive_key 同算法） */
    private val keyBytes: ByteArray by lazy {
        MessageDigest.getInstance("SHA-256").digest(LOCAL_CDN_SECRET.toByteArray(Charsets.UTF_8))
    }

    private val aesKey: SecretKeySpec by lazy { SecretKeySpec(keyBytes, "AES") }

    /** 健康检查用：2 秒硬超时（连不上就别让阅读页等） */
    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** /stats 用：读盘统计比 health 稍慢，给 4 秒 */
    private val statsClient: OkHttpClient by lazy {
        probeClient.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
    }

    /** /admin/pin 用：一次几百个路径的批量写，回环网络很快，但别让 UI 等 */
    private val pinClient: OkHttpClient by lazy {
        probeClient.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    }

    // ─────────────────────────── pin ───────────────────────────

    /**
     * 批量设置收藏封面的 pin（`pinned=1` 的条目服务端永不淘汰）。
     *
     * 为什么需要它：图片请求走的是 Coil，命中磁盘缓存时**根本不发 HTTP**，
     * 拦截器里带的 [PIN_HEADER] 也就没机会生效。老用户升级后封面早已缓存，
     * 只靠拦截器会一直是 `pinned=0`。所以收藏页在列表就绪后再补一次批量调用。
     *
     * 语义是**尽力而为**：
     *  - 还没被缓存过的路径由服务端放进 `not_cached` 返回（首屏很常见），
     *    这些从 [pinnedOnce] 撤掉，下次进收藏页再试；
     *  - 网络/服务端报错只打日志，并把本批撤回以便重试，绝不抛给调用方。
     *
     * @return 本次服务端真正 pin 成功的条数
     */
    suspend fun pinAll(base: String, paths: Collection<String>, pin: Boolean = true): Int =
        withContext(Dispatchers.IO) {
            val b = normalizeBase(base)
            if (b.isEmpty() || paths.isEmpty()) return@withContext 0
            val want = paths.asSequence()
                .mapNotNull { p -> runCatching { normalizePath(p) }.getOrNull() }
                .distinct()
                .toList()
            // 已经 pin 过的不用再发（unpin 场景很少，不做去重）
            val todo = if (pin) want.filter { pinnedOnce.add(it) } else want
            if (todo.isEmpty()) return@withContext 0
            // 发送失败要把这一片放回「未 pin」，否则这次失败会被永久记住
            var ok = 0
            todo.chunked(PIN_CHUNK).forEach { chunk ->
                ok += postPin(b, chunk, pin)
            }
            if (ok > 0) Log.i(TAG, "pin ${if (pin) "" else "un"}完成 $ok/${todo.size}（共 ${want.size} 条）")
            ok
        }

    /** 一次 `/admin/pin` 往返；返回成功条数，异常一律吞掉并回滚 [pinnedOnce] */
    private fun postPin(base: String, chunk: List<String>, pin: Boolean): Int = try {
        val json = buildString {
            append("{\"paths\":[")
            chunk.forEachIndexed { i, p ->
                if (i > 0) append(',')
                append('"').append(jsonEscape(p)).append('"')
            }
            append("],\"pin\":").append(if (pin) 1 else 0).append('}')
        }
        val req = Request.Builder()
            .url("$base/admin/pin")
            .post(json.toRequestBody(JSON_MEDIA))
            .build()
        pinClient.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.w(TAG, "/admin/pin HTTP ${resp.code}，本批 ${chunk.size} 条下次重试")
                if (pin) pinnedOnce.removeAll(chunk.toSet())
                return 0
            }
            val obj = runCatching { JSONObject(txt) }.getOrNull() ?: run {
                Log.w(TAG, "/admin/pin 返回不是 JSON，本批下次重试")
                if (pin) pinnedOnce.removeAll(chunk.toSet())
                return 0
            }
            // 未缓存的条目这次没 pin 上：撤销去重标记，下次进收藏页再试
            obj.optJSONArray("not_cached")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).let { if (it.isNotEmpty()) pinnedOnce.remove(it) }
                }
            }
            obj.optInt("pinned", 0)
        }
    } catch (e: Exception) {
        Log.w(TAG, "/admin/pin 失败(${e.javaClass.simpleName})，本批下次重试")
        if (pin) pinnedOnce.removeAll(chunk.toSet())
        0
    }

    // ─────────────────────────── token ───────────────────────────

    /**
     * 生成 token。`path` 会被规范化（去前导 `/`），非法路径直接抛 [IllegalArgumentException]
     * —— 调用方（拦截器）必须 try/catch 后放行原 URL。
     */
    fun tokenFor(path: String, ttlSeconds: Long = LOCAL_CDN_TOKEN_TTL, pin: Boolean = false): String {
        val p = normalizePath(path)
        val exp = System.currentTimeMillis() / 1000L + ttlSeconds
        // 必须与服务端 json.dumps(..., sort_keys=True, separators=(",",":")) 一致
        val plain = "{\"e\":$exp,\"p\":\"${jsonEscape(p)}\",\"pin\":${if (pin) 1 else 0}}"
        val plainBytes = plain.toByteArray(Charsets.UTF_8)

        val iv = ByteArray(IV_LEN)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        // Java 的 GCM 输出就是 ct||tag（与服务端 pycryptodome 的 encrypt_and_digest 拼接一致）
        val sealed = cipher.doFinal(plainBytes)

        val out = ByteArray(IV_LEN + sealed.size)
        System.arraycopy(iv, 0, out, 0, IV_LEN)
        System.arraycopy(sealed, 0, out, IV_LEN, sealed.size)
        return Base64.encodeToString(
            out,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    /**
     * `{base}/i/{token}`；base 结尾斜杠会被去掉，没写 scheme 时补 `http://`。
     * base 为空或路径非法时返回空串（调用方据此不改写）。
     */
    fun urlFor(base: String, path: String, pin: Boolean = false): String {
        val b = normalizeBase(base)
        if (b.isEmpty()) return ""
        return try {
            "$b/i/${tokenFor(path, pin = pin)}"
        } catch (e: Exception) {
            Log.w(TAG, "urlFor 失败: ${e.message}")
            ""
        }
    }

    /**
     * 从 JM / 代理 / 本地 CDN 的绝对 URL 里提取 `media/...`。
     *
     * 支持这三种形态（前两种是线上真实出现的）：
     *  - `https://cdn-msp.jmdanjonproxy.vip/media/photos/1/00001.webp`
     *  - `http://42.194.194.77/jm/img/media/photos/1/00001.webp?x=1`
     *  - `http://192.168.3.2:8091/i/<token>` → 返回 null（已经是本地链接，别再改写）
     */
    fun pathOf(url: String): String? {
        val u = url.trim()
        if (u.isEmpty()) return null
        val clean = u.substringBefore('?').substringBefore('#')
        // 已经是本地 CDN 链接（路径第一段就是 /i/）→ 不再改写，交给服务端做 304
        val schemeAt = clean.indexOf("://")
        val pathAt = if (schemeAt >= 0) clean.indexOf('/', schemeAt + 3) else 0
        if (pathAt >= 0 && clean.startsWith("/i/", pathAt)) return null
        val idx = clean.indexOf("/$PATH_PREFIX")
        if (idx < 0) return null
        return try {
            normalizePath(clean.substring(idx + 1))
        } catch (e: Exception) {
            null
        }
    }

    /** 探活结果：reachable=网络通，secretOk=密钥一致（决定图片能不能取到） */
    data class ProbeResult(val reachable: Boolean, val secretOk: Boolean, val ms: Long)

    /**
     * 健康检查：先 `GET {base}/health`，再用一枚临时 token 打 `GET {base}/verify/{token}`。
     *
     * 为什么不能只看 /health：密钥两端不一致时 /health 依然 200，但每张图都会 400，
     * 设置页会给出「连接成功」的假阳性（AUDIT-v1.1.1 P1-4）。
     */
    suspend fun probeDetailed(base: String): ProbeResult = withContext(Dispatchers.IO) {
        val b = normalizeBase(base)
        if (b.isEmpty()) return@withContext ProbeResult(false, false, 0)
        val t0 = SystemClock.elapsedRealtime()
        val reachable = try {
            probeClient.newCall(Request.Builder().url("$b/health").get().build())
                .execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w(TAG, "probe($b) /health 失败: ${e.message}")
            false
        }
        if (!reachable) return@withContext ProbeResult(false, false, SystemClock.elapsedRealtime() - t0)
        val secretOk = try {
            val token = tokenFor("media/albums/1_3x4.jpg", ttlSeconds = 300)
            probeClient.newCall(Request.Builder().url("$b/verify/$token").get().build())
                .execute().use { it.code == 200 }
        } catch (e: Exception) {
            Log.w(TAG, "probe($b) /verify 失败: ${e.message}")
            false
        }
        ProbeResult(true, secretOk, SystemClock.elapsedRealtime() - t0)
    }

    /** 兼容旧调用：只有「网络通 + 密钥对」才算可用 */
    suspend fun probe(base: String): Boolean {
        val r = probeDetailed(base)
        return r.reachable && r.secretOk
    }

    /** `/stats` 原始 JSON（设置页展示条数/占用/磁盘；失败返回 null） */
    suspend fun statsJson(base: String): String? = withContext(Dispatchers.IO) {
        val b = normalizeBase(base)
        if (b.isEmpty()) return@withContext null
        try {
            statsClient.newCall(Request.Builder().url("$b/stats").get().build())
                .execute()
                .use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        } catch (e: Exception) {
            Log.w(TAG, "stats($b) 失败: ${e.message}")
            null
        }
    }

    // ─────────────────────────── 工具 ───────────────────────────

    /**
     * 地址归一：去空白/结尾斜杠；`192.168.3.2:8091` 这种没写 scheme 的补 `http://`；
     * 已经是 `http(s)://` 的原样保留。返回值可能是空串（地址非法）。
     */
    fun normalizeBase(raw: String): String {
        var s = CryptoUtils.trimBom(raw)
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://", ignoreCase = true) &&
            !s.startsWith("https://", ignoreCase = true)
        ) {
            s = "http://$s"
        }
        s = s.trimEnd('/')
        // 校验 host/port 能不能解析；解析不了的地址宁可不改写
        val parsed = s.toHttpUrlOrNull() ?: return ""
        return if (parsed.host.isBlank()) "" else s
    }

    /**
     * 规范化路径：去前导 `/`，分段白名单校验（与服务端 `cdn.normalize_path` 同规则）。
     * 非法（穿越 / 空段 / 非 `media/` 前缀）抛 [IllegalArgumentException]。
     */
    fun normalizePath(path: String): String {
        var p = path.trim().replace('\\', '/')
        while (p.startsWith("/")) p = p.substring(1)
        require(p.isNotEmpty()) { "empty path" }
        require(p.length <= 512) { "path too long" }
        require(!p.contains("..") && !p.contains("//")) { "traversal" }
        require(p.startsWith(PATH_PREFIX)) { "prefix not allowed: $p" }
        p.split('/').forEach { seg ->
            require(seg.isNotEmpty() && seg != "." && seg != "..") { "bad segment: $p" }
            require(SEGMENT_RE.matches(seg)) { "bad segment: $p" }
        }
        return p
    }

    /** JSON 字符串转义（只处理会破坏文法/与 python 输出不一致的字符） */
    private fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.toString()
    }
}
