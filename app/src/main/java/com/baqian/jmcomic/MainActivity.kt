package com.baqian.jmcomic

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import com.baqian.jmcomic.ui.theme.glassEdge
import com.baqian.jmcomic.ui.theme.liquidGlassEnabled
import com.baqian.jmcomic.ui.theme.LocalHazeState
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import dev.chrisbanes.haze.materials.HazeMaterials
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
// v1.2.5：全站徽标快照随生命周期收集（页面不可见时自动停止，省掉后台重组）
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.model.LibraryBadgeState
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.LibraryBadgesProvider
import com.baqian.jmcomic.ui.navigation.Routes
import com.baqian.jmcomic.ui.theme.JMComicTheme
import com.baqian.jmcomic.ui.splash.SplashScreen
import com.baqian.jmcomic.ui.setup.ServerSetupScreen
import com.baqian.jmcomic.ui.home.HomeScreen
import com.baqian.jmcomic.ui.home.HomeViewModel
import com.baqian.jmcomic.ui.categories.CategoriesScreen
import com.baqian.jmcomic.ui.profile.*
import com.baqian.jmcomic.ui.search.SearchScreen
import com.baqian.jmcomic.ui.search.CategoryFilterScreen
import com.baqian.jmcomic.ui.detail.ComicDetailScreen
import com.baqian.jmcomic.ui.reader.ComicReaderScreen

data class BNav(val route:String,val title:String,val sel:ImageVector,val unsel:ImageVector)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        setContent {
            val prefs = remember { PreferenceManager(this) }
            val repo = remember { DataRepository(this) }
            JMComicTheme(prefs) { MainApp(prefs,repo) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainApp(prefs: PreferenceManager, repo: DataRepository) {
    val nav = rememberNavController()
    // HomeViewModel 绑定到 Activity，tab 切换不会销毁
    val homeVm: HomeViewModel = viewModel()
    val items = listOf(BNav(Routes.HOME,"首页",Icons.Filled.Home,Icons.Outlined.Home),BNav(Routes.CATEGORIES,"分类",Icons.Filled.Category,Icons.Outlined.Category),BNav(Routes.PROFILE,"我的",Icons.Filled.Person,Icons.Outlined.Person))
    // ── 云端更新：启动时静默检查一次（6h 节流在 UpdateChecker 内部），有新版才弹窗 ──
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val appScope = androidx.compose.runtime.rememberCoroutineScope()
    val updatePrefs = remember { PreferenceManager(ctx) }
    var pendingUpdate by remember { mutableStateOf<com.baqian.jmcomic.api.UpdateInfo?>(null) }
    var updateDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // 失败静默：网络异常/服务端不可用时绝不打扰用户
        com.baqian.jmcomic.api.UpdateChecker.check(ctx, force = false)
            .onSuccess { if (it != null) pendingUpdate = it }
    }
    val pending = pendingUpdate
    if (pending != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!pending.force) { updateDismissed = true; pendingUpdate = null } },
            title = { Text("发现新版本 v${pending.versionName}") },
            text = {
                Column {
                    if (pending.changelog.isNotBlank()) {
                        Text(pending.changelog, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                    }
                    Text(
                        if (pending.size > 0) "安装包 ${pending.size / 1024} KB" else "安装包大小未知",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (pending.force) Text("该版本为强制更新", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingUpdate = null
                    nav.navigate(Routes.UPDATE) { launchSingleTop = true }
                }) { Text("立即更新") }
            },
            dismissButton = if (pending.force) null else {
                {
                    Row {
                        TextButton(onClick = {
                            appScope.launch { updatePrefs.setSkipVersion(pending.versionCode) }
                            updateDismissed = true; pendingUpdate = null
                        }) { Text("跳过此版本") }
                        TextButton(onClick = { updateDismissed = true; pendingUpdate = null }) { Text("稍后") }
                    }
                }
            }
        )
    }
    val backEntry by nav.currentBackStackEntryAsState()
    val dest = backEntry?.destination; val showBar = dest?.route in items.map{it.route}
    // 服务端配置的“代次”：ServerSetupScreen 保存成功后 +1，设置页据此重读 api.mode
    // （NavHost 会重建设置页，但显式传参更可靠：恢复默认等原地变更也走同一刷新路径）
    var serverEpoch by remember { mutableStateOf(0) }
    val liquidGlass = liquidGlassEnabled()
    val hazeState = remember { HazeState() }
    val barShape = RoundedCornerShape(20.dp)
    // tab 顺序：首页(0) / 分类(1) / 我的(2)；非 tab 页面返回 -1
    fun tabIdx(route: String?): Int = when (route) { Routes.HOME -> 0; Routes.CATEGORIES -> 1; Routes.PROFILE -> 2; else -> -1 }

    // 悬浮导航栏（四角圆角、玻璃背景），作为浮层绘制在页面内容之上
    val navBar: @Composable BoxScope.() -> Unit = {
        // navigationBarsPadding 放在最外层：先让出系统手势区/三键栏的 inset，再固定 60dp 高度。
        // 若把 padding 写在 height 之后，inset 会从 60dp 里扣，栏被压扁（AUDIT-UI P0-2）
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 36.dp, end = 36.dp, top = 8.dp, bottom = 10.dp)
        ) {
            NavigationBar(
                modifier = Modifier.fillMaxWidth().height(60.dp).clip(barShape)
                    .then(if (liquidGlass) Modifier.hazeChild(hazeState, barShape, HazeMaterials.regular()) else Modifier.glassEdge(barShape)),
                containerColor = if (liquidGlass) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceVariant,
                // insets 已由外层 navigationBarsPadding 处理，这里保持清零，避免双重留白
                windowInsets = WindowInsets(0, 0, 0, 0)
            ) {
                items.forEach { item ->
                    val sel = dest?.hierarchy?.any{it.route==item.route} == true
                    NavigationBarItem(
                        selected = sel,
                        onClick = {
                            if (sel && item.route == Routes.HOME) {
                                // 已在首页，直接刷新（不通过 trigger 计数器）
                                homeVm.loadData(repo)
                            } else {
                                nav.navigate(item.route){popUpTo(nav.graph.findStartDestination().id){saveState=true};launchSingleTop=true;restoreState=true}
                            }
                        },
                        icon = {
                            // 选中时图标平滑放大，配合 M3 指示器滑动形成过渡动画
                            val iconScale by animateFloatAsState(targetValue = if (sel) 1.18f else 1f, animationSpec = tween(260), label = "navIconScale")
                            Icon(if(sel)item.sel else item.unsel, item.title, modifier = Modifier.scale(iconScale))
                        },
                        label = {Text(item.title,fontSize=12.sp,fontWeight=if(sel)FontWeight.Bold else FontWeight.Normal)},
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor=MaterialTheme.colorScheme.primary,
                            selectedTextColor=MaterialTheme.colorScheme.primary,
                            unselectedIconColor=MaterialTheme.colorScheme.onSurface.copy(alpha=0.72f),
                            unselectedTextColor=MaterialTheme.colorScheme.onSurface.copy(alpha=0.72f),
                            indicatorColor=MaterialTheme.colorScheme.primary.copy(alpha=0.20f)
                        )
                    )
                }
            }
        }
    }
    // ── 全站卡片徽标快照（收藏红心 + 下载状态）────────────────────────────────
    // 在 NavHost 之上 collect 一次，所有页面共享同一份快照：收藏/下载任一表变化 → 这里重发 →
    // provider 之下的卡片各自 O(1) 读取，不需要每页每卡查库。
    // remember(repo) 包住 Flow：Activity 级 repo 不会变，但换实例（极端情况）时重新订阅，
    // 避免拿到旧库的 Flow。initialValue 用空表 = 首帧“无徽标”，不会闪出错误状态。
    val badgeState by remember(repo) { repo.libraryBadges() }
        .collectAsStateWithLifecycle(initialValue = LibraryBadgeState())
    LibraryBadgesProvider(badgeState) {
    CompositionLocalProvider(LocalHazeState provides if (liquidGlass) hazeState else null) {
    Box(modifier = Modifier.fillMaxSize()) {
        // 用 Surface 提供整页背景色与内容色（onBackground），
        // 否则首页等无 Scaffold 的页面 LocalContentColor 默认为黑色，标题等文字会渲染成纯黑
        Surface(
            modifier = Modifier.fillMaxSize().then(if (liquidGlass) Modifier.haze(hazeState) else Modifier),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground
        ) {
        NavHost(
            nav, Routes.SPLASH, Modifier.fillMaxSize().statusBarsPadding(),
            // tab 之间按方向滑动（首页→分类向左、我的→首页向右）；进入/返回详情页时父页面保持不动
            enterTransition = {
                val f = tabIdx(initialState.destination.route); val t = tabIdx(targetState.destination.route)
                if (f >= 0 && t >= 0) (if (t > f) slideInHorizontally { it } else slideInHorizontally { -it }) + fadeIn()
                else slideInHorizontally { it } + fadeIn()
            },
            exitTransition = {
                val f = tabIdx(initialState.destination.route); val t = tabIdx(targetState.destination.route)
                if (f >= 0 && t >= 0) (if (t > f) slideOutHorizontally { -it } else slideOutHorizontally { it }) + fadeOut()
                else ExitTransition.None
            },
            popEnterTransition = {
                val f = tabIdx(initialState.destination.route); val t = tabIdx(targetState.destination.route)
                if (f >= 0 && t >= 0) (if (t > f) slideInHorizontally { it } else slideInHorizontally { -it }) + fadeIn()
                else EnterTransition.None
            },
            popExitTransition = {
                val f = tabIdx(initialState.destination.route); val t = tabIdx(targetState.destination.route)
                if (f >= 0 && t >= 0) (if (t > f) slideOutHorizontally { -it } else slideOutHorizontally { it }) + fadeOut()
                else slideOutHorizontally { it } + fadeOut()
            }
        ) {
            composable(Routes.SPLASH) {
                SplashScreen(prefs, repo, onReady = {
                    nav.navigate(Routes.HOME) { popUpTo(Routes.SPLASH) { inclusive = true } }
                })
            }
            composable(Routes.HOME) {
                HomeScreen(repo,
                    onSearch = {nav.navigate(Routes.search(it))},
                    onComicClick = {nav.navigate(Routes.comicDetail(it))},
                    onCategoryClick = {f,t,mode,sid->nav.navigate(Routes.catFilter(f,t,mode,sid))},
                    vm = homeVm
                )
            }
            composable(Routes.CATEGORIES) { CategoriesScreen(repo,{f,t->nav.navigate(Routes.catFilter(f,t))},{nav.navigate(Routes.comicDetail(it))}) }
            composable(Routes.PROFILE) { ProfileScreen(prefs,repo,{nav.navigate(Routes.FAVORITES)},{nav.navigate(Routes.TAGS_FAVORITES)},{nav.navigate(Routes.HISTORY)},{nav.navigate(Routes.TRASH)},{nav.navigate(Routes.BACKUP)},{nav.navigate(Routes.CLOUD_SYNC)},{nav.navigate(Routes.SETTINGS)},{nav.navigate(Routes.comicDetail(it))},{nav.navigate(Routes.DOWNLOADS)}) }
            composable(Routes.SEARCH, listOf(navArgument("query"){type=NavType.StringType;defaultValue=""})) { be -> SearchScreen(repo,be.arguments?.getString("query")?:"",{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
            composable(Routes.COMIC_DETAIL, listOf(navArgument("comicId"){type=NavType.StringType})) { be -> ComicDetailScreen(be.arguments?.getString("comicId")?:"",repo,{cid,aid->nav.navigate(Routes.comicReader(cid,aid))},{nav.popBackStack()},{id->nav.navigate(Routes.comicDetail(id))},{tag->nav.navigate(Routes.search(tag))}) }
            composable(Routes.COMIC_READER, listOf(navArgument("chapterId"){type=NavType.StringType},navArgument("comicId"){type=NavType.StringType})) { be -> ComicReaderScreen(be.arguments?.getString("chapterId")?:"",be.arguments?.getString("comicId")?:"",repo,{nav.popBackStack()}) }
            composable(Routes.CATEGORY_FILTER, listOf(navArgument("filter"){type=NavType.StringType},navArgument("title"){type=NavType.StringType},navArgument("mode"){type=NavType.StringType;defaultValue="filter"},navArgument("sid"){type=NavType.StringType;defaultValue=""})) { be -> CategoryFilterScreen(be.arguments?.getString("filter")?:"",be.arguments?.getString("title")?:"",be.arguments?.getString("mode")?:"filter",be.arguments?.getString("sid")?:"",repo,{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
            composable(Routes.FAVORITES) { FavoritesScreen(repo,{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
            composable(Routes.DOWNLOADS) { DownloadsScreen(repo,{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
            composable(Routes.TAGS_FAVORITES) { TagsFavoritesScreen(repo,{nav.popBackStack()}) }
            composable(Routes.HISTORY) { HistoryScreen(repo,{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
            composable(Routes.THEME) { ThemeSettingsScreen(prefs,{nav.popBackStack()}) }
            composable(Routes.SETTINGS) { SettingsScreen(prefs,repo,{nav.popBackStack()},{nav.navigate(Routes.CACHE_SETTINGS)},{nav.navigate(Routes.THEME)},onLocalCdnClick={nav.navigate(Routes.LOCAL_CDN)},onUpdateClick={nav.navigate(Routes.UPDATE)}) }
            composable(Routes.SETUP) { ServerSetupScreen(prefs, onSaved = { serverEpoch++ }, onBack = { nav.popBackStack() }) }
            composable(Routes.CACHE_SETTINGS) { CacheSettingsScreen(prefs,{nav.popBackStack()}) }
            composable(Routes.LOCAL_CDN) { com.baqian.jmcomic.ui.profile.LocalCdnScreen(prefs){nav.popBackStack()} }
            composable(Routes.UPDATE) { com.baqian.jmcomic.ui.profile.UpdateScreen({nav.popBackStack()}) }
            composable(Routes.BACKUP) { BackupScreen(repo,prefs,{nav.popBackStack()}) }
            composable(Routes.CLOUD_SYNC) { CloudSyncScreen(prefs,repo,{nav.popBackStack()}) }
            composable(Routes.TRASH) { TrashScreen(repo,{nav.navigate(Routes.comicDetail(it))},{nav.popBackStack()}) }
        }
        }
        if (showBar) navBar()
    }
    }
    }
}
