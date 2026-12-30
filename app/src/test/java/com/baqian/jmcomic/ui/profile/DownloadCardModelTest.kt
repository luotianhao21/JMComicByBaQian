package com.baqian.jmcomic.ui.profile

import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.DownloadEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载卡片状态折叠（纯函数，纯 JVM）。
 *
 * 这里锁的是「四种态 → 进度/文案/主动作/能否导出」的映射口径。之所以值得单独测：
 * 下载页与详情页共用同一套文案，历史上两处各写一份判断，出现过「卡片写暂停、按钮写继续」
 * 这种只能靠肉眼发现的错配；把它折成纯函数后，错配会先在单测里红。
 *
 * 关于构造 [ComicDownloader.State]：它是 `object ComicDownloader` 的嵌套 data class（非 inner），
 * 构造函数只吃值字段，`running/done/failed/progress` 都是按 `status` 算的 getter，
 * 所以 JVM 单测可以直接 `State(...)`，不必启动下载器、也不必改 ComicDownloader 加工厂方法。
 * 唯一的外部调用是运行中态走 `downloadStatusText` → `ComicDownloader.formatSpeed`，
 * 那只是一段 String.format，不碰 Android。
 */
class DownloadCardModelTest {

    /** 体积格式化固定成「数字+B」，避免单测依赖 CacheManager（那是 Android 侧按 KB/MB 取整的实现） */
    private val bytesFormatter: (Long) -> String = { "${it}B" }

    private fun modelOf(
        entity: DownloadEntity?,
        live: ComicDownloader.State?
    ): DownloadCardModel = downloadCardModel(entity, live, bytesFormatter)

    // ─────────────────────────── 运行中 ───────────────────────────

    @Test
    fun running_maps_progress_and_pause_action() {
        val live = ComicDownloader.State(
            chaptersTotal = 8,
            chaptersDone = 3,
            preparedChapters = 8,
            donePages = 120,
            totalPages = 480,
            speed = 2_000_000L,
            preparing = false
        )
        val m = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_RUNNING), live)

        // 120/480 = 0.25：进度按页算，与详情页一致
        assertEquals(0.25f, m.progress!!, 0.001f)
        assertEquals(PrimaryAction.PAUSE, m.primary)
        assertFalse(m.canExport)
        // 文案交给 downloadStatusText（含百分比/页数/网速），不在这里另起一套
        assertTrue(m.statusLine.startsWith("下载中"))
        assertTrue(m.statusLine.contains("120/480 页"))
    }

    @Test
    fun preparing_has_unknown_progress() {
        // 准备阶段 totalPages 还是 0：null 表示「不确定」，UI 走 indeterminate 进度条，
        // 不能返回 0f —— 那会被画成「0% 卡住」
        val live = ComicDownloader.State(
            chaptersTotal = 8,
            preparedChapters = 2,
            preparing = true
        )
        val m = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_RUNNING), live)

        assertNull(m.progress)
        assertEquals(PrimaryAction.PAUSE, m.primary)
        assertFalse(m.canExport)
        assertTrue(m.statusLine.startsWith("准备中"))
    }

    @Test
    fun running_with_zero_total_pages_keeps_zero_progress_not_null() {
        // 已经过了准备阶段但总页数仍是 0（极端：详情页回了空章节）→ 0f，而不是 null：
        // null 只留给「还不知道」，0f 表示「知道，就是 0」
        val live = ComicDownloader.State(totalPages = 0, preparing = false)
        val m = modelOf(null, live)

        assertEquals(0f, m.progress!!, 0.001f)
        assertEquals(PrimaryAction.PAUSE, m.primary)
    }

    // ─────────────────────────── 完成 ───────────────────────────

    @Test
    fun done_maps_open_export_and_full_status_line() {
        val live = ComicDownloader.State(
            chaptersTotal = 8,
            chaptersDone = 8,
            donePages = 480,
            totalPages = 480,
            status = DownloadEntity.STATUS_DONE,
            preparing = false
        )
        val entity = DownloadEntity(
            comicId = "1",
            name = "示例本子",
            author = "作者A",
            chaptersTotal = 8,
            chaptersDone = 8,
            totalPages = 480,
            donePages = 480,
            status = DownloadEntity.STATUS_DONE,
            sizeBytes = 12_400_000L
        )
        val m = modelOf(entity, live)

        assertEquals(1f, m.progress!!, 0.001f)
        assertEquals(PrimaryAction.OPEN, m.primary)
        assertTrue(m.canExport)
        // 文案形如「已下载完成 · 8/8 章 · 12400000B」
        assertEquals("已下载完成 · 8/8 章 · 12400000B", m.statusLine)
    }

    @Test
    fun done_without_size_omits_size_segment() {
        // 刚下完的一瞬 sizeBytes 还没回填：省略体积段，而不是写「0 B」
        val entity = DownloadEntity(
            comicId = "1",
            chaptersTotal = 2,
            chaptersDone = 2,
            status = DownloadEntity.STATUS_DONE,
            sizeBytes = 0L
        )
        val m = modelOf(entity, null)

        assertEquals("已下载完成 · 2/2 章", m.statusLine)
        assertEquals(1f, m.progress!!, 0.001f)
        assertTrue(m.canExport)
    }

    @Test
    fun done_without_chapters_omits_chapter_segment() {
        // 章节数两边都是 0（无章节信息的旧记录）：只留「已下载完成 · <体积>」
        val entity = DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_DONE, sizeBytes = 2_048L)
        val m = modelOf(entity, null)

        assertEquals("已下载完成 · 2048B", m.statusLine)
    }

    @Test
    fun done_from_db_only_without_live_state() {
        // 进程重启后实时状态 Map 清空，只剩 DB 的 STATUS_DONE：仍然要显示为完成并可导出
        val entity = DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_DONE, sizeBytes = 1_024L)
        val m = modelOf(entity, null)

        assertEquals(1f, m.progress!!, 0.001f)
        assertEquals(PrimaryAction.OPEN, m.primary)
        assertTrue(m.canExport)
    }

    // ─────────────────────────── 暂停 / 失败 ───────────────────────────

    @Test
    fun paused_maps_resume_action() {
        // 下载器暂停时会把状态落成 PAUSED（error 写「已暂停」），实时状态里能读到
        val live = ComicDownloader.State(
            chaptersTotal = 8,
            chaptersDone = 3,
            donePages = 120,
            totalPages = 480,
            status = DownloadEntity.STATUS_PAUSED,
            preparing = false,
            error = "已暂停"
        )
        val m = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_PAUSED), live)

        assertEquals(0.25f, m.progress!!, 0.001f)
        assertEquals("已暂停", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
        assertFalse(m.canExport)
    }

    @Test
    fun paused_from_db_only_keeps_page_progress() {
        // 冷启动只剩 DB：进度用库里最后一次落库的页数
        val entity = DownloadEntity(
            comicId = "1",
            status = DownloadEntity.STATUS_PAUSED,
            totalPages = 200,
            donePages = 50
        )
        val m = modelOf(entity, null)

        assertEquals(0.25f, m.progress!!, 0.001f)
        assertEquals("已暂停", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
    }

    @Test
    fun failed_uses_error_message() {
        val live = ComicDownloader.State(
            donePages = 40,
            totalPages = 400,
            status = DownloadEntity.STATUS_FAILED,
            preparing = false,
            error = "第 12 页连续失败"
        )
        val m = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_FAILED), live)

        assertEquals(0.1f, m.progress!!, 0.001f)
        assertEquals("第 12 页连续失败", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
        assertFalse(m.canExport)
    }

    @Test
    fun failed_with_blank_error_falls_back_to_interrupted() {
        val entity = DownloadEntity(
            comicId = "1",
            status = DownloadEntity.STATUS_FAILED,
            totalPages = 100,
            donePages = 10,
            error = "   "
        )
        val m = modelOf(entity, null)

        assertEquals("下载中断", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
    }

    @Test
    fun stale_running_row_without_live_state_is_interrupted() {
        // 进程被杀：库里留着 STATUS_RUNNING，但已经没有 job 在跑。
        // 写「下载中断」比写「已暂停」更诚实（用户从没按过暂停）
        val entity = DownloadEntity(
            comicId = "1",
            status = DownloadEntity.STATUS_RUNNING,
            totalPages = 300,
            donePages = 60
        )
        val m = modelOf(entity, null)

        assertEquals("下载中断", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
        assertEquals(0.2f, m.progress!!, 0.001f)
    }

    // ─────────────────────────── 无数据 / 边界 ───────────────────────────

    @Test
    fun no_live_no_entity_is_idle() {
        val m = modelOf(null, null)

        assertEquals(0f, m.progress!!, 0.001f)
        assertEquals("未开始", m.statusLine)
        assertEquals(PrimaryAction.RESUME, m.primary)
        assertFalse(m.canExport)
    }

    @Test
    fun progress_is_clamped_when_done_pages_exceed_total() {
        // 续传/重试可能让 donePages 超过落库的 totalPages（例如换了章节解析口径）：
        // 夹到 1f，进度条绝不能溢出
        val entity = DownloadEntity(
            comicId = "1",
            status = DownloadEntity.STATUS_PAUSED,
            totalPages = 100,
            donePages = 140
        )
        val m = modelOf(entity, null)

        assertEquals(1f, m.progress!!, 0.001f)
    }

    @Test
    fun zero_total_pages_maps_to_zero_progress() {
        // 总页数为 0 不能除零，也不能给 null（那会被误判成「准备中」）
        val entity = DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_PAUSED, totalPages = 0, donePages = 7)
        val m = modelOf(entity, null)

        assertEquals(0f, m.progress!!, 0.001f)
        assertEquals(PrimaryAction.RESUME, m.primary)
    }

    @Test
    fun export_is_only_enabled_when_done() {
        // 一句话锁住不变式：未完成态不许出现导出按钮（导出半本目录没有意义）
        val running = modelOf(null, ComicDownloader.State(totalPages = 10, donePages = 5, preparing = false))
        val paused = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_PAUSED), null)
        val failed = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_FAILED), null)
        val done = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_DONE), null)

        assertFalse(running.canExport)
        assertFalse(paused.canExport)
        assertFalse(failed.canExport)
        assertTrue(done.canExport)
    }

    // ─────────────────────── 卡片紧凑行（网格单格只有约 164dp） ───────────────────────

    @Test
    fun compact_running_puts_speed_before_pages() {
        // 全量串「下载中 42% · 118/280 页 · 1.80 MB/s」约 189dp，单格 164dp 会被截掉末尾的网速；
        // 紧凑串把网速提到第二位，并且删掉不携带信息的「下载中」前缀
        val live = ComicDownloader.State(
            donePages = 118,
            totalPages = 280,
            speed = 1_887_436L,
            preparing = false
        )
        val m = modelOf(null, live)

        assertEquals("42% · 1.80 MB/s · 118/280 页", m.statusLineCompact)
        assertFalse(m.statusLineCompact.contains("下载中"))
        // 全量串仍是详情页口径，长按面板用它
        assertTrue(m.statusLine.startsWith("下载中 42%"))
    }

    @Test
    fun compact_running_without_total_pages_drops_page_segment() {
        // 总页数为 0（详情页回了空章节）：没有分母就不写「0/0 页」，别造出假进度
        val live = ComicDownloader.State(totalPages = 0, speed = 1_887_436L, preparing = false)
        val m = modelOf(null, live)

        assertEquals("0% · 1.80 MB/s", m.statusLineCompact)
    }

    @Test
    fun compact_preparing_keeps_chapter_text() {
        // 准备阶段本来就短，直接沿用同一句「准备中… x/y 章」
        val live = ComicDownloader.State(chaptersTotal = 8, preparedChapters = 3, preparing = true)
        val m = modelOf(null, live)

        assertEquals("准备中… 3/8 章", m.statusLineCompact)
        assertEquals(m.statusLine, m.statusLineCompact)
    }

    @Test
    fun compact_done_drops_size_segment() {
        // 体积挪到长按面板的全量串：一格塞不进「章数 + 体积」两段
        val entity = DownloadEntity(
            comicId = "1",
            chaptersTotal = 8,
            chaptersDone = 3,
            status = DownloadEntity.STATUS_DONE,
            sizeBytes = 12_400_000L
        )
        val m = modelOf(entity, null)

        assertEquals("已下载完成 · 3/8 章", m.statusLineCompact)
        assertEquals("已下载完成 · 3/8 章 · 12400000B", m.statusLine)
    }

    @Test
    fun compact_stopped_reuses_full_line() {
        // 暂停/失败文案本来就短（「已暂停」/错误原因），紧凑版与全量版必须逐字一致
        val pausedLive = ComicDownloader.State(
            donePages = 12,
            totalPages = 48,
            status = DownloadEntity.STATUS_PAUSED,
            preparing = false,
            error = "已暂停"
        )
        val paused = modelOf(DownloadEntity(comicId = "1", status = DownloadEntity.STATUS_PAUSED), pausedLive)
        val failed = modelOf(
            DownloadEntity(comicId = "2", status = DownloadEntity.STATUS_FAILED, error = "第 3 章取页失败"),
            null
        )

        assertEquals(paused.statusLine, paused.statusLineCompact)
        assertEquals("已暂停", paused.statusLineCompact)
        assertEquals(failed.statusLine, failed.statusLineCompact)
        assertEquals("第 3 章取页失败", failed.statusLineCompact)
    }
}