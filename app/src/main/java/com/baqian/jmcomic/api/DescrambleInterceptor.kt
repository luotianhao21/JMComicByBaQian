package com.baqian.jmcomic.api

import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Coil 图片加载解密拦截器
 * 仅当 URL 中包含 "scramble={id}" 参数时才解密
 * URL: .../media/photos/{id}/{page}.webp?scramble={scramble_id}
 */
class DescrambleInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        // 检查是否有 scramble 参数
        val scrambleId = request.url.queryParameter("scramble")?.toLongOrNull()

        if (scrambleId == null || scrambleId <= 0L) {
            return chain.proceed(request)
        }

        // 去掉 scramble 和 dv 参数后发起请求
        val cleanUrl = request.url.newBuilder()
            .removeAllQueryParameters("scramble")
            .removeAllQueryParameters("dv")
            .build()
        val cleanRequest = request.newBuilder().url(cleanUrl).build()
        val response = chain.proceed(cleanRequest)

        val body = response.body ?: return response
        val bytes = body.bytes()

        // 从 URL 提取 chapter_id 和 page_number
        val regex = Regex("/media/photos/(\\d+)/(\\d+)\\.\\w+")
        val match = regex.find(cleanUrl.toString())

        if (match != null) {
            val chapterId = match.groupValues[1].toLongOrNull()
            val pageNum = match.groupValues[2].toIntOrNull()

            if (chapterId != null && pageNum != null) {
                val descrambled = ImageDescrambler.descramble(bytes, chapterId = chapterId, pageNumber = pageNum)
                if (descrambled != null) {
                    return response.newBuilder()
                        .body(okhttp3.ResponseBody.create(body.contentType(), descrambled))
                        .build()
                } else {
                    Log.w("Descramble", "FAIL descramble returned null ch=$chapterId pg=$pageNum")
                }
            }
        } else {
            Log.w("Descramble", "URL regex no match: $cleanUrl")
        }

        return response.newBuilder()
            .body(okhttp3.ResponseBody.create(body.contentType(), bytes))
            .build()
    }
}
