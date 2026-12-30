package com.baqian.jmcomic.ui.detail

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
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
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import android.widget.Toast
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.local.FavoriteFolderEntity
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.ComicDetailParts
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.LocalLibraryBadges
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页（v1.2.5 起为**两段式**）。
 *
 * 首屏关键路径只做一件事：`openComicDetail(comicId)`（一次 `/album`）。拿到后立刻
 * `basicPhase = Ready(...)`，骨架消失、标题/封面/作者/章节/按钮全部上屏；
 * 相关推荐在**另一个协程**里逐项映射（`parts.related()`，走 IO），自己有独立的
 * 加载 / 就绪 / 失败重试 / 无则隐藏 四态（见 [RelatedPhase]），失败也不影响主体。
 *
 * 为什么不再在首屏读 favorite / downloadDao：
 * 那两次 Room 往返会让「主体已到手」和「能画页面」之间多出一段时间，骨架因此多停几十毫秒；
 * 收藏与下载状态改为从全局徽标索引（`LocalLibraryBadges`，由 libraryBadges() 的两条 Room Flow
 * 合并而来）直接取，首屏零额外查询。下载记录实体（章/页/体积）只在「已下载」弹窗打开时才读。
 */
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

    // ── 两段式状态（纯数据，见 DetailPhases.kt）──
    var basicPhase by remember(comicId) { mutableStateOf<BasicPhase>(BasicPhase.Loading) }
    var relatedPhase by remember(comicId) { mutableStateOf<RelatedPhase>(RelatedPhase.Loading) }
    // 第一段产物：相关推荐重试要用它（`related()` 只是映射在手的原始项，不会再打网络）
    var parts by remember(comicId) { mutableStateOf<ComicDetailParts?>(null) }
    // 整页重试令牌（只用于失败态；会重置两段）
    var reloadToken by remember(comicId) { mutableIntStateOf(0) }
    // 单分区重试令牌：只重跑相关推荐那一段，不重新请求 /album，也不让主体重新转圈
    var relatedRetry by remember(comicId) { mutableIntStateOf(0) }

    var descExpanded by remember(comicId) { mutableStateOf(false) }
    var showFolderDialog by remember { mutableStateOf(false) }
    var showDownloadMenu by remember { mutableStateOf(false) }
    // 只在弹窗打开时读库，不占首屏关键路径
    var dlEntity by remember(comicId) { mutableStateOf<DownloadEntity?>(null) }
    var dlEntityLoaded by remember(comicId) { mutableStateOf(false) }
    // 导出动作（「已下载」弹窗的「导出到本机」）；必须在使用它的弹窗之前声明
    val exportAction = rememberExportAction()

    // 收藏初值来自全局徽标索引（B 提供），点按后用本地覆盖值立即反映，勿等 Flow 回流
    val badges = LocalLibraryBadges.current
    var favoriteOverride by remember(comicId) { mutableStateOf<Boolean?>(null) }
    val isFavorite = favoriteOverride ?: badges.favorites.contains(comicId)

    // 下载按钮三态：进行中 > 已完成 > 失败 > 未下载。DB 状态取自徽标索引，实时进度取自下载器。
    //
    // 只订阅**本子这一格**，不订阅整张 Map：`states` 里任何一本 flush 出新 Map 都会让读取方重组，
    // 直接 collectAsState() 整张 Map 等于「下载中每 350ms 重组整页」
    // （verticalScroll + 全部章节 Card + 相关推荐网格）。
    // map + distinctUntilChanged 把粒度收到 comicId 一格：别的本子在下载，这一页一次也不重组。
    val dlState by remember(comicId) {
        ComicDownloader.states.map { it[comicId] }.distinctUntilChanged()
    }.collectAsState(initial = null)
    val dlBadge = badges.downloads[comicId]
    val dlRunning = dlState?.running == true || ComicDownloader.isRunning(comicId)
    val dlDone = !dlRunning && (dlState?.done == true || dlBadge == DownloadEntity.STATUS_DONE)
    val dlFailed = !dlRunning && !dlDone &&
        (dlState?.failed == true || dlBadge == DownloadEntity.STATUS_FAILED)

    // ── 第一段：主体信息。就绪即上屏，不等相关推荐 ──
    LaunchedEffect(comicId, reloadToken) {
        basicPhase = BasicPhase.Loading
        relatedPhase = RelatedPhase.Loading
        parts = null
        favoriteOverride = null
        val loaded = try { repo.openComicDetail(comicId) } catch (e: Exception) { null }
        if (loaded == null) {
            basicPhase = BasicPhase.Failed("加载失败")
            // 主体都没拿到，相关推荐分区无从谈起：隐藏，而不是留一个永远转圈的骨架
            relatedPhase = RelatedPhase.Absent
            return@LaunchedEffect
        }
        parts = loaded
        basicPhase = BasicPhase.Ready(loaded.basic)          // ← 主内容立即上屏，骨架消失
        // 观看历史写库不挡渲染：失败也只是少一条历史，不该影响详情页
        launch { runCatching { repo.addWatchHistory(loaded.basic.info) } }
    }

    // ── 第二段：相关推荐。独立协程、独立失败、可单独重试 ──
    LaunchedEffect(parts, relatedRetry) {
        val p = parts ?: return@LaunchedEffect
        relatedPhase = RelatedPhase.Loading
        relatedPhase = try {
            // related() 里要做逐项封面归一，放 IO 线程，别堵主线程
            withContext(Dispatchers.IO) { relatedPhaseOf(p.related()) }
        } catch (e: Exception) {
            RelatedPhase.Failed(e.message ?: "相关推荐加载失败")
        }
    }

    // 「已下载」弹窗：打开时才读下载记录（章/页/体积），首屏不碰这张表
    LaunchedEffect(showDownloadMenu, comicId) {
        if (showDownloadMenu) {
            dlEntity = runCatching { repo.db.downloadDao().get(comicId) }.getOrNull()
            dlEntityLoaded = true
        } else {
            dlEntity = null
            dlEntityLoaded = false
        }
    }

    val detail = (basicPhase as? BasicPhase.Ready)?.detail

    if (showFolderDialog && detail != null) {
        FavoriteFolderDialog(
            repo = repo,
            comic = detail.info,
            onDismiss = { showFolderDialog = false },
            onSuccess = { folderName ->
                favoriteOverride = true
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
                        when {
                            // 记录还没读回来（一帧内的事）：别先把「离线图片已就绪」当结论说出去
                            !dlEntityLoaded -> "正在读取离线信息…"
                            entity != null -> "共 ${entity.chaptersDone}/${entity.chaptersTotal} 章 · " +
                                "${entity.donePages}/${entity.totalPages} 页 · " +
                                com.baqian.jmcomic.data.local.CacheManager.formatSize(entity.sizeBytes)
                            else -> "离线图片已就绪"
                        },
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
                    val name = detail.info.name
                    exportAction(comicId, name)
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
        when (val phase = basicPhase) {
            // 加载中：骨架屏（封面/标题/操作区/标签/章节），不留空白页
            // 骨架阶段整页只有一组扫光动画（审计 P2-8）
            BasicPhase.Loading -> SkeletonShimmer { SkeletonDetail(modifier = Modifier.fillMaxSize().padding(padding)) }
            // 失败：内联错误 + 重试主按钮 + 返回次按钮（重试会重置两段）
            is BasicPhase.Failed -> Column(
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
                    text = phase.message,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(onClick = { reloadToken++ }, modifier = Modifier.height(44.dp).widthIn(min = 140.dp)) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("重试")
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = onBack) { Text("返回", fontSize = 14.sp) }
            }
            is BasicPhase.Ready -> {
                val d = phase.detail
                // 作者：优先用 info.author，否则用 author 列表
                val authorText = d.info.author.ifEmpty { d.author.joinToString(", ") }

                CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState)
                ) {
                    // 封面 + 基本信息
                    // 底部**不留** 12dp：四边 padding(12.dp) 会把操作区推到封面下方 12dp，
                    // 而骨架里封面与操作区是 0dp 紧贴的 —— 那 12dp 既是用户看到的「间隔」，
                    // 也是骨架消失、内容上屏时整页下跳 12dp 的根因。左右保留 12dp
                    // （按钮左缘与封面左缘对齐），顶部保留 12dp（与骨架外层的 12dp 等值）。
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(start = 12.dp, top = 12.dp, end = 12.dp)
                    ) {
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
                                        favoriteOverride = false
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
                        OutlinedButton(
                            onClick = {
                                when {
                                    dlRunning -> {
                                        ComicDownloader.cancel(comicId)
                                        Toast.makeText(context, "已暂停下载", Toast.LENGTH_SHORT).show()
                                    }
                                    dlDone -> showDownloadMenu = true
                                    else -> {
                                        // author 必须显式带下去：不带就是 ""，而下载器的空值回落是
                                        // 「从 downloads 表回读旧 author」——首次下载时表里还没有这一行，
                                        // 回读仍是 ""，随后每次 flush 整行 REPLACE 就把 "" 钉死，
                                        // 「下载卡片显示作者」整条链路静默失效。
                                        // authorText 与页面顶部「作者: …」同源（含 d.author 列表回退）。
                                        ComicDownloader.start(
                                            context, repo, comicId,
                                            d.info.name, d.info.cover, d.series,
                                            author = authorText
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
                                    // 不用旧的强调粉（#F0699B）：浅色主题下它对页面底只有 2.68:1，
                                    // 20dp 图标属非文本内容，要求 ≥3:1。primary 浅 5.18:1 / 深 7.58:1。
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                dlFailed -> Icon(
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
                    if (dlRunning) {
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

                    // 相关推荐：独立分区，四态各走各的渲染（见 RelatedSection）
                    RelatedSection(
                        phase = relatedPhase,
                        onRetry = { relatedRetry++ },
                        onComicClick = onComicClick
                    )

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

/**
 * 相关推荐分区。
 *
 * 四态的差别是**语义**差别，不是样式差别：
 * - Loading：只有骨架，与真实网格同构（外层 horizontal 8dp、3 列、4dp 间距），
 *   所以加载完不会横向跳一下；
 * - Ready：分隔线 + 「相关推荐」标题 + 现有 3 列行布局；
 * - Absent：**什么都不画**（连分隔线和标题都不要）——服务端没给推荐时，
 *   页面上不该出现一个只有标题的空分区；
 * - Failed：内联提示 + 单分区重试（重试只重跑这一段，不会重新请求详情）。
 *
 * 标题只在 Ready 出现，是刻意对齐 [RelatedPhase] 的语义：
 * Absent/Failed 下「相关推荐」这个标题本身就是错的信息（要么没有、要么还不知道）。
 */
@Composable
private fun RelatedSection(
    phase: RelatedPhase,
    onRetry: () -> Unit,
    onComicClick: (String) -> Unit
) {
    when (phase) {
        RelatedPhase.Loading -> SkeletonShimmer {
            Column(modifier = Modifier.padding(horizontal = 8.dp)) {
                SkeletonCardRow(count = 3)
                Spacer(modifier = Modifier.height(4.dp))
                SkeletonCardRow(count = 3)
            }
        }

        is RelatedPhase.Failed -> InlineRetry(
            message = "相关推荐加载失败",
            onRetry = onRetry
        )

        RelatedPhase.Absent -> Unit

        is RelatedPhase.Ready -> {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            Text(
                "相关推荐",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )
            val rows = phase.items.chunked(3)
            // 行之间必须有纵向间距：没有它相邻两行卡片上下相贴（真实卡片自带的外边距为 0），
            // 而骨架行是 4dp 间隔 —— 不一致会在加载完成的一瞬间整体位移（审计 E-P2-3）。
            Column(
                modifier = Modifier.padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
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