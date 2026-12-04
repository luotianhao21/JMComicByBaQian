package com.baqian.jmcomic.api

/**
 * 纯字符串规则：服务端地址归一、接口/健康检查/图片地址拼接、封面规则。
 *
 * 刻意不做任何 Android 依赖（不 import android.*、不用 OkHttp），
 * 这样同一套规则可以在 JVM 单元测试里跑（见 `app/src/test/.../UrlRulesTest.kt`）。
 *
 * 背景（详见 docs/API.md）：
 * - 用户可能把服务端填成 `http://host` 或 `http://host/jm`，两种都要能用；
 * - 服务端所有接口都挂在 `/jm` 前缀下：`/jm/health`、`/jm/jm/{endpoint}`、`/jm/img/...`、`/jm/api/...`；
 * - 封面走缩略图 `/media/albums/{id}_3x4.jpg?v={update_at}`，不是阅读页原图。
 */
object UrlRules {

    /** 去掉首尾空白与结尾斜杠；把结尾的 `/jm` 去掉，统一成**站点根**。 */
    fun normalizeBase(raw: String): String {
        var u = raw.trim().trimEnd('/')
        while (u.endsWith("/jm")) u = u.removeSuffix("/jm").trimEnd('/')
        return u
    }

    /** `{root}/jm/jm/{endpoint}`；endpoint 允许带前导斜杠或带子路径（categories/filter）。 */
    fun apiUrl(root: String, endpoint: String): String =
        "${normalizeBase(root)}/jm/jm/${endpoint.trimStart('/')}"

    /** 健康检查候选地址（先 `/jm/health`，再兜底 `/health`，兼容没挂前缀的反代写法）。 */
    fun healthCandidates(raw: String): List<String> {
        val root = normalizeBase(raw)
        if (root.isEmpty()) return emptyList()
        return listOf("$root/jm/health", "$root/health")
    }

    /** PROXY 模式下的图片前缀：`{root}/jm/img`。 */
    fun imageHost(raw: String): String {
        val root = normalizeBase(raw)
        return if (root.isEmpty()) "" else "$root/jm/img"
    }

    /** 服务端写接口（token/status/favorites/sync）基址：`{root}/jm/api/{name}`。 */
    fun apiActionUrl(raw: String, name: String): String =
        "${normalizeBase(raw)}/jm/api/${name.trimStart('/')}"
    /** 图片文件扩展名白名单（token 地址末尾要带上，客户端解析扩展名用） */
    private val IMG_EXTS = setOf("webp", "jpg", "jpeg", "png", "gif", "avif", "bmp")

    /**
     * 从「本机代理的图片地址」里取出 rest（`media/...`）。
     *
     * 只有 `{root}/jm/img/media/...` 这种自家地址才返回非空；
     * 官方线路地址（DIRECT 模式）返回 null —— 那些不该被换成 token。
     */
    fun restOfProxyImage(url: String, root: String): String? {
        val base = normalizeBase(root)
        if (base.isEmpty()) return null
        val prefix = "$base/jm/img/"
        if (!url.startsWith(prefix)) return null
        val rest = url.substring(prefix.length).substringBefore('?')
        return if (rest.startsWith("media/")) rest else null
    }

    /**
     * token 形式的图片地址：`{root}/jm/img/{token}{ext}`。
     *
     * 扩展名只是给客户端自己看的（下载器落盘要用、Coil 判断 mimetype 也用），
     * 服务端以 token 里加密的路径为准，不看这个后缀。
     */
    fun tokenImageUrl(root: String, token: String, rest: String): String {
        val ext = rest.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase()
        val suffix = if (ext in IMG_EXTS) ".$ext" else ""
        return "${normalizeBase(root)}/jm/img/$token$suffix"
    }

    /**
     * 封面地址。updateAt 非空时带 `?v=`，避免 CDN/Coil 缓存到换图前的旧封面。
     * imgHost 为空或 id 为空时返回空串（调用方据此显示占位）。
     */
    fun coverUrl(imgHost: String, comicId: String, updateAt: String = ""): String {
        val host = imgHost.trim().trimEnd('/')
        val id = comicId.trim()
        if (host.isEmpty() || id.isEmpty()) return ""
        val base = "$host/media/albums/${id}_3x4.jpg"
        val v = updateAt.trim()
        return if (v.isEmpty()) base else "$base?v=$v"
    }
}
