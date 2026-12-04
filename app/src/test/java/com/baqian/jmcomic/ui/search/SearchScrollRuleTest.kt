package com.baqian.jmcomic.ui.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索页滚动位置规则。
 *
 * 线上 bug：搜索结果滑到中间 → 点开一本 → 返回，列表被弹回第一条。
 * 原因是返回时组合重建、`LaunchedEffect(searchSeq)` 重跑，而旧判断只看 `searchSeq > 0`。
 */
class SearchScrollRuleTest {

    @Test
    fun first_search_after_entering_resets_to_top() {
        // 一进来还没搜过：handled=0，搜完 seq=1 → 应该滚顶
        assertTrue(shouldResetSearchScroll(searchSeq = 1, handledSeq = 0))
    }

    @Test
    fun returning_from_detail_keeps_position() {
        // 搜过一次并被消费：seq==handled → 不滚顶（这就是修复点）
        assertFalse(shouldResetSearchScroll(searchSeq = 3, handledSeq = 3))
    }

    @Test
    fun new_query_still_resets() {
        // 返回后换个关键词再搜：seq 增长 → 仍然要回顶部
        assertTrue(shouldResetSearchScroll(searchSeq = 4, handledSeq = 3))
    }

    @Test
    fun never_searched_does_nothing() {
        assertFalse(shouldResetSearchScroll(searchSeq = 0, handledSeq = 0))
    }
}