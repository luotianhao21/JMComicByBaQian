package com.baqian.jmcomic.api

import android.content.Context
import android.util.Log
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * JM3 官方图片线路池的本地冗余热更新（v1.2.7）。
 *
 * 解决的是「官方换图片 CDN 域，客户端只能等发版」这个具体问题：
 *  - [applyCached]：启动时先把**上次**拉到的合法清单塞回 [ImageHostPool] 云端层，
 *    断网启动也能用上次已知的新域；
 *  - [refresh]：后台拉一次登录服的公开清单，合法就应用并覆盖缓存。
 *
 * 硬约束（都是踩过坑的）：
 *  - 绝不抛到 UI：任何异常、HTTP 非 2xx、空清单、解析失败都只 `Log.w`，
 *    内存里的池与已持久化的池**原样保留**；
 *  - 独立短超时客户端（connect 3s / read 5s / call 8s），不占用 bootstrap 3.5s 预算，
 *    也不与图片 loader 的 15~30s 客户端抢连接池；
 *  - 登录服地址直接读 [PreferenceManager.getLoginServerUrl]（空则 [LOGIN_SERVER_BASE]），
 *    不依赖 `CloudSyncManager.baseUrl` —— 后者是异步补写的，启动瞬间读到空值就会打错地址。
 */
internal object Jm3CdnUpdater {

    private const val TAG = "Jm3CdnUpdater"

    /** 清单请求专用客户端：一次性、短超时、独立连接池 */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** 把上次缓存的清单应用到内存池（合法非空才动池子） */
    suspend fun applyCached(ctx: Context) = withContext(Dispatchers.IO) {
        try {
            val prefs = PreferenceManager(ctx)
            val raw = prefs.getJm3CdnPoolRaw()
            if (raw.isEmpty()) return@withContext
            val pool = Jm3CdnPool.parseCached(raw)
            if (pool == null || pool.hosts.isEmpty()) {
                Log.w(TAG, "本地清单缓存无效，忽略（保留现有线路池）")
                return@withContext
            }
            val n = apiOf(ctx)?.applyJm3ServerHosts(pool.hosts) ?: 0
            Log.i(TAG, "缓存清单入池：rev=${pool.revision} hosts=${pool.hosts.size} applied=$n")
        } catch (e: Exception) {
            Log.w(TAG, "applyCached 失败：${e.message}")
        }
    }

    /** 拉一次云端清单；只有 2xx + 解析出合法非空清单才应用 + 覆盖缓存 */
    suspend fun refresh(ctx: Context) = withContext(Dispatchers.IO) {
        try {
            val prefs = PreferenceManager(ctx)
            val base = prefs.getLoginServerUrl().trimEnd('/').ifEmpty { LOGIN_SERVER_BASE }
            val url = "$base${Jm3CdnPool.ENDPOINT}"
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "清单 HTTP ${resp.code}（保留现有线路池）：$url")
                    return@use
                }
                val body = resp.body?.string().orEmpty()
                val pool = Jm3CdnPool.parse(body)
                if (pool == null) {
                    Log.w(TAG, "清单解析无效（保留现有线路池）：${body.length} chars")
                    return@use
                }
                val n = apiOf(ctx)?.applyJm3ServerHosts(pool.hosts) ?: 0
                if (n <= 0) {
                    Log.w(TAG, "清单未生效（applied=$n，保留现有线路池）")
                    return@use
                }
                // 先应用内存再落盘：写盘失败只影响下次启动，不影响本次会话
                try {
                    prefs.setJm3CdnPoolRaw(Jm3CdnPool.toCacheJson(pool))
                } catch (e: Exception) {
                    Log.w(TAG, "清单缓存写入失败：${e.message}")
                }
                Log.i(TAG, "清单已应用：rev=${pool.revision} hosts=$n updated_at=${pool.updatedAt}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "refresh 失败：${e.message}")
        }
    }

    /** 取全局 API 单例；Application 还没起来/不是本 App 时返回 null（不抛） */
    private fun apiOf(ctx: Context): JMComicAPI? {
        val app = ctx.applicationContext as? JMComicApp ?: return null
        return runCatching { app.api }.getOrNull()
    }
}
