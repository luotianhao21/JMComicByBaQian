package com.baqian.jmcomic.api

import android.util.Log
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * DIRECT 模式的 API host 池（逆向报告第 1 节）。
 *
 * 关键事实：
 *  - 官方把 4 条域名的列表 AES 加密后放在 3 个 TOS 配置地址上，响应带 UTF-8 BOM；
 *  - 官方选择逻辑是 `getRandomItems(data.Server)` —— **随机**挑一条，不是固定第 0 条。
 *    旧实现固定 hosts[0]，那一条线路抽风就整页空白。
 *  - 旧内置池里的 cdnhjk.net / cdngwc.cc / cdnutc.me 已失效或停留在旧快照，必须剔除。
 *
 * 本类的职责只有「给出候选 / 记录坏线」，不做请求，避免和 JMComicAPI 循环依赖。
 */
internal class HostPool {

    companion object {
        private const val TAG = "HostPool"

        /** 单次业务请求最多换几条件线路 */
        const val MAX_TRIES = 3

        /** 官方配置下发地址（c02 主 / c01 备 / c03 兜底） */
        private val CONFIG_SERVERS = listOf(
            "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
            "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
            "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
        )

        /** 内置兜底池：2026-12 实测可用的 4 条主域（已剔除失效/旧快照域） */
        val BUILTIN = listOf(
            "www.cdnutc.club",
            "www.cdnutc.cc",
            "www.cdngwc.net",
            "www.cdngwc.club",
        )

        /** 黑名单：cdngwc.cc 已返回非 JSON、cdnhjk.net 早已废弃、cdnutc.me 是旧快照（latest 落后） */
        private val BLACKLIST = listOf("cdnhjk.net", "cdngwc.cc", "cdnutc.me")

        /** 统一收敛成 https://host（去掉用户/克隆可能带上的 scheme、路径、尾斜杠） */
        fun norm(raw: String): String {
            var s = CryptoUtils.trimBom(raw)
            if (s.isEmpty()) return ""
            s = s.removePrefix("https://").removePrefix("http://")
            s = s.substringBefore('/').substringBefore('?').trim()
            if (s.isEmpty()) return ""
            return "https://$s"
        }

        private fun blacklisted(host: String): Boolean {
            val h = host.removePrefix("https://").removePrefix("http://").lowercase()
            return BLACKLIST.any { h == it || h.endsWith(".$it") }
        }
    }

    private val lock = Any()

    /** 远端配置下发的 host（带 scheme）；为空表示还没刷新成功，只用内置池 */
    @Volatile private var remote: List<String> = emptyList()

    /** 刷新时间戳，避免每次启动都打配置源 */
    @Volatile private var refreshedAt: Long = 0L

    /** 最近失败过的线路（内存态，进程重启即清） */
    private val bad = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 配置源专用短客户端：配置文本很小，超时给短一点 */
    private val configClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 全部候选（远端优先 + 内置补齐，去重） */
    fun candidates(): List<String> {
        val out = LinkedHashSet<String>()
        remote.forEach { if (it.isNotEmpty() && !blacklisted(it)) out.add(it) }
        BUILTIN.forEach { h -> norm(h).takeIf { it.isNotEmpty() }?.let { out.add(it) } }
        return out.toList()
    }

    /** 给旧调用方（Splash）用的裸域名列表，保持「不带 scheme」的历史语义 */
    fun bareHosts(): List<String> =
        candidates().map { it.removePrefix("https://").removePrefix("http://") }

    /** 随机挑一条（官方行为）；尽量避开最近失败的线路 */
    fun random(): String {
        val all = candidates()
        if (all.isEmpty()) return norm(BUILTIN[0])
        val healthy = all.filter { it !in bad }
        val pool = if (healthy.isNotEmpty()) healthy else all
        return pool[Random.nextInt(pool.size)]
    }

    /**
     * 换线：返回一条还没试过、且最近没被判坏的线路；都试过则返回 null（调用方结束重试）。
     */
    fun pick(exclude: Set<String>): String? {
        val all = candidates()
        if (all.isEmpty()) return null
        val fresh = all.filter { it !in exclude }
        if (fresh.isEmpty()) return null
        val healthy = fresh.filter { it !in bad }
        val pool = if (healthy.isNotEmpty()) healthy else fresh
        return pool[Random.nextInt(pool.size)]
    }

    fun markBad(host: String) { if (host.isNotEmpty()) bad.add(host) }
    fun markOk(host: String) { bad.remove(host) }

    /** 一整轮全部失败后清空坏线记录，下次重新从全池随机（否则会永久只剩一条） */
    fun clearBad() { bad.clear() }

    /**
     * 拉取官方配置并更新远端的 Server 列表。
     * 3 个地址依次尝试（任一成功即止），解密 → 取 "Server"（缺省用 "Setting"）。
     * 失败保持原状（内置池永远在，因此不会「没有 host 可用」）。
     * 总预算 6s：调用方可能是启动页，不能让 TOS 慢把首屏拖住。
     */
    suspend fun refresh(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - refreshedAt < 10 * 60_000L && remote.isNotEmpty()) return@withContext true
        val deadline = now + 6_000L

        for (url in CONFIG_SERVERS) {
            if (System.currentTimeMillis() > deadline) {
                Log.w(TAG, "配置源总预算用尽，放弃剩余源")
                break
            }

            try {
                val resp = configClient.newCall(Request.Builder().url(url).build()).execute()
                resp.use {
                    if (!it.isSuccessful) return@use
                    val raw = it.body?.string() ?: return@use
                    // 先剥 BOM 再 AES-256-ECB 解密，得到 {"Setting":[...],"Server":[...],...}
                    val plain = CryptoUtils.decryptConfigText(raw)
                    val cfg = Gson().fromJson(plain, Map::class.java) as? Map<*, *> ?: return@use
                    val list = (cfg["Server"] as? List<*>) ?: (cfg["Setting"] as? List<*>)
                    val hosts = list.orEmpty().mapNotNull { v ->
                        val h = norm(v?.toString() ?: "")
                        h.takeIf { it.isNotEmpty() && !blacklisted(it) }
                    }.distinct()
                    if (hosts.isNotEmpty()) {
                        remote = hosts
                        refreshedAt = now
                        Log.i(TAG, "配置源成功 $url → ${hosts.size} 条线路: ${bareHosts()}")
                        return@withContext true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "配置源失败 $url: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        Log.w(TAG, "全部配置源不可用，继续使用内置池: ${BUILTIN.joinToString()}")
        false
    }
}
