package com.baqian.jmcomic.ui.profile

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.downloadStatusText
import com.baqian.jmcomic.ui.components.rememberExportAction
import kotlinx.coroutines.launch

/**
 * 我的 → 我的下载。
 *
 * 一行 = 一本已下载（或下到一半）的本子，提供三件事：
 *  1. 进度/体积一览（下载中的实时值来自 [ComicDownloader.states]，不是 DB 快照）；
 *  2. 「导出」——按本子号落到 `Download/JMComic/<本子号>/<章节号>/`；
 *  3. 「继续 / 暂停 / 删除」——续传靠磁盘上已存在的页文件，不需要额外记录。
 *
 * 点整行进详情页（可继续阅读），这也是最常用的动作。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<DownloadEntity>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var toDelete by remember { mutableStateOf<DownloadEntity?>(null) }
    val liveStates by ComicDownloader.states.collectAsState()
    val exportAction = rememberExportAction()

    suspend fun reload() {
        items = runCatching { repo.db.downloadDao().getAll() }.getOrDefault(emptyList())
    }

    LaunchedEffect(Unit) {
        reload()
        loading = false
    }

    // 下载状态一变就重排列表（完成/失败/暂停都要反映到按钮上）；
    // 下载进行中再按 1s 节拍刷新，否则字节数会一直停在开始下载那一刻。
    LaunchedEffect(liveStates) {
        if (!loading) reload()
        while (liveStates.values.any { it.running }) {
            kotlinx.coroutines.delay(1000)
            reload()
        }
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                title = { Text(if (items.isEmpty()) "我的下载" else "我的下载 (${items.size})") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        when {
            loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            items.isEmpty() -> Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.CloudDownload, null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("还没有下载任何本子", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "在详情页点「下载」即可离线保存，读图更快、断网也能看",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(items, key = { it.comicId }) { entity ->
                    DownloadRow(
                        entity = entity,
                        live = liveStates[entity.comicId],
                        onOpen = { onComicClick(entity.comicId) },
                        onExport = { exportAction(entity.comicId, entity.name) },
                        onToggle = {
                            if (ComicDownloader.isRunning(entity.comicId)) {
                                ComicDownloader.cancel(entity.comicId)
                                Toast.makeText(context, "已暂停，可随时继续", Toast.LENGTH_SHORT).show()
                            } else {
                                ComicDownloader.start(context, repo, entity.comicId, entity.name, entity.cover)
                                Toast.makeText(context, "继续下载…", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDelete = { toDelete = entity }
                    )
                }
            }
        }
    }

    val target = toDelete
    if (target != null) {
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("删除下载") },
            text = { Text("将删除「${target.name.ifBlank { target.comicId }}」的全部离线图片，收藏与阅读记录不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    toDelete = null
                    scope.launch {
                        ComicDownloader.remove(context, repo, target.comicId)
                        reload()
                        Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun DownloadRow(
    entity: DownloadEntity,
    live: ComicDownloader.State?,
    onOpen: () -> Unit,
    onExport: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit
) {
    val running = live?.running == true || ComicDownloader.isRunning(entity.comicId)
    val done = !running && (live?.done == true || entity.status == DownloadEntity.STATUS_DONE)
    val chaptersDone = live?.chaptersDone ?: entity.chaptersDone
    val chaptersTotal = live?.chaptersTotal?.takeIf { it > 0 } ?: entity.chaptersTotal
    val donePages = live?.donePages ?: entity.donePages
    val totalPages = live?.totalPages?.takeIf { it > 0 } ?: entity.totalPages
    // 进度以页为准（与详情页一致）：总页数在准备阶段就已确定，全程单调
    val progress = when {
        done -> 1f
        totalPages > 0 -> (donePages.toFloat() / totalPages).coerceIn(0f, 1f)
        else -> 0f
    }
    // 下载中的状态行带网速；其余状态用与详情页一致的摘要
    val statusLine = if (running && live != null) downloadStatusText(live) else when {
        done -> "已下载完成"
        live?.failed == true -> live.error.ifBlank { "下载中断" }
        entity.status == DownloadEntity.STATUS_PAUSED -> "已暂停"
        chaptersTotal > 0 -> "已下 ${chaptersDone}/${chaptersTotal} 章，点「继续」补齐"
        else -> entity.error.ifBlank { "未完成" }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AsyncImage(
                    model = coverOf(entity.comicId, entity.cover),
                    contentDescription = null,
                    modifier = Modifier.size(width = 56.dp, height = 76.dp).clip(RoundedCornerShape(6.dp)),
                    contentScale = ContentScale.Crop
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entity.name.ifBlank { entity.comicId },
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "ID: ${entity.comicId}",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        buildString {
                            append("${chaptersDone}/${chaptersTotal} 章")
                            if (totalPages > 0) append(" · ${donePages}/${totalPages} 页") else if (donePages > 0) append(" · ${donePages} 页")
                            if (entity.sizeBytes > 0) {
                                append(" · ")
                                append(com.baqian.jmcomic.data.local.CacheManager.formatSize(entity.sizeBytes))
                            }
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.DeleteOutline, "删除下载", tint = MaterialTheme.colorScheme.error)
                }
            }

            Spacer(Modifier.height(6.dp))
            // 准备阶段（还在拉章节元数据）没有可用的分母：走不确定进度条，别显示成「0% 卡住」
            if (running && live?.preparing == true) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                )
            } else {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                )
            }
            Spacer(Modifier.height(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = statusLine,
                    fontSize = 12.sp,
                    color = if (running) MaterialTheme.colorScheme.primary
                    else if (done) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = onOpen) { Text("打开", fontSize = 13.sp) }
                if (done) {
                    TextButton(onClick = onExport) {
                        Icon(Icons.Filled.SaveAlt, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导出", fontSize = 13.sp)
                    }
                } else {
                    TextButton(onClick = onToggle) {
                        Icon(
                            if (running) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            null, modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (running) "暂停" else "继续", fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

/** 封面重建：一律按当前图片线路拼，避免换线路后旧域名失效导致缩略图空白 */
private fun coverOf(comicId: String, stored: String): String {
    val host = JMComicApp.instance.api.getImgHost().orEmpty().trimEnd('/')
    if (host.isEmpty() || comicId.isEmpty()) return stored
    val v = stored.substringAfter("?v=", "")
    val base = "$host/media/albums/$comicId" + "_3x4.jpg"
    return if (v.isNotEmpty()) "$base?v=$v" else base
}