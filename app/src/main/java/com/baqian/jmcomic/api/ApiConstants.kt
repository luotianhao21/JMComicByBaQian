package com.baqian.jmcomic.api

/**
 * 搜索每页条数。
 * 官方 Search.tsx 的 pageLimit = ceil(total / 80)，旧 App 按 20 算导致页码与官方错位
 * （翻页重复/漏页），这里统一成 80，所有分页计算都必须引用这个常量。
 */
const val SEARCH_PAGE_SIZE = 80

/** 官方合法排序 key（Search.tsx / searchAction.ts）：""=最新, mv=最多浏览, mp=最多图片, tf=最多爱心 */
internal val SEARCH_SORT_KEYS = setOf("", "mv", "mp", "tf")

/**
 * 排序值收敛。
 * 老 UI 仍会传 "mr"（最新）/ "md"（最多下载），官方根本没有这两个值，
 * 直接发出去只会被服务端按默认处理（历史 bug 的根源之一）。
 * 规则：只放行 mv/mp/tf，其余（含 ""、"mr"、"md"、乱码）全部回落到最新 ""。
 */
internal fun normalizeSearchSort(raw: String?): String {
    val s = (raw ?: "").trim().lowercase()
    return if (s in SEARCH_SORT_KEYS && s.isNotEmpty()) s else ""
}

/**
 * 自建服务端 `/jm/api/…`（token / status / favorites / sync / run）的共享密钥。
 *
 * 为什么必须有：这几个接口是写接口（可覆盖服务端 JM 会话、伪造「永久不过期」收藏、
 * 反复触发同步打到上游），服务端一旦在 config.json 里配置了 `server.api_key`，
 * 不带 `X-JM-Key` 的请求会被 401 打回（审计 P1-5）。
 *
 * 约定：服务端没配 api_key 时不校验，所以这里带上也无害；值为空则不发这个头。
 * 这类请求全部失败静默，绝不因为鉴权失败影响正常浏览。
 */
const val SERVER_API_KEY = "jmbq-cdn-2026-7f3a91"


/** 登录 / 云同步 / 标签 / 云端更新的服务端（原 42.194.194.77 已迁移） */
const val LOGIN_SERVER_BASE = "http://124.221.150.117"

/** 本地 CDN 的 token 密钥（AES-256-GCM），必须与服务端 config.json 的 cdn.secret 一致 */
const val LOCAL_CDN_SECRET = "jmbq-local-cdn-2026-1203-9f3c1a7b"

/** 本地 CDN token 有效期（秒） */
const val LOCAL_CDN_TOKEN_TTL = 7L * 24 * 3600
