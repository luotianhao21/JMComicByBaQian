package com.baqian.jmcomic.ui.components

import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.model.LibraryBadgeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卡片徽标判定（纯函数，纯 JVM）。
 *
 * 这里锁的是「一张卡片该显示哪几枚徽标」的规则，不是绘制：绘制由 [ComicBadgeChips] 负责。
 * 规则一旦错了，观感 bug 极难归因（「我明明收藏了，卡片上没有红心」/「下载完了还显示在下载」），
 * 所以把判定从 Compose 里抽出来单测。
 */
class LibraryBadgesTest {

    // ── 工具：造快照 ────────────────────────────────────────────────────────
    private fun stateOf(
        favorites: Set<String> = emptySet(),
        downloads: Map<String, Int> = emptyMap()
    ) = LibraryBadgeState(favorites = favorites, downloads = downloads)

    private val emptyState = LibraryBadgeState()

    /** 四态全覆盖：没收藏也没下载 → 一个徽标都不许有 */
    @Test
    fun no_records_yields_no_badges() {
        val b = cardBadges("100", emptyState)

        assertFalse(b.favorite)
        assertEquals(DownloadBadge.NONE, b.download)
        assertTrue(b.isEmpty)
    }

    @Test
    fun favorite_only_shows_favorite_badge() {
        val b = cardBadges("100", stateOf(favorites = setOf("100")))

        assertTrue(b.favorite)
        assertEquals(DownloadBadge.NONE, b.download)
        assertFalse(b.isEmpty)
    }

    @Test
    fun downloaded_comic_shows_done_badge() {
        val b = cardBadges(
            "200",
            stateOf(downloads = mapOf("200" to DownloadEntity.STATUS_DONE))
        )

        assertFalse(b.favorite)
        assertEquals(DownloadBadge.DONE, b.download)
    }

    @Test
    fun running_download_shows_partial_badge() {
        val b = cardBadges(
            "300",
            stateOf(downloads = mapOf("300" to DownloadEntity.STATUS_RUNNING))
        )

        assertEquals(DownloadBadge.PARTIAL, b.download)
        assertFalse(b.favorite)
    }

    /** 暂停/失败也算「有记录但没下完」：卡片上都是一枚“还没下完”的图标，不进详情无法区分 */
    @Test
    fun paused_and_failed_are_partial_too() {
        val paused = cardBadges("301", stateOf(downloads = mapOf("301" to DownloadEntity.STATUS_PAUSED)))
        val failed = cardBadges("302", stateOf(downloads = mapOf("302" to DownloadEntity.STATUS_FAILED)))

        assertEquals(DownloadBadge.PARTIAL, paused.download)
        assertEquals(DownloadBadge.PARTIAL, failed.download)
    }

    /** 收藏 + 下载并存：两枚徽标同时显示（顺序由 ComicBadgeChips 固定为 收藏 → 下载） */
    @Test
    fun favorite_and_download_coexist() {
        val b = cardBadges(
            "400",
            stateOf(
                favorites = setOf("400"),
                downloads = mapOf("400" to DownloadEntity.STATUS_DONE)
            )
        )

        assertTrue(b.favorite)
        assertEquals(DownloadBadge.DONE, b.download)
        assertFalse(b.isEmpty)
    }

    /**
     * 收藏页的卡片左上角已有可点的红心按钮（showFavorite && onFavoriteClick != null），
     * 此时不再叠收藏徽标 —— 同一张卡出现两个红心，用户会以为其中一个是开关。
     * 但下载徽标与红心按钮无关，必须照常显示。
     */
    @Test
    fun favorite_button_suppresses_only_favorite_badge() {
        val state = stateOf(
            favorites = setOf("500"),
            downloads = mapOf("500" to DownloadEntity.STATUS_DONE)
        )

        val suppressed = cardBadges("500", state, showFavoriteButton = true)
        assertFalse(suppressed.favorite)
        assertEquals(DownloadBadge.DONE, suppressed.download)

        // 同一份快照，普通卡片（没有红心按钮）则两枚都显示
        val normal = cardBadges("500", state, showFavoriteButton = false)
        assertTrue(normal.favorite)
        assertEquals(DownloadBadge.DONE, normal.download)
    }

    /** 只有下载、且带红心按钮的卡片：抑制收藏也不该把下载一起吞掉 */
    @Test
    fun suppressed_favorite_card_still_shows_partial_download() {
        val b = cardBadges(
            "600",
            stateOf(downloads = mapOf("600" to DownloadEntity.STATUS_RUNNING)),
            showFavoriteButton = true
        )

        assertFalse(b.favorite)
        assertEquals(DownloadBadge.PARTIAL, b.download)
    }

    /** 空 id：脏数据不该变成“无名徽标”，即使快照里恰好有 "" 也一律不显示 */
    @Test
    fun blank_comic_id_never_produces_badges() {
        val dirty = stateOf(
            favorites = setOf("", "  "),
            downloads = mapOf("" to DownloadEntity.STATUS_DONE, "  " to DownloadEntity.STATUS_RUNNING)
        )

        assertTrue(cardBadges("", dirty).isEmpty)
        assertTrue(cardBadges("   ", dirty).isEmpty)
        assertTrue(cardBadges("", emptyState).isEmpty)
    }

    /** 快照里没有这张卡：只读判定，不崩、不返回默认“可疑”值 */
    @Test
    fun unknown_comic_id_is_empty() {
        val state = stateOf(
            favorites = setOf("1", "2"),
            downloads = mapOf("3" to DownloadEntity.STATUS_DONE)
        )

        assertTrue(cardBadges("999", state).isEmpty)
    }

    /** 默认参数的卡片状态就是「什么都没有」，ComicBadgeChips 据此不渲染任何占位 */
    @Test
    fun default_card_badges_is_empty() {
        assertTrue(CardBadges().isEmpty)
        assertEquals(DownloadBadge.NONE, CardBadges().download)
        assertFalse(CardBadges(favorite = true).isEmpty)
        assertFalse(CardBadges(download = DownloadBadge.PARTIAL).isEmpty)
    }

    /**
     * 收藏页（整页都是收藏）走的是 [suppressFavoriteBadge]，**不是** showFavoriteButton：
     * 那一页的卡片上并没有红心按钮（DragDropGrid 只传 onClick/onLongClick/imageLoader/pinCover），
     * 所以必须靠这个页面级开关把「已收藏」徽标按掉，否则每张封面都糊一枚零信息量的红心。
     * 下载徽标与页面语义无关，必须照常显示。
     */
    @Test
    fun suppress_page_favorite_badge_keeps_download_badge() {
        val state = stateOf(
            favorites = setOf("700"),
            downloads = mapOf("700" to DownloadEntity.STATUS_DONE)
        )

        val b = cardBadges("700", state, suppressFavoriteBadge = true)

        assertFalse(b.favorite)
        assertEquals(DownloadBadge.DONE, b.download)
        assertFalse(b.isEmpty) // 还有下载徽标，仍要渲染徽标行
    }

    /** 只抑制收藏徽标：同一份快照在普通页面（首页/搜索/分类）仍然要显示红心 */
    @Test
    fun suppress_page_favorite_badge_clears_favorite_only() {
        val state = stateOf(favorites = setOf("701"))

        assertFalse(cardBadges("701", state, suppressFavoriteBadge = true).favorite)
        assertTrue(cardBadges("701", state).favorite)
        // 收藏页里没下载过的本子：抑制后一枚徽标都不剩 → 不渲染、不占位
        assertTrue(cardBadges("701", state, suppressFavoriteBadge = true).isEmpty)
    }

    /** 两个开关同时为 true（页面是收藏页、卡片又自带红心按钮）：更严格地不显示，且不崩 */
    @Test
    fun both_suppression_switches_together_are_safe() {
        val state = stateOf(
            favorites = setOf("800"),
            downloads = mapOf("800" to DownloadEntity.STATUS_RUNNING)
        )

        val b = cardBadges(
            "800",
            state,
            showFavoriteButton = true,
            suppressFavoriteBadge = true
        )

        assertFalse(b.favorite)
        assertEquals(DownloadBadge.PARTIAL, b.download)

        // 空快照 + 两个开关全开：同样只是“没有徽标”，不抛异常
        assertTrue(
            cardBadges(
                "801",
                emptyState,
                showFavoriteButton = true,
                suppressFavoriteBadge = true
            ).isEmpty
        )
    }
}