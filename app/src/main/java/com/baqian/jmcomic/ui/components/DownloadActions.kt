package com.baqian.jmcomic.ui.components

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.download.DownloadExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「导出到本机」的统一入口（详情页与我的下载页共用）：**拉起系统文件管理器的目录选择器**，
 * 用户选哪里就存哪里，不需要任何存储权限。
 *
 * 流程：点击 → 选择目录（用上次选过的目录作为起点）→ 拿 tree Uri → 复制文件 → Toast 报告张数。
 * 选择器被取消（uri == null）时保持静默，不打扰用户。
 *
 * 返回的 lambda 每次重组重新创建是有意的：它捕获的 launcher 会随 Activity 重建变化，
 * 用 remember 缓存反而会拿到旧 launcher。
 */
@Composable
fun rememberExportAction(): (comicId: String, comicName: String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pending = remember { mutableStateOf<Pair<String, String>?>(null) }

    fun runExport(treeUri: android.net.Uri, comicId: String, comicName: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DownloadExporter.exportTo(context, treeUri, comicId, comicName) }
                    .getOrElse { DownloadExporter.Result(false, it.message ?: "导出失败") }
            }
            Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
        }
    }

    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val p = pending.value
        pending.value = null
        if (uri != null && p != null) {
            DownloadExporter.rememberTree(context, uri)
            runExport(uri, p.first, p.second)
        }
    }

    return { comicId, comicName ->
        pending.value = comicId to comicName
        treeLauncher.launch(DownloadExporter.lastTree(context))
    }
}

/**
 * 下载进度的一行摘要："下载中 42% · 118/280 页 · 1.8 MB/s"。
 * 详情页与我的下载共用，保证两处文案一致。
 */
fun downloadStatusText(state: ComicDownloader.State?): String {
    val s = state ?: return ""
    return when {
        s.preparing -> "准备中… ${s.preparedChapters}/${s.chaptersTotal} 章"
        s.done -> "已下载完成"
        !s.running -> if (s.failed) (s.error.ifBlank { "下载中断" }) else "已暂停"
        else -> buildString {
            append("下载中 ")
            append((s.progress * 100).toInt())
            append("% · ")
            append(s.donePages)
            append("/")
            append(s.totalPages)
            append(" 页 · ")
            append(ComicDownloader.formatSpeed(s.speed))
        }
    }
}