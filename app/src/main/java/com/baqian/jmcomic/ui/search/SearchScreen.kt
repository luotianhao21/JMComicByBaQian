package com.baqian.jmcomic.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baqian.jmcomic.api.JMComicAPI
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

/** 搜索结果的网格列数（骨架屏与真实网格必须共用，避免加载完成时换列） */
private const val SEARCH_GRID_COLUMNS = 3

class SearchViewModel : ViewModel() {
    var query by mutableStateOf("")
    // 排序 key 与官方一致：""=最新，"mv"=最多浏览，"mp"=最多图片，"tf"=最多爱心
    var sort by mutableStateOf("")
    var page by mutableIntStateOf(1)
    var results by mutableStateOf<List<ComicItem>>(emptyList())
    var totalResults by mutableIntStateOf(0)
    var totalPages by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var hasSearched by mutableStateOf(false)
    /**
     * 本子号搜索命中的 redirect_aid（非空 = 服务端让我们直接跳详情）。
     * 由 UI 层消费：跳转后清回 null，避免返回本页时重复跳。
     */
    var redirectAid by mutableStateOf<String?>(null)
    /**
     * 最近一次被跳转的本子号。redirectAid 被消费后它仍然保留，
     * 用于返回本页时显示「已跳转到 jm1494625」，而不是错误的「无搜索结果」。
     */
    var lastRedirectAid by mutableStateOf<String?>(null)

    /** 每次真正发起搜索自增；UI 据此把结果列表滚回顶部（换关键词/重新搜都算一次） */
    var searchSeq by mutableIntStateOf(0)

    /**
     * 已经被 UI 消费掉的 [searchSeq]。
     *
     * 为什么必须有：进详情页会离开组合，返回时组合是新建的，`LaunchedEffect(searchSeq)` 会重跑一次。
     * 如果只看 `searchSeq > 0` 就滚回顶部，用户「滑到底 → 点开一本 → 返回」会被强行弹回第一条。
     * 这个标记跟着 ViewModel（= NavBackStackEntry）活，所以返回时 seq 与 handled 相等 → 不动位置。
     */
    var handledSearchSeq by mutableIntStateOf(0)

    fun doSearch(repo: DataRepository, q: String = query, p: Int = 1, s: String = sort) {
        if (q.isBlank()) return
        searchSeq++
        viewModelScope.launch {
            loading = true; error = null; hasSearched = true
            query = q; sort = s
            try {
                repo.addSearchHistory(q.trim())
                val (list, total, aid) = repo.searchComicEx(q.trim(), p, s)
                if (aid.isNotEmpty()) {
                    // 本子号：官方只回 redirect_aid、content 为空。直接跳详情，
                    // 结果列表保持空但**不**落到「无搜索结果」分支（见下面的 redirect 判断）。
                    results = emptyList()
                    totalResults = 0
                    totalPages = 0
                    page = p
                    loading = false      // 转场前先清 loading，避免闪一下骨架/遮罩
                    lastRedirectAid = aid
                    redirectAid = aid
                    return@launch
                }
                lastRedirectAid = null
                results = list
                totalResults = total
                // 官方每页 80 条（JMComicAPI.SEARCH_PAGE_SIZE），页码必须与官方一致，否则翻页会错位/重复
                totalPages = if (total > 0) (total + JMComicAPI.SEARCH_PAGE_SIZE - 1) / JMComicAPI.SEARCH_PAGE_SIZE else 0
                page = p
            } catch (e: Exception) { error = e.message ?: "搜索失败" }
            loading = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    repo: DataRepository,
    initialQuery: String,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit,
    vm: SearchViewModel = viewModel(),
) {
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val prefs = remember { PreferenceManager(context) }
    val density = LocalDensity.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var recentSearches by remember { mutableStateOf<List<String>>(emptyList()) }
    var showRecent by remember { mutableStateOf(false) }
    // 搜索框底边在窗口中的位置，用于把“最近搜索”下拉面板锚定到搜索框正下方
    var searchBarBottom by remember { mutableStateOf(0.dp) }

    // 仅首次进入时用 initialQuery 触发搜索
    LaunchedEffect(Unit) {
        if (initialQuery.isNotBlank() && !vm.hasSearched) vm.doSearch(repo, initialQuery)
    }

    // 本子号搜索：服务端回了 redirect_aid → 直接进详情。
    // 先跳转再清状态：跳转是导航（本页会离开组合），顺序反了会在空列表上闪一帧「无搜索结果」。
    // hasSearched 保持 true —— 置回 false 会让首屏的 LaunchedEffect(Unit) 在返回时
    // 又按 initialQuery 再搜一次 → 直接又跳详情，用户按返回键会被“弹回去”。
    LaunchedEffect(vm.redirectAid) {
        val aid = vm.redirectAid ?: return@LaunchedEffect
        onComicClick(aid)
        vm.redirectAid = null
    }

    // 翻页后回到列表顶部（仅页码真实变化时触发，排除从详情页返回等重组）
    var lastScrolledPage by remember { mutableIntStateOf(vm.page) }
    LaunchedEffect(vm.page) {
        if (vm.page != lastScrolledPage) {
            gridState.scrollToItem(0)
            lastScrolledPage = vm.page
        }
    }
    // 新的一次搜索（换了关键词 / 重新搜）→ 回到第一页顶部。
    // 只看 page 不够：从第 1 页再搜第 1 页时 page 没变，列表会停在旧位置。
    // 也不能只看 searchSeq > 0：从详情页返回时组合重建、effect 重跑，会误判成「又搜了一次」。
    // 用 handledSearchSeq（存在 VM 里，跟着返回栈条目活）标记「这次搜索已经处理过」。
    LaunchedEffect(vm.searchSeq) {
        if (shouldResetSearchScroll(vm.searchSeq, vm.handledSearchSeq)) {
            vm.handledSearchSeq = vm.searchSeq
            gridState.scrollToItem(0)
        }
    }

    val sortOptions = listOf("最新" to "", "最多浏览" to "mv", "最多图片" to "mp", "最多爱心" to "tf")
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    // 骨架扫光只有一组（审计 P2-8）：本页只在“首次搜索、还没有任何结果”时开动画
    val skeletonActive = vm.results.isEmpty() && vm.loading

    CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
    SkeletonShimmer(active = skeletonActive) {
    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("搜索") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            SearchBar(
                query = vm.query,
                onQueryChange = { vm.query = it },
                onSearch = { showRecent = false; vm.doSearch(repo, p = 1) },
                onFocus = { focused ->
                    // 每次聚焦搜索框都显示最近搜索（不再要求搜索框为空）
                    if (focused) {
                        showRecent = true
                        scope.launch {
                            try { recentSearches = repo.getSearchHistory().map { it.query } } catch (_: Exception) {}
                        }
                    }
                },
                // 官方 /search 支持直接贴本子号（1494625 / jm1494625），命中时服务端回 redirect_aid
                placeholder = "搜索本子 / 本子号（如 jm123456）",
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .onGloballyPositioned { searchBarBottom = with(density) { it.boundsInWindow().bottom.toDp() } }
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                sortOptions.forEach { (label, value) ->
                    FilterChip(
                        selected = vm.sort == value,
                        onClick = { if (vm.sort != value) vm.doSearch(repo, s = value, p = 1) },
                        label = { Text(label, fontSize = 13.sp) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            when {
                // 有错误且没有可展示的旧结果：整块错误 + 重试
                vm.error != null && vm.results.isEmpty() ->
                    ErrorMessage(message = vm.error!!, onRetry = { vm.doSearch(repo, p = vm.page) })
                // 还没搜过
                !vm.hasSearched -> EmptyState("输入关键词搜索")
                // 搜索中且没有任何旧结果：骨架网格（列数与真实网格一致），不显示空态
                vm.results.isEmpty() && vm.loading ->
                    SkeletonGrid(
                        count = SEARCH_GRID_COLUMNS * 4,
                        columns = SEARCH_GRID_COLUMNS,
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                    )
                // 请求完成且确实为空
                // 两种情况要区分：本子号命中（redirect_aid 已跳详情，content 本来就是空的）
                // 与真的没结果 —— 前者绝不能显示“无搜索结果”，否则用户会以为搜错了。
                vm.results.isEmpty() && vm.redirectAid != null ->
                    // 正在跳详情，空态不画（只有一帧，避免闪字）
                    Spacer(modifier = Modifier.weight(1f))
                vm.results.isEmpty() && vm.lastRedirectAid != null ->
                    EmptyState("已跳转到本子号 ${vm.lastRedirectAid}，可继续搜索其他内容")
                vm.results.isEmpty() -> EmptyState("无搜索结果")
                else -> {
                    Box(modifier = Modifier.weight(1f)) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(SEARCH_GRID_COLUMNS),
                            state = gridState,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            // 底部留白 96dp（60 悬浮栏 + 10 边距 + 26 呼吸）：否则最后一行被悬浮导航栏压住，
                            // 用户既看不全也点不到。只加底部，左右/顶部保持原样。
                            contentPadding = PaddingValues(bottom = 96.dp)
                        ) {
                            items(vm.results.size) { i ->
                                ComicCard(comic = vm.results[i], onClick = { onComicClick(vm.results[i].id) })
                            }
                        }
                        if (vm.loading) {
                            // 翻页/换排序时保留旧结果，用半透明遮罩 + 顶部细进度条提示 loading（不闪白、不丢滚动位置）
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
                            )
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = Color.Transparent
                            )
                        }
                        BottomRightButtons(
                            showBackToTop = gridState.firstVisibleItemIndex > 0,
                            onBackToTop = { scope.launch { gridState.animateScrollToItem(0) } },
                            onReloadCovers = { coverReloadSignal.intValue++ }
                        )
                    }

                    if (vm.totalPages > 1) {
                        PaginationBar(
                            currentPage = vm.page,
                            totalPages = vm.totalPages,
                            onPrev = { vm.doSearch(repo, p = vm.page - 1) },
                            onNext = { vm.doSearch(repo, p = vm.page + 1) },
                            onJumpToPage = { vm.doSearch(repo, p = it) }
                        )
                    }
                }
            }
        }
    }

    // 悬浮“最近搜索”下拉面板（锚定在搜索框正下方）
    RecentSearchDropdown(
        visible = showRecent,
        searches = recentSearches,
        onPick = { q -> vm.query = q; showRecent = false; focusManager.clearFocus(); vm.doSearch(repo, q, 1) },
        onClear = { scope.launch { repo.clearSearchHistory(); recentSearches = emptyList() } },
        onDismiss = { showRecent = false; focusManager.clearFocus() },
        topOffset = searchBarBottom
    )

    if (vm.totalPages > 1) {
        DraggablePaginationToolbar(
            currentPage = vm.page,
            totalPages = vm.totalPages,
            onPrev = { vm.doSearch(repo, p = vm.page - 1) },
            onNext = { vm.doSearch(repo, p = vm.page + 1) },
            onJumpToPage = { vm.doSearch(repo, p = it) },
            prefs = prefs
        )
    }
    }
    }
    }
}
