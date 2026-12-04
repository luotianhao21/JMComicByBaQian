package com.baqian.jmcomic.data.download

import com.baqian.jmcomic.data.local.DownloadEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 离线下载的纯逻辑规则（不碰 Context / 文件系统，纯 JVM 可跑）。
 *
 * 这些规则踩过坑的代价很高：
 *  - [DownloadStore.safeId] 决定落盘路径，写错就是路径穿越或整本撞到同一目录；
 *  - 页码解析写错，会导致「明明下过却还在联网」「导出的文件顺序乱掉」；
 *  - 进度口径写错，会出现「按章算到 100% 又掉回 40%」这种观感事故。
 */
class DownloadStoreTest {

    @Test
    fun safeId_keeps_only_digits() {
        assertEquals("123456", DownloadStore.safeId("123456"))
        // 服务端有的实现把 id 给成 Double 字面量
        assertEquals("123456", DownloadStore.safeId("123456.0"))
        // 任何非数字（含路径穿越）都收敛成 0，绝不拼出 ../ 这种路径
        assertEquals("0", DownloadStore.safeId("../etc/passwd"))
        assertEquals("0", DownloadStore.safeId(""))
        assertEquals("1454718", DownloadStore.safeId("1454718"))
    }

    @Test
    fun pageName_is_zero_padded_to_five() {
        assertEquals("00001", DownloadStore.pageName(1))
        assertEquals("00042", DownloadStore.pageName(42))
        // 超过 5 位不再截断（官方也有 100000+ 页的合订本）
        assertEquals("123456", DownloadStore.pageName(123456))
    }

    @Test
    fun pageNumberFromUrl_reads_official_photo_path() {
        assertEquals(1, DownloadStore.pageNumberFromUrl("https://cdn.example.com/media/photos/1454718/00001.webp"))
        assertEquals(37, DownloadStore.pageNumberFromUrl("https://cdn.example.com/media/photos/1454718/37.webp?x=1"))
        // 代理形态（/jm/img/media/photos/…）同样取得到
        assertEquals(12, DownloadStore.pageNumberFromUrl("https://srv/jm/img/media/photos/998/00012.jpg"))
        // 取不到就是 0，调用方会回落到「列表下标 + 1」
        assertEquals(0, DownloadStore.pageNumberFromUrl("https://cdn.example.com/whatever"))
    }

    @Test
    fun extFromUrl_keeps_known_formats_and_defaults_to_webp() {
        assertEquals("webp", DownloadStore.extFromUrl("https://h/media/photos/1/00001.webp"))
        assertEquals("jpg", DownloadStore.extFromUrl("https://h/media/photos/1/00001.JPG?v=2"))
        assertEquals("png", DownloadStore.extFromUrl("https://h/media/photos/1/00001.png"))
        // 未知/无扩展名：官方内容图默认 webp，猜错也只影响导出后的文件名
        assertEquals("webp", DownloadStore.extFromUrl("https://h/media/photos/1/00001"))
    }

    // ─────────── 进度口径：按页，不按章 ───────────

    @Test
    fun progress_is_page_based() {
        val s = ComicDownloader.State(
            chaptersTotal = 3, chaptersDone = 1,
            donePages = 50, totalPages = 200,
            preparing = false
        )
        // 1/3 章 = 33%，但页只有 50/200 = 25% —— 进度必须报 25%
        assertEquals(0.25f, s.progress, 0.0001f)
    }

    @Test
    fun progress_is_zero_while_preparing() {
        // 准备阶段还没拿到总页数：显示 0，UI 用 preparing 区分「准备中」而不是「卡住」
        val s = ComicDownloader.State(chaptersTotal = 12, preparedChapters = 5, preparing = true)
        assertEquals(0f, s.progress, 0.0001f)
        assertEquals(true, s.preparing)
    }

    @Test
    fun progress_is_full_only_when_done() {
        val mid = ComicDownloader.State(donePages = 499, totalPages = 500, preparing = false)
        assertEquals(0.998f, mid.progress, 0.001f)
        val done = ComicDownloader.State(
            status = DownloadEntity.STATUS_DONE,
            donePages = 500, totalPages = 500, preparing = false
        )
        assertEquals(1f, done.progress, 0.0001f)
    }

    @Test
    fun progress_never_exceeds_one() {
        // 续传时磁盘上可能已有超过「本次统计的总页数」的文件（例如服务端删了几页）
        val s = ComicDownloader.State(donePages = 520, totalPages = 500, preparing = false)
        assertEquals(1f, s.progress, 0.0001f)
    }

    // ─────────── 网速格式化 ───────────

    @Test
    fun formatSpeed_switches_units() {
        assertEquals("—", ComicDownloader.formatSpeed(0))
        assertEquals("—", ComicDownloader.formatSpeed(-1))
        assertEquals("512 B/s", ComicDownloader.formatSpeed(512))
        assertEquals("2 KB/s", ComicDownloader.formatSpeed(2048))
        assertEquals("1.50 MB/s", ComicDownloader.formatSpeed(1572864))
    }

    // ─────────── 并发自适应规则 ───────────

    @Test
    fun concurrency_grows_while_throughput_keeps_up() {
        // 吞吐追平最好值 → 继续加
        assertEquals(6, ComicDownloader.nextConcurrency(5, 0, 1000.0, 1000.0))
        // 还没测到吞吐（首批）→ 也加，别一上来就保守
        assertEquals(7, ComicDownloader.nextConcurrency(6, 0, 0.0, 0.0))
    }

    @Test
    fun concurrency_backs_off_when_throughput_drops() {
        // 只有最好值的一半 → 退一步，避免把带宽/线路打爆
        assertEquals(5, ComicDownloader.nextConcurrency(6, 0, 500.0, 1000.0))
    }

    @Test
    fun concurrency_drops_hard_on_failure_and_is_clamped() {
        assertEquals(4, ComicDownloader.nextConcurrency(6, 1, 1000.0, 1000.0))
        // 下限：再失败也不低于 MIN_NET_CONCURRENCY（现在是 4）
        assertEquals(4, ComicDownloader.nextConcurrency(4, 3, 0.0, 0.0))
    }

    @Test
    fun concurrency_is_capped_at_sixteen() {
        assertEquals(16, ComicDownloader.nextConcurrency(16, 0, 9999.0, 1000.0))
        // 15 还能再 +1 到 16，不会越界
        assertEquals(16, ComicDownloader.nextConcurrency(15, 0, 2000.0, 1000.0))
    }

    // ─────────── 预连接选点 ───────────

    @Test
    fun prewarm_prefers_distinct_hosts_then_refills() {
        val urls = listOf(
            "https://a.example.com/media/photos/1/00001.webp",
            "https://a.example.com/media/photos/1/00002.webp",
            "https://b.example.com/media/photos/1/00003.webp",
            "https://c.example.com/media/photos/1/00004.webp"
        )
        // 先各主机一条，再看还剩几个名额
        assertEquals(
            listOf(urls[0], urls[2], urls[3]),
            ComicDownloader.Prewarm.pick(urls, emptySet(), 3)
        )
        // 名额比主机数多：允许同主机再补（HTTP/1.1 并发需要多条连接）
        assertEquals(
            listOf(urls[0], urls[2], urls[3], urls[1]),
            ComicDownloader.Prewarm.pick(urls, emptySet(), 4)
        )
    }

    @Test
    fun prewarm_skips_already_warmed_and_bad_urls() {
        val a = "https://a.example.com/1.webp"
        val b = "https://b.example.com/2.webp"
        assertEquals(listOf(b), ComicDownloader.Prewarm.pick(listOf(a, b), setOf(a), 5))
        // 非法地址直接跳过，不能把空主机塞进连接池
        assertEquals(emptyList<String>(), ComicDownloader.Prewarm.pick(listOf("not a url"), emptySet(), 5))
        // limit <= 0 不做任何事
        assertEquals(emptyList<String>(), ComicDownloader.Prewarm.pick(listOf(a), emptySet(), 0))
    }
}