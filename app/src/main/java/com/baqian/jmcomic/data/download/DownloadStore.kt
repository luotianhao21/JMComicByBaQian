package com.baqian.jmcomic.data.download

import android.content.Context
import java.io.File

/**
 * 离线下载的磁盘布局（App 私有内部存储）：
 *
 * ```
 * filesDir/jm_downloads/<comicId>/<chapterId>/<page:05d>.<ext>
 * ```
 *
 * 三个设计取舍：
 *  1. **不落 DB 页级记录**——「文件在不在」是唯一事实来源。进程被杀、用户手动删文件、
 *     下载中途退出，扫盘都能还原真实进度；DB 里再存一套计数器只会两边打架。
 *  2. 页码补零到 5 位：导出到外置目录后，文件管理器里天然就是阅读顺序。
 *  3. 扩展名保留真实格式：还原过的图是 JPEG，未加密章节的原始字节可能是 webp/png，
 *     所以读取侧按候选扩展名依次探测（见 [pageFile]），写入侧按实际内容决定。
 *
 * 所有 id 都经过 [safeId] 收敛成纯数字，避免 `../` 之类的路径穿越把文件写到目录外。
 */
object DownloadStore {

    private const val ROOT = "jm_downloads"

    /** 读取侧的探测顺序：先认还原后的 jpg，再认原始格式 */
    private val EXTS = listOf("jpg", "jpeg", "webp", "png", "gif")

    fun root(ctx: Context): File = File(ctx.filesDir, ROOT)

    /**
     * id 收敛：只保留数字（本子号/章节号都是数字）。
     * `"1234.0"` → `"1234"`；空串或非数字（理论上不会出现）→ `"0"`，
     * 宁可让不同异常 id 撞到同一目录，也不允许拼出越界路径。
     */
    fun safeId(raw: String): String {
        val digits = raw.substringBefore('.').filter { it.isDigit() }
        return digits.ifEmpty { "0" }
    }

    fun comicDir(ctx: Context, comicId: String): File = File(root(ctx), safeId(comicId))

    fun chapterDir(ctx: Context, comicId: String, chapterId: String): File =
        File(comicDir(ctx, comicId), safeId(chapterId))

    fun pageName(page: Int): String = "%05d".format(page)

    /** 命中则返回已存在的页文件；没有返回 null（= 需要联网下载） */
    fun pageFile(ctx: Context, comicId: String, chapterId: String, page: Int): File? {
        if (page <= 0) return null
        val dir = chapterDir(ctx, comicId, chapterId)
        if (!dir.isDirectory) return null
        val base = pageName(page)
        for (ext in EXTS) {
            val f = File(dir, "$base.$ext")
            if (f.isFile && f.length() > 0) return f
        }
        return null
    }

    /** 写入目标（父目录按需创建） */
    fun targetFile(ctx: Context, comicId: String, chapterId: String, page: Int, ext: String): File {
        val dir = chapterDir(ctx, comicId, chapterId)
        if (!dir.exists()) dir.mkdirs()
        val e = ext.lowercase().takeIf { it in EXTS } ?: "jpg"
        return File(dir, "${pageName(page)}.$e")
    }

    fun sizeOf(ctx: Context, comicId: String): Long {
        val dir = comicDir(ctx, comicId)
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun pageCount(ctx: Context, comicId: String): Int {
        val dir = comicDir(ctx, comicId)
        if (!dir.isDirectory) return 0
        return dir.walkTopDown().count { it.isFile }
    }

    fun deleteComic(ctx: Context, comicId: String) {
        val dir = comicDir(ctx, comicId)
        if (dir.exists()) dir.deleteRecursively()
    }

    /** 已下载的章节目录名（导出时按章节分文件夹用） */
    fun chapterDirs(ctx: Context, comicId: String): List<File> =
        comicDir(ctx, comicId).listFiles()?.filter { it.isDirectory && it.listFiles()?.isNotEmpty() == true }
            ?.sortedBy { it.name } ?: emptyList()

    /** 从图片地址猜扩展名（只用于未还原的原始字节） */
    fun extFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val name = path.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext in EXTS) ext else "webp"
    }

    /** 从 `/media/photos/<chapter>/<page>.webp` 这类地址里取页码；取不到返回 0 */
    fun pageNumberFromUrl(url: String): Int {
        val name = url.substringBefore('?').substringAfterLast('/')
        return name.substringBefore('.').toIntOrNull() ?: 0
    }
}