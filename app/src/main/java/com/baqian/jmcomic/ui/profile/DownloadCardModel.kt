package com.baqian.jmcomic.ui.profile

import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.ui.components.downloadStatusText

/**
 * 卡片右下角那一颗主动作按钮的语义。
 *
 * 只表达「点下去会发生什么」，不表达图标/文案/颜色——那些属于 UI 层，
 * 于是这个枚举可以在 JVM 单测里被完整覆盖，不需要 Compose。
 */
enum class PrimaryAction { OPEN, RESUME, PAUSE }

/**
 * 「我的下载」单张卡片的全部可显示状态。
 *
 * @param progress 0..1；**null = 不确定**（准备阶段总页数还没拿到，进度条要走 indeterminate）
 * @param statusLine 全量文案（长按面板用这一份，宽度够，信息全）
 * @param statusLineCompact 网格卡片用的紧凑文案（见 [compactLine] 的取舍说明）
 * @param primary 主动作按钮：打开详情 / 继续下载 / 暂停下载
 * @param canExport 是否显示「导出到本机」（只有下载完成才有意义）
 */
data class DownloadCardModel(
    val progress: Float?,
    val statusLine: String,
    val statusLineCompact: String,
    val primary: PrimaryAction,
    val canExport: Boolean
)

/**
 * 把「DB 快照 + 下载器实时状态」折叠成一张卡片的显示状态。
 *
 * 为什么要有这层纯函数：下载页的四种态（运行中 / 完成 / 暂停 / 失败）在两处出现过
 * （详情页按钮、下载页卡片），历史上就因为两处各写一遍而出现了「一边写暂停、一边写继续」的
 * 不一致。这里把口径收在一处，UI 只负责渲染。
 *
 * 数据优先级：**实时状态优先于 DB 快照**。DB 是 350ms 节流落库的近似值，实时状态才是真相；
 * 但实时状态只存在于本进程内存里（进程被杀后 Map 清空），所以每个字段都允许回落 DB。
 *
 * 为什么文案要出两份：两列网格在 360dp 屏上单格可用宽度只有约 164dp，
 * 而全量的「下载中 42% · 118/280 页 · 1.8 MB/s」约 189dp，末尾的网速必然被省略号吃掉——
 * 那正是用户最想看的实时信息。所以卡片用重排过的紧凑串（把网速提前、删掉「下载中」前缀），
 * 长按面板仍用全量串。两份都由本函数产出，口径同源，不会各写一套。
 *
 * @param formatSize 体积格式化。注入而不是直接调 [com.baqian.jmcomic.data.local.CacheManager]：
 *   UI 传 `CacheManager::formatSize`（KB/MB/GB），单测传 `{ "${it}B" }`，
 *   这样这个文件本身不碰任何 Android API，JVM 单测能直接跑。
 */
fun downloadCardModel(
    entity: DownloadEntity?,
    live: ComicDownloader.State?,
    formatSize: (Long) -> String = { "$it B" }
): DownloadCardModel {
    // 0) 既没有库记录也没有实时状态：卡片是「存在但没开始过」的占位（例如刚发起就失败前的一瞬）
    if (entity == null && live == null) {
        return DownloadCardModel(
            progress = 0f,
            statusLine = "未开始",
            statusLineCompact = "未开始",
            primary = PrimaryAction.RESUME,
            canExport = false
        )
    }

    val running = live?.running == true

    // 1) 运行中：准备阶段没有分母，返回 null 让 UI 走不确定进度条（别显示成「0% 卡住」）
    if (running) {
        val s = live!!
        val progress = when {
            s.preparing -> null
            s.totalPages > 0 -> (s.donePages.toFloat() / s.totalPages).coerceIn(0f, 1f)
            else -> 0f
        }
        return DownloadCardModel(
            progress = progress,
            // 全量文案与详情页共用同一函数（含百分比、页数、网速），两边不许各写一套
            statusLine = downloadStatusText(s),
            statusLineCompact = compactLine(entity, s),
            primary = PrimaryAction.PAUSE,
            canExport = false
        )
    }

    // 2) 完成：实时状态说完成，或进程重启后只剩 DB 的 STATUS_DONE
    val done = live?.done == true || entity?.status == DownloadEntity.STATUS_DONE
    if (done) {
        return DownloadCardModel(
            progress = 1f,
            statusLine = doneStatusLine(entity, live, formatSize),
            // 卡片上体积改由长按面板承担：一格里塞不进「章数 + 体积」两段
            statusLineCompact = compactLine(entity, live),
            primary = PrimaryAction.OPEN,
            canExport = true
        )
    }

    // 3) 暂停 / 失败 / 进程重启后残留的 RUNNING —— 一律「可继续」
    val donePages = live?.donePages ?: entity?.donePages ?: 0
    val totalPages = live?.totalPages?.takeIf { it > 0 } ?: entity?.totalPages ?: 0
    val progress = if (totalPages > 0) {
        (donePages.toFloat() / totalPages).coerceIn(0f, 1f)
    } else {
        0f
    }
    val stopped = stoppedStatusLine(entity, live)
    return DownloadCardModel(
        progress = progress,
        statusLine = stopped,
        // 暂停/失败文案本来就短（「已暂停」/错误原因），紧凑版直接用同一份
        statusLineCompact = stopped,
        primary = PrimaryAction.RESUME,
        canExport = false
    )
}

/**
 * 网格卡片的紧凑文案（单格 ~164dp 可容纳约 145dp 的量级）。
 *
 * 取舍顺序：**先保「实时在动」的证据**（百分比 + 网速），再保页数进度，最后才轮到完整的
 * 「下载中」前缀——前缀不携带信息，删掉它正好把网速留在可见区内。
 *
 * 体积**不进**紧凑串：2 列卡片放不下第三段。完成态的体积仍在 [DownloadCardModel.statusLine]
 * 里（长按面板展示），所以这里不收 `formatSize`——曾收过但未使用，是个会被编译器点名的死参数。
 */
private fun compactLine(
    entity: DownloadEntity?,
    live: ComicDownloader.State?
): String {
    if (live == null) {
        // 只剩 DB 快照：没有实时百分比/网速可展示，直接给结论（完成 / 已暂停 / 中断原因）
        val done = entity?.status == DownloadEntity.STATUS_DONE
        return if (done) doneCompactLine(entity) else stoppedStatusLine(entity, null)
    }
    if (live.running) {
        // 准备阶段的分母还没定：保留「准备中… x/y 章」，这一段本来就够短
        if (live.preparing) return downloadStatusText(live)
        val percent = "${(live.progress * 100).toInt()}%"
        val speed = ComicDownloader.formatSpeed(live.speed)
        return if (live.totalPages > 0) {
            // 「42% · 1.80 MB/s · 118/280 页」
            "$percent · $speed · ${live.donePages}/${live.totalPages} 页"
        } else {
            // 总页数为 0（详情页回了空章节）：没有分母就不写页数，别显示「118/0 页」
            "$percent · $speed"
        }
    }
    if (live.done || entity?.status == DownloadEntity.STATUS_DONE) return doneCompactLine(entity, live)
    return stoppedStatusLine(entity, live)
}

/**
 * 完成态文案：「已下载完成 · 3/8 章 · 12.4 MB」。
 *
 * 两段都是**有就显示、没有就省**：
 * - 章数：实时状态优先；两边都是 0（例如只有单本无章节信息的记录）就不写，避免「0/0 章」这种噪声；
 * - 体积：以磁盘实际大小为准，0 表示还没回填（刚下完的一瞬），此时省略而不是写「0 B」。
 */
private fun doneStatusLine(
    entity: DownloadEntity?,
    live: ComicDownloader.State?,
    formatSize: (Long) -> String
): String {
    val chapters = chaptersSegment(entity, live)
    val size = entity?.sizeBytes ?: 0L
    return buildString {
        append("已下载完成")
        if (chapters != null) append(" · ").append(chapters)
        if (size > 0L) append(" · ").append(formatSize(size))
    }
}

/** 完成态的卡片版：只留章数，体积交给长按面板（一格里两段塞不下） */
private fun doneCompactLine(
    entity: DownloadEntity?,
    live: ComicDownloader.State? = null
): String {
    val chapters = chaptersSegment(entity, live) ?: return "已下载完成"
    return "已下载完成 · $chapters"
}

/** 章数片段「3/8 章」；两边都拿不到正数总量时返回 null（不写「0/0 章」） */
private fun chaptersSegment(entity: DownloadEntity?, live: ComicDownloader.State?): String? {
    val total = live?.chaptersTotal?.takeIf { it > 0 } ?: entity?.chaptersTotal ?: 0
    if (total <= 0) return null
    val finished = (live?.chaptersDone ?: entity?.chaptersDone ?: 0).coerceIn(0, total)
    return "$finished/$total 章"
}

/**
 * 暂停 / 失败态文案。
 *
 * 拿不到实时状态时按 DB 的终态判断；DB 里还留着 STATUS_RUNNING 说明进程是被杀掉的
 * （下载器只会给「准备中/完成/暂停/失败」落库），这种记录写「下载中断」比写「已暂停」更诚实。
 */
private fun stoppedStatusLine(entity: DownloadEntity?, live: ComicDownloader.State?): String {
    // 实时状态里已经有结论（PAUSED / FAILED 及其 error），直接用同一口径的文案
    if (live != null) return downloadStatusText(live)
    return when (entity?.status) {
        DownloadEntity.STATUS_PAUSED -> "已暂停"
        else -> entity?.error?.ifBlank { "下载中断" } ?: "下载中断"
    }
}