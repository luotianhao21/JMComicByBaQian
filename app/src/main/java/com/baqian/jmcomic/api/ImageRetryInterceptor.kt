package com.baqian.jmcomic.api

import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * 封面 / 内容图线路自愈拦截器（挂在 Coil 的 OkHttpClient 上）。
 *
 * 背景（逆向报告第 3 节）：图片 CDN 有多条线路，部分线路会「200 但 0 字节」或 502，
 * 旧实现只认一个 img_host，于是封面偶发空白且无法恢复。
 *
 * 行为：
 *  - 只对**图片请求**生效：host 命中图片线路池，或路径含 /media/（含代理的 /jm/img/media/…），
 *    API 请求（/jm/jm/…）完全不受影响；
 *  - 响应 4xx/5xx、或 body 为空（Content-Length 0 / 读不到字节）→ 用 rotateImgHost()
 *    换一条线路，同 path + 同 query 重试**一次**；仍失败就把结果交回 Coil 走 error 态；
 *  - 只重试 GET，且不会无限套娃（每次请求最多换一条线路）。
 */
class ImageRetryInterceptor(private val apiProvider: () -> JMComicAPI) : Interceptor {

    companion object { private const val TAG = "ImgRetry" }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET") return chain.proceed(request)

        val api = apiProvider()
        if (!api.isImageRequest(request.url)) return chain.proceed(request)

        // ① 连接层失败：直接换线路再试一次（比交给 Coil 报错更有用）
        val first = try {
            chain.proceed(request)
        } catch (e: IOException) {
            val alt = api.alternateImageUrl(request.url) ?: throw e
            Log.w(TAG, "连接失败换线路 ${request.url.host} → ${alt.host}")
            return chain.proceed(request.newBuilder().url(alt).build())
        }

        // ② 成功但内容为空 / HTTP 错误：换线路重试一次
        if (!needRetry(first)) return first
        val alt = api.alternateImageUrl(request.url)
        if (alt == null) return first
        Log.w(TAG, "图片异常(HTTP ${first.code}) 换线路 ${first.request.url.host} → ${alt.host}: ${request.url.encodedPath}")
        first.close()
        return chain.proceed(request.newBuilder().url(alt).build())
    }

    /** 需要换线路？HTTP 非 2xx，或 body 为空（报告实测有线路 200 但 0 字节） */
    private fun needRetry(resp: Response): Boolean {
        if (!resp.isSuccessful) return true
        val body = resp.body ?: return true
        if (body.contentLength() == 0L) return true
        return try {
            resp.peekBody(1).bytes().isEmpty()
        } catch (_: Exception) {
            false
        }
    }
}
