package com.baqian.jmcomic.data.local

import android.content.Context
import java.io.File

/**
 * 图片缓存管理。三类缓存分目录存放，便于按优先级清理：
 * - [DIR_READER]   阅读器内容缓存图片（最大、可再生，最先删）
 * - [DIR_COVER]    常规封面图片
 * - [DIR_FAVORITE] 收藏中的收藏图片（用户最在意，最后删）
 *
 * 清理策略：仅当上限>0（非无限）且总缓存超限时才工作；按"最旧优先"删除，
 * 最近访问的（正在阅读/即将看到的）内容天然是最新的，因此受到保护。
 * 阅读器活跃期间（[readerActive]）完全不清理，确保不打断当前阅读。
 *
 * 说明：Coil 的 DiskCache 基于 DiskLruCache，这里只删除数据文件、保留 journal，
 * 缺失的条目 Coil 下次访问会自愈为 miss 并重新下载，不会损坏缓存。
 */
object CacheManager {
    const val DIR_READER = "cache_reader"
    const val DIR_COVER = "cache_cover"
    const val DIR_FAVORITE = "cache_favorite"

    /** 阅读器是否处于活跃状态（活跃时禁止清理） */
    @Volatile
    var readerActive = false

    /** 清理优先级：阅读器内容 → 常规封面 → 收藏图片 */
    private val PRIORITY = listOf(DIR_READER, DIR_COVER, DIR_FAVORITE)

    private fun dir(ctx: Context, name: String): File = ctx.cacheDir.resolve(name)

    /** 目录下所有数据文件（排除 Coil 的 journal 元数据） */
    private fun dataFiles(dir: File): Sequence<File> =
        if (!dir.exists()) emptySequence()
        else dir.walkTopDown().filter { it.isFile && !it.name.startsWith("journal") }

    fun dirSize(ctx: Context, name: String): Long =
        dataFiles(dir(ctx, name)).sumOf { it.length() }

    fun totalSize(ctx: Context): Long = PRIORITY.sumOf { dirSize(ctx, it) }

    /** 返回 Triple(阅读器, 封面, 收藏) 各自字节数 */
    fun categorySizes(ctx: Context): Triple<Long, Long, Long> =
        Triple(dirSize(ctx, DIR_READER), dirSize(ctx, DIR_COVER), dirSize(ctx, DIR_FAVORITE))

    /** 清空全部缓存（保留 journal，Coil 自愈） */
    fun clearAll(ctx: Context) {
        PRIORITY.forEach { name -> dataFiles(dir(ctx, name)).forEach { it.delete() } }
    }

    /**
     * 超限清理。limitBytes<=0（无限）、阅读器活跃、或未超限时直接返回（省 CPU）。
     * 否则按优先级、同类最旧优先删除，直到总大小 <= limitBytes。
     */
    fun evictIfNeeded(ctx: Context, limitBytes: Long) {
        if (limitBytes <= 0 || readerActive) return
        var total = totalSize(ctx)
        if (total <= limitBytes) return
        for (name in PRIORITY) {
            if (total <= limitBytes) break
            val files = dataFiles(dir(ctx, name)).sortedBy { it.lastModified() }
            for (f in files) {
                if (total <= limitBytes) break
                val sz = f.length()
                if (f.delete()) total -= sz
            }
        }
    }

    /** 格式化为可读字符串 */
    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "%.2f MB".format(bytes / (1024.0 * 1024))
        bytes >= 1024L -> "%.2f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
