package com.baqian.jmcomic.ui.detail

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import android.widget.Toast
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.local.FavoriteFolderEntity
import com.baqian.jmcomic.data.model.ComicDetail
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ComicDetailScreen(
    comicId: String,
    repo: DataRepository,
    onRead: (String, String) -> Unit,
    onBack: () -> Unit,
    onComicClick: (String) -> Unit = {},
    onTagClick: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 长按复制本子号用；Compose 的剪贴板 API 不需要额外权限
    val clipboard = LocalClipboardManager.current
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<ComicDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var descExpanded by remember { mutableStateOf(false) }
    var showFolderDialog by remember { mutableStateOf(false) }
    var isFavorite by remember { mutableStateOf(false) }
    // 离线下载：DB 里的聚合记录（按钮状态） + 进程内实时进度（转圈）
    var dlEntity by remember { mutableStateOf<DownloadEntity?>(null) }
    var showDownloadMenu by remember { mutableStateOf(false) }
    val liveDownloads by ComicDownloader.states.collectAsState()
    val dlState = liveDownloads[comicId]
    val exportAction = rememberExportAction()

    fun load() {
        scope.launch {
            loading = true; error = null
            try {
                detail = repo.getComicDetail(comicId)
                // 记录观看历史
                detail?.let { repo.addWatchHistory(it.info) }
                // 检查收藏状态
                isFavorite = repo.db.comicDao().getById(comicId)?.isFavorite == true
                // 读取离线下载记录（决定下载按钮显示哪个图标）
                dlEntity = runCatching { repo.db.downloadDao().get(comicId) }.getOrNull()
                error = if (detail == null) "加载失败" else null
            } catch (e: Exception) { error = e.message ?: "加载失败" }
            loading = false
        }
    }

    LaunchedEffect(comicId) { load() }

    // 下载状态一变（开始/暂停/完成/失败）就重读记录，按钮图标与进度圈随之更新
    LaunchedEffect(dlState) {
        dlEntity = runCatching { repo.db.downloadDao().get(comicId) }.getOrNull()
    }

    if (showFolderDialog && detail != null) {
        FavoriteFolderDialog(
            repo = repo,
            comic = detail!!.info,
            onDismiss = { showFolderDialog = false },
            onSuccess = { folderName ->
                isFavorite = true
                Toast.makeText(context, "已收藏至「$folderName」", Toast.LENGTH_SHORT).show()
            }
        )
    }

    // 已下载时的管理弹窗：导出到本机 / 删除离线文件
    if (showDownloadMenu && detail != null) {
        val entity = dlEntity
        AlertDialog(
            onDismissRequest = { showDownloadMenu = false },
            title = { Text("本子已下载") },
            text = {
                Column {
                    Text(
                        if (entity != null) "共 ${entity.chaptersDone}/${entity.chaptersTotal} 章 · " +
                            "${entity.donePages}/${entity.totalPages} 页 · " +
                            com.baqian.jmcomic.data.local.CacheManager.formatSize(entity.sizeBytes)
                        else "离线图片已就绪",
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "导出时可自己选择保存位置，目录结构为 <所选目录>/$comicId/<章节号>/",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showDownloadMenu = false
                    exportAction(comicId, detail!!.info.name)
                }) { Text("导出到本机") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showDownloadMenu = false
                        scope.launch {
                            ComicDownloader.remove(context, repo, comicId)
                            dlEntity = null
                            Toast.makeText(context, "已删除离线文件", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { showDownloadMenu = false }) { Text("关闭") }
                }
            }
        )
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    // 滚动位置必须提到 when 之外：否则进入/离开骨架分支时会重建滚动状态，
    // 且下面要在组合阶段“读一次”它（见 showBackToTop）。
    val scrollState = rememberScrollState()
    // 审计 P1-14：直接读 scrollState.value 会在滚动时逐帧重组整个详情页（含全部章节 Card
    // 与相关推荐网格）。derivedStateOf 只在“>8dp”这个布尔结果变化时才让读取方重组，
    // 滚动过程中滚动本身由 ScrollState 内部处理，不再触发页面重组。
    val showBackToTop by remember { derivedStateOf { scrollState.value > 8 } }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text(detail?.info?.name ?: "详情", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        when {
            // 加载中：骨架屏（封面/标题/标签/章节），不留空白页
            // 骨架阶段整页只有一组扫光动画（审计 P2-8）
            loading -> SkeletonShimmer { SkeletonDetail(modifier = Modifier.fillMaxSize().padding(padding)) }
            // 失败：内联错误 + 重试主按钮 + 返回次按钮（不再只有"返回"）
            error != null -> Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    Icons.Filled.CloudOff,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = error!!,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(onClick = { load() }, modifier = Modifier.height(44.dp).widthIn(min = 140.dp)) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("重试")
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = onBack) { Text("返回", fontSize = 14.sp) }
            }
            detail != null -> {
                val d = detail!!
                // 作者：优先用 info.author，否则用 author 列表
                val authorText = d.info.author.ifEmpty { d.author.joinToString(", ") }

                CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                ) {
                    // 封面 + 基本信息
                    Row(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        SubcomposeAsyncImage(
                            model = ImageRequest.Builder(LocalContext.current)
                                .data(d.info.cover)
                                .crossfade(true)
                                .build(),
                            contentDescription = d.info.name,
                            modifier = Modifier.width(120.dp).height(160.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                            // 加载中用骨架块代替转圈，尺寸与封面一致不跳动
                            loading = { SkeletonBox(Modifier.fillMaxSize(), RoundedCornerShape(8.dp)) },
                            // 失败时用柔和占位（淡色底 + 线稿图标），不显示刺眼的破图图标
                            error = { CoverPlaceholder(Modifier.clip(RoundedCornerShape(8.dp))) }
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(d.info.name, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Spacer(modifier = Modifier.height(4.dp))
                            if (authorText.isNotBlank()) {
                                Text("作者: $authorText", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (d.info.totalViews.isNotBlank()) {
                                Text("浏览: ${d.info.totalViews}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (d.info.totalImages > 0) {
                                Text("页数: ${d.info.totalImages}P", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            // 本子号：搜索框支持直接贴 id / jm<id>，用户经常需要「说出」或「抄走」这个号。
                            // 长按复制（点击留空）：避免误触后既没跳转也没反馈；
                            // 小字号 + 低对比度，不抢标题与「开始阅读」的视觉层级。
                            Text(
                                text = "ID: $comicId",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .combinedClickable(
                                        onClick = {},
                                        onLongClick = {
                                            clipboard.setText(AnnotatedString(comicId))
                                            Toast.makeText(context, "已复制本子号 $comicId", Toast.LENGTH_SHORT).show()
                                        }
                                    )
                                    .padding(vertical = 2.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                    }

                    // ── 操作区（整行铺开，不再挤在封面右侧的窄栏里）──
                    // 收藏从「与开始阅读等宽的大按钮」缩成 46dp 的图标按钮，
                    // 右侧新增同尺寸的下载按钮：两者同大小、同高度，主次仍然由「开始阅读」承担。
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { d.series.firstOrNull()?.let { onRead(it.id, comicId) } },
                            modifier = Modifier.height(46.dp).weight(1f)
                        ) {
                            Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("开始阅读")
                        }

                        // 收藏：44dp 图标按钮（原实现占半行宽，视觉上压过正文）
                        OutlinedButton(
                            onClick = {
                                if (isFavorite) {
                                    scope.launch {
                                        repo.unfavorite(comicId)
                                        isFavorite = false
                                        Toast.makeText(context, "已取消收藏", Toast.LENGTH_SHORT).show()
                                    }
                                } else {
                                    showFolderDialog = true
                                }
                            },
                            modifier = Modifier.size(width = 44.dp, height = 46.dp),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Icon(
                                if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                contentDescription = if (isFavorite) "取消收藏" else "收藏",
                                modifier = Modifier.size(20.dp),
                                tint = if (isFavorite) MaterialTheme.colorScheme.error else LocalContentColor.current
                            )
                        }

                        // 下载：与收藏同尺寸。状态优先级：进行中 > 已完成 > 失败 > 未下载
                        val dlRunning = dlState?.running == true || ComicDownloader.isRunning(comicId)
                        val dlDone = !dlRunning && (dlState?.done == true || dlEntity?.status == DownloadEntity.STATUS_DONE)
                        OutlinedButton(
                            onClick = {
                                when {
                                    dlRunning -> {
                                        ComicDownloader.cancel(comicId)
                                        Toast.makeText(context, "已暂停下载", Toast.LENGTH_SHORT).show()
                                    }
                                    dlDone -> showDownloadMenu = true
                                    else -> {
                                        ComicDownloader.start(
                                            context, repo, comicId,
                                            d.info.name, d.info.cover, d.series
                                        )
                                        Toast.makeText(context, "开始下载本子…", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            modifier = Modifier.size(width = 44.dp, height = 46.dp),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            when {
                                dlRunning -> CircularProgressIndicator(
                                    progress = { dlState?.progress ?: 0f },
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                )
                                dlDone -> Icon(
                                    Icons.Filled.DownloadDone, "已下载（点击管理）",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.tertiary
                                )
                                dlState?.failed == true || dlEntity?.status == DownloadEntity.STATUS_FAILED -> Icon(
                                    Icons.Filled.Refresh, "下载失败，点击重试",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                else -> Icon(
                                    Icons.Filled.Download, "下载本子",
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))

                    // 下载中：一行进度摘要（**页级**进度 + 实时网速）。
                    // 按钮上的圆环只有形状，看不出「还剩多少」，这行补齐信息且不挤压按钮区。
                    if (dlState?.running == true || ComicDownloader.isRunning(comicId)) {
                        Text(
                            text = downloadStatusText(dlState),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                        )
                    }

                    // 作者
                    if (d.author.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text("作者", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(6.dp))
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                d.author.forEach { a ->
                                    SuggestionChip(
                                        onClick = { onTagClick(a) },
                                        modifier = Modifier.height(28.dp),
                                        label = { Text("✍ $a", fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }

                    // 标签
                    if (d.tags.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text("标签", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(6.dp))
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                d.tags.forEach { tag ->
                                    SuggestionChip(
                                        onClick = { onTagClick(tag) },
                                        modifier = Modifier.height(28.dp),
                                        label = { Text(tag, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }

                    // 简介
                    if (d.info.description.isNotBlank()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("简介", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = d.info.description,
                                fontSize = 14.sp,
                                maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 20.sp
                            )
                            TextButton(onClick = { descExpanded = !descExpanded }) {
                                Text(if (descExpanded) "收起" else "展开更多", fontSize = 13.sp)
                            }
                        }
                    }

                    // 章节列表
                    if (d.series.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                        Text(
                            "章节列表 (${d.series.size})",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                        // key(chapter.id)：章节增删后按 id 对齐，避免复用错位（整页仍是 verticalScroll，
                        // 这里不做 LazyColumn 是为了不改变现有嵌套滚动/回到顶部按钮的行为）
                        d.series.forEach { chapter ->
                            key(chapter.id) {
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).clickable { onRead(chapter.id, comicId) },
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.MenuBook, null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(chapter.name, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                    if (chapter.addTime.isNotBlank()) {
                                        Text(chapter.addTime, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            }
                        }
                    }

                    // 相关推荐
                    if (d.relatedComics.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                        Text(
                            "相关推荐",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                        val rows = d.relatedComics.chunked(3)
                        Column(modifier = Modifier.padding(horizontal = 8.dp)) {
                            rows.forEach { row ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    row.forEach { comic ->
                                        Box(modifier = Modifier.weight(1f)) {
                                            ComicCard(comic = comic, onClick = { onComicClick(comic.id) })
                                        }
                                    }
                                    repeat(3 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }
                BottomRightButtons(
                    showBackToTop = showBackToTop,
                    onBackToTop = { scope.launch { scrollState.animateScrollTo(0) } },
                    onReloadCovers = { coverReloadSignal.intValue++ }
                )
                }
                }
            }
        }
    }
}

@Composable
fun FavoriteFolderDialog(
    repo: DataRepository,
    comic: ComicItem,
    onDismiss: () -> Unit,
    onSuccess: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var folders by remember { mutableStateOf<List<FavoriteFolderEntity>>(emptyList()) }
    var showCreate by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        try { folders = repo.getFolders() } catch (_: Exception) {}
    }

    if (showCreate) {
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建收藏夹") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (newFolderName.isNotBlank()) {
                        val name = newFolderName.trim()
                        scope.launch {
                            val id = repo.createFolder(name)
                            repo.toggleFavorite(comic, id)
                            onDismiss()
                            onSuccess(name)
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } }
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("选择收藏夹") },
            text = {
                Column {
                    TextButton(
                        onClick = {
                            scope.launch { repo.toggleFavorite(comic, ""); onDismiss(); onSuccess("默认收藏夹") }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("默认收藏夹", modifier = Modifier.fillMaxWidth()) }

                    folders.forEach { folder ->
                        TextButton(
                            onClick = {
                                scope.launch { repo.toggleFavorite(comic, folder.id); onDismiss(); onSuccess(folder.name) }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(folder.name, modifier = Modifier.fillMaxWidth()) }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                    TextButton(
                        onClick = { showCreate = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("新建收藏夹")
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        )
    }
}
