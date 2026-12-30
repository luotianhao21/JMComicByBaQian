package com.baqian.jmcomic.data.repository

import com.baqian.jmcomic.data.model.ComicItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页装配的纯逻辑（无 Context / 无网络 / 无 Gson，纯 JVM 可跑）。
 *
 * 这些规则每一处都对应线上踩过的坑：
 *  - 单章本子没有 `series` → 必须回退出**一章**，否则阅读页与下载器拿到空章节列表直接罢工；
 *  - id 是 Gson 解出来的 Double（`123.0`）→ 不清理就会带着小数点去请求 `/read`；
 *  - `related_list` 缺失时老写法 `d["related_list"] ?: d` 会把本子自己当相关推荐（自引用 bug）；
 *  - `basic.relatedComics` 必须恒空，相关推荐只能走 `related()`，两段式加载才有意义。
 */
class ComicDetailAssemblerTest {

    /** 记录 toComic 每次拿到的 Map，用来验证「相关推荐是懒算的、且只算列表里那几项」 */
    private class Recorder {
        val seen = mutableListOf<Map<String, Any?>>()
        val toComic: (Map<String, Any?>) -> ComicItem = { m ->
            seen.add(m)
            ComicItem(id = ComicDetailAssembler.cleanId(m["id"]), name = m["name"]?.toString() ?: "")
        }
    }

    // ─────────────────────── cleanId ───────────────────────

    @Test
    fun cleanId_strips_gson_double_and_keeps_digits() {
        assertEquals("1454718", ComicDetailAssembler.cleanId(1454718.0))
        assertEquals("1454718", ComicDetailAssembler.cleanId("1454718.0"))
        assertEquals("1454718", ComicDetailAssembler.cleanId("1454718"))
        assertEquals("7", ComicDetailAssembler.cleanId(7))
        assertEquals("", ComicDetailAssembler.cleanId(null))
    }

    // ─────────────────────── 章节 ───────────────────────

    @Test
    fun no_series_falls_back_to_single_chapter_with_fallbackId() {
        val raw: Map<String, Any?> = mapOf("name" to "本子的名字")
        val parts = ComicDetailAssembler.assemble(raw, "999", Recorder().toComic)

        assertEquals(1, parts.basic.series.size)
        val ch = parts.basic.series[0]
        // raw 里没有 id → 必须用调用方给的 fallbackId，绝不能是空串（空串会让 /read 请求打空）
        assertEquals("999", ch.id)
        assertEquals("本子的名字", ch.name)
        assertEquals(1, ch.sort)
    }

    @Test
    fun empty_series_array_also_falls_back() {
        val raw: Map<String, Any?> = mapOf("id" to 123.0, "name" to "单章本", "series" to emptyList<Any?>())
        val parts = ComicDetailAssembler.assemble(raw, "999", Recorder().toComic)

        assertEquals(1, parts.basic.series.size)
        // raw 里有 id → 优先用 raw 的 id（清理掉 .0），而不是 fallbackId
        assertEquals("123", parts.basic.series[0].id)
        assertNotEquals("999", parts.basic.series[0].id)
    }

    @Test
    fun series_parsed_with_count_name_and_sort() {
        val raw: Map<String, Any?> = mapOf(
            "id" to 55.0,
            "series" to listOf(
                mapOf<String, Any?>("id" to 1001.0, "name" to "第1话", "sort" to 1.0, "addtime" to "2024-01-01"),
                mapOf<String, Any?>("id" to "1002.0", "name" to "第2话", "sort" to "2"),
                // name 缺失 → 按 sort 补「第N话」；sort 缺失 → 0
                mapOf<String, Any?>("id" to 1003.0)
            )
        )
        val parts = ComicDetailAssembler.assemble(raw, "999", Recorder().toComic)
        val s = parts.basic.series

        assertEquals(3, s.size)
        assertEquals("1001", s[0].id)
        assertEquals("第1话", s[0].name)
        assertEquals(1, s[0].sort)
        assertEquals("2024-01-01", s[0].addTime)
        // id / sort 的 String 形态同样要收敛
        assertEquals("1002", s[1].id)
        assertEquals(2, s[1].sort)
        assertEquals("第0话", s[2].name)
        assertEquals(0, s[2].sort)
        assertEquals("", s[2].addTime)
    }

    @Test
    fun series_wrapped_in_content_is_unwrapped() {
        // 部分服务端实现把列表包在 content/list/models/data 里，装配器必须自己拆开
        val raw: Map<String, Any?> = mapOf(
            "series" to mapOf<String, Any?>(
                "content" to listOf(
                    mapOf<String, Any?>("id" to 2001.0, "name" to "唯一一章", "sort" to 1.0)
                )
            )
        )
        val parts = ComicDetailAssembler.assemble(raw, "999", Recorder().toComic)

        assertEquals(1, parts.basic.series.size)
        assertEquals("2001", parts.basic.series[0].id)
        assertEquals("唯一一章", parts.basic.series[0].name)
    }

    // ─────────────────────── tags / author ───────────────────────

    @Test
    fun tags_and_author_accept_list_form() {
        val raw: Map<String, Any?> = mapOf(
            "tags" to listOf("C99", "全彩"),
            "author" to listOf("作者A")
        )
        val parts = ComicDetailAssembler.assemble(raw, "1", Recorder().toComic)

        assertEquals(listOf("C99", "全彩"), parts.basic.tags)
        assertEquals(listOf("作者A"), parts.basic.author)
    }

    @Test
    fun tags_and_author_of_wrong_type_become_empty_not_crash() {
        // 服务端把 tags 给成字符串、author 给成对象、或者干脆缺失：都只能是空表
        val raw: Map<String, Any?> = mapOf(
            "tags" to "C99,全彩",
            "author" to mapOf<String, Any?>("name" to "作者A")
        )
        val parts = ComicDetailAssembler.assemble(raw, "1", Recorder().toComic)

        assertTrue(parts.basic.tags.isEmpty())
        assertTrue(parts.basic.author.isEmpty())
    }

    // ─────────────────────── 相关推荐 ───────────────────────

    @Test
    fun missing_related_list_yields_no_recommendation() {
        // 这就是被修掉的自引用 bug：缺失时老写法会解析整个 raw，于是推荐里出现本子自己
        val raw: Map<String, Any?> = mapOf("id" to 77.0, "name" to "本子自己")
        val r = Recorder()
        val parts = ComicDetailAssembler.assemble(raw, "77", r.toComic)

        assertTrue(parts.related().isEmpty())
        // 只有 info 调过一次 toComic，没有任何“推荐”被映射出来
        assertEquals(1, r.seen.size)
        assertEquals("77", parts.basic.info.id)
    }

    @Test
    fun related_list_maps_every_item_and_counts_calls() {
        val raw: Map<String, Any?> = mapOf(
            "id" to 77.0,
            "related_list" to listOf(
                mapOf<String, Any?>("id" to 1.0, "name" to "推荐1"),
                mapOf<String, Any?>("id" to 2.0, "name" to "推荐2"),
                mapOf<String, Any?>("id" to 3.0, "name" to "推荐3")
            )
        )
        val r = Recorder()
        val parts = ComicDetailAssembler.assemble(raw, "77", r.toComic)

        // 装配阶段只映射了 info：相关推荐是**懒算**的，首屏不会为它付代价
        assertEquals(1, r.seen.size)

        val related = parts.related()
        assertEquals(3, related.size)
        assertEquals(listOf("1", "2", "3"), related.map { it.id })
        assertEquals(listOf("推荐1", "推荐2", "推荐3"), related.map { it.name })
        // info 1 次 + 推荐 3 次
        assertEquals(4, r.seen.size)
        // 被映射的正是 related_list 里那三项，没有把本子自己塞进去
        assertEquals(listOf(1.0, 2.0, 3.0), r.seen.drop(1).map { it["id"] })
    }

    @Test
    fun related_list_of_wrong_type_is_ignored_without_throwing() {
        val asMap: Map<String, Any?> = mapOf("related_list" to mapOf<String, Any?>("id" to 77.0))
        assertTrue(ComicDetailAssembler.assemble(asMap, "77", Recorder().toComic).related().isEmpty())

        val asString: Map<String, Any?> = mapOf("related_list" to "none")
        assertTrue(ComicDetailAssembler.assemble(asString, "77", Recorder().toComic).related().isEmpty())

        val asNumber: Map<String, Any?> = mapOf("related_list" to 0.0)
        assertTrue(ComicDetailAssembler.assemble(asNumber, "77", Recorder().toComic).related().isEmpty())
    }

    @Test
    fun related_list_skips_non_map_entries() {
        val raw: Map<String, Any?> = mapOf(
            "related_list" to listOf(
                mapOf<String, Any?>("id" to 1.0),
                "脏数据",
                42.0,
                mapOf<String, Any?>("id" to 2.0)
            )
        )
        val related = ComicDetailAssembler.assemble(raw, "77", Recorder().toComic).related()

        assertEquals(2, related.size)
        assertEquals(listOf("1", "2"), related.map { it.id })
    }

    @Test
    fun related_is_repeatable_for_retry() {
        val raw: Map<String, Any?> = mapOf(
            "related_list" to listOf(mapOf<String, Any?>("id" to 1.0), mapOf<String, Any?>("id" to 2.0))
        )
        val parts = ComicDetailAssembler.assemble(raw, "77", Recorder().toComic)

        // UI 的「相关推荐加载失败 → 重试」会再调一次，结果必须等价
        assertEquals(parts.related(), parts.related())
        assertEquals(2, parts.related().size)
    }

    @Test
    fun basic_never_carries_related_comics() {
        val raw: Map<String, Any?> = mapOf(
            "id" to 77.0,
            "related_list" to listOf(
                mapOf<String, Any?>("id" to 1.0),
                mapOf<String, Any?>("id" to 2.0),
                mapOf<String, Any?>("id" to 3.0)
            )
        )
        val parts = ComicDetailAssembler.assemble(raw, "77", Recorder().toComic)

        // 契约：basic.relatedComics 恒空，推荐只能从 related() 走
        assertTrue(parts.basic.relatedComics.isEmpty())
        assertEquals(3, parts.related().size)
        assertTrue(parts.basic.relatedComics.isEmpty())
    }

    @Test
    fun info_goes_through_injected_toComic_exactly_once() {
        val raw: Map<String, Any?> = mapOf("id" to 88.0, "name" to "本子")
        val r = Recorder()
        val parts = ComicDetailAssembler.assemble(raw, "999", r.toComic)

        assertEquals(1, r.seen.size)
        assertEquals(raw, r.seen[0])
        assertEquals("88", parts.basic.info.id)
        assertEquals("本子", parts.basic.info.name)
    }
}
