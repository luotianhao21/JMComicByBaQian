package com.baqian.jmcomic.api

import android.util.Log
import kotlin.random.Random

/**
 * 图片线路池（逆向报告第 3 节）。
 *
 * 事实：
 *  - 图片不在 API host 上，而是由 `/setting` 的 `img_host` 下发，**每次请求随机返回一条线路**；
 *  - 图片对象在各线路内容相同（同一对象），可以随意换线；
 *  - 部分线路 200 但 0 字节、个别线路 502 → 必须多线路轮换，不能只认一条。
 *
 * 所以这里保留「设置下发值 + 内置池」，并提供 rotate() 供封面加载失败时切下一条。
 * PROXY 模式下 imgHost 固定为 {server}/jm/img（服务端做 CDN failover），不走本池。
 *
 * v1.2.7 起多一层「云端清单」（登录服 `/api/jm3/cdn-pool`，见 [Jm3CdnPool]）：
 * 官方换域不用重新发版，客户端拉到新清单即把新域插进轮换序列。
 */
internal class ImageHostPool {

    companion object {
        private const val TAG = "ImageHostPool"

        /** PROXY 模式下图片统一入口后缀：{serverUrl}/jm/img */
        const val PROXY_SUFFIX = "/jm/img"

        /** 内置线路兜底池（2026-12 实测样本里出现过的 6 条） */
        val BUILTIN = listOf(
            "cdn-msp.jmdanjonproxy.vip",
            "cdn-msp.jmdanjonproxy.xyz",
            "cdn-msp2.jmapiproxy1.cc",
            "cdn-msp3.jmapiproxy1.cc",
            "cdn-msp3.jmapiproxy3.cc",
            "cdn-msp12.jmdanjonproxy.xyz",
        )

        /** 云端层最多接受的条数（与 [Jm3CdnPool.MAX_HOSTS] 对齐，异常响应不许把池子撑爆） */
        const val MAX_CLOUD = 64

        /** 统一成 https://host；接受裸域名与带 scheme 的绝对地址 */
        fun norm(raw: String): String {
            var s = CryptoUtils.trimBom(raw)
            if (s.isEmpty()) return ""
            s = s.removePrefix("http://").removePrefix("https://")
            s = s.substringBefore('/').substringBefore('?').trim()
            if (s.isEmpty()) return ""
            return "https://$s"
        }
    }

    private val lock = Any()

    /** 当前线路（含 scheme，不带尾斜杠） */
    @Volatile private var currentHost: String? = null

    /** /setting 下发的线路（可能只有一条，也可能多条） */
    @Volatile private var fromSetting: List<String> = emptyList()

    /** 云端清单下发的线路（v1.2.7）：官方换域时不必重新发版 */
    @Volatile private var fromCloud: List<String> = emptyList()

    private var cursor = 0

    val current: String? get() = currentHost

    /** 命中图片线路池？重试拦截器用它判断“这条请求是不是图片” */
    fun containsHost(host: String): Boolean {
        if (host.isEmpty()) return false
        return all().any { it.removePrefix("https://").equals(host, ignoreCase = true) }
    }

    /**
     * 全部候选（顺序稳定：设置下发值 → 云端清单 → 内置池 → 当前值兜底）。
     * 顺序必须稳定，否则 rotate() 的下标会随当前线路漂移，轮换会打转。
     */
    fun all(): List<String> {
        val out = LinkedHashSet<String>()
        fromSetting.forEach { if (it.isNotEmpty()) out.add(it) }
        fromCloud.forEach { if (it.isNotEmpty()) out.add(it) }
        BUILTIN.forEach { h -> norm(h).takeIf { n -> n.isNotEmpty() }?.let { n -> out.add(n) } }
        currentHost?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out.toList()
    }

    /**
     * 用云端清单整体替换「云端层」（v1.2.7）。
     *
     * 返回真正生效的条数：**0 表示这批一条都不合法，原有云端层保持不变**。
     * 这是刻意的：网络抖动、云端回滚、清单被截断都不该把已知可用的线路清空，
     * 「没有新清单」≠「没有线路」。
     */
    fun setCloudHosts(raw: List<String>): Int {
        val hosts = raw.asSequence()
            .map { norm(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_CLOUD)
            .toList()
        if (hosts.isEmpty()) return 0
        synchronized(lock) { fromCloud = hosts }
        Log.i(TAG, "云端线路 → ${hosts.size} 条（池 ${all().size} 条）")
        return hosts.size
    }

    /**
     * 用 /setting 的 img_host 重置池子。
     * 下发的值直接作为当前线路（报告：下发的本来就是随机一条），其余入池备用。
     * 云端层不受影响（官方下发的单条线路不该顶掉云端清单）。
     */
    fun setFromSetting(raw: List<String>): String? {
        val hosts = raw.map { norm(it) }.filter { it.isNotEmpty() }.distinct()
        if (hosts.isEmpty()) return null
        synchronized(lock) {
            fromSetting = hosts
            currentHost = hosts.first()
            cursor = 0
        }
        Log.i(TAG, "img_host → ${hosts.first()}（池 ${all().size} 条）")
        return hosts.first()
    }

    /** 随机挑一条（首次进入 DIRECT 时用） */
    fun pickRandom(): String {
        val list = all()
        if (list.isEmpty()) return norm(BUILTIN[0])
        val h = list[Random.nextInt(list.size)]
        currentHost = h
        return h
    }

    /** 换到下一条线路（封面 4xx/空 body 时调用） */
    fun rotate(): String {
        synchronized(lock) {
            val list = all()
            if (list.isEmpty()) return norm(BUILTIN[0])
            val cur = currentHost
            val idx = if (cur != null && list.indexOf(cur) >= 0) {
                (list.indexOf(cur) + 1).mod(list.size)
            } else {
                cursor.mod(list.size)
            }
            cursor = idx
            currentHost = list[idx]
            return list[idx]
        }
    }

    /** 离开 PROXY 模式时调用：清掉指向代理的当前值，交给 DIRECT 重新取 */
    fun leaveProxy() {
        val cur = currentHost ?: return
        if (cur.contains("/jm/img")) {
            currentHost = null
            cursor = 0
        }
    }

    /** 直接指定当前线路（外部 setImgHost 时同步内部状态，保证 rotate 从正确位置开始） */
    fun forceSet(raw: String) {
        val h = norm(raw)
        if (h.isEmpty()) return
        synchronized(lock) {
            currentHost = h
            cursor = 0
        }
    }
}
