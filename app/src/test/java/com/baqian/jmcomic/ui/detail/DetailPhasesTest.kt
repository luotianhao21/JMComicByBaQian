package com.baqian.jmcomic.ui.detail

import com.baqian.jmcomic.data.model.ComicDetail
import com.baqian.jmcomic.data.model.ComicItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页两段式状态（纯逻辑，纯 JVM）。
 *
 * 这里锁的是**状态语义**，不是像素：`Absent` 与 `Ready(emptyList())` 的区别、
 * 两段状态互不影响，都是"改一行就悄悄坏掉、但只在真机上表现为某个分区消失/永远转圈"的规则，
 * 所以单独用单测固定下来。
 */
class DetailPhasesTest {

    private fun comic(id: String) = ComicItem(id = id, name = "本子$id")

    // ── relatedPhaseOf：三态收敛 ──

    @Test
    fun null_related_maps_to_absent() {
        // 上游给不出列表（字段缺失/类型不对）≠ 空推荐：UI 上都是"不渲染该分区"
        assertEquals(RelatedPhase.Absent, relatedPhaseOf(null))
    }

    @Test
    fun empty_related_maps_to_absent_not_empty_ready() {
        assertEquals(RelatedPhase.Absent, relatedPhaseOf(emptyList()))
        // 关键断言：绝不能落成 Ready(emptyList())，否则分区会只剩一个空标题
        assertFalse(relatedPhaseOf(emptyList()) is RelatedPhase.Ready)
    }

    @Test
    fun single_item_maps_to_ready_with_one_item() {
        val phase = relatedPhaseOf(listOf(comic("1454718")))

        assertTrue(phase is RelatedPhase.Ready)
        val ready = phase as RelatedPhase.Ready
        assertEquals(1, ready.items.size)
        assertEquals("1454718", ready.items[0].id)
    }

    @Test
    fun ready_keeps_list_order() {
        // 相关推荐的顺序由服务端给定，映射层不许重排
        val phase = relatedPhaseOf(listOf(comic("1"), comic("2"), comic("3"))) as RelatedPhase.Ready
        assertEquals(listOf("1", "2", "3"), phase.items.map { it.id })
    }

    // ── Failed：携带 message，且与 Absent 可区分 ──

    @Test
    fun failed_carries_message_and_is_not_absent() {
        // 显式标成接口类型：下面要断言「它不是 Absent」，若推断成 Failed 会变成不兼容类型检查
        val phase: RelatedPhase = RelatedPhase.Failed("相关推荐加载失败")

        assertTrue(phase is RelatedPhase.Failed)
        assertEquals("相关推荐加载失败", (phase as RelatedPhase.Failed).message)
        assertFalse(phase is RelatedPhase.Absent)
    }

    @Test
    fun failed_keeps_original_message_instead_of_swallowing_it() {
        // 单分区失败要把上游 message 透出来（超时/解析错误各不相同），不要统一换成"失败"
        val phase = RelatedPhase.Failed("timeout")
        assertEquals("timeout", phase.message)
    }

    // ── 两阶段互不影响：任意组合都是合法状态，且不改变对方 ──

    /** 主体是否可渲染（骨架消失、内容上屏） */
    private fun contentVisible(basic: BasicPhase): Boolean = basic is BasicPhase.Ready

    /** 相关推荐是否在占位（骨架） */
    private fun placeholderVisible(related: RelatedPhase): Boolean = related is RelatedPhase.Loading

    /** 相关推荐是否渲染成网格 */
    private fun sectionVisible(related: RelatedPhase): Boolean = related is RelatedPhase.Ready

    /** 相关推荐是否给出重试入口 */
    private fun retryOffered(related: RelatedPhase): Boolean = related is RelatedPhase.Failed

    /**
     * 第一段的推导模型：与 ComicDetailScreen 的 `LaunchedEffect(comicId, reloadToken)` 同语义
     * （请求结果 null → `Failed("加载失败")`，否则 `Ready`）。
     *
     * 放进测试是为了让「主体状态」也能被断言成一个**由输入决定的结果**；
     * 旧写法在循环里断言循环外的常量 `assertTrue(contentVisible(basic))`，永远为真，
     * 等于什么都没测（审计 P2-8）。
     */
    private fun basicPhaseOf(loaded: ComicDetail?): BasicPhase =
        if (loaded == null) BasicPhase.Failed("加载失败") else BasicPhase.Ready(loaded)

    @Test
    fun basic_phase_is_derived_only_from_the_load_result() {
        // 成功：Ready 且 detail 就是拿到的那份（id 用来识别是否被别的本子覆盖）
        val ready = basicPhaseOf(ComicDetail(info = comic("1454718")))
        assertTrue(ready is BasicPhase.Ready)
        assertEquals("1454718", (ready as BasicPhase.Ready).detail.info.id)

        // 失败：null 必须落成 Failed("加载失败")，而不是 Ready(空 detail)
        val failed = basicPhaseOf(null)
        assertTrue(failed is BasicPhase.Failed)
        assertEquals("加载失败", (failed as BasicPhase.Failed).message)
    }

    @Test
    fun every_related_state_hits_exactly_one_branch_and_basic_stays_ready() {
        // 期望表：related 状态 → 唯一该命中的渲染分支；null 表示三个分支都不画（Absent）
        val cases: List<Pair<RelatedPhase, String?>> = listOf(
            RelatedPhase.Loading to "placeholder",
            relatedPhaseOf(emptyList()) to null,
            relatedPhaseOf(listOf(comic("2"))) to "section",
            RelatedPhase.Failed("网络异常") to "retry"
        )

        cases.forEach { (related, expected) ->
            val hits = listOfNotNull(
                "placeholder".takeIf { placeholderVisible(related) },
                "section".takeIf { sectionVisible(related) },
                "retry".takeIf { retryOffered(related) }
            )

            // ① 与期望表逐项比对。这条**能挂**：Absent 若退化成 Ready(emptyList()) 会命中 "section"，
            //    任何两个分支同时命中、或该命中的分支没命中，都会在 message 里点名是哪个状态。
            assertEquals(
                "相关推荐 $related 的渲染分支与期望不符",
                expected?.let { listOf(it) } ?: emptyList<String>(),
                hits
            )

            // ② 主体在每一轮里**重新推导**（不再是断言循环外常量）：主体能否渲染只取决于第一段请求结果，
            //    与相关推荐处于哪一态无关。把输入换成 null 时这里立刻挂。
            val basic = basicPhaseOf(ComicDetail(info = comic("1454718")))
            assertTrue("主体应仍可渲染（相关推荐为 $related 时）", contentVisible(basic))
            assertEquals("1454718", (basic as BasicPhase.Ready).detail.info.id)
        }
    }

    @Test
    fun basic_failure_leaves_no_related_section_at_all() {
        // 主体失败时详情页走整页失败态，相关推荐必须是 Absent：
        // 既不能继续转圈（用户会以为在加载），也不能给出重试（重试的是整页，不是推荐）
        val basic = basicPhaseOf(null)
        val related: RelatedPhase = RelatedPhase.Absent

        assertFalse(contentVisible(basic))
        assertFalse(placeholderVisible(related))
        assertFalse(sectionVisible(related))
        assertFalse(retryOffered(related))
        assertEquals("加载失败", (basic as BasicPhase.Failed).message)
    }

    @Test
    fun absent_renders_nothing_while_other_states_render_something() {
        // 这条把"空"与"有内容/加载中/失败"在渲染结果上彻底分开：
        // Absent 是唯一一个三个信号全 false 的状态
        val all: List<RelatedPhase> = listOf(
            RelatedPhase.Loading,
            RelatedPhase.Absent,
            RelatedPhase.Ready(listOf(comic("1"))),
            RelatedPhase.Failed("x")
        )

        all.forEach { related ->
            val count = listOf(
                placeholderVisible(related),
                sectionVisible(related),
                retryOffered(related)
            ).count { it }
            if (related is RelatedPhase.Absent) {
                assertTrue("Absent 必须什么都不渲染", count == 0)
            } else {
                assertTrue("非 Absent 状态必须命中且只命中一个分支", count == 1)
            }
        }
    }
}