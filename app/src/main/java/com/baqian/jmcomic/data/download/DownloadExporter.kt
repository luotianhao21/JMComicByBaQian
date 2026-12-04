package com.baqian.jmcomic.data.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * 把「已下载」的图导出到**用户自己选的目录**（系统文件管理器的目录选择器，SAF）。
 *
 * 为什么不再直写 `Download/JMComic/...`：
 *  - 用户要求自己决定存哪里（U 盘、网盘目录、别的相册目录都行）；
 *  - MediaStore 只能落到固定的公共下载目录，且有 29/28 两套分支与权限差异；
 *  - SAF 在 26–34 上行为一致，不需要任何存储权限。
 *
 * 目录结构：`<用户选的目录>/<本子号>/<章节号>/00001.jpg` —— 按本子号归档是既定约定。
 * 导出是**复制**：App 内部那份仍保留，阅读页继续走本地加速。
 */
object DownloadExporter {

    private const val TAG = "DownloadExporter"
    private const val PREFS = "jm_download"
    private const val KEY_LAST_TREE = "last_tree_uri"

    data class Result(val ok: Boolean, val message: String, val savedFiles: Int = 0)

    /** 记住上次选的目录，下次选择器直接定位过去 */
    fun rememberTree(ctx: Context, uri: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_TREE, uri.toString()).apply()
        }
    }

    fun lastTree(ctx: Context): Uri? = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_TREE, null)?.let(Uri::parse)
    }.getOrNull()

    /**
     * 导出到 [treeUri]（用户选择器返回的目录）。
     *
     * 同名文件先删再建：SAF 的 `createFile` 遇到重名会自动改名成 `00001 (1).jpg`，
     * 重复导出几次就会堆一堆副本。
     */
    fun exportTo(ctx: Context, treeUri: Uri, comicId: String, comicName: String): Result {
        val id = DownloadStore.safeId(comicId)
        val chapters = DownloadStore.chapterDirs(ctx, id)
        if (chapters.isEmpty()) return Result(false, "这本还没有下载内容")

        val root = DocumentFile.fromTreeUri(ctx, treeUri)
            ?: return Result(false, "无法访问所选目录")
        if (!root.canWrite()) return Result(false, "所选目录不可写，请换一个目录")

        val comicDir = root.findFile(id)?.takeIf { it.isDirectory }
            ?: root.createDirectory(id)
            ?: return Result(false, "无法在所选目录里创建「$id」")

        var saved = 0
        var failed = 0
        for (chapter in chapters) {
            val dir = comicDir.findFile(chapter.name)?.takeIf { it.isDirectory }
                ?: comicDir.createDirectory(chapter.name)
                ?: continue
            val files = chapter.listFiles()?.filter { it.isFile && it.length() > 0 } ?: continue
            for (f in files) {
                val ok = runCatching { copyInto(ctx, dir, f) }.getOrElse {
                    Log.w(TAG, "导出失败 ${chapter.name}/${f.name}: ${it.message}")
                    false
                }
                if (ok) saved++ else failed++
            }
        }

        val title = comicName.ifBlank { id }
        return when {
            saved > 0 && failed == 0 -> Result(true, "《$title》已导出 $saved 张到所选目录/$id", saved)
            saved > 0 -> Result(true, "《$title》导出 $saved 张，$failed 张失败（可能空间不足）", saved)
            else -> Result(false, "导出失败，请检查所选目录的写入权限与空间")
        }
    }

    private fun copyInto(ctx: Context, dir: DocumentFile, src: File): Boolean {
        // 先删同名旧文件，避免 SAF 自动改名堆副本
        dir.findFile(src.name)?.delete()
        val doc = dir.createFile(mimeOf(src.name), src.name) ?: return false
        ctx.contentResolver.openOutputStream(doc.uri)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        } ?: return false
        return true
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "image/jpeg"
    }
}