package com.baqian.jmcomic.api

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * JM3 官方图片线路池清单（v1.2.7 冗余热更新）。
 *
 * 契约（登录服公开 GET `{loginServerBase}/api/jm3/cdn-pool`）：
 * ```json
 * {"code":200,"data":{"schema":1,"revision":7,"updated_at":"2026-12-30T10:00:00Z",
 *   "hosts":["https://cdn-msp.jmdanjonproxy.vip", ...],"official_version":"2.1.17"}}
 * ```
 * 失败或没有清单时云端回 `code=200 data.hosts=[]`，或直接 404 —— 两种情况都当作「本次没有更新」。
 *
 * 为什么这份逻辑必须纯净（不 import android.*、不碰 OkHttp）：
 * 校验规则是这一版的安全边界（恶意/被劫持的清单不能把图片请求带去任意域名），
 * 只有做成纯函数才能在 JVM 单测里把每条边界钉住（见 `Jm3CdnPoolTest`）。
 *
 * 校验规则：
 *  - `code` 必须是数字 200（字符串 "200" 不算）；
 *  - `data.revision` 必须是非负整数；
 *  - `data.hosts` 必须是字符串数组；
 *  - 每条 host 必须 `https://`，且**没有** userinfo / 端口 / 路径 / query / 片段；
 *  - 主机名必须是合法 DNS 名，且属于官方图片域族（后缀匹配，子域允许）：
 *      `jmdanjonproxy.vip` / `jmdanjonproxy.xyz` / `jmapiproxy<digits>.cc`；
 *  - 最多 [MAX_HOSTS] 条，去重保序。
 *
 * 单条不合法只是**丢弃该条**（云端偶尔会残留下线域），全部不合法才算整份清单无效。
 */
internal object Jm3CdnPool {

    /** 登录服公开清单端点（拼在 `{loginServerBase}` 之后） */
    const val ENDPOINT = "/api/jm3/cdn-pool"

    /** 清单 schema 版本（当前只认 1；不匹配不阻断解析，仅记录在缓存里） */
    const val SCHEMA = 1

    /** 单份清单最多接受的线路条数（防止异常响应把池子撑爆） */
    const val MAX_HOSTS = 64

    /** 官方图片域族的「注册域」白名单（子域通过后缀匹配放行） */
    private val OFFICIAL_BASES = setOf("jmdanjonproxy.vip", "jmdanjonproxy.xyz")

    /** `jmapiproxy<digits>.cc` 这一族：数字段是变化位 */
    private val API_PROXY_BASE = Regex("^jmapiproxy[0-9]+\\.cc$")

    /** 单个 DNS label：1~63 位，字母数字与连字符，首尾不能是连字符 */
    private val DNS_LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    private const val MAX_HOST_LEN = 253

    /**
     * 规范化一条 host：合法返回 `https://host`，否则 null。
     * 小写化是为了去重（DNS 大小写不敏感），非法字符一律拒绝而**不**尝试修补成另一个域名。
     */
    fun normalizeHost(raw: String?): String? {
        val s = CryptoUtils.trimBom(raw ?: "").lowercase()
        if (s.isEmpty() || s.length > MAX_HOST_LEN + 8) return null
        if (!s.startsWith("https://")) return null
        val host = s.removePrefix("https://")
        if (host.isEmpty()) return null
        // userinfo(@) / 端口(:) / 路径(/) / query(?) / 片段(#) / 反斜杠 —— 任何一项都说明不是纯域名
        if (host.any { it == '@' || it == ':' || it == '/' || it == '?' || it == '#' || it == '\\' }) return null
        if (!isDnsName(host)) return null
        if (!isOfficialImageHost(host)) return null
        return "https://$host"
    }

    /** 纯 DNS 名判断（不含域族约束；`host` 需已小写、已去 scheme） */
    fun isDnsName(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_HOST_LEN) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        return labels.all { it.isNotEmpty() && DNS_LABEL.matches(it) }
    }

    /**
     * 是否属于官方图片域族（后缀匹配，子域允许）。
     * 只看最后两级 label：`cdn-msp.jmdanjonproxy.vip` ✔，`eviljmdanjonproxy.vip` ✘。
     */
    fun isOfficialImageHost(host: String): Boolean {
        val labels = host.split('.')
        if (labels.size < 2) return false
        val base = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
        return base in OFFICIAL_BASES || API_PROXY_BASE.matches(base)
    }

    /** 解析公开清单响应；任何一处不合约都返回 null（调用方据此「本次不更新」） */
    fun parse(body: String?): Jm3CdnPoolData? {
        val root = parseObject(body) ?: return null
        if (intOf(root.get("code")) != 200) return null
        val data = asObject(root.get("data")) ?: return null
        return readNode(data)
    }

    /**
     * 解析本地缓存（`{revision,hosts}`，容忍外面再包一层 `{code,data}`）。
     * 缓存只由 [toCacheJson] 写出，这里仍然走同一套校验：磁盘上的旧数据不可信。
     */
    fun parseCached(json: String?): Jm3CdnPoolData? {
        val root = parseObject(json) ?: return null
        val node = asObject(root.get("data")) ?: root
        return readNode(node)
    }

    /** 规范化后的缓存 JSON（只有 revision / hosts 是必须的，其余原样留存便于排障） */
    fun toCacheJson(pool: Jm3CdnPoolData): String {
        val data = JsonObject().apply {
            addProperty("schema", SCHEMA)
            addProperty("revision", pool.revision)
            addProperty("updated_at", pool.updatedAt)
            addProperty("official_version", pool.officialVersion)
            add("hosts", JsonArray().apply { pool.hosts.forEach { add(it) } })
        }
        return JsonObject().apply {
            addProperty("code", 200)
            add("data", data)
        }.toString()
    }

    // ───────────────────────────── 内部实现 ─────────────────────────────

    private fun readNode(node: JsonObject): Jm3CdnPoolData? {
        val revision = intOf(node.get("revision")) ?: return null
        if (revision < 0) return null
        val arr = node.get("hosts") as? JsonArray ?: return null
        val hosts = normalizeHosts(arr)
        if (hosts.isEmpty()) return null
        return Jm3CdnPoolData(
            revision = revision,
            hosts = hosts,
            updatedAt = strOf(node.get("updated_at")),
            officialVersion = strOf(node.get("official_version")),
        )
    }

    /** 逐条校验 + 去重保序 + 上限截断；非字符串元素直接跳过 */
    private fun normalizeHosts(arr: JsonArray): List<String> {
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.size()) {
            if (out.size >= MAX_HOSTS) break
            val el = arr.get(i) as? JsonPrimitive ?: continue
            if (!el.isString) continue
            normalizeHost(el.asString)?.let { out.add(it) }
        }
        return out.toList()
    }

    private fun parseObject(raw: String?): JsonObject? {
        val s = CryptoUtils.trimBom(raw ?: "")
        if (s.isEmpty()) return null
        return try {
            JsonParser.parseString(s) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    private fun asObject(e: JsonElement?): JsonObject? = e as? JsonObject

    /** 只认 JSON 数字（整数值），`"200"` 这种字符串不算；越界/带小数一律 null */
    private fun intOf(e: JsonElement?): Int? {
        val p = e as? JsonPrimitive ?: return null
        if (!p.isNumber) return null
        return try {
            val d = p.asDouble
            if (d != Math.floor(d) || d < Int.MIN_VALUE.toDouble() || d > Int.MAX_VALUE.toDouble()) null
            else d.toInt()
        } catch (_: Exception) {
            null
        }
    }

    private fun strOf(e: JsonElement?): String {
        val p = e as? JsonPrimitive ?: return ""
        if (!p.isString) return ""
        return p.asString.trim()
    }
}

/** 一份通过校验的线路清单（`hosts` 已规范化且非空） */
internal data class Jm3CdnPoolData(
    val revision: Int,
    val hosts: List<String>,
    val updatedAt: String = "",
    val officialVersion: String = "",
)
