package com.baqian.jmcomic.data.repository

import com.baqian.jmcomic.data.model.ChapterItem
import com.baqian.jmcomic.data.model.ComicDetail
import com.baqian.jmcomic.data.model.ComicItem

/**
 * 详情页两段式加载的载体：**基本信息立即可用，相关推荐按需再算**。
 *
 * 为什么要拆开：`/album` 一次就返回了 info + series + tags + author + related_list，
 * 但相关推荐要先逐项做封面归一（拼 imgHost、带 ?v=）才能上屏，而首屏真正需要的是
 * 标题/封面/章节/按钮状态。把它们分成两段，详情页可以先渲染基本信息（含骨架消失），
 * 相关推荐区自己走「加载 → 就绪 / 失败重试 / 无则隐藏」，互不阻塞。
 *
 * 契约：
 *  - [basic] 的 `relatedComics` **恒为 emptyList()**，相关推荐只能通过 [related] 取，
 *    避免「首屏就把推荐一起算了」这条老路悄悄回来；
 *  - [related] 可以被调用多次（重试），每次重新映射，结果等价；
 *  - 本类不持 Context / 不 new Gson / 不发网络请求：raw 是已经拿到手的 Map，
 *    `toComic` 由调用方注入（仓库那边是 `::mapToComic`，内含封面归一）。
 */
class ComicDetailParts internal constructor(
    val basic: ComicDetail,
    private val relatedRaw: List<Map<String, Any?>>,
    private val toComic: (Map<String, Any?>) -> ComicItem
) {
    /** 相关推荐列表；没有（或类型不对）就是空表 —— 空表在 UI 侧等于「该分区不渲染」。 */
    fun related(): List<ComicItem> = relatedRaw.map(toComic)
}

/**
 * 详情页装配器：**纯解析**，无 Android 依赖，可直接 JVM 单测。
 *
 * 这里集中了三类历史上反复踩坑的规则：
 *  1. Gson 把 JSON 数字解成 Double（`1454718.0`），id 必须收敛成纯数字串 —— [cleanId]；
 *  2. 服务端各实现的列表字段名不统一（content/list/models/data/categories）—— [parseList]；
 *  3. 单章本子没有 `series`，得用本子自身当唯一一章，否则阅读页/下载器拿不到章节 —— [assemble]。
 */
object ComicDetailAssembler {

    /** 将 Gson 解析的 ID（可能是 Double/String）转为干净的纯数字字符串 */
    fun cleanId(v: Any?): String = when (v) {
        is Double -> v.toLong().toString()
        is Number -> v.toLong().toString()
        is String -> v.substringBefore('.')  // "1454718.0" → "1454718"
        else -> v?.toString() ?: ""
    }

    /**
     * 把任意形态的响应收敛成「Map 列表」。
     * 兼容三种：直接是数组；包在 content/list/models/data/categories 任一层里；其余当空。
     */
    fun parseList(data: Any?): List<Map<String, Any?>> {
        val raw: List<*> = when (data) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val m = data as Map<String, Any?>
                val content = m["content"] as? List<*> ?: emptyList<Any?>()
                val list = m["list"] as? List<*> ?: content
                val models = m["models"] as? List<*> ?: list
                val d = m["data"] as? List<*> ?: models
                m["categories"] as? List<*> ?: d
            }
            is List<*> -> data
            else -> emptyList<Any?>()
        }
        @Suppress("UNCHECKED_CAST")
        return raw.filterIsInstance<Map<String, Any?>>()
    }

    /** 章节列表：name 缺失时按序号补「第N话」，sort 兼容 Double / String */
    fun parseChapters(data: Any?): List<ChapterItem> = parseList(data).map {
        val sortInt = (it["sort"] as? Double)?.toInt() ?: (it["sort"] as? String)?.toIntOrNull() ?: 0
        val name = it["name"]?.toString()?.takeIf { s -> s.isNotEmpty() } ?: "第${sortInt}话"
        ChapterItem(id = cleanId(it["id"]), name = name, sort = sortInt, addTime = it["addtime"]?.toString() ?: "")
    }

    /** tags / author 这类字符串数组：类型不对（缺失、String、Map）一律给空表，不抛 */
    fun stringList(v: Any?): List<String> = (v as? List<*>)?.map { it.toString() } ?: emptyList()

    /**
     * 相关推荐的原始 Map 列表。
     *
     * **只有 `related_list` 本身是数组时才算推荐**。老写法是 `parseComics(d["related_list"] ?: d)`：
     * 字段缺失时会退化成解析整个本子对象，于是「相关推荐」里出现本子自己（自引用 bug）。
     * 这里把「缺失」和「类型不对」都收敛成空表，UI 侧空表 = 不渲染该分区。
     */
    fun relatedRawOf(raw: Map<String, Any?>): List<Map<String, Any?>> = when (val v = raw["related_list"]) {
        is List<*> -> parseList(v)
        else -> emptyList()
    }

    /**
     * 装配详情页。
     *
     * @param raw        `/album` 的原始 Map（调用方保证非空）
     * @param fallbackId 单章回退用的本子 id（raw 里 id 缺失/为空时兜底，绝不能给出空章节 id，
     *                   否则阅读页与下载器都会拿到 "" 去请求）
     * @param toComic    Map → ComicItem 的映射（由仓库注入，内含封面归一）
     */
    fun assemble(
        raw: Map<String, Any?>,
        fallbackId: String,
        toComic: (Map<String, Any?>) -> ComicItem
    ): ComicDetailParts {
        val series = parseChapters(raw["series"])
        // 没有 series：本子本身就是唯一一章（用自身 id），与线上既有行为一致
        val chapters = if (series.isEmpty()) {
            listOf(
                ChapterItem(
                    id = cleanId(raw["id"]).ifEmpty { fallbackId },
                    name = raw["name"]?.toString() ?: "第1话",
                    sort = 1
                )
            )
        } else series

        val basic = ComicDetail(
            info = toComic(raw),
            series = chapters,
            tags = stringList(raw["tags"]),
            author = stringList(raw["author"]),
            // 相关推荐不进基本信息：只能通过 ComicDetailParts.related() 拿
            relatedComics = emptyList()
        )
        return ComicDetailParts(basic, relatedRawOf(raw), toComic)
    }
}
