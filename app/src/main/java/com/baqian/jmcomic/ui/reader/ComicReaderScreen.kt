package com.baqian.jmcomic.ui.reader

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.ImageLoader
import coil.request.ImageRequest
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.ImageDescrambler
import com.baqian.jmcomic.data.download.DownloadStore
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.model.ChapterItem
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.model.ComicReadData
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import com.baqian.jmcomic.ui.detail.FavoriteFolderDialog
import androidx.compose.foundation.interaction.MutableInteractionSource
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import dev.chrisbanes.haze.materials.HazeMaterials
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComicReaderScreen(
    chapterId: String,
    comicId: String,
    repo: DataRepository,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val prefs = remember { PreferenceManager(context) }
    var readData by remember { mutableStateOf<ComicReadData?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var showControls by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var showFolderDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val dialogHazeState = remember { HazeState() }  // 弹窗磨砂玻璃：阅读器内容为源，弹窗为玻璃子层
    var currentPage by remember { mutableIntStateOf(0) }
    var isFavorite by remember { mutableStateOf(false) }
    var descrambleVersion by remember { mutableIntStateOf(0) }  // 切换方法时递增，强制重载
    val zoomEnabled by prefs.zoomEnabled.collectAsState(initial = false)
    val zoomCenterDrift by prefs.zoomCenterDrift.collectAsState(initial = false)
    val autoTurn by prefs.autoTurnEnabled.collectAsState(initial = true)
    // ── 章节切换相关状态 ──
    // 当前章：用 rememberSaveable 而不是 remember（审计 P1-10）。
    // 看第 12 章时这里已被 turnTo() 改成第 12 章 id，但 remember 在旋转/分屏/深色切换（Activity 重建）
    // 后会重算成导航参数的章节；rememberSaveable(chapterId) 既能在重建后恢复“当前章”，
    // 又保留了原来“导航参数变了就重置”的语义（输入 key 变化 → 状态重建）。
    var currentChapterId by rememberSaveable(chapterId) { mutableStateOf(chapterId) }
    var chapters by remember { mutableStateOf<List<ChapterItem>>(emptyList()) }  // 章节目录
    var showChapterDialog by remember { mutableStateOf(false) }
    var pendingScrollTarget by remember { mutableStateOf<String?>(null) }  // 切章后滚动位置："top"/"bottom"
    var turnToast by remember { mutableStateOf<String?>(null) }            // 切章提示文字
    var toastShown by remember { mutableStateOf("") }                      // 提示退场期间保留的文字
    // ── 首尾过滚动（橡皮筋） ──
    val density = LocalDensity.current
    val turnThresholdPx = with(density) { 160.dp.toPx() }  // 过此阈值且开启自动翻章则切章
    val maxPullPx = with(density) { 260.dp.toPx() }        // 过滚动距离上限
    var topPull by remember { mutableFloatStateOf(0f) }
    var bottomPull by remember { mutableFloatStateOf(0f) }
    var isPulling by remember { mutableStateOf(false) }
    val topPullPx by animateFloatAsState(
        targetValue = topPull,
        animationSpec = if (isPulling) snap() else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "topPull"
    )
    val bottomPullPx by animateFloatAsState(
        targetValue = bottomPull,
        animationSpec = if (isPulling) snap() else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "bottomPull"
    )
    val preloadedChapters = remember { mutableSetOf<String>() }  // 已预热的章节，避免重复请求
    // 已预热成功的页 URL：翻页时当前页附近会反复命中同一批地址，靠它跳过重复的 execute()
    val preloadedUrls = remember { mutableSetOf<String>() }

    // ── 返回键（审计 P1-2）──────────────────────────────────────────────────
    // 目录 / 设置浮层是自绘的 AnimatedVisibility + 遮罩 Box，不是 Dialog / ModalBottomSheet，
    // 因此系统返回键不会被它们吃掉：原先在目录里按返回会直接退出阅读器，阅读进度白费。
    // 这里先关浮层（与点遮罩行为一致），全部关掉后才允许真的退出。
    // 注：收藏夹弹窗是真 AlertDialog（自带返回键处理），不列进来，避免抢它的返回。
    BackHandler(enabled = showSettings || showChapterDialog) {
        when {
            showSettings -> showSettings = false
            showChapterDialog -> showChapterDialog = false
        }
    }
    // 控制栏隐藏时，返回键先把它叫回来：阅读中误触返回不会立刻退出阅读器
    BackHandler(enabled = !showControls && !showSettings && !showChapterDialog) {
        showControls = true
    }

    // 当前章在目录中的位置与相邻章
    val currentIndex = chapters.indexOfFirst { it.id.substringBefore('.') == currentChapterId.substringBefore('.') }
    val hasPrev = currentIndex > 0
    val hasNext = currentIndex in 0 until chapters.size - 1
    val prevChapterId = if (hasPrev) chapters[currentIndex - 1].id else ""
    val nextChapterId = if (hasNext) chapters[currentIndex + 1].id else ""

    // 切换章节：更新当前章、记录滚动目标、重置过滚动、弹出提示
    fun turnTo(newId: String, scrollTarget: String, toastText: String? = null) {
        if (newId.isEmpty() || newId.substringBefore('.') == currentChapterId.substringBefore('.')) return
        currentChapterId = newId
        pendingScrollTarget = scrollTarget
        topPull = 0f
        bottomPull = 0f
        val name = chapters.firstOrNull { it.id.substringBefore('.') == newId.substringBefore('.') }?.name.orEmpty()
        turnToast = toastText ?: ((if (scrollTarget == "bottom") "上一章" else "下一章") + if (name.isNotEmpty()) "：$name" else "")
    }

    // 过滚动连接：到顶/到底仍拖拽时累积橡皮筋距离，松手回弹或切章
    val readerNestedScroll = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            // 反向拖拽时先收回已拉出的过滚动距离（与首页橡皮筋一致）
            // 顶部已拉出(topPull>0)，现在上推(available.y<0) → 先收回 topPull
            if (available.y < 0 && topPull > 0f) {
                val consumed = available.y.coerceAtLeast(-topPull)
                topPull += consumed
                isPulling = true
                return Offset(0f, consumed)
            }
            // 底部已拉出(bottomPull>0)，现在下拉(available.y>0) → 先收回 bottomPull
            if (available.y > 0 && bottomPull > 0f) {
                val consumed = available.y.coerceAtMost(bottomPull)
                bottomPull -= consumed
                isPulling = true
                return Offset(0f, consumed)
            }
            return Offset.Zero
        }
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.Drag) return Offset.Zero
            // 已在顶部仍下拉 → 顶部过滚动（阻尼：越拉越费力，封顶）
            if (available.y > 0 && listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                val factor = (1f - topPull / (maxPullPx * 2f)).coerceAtLeast(0.2f)
                topPull = (topPull + available.y * factor).coerceIn(0f, maxPullPx)
                isPulling = true
                return Offset(0f, available.y)
            }
            // 已在底部仍上拉 → 底部过滚动
            if (available.y < 0 && !listState.canScrollForward) {
                val factor = (1f - bottomPull / (maxPullPx * 2f)).coerceAtLeast(0.2f)
                bottomPull = (bottomPull + (-available.y) * factor).coerceIn(0f, maxPullPx)
                isPulling = true
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }
        override suspend fun onPreFling(available: Velocity): Velocity {
            isPulling = false  // 松手：交给 animateFloatAsState 弹簧回弹
            if (topPull > 0f) {
                if (topPull >= turnThresholdPx && autoTurn && hasPrev) turnTo(prevChapterId, "bottom")
                else topPull = 0f
            }
            if (bottomPull > 0f) {
                if (bottomPull >= turnThresholdPx && autoTurn && hasNext) turnTo(nextChapterId, "top")
                else bottomPull = 0f
            }
            return Velocity.Zero
        }
    }

    // 解密 ImageLoader 复用 Application 单例（审计 P1-4）：
    // 原来每次进入阅读页都 remember { 新建 OkHttpClient + ImageLoader + DiskCache }，且从不 shutdown，
    // 反复进出会在同一 cache_reader 目录上叠出多套 DiskCache（fd/内存泄漏 + journal 双写风险）。
    // 现在只有一套，缓存目录/内存缓存策略见 JMComicApp.readerLoader 的注释。
    val descrambleLoader = JMComicApp.instance.readerLoader

    // 阅读器活跃期间禁止缓存清理；退出后按上限清理一次
    DisposableEffect(Unit) {
        CacheManager.readerActive = true
        onDispose {
            CacheManager.readerActive = false
            JMComicApp.instance.appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                CacheManager.evictIfNeeded(context, prefs.cacheMaxBytes.first())
            }
        }
    }

    // 章节数据加载：失败自动重试 CHAPTER_AUTO_RETRY 次（600ms / 1500ms 退避）后才进入失败态
    var chapterRetryTick by remember { mutableIntStateOf(0) }      // 用户点「重试」时自增，重新走一遍加载流程
    var retryHint by remember { mutableStateOf<String?>(null) }    // 自动重试中的提示文字
    LaunchedEffect(currentChapterId, chapterRetryTick) {
        loading = true; error = null; retryHint = null
        var lastError: String? = null
        for (attempt in 0..CHAPTER_AUTO_RETRY) {
            if (attempt > 0) {
                retryHint = "加载失败，正在重试（$attempt/$CHAPTER_AUTO_RETRY）"
                delay(if (attempt == 1) 600L else 1500L)
            }
            try {
                val d = repo.getComicRead(currentChapterId)
                // 注意：匿名/未登录时 /comic_read 会返回 200 但 images 为空（total_page=0）。
                // 这种情况不能当成功——否则阅读页就是一片黑，用户会以为卡死。
                if (d != null && d.images.isNotEmpty()) { readData = d; lastError = null; break }
                lastError = if (d != null) "本子内容为空，请先在「我的」登录 JM 账号后重试" else "章节内容获取失败，若尚未登录请先在「我的」登录 JM 账号"
            } catch (e: Exception) { lastError = e.message ?: "加载失败" }
        }
        if (lastError == null) {
            try { isFavorite = repo.db.comicDao().getById(comicId)?.isFavorite == true } catch (_: Exception) {}
        }
        error = lastError
        retryHint = null
        loading = false
    }

    // 加载章节目录
    LaunchedEffect(comicId) {
        try { chapters = repo.getComicChapters(comicId) } catch (_: Exception) {}
    }

    LaunchedEffect(listState.firstVisibleItemIndex) {
        currentPage = listState.firstVisibleItemIndex
    }

    // 切章加载完成后滚动到指定位置：下一章→顶部，上一章→底部（保持阅读动线）
    LaunchedEffect(readData) {
        val target = pendingScrollTarget ?: return@LaunchedEffect
        pendingScrollTarget = null
        val d = readData ?: return@LaunchedEffect
        if (target == "top") {
            listState.scrollToItem(0)
        } else {
            val last = (d.images.size - 1).coerceAtLeast(0)
            listState.scrollToItem(last)
            // 微调：让最后一张图底边对齐视口底边
            val viewportH = listState.layoutInfo.viewportSize.height
            val itemH = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == last }?.size ?: 0
            if (viewportH > 0 && itemH > viewportH) listState.scrollToItem(last, itemH - viewportH)
        }
    }

    // 切章提示：1.2 秒后自动消失
    LaunchedEffect(turnToast) {
        if (turnToast != null) { toastShown = turnToast!!; delay(1200); turnToast = null }
    }

    // 预加载（审计 P1-3）：只预热「当前章 ±2 页」+「相邻章前 3 页」，总并发 ≤ PRELOAD_CONCURRENCY。
    // 为什么这么限：原实现是 rd.images.forEach { descrambleLoader.enqueue(...) }，一次把整章 63 页
    // 全下发，而每页都要过 DescrambleInterceptor 的全尺寸解码（单页 2101×3021 ≈ 25MB ARGB），
    // 瞬时分配可达 GB 级，真机直接 OOM。用户下一秒真正会看的只有当前页附近和下一章开头，
    // 其余预热纯属浪费内存与流量。
    LaunchedEffect(currentPage, currentChapterId, chapters, descrambleVersion) {
        val d = readData ?: return@LaunchedEffect
        if (currentIndex < 0) return@LaunchedEffect
        // 快速滑动时先等一拍：否则每滑一页就作废上一轮预热，白白发一堆被取消的请求
        delay(PRELOAD_DEBOUNCE_MS)
        val loader = JMComicApp.instance.readerLoader
        val urls = LinkedHashSet<String>()

        // 页地址组装：是否需要还原取决于「章节 id >= scramble_id」（与原实现一致）
        // ch/pg 是给 DescrambleInterceptor 用的：服务端开了图片加密后，地址里那段
        // /media/photos/{章节}/{页码}.webp 已经被封进 token，拦截器只能从这里拿到还原参数。
        fun pageUrl(chId: String, img: String, scrambleId: Long, pageNo: Int): String {
            val cid = chId.substringBefore('.').toLongOrNull() ?: 0L
            if (scrambleId <= 0 || cid < scrambleId) return img
            val sep = if (img.contains("?")) "&" else "?"
            return "${img}${sep}scramble=$scrambleId&dv=$descrambleVersion&ch=$cid&pg=$pageNo"
        }

        // 1) 当前章：当前页 ±PRELOAD_CURRENT_RADIUS（上下各 2 页，翻页时已就绪）
        //    已下载到本地的页不预热：本地文件读盘即可，再发一次网络请求纯属浪费流量与内存
        for (off in -PRELOAD_CURRENT_RADIUS..PRELOAD_CURRENT_RADIUS) {
            val pg = d.images.getOrNull(currentPage + off) ?: continue
            val pgNo = pg.page.takeIf { it > 0 } ?: DownloadStore.pageNumberFromUrl(pg.image)
            if (pgNo > 0 && DownloadStore.pageFile(context, comicId, currentChapterId, pgNo) != null) continue
            urls.add(pageUrl(currentChapterId, pg.image, d.scrambleId, pgNo))
        }

        // 2) 相邻章：只在接近章边界时，只预热「前 PRELOAD_EDGE_PAGES 页」（够盖住切章后的第一屏）
        suspend fun warmNeighbor(chId: String) {
            if (chId.isEmpty()) return
            val mark = "$chId|$descrambleVersion"
            if (preloadedChapters.contains(mark)) return   // 同一章同一还原版本只排一次
            preloadedChapters.add(mark)
            val rd = try { repo.getComicRead(chId) } catch (_: Exception) { null }
            if (rd == null) { preloadedChapters.remove(mark); return }  // 失败允许下次重试
            rd.images.take(PRELOAD_EDGE_PAGES).forEach { img ->
                val pgNo = img.page.takeIf { it > 0 } ?: DownloadStore.pageNumberFromUrl(img.image)
                if (pgNo > 0 && DownloadStore.pageFile(context, comicId, chId, pgNo) != null) return@forEach
                urls.add(pageUrl(chId, img.image, rd.scrambleId, pgNo))
            }
        }
        if (currentPage <= 1 && hasPrev) warmNeighbor(prevChapterId)
        if (currentPage >= d.totalPages - 2 && hasNext) warmNeighbor(nextChapterId)

        // 已经预热过的地址不再重复提交（翻页时 ±2 页会大量重叠）；集合只做去重，不参与淘汰，
        // 单章最多几十条，切章换 dv 后也随之增长有限，进下一屏时整体重建，不必手动清理。
        val targets = urls.filter { it.isNotEmpty() && preloadedUrls.add(it) }
        if (targets.isEmpty()) return@LaunchedEffect
        val gate = Semaphore(PRELOAD_CONCURRENCY)
        coroutineScope {
            targets.forEach { u ->
                launch {
                    // 只有拿到许可才真正发请求：同时最多 PRELOAD_CONCURRENCY 个，失败静默（不打扰阅读）
                    val ok = gate.withPermit {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                loader.execute(ImageRequest.Builder(context).data(u).build())
                            }
                        }.isSuccess
                    }
                    if (!ok) preloadedUrls.remove(u)   // 失败允许下次重试（与 preloadedChapters 语义一致）
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        when {
            loading -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                // 章节数据加载中：用「整页占位块」铺底（与真实页同比例的灰块），出内容时不会跳动。
                // 扫光动画只在这里开一组（审计 P2-8）；下面每页图片的占位块数量可达上百，
                // 它们不在这层 SkeletonShimmer 里，因此不会各自动画一遍。
                SkeletonShimmer {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ReaderPlaceholderBlock(pageIndex = 0, dimmed = true)
                        ReaderPlaceholderBlock(pageIndex = 1, dimmed = true)
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White.copy(alpha = 0.8f))
                    retryHint?.let {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(it, color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp)
                    }
                }
            }
            // 章节元数据失败（自动重试 2 次后仍失败）：主按钮「重试」+ 次按钮「返回」
            error != null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.CloudOff,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = Color.White.copy(alpha = 0.55f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("章节加载失败", color = Color.White, fontSize = 16.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = error!!,
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 32.dp)
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Button(
                        onClick = { chapterRetryTick++ },
                        modifier = Modifier.height(44.dp).widthIn(min = 140.dp)
                    ) { Text("重试") }
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = onBack) { Text("返回", color = Color.White.copy(alpha = 0.75f)) }
                }
            }
            readData != null -> {
                val data = readData!!
                val chIdLong = currentChapterId.substringBefore('.').toLongOrNull() ?: 0L
                val needsDescramble = data.scrambleId > 0 && chIdLong >= data.scrambleId
                val topCaption = if (hasPrev) "继续拉回到上一章" else "别翻了，这是第一章，好看的都在下面呢"
                val bottomCaption = if (hasNext) "继续拉去到下一章" else "这是最后一章啦！没有啦！"

                // 磨砂玻璃源：弹窗打开时模糊掉其背后的阅读器内容
                Box(modifier = Modifier.fillMaxSize().haze(dialogHazeState)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable { showControls = !showControls }
                        .nestedScroll(readerNestedScroll)  // 首尾橡皮筋过滚动
                        .graphicsLayer { translationY = topPullPx - bottomPullPx }  // 拉出空隙
                        .readerZoom(zoomEnabled, listState, zoomCenterDrift)  // 整条图片链作为一个整体缩放/平移
                ) {
                    itemsIndexed(data.images, key = { i, _ -> "img_${i}_v${descrambleVersion}" }) { index, pageImage ->
                        // 离线优先：下载过的页直接从 filesDir 里的成品图读，不联网、不再解密。
                        // key 里带页码，切章后不会命中上一章的本地文件。
                        val pageNo = pageImage.page.takeIf { it > 0 }
                            ?: DownloadStore.pageNumberFromUrl(pageImage.image).takeIf { it > 0 }
                            ?: (index + 1)
                        val localPage = remember(comicId, currentChapterId, pageNo) {
                            DownloadStore.pageFile(context, comicId, currentChapterId, pageNo)
                        }
                        // 单页失败只影响这一页：换线路自动重试 2 次，仍失败则该页显示「点击重试」
                        ReaderPageImage(
                            pageIndex = index,
                            baseUrl = pageImage.image,
                            chapterId = currentChapterId.substringBefore('.').toLongOrNull() ?: 0L,
                            pageNumber = pageNo,
                            scrambleId = data.scrambleId,
                            needsDescramble = needsDescramble,
                            descrambleVersion = descrambleVersion,
                            imageLoader = descrambleLoader,
                            localFile = localPage
                        )
                    }
                    item { Spacer(modifier = Modifier.height(60.dp)) }
                }
                }

                // ── 顶部冗余字幕（拉出的空隙中心） ──
                if (topPullPx > 1f) {
                    val canTurn = hasPrev && autoTurn
                    val progress = (topPullPx / turnThresholdPx).coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(with(density) { topPullPx.toDp() }),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            topCaption,
                            color = Color.White.copy(alpha = if (canTurn) 0.35f + 0.55f * progress else 0.6f),
                            fontSize = 14.sp,
                            modifier = Modifier.graphicsLayer {
                                val s = if (canTurn && topPullPx >= turnThresholdPx) 1.1f else 1f
                                scaleX = s; scaleY = s
                            }
                        )
                    }
                }
                // ── 底部冗余字幕 ──
                if (bottomPullPx > 1f) {
                    val canTurn = hasNext && autoTurn
                    val progress = (bottomPullPx / turnThresholdPx).coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(with(density) { bottomPullPx.toDp() }),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            bottomCaption,
                            color = Color.White.copy(alpha = if (canTurn) 0.35f + 0.55f * progress else 0.6f),
                            fontSize = 14.sp,
                            modifier = Modifier.graphicsLayer {
                                val s = if (canTurn && bottomPullPx >= turnThresholdPx) 1.1f else 1f
                                scaleX = s; scaleY = s
                            }
                        )
                    }
                }

                // ── 顶部栏 ──
                AnimatedVisibility(
                    visible = showControls,
                    enter = fadeIn() + slideInVertically(),
                    exit = fadeOut() + slideOutVertically(),
                    modifier = Modifier.align(Alignment.TopCenter)
                ) {
                    Surface(color = Color.Black.copy(alpha = 0.8f), modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onBack) {
                                Icon(Icons.Filled.ArrowBack, "返回", tint = Color.White)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(data.chapterName, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                Text("${currentPage + 1} / ${data.totalPages}", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                            }
                        }
                    }
                }

                // ── 底部栏：进度条 + 收藏 + 设置 ──
                AnimatedVisibility(
                    visible = showControls,
                    enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
                    exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    Surface(color = Color.Black.copy(alpha = 0.8f), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            // 进度条行
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${currentPage + 1}/${data.totalPages}",
                                    color = Color.White, fontSize = 12.sp,
                                    modifier = Modifier.width(56.dp)
                                )
                                Slider(
                                    value = if (data.totalPages > 1) currentPage.toFloat() / (data.totalPages - 1) else 0f,
                                    onValueChange = { frac ->
                                        val target = (frac * (data.totalPages - 1)).toInt().coerceIn(0, data.totalPages - 1)
                                        scope.launch { listState.scrollToItem(target) }
                                    },
                                    modifier = Modifier.weight(1f),
                                    colors = SliderDefaults.colors(
                                        thumbColor = Color.White,
                                        activeTrackColor = Color.White,
                                        inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                                    )
                                )
                            }
                            // 按钮行
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 回到顶部
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    IconButton(onClick = { scope.launch { listState.animateScrollToItem(0) } }) {
                                        Icon(Icons.Filled.KeyboardArrowUp, "回到顶部", tint = Color.White)
                                    }
                                    Text("顶部", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                                }
                                // 目录
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    IconButton(onClick = { showChapterDialog = true }) {
                                        Icon(Icons.Filled.FormatListNumbered, "目录", tint = Color.White)
                                    }
                                    Text("目录", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                                }
                                // 收藏
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    IconButton(onClick = {
                                        if (isFavorite) {
                                            scope.launch {
                                                repo.unfavorite(comicId)
                                                isFavorite = false
                                                Toast.makeText(context, "已取消收藏", Toast.LENGTH_SHORT).show()
                                            }
                                        } else {
                                            showFolderDialog = true
                                        }
                                    }) {
                                        Icon(
                                            if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                            "收藏",
                                            tint = if (isFavorite) Color.Red else Color.White
                                        )
                                    }
                                    Text(if (isFavorite) "已收藏" else "收藏", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                                }
                                // 设置
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    IconButton(onClick = { showSettings = true }) {
                                        Icon(Icons.Filled.Settings, "设置", tint = Color.White)
                                    }
                                    Text("设置", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }

                // 收藏文件夹弹窗
                if (showFolderDialog) {
                    FavoriteFolderDialog(
                        repo = repo,
                        comic = ComicItem(id = comicId, name = data.chapterName),
                        onDismiss = { showFolderDialog = false },
                        onSuccess = { folderName ->
                            isFavorite = true
                            Toast.makeText(context, "已收藏至「$folderName」", Toast.LENGTH_SHORT).show()
                        }
                    )
                }

                // ── 阅读器设置（磨砂玻璃浮层） ──
                AnimatedVisibility(
                    visible = showSettings,
                    enter = fadeIn() + scaleIn(initialScale = 0.92f),
                    exit = fadeOut() + scaleOut(targetScale = 0.92f)
                ) {
                    var selectedMethod by remember { mutableIntStateOf(ImageDescrambler.method) }
                    var zoomChecked by remember { mutableStateOf(zoomEnabled) }
                    var driftChecked by remember { mutableStateOf(zoomCenterDrift) }
                    var autoTurnChecked by remember { mutableStateOf(autoTurn) }
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f)).clickable { showSettings = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth(0.86f)
                                .widthIn(max = 360.dp)
                                .hazeChild(dialogHazeState, RoundedCornerShape(20.dp), HazeMaterials.regular())
                                // 拦截点击，避免穿透到遮罩而误关闭
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                                .padding(20.dp)
                        ) {
                            Text("阅读器设置", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(modifier = Modifier.height(16.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("图片解密方法", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { selectedMethod = 0 },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = selectedMethod == 0, onClick = { selectedMethod = 0 })
                                    Column(modifier = Modifier.padding(start = 8.dp)) {
                                        Text("MD5 值解密", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                                        Text("推荐 · 精确匹配源码算法", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { selectedMethod = 1 },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = selectedMethod == 1, onClick = { selectedMethod = 1 })
                                    Column(modifier = Modifier.padding(start = 8.dp)) {
                                        Text("图片边缘平滑度解密", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                                        Text("自动检测 · 适合 MD5 失效的情况", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("开启缩放功能", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                                        Text("双指缩放图片 · 默认关闭", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(checked = zoomChecked, onCheckedChange = { zoomChecked = it })
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("识别放大手势中心点", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                                        Text("缩放时把双指中心点缓慢移向屏幕中心 · 默认关闭", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(checked = driftChecked, onCheckedChange = { driftChecked = it })
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("自动翻章", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                                        Text("用力拉过文章边界时切换到上/下一章 · 默认开启", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(checked = autoTurnChecked, onCheckedChange = { autoTurnChecked = it })
                                }
                            }
                            Spacer(modifier = Modifier.height(20.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { showSettings = false }) { Text("取消") }
                                TextButton(onClick = {
                                    if (ImageDescrambler.method != selectedMethod) {
                                        ImageDescrambler.method = selectedMethod
                                        scope.launch { prefs.setDescrambleMethod(selectedMethod) }
                                        descrambleVersion++  // 强制重载所有图片
                                    }
                                    scope.launch { prefs.setZoomEnabled(zoomChecked) }
                                    scope.launch { prefs.setZoomCenterDrift(driftChecked) }
                                    scope.launch { prefs.setAutoTurnEnabled(autoTurnChecked) }
                                    showSettings = false
                                }) { Text("确定") }
                            }
                        }
                    }
                }

                // ── 章节目录（磨砂玻璃浮层） ──
                AnimatedVisibility(
                    visible = showChapterDialog,
                    enter = fadeIn() + scaleIn(initialScale = 0.92f),
                    exit = fadeOut() + scaleOut(targetScale = 0.92f)
                ) {
                    val dialogListState = rememberLazyListState()
                    // 打开时定位到当前章
                    LaunchedEffect(Unit) { if (currentIndex >= 0) dialogListState.scrollToItem(currentIndex) }
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f)).clickable { showChapterDialog = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth(0.86f)
                                .widthIn(max = 360.dp)
                                .hazeChild(dialogHazeState, RoundedCornerShape(20.dp), HazeMaterials.regular())
                                // 拦截点击，避免穿透到遮罩而误关闭
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                                .padding(20.dp)
                        ) {
                            Text("章节目录", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurface)
                            Spacer(modifier = Modifier.height(12.dp))
                            if (chapters.isEmpty()) {
                                Box(modifier = Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(strokeWidth = 2.dp)
                                }
                            } else {
                                LazyColumn(state = dialogListState, modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                                    itemsIndexed(chapters, key = { i, _ -> "ch_$i" }) { i, ch ->
                                        val isCurrent = i == currentIndex
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    val nm = ch.name.ifEmpty { "第${i + 1}话" }
                                                    turnTo(ch.id, "top", "「$nm」")
                                                    showChapterDialog = false
                                                }
                                                .padding(horizontal = 8.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "${i + 1}",
                                                fontSize = 12.sp,
                                                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.width(36.dp)
                                            )
                                            Text(
                                                ch.name.ifEmpty { "第${i + 1}话" },
                                                fontSize = 14.sp,
                                                maxLines = 1,
                                                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { showChapterDialog = false }) { Text("关闭") }
                            }
                        }
                    }
                }

                // ── 切章提示（中央淡入淡出） ──
                AnimatedVisibility(
                    visible = turnToast != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Surface(shape = RoundedCornerShape(8.dp), color = Color.Black.copy(alpha = 0.72f)) {
                        Text(
                            toastShown,
                            color = Color.White,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }
    }
}




// ── 阅读页加载重试策略 ──
private const val CHAPTER_AUTO_RETRY = 2   // 章节数据：失败自动重试次数（600ms / 1500ms 退避）
private const val PAGE_AUTO_RETRY = 2      // 单页图片：失败自动重试次数（每次换一条图片线路）
private const val PAGE_PLACEHOLDER_RATIO = 1f / 1.4f  // 页占位宽高比：加载前即按此占位，避免滚动跳动
private const val PRELOAD_CURRENT_RADIUS = 2   // 预加载：当前章只预热当前页 ±2 页
private const val PRELOAD_EDGE_PAGES = 3       // 预加载：相邻章只预热前 3 页（够盖住切章后的第一屏）
private const val PRELOAD_CONCURRENCY = 6      // 预加载：同时最多 6 个请求，避免一次性解码把内存打爆（审计 P1-3）
private const val PRELOAD_DEBOUNCE_MS = 250L   // 预加载：快速滑动时先合并一拍，避免无效请求

/** 换一条图片线路（IO 线程执行，失败返回空串表示沿用当前线路） */
private suspend fun rotateImgHostSafe(): String = withContext(Dispatchers.IO) {
    runCatching { JMComicApp.instance.api.rotateImgHost() }.getOrDefault("")
}

/**
 * 页占位块：灰块 + 页码 + 小 spinner。
 * dimmed = true 时只画灰块，用于章节数据加载时的整页骨架。
 */
@Composable
private fun ReaderPlaceholderBlock(
    pageIndex: Int,
    dimmed: Boolean = false,
    hint: String? = null
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(PAGE_PLACEHOLDER_RATIO)
            .background(Color(0xFF121212)),
        contentAlignment = Alignment.Center
    ) {
        if (dimmed) {
            SkeletonBox(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(0.dp))
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    color = Color.White.copy(alpha = 0.45f),
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text("${pageIndex + 1}", color = Color.White.copy(alpha = 0.45f), fontSize = 12.sp)
                if (hint != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(hint, color = Color.White.copy(alpha = 0.35f), fontSize = 11.sp)
                }
            }
        }
    }
}

/** 单页自动重试耗尽后的「点击重试」块（高度与其他页占位一致，不破坏滚动位置） */
@Composable
private fun ReaderPageRetry(pageIndex: Int, onRetry: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(PAGE_PLACEHOLDER_RATIO)
            .background(Color(0xFF121212)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // 单页失败绝大多数是网络/换线失败，不是“图片损坏”：用 CloudOff 语义更准（审计 P2 顺手项）
            Icon(
                Icons.Filled.CloudOff,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.32f),
                modifier = Modifier.size(32.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text("第 ${pageIndex + 1} 页加载失败", color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White.copy(alpha = 0.14f))
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = Color.White.copy(alpha = 0.8f)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("点击重试", color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
            }
        }
    }
}

/**
 * 阅读页单页图片：
 * - 加载前按固定比例占位（灰块 + 页码 + 小 spinner），避免图片解码完成时滚动跳动；
 * - 失败不整页跳"返回"：自动重试 PAGE_AUTO_RETRY 次，每次换一条图片线路（rotateImgHost）+ nonce，
 *   仍失败则只在这一页显示「点击重试」，其它页继续正常阅读。
 */
@Composable
private fun ReaderPageImage(
    pageIndex: Int,
    baseUrl: String,
    chapterId: Long,
    pageNumber: Int,
    scrambleId: Long,
    needsDescramble: Boolean,
    descrambleVersion: Int,
    imageLoader: ImageLoader,
    localFile: java.io.File? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 本地已下载的成品图：直接交给 Coil 解码，省掉网络往返 + 全尺寸解密切片，这是「下载后更快」的本体
    val fromDisk = localFile != null
    // 本地文件坏掉（截断/格式异常）时自动退回联网，只在本页生效，不回写文件、不重试本地
    var diskFailed by remember(baseUrl) { mutableStateOf(false) }
    var failCount by remember(baseUrl) { mutableIntStateOf(0) }        // 连续失败次数
    var host by remember(baseUrl) { mutableStateOf<String?>(null) }     // 换线后的图片线路（null = 原始线路）
    var nonce by remember(baseUrl) { mutableIntStateOf(0) }             // 请求 nonce，递增即强制 Coil 重新请求
    var givenUp by remember(baseUrl) { mutableStateOf(false) }          // 自动重试耗尽，等待用户手动重试

    // 失败退避自动重试：第 1 次 600ms、第 2 次 1500ms，每次换一条图片线路
    LaunchedEffect(failCount) {
        if (failCount == 0) return@LaunchedEffect
        if (failCount > PAGE_AUTO_RETRY) { givenUp = true; return@LaunchedEffect }
        delay(if (failCount == 1) 600L else 1500L)
        val h = rotateImgHostSafe()
        if (h.isNotBlank()) host = h
        nonce++
    }

    // 手动重试：清空失败计数并立即换线路重新请求
    fun manualRetry() {
        scope.launch {
            givenUp = false
            failCount = 0
            val h = rotateImgHostSafe()
            if (h.isNotBlank()) host = h
            nonce++
        }
    }

    // 拼最终地址：换线路 → 解密参数 → 非零 nonce（保证每次重试都是新请求，不会被失败响应短路）
    val url = remember(baseUrl, host, nonce, scrambleId, needsDescramble, descrambleVersion) {
        var u = if (host.isNullOrEmpty()) baseUrl else swapImageHost(baseUrl, host!!)
        if (needsDescramble) {
            val sep = if (u.contains("?")) "&" else "?"
            u = "${u}${sep}scramble=$scrambleId&dv=$descrambleVersion&ch=$chapterId&pg=$pageNumber"
        }
        appendNonce(u, nonce)
    }

    SubcomposeAsyncImage(
        model = ImageRequest.Builder(context)
            // 本地成品图：File 模型由 Coil 直接读盘解码（按内容嗅探格式，不依赖扩展名）
            .data(if (fromDisk && !diskFailed) localFile else url)
            .crossfade(true)
            .build(),
        imageLoader = imageLoader,
        contentDescription = "第${pageIndex + 1}页",
        modifier = Modifier.fillMaxWidth(),
        contentScale = ContentScale.FillWidth,
        // 本地文件读失败不进重试计数，直接切回网络（否则会卡在一个坏文件上）
        onSuccess = { failCount = 0; givenUp = false },
        onError = {
            if (fromDisk && !diskFailed) diskFailed = true else failCount++
        },
        loading = {
            ReaderPlaceholderBlock(
                pageIndex = pageIndex,
                hint = if (failCount > 0) "正在换线路重试…" else null
            )
        },
        error = {
            if (givenUp) ReaderPageRetry(pageIndex = pageIndex, onRetry = ::manualRetry)
            else ReaderPlaceholderBlock(pageIndex = pageIndex, hint = "正在重试…")
        }
    )
}

// ── 图片缩放 / 平移 ──
private const val MAX_ZOOM = 5f          // 最大放大倍数
private const val MIN_RAW = 0.2f         // 原始缩放下限（橡皮筋回弹起点）
private const val RUBBER_K = 3f          // 橡皮筋阻力系数，越大越难拉
private const val ZOOM_ALPHA = 0.55f     // 缩放低通滤波系数（越大越跟手）
private const val ZOOM_DEADZONE = 0.008f // 缩放死区：过滤手指微抖
private const val PAN_DEADZONE = 1.5f    // 平移死区(px)
private const val DRIFT_ALPHA = 0.05f    // 中心点归中速度（每帧靠近比例）

/** raw 缩放值 → 实际显示缩放（小于 1 时走橡皮筋，渐近逼近下限） */
private fun displayScale(raw: Float): Float =
    if (raw >= 1f) raw.coerceAtMost(MAX_ZOOM)
    else 1f - (1f - raw) / (1f + (1f - raw) * RUBBER_K)

/** 把水平平移限制在当前缩放允许的溢出范围内（缩放=1 时强制归零） */
private fun clampTransX(tx: Float, display: Float, width: Float): Float {
    val overflow = width * (display - 1f) / 2f
    return if (overflow <= 0f) 0f else tx.coerceIn(-overflow, overflow)
}

/**
 * 双指缩放整条图片链（视为一张图）：
 * - 放大上限 MAX_ZOOM；缩小不能小于正常大小，强行缩小呈橡皮筋阻力，松手无过冲地弹回。
 * - 缩放同时可双指上下左右平移；放大后单指亦可上下左右平移。
 * - 缩放/平移带死区 + 低通滤波消除抖动，同时保持跟手。
 * - centerDrift 开启时，缩放过程中把双指抓取的内容点缓慢收敛到屏幕中心。
 *
 * 关键：pointerInput 放在 graphicsLayer 外侧，使手指坐标处于稳定屏幕空间，
 * 避免"自身变换逆变换"造成的坐标反馈环（抖动根源）。
 */
@Composable
private fun Modifier.readerZoom(
    enabled: Boolean,
    listState: LazyListState,
    centerDrift: Boolean,
): Modifier {
    if (!enabled) return this
    val rawScale = remember { mutableFloatStateOf(1f) }
    val transX = remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    return this
        // pointerInput 在外侧：读到的是不受自身缩放/平移影响的屏幕坐标
        .pointerInput(Unit) {
            var snapJob: Job? = null
            val width = size.width.toFloat()
            val cx = width / 2f
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                // 有新手指落下才算新手势，此时才取消上一次的回弹动画
                snapJob?.cancel()
                var prevSpan = 0f
                var prevCentroid = Offset.Zero
                var hasPrevTwo = false
                var singlePrev = Offset.Zero
                var hasSinglePrev = false
                var grabContentX = Float.NaN  // 双指起始抓取的内容点（内容坐标系）
                var zoomed = false
                try {
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val display = displayScale(rawScale.floatValue)
                        when {
                            pressed.size >= 2 -> {
                                val span = (pressed[0].position - pressed[1].position).getDistance()
                                val centroid = (pressed[0].position + pressed[1].position) / 2f
                                if (!hasPrevTwo) {
                                    // 记录起始抓取的内容点（屏幕坐标 → 内容坐标）
                                    grabContentX = (centroid.x - cx - transX.floatValue) / display + cx
                                }
                                if (hasPrevTwo && prevSpan > 0f && span > 0f) {
                                    // ── 缩放：死区 + 低通滤波消抖 ──
                                    val instRatio = span / prevSpan
                                    if (abs(instRatio - 1f) > ZOOM_DEADZONE) {
                                        val ratio = 1f + (instRatio - 1f) * ZOOM_ALPHA
                                        rawScale.floatValue = (rawScale.floatValue * ratio).coerceIn(MIN_RAW, MAX_ZOOM)
                                        zoomed = true
                                    }
                                    // ── 双指平移：水平→transX(屏幕px)，垂直→列表滚动(内容px) ──
                                    val d = centroid - prevCentroid
                                    if (d.getDistance() > PAN_DEADZONE) {
                                        transX.floatValue += d.x
                                        listState.dispatchRawDelta(-d.y / display)
                                    }
                                    // ── 中心点收敛归中（可选）：把起始抓取的内容点缓慢移向屏幕中心 ──
                                    if (centerDrift && !grabContentX.isNaN()) {
                                        val grabbedScreenX = (grabContentX - cx) * display + cx + transX.floatValue
                                        transX.floatValue += (cx - grabbedScreenX) * DRIFT_ALPHA
                                    }
                                    transX.floatValue = clampTransX(transX.floatValue, display, width)
                                    pressed.forEach { it.consume() }  // 双指时阻止列表滚动
                                }
                                prevSpan = span
                                prevCentroid = centroid
                                hasPrevTwo = true
                                hasSinglePrev = false
                            }
                            pressed.size == 1 -> {
                                // 放大后单指水平平移；垂直交给列表原生滚动（不 consume，避免双重滚动）
                                val pos = pressed[0].position
                                if (display > 1.01f) {
                                    if (hasSinglePrev) {
                                        val d = pos - singlePrev
                                        if (abs(d.x) > PAN_DEADZONE) {
                                            transX.floatValue = clampTransX(transX.floatValue + d.x, display, width)
                                        }
                                    }
                                    singlePrev = pos
                                    hasSinglePrev = true
                                } else {
                                    hasSinglePrev = false
                                }
                                hasPrevTwo = false
                            }
                            else -> {
                                hasPrevTwo = false
                                hasSinglePrev = false
                            }
                        }
                    } while (pressed.isNotEmpty())
                } finally {
                    // 松手（含手势被取消）：缩放无过冲弹回正常大小，平移收束到合法范围
                    if (zoomed) {
                        val curScale = rawScale.floatValue
                        val targetScale = curScale.coerceIn(1f, MAX_ZOOM)
                        val curTransX = transX.floatValue
                        val targetTransX = clampTransX(curTransX, targetScale.coerceAtLeast(1f), width)
                        if (curScale != targetScale || curTransX != targetTransX) {
                            val spec = spring<Float>(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium
                            )
                            snapJob = scope.launch {
                                coroutineScope {
                                    launch { animate(initialValue = curScale, targetValue = targetScale, animationSpec = spec) { v, _ -> rawScale.floatValue = v } }
                                    launch { animate(initialValue = curTransX, targetValue = targetTransX, animationSpec = spec) { v, _ -> transX.floatValue = v } }
                                }
                            }
                        }
                    }
                }
            }
        }
        .graphicsLayer {
            val display = displayScale(rawScale.floatValue)
            scaleX = display
            scaleY = display
            translationX = transX.floatValue
        }
}
