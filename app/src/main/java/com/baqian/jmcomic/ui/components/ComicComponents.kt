package com.baqian.jmcomic.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.compose.LocalImageLoader
import coil.compose.SubcomposeAsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.baqian.jmcomic.data.model.ComicItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 页面级"重加载失败封面"信号：自增即触发，各 ComicCard 据此重试处于失败态的封面 */
val LocalCoverReloadSignal = staticCompositionLocalOf { mutableIntStateOf(0) }

/**
 * 卡片几何常量 —— 收藏页的「文件夹卡片」必须与 ComicCard **同宽同高同圆角**，
 * 混排在同一个 LazyVerticalGrid 里才不会高低不齐。把三个值提出来共享，
 * 以后调 ComicCard 的尺寸时文件夹卡片自动跟着变，不需要两处手改。
 */
val ComicCardCoverAspect: Float = 0.7f      // 封面区高/宽比
val ComicCardTextBlockHeight: Dp = 52.dp    // 名称 + 作者文字区（固定高，加载态不跳动）
val ComicCardCornerRadius: Dp = 8.dp

/**
 * 把图片 URL 的 host 换成新线路（保留 path 与查询参数）。
 * 图片 CDN 有多条线路，个别线路会「200 但 0 字节」或 502，失败后换线路比原地重试更有效。
 */
fun swapImageHost(url: String, newHost: String): String {
    if (url.isEmpty() || newHost.isEmpty()) return url
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val hostStart = schemeEnd + 3
    val pathStart = url.indexOf('/', hostStart).let { if (it < 0) url.length else it }
    return newHost.trimEnd('/') + url.substring(pathStart)
}

/** 在 URL 上附加 r=nonce，改变请求地址以强制 Coil 重新发起请求（绕过已缓存/已短路的失败响应） */
fun appendNonce(url: String, nonce: Int): String {
    if (url.isEmpty() || nonce <= 0) return url
    val sep = if (url.contains("?")) "&" else "?"
    return "$url$sep" + "r=$nonce"
}

/**
 * 封面柔和占位：淡色底 + 线稿图标，替代刺眼的「破图」图标。
 * 用于封面地址为空、或自动换线路重试仍失败的情况。
 */
@Composable
fun CoverPlaceholder(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                MaterialTheme.colorScheme.surfaceVariant
                    .copy(alpha = 0.6f)
                    .compositeOver(MaterialTheme.colorScheme.background)
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Filled.Image,
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        )
    }
}

/** 内联错误 + 重试：用于列表/首页等区块级失败，不打断整页（区别于占满屏的 ErrorMessage） */
@Composable
fun InlineRetry(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Filled.CloudOff,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = message,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry, modifier = Modifier.height(32.dp)) { Text("重试", fontSize = 13.sp) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ComicCard(
    comic: ComicItem,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    showFavorite: Boolean = false,
    isFavorite: Boolean = false,
    onFavoriteClick: (() -> Unit)? = null,
    imageLoader: ImageLoader? = null,
    /**
     * 封面命中本地 CDN 时是否 pin 住（收藏页用）。
     *
     * 只是给请求加一个 [com.baqian.jmcomic.api.LocalCdn.PIN_HEADER] 头，
     * 由 `LocalCdnInterceptor` 翻译成 token 里的 `pin=1`；本地 CDN 没开/不可达时无副作用。
     */
    pinCover: Boolean = false,
    /**
     * 封面叠层扩展位（v1.2.5）。
     *
     * 调用点在**封面区**（那个 aspectRatio 的 Box）内部的最后一个位置，receiver 是封面区的
     * [BoxScope]，所以 `Modifier.align(...)` 的参照系是封面区本身：
     * `Alignment.BottomStart` = 封面左下角，`TopEnd` = 封面右上角（会被封面的圆角裁切）。
     * 想叠整张卡片（含文字区）时**不要**用这个槽位 —— 它是封面专用的。
     *
     * 为什么留槽位而不是继续加布尔参数：批量选择勾选、下载进度环之类的叠层只有个别页面需要，
     * 逐个加参数会让这张被全站复用的卡片签名继续膨胀。传 null（默认）零开销、零视觉变化。
     *
     * 注意：槽位在徽标之后调用，因此叠层可以覆盖徽标；需要“徽标在最上”的调用方请自行提层级。
     */
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    /**
     * 这一页整体都是收藏（收藏页）→ 不叠「已收藏」徽标。
     *
     * 与 [showFavorite] 的区别：`showFavorite` 说的是“卡片上自带一枚可点的收藏红心按钮”，
     * 只描述卡片自身；这里说的是“页面语义上每张卡都必然已收藏”，卡片上并没有红心按钮。
     * 收藏页正是后一种：DragDropGrid 不传 showFavorite/onFavoriteClick，所以只靠那个开关
     * 抑制不住，整页每张封面都会多一枚零信息量的红心。
     * 默认 false，源码兼容；只影响收藏徽标，**不影响**下载徽标。
     */
    suppressFavoriteBadge: Boolean = false
) {
    val reloadSignal = LocalCoverReloadSignal.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 刷新计数：每次长按/重试自增，改变请求 URL 以强制重新发起请求（支持反复刷新）
    var refreshNonce by remember(comic.id) { mutableIntStateOf(0) }
    // 刷新期间跳过读缓存、强制走网络并写回缓存；加载成功后恢复普通读写
    var useWriteOnly by remember(comic.id) { mutableStateOf(false) }
    var coverFailed by remember(comic.id) { mutableStateOf(false) }
    // 当前使用的封面地址（换线路重试时会替换 host）
    var coverBase by remember(comic.id) { mutableStateOf(comic.cover) }
    // 是否已经自动换过线路重试（每张封面只自动换一次，避免无限换线）
    var hostRetried by remember(comic.id) { mutableStateOf(false) }
    // 换一条图片线路：新 host 在 IO 线程取，避免阻塞主线程
    fun rotateCoverHost() {
        scope.launch {
            val newHost = withContext(Dispatchers.IO) {
                runCatching { com.baqian.jmcomic.JMComicApp.instance.api.rotateImgHost() }.getOrDefault("")
            }
            if (newHost.isNotBlank()) coverBase = swapImageHost(comic.cover, newHost)
        }
    }
    // 页面发出重试信号且本卡处于失败态时，触发一次重加载（换线路 + 换 nonce）
    LaunchedEffect(reloadSignal.intValue) {
        if (reloadSignal.intValue > 0 && coverFailed) {
            rotateCoverHost()
            refreshNonce++
            useWriteOnly = true
        }
    }
    // 以漫画 id 为稳定缓存键，避免封面 URL 细微变化导致缓存未命中
    val cacheKey = comic.id.ifEmpty { comic.cover }
    // 刷新时在 URL 上附加 nonce，确保每次刷新都改变请求，从而能反复触发
    val coverUrl = appendNonce(coverBase.ifEmpty { comic.cover }, refreshNonce)
    // 刷新封面：换 nonce（新 URL）+ 跳过读缓存强制走网络
    fun refreshCover() {
        refreshNonce++
        useWriteOnly = true
    }
    // 长按动作：调用方给了长按菜单就用菜单（收藏页的批量选择等），没给就当作“刷新这张封面”
    val longPressAction: () -> Unit = onLongClick ?: { refreshCover() }
    // ImageRequest 只有输入变化时才重建（audit P2-12）：原先写在组合里，每次重组都新建一个
    val coverRequest = remember(coverUrl, cacheKey, useWriteOnly, pinCover) {
        ImageRequest.Builder(context)
            .data(coverUrl)
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .apply {
                // 收藏页：让本地 CDN 把这张封面标成 pinned，磁盘水位淘汰时不会被删
                if (pinCover) addHeader(com.baqian.jmcomic.api.LocalCdn.PIN_HEADER, "1")
                if (useWriteOnly) {
                    memoryCachePolicy(CachePolicy.WRITE_ONLY)
                    diskCachePolicy(CachePolicy.WRITE_ONLY)
                }
            }
            .crossfade(true)
            .build()
    }
    Card(
        // ── 为什么去掉 onDoubleClick（审计 P1-1 / P0）──────────────────────────────
        // combinedClickable 只要拿到 onDoubleClick，foundation 就必须在第一次抬手后等满
        // ViewConfiguration.doubleTapTimeout（300ms）确认“第二个指头不会来”才回调 onTap。
        // ComicCard 被首页板块 / 最新上传 / 搜索 / 分类 / 收藏 / 回收站 / 相关推荐复用，
        // 等于全站列表单击统一 +300ms，用户会以为没点上而连点第二下。
        // 而“双击刷新封面”与“单击零延迟进详情”在原理上不可兼得：任何保留双击的检测器
        // 都要先等第二个指头。所以刷新改到长按上——没有长按菜单的页面（首页/搜索/分类/
        // 详情/板块列表）长按即刷新封面，有长按菜单的页面（收藏/回收站批量选择）保持原菜单，
        // 视觉零变化、无障碍语义与涟漪也仍然由 combinedClickable 提供（手写 detectTapGestures
        // 会丢掉 clickable 语义与 TalkBack 的“双击激活”）。
        modifier = Modifier.fillMaxWidth().combinedClickable(
            onClick = onClick,
            onLongClick = longPressAction
        ),
        shape = RoundedCornerShape(ComicCardCornerRadius),
        // 预览卡片不做液态玻璃：用 compositeOver 合成出不透明底色，深浅模式都保持普通卡片观感
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.compositeOver(MaterialTheme.colorScheme.background))
    ) {
        Box {
            Column {
                // 封面区：固定 0.7 比例，骨架/占位/真图共用同一尺寸，切换时不跳动
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(ComicCardCoverAspect)
                        .clip(RoundedCornerShape(topStart = ComicCardCornerRadius, topEnd = ComicCardCornerRadius))
                ) {
                    if (coverUrl.isNotEmpty()) {
                        SubcomposeAsyncImage(
                            model = coverRequest,
                            imageLoader = imageLoader ?: LocalImageLoader.current,
                            // 封面不给 contentDescription（E-P2-7）：卡片下方的标题 Text 就是同一个名字，
                            // 而 combinedClickable 会把子语义合并成一个节点，TalkBack 会读成
                            // 「《名字》,《名字》, 已收藏」。名字交给紧邻的 Text 播报，图片本身纯装饰；
                            // 徽标的「已收藏/已下载/已下载部分」三条描述保留，它们是独立信息。
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                            onSuccess = { coverFailed = false; useWriteOnly = false },
                            onError = {
                                coverFailed = true
                                // 刷新失败也要复位：否则这张卡此后每次加载都是 WRITE_ONLY（不读内存/磁盘缓存），
                                // 滚回来就重新走网络（audit P2-9）
                                useWriteOnly = false
                                // 首次失败：自动换一条图片线路 + 换 nonce 重试一次；再失败就停在柔和占位
                                if (!hostRetried) {
                                    hostRetried = true
                                    rotateCoverHost()
                                    refreshNonce++
                                }
                            },
                            // 加载中：骨架块（不再用圆圈 spinner，避免整屏抢注意力）
                            loading = { SkeletonBox(Modifier.fillMaxSize(), RoundedCornerShape(0.dp)) },
                            // 失败：柔和占位（淡色底 + 线稿图标），不显示刺眼的破图图标
                            error = { CoverPlaceholder() }
                        )
                    } else {
                        CoverPlaceholder()
                    }
                    // ── 全站徽标（收藏 / 已下载 / 下载中）────────────────────────────
                    // 位置固定在封面左下角：与右上角的页数徽标、左上角的收藏按钮错开，
                    // 也不会压住封面里的人物脸部（左下通常是水印/空白区）。
                    // showFavoriteButton = 这张卡已有可点红心 → 不重复叠收藏徽标；
                    // suppressFavoriteBadge = 整页都是收藏（收藏页）→ 同样不叠。
                    // 两个开关都只影响收藏徽标，下载徽标照常显示。
                    val badges = cardBadges(
                        comicId = comic.id,
                        state = LocalLibraryBadges.current,
                        showFavoriteButton = showFavorite && onFavoriteClick != null,
                        suppressFavoriteBadge = suppressFavoriteBadge
                    )
                    ComicBadgeChips(
                        badges = badges,
                        modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                    )
                    // 调用方叠层（批量选择勾选、进度环等）：放在最后，可以压在徽标之上
                    overlay?.invoke(this)
                }
                Column(modifier = Modifier.padding(6.dp).height(ComicCardTextBlockHeight)) {
                    Text(
                        text = comic.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 16.sp
                    )
                    Text(
                        text = comic.author,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (comic.totalImages > 0) {
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                    shape = RoundedCornerShape(4.dp),
                    color = Color.Black.copy(alpha = 0.6f)
                ) {
                    Text(
                        text = "${comic.totalImages}P",
                        fontSize = 10.sp,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
            if (showFavorite && onFavoriteClick != null) {
                IconButton(
                    onClick = onFavoriteClick,
                    modifier = Modifier.align(Alignment.TopStart).size(28.dp).padding(2.dp)
                ) {
                    Icon(
                        imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                        contentDescription = "收藏",
                        tint = if (isFavorite) Color.Red else Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun ComicHorizontalRow(
    title: String,
    comics: List<ComicItem>,
    onMoreClick: () -> Unit,
    onComicClick: (ComicItem) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = onMoreClick) {
                Text("查看更多", fontSize = 13.sp)
                Icon(Icons.Filled.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
        if (comics.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // key = 漫画 id：横向列表重排时按 id 复用卡片，避免整段重建（骨架/图片闪烁）
                items(comics, key = { it.id }) { comic ->
                    Box(modifier = Modifier.width(130.dp)) {
                        ComicCard(comic = comic, onClick = { onComicClick(comic) })
                    }
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
                Text("暂无数据", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onFocus: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
    placeholder: String = "搜索本子..."
) {
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth().onFocusChanged { if (onFocus != null) onFocus(it.isFocused) },
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Filled.Close, contentDescription = "清除")
                }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(24.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() })
    )
}

/**
 * 悬浮“最近搜索”下拉面板：
 * - 显示时从顶部下拉展开（expandVertically + slideInVertically），
 * - 关闭时向上收起消失（shrinkVertically + slideOutVertically），
 * - 半透明遮罩铺满全屏，点击面板以外的任意位置即关闭。
 * topOffset 为面板顶部相对窗口顶端的偏移（一般取搜索框底边位置）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecentSearchDropdown(
    visible: Boolean,
    searches: List<String>,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
    topOffset: Dp = 0.dp,
) {
    if (searches.isEmpty()) return
    Box(modifier = Modifier.fillMaxSize()) {
        // 遮罩：点击其它地方关闭
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180))
        ) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)).clickable { onDismiss() })
        }
        // 下拉面板
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = topOffset).padding(horizontal = 12.dp),
            enter = expandVertically(expandFrom = Alignment.Top, animationSpec = tween(220)) +
                slideInVertically(initialOffsetY = { -it / 2 }, animationSpec = tween(220)) + fadeIn(tween(220)),
            exit = shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = tween(180)) +
                slideOutVertically(targetOffsetY = { -it / 2 }, animationSpec = tween(180)) + fadeOut(tween(180))
        ) {
            ElevatedCard(
                shape = RoundedCornerShape(16.dp),
                // 下拉面板要保证可读性：用 compositeOver 合成不透明底色，避免液态玻璃下过透看不清
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface.compositeOver(MaterialTheme.colorScheme.background)),
                elevation = CardDefaults.elevatedCardElevation(defaultElevation = 8.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("最近搜索", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = onClear) { Text("清除", fontSize = 12.sp) }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        searches.forEach { q ->
                            SuggestionChip(
                                onClick = { onPick(q) },
                                label = { Text(q, fontSize = 13.sp) },
                                icon = { Icon(Icons.Filled.History, null, modifier = Modifier.size(14.dp)) },
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LoadingIndicator() {
    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.size(36.dp))
    }
}

@Composable
fun ErrorMessage(
    message: String,
    onRetry: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(Icons.Filled.ErrorOutline, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.error)
        Text(text = message, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (onRetry != null) {
            OutlinedButton(onClick = onRetry) { Text("重试") }
        }
    }
}

@Composable
fun EmptyState(text: String = "暂无数据") {
    Box(modifier = Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
        Text(text = text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaginationBar(
    currentPage: Int,
    totalPages: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onJumpToPage: (Int) -> Unit
) {
    var showJump by remember { mutableStateOf(false) }
    var jumpPage by remember { mutableStateOf("") }

    if (showJump) {
        AlertDialog(
            onDismissRequest = { showJump = false },
            title = { Text("跳转到页面") },
            text = {
                OutlinedTextField(
                    value = jumpPage,
                    onValueChange = { jumpPage = it.filter { c -> c.isDigit() } },
                    label = { Text("页码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = jumpPage.toIntOrNull()
                    if (p != null && p in 1..totalPages) { onJumpToPage(p); showJump = false }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showJump = false }) { Text("取消") } }
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onPrev, enabled = currentPage > 1) {
            Icon(Icons.Filled.ChevronLeft, contentDescription = "上一页")
        }
        TextButton(onClick = { showJump = true }) {
            Text(if (totalPages >= 9999) "第 $currentPage 页" else "第 $currentPage / $totalPages 页", fontSize = 14.sp)
        }
        IconButton(onClick = onNext, enabled = currentPage < totalPages) {
            Icon(Icons.Filled.ChevronRight, contentDescription = "下一页")
        }
    }
}


/** 右下角回到顶部浮动按钮，滚动超过一屏时显示 */
@Composable
fun BackToTopButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (visible) {
        SmallFloatingActionButton(
            onClick = onClick,
            modifier = modifier.padding(16.dp),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "回到顶部")
        }
    }
}

/** 右下角"重加载失败封面"浮动按钮 */
@Composable
fun CoverReloadButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    SmallFloatingActionButton(
        onClick = onClick,
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Icon(Icons.Filled.Refresh, contentDescription = "重加载失败封面")
    }
}

/** 右下角按钮组：回到顶部在上、重加载失败封面在下（最底部） */
@Composable
fun BoxScope.BottomRightButtons(
    showBackToTop: Boolean,
    onBackToTop: () -> Unit,
    onReloadCovers: () -> Unit,
    modifier: Modifier = Modifier,
    bottomOffset: Dp = 16.dp
) {
    Column(
        modifier = modifier.align(Alignment.BottomEnd).padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomOffset),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (showBackToTop) {
            SmallFloatingActionButton(
                onClick = onBackToTop,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "回到顶部")
            }
        }
        CoverReloadButton(onClick = onReloadCovers)
    }
}
