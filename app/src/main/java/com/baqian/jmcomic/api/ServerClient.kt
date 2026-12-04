package com.baqian.jmcomic.api

import android.util.Log
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * PROXY 请求结果。
 * 区分 Rejected / Down 是为了「别因为某个端点没实现就把整站降级成直连」：
 * 只有 Down 才计入 PROXY 连续失败计数。
 */
internal sealed class ProxyResult {
    /** 拿到负载文本（可能是明文 JSON，也可能是带 errorMsg 的业务错误体） */
    data class Ok(val text: String) : ProxyResult()

    /** 服务端不可用：网络异常/超时/5xx/429/408/空 body → 计入连续失败 */
    object Down : ProxyResult()

    /**
     * 服务端在线但**明确要求登录**（HTTP 401，服务端全线路空页时的统一语义
     * `{"code":401,"msg":"need_login"}`）。
     *
     * 为什么不并进 [Rejected]：Rejected 的处理是「本次改直连兜数据」，而 401 换直连
     * 同样没有内容（直连的 401 也是 Auth→null），纯粹白跑一趟还会多耗 12s 预算。
     */
    object Unauthorized : ProxyResult()

    /** 服务端在线但拒绝/未实现该端点（其它 4xx）→ 不降级，本次改用直连兜住 */
    object Rejected : ProxyResult()
}

/**
 * PROXY 模式客户端（DESIGN v1.1 B.2）。
 *
 * 自建服务端把 ts/Token/AES/图片地址改写全部做掉，App 只拿**明文 JSON**：
 *   GET {serverUrl}/jm/jm/{endpoint}?params   → 明文负载
 *   POST {serverUrl}/jm/jm/login              → multipart/表单转发
 *
 * 本类只负责「发出去 + 把响应还原成负载文本」，模式判定与降级在 JMComicAPI。
 *
 * 请求头约定：**不发 Token / Tokenparam**（服务端自己按官方算法算），只保留 Accept，
 * 外加可选的 Authorization / Cookie（登录态，服务端可选使用）。
 */
internal class ServerClient(
    private val client: OkHttpClient,
    /** 每次请求现取（jwt / AVS 会随登录变化） */
    private val headerProvider: () -> Map<String, String>,
) {
    companion object {
        private const val TAG = "ServerClient"
        private val JSON = "application/json".toMediaType()
    }

    @Volatile private var base = ""

    /**
     * 归一化服务端地址：允许用户填 `http://host` 或 `http://host/jm` 两种写法，
     * 内部统一存成 **站点根**（`http://host`），各接口再按需拼 `/jm/...`。
     * 不归一化的话 `http://host/jm` + `/jm/jm/xxx` 会变成 `/jm/jm/jm/xxx`（线上 404）。
     */
    fun setBase(url: String) { base = UrlRules.normalizeBase(url) }
    /** 站点根（已去掉 `/jm` 后缀），用于拼 `/jm/health`、`/jm/api/...` */
    fun baseUrl(): String = base
    fun isReady(): Boolean = base.isNotEmpty()

    /** `{serverUrl}/jm/jm/{endpoint}`；endpoint 可能带斜杠（如 categories/filter） */
    fun endpointUrl(endpoint: String, params: Map<String, Any?>? = null): HttpUrl? {
        if (base.isEmpty()) return null
        val full = UrlRules.apiUrl(base, endpoint)
        val ub = full.toHttpUrlOrNull()?.newBuilder() ?: run {
            Log.w(TAG, "服务端地址非法: $full"); return null
        }
        params?.forEach { (k, v) -> if (v != null) ub.addQueryParameter(k, v.toString()) }
        return ub.build()
    }

    suspend fun request(
        method: String,
        endpoint: String,
        params: Map<String, Any?>? = null,
        data: Map<String, Any?>? = null,
        formData: Map<String, String>? = null,
    ): ProxyResult = withContext(Dispatchers.IO) {
        val url = endpointUrl(endpoint, params) ?: return@withContext ProxyResult.Down
        val b = Request.Builder().url(url).header("Accept", "application/json")
        // headerProvider 负责身份头（Authorization / Cookie）与 `/jm/api/…` 的共享密钥
        // `X-JM-Key`（服务端配了 api_key 时必需）；空值一律不发。
        headerProvider().forEach { (k, v) -> if (v.isNotEmpty()) b.header(k, v) }
        when (method.uppercase()) {
            "POST" -> when {
                formData != null -> {
                    val fb = FormBody.Builder()
                    formData.forEach { (k, v) -> fb.add(k, v) }
                    b.post(fb.build())
                }
                data != null -> b.post(Gson().toJson(data).toRequestBody(JSON))
                else -> b.post(ByteArray(0).toRequestBody(null))
            }
            else -> {}
        }
        try {
            client.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 401 = 需要登录（服务端已把「全线路空页」改成 401 need_login）：
                    // 既不是「服务端挂了」，也不是「这个端点没实现」，单独分类交给上层直接失败。
                    if (resp.code == 401) {
                        Log.w(TAG, "HTTP 401 需要登录（不回退直连）：$endpoint")
                        return@use ProxyResult.Unauthorized
                    }
                    // 4xx（408/429 除外）= 服务端在、只是这次请求被拒/未实现：不计入「连续失败」，
                    // 5xx / 429 / 408 = 服务端真的不行了：计入失败，触发降级判定。
                    val down = resp.code >= 500 || resp.code == 429 || resp.code == 408
                    Log.w(TAG, "HTTP ${resp.code} $endpoint（${if (down) "计失败" else "不计失败"}）")
                    return@use if (down) ProxyResult.Down else ProxyResult.Rejected
                }
                val body = resp.body?.string()
                if (body.isNullOrBlank()) return@use ProxyResult.Down
                ProxyResult.Ok(unwrap(body))
            }
        } catch (e: Exception) {
            Log.w(TAG, "请求异常 $endpoint: ${e.javaClass.simpleName}: ${e.message}")
            ProxyResult.Down
        }
    }

    /**
     * 调 `/jm/api/{name}`（写接口，不是 `/jm/jm/{endpoint}`）。
     *
     * 用于取图片 token（imgtok）这类"跟官方 API 无关、只跟自建服务端有关"的动作。
     * 服务端配了 `server.api_key` 时，headerProvider 会带上 `X-JM-Key`。
     */
    suspend fun postApiAction(name: String, data: Map<String, Any?>): ProxyResult =
        withContext(Dispatchers.IO) {
            if (base.isEmpty()) return@withContext ProxyResult.Down
            val url = UrlRules.apiActionUrl(base, name).toHttpUrlOrNull()
                ?: return@withContext ProxyResult.Down
            val b = Request.Builder().url(url).header("Accept", "application/json")
            headerProvider().forEach { (k, v) -> if (v.isNotEmpty()) b.header(k, v) }
            b.post(Gson().toJson(data).toRequestBody(JSON))
            try {
                client.newCall(b.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        // 404/405 = 老服务端没这个端点（不计降级），5xx 才算它挂了
                        val down = resp.code >= 500 || resp.code == 429 || resp.code == 408
                        return@use if (down) ProxyResult.Down else ProxyResult.Rejected
                    }
                    val body = resp.body?.string()
                    if (body.isNullOrBlank()) return@use ProxyResult.Down
                    ProxyResult.Ok(body.trim())
                }
            } catch (e: Exception) {
                Log.w(TAG, "api/$name 异常: ${e.javaClass.simpleName}: ${e.message}")
                ProxyResult.Down
            }
        }

    /**
     * 把服务端响应还原成「负载 JSON 文本」。
     * 兼容三种形态：
     *  1) 直接就是负载（明文 JSON）—— 正常情况；
     *  2) {code,data:<对象/数组>} —— 服务端只包了一层；
     *  3) {code,data:"<b64>"} —— 老服务端仍返回 AES 密文，尽力解开；
     *  code != 200 时原样返回（上层要读 errorMsg 给用户提示）。
     */
    private fun unwrap(body: String): String {
        val t = body.trim()
        if (!t.startsWith("{")) return t
        val map = try {
            Gson().fromJson(t, Map::class.java) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return t
        val code = (map["code"] as? Number)?.toInt()
        if (code == null) return t                 // 没有 code 包裹，本身就是负载
        if (code != 200) {
            Log.w(TAG, "服务端业务错误 code=$code msg=${map["errorMsg"] ?: map["msg"]}")
            return t
        }
        val d = map["data"] ?: return t
        if (d !is String) return Gson().toJson(d)
        if (d.isEmpty()) return "{}"
        val dt = d.trim()
        // data 里直接就是 JSON 文本（明文模式）
        if (dt.startsWith("{") || dt.startsWith("[")) return dt
        // 否则按 AES 密文尝试解一次（老服务端兼容）
        return try {
            CryptoUtils.decryptResponse(dt, System.currentTimeMillis() / 1000)
        } catch (_: Exception) {
            t
        }
    }
}
