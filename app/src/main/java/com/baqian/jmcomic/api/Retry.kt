package com.baqian.jmcomic.api

import android.util.Log
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException

/**
 * 统一重试封装。
 *
 * 为什么放在 API 包：所有数据入口（首页/详情/阅读/搜索/收藏）都要“失败不抛给 UI、
 * 自动多试几次”，旧实现单次失败直接 null 就是「打开一片空白」的根因。
 *
 * 语义：
 *  - init 返回 null 视为失败 → 退避后重试；返回非 null 立即返回。
 *  - 退避 300 / 900 / 2000ms（第 4 次及以后沿用 2000ms）。
 *  - 协程取消照常向上抛（不能让取消被当成业务失败）。
 *  - 任何其它异常都被吞掉并计入失败，最终返回 null，绝不把异常抛到 UI。
 */
private val RETRY_BACKOFF = longArrayOf(300L, 900L, 2000L)

suspend fun <T> retryable(times: Int = 3, init: suspend (attempt: Int) -> T?): T? {
    val max = times.coerceAtLeast(1)
    for (attempt in 0 until max) {
        val r = try {
            init(attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("JMRetry", "attempt ${attempt + 1}/$max 失败: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (r != null) return r
        if (attempt < max - 1) delay(RETRY_BACKOFF[attempt.coerceAtMost(RETRY_BACKOFF.size - 1)])
    }
    return null
}
