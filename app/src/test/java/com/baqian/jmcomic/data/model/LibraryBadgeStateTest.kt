package com.baqian.jmcomic.data.model

import com.baqian.jmcomic.data.local.DownloadEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 徽标聚合映射（纯函数，纯 JVM）。
 *
 * 这份状态是全站卡片徽标的唯一数据源：映射错了，表现就是「收藏了却没有红心」
 * 「下载完成还显示下载中」这类很难归因的观感 bug，所以规则单独锁死。
 */
class LibraryBadgeStateTest {

    @Test
    fun default_state_has_no_badges() {
        val s = LibraryBadgeState()
        assertTrue(s.favorites.isEmpty())
        assertTrue(s.downloads.isEmpty())
    }

    @Test
    fun empty_inputs_map_to_empty_state() {
        val s = libraryBadgeState(emptyList(), emptyList())
        assertEquals(emptySet<String>(), s.favorites)
        assertEquals(emptyMap<String, Int>(), s.downloads)
    }

    @Test
    fun favorite_ids_are_deduped_and_blanks_dropped() {
        val s = libraryBadgeState(listOf("1", "2", "1", "", "3"), emptyList())

        assertEquals(setOf("1", "2", "3"), s.favorites)
        // 空串不能变成一枚“无名徽标”
        assertTrue(!s.favorites.contains(""))
    }

    @Test
    fun download_status_is_indexed_by_comicId() {
        val s = libraryBadgeState(
            favoriteIds = listOf("1"),
            downloads = listOf(
                "10" to DownloadEntity.STATUS_RUNNING,
                "11" to DownloadEntity.STATUS_DONE,
                "12" to DownloadEntity.STATUS_PAUSED,
                "13" to DownloadEntity.STATUS_FAILED
            )
        )

        assertEquals(0, s.downloads["10"])
        assertEquals(1, s.downloads["11"])
        assertEquals(2, s.downloads["12"])
        assertEquals(3, s.downloads["13"])
        // 没下载过的本子查不到 → UI 侧读到 null 就是「无下载徽标」
        assertEquals(null, s.downloads["99"])
    }

    @Test
    fun duplicate_download_id_keeps_last_status() {
        val s = libraryBadgeState(
            emptyList(),
            listOf("10" to DownloadEntity.STATUS_RUNNING, "10" to DownloadEntity.STATUS_DONE)
        )

        assertEquals(1, s.downloads.size)
        assertEquals(DownloadEntity.STATUS_DONE, s.downloads["10"])
    }

    @Test
    fun favorites_and_downloads_are_independent() {
        // 一本可以同时「已收藏 + 已下载」，也可以只占其一
        val s = libraryBadgeState(
            favoriteIds = listOf("a", "b"),
            downloads = listOf("b" to DownloadEntity.STATUS_DONE, "c" to DownloadEntity.STATUS_RUNNING)
        )

        assertEquals(setOf("a", "b"), s.favorites)
        assertEquals(setOf("b", "c"), s.downloads.keys)
        assertTrue(s.favorites.contains("b") && s.downloads.containsKey("b"))
        assertTrue(s.favorites.contains("a") && !s.downloads.containsKey("a"))
        assertTrue(!s.favorites.contains("c") && s.downloads.containsKey("c"))
    }

    @Test
    fun entity_rows_project_to_pairs_without_loss() {
        // 仓库侧的转换就是这一行：entity → (comicId, status)；这里锁住映射口径
        val rows = listOf(
            DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_DONE, author = "作者A"),
            DownloadEntity(comicId = "2", status = DownloadEntity.STATUS_RUNNING)
        )
        val s = libraryBadgeState(emptyList(), rows.map { it.comicId to it.status })

        assertEquals(mapOf("1" to 1, "2" to 0), s.downloads)
        // author 是 v7 新列，默认空串，不参与徽标聚合
        assertEquals("作者A", rows[0].author)
        assertEquals("", rows[1].author)
    }
}
