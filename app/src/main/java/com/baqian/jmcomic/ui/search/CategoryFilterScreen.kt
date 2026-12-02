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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

/** 分类/标签结果的网格列数（骨架屏与真实网格共用） */
private const val CATEGORY_GRID_COLUMNS = 3

class CategoryFilterViewModel : ViewModel() {
    // 排序 key 与官方一致：""=最新，"mv"=最多浏览，"mp"=最多图片，"tf"=最多爱心
    var sort by mutableStateOf("")
    var page by mutableIntStateOf(1)
    var results by mutableStateOf<List<ComicItem>>(emptyList())
    var totalPages by mutableIntStateOf(1)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var initialized by mutableStateOf(false)

    // 记住当前页面的来源参数，供翻页 / 排序 / 重试复用
    private var filter = ""
    private var title = ""
    private var mode = "filter"
    private var sid = ""

    /** 是否为可分页的来源（仅分类/标签浏览走网络分页；首页板块为固定内联列表） */
    val paginated get() = mode == "filter"

    fun loadPage(repo: DataRepository, filter: String, title: String, mode: String, sid: String, p: Int) {
        this.filter = filter; this.title = title; this.mode = mode; this.sid = sid
        reload(repo, p)
    }

    /** 用已记住的来源参数加载指定页。 */
    fun reload(repo: DataRepository, p: Int) {
        viewModelScope.launch {
            loading = true; error = null
            try {
                if (mode == "filter") {
                    // 分类页 / 标签浏览：走分类筛选（网络分页）。
                    // 排序值作为独立参数透传，API 层会把它归一成 `o=`（审计 P1-7）。
                    // 原先「把 ",mv" 拼进 filter」的做法已删除：服务端会静默忽略逗号后缀，
                    // 实测 filter=5 与 filter=5,mv 返回完全一样（等于排序芯片点了没反应）。
                    val list = repo.getCategoriesFilter(filter, p, sort)
                    results = list
                    totalPages = if (list.isEmpty()) page else 9999
                    page = p
                } else {
                    // 首页板块“查看更多”：直接显示该板块的内联漫画，
                    // 与首页横向预览的内容保持一致（这些内容只存在于 /promote 响应里）。
                    val section = repo.cachedHomeSections.find { it.id == sid }
                    val list = section?.comics
                        ?: repo.getHomePromoteList(1, sid).ifEmpty { repo.searchComic(title.removeSuffix("更新").ifEmpty { title }, 1).first }
                    results = list
                    totalPages = 1
                    page = 1
                }
            } catch (e: Exception) { error = e.message ?: "加载失败" }
            loading = false
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryFilterScreen(
    filter: String,
    title: String,
    mode: String,
    sid: String,
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit,
    vm: CategoryFilterViewModel = viewModel()
) {
    val scope = rememberCoroutineScope()
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val prefs = remember { PreferenceManager(context) }

    // 仅首次进入时加载，返回时保留状态
    LaunchedEffect(Unit) {
        if (!vm.initialized) { vm.initialized = true; vm.loadPage(repo, filter, title, mode, sid, 1) }
    }

    val sortOptions = listOf("最新" to "", "最多浏览" to "mv", "最多图片" to "mp", "最多爱心" to "tf")
    val gridState = rememberLazyGridState()
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    // 翻页后回到列表顶部（仅页码真实变化时触发，排除从详情页返回等重组）
    var lastScrolledPage by remember { mutableIntStateOf(vm.page) }
    LaunchedEffect(vm.page) {
        if (vm.page != lastScrolledPage) {
            gridState.scrollToItem(0)
            lastScrolledPage = vm.page
        }
    }

    // 骨架扫光只有一组（审计 P2-8）：只有“还没有任何结果且正在加载”时才需要动画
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
                title = { Text(title, maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 排序仅对分类/标签浏览（网络分页）有意义；首页板块为固定内联列表，不显示排序行
                if (mode == "filter") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        sortOptions.forEach { (label, value) ->
                            FilterChip(
                                selected = vm.sort == value,
                                onClick = { if (vm.sort != value) { vm.sort = value; vm.reload(repo, 1) } },
                                label = { Text(label, fontSize = 13.sp) }
                            )
                        }
                    }
                }

                when {
                    // 有错误且没有可展示的旧结果：整块错误 + 重试
                    vm.error != null && vm.results.isEmpty() ->
                        ErrorMessage(message = vm.error!!, onRetry = { vm.reload(repo, vm.page) })
                    // 加载中且没有旧结果：骨架网格（列数与真实网格一致），不显示空态
                    vm.results.isEmpty() && vm.loading ->
                        SkeletonGrid(
                            count = CATEGORY_GRID_COLUMNS * 4,
                            columns = CATEGORY_GRID_COLUMNS,
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                        )
                    // 请求完成且确实为空
                    vm.results.isEmpty() -> EmptyState()
                    else -> {
                        Box(modifier = Modifier.weight(1f)) {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(CATEGORY_GRID_COLUMNS),
                                state = gridState,
                                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                items(vm.results.size, key = { vm.results[it].id }) { i ->
                                    ComicCard(comic = vm.results[i], onClick = { onComicClick(vm.results[i].id) })
                                }
                            }
                            if (vm.loading) {
                                // 翻页/换排序时保留旧结果，用半透明遮罩 + 顶部细进度条提示 loading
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
                        }

                        if (vm.totalPages > 1) {
                            PaginationBar(
                                currentPage = vm.page,
                                totalPages = vm.totalPages,
                                onPrev = { vm.reload(repo, vm.page - 1) },
                                onNext = { vm.reload(repo, vm.page + 1) },
                                onJumpToPage = { vm.reload(repo, it) }
                            )
                        }
                    }
                }
            }

            BottomRightButtons(
                showBackToTop = gridState.firstVisibleItemIndex > 0,
                onBackToTop = { scope.launch { gridState.animateScrollToItem(0) } },
                onReloadCovers = { coverReloadSignal.intValue++ }
            )
        }
    }

    if (vm.totalPages > 1) {
        DraggablePaginationToolbar(
            currentPage = vm.page,
            totalPages = vm.totalPages,
            onPrev = { vm.reload(repo, vm.page - 1) },
            onNext = { vm.reload(repo, vm.page + 1) },
            onJumpToPage = { vm.reload(repo, it) },
            prefs = prefs
        )
    }
    }
    }
    }
}
