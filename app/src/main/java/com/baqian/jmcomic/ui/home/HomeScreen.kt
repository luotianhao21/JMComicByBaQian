package com.baqian.jmcomic.ui.home

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.launch
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*

@Composable
fun HomeScreen(
    repo: DataRepository,
    onSearch: (String) -> Unit,
    onComicClick: (String) -> Unit,
    onCategoryClick: (String, String, String, String) -> Unit,
    vm: HomeViewModel = viewModel(),
) {
    var searchQuery by remember { mutableStateOf("") }
    var recentSearches by remember { mutableStateOf<List<String>>(emptyList()) }
    var showRecent by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    // 搜索框底边在窗口中的位置，用于把“最近搜索”下拉面板锚定到搜索框正下方
    var searchBarBottom by remember { mutableStateOf(0.dp) }

    // 首次加载
    LaunchedEffect(Unit) {
        if (!vm.hasInitiallyLoaded) vm.loadData(repo)
    }

    // 恢复滚动位置
    LaunchedEffect(vm.hasInitiallyLoaded) {
        if (vm.hasInitiallyLoaded && vm.savedScrollIndex > 0) {
            listState.scrollToItem(vm.savedScrollIndex, vm.savedScrollOffset)
        }
    }

    // 保存滚动位置（离开页面前）
    DisposableEffect(Unit) {
        onDispose {
            vm.savedScrollIndex = listState.firstVisibleItemIndex
            vm.savedScrollOffset = listState.firstVisibleItemScrollOffset
        }
    }

    // 无限滚动
    val shouldLoadMore by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= listState.layoutInfo.totalItemsCount - 5 &&
                vm.hasMoreLatest && !vm.isLoadingMore && vm.latestList.isNotEmpty()
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) vm.loadMoreLatest(repo)
    }

    fun doSearch() {
        if (searchQuery.isNotBlank()) onSearch(searchQuery.trim())
    }

    // 简易下拉刷新
    var pullDistance by remember { mutableStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val thresholdPx = with(density) { 80.dp.toPx() }   // 触发刷新的下拉阈值
    val maxPullPx = with(density) { 140.dp.toPx() }    // 下拉距离上限（指示器不会无限变高）
    val refreshHeightPx = with(density) { 56.dp.toPx() }  // 刷新时指示器固定高度

    // 指示器高度：拖拽时跟手（snap），触发刷新后缓动到固定高度
    val indicatorTarget = when {
        vm.isRefreshing -> refreshHeightPx
        pullDistance > 0f -> pullDistance
        else -> 0f
    }
    val indicatorHeight by animateFloatAsState(
        targetValue = indicatorTarget,
        animationSpec = if (vm.isRefreshing) tween(durationMillis = 280, easing = FastOutSlowInEasing) else snap(),
        label = "refreshIndicatorHeight"
    )
    // 刷新开始后归零下拉距离（高度改由 isRefreshing 分支接管并缓动）
    LaunchedEffect(vm.isRefreshing) { if (vm.isRefreshing) pullDistance = 0f }

    // 底部上拉加载更多（橡皮筋：拖拽跟手，松手回弹）
    var pullUpDistance by remember { mutableStateOf(0f) }
    var isPullingUp by remember { mutableStateOf(false) }
    val bottomIndicatorHeight by animateFloatAsState(
        targetValue = pullUpDistance,
        animationSpec = if (isPullingUp) snap() else spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "bottomPullHeight"
    )

    val nestedScrollConn = remember {
        object : NestedScrollConnection {
            // 上推：先收回已下拉的距离；若正在刷新且继续上推则取消刷新
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // 收回底部上拉距离（用户改为向下拖）
                if (available.y > 0 && pullUpDistance > 0) {
                    val consumed = available.y.coerceAtMost(pullUpDistance)
                    pullUpDistance -= consumed
                    return Offset(0f, consumed)
                }
                if (available.y < 0) {
                    if (pullDistance > 0) {
                        val consumed = available.y.coerceAtLeast(-pullDistance)
                        pullDistance += consumed
                        return Offset(0f, consumed)
                    }
                    if (vm.isRefreshing && source == NestedScrollSource.Drag) {
                        vm.cancelRefresh()
                    }
                }
                return Offset.Zero
            }

            // 只响应"拖拽"产生的顶部过度下拉（忽略 fling 惯性），避免快速滑到顶误触发刷新
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.Drag && available.y > 0 &&
                    listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset == 0 && !vm.isRefreshing
                ) {
                    // 橡皮筋阻尼：越拉越费力，并限制最大高度
                    val factor = (1f - pullDistance / (maxPullPx * 2f)).coerceAtLeast(0.2f)
                    pullDistance = (pullDistance + available.y * factor).coerceAtMost(maxPullPx)
                    return Offset(0f, available.y)
                }
                // 底部上拉加载更多：已到底仍继续上拖时累积橡皮筋距离
                if (source == NestedScrollSource.Drag && available.y < 0 &&
                    !listState.canScrollForward && !vm.isLoadingMore
                ) {
                    isPullingUp = true
                    val factor = (1f - pullUpDistance / (maxPullPx * 2f)).coerceAtLeast(0.2f)
                    pullUpDistance = (pullUpDistance + (-available.y) * factor).coerceAtMost(maxPullPx)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (pullDistance >= thresholdPx) {
                    vm.loadData(repo)
                    // 不清零 pullDistance：让指示器从当前下拉高度缓动到刷新固定高度
                } else {
                    pullDistance = 0f
                }
                // 底部上拉过阈值则强制加载更多最新上传
                if (pullUpDistance >= thresholdPx) vm.loadMoreLatest(repo)
                pullUpDistance = 0f
                isPullingUp = false
                return super.onPreFling(available)
            }
        }
    }

    // 本页是否有骨架在显示。骨架扫光动画只允许一组（审计 P2-8），
    // 所以在页面顶层统一判定、由 SkeletonShimmer 独占那份 infiniteTransition。
    val skeletonActive = !vm.hasInitiallyLoaded ||
        (vm.latestList.isEmpty() && (vm.sectionLoading || vm.isRefreshing)) ||
        vm.isLoadingMore

    CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
    SkeletonShimmer(active = skeletonActive) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(nestedScrollConn)
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            // 底部留白让内容可滚动到悬浮导航栏上方，同时滚动过程中内容从玻璃导航栏下方穿过
            contentPadding = PaddingValues(bottom = 96.dp)
        ) {
            item {
                SearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onSearch = { showRecent = false; doSearch() },
                    onFocus = { focused ->
                        // 每次聚焦搜索框都显示最近搜索（不再要求搜索框为空）
                        if (focused) {
                            showRecent = true
                            scope.launch {
                                try { recentSearches = repo.getSearchHistory().map { it.query } } catch (_: Exception) {}
                            }
                        }
                    },
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .onGloballyPositioned { searchBarBottom = with(density) { it.boundsInWindow().bottom.toDp() } }
                )
            }

            // 首屏加载中（含数据尚未开始拉取的第一帧）：整屏骨架（横向 3 卡 + 纵向若干），不显示空态
            val initialSkeleton = !vm.hasInitiallyLoaded
            if (initialSkeleton) {
                item(key = "home_skeleton") { SkeletonHomeFeed(rows = 2) }
            } else {
                // 动态分块（来自 GET /promote）
                vm.sections.forEach { section ->
                    if (section.comics.isNotEmpty()) {
                        item(key = "section_${section.id}") {
                            ComicHorizontalRow(
                                title = section.title,
                                comics = section.comics,
                                onMoreClick = { onCategoryClick(section.id, section.title.substringBefore("→").trim(), section.type.ifEmpty { "promote" }, section.id) },
                                onComicClick = { onComicClick(it.id) }
                            )
                        }
                    }
                }

                item(key = "latest_header") {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "最新上传",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }

                if (vm.latestList.isEmpty()) {
                    when {
                        // 仍在请求中：显示骨架，绝不显示空态（避免"先空后满"的闪烁）
                        vm.sectionLoading || vm.isRefreshing -> item(key = "latest_skeleton") {
                            Column(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                SkeletonCardRow(count = 3, spacing = 4.dp)
                                SkeletonCardRow(count = 3, spacing = 4.dp)
                            }
                        }
                        // 请求完成但确实为空（或失败）：给出可点击重试，而不是一句"暂无数据"
                        vm.lastLoadFailed -> item(key = "latest_error") {
                            InlineRetry("首页加载失败，请稍后重试") { vm.loadData(repo) }
                        }
                        else -> item(key = "latest_empty") { EmptyState() }
                    }
                } else {
                    val rows = vm.latestList.chunked(3)
                    items(rows.size, key = { "latest_row_$it" }) { rowIndex ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp)
                                .padding(top = if (rowIndex == 0) 0.dp else 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            rows[rowIndex].forEach { comic ->
                                Box(modifier = Modifier.weight(1f)) {
                                    ComicCard(comic = comic, onClick = { onComicClick(comic.id) })
                                }
                            }
                            repeat(3 - rows[rowIndex].size) { Spacer(modifier = Modifier.weight(1f)) }
                        }
                    }
                    // 加载更多：用骨架行代替转圈，滚动到底时观感更连续
                    if (vm.isLoadingMore) item(key = "latest_loading_more") {
                        SkeletonCardRow(
                            count = 3,
                            modifier = Modifier.padding(horizontal = 8.dp),
                            spacing = 4.dp
                        )
                    }
                }
            }
            item { Spacer(modifier = Modifier.height(16.dp)) }
        }

        // 右下角按钮组：回到顶部 + 重加载失败封面
        BottomRightButtons(
            showBackToTop = listState.firstVisibleItemIndex > 0,
            onBackToTop = { scope.launch { listState.animateScrollToItem(0) } },
            onReloadCovers = { coverReloadSignal.intValue++ },
            bottomOffset = 92.dp
        )

        // 悬浮“最近搜索”下拉面板（锚定在搜索框正下方）
        RecentSearchDropdown(
            visible = showRecent,
            searches = recentSearches,
            onPick = { q -> searchQuery = q; showRecent = false; focusManager.clearFocus(); onSearch(q) },
            onClear = { scope.launch { repo.clearSearchHistory(); recentSearches = emptyList() } },
            onDismiss = { showRecent = false; focusManager.clearFocus() },
            topOffset = searchBarBottom
        )

        // 刷新细进度条：刷新时保留旧数据，只在顶部叠一条 2dp 进度条（避免整屏闪白）
        if (vm.isRefreshing && vm.hasInitiallyLoaded) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
                color = MaterialTheme.colorScheme.primary,
                trackColor = Color.Transparent
            )
        }

        // 下拉刷新指示器（固定靠顶、高度受限；触发刷新后缓动到位）
        if (indicatorHeight > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { indicatorHeight.toDp() })
                    .align(Alignment.TopCenter),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(24.dp)
                        .alpha(if (vm.isRefreshing) 1f else (pullDistance / thresholdPx).coerceIn(0.15f, 1f)),
                    strokeWidth = 2.dp
                )
            }
        }

        // 底部上拉加载指示器（橡皮筋回弹）
        if (bottomIndicatorHeight > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { bottomIndicatorHeight.coerceAtLeast(0f).toDp() })
                    .align(Alignment.BottomCenter),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.alpha((pullUpDistance / thresholdPx).coerceIn(0.2f, 1f))
                ) {
                    Icon(Icons.Filled.KeyboardArrowUp, null, modifier = Modifier.size(18.dp))
                    Text("上拉加载最新上传", fontSize = 12.sp)
                }
            }
        }
    }
    }
    }
}
