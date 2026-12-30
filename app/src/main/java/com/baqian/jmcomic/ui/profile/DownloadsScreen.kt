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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.ComicCard
import com.baqian.jmcomic.ui.components.InlineRetry
import com.baqian.jmcomic.ui.components.SkeletonBox
import com.baqian.jmcomic.ui.components.SkeletonGrid
import com.baqian.jmcomic.ui.components.rememberExportAction
import kotlinx.coroutines.launch

/**
 * 我的 → 我的下载（v1.2.5：列表 → 2 列卡片网格）。
 *
 * 为什么改成网格：下载页原来是一行一本的信息表，一本一屏只放得下 4 本，翻起来像通讯录；
 * 而下载页的核心动作其实是「挑一本接着看/暂停」，视觉上更该接近书架。改成与首页一致的
 * 2 列卡片后，封面成为主信息，8 本/屏。
 *
 * 单张卡片承担四件事（顺序即视觉顺序）：
 *  1. 封面 + 底边 3dp 进度条（准备阶段走不确定进度）；
 *  2. 一行状态文案（运行中的百分比与网速和详情页共用 [com.baqian.jmcomic.ui.components.downloadStatusText]）；
 *  3. 一行 48dp 动作行：主动作（暂停/继续/打开）+ 导出（仅完成）+ 删除；
 *  4. 长按整卡 → 底部面板，同一组动作用文字再列一遍（网格里图标按钮的字面含义不够自明）。
 *
 * 状态折叠集中在 [downloadCardModel]（纯 Kotlin，可 JVM 单测），本文件只做渲染与分发。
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
    // 变量名不用 items：外层还要调 LazyVerticalGrid 的 items(...)，同名局部变量会读得很难受
    var downloads by remember { mutableStateOf<List<DownloadEntity>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var toDelete by remember { mutableStateOf<DownloadEntity?>(null) }
    var sheetTarget by remember { mutableStateOf<DownloadEntity?>(null) }
    // 读库失败的原因。以前 runCatching 直接回落空列表，把「读不到」伪装成「没有下载」——
    // 用户会以为自己的下载被清空了，这是最坏的一种误导，所以错误要能上屏、能重试。
    var loadError by remember { mutableStateOf<String?>(null) }
    val liveStates by ComicDownloader.states.collectAsState()
    val exportAction = rememberExportAction()

    suspend fun reload() {
        runCatching { repo.db.downloadDao().getAll() }
            .onSuccess {
                downloads = it
                loadError = null
            }
            .onFailure {
                loadError = it.message?.takeIf { m -> m.isNotBlank() } ?: "读取下载记录失败"
            }
    }

    fun pause(entity: DownloadEntity) {
        ComicDownloader.cancel(entity.comicId)
        Toast.makeText(context, "已暂停，可随时继续", Toast.LENGTH_SHORT).show()
    }

    fun resume(entity: DownloadEntity) {
        // chapters 留空 = 让下载器自己去详情页取章节；author 顺手带回去，卡片离线也能显示作者
        ComicDownloader.start(
            context, repo, entity.comicId, entity.name, entity.cover,
            author = entity.author
        )
        Toast.makeText(context, "继续下载…", Toast.LENGTH_SHORT).show()
    }

    fun toggle(entity: DownloadEntity) {
        if (ComicDownloader.isRunning(entity.comicId)) pause(entity) else resume(entity)
    }

    LaunchedEffect(Unit) {
        reload()
        loading = false
    }

    // 「是否有任务在跑」收敛成布尔再进 effect —— 这是节拍能不能守住的关键：
    // 下载器每次 flush（约 350ms）都会给 states 赋一个新 Map，若直接拿 liveStates 当 key，
    // effect 每 350ms 就被重启一次，循环里的 delay(1000) 立刻被下一次重启取消，永远走不到，
    // 实际变成「每 350ms 读一次整表（getAll）+ 网格重建」。
    // derivedStateOf 只在布尔翻转时才通知，节拍交给循环自己守。
    val anyRunning by remember {
        derivedStateOf { liveStates.values.any { it.running } }
    }
    // 下载状态一变就重排（完成/失败/暂停都要反映到动作行上）；
    // 下载进行中再按 1s 节拍刷新，否则体积会一直停在开始下载那一刻。
    LaunchedEffect(anyRunning) {
        if (!loading) reload()
        while (anyRunning) {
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
                title = { Text(if (downloads.isEmpty()) "我的下载" else "我的下载 (${downloads.size})") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        when {
            loading -> Box(
                Modifier.fillMaxSize().padding(padding).padding(12.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                // 与真实网格逐项同构：同列数、同 8/12dp 间距、同「封面后 4dp + 15dp 状态行 + 48dp 动作行」尾巴。
                // 15dp 不是估算：真实 Text 显式写了 lineHeight = 15.sp（见下面网格项），
                // 所以骨架与真内容在这里是逐像素相同的 4 + 15 + 48 = 67dp，加载完成不跳动。
                SkeletonGrid(
                    count = 6,
                    columns = 2,
                    horizontalSpacing = 8.dp,
                    verticalSpacing = 12.dp,
                    itemTail = {
                        Spacer(Modifier.height(4.dp))
                        SkeletonBox(Modifier.fillMaxWidth(0.62f).height(15.dp), RoundedCornerShape(3.dp))
                        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                            repeat(3) { SkeletonBox(Modifier.size(48.dp), CircleShape) }
                        }
                    }
                )
            }

            // 读库失败且手上没有可显示的数据：先说清「读不到」，再给重试出口。
            // （若已有列表在手，中途一次读失败不清空画面——那会把可用信息也一起丢掉。）
            loadError != null && downloads.isEmpty() -> Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                InlineRetry("读取下载记录失败") { scope.launch { reload() } }
            }

            downloads.isEmpty() -> Box(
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

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize().padding(padding),
                // 底部留 96dp：最后一行不被手势条/悬浮元素压住
                contentPadding = PaddingValues(12.dp, 12.dp, 12.dp, 96.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(downloads, key = { it.comicId }) { entity ->
                    val live = liveStates[entity.comicId]
                    val model = downloadCardModel(entity, live, CacheManager::formatSize)
                    DownloadGridItem(
                        entity = entity,
                        model = model,
                        // 封面按当前图片线路重建（换线路后旧域名会失效），与全站封面同一口径
                        cover = repo.coverFor(entity.comicId, entity.cover),
                        onOpen = { onComicClick(entity.comicId) },
                        onPrimary = { if (model.primary == PrimaryAction.OPEN) onComicClick(entity.comicId) else toggle(entity) },
                        onExport = { exportAction(entity.comicId, entity.name) },
                        onDelete = { toDelete = entity },
                        onLongPress = { sheetTarget = entity }
                    )
                }
            }
        }
    }

    // ── 长按面板：网格里图标按钮的字面含义不够自明，长按给一份带文字的同一组动作 ──
    // sheetState 提到 if 外面：关闭要先播完 hide() 的下滑动画再摘组合，函数里得能拿到它
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    /**
     * 关闭面板：先播完 `hide()` 的下滑动效，动画结束才把 [sheetTarget] 置空。
     * 直接置空会让 ModalBottomSheet 立刻离开组合、面板瞬间消失（没有下滑过程）。
     *
     * [after] 是「必须等面板真的收起来才能做」的后继动作（删除确认框）：
     * 否则弹框会压在一个还在下滑的面板上。
     * 用 runCatching 兜住 hide() 在「面板已被移除/无锚点」时的异常，保证状态一定被清掉，
     * 不会留下一个关不掉的幽灵面板。
     */
    fun dismissSheet(after: (() -> Unit)? = null) {
        scope.launch { runCatching { sheetState.hide() } }.invokeOnCompletion {
            sheetTarget = null
            after?.invoke()
        }
    }

    val sheetEntity = sheetTarget
    if (sheetEntity != null) {
        val sheetModel = downloadCardModel(sheetEntity, liveStates[sheetEntity.comicId], CacheManager::formatSize)
        ModalBottomSheet(
            // 点遮罩/返回键也走同一条「动画收起」路径，避免只有点动作才有下滑动效
            onDismissRequest = { dismissSheet() },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    sheetEntity.name.ifBlank { sheetEntity.comicId },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 20.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    sheetModel.statusLine,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 20.dp)
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                SheetAction(Icons.Filled.MenuBook, "打开详情") {
                    dismissSheet()
                    onComicClick(sheetEntity.comicId)
                }
                when (sheetModel.primary) {
                    PrimaryAction.PAUSE -> SheetAction(Icons.Filled.Pause, "暂停下载") {
                        dismissSheet()
                        pause(sheetEntity)
                    }
                    PrimaryAction.RESUME -> SheetAction(Icons.Filled.PlayArrow, "继续下载") {
                        dismissSheet()
                        resume(sheetEntity)
                    }
                    // 已完成：续传无意义，不列这一项（别给用户一个点了没反应的按钮）
                    PrimaryAction.OPEN -> Unit
                }
                if (sheetModel.canExport) {
                    SheetAction(Icons.Filled.SaveAlt, "导出到本机") {
                        dismissSheet()
                        exportAction(sheetEntity.comicId, sheetEntity.name)
                    }
                }
                SheetAction(Icons.Filled.DeleteOutline, "删除下载", tint = MaterialTheme.colorScheme.error) {
                    // 先收面板、再弹确认框：确认框出现在面板完全收起之后
                    dismissSheet { toDelete = sheetEntity }
                }
                Spacer(Modifier.height(12.dp))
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

/**
 * 网格里的一张卡片：封面（带底边进度条）+ 状态行 + 48dp 动作行。
 *
 * 动作行高度锁 48dp、每个 IconButton 也是 48dp：这是 Material 的最小触控目标，
 * 两列网格下单个按钮横向只剩 ~70dp，再缩小就会误触。
 */
@Composable
private fun DownloadGridItem(
    entity: DownloadEntity,
    model: DownloadCardModel,
    cover: String,
    onOpen: () -> Unit,
    onPrimary: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onLongPress: () -> Unit
) {
    Column {
        ComicCard(
            comic = ComicItem(
                id = entity.comicId,
                name = entity.name.ifBlank { entity.comicId },
                author = entity.author,
                cover = cover,
                totalImages = entity.totalPages
            ),
            onClick = onOpen,
            onLongClick = onLongPress,
            overlay = {
                val bar = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                // 准备阶段 progress 为 null：用不确定进度条表达「在动但不知道还要多久」
                val p = model.progress
                if (p == null) {
                    LinearProgressIndicator(modifier = bar)
                } else {
                    LinearProgressIndicator(progress = { p }, modifier = bar)
                }
            }
        )

        Spacer(Modifier.height(4.dp))
        Text(
            text = model.statusLineCompact,
            fontSize = 11.sp,
            // 显式行高 = 骨架里那条 15dp 占位块：默认行高随字体度量漂移（≈12.9–15.9dp），
            // 钉成 15sp 才能让「骨架 → 真内容」的尾巴高度完全一致（4 + 15 + 48）。
            lineHeight = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = statusColor(model.primary)
        )

        Row(
            modifier = Modifier.fillMaxWidth().height(48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPrimary, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = primaryIcon(model.primary),
                    contentDescription = primaryLabel(model.primary),
                    modifier = Modifier.size(22.dp)
                )
            }
            if (model.canExport) {
                IconButton(onClick = onExport, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.SaveAlt, "导出到本机", modifier = Modifier.size(20.dp))
                }
            } else {
                // 没有导出按钮时把删除推到右侧：两列网格里动作行必须两端对齐，否则卡片宽度不一致
                Spacer(Modifier.weight(1f))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Filled.DeleteOutline, "删除下载",
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/** 状态行着色：下载中/已完成=主色、暂停/失败=次要文字色。
 *  这里刻意不用主题的三次色：浅色主题下它(#F0699B)对页面底只有 2.68:1，正文要求 ≥4.5:1。 */
@Composable
private fun statusColor(primary: PrimaryAction): Color = when (primary) {
    PrimaryAction.PAUSE -> MaterialTheme.colorScheme.primary
    PrimaryAction.OPEN -> MaterialTheme.colorScheme.primary
    PrimaryAction.RESUME -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun primaryIcon(primary: PrimaryAction): ImageVector = when (primary) {
    PrimaryAction.PAUSE -> Icons.Filled.Pause
    PrimaryAction.RESUME -> Icons.Filled.PlayArrow
    PrimaryAction.OPEN -> Icons.Filled.MenuBook
}

private fun primaryLabel(primary: PrimaryAction): String = when (primary) {
    PrimaryAction.PAUSE -> "暂停下载"
    PrimaryAction.RESUME -> "继续下载"
    PrimaryAction.OPEN -> "打开详情"
}

/** 底部面板的一行文字动作：整行可点（高度 20dp 图标 + 上下 14dp 内边距 = 48dp 触控） */
@Composable
private fun SheetAction(
    icon: ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, modifier = Modifier.size(20.dp), tint = tint)
        Spacer(Modifier.width(14.dp))
        Text(label, fontSize = 14.sp, color = tint)
    }
}