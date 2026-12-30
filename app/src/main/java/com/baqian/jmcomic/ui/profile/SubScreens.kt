package com.baqian.jmcomic.ui.profile

import android.widget.Toast
import com.baqian.jmcomic.api.LocalCdn
import com.baqian.jmcomic.api.LocalCdnInterceptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.ui.theme.CustomTheme
import java.util.UUID
import com.baqian.jmcomic.data.BackupManager
import com.baqian.jmcomic.data.local.CachedComic
import com.baqian.jmcomic.data.local.FavoriteFolderEntity
import com.baqian.jmcomic.data.local.FavoriteItemEntity
import com.baqian.jmcomic.data.repository.FavoritesRepository
import com.baqian.jmcomic.data.repository.TagCount
import com.baqian.jmcomic.ui.favorites.FavCell
import com.baqian.jmcomic.ui.favorites.FavManageMenu
import com.baqian.jmcomic.ui.favorites.FavMenuAction
import com.baqian.jmcomic.ui.favorites.FavoritesGrid
import com.baqian.jmcomic.ui.favorites.TagEditDialog
import com.baqian.jmcomic.ui.favorites.TagFilterSheet
import com.baqian.jmcomic.data.local.FavoriteTagEntity
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.local.TrashItem
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

/** 确保封面 URL 有效：若为空则用 imgHost 动态构建 */
/**
 * 封面地址归一：**一律按当前图片线路重建**，不再“http 开头就放行”。
 *
 * 库里的 cover 是收藏那一刻的绝对 URL；图片线路换过（42.194 → 本地 CDN → 官方 CDN）之后，
 * 旧 URL 指向已不存在的域名，卡片就永远转圈 —— 而详情页每次都从 /album 重新解析，所以
 * 出现「详情能看、收藏里看不到」。重建后 host 变化不再需要迁移数据。
 * 保留原 URL 上的 `?v=`（换封面后 update_at 会变，带 v 才能击穿缓存）。
 */
private fun ensureCover(cover: String, id: String): String {
    val imgHost = com.baqian.jmcomic.JMComicApp.instance.api.getImgHost().orEmpty().trimEnd('/')
    if (imgHost.isEmpty() || id.isEmpty()) return cover
    val base = "$imgHost/media/albums/${id}_3x4.jpg"
    val v = cover.substringAfter("?v=", "")
    return if (v.isNotEmpty()) "$base?v=$v" else base
}

/** 文件夹筛选 chip：单个 combinedClickable 同时支持点击（筛选）与长按（删除），避免嵌套点击冲突 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderChip(name: String, selected: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    Box(
        modifier = Modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            name,
            fontSize = 12.sp,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ===== FavoritesScreen（v1.1.1：文件树 + 标签 + 拖拽 + 管理菜单 + 筛选面板）=====

/** 长按菜单的锚点：哪一格 + 它在根坐标里的矩形 */
private data class FavMenuTarget(val cell: FavCell, val rect: Rect)

/**
 * 我的收藏。
 *
 * v1.1.1 的结构：
 *   顶栏  : 返回 / 标题（共 N 本）/ 模式切换（文件树 ⇄ 全部本子）/ 更多
 *   搜索栏: 本子号(纯数字或 jm 前缀) / 名称 / 作者 / 标签 + 筛选按钮
 *   路径行: 树模式且不在根时显示 🏠 我的收藏 › A › B，点任一级回该层
 *   网格  : 文件夹卡片（与 ComicCard 同尺寸）+ 本子卡片混排，长按可拖 / 原地长按弹菜单
 *
 * 统计口径：**文件夹不计入收藏数**。「共 N 本」永远只数 isFavorite 的本子（favs.size），
 * 文件夹卡片上的「N 本」是它自己直接包含的本子数（不含子文件夹），两者互不叠加 ——
 * 否则用户会觉得“数量对不上”（同一本既算进文件夹又算进总数）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun FavoritesScreen(
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // ── 滚动位置：按「视图上下文」分开记 ──
    // 之前全局只有一个 LazyGridState，导致进子文件夹后滚动会改掉父文件夹的位置，
    // 换搜索词也沿用上一个词的偏移、不会回到顶部。现在每个上下文各一份 state + 保存的偏移。
    // rememberSaveable：进详情页会离开组合，普通 remember 会被丢掉 → 返回时跳回顶部
    val scrollPositions = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { m -> m.map { "${it.key}\u0001${it.value.first}\u0001${it.value.second}" } },
            restore = { list ->
                androidx.compose.runtime.mutableStateMapOf<String, Pair<Int, Int>>().apply {
                    list.forEach { s ->
                        val p = s.split('\u0001')
                        if (p.size == 3) {
                            val i = p[1].toIntOrNull() ?: 0
                            val o = p[2].toIntOrNull() ?: 0
                            put(p[0], i to o)
                        }
                    }
                }
            }
        )
    ) { androidx.compose.runtime.mutableStateMapOf<String, Pair<Int, Int>>() }
    val favRepo = remember(repo) { FavoritesRepository(repo, context) }
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    val pathScroll = rememberScrollState()

    var treeMode by rememberSaveable { mutableStateOf(true) }
    var currentFolder by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var seeded by remember { mutableStateOf(false) }

    var folders by remember { mutableStateOf<List<FavoriteFolderEntity>>(emptyList()) }
    var favs by remember { mutableStateOf<List<CachedComic>>(emptyList()) }
    var items by remember { mutableStateOf<Map<String, FavoriteItemEntity>>(emptyMap()) }
    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var tagMap by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var tagStats by remember { mutableStateOf<List<TagCount>>(emptyList()) }
    var selectedTags by remember { mutableStateOf<Set<String>>(emptySet()) }

    // 视图上下文：搜索（词+标签）优先，其次全部本子，最后按文件夹
    val viewKey = when {
        query.isNotBlank() || selectedTags.isNotEmpty() ->
            "q:" + query.trim() + "|" + selectedTags.sorted().joinToString(",")
        !treeMode -> "all"
        else -> "folder:" + currentFolder
    }
    val gridState = remember(viewKey) {
        val saved = scrollPositions[viewKey]
        androidx.compose.foundation.lazy.grid.LazyGridState(saved?.first ?: 0, saved?.second ?: 0)
    }
    // 持续记录当前上下文的偏移；切走时最后一条就是下次恢复的位置
    LaunchedEffect(viewKey, gridState) {
        snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
            .collect { scrollPositions[viewKey] = it }
    }

    // ── 收藏封面 pin：本地 CDN 磁盘到水位淘汰时，这些封面不该被删 ──
    // 为什么不能只靠拦截器里的 X-Pin：图片走 Coil，命中磁盘缓存时**完全不发 HTTP**，
    // 老用户升级后封面早就缓存好了，拦截器根本没机会把它们标成 pinned。
    // 所以列表就绪后再补一次批量 /admin/pin（一次往返，进程内去重）。
    // 还没被本地 CDN 取过的封面会进服务端的 not_cached，pinAll 会撤销标记、
    // 下次进收藏页重试；而这一次的加载本身带 X-Pin，会直接把它 pin 上。
    val favIdsKey = remember(favs) { favs.joinToString(",") { it.id } }
    LaunchedEffect(favIdsKey) {
        if (favs.isEmpty() || !LocalCdnInterceptor.isAvailable()) return@LaunchedEffect
        val base = LocalCdnInterceptor.currentBase()
        if (base.isEmpty()) return@LaunchedEffect
        val ok = LocalCdn.pinAll(base, favs.map { "media/albums/${it.id}_3x4.jpg" })
        if (ok > 0) android.util.Log.i("FavoritesPin", "收藏封面已 pin $ok 张")
    }

    var showFilter by remember { mutableStateOf(false) }
    var menuTarget by remember { mutableStateOf<FavMenuTarget?>(null) }
    var containerOrigin by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(Size.Zero) }

    var newFolderParent by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<FavoriteFolderEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<FavoriteFolderEntity?>(null) }
    var tagEditTarget by remember { mutableStateOf<CachedComic?>(null) }
    var showMore by remember { mutableStateOf(false) }

    var batchMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var exportComics by remember { mutableStateOf<List<CachedComic>>(emptyList()) }
    var showSyncDialog by remember { mutableStateOf(false) }

    /** showSkeleton=false 用于拖拽/重排/标签这类“数据没大变”的刷新，避免每次落库都闪一遍骨架 */
    fun load(showSkeleton: Boolean = true) {
        scope.launch {
            if (showSkeleton) loading = true
            try {
                // 首次进入补齐数据：云同步 / 备份导入 / 老版本只会写 cached_comics，
                // 没有 favorite_items（位置）与 comic_tags（标签）行，树视图里会直接丢本子
                if (!seeded) {
                    favRepo.ensureAllItems()
                    favRepo.seedTagsFromFavorites()
                    seeded = true
                }
                folders = favRepo.allFolders()
                favs = repo.getLocalFavorites()
                items = favRepo.allItems().associateBy { it.comicId }
                counts = favRepo.directCounts()
                tagMap = favRepo.tagMap()
            } catch (_: Exception) {
            }
            loading = false
            // 当前文件夹被删掉后回根层：否则会停在一个不存在的目录里看着空白页发呆
            if (currentFolder.isNotEmpty() && folders.none { it.id == currentFolder }) currentFolder = ""
            // 标签统计：先给本地统计（离线/秒开），再尝试登录服聚合覆盖。
            // 反过来先等网络的话，无网时要空等 6~8s 才有内容。
            runCatching { tagStats = favRepo.localStats() }
            runCatching { tagStats = favRepo.tagStats() }
        }
    }

    // 导入：选 .zip，仅导入收藏（去重）
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val stream = context.contentResolver.openInputStream(uri) ?: return@launch
                val result = BackupManager.importFromZip(context, repo, stream, favoritesOnly = true)
                stream.close()
                Toast.makeText(context, "导入完成，新增 ${result.favoritesAdded} 本收藏", Toast.LENGTH_SHORT).show()
                load()
            } catch (e: Exception) {
                Toast.makeText(context, "导入失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 导出：把选中收藏保存为 .zip
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val entries = BackupManager.exportFavorites(context, repo, exportComics)
                val out = context.contentResolver.openOutputStream(uri) ?: return@launch
                BackupManager.writeZip(out, entries)
                out.close()
                Toast.makeText(context, "已导出 ${exportComics.size} 本收藏", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(Unit) { load() }

    // 返回键：在子文件夹里先回上级（顶栏的返回箭头仍然是“退出收藏页”）
    BackHandler(enabled = treeMode && currentFolder.isNotEmpty()) {
        currentFolder = folders.firstOrNull { it.id == currentFolder }?.parentId ?: ""
    }

    /** 面包屑：沿 parentId 往上走到根，最多 64 层防环 */
    val path: List<FavoriteFolderEntity> = remember(folders, currentFolder) {
        if (currentFolder.isEmpty()) return@remember emptyList()
        val byId = folders.associateBy { it.id }
        val out = ArrayList<FavoriteFolderEntity>()
        var id = currentFolder
        var guard = 0
        while (id.isNotEmpty() && guard++ < 64) {
            val f = byId[id] ?: break
            out.add(0, f)
            id = f.parentId
        }
        out
    }

    /** 某一层里的本子：先按 favorite_items.sortIndex，缺位置行的按收藏时间补在后面 */
    fun comicsIn(folderId: String, source: List<CachedComic>): List<CachedComic> {
        val byId = source.associateBy { it.id }
        val ordered = items.values.filter { it.folderId == folderId }
            .sortedBy { it.sortIndex }
            .mapNotNull { byId[it.comicId] }
        val seen = ordered.map { it.id }.toHashSet()
        val rest = source.filter {
            (items[it.id]?.folderId ?: it.favoriteFolder) == folderId && it.id !in seen
        }.sortedByDescending { it.addTime }
        return ordered + rest
    }

    val searching = query.isNotBlank() || selectedTags.isNotEmpty()

    /** 搜索匹配：本子号（纯数字 / jm 前缀）/ 名称 / 作者 / 标签 */
    fun matches(c: CachedComic): Boolean {
        val q = query.trim()
        if (q.isNotEmpty()) {
            val lower = q.lowercase()
            val num = lower.removePrefix("jm").trim()
            val idHit = num.isNotEmpty() && num.all { it.isDigit() } && (c.id == num || c.id.startsWith(num))
            val tagsOfComic = tagMap[c.id].orEmpty()
            val tagHit = tagsOfComic.any { it.lowercase().contains(lower) }
            if (!idHit && !c.name.lowercase().contains(lower) &&
                !c.author.lowercase().contains(lower) && !tagHit
            ) return false
        }
        // 多选标签用 AND：选「A+B」= 同时带这两个标签，符合“越筛越少”的直觉
        if (selectedTags.isNotEmpty() && !selectedTags.all { it in tagMap[c.id].orEmpty() }) return false
        return true
    }

    val cells: List<FavCell> = remember(treeMode, currentFolder, folders, favs, items, counts, tagMap, query, selectedTags) {
        if (searching || !treeMode) {
            // 搜索态 / 全部本子：无视层级，把全部收藏平铺（最新收藏在前）
            favs.sortedByDescending { it.addTime }
                .filter { matches(it) }
                .map { c -> FavCell.Comic(c.copy(cover = ensureCover(c.cover, c.id)), tagMap[c.id].orEmpty()) }
        } else {
            // 树模式：文件夹永远排在本子前面 —— 这样「拖到第 i 个本子位」的索引
            // 与 sortIndex 的取值范围一致，落点计算不会因为文件夹插在中间而偏移
            val folderCells = folders.filter { it.parentId == currentFolder }
                .sortedBy { it.sortOrder }
                .map { f ->
                    FavCell.Folder(
                        entity = f,
                        count = counts[f.id] ?: 0,
                        previews = comicsIn(f.id, favs).take(4).map { ensureCover(it.cover, it.id) }
                    )
                }
            val comicCells = comicsIn(currentFolder, favs)
                .filter { matches(it) }
                .map { c -> FavCell.Comic(c.copy(cover = ensureCover(c.cover, c.id)), tagMap[c.id].orEmpty()) }
            folderCells + comicCells
        }
    }

    // ───────────── 管理菜单的内容（原地长按弹出） ─────────────

    fun comicMenuActions(comic: CachedComic): List<FavMenuAction> {
        val here = items[comic.id]?.folderId ?: comic.favoriteFolder
        val choices = folders.filter { it.id != here }
            .sortedBy { it.name }
            .map { f ->
                FavMenuAction(f.name.ifBlank { "未命名文件夹" }, Icons.Filled.FolderOpen) {
                    scope.launch { favRepo.moveComicTo(comic.id, f.id, 0); load(false) }
                }
            }
        return listOf(
            FavMenuAction("移到最前", Icons.Filled.VerticalAlignTop) {
                scope.launch { favRepo.moveComicToFront(comic.id); load(false) }
            },
            FavMenuAction("管理标签", Icons.Filled.Label) { tagEditTarget = comic },
            FavMenuAction(
                "移入文件夹",
                Icons.Filled.FolderOpen,
                children = choices.ifEmpty {
                    // 没有可选目标时给一条不可点的提示，避免二级菜单空着弹出来
                    listOf(FavMenuAction("没有其它文件夹", Icons.Filled.FolderOpen, enabled = false))
                }
            ),
            FavMenuAction("取消收藏", Icons.Filled.Delete, danger = true) {
                scope.launch {
                    repo.moveFavoritesToTrash(listOf(comic.id))   // 复用原有回收站逻辑，可恢复
                    Toast.makeText(context, "已移入回收站", Toast.LENGTH_SHORT).show()
                    load(false)
                }
            }
        )
    }

    fun folderMenuActions(f: FavoriteFolderEntity): List<FavMenuAction> = listOf(
        FavMenuAction("重命名", Icons.Filled.Edit) { renameTarget = f },
        FavMenuAction("新建子文件夹", Icons.Filled.CreateNewFolder) { newFolderParent = f.id },
        FavMenuAction("删除文件夹", Icons.Filled.Delete, danger = true) { deleteTarget = f }
    )

    fun startSync() {
        if (!com.baqian.jmcomic.data.SyncManager.isSyncing) {
            com.baqian.jmcomic.data.SyncManager.startSync(repo) { load() }
        }
        showSyncDialog = true
    }

    CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { c ->
                    // 菜单定位用「容器原点 + 容器尺寸」：卡片矩形是根坐标，减掉原点即容器坐标，
                    // Popup 的 offset 又是相对父布局的，三者同一坐标系，不会因为状态栏高度差跑偏
                    containerOrigin = c.boundsInRoot().topLeft
                    containerSize = Size(c.size.width.toFloat(), c.size.height.toFloat())
                }
        ) {
            val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

            Scaffold(
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                topBar = {
                    TopAppBar(
                        windowInsets = WindowInsets(0, 0, 0, 0),
                        title = {
                            Column {
                                Text("我的收藏")
                                // 文件夹不计入收藏数：这里只数 isFavorite 的本子
                                Text(
                                    "共 ${favs.size} 本",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        scrollBehavior = scrollBehavior,
                        navigationIcon = {
                            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") }
                        },
                        actions = {
                            if (batchMode) {
                                TextButton(onClick = {
                                    exportComics = favs.filter { it.id in selectedIds }
                                    val date = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault())
                                        .format(java.util.Date())
                                    exportLauncher.launch("jmcomic_favorites_$date.zip")
                                }) { Text("导出") }
                                TextButton(onClick = {
                                    selectedIds = cells.filterIsInstance<FavCell.Comic>().map { it.entity.id }.toSet()
                                }) { Text("全选") }
                                TextButton(onClick = { showDeleteDialog = true }) {
                                    Text("删除 (${selectedIds.size})", color = MaterialTheme.colorScheme.error)
                                }
                                TextButton(onClick = { batchMode = false; selectedIds = emptySet() }) { Text("取消") }
                            } else {
                                // 模式切换：文件树 ⇄ 全部本子（平铺，不分文件夹）
                                IconButton(onClick = { treeMode = !treeMode; currentFolder = "" }) {
                                    Icon(
                                        if (treeMode) Icons.Filled.GridView else Icons.Filled.AccountTree,
                                        if (treeMode) "平铺全部本子" else "文件树视图"
                                    )
                                }
                                IconButton(onClick = { showMore = true }) {
                                    Icon(Icons.Filled.MoreVert, "更多")
                                }
                                DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                                    DropdownMenuItem(
                                        text = { Text("新建文件夹") },
                                        leadingIcon = { Icon(Icons.Filled.CreateNewFolder, null) },
                                        onClick = { showMore = false; newFolderParent = currentFolder }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("导入收藏") },
                                        leadingIcon = { Icon(Icons.Filled.FileOpen, null) },
                                        onClick = { showMore = false; importLauncher.launch(arrayOf("application/zip")) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("同步收藏") },
                                        leadingIcon = { Icon(Icons.Filled.CloudSync, null) },
                                        onClick = { showMore = false; startSync() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("批量管理") },
                                        leadingIcon = { Icon(Icons.Filled.CheckCircle, null) },
                                        onClick = { showMore = false; batchMode = true }
                                    )
                                }
                            }
                        }
                    )
                }
            ) { padding ->
                Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                    // 搜索栏 + 筛选按钮（v1.1.1 用筛选面板替换了原来那排行筛选标签）
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SearchBar(
                            query = query,
                            onQueryChange = { query = it },
                            onSearch = {},
                            modifier = Modifier.weight(1f),
                            placeholder = "本子号 / 名称 / 作者 / 标签"
                        )
                        Spacer(Modifier.width(2.dp))
                        IconButton(onClick = { showFilter = true }) {
                            BadgedBox(badge = {
                                if (selectedTags.isNotEmpty()) Badge { Text("${selectedTags.size}") }
                            }) {
                                Icon(Icons.Filled.FilterList, "标签筛选")
                            }
                        }
                    }

                    // 路径行：仅树模式且不在根
                    if (treeMode && path.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(pathScroll)
                                .padding(horizontal = 12.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "🏠 我的收藏",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { currentFolder = "" }
                            )
                            path.forEach { f ->
                                Text(
                                    " › ",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                val last = f.id == currentFolder
                                Text(
                                    f.name.ifBlank { "未命名" },
                                    fontSize = 12.sp,
                                    color = if (last) MaterialTheme.colorScheme.onSurface
                                    else MaterialTheme.colorScheme.primary,
                                    fontWeight = if (last) FontWeight.Medium else FontWeight.Normal,
                                    modifier = Modifier.clickable { currentFolder = f.id }
                                )
                            }
                        }
                    }

                    when {
                        loading -> SkeletonGrid(
                            count = 9,
                            columns = 3,
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                        )

                        cells.isEmpty() -> Box(modifier = Modifier.weight(1f)) {
                            EmptyState(
                                when {
                                    searching -> "无匹配结果"
                                    treeMode && currentFolder.isNotEmpty() -> "这个文件夹还是空的"
                                    else -> "暂无收藏"
                                }
                            )
                        }

                        else -> FavoritesGrid(
                            cells = cells,
                            gridState = gridState,
                            selectionMode = batchMode,
                            selectedIds = selectedIds,
                            // 不传 imageLoader：用全局单例（cache_cover），与详情页/首页共享缓存
                            contentPadding = PaddingValues(bottom = 96.dp),
                            onComicClick = { comic ->
                                if (batchMode) {
                                    selectedIds = if (comic.id in selectedIds) selectedIds - comic.id
                                    else selectedIds + comic.id
                                } else {
                                    onComicClick(comic.id)
                                }
                            },
                            onFolderClick = { f -> currentFolder = f.id },
                            onLongPressMenu = { cell, rect -> menuTarget = FavMenuTarget(cell, rect) },
                            onMoveIntoFolder = { comicId, folderId ->
                                scope.launch { favRepo.moveComicTo(comicId, folderId, 0); load(false) }
                            },
                            onReorder = { comicId, index ->
                                // 只有树模式（且不是搜索态）才有意义：那里的顺序就是 sortIndex
                                if (treeMode && !searching) {
                                    scope.launch { favRepo.moveComicTo(comicId, currentFolder, index); load(false) }
                                }
                            },
                            dragEnabled = treeMode && !searching,
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                        )
                    }
                }
            }

            // 管理菜单：Popup 必须是上面这个 Box 的子节点，坐标系才和 anchor 一致
            val target = menuTarget
            if (target != null) {
                FavManageMenu(
                    anchor = target.rect.translate(-containerOrigin.x, -containerOrigin.y),
                    containerSize = containerSize,
                    actions = when (val cell = target.cell) {
                        is FavCell.Comic -> comicMenuActions(cell.entity)
                        is FavCell.Folder -> folderMenuActions(cell.entity)
                    },
                    onDismiss = { menuTarget = null }
                )
            }

            // 右下角按钮组：回到顶部 + 重加载失败封面
            BottomRightButtons(
                showBackToTop = gridState.firstVisibleItemIndex > 0 &&
                    !com.baqian.jmcomic.data.SyncManager.isSyncing,
                onBackToTop = { scope.launch { gridState.animateScrollToItem(0) } },
                onReloadCovers = { coverReloadSignal.intValue++ }
            )

            // 同步进度 / 完成提示 / 同步中浮动按钮（沿用原有交互）
            if (showSyncDialog && com.baqian.jmcomic.data.SyncManager.isSyncing) {
                AlertDialog(
                    onDismissRequest = { showSyncDialog = false },
                    title = { Text("正在同步收藏") },
                    text = {
                        Column {
                            Text("已同步 ${com.baqian.jmcomic.data.SyncManager.totalSynced} 条，当前第 ${com.baqian.jmcomic.data.SyncManager.currentPage} 页")
                            Spacer(modifier = Modifier.height(8.dp))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    },
                    confirmButton = { TextButton(onClick = { showSyncDialog = false }) { Text("后台运行") } }
                )
            }

            if (com.baqian.jmcomic.data.SyncManager.showDoneToast) {
                LaunchedEffect(Unit) {
                    com.baqian.jmcomic.data.SyncManager.dismissToast()
                    load()
                }
                AlertDialog(
                    onDismissRequest = { com.baqian.jmcomic.data.SyncManager.dismissToast() },
                    title = { Text("同步完成") },
                    text = { Text("共同步 ${com.baqian.jmcomic.data.SyncManager.totalSynced} 条收藏") },
                    confirmButton = {
                        TextButton(onClick = { com.baqian.jmcomic.data.SyncManager.dismissToast() }) { Text("确定") }
                    }
                )
            }

            if (com.baqian.jmcomic.data.SyncManager.isSyncing && !showSyncDialog) {
                FloatingActionButton(
                    onClick = { showSyncDialog = true },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).size(48.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Icon(Icons.Filled.CloudSync, "同步中", modifier = Modifier.size(24.dp))
                }
            }
        }
    }

    // ───────────── 标签筛选面板 ─────────────
    if (showFilter) {
        TagFilterSheet(
            stats = tagStats,
            selected = selectedTags,
            onToggle = { t ->
                selectedTags = if (t in selectedTags) selectedTags - t else selectedTags + t
            },
            onClearAll = { selectedTags = emptySet() },
            onDismiss = { showFilter = false }
        )
    }

    // ───────────── 新建文件夹 / 子文件夹 ─────────────
    val newParent = newFolderParent
    if (newParent != null) {
        var name by remember(newParent) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { newFolderParent = null },
            title = { Text(if (newParent.isEmpty()) "新建文件夹" else "新建子文件夹") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = name.trim()
                    if (n.isNotEmpty()) {
                        newFolderParent = null
                        scope.launch { favRepo.createFolder(n, newParent); load(false) }
                    }
                }) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { newFolderParent = null }) { Text("取消") } }
        )
    }

    // ───────────── 重命名文件夹 ─────────────
    val renaming = renameTarget
    if (renaming != null) {
        var name by remember(renaming.id) { mutableStateOf(renaming.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名文件夹") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = name.trim()
                    renameTarget = null
                    if (n.isNotEmpty()) scope.launch { favRepo.renameFolder(renaming.id, n); load(false) }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } }
        )
    }

    // ───────────── 删除文件夹（两种口径） ─────────────
    val deleting = deleteTarget
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除文件夹") },
            text = {
                Column {
                    Text("「${deleting.name.ifBlank { "未命名文件夹" }}」里的子文件夹会上移到上一层。")
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "默认只删这个文件夹，里面的本子上移到上一层；要让本子一起进回收站，点下面的红字。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = {
                        deleteTarget = null
                        if (currentFolder == deleting.id) currentFolder = deleting.parentId
                        scope.launch { favRepo.deleteFolder(deleting.id, comicsToTrash = true); load(false) }
                    }) { Text("文件夹与本子一起删（进回收站）", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    if (currentFolder == deleting.id) currentFolder = deleting.parentId
                    scope.launch { favRepo.deleteFolder(deleting.id, comicsToTrash = false); load(false) }
                }) { Text("仅删除文件夹") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } }
        )
    }

    // ───────────── 管理标签 ─────────────
    val tagEditing = tagEditTarget
    if (tagEditing != null) {
        TagEditDialog(
            comicName = tagEditing.name,
            tags = tagMap[tagEditing.id].orEmpty(),
            suggestions = tagStats.map { it.tag },
            onAdd = { t -> scope.launch { favRepo.upsertTags(tagEditing.id, listOf(t), "custom"); load(false) } },
            onRemove = { t -> scope.launch { favRepo.deleteTag(tagEditing.id, t); load(false) } },
            onDismiss = { tagEditTarget = null }
        )
    }

    // ───────────── 批量删除确认 ─────────────
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除选中") },
            text = { Text("确定删除选中的 ${selectedIds.size} 本？将移入回收站。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    val ids = selectedIds.toList()
                    selectedIds = emptySet(); batchMode = false
                    scope.launch { repo.moveFavoritesToTrash(ids); load() }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } }
        )
    }
}

// ===== TrashScreen（回收站，类似收藏页：预览卡片 + 文件夹分类 + 批量恢复/彻底删除）=====
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    var trashItems by remember { mutableStateOf<List<TrashItem>>(emptyList()) }
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var batchMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showEmptyConfirm by remember { mutableStateOf(false) }

    fun load() {
        scope.launch {
            loading = true
            try {
                trashItems = repo.getTrash()
            } catch (_: Exception) {}
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }

    // 文件夹分类直接取自回收项删除时的快照（folderName），不依赖当前文件夹表，动态生成
    val trashFolders = remember(trashItems) {
        trashItems.filter { it.favoriteFolder.isNotEmpty() }
            .distinctBy { it.favoriteFolder }
            .map { it.favoriteFolder to it.folderName.ifEmpty { it.favoriteFolder } }
    }
    val shown = remember(trashItems, selectedFolder) {
        if (selectedFolder == null) trashItems else trashItems.filter { it.favoriteFolder == selectedFolder }
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("回收站") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                actions = {
                    if (batchMode) {
                        TextButton(onClick = {
                            val ids = selectedIds.toList()
                            selectedIds = emptySet(); batchMode = false
                            scope.launch { repo.restoreFromTrash(ids); load() }
                        }) { Text("恢复 (${selectedIds.size})") }
                        TextButton(onClick = { showDeleteConfirm = true }) {
                            Text("彻底删除 (${selectedIds.size})", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = { selectedIds = shown.map { it.id }.toSet() }) { Text("全选") }
                    } else if (trashItems.isNotEmpty()) {
                        IconButton(onClick = { showEmptyConfirm = true }) { Icon(Icons.Filled.DeleteSweep, "清空回收站") }
                    }
                    TextButton(onClick = { if (batchMode) selectedIds = emptySet(); batchMode = !batchMode }) {
                        Text(if (batchMode) "取消" else "批量")
                    }
                }
            )
        }
    ) { padding ->
        CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (trashFolders.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        FilterChip(selected = selectedFolder == null, onClick = { selectedFolder = null }, label = { Text("全部", fontSize = 12.sp) })
                    }
                    items(trashFolders) { (fid, fname) ->
                        FilterChip(
                            selected = selectedFolder == fid,
                            onClick = { selectedFolder = if (selectedFolder == fid) null else fid },
                            label = { Text(fname, fontSize = 12.sp) }
                        )
                    }
                }
            }

            if (loading) {
                // 加载中：卡片骨架（列数与回收站网格一致），不显示空态
                SkeletonGrid(
                    count = 9,
                    columns = 3,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                )
            } else if (shown.isEmpty()) {
                EmptyState("回收站为空")
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = gridState,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    // 底部留白 96dp：避开悬浮底部导航栏（同上）
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    items(shown.size) { i ->
                        val t = shown[i]
                        Box {
                            ComicCard(
                                comic = ComicItem(t.id, t.name, t.author, t.tags, cover = ensureCover(t.cover, t.id)),
                                onClick = {
                                    if (batchMode) selectedIds = if (t.id in selectedIds) selectedIds - t.id else selectedIds + t.id
                                    else onComicClick(t.id)
                                },
                            )
                            if (batchMode && t.id in selectedIds) {
                                Icon(
                                    Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp)
                                )
                            }
                        }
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
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("彻底删除") },
            text = { Text("确定彻底删除选中的 ${selectedIds.size} 本？此操作不可撤销。") },
            confirmButton = { TextButton(onClick = {
                showDeleteConfirm = false
                val ids = selectedIds.toList()
                selectedIds = emptySet(); batchMode = false
                scope.launch { repo.deleteTrashPermanently(ids); load() }
            }) { Text("彻底删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") } }
        )
    }
    if (showEmptyConfirm) {
        AlertDialog(
            onDismissRequest = { showEmptyConfirm = false },
            title = { Text("清空回收站") },
            text = { Text("确定彻底删除回收站中的全部内容？此操作不可撤销。") },
            confirmButton = { TextButton(onClick = {
                showEmptyConfirm = false
                scope.launch { repo.emptyTrash(); load() }
            }) { Text("确认清空", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { showEmptyConfirm = false }) { Text("取消") } }
        )
    }
}

// ===== TagsFavoritesScreen =====
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TagsFavoritesScreen(
    repo: DataRepository,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var tags by remember { mutableStateOf<List<FavoriteTagEntity>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var showAddDialog by remember { mutableStateOf(false) }
    var batchMode by remember { mutableStateOf(false) }
    var selectedFvs by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun load() {
        scope.launch {
            loading = true
            try { tags = repo.getLocalTagsFavorite() } catch (_: Exception) {}
            loading = false
        }
    }

    LaunchedEffect(Unit) { load() }

    if (showAddDialog) {
        AddTagDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name, fv ->
                scope.launch { repo.addTagFavorite(name, fv); load() }
                showAddDialog = false
            }
        )
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("标签收藏") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                actions = {
                    if (batchMode) {
                        TextButton(onClick = {
                            scope.launch { repo.removeTags(selectedFvs.toList()); selectedFvs = emptySet(); batchMode = false; load() }
                        }) { Text("删除 (${selectedFvs.size})", color = MaterialTheme.colorScheme.error) }
                    }
                    TextButton(onClick = { if (batchMode) { selectedFvs = emptySet() }; batchMode = !batchMode }) {
                        Text(if (batchMode) "取消" else "批量")
                    }
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Filled.Add, "添加标签")
                    }
                }
            )
        }
    ) { padding ->
        if (loading) {
            // 加载中：整行块骨架（与标签卡片行高对齐）
            Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                SkeletonBlockGrid(count = 8, columns = 1, itemHeight = 52.dp)
            }
        } else if (tags.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                EmptyState("暂无标签收藏")
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                // 底部留白 96dp：最后一条不被悬浮导航栏遮住（只加底部）
                contentPadding = PaddingValues(bottom = 96.dp)
            ) {
                items(tags) { tag ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (batchMode) {
                                Checkbox(
                                    checked = tag.filterVal in selectedFvs,
                                    onCheckedChange = { checked ->
                                        selectedFvs = if (checked) selectedFvs + tag.filterVal else selectedFvs - tag.filterVal
                                    }
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(tag.name, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                Text("filter_val: ${tag.filterVal}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!batchMode) {
                                IconButton(onClick = {
                                    scope.launch { repo.removeTags(listOf(tag.filterVal)); load() }
                                }) {
                                    Icon(Icons.Filled.Delete, "删除", tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddTagDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var filterVal by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加标签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("标签名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = filterVal,
                    onValueChange = { filterVal = it },
                    label = { Text("filter_val") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank() && filterVal.isNotBlank()) onConfirm(name.trim(), filterVal.trim()) },
                enabled = name.isNotBlank() && filterVal.isNotBlank()
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

// ===== HistoryScreen =====
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<List<com.baqian.jmcomic.data.local.WatchHistory>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        try { history = repo.getWatchHistory() } catch (_: Exception) {}
        loading = false
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("观看历史") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                actions = {
                    if (history.isNotEmpty()) {
                        TextButton(onClick = {
                            scope.launch { repo.clearWatchHistory(); history = emptyList() }
                        }) { Text("清空", color = MaterialTheme.colorScheme.error) }
                    }
                }
            )
        }
    ) { padding ->
        if (loading) {
            // 加载中：缩略图行骨架（60x80 + 两行文字，与历史条目对齐）
            Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                SkeletonListRows(count = 8)
            }
        } else if (history.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                EmptyState("暂无观看历史")
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                // 底部从 12dp 加到 96dp（60 悬浮栏 + 10 边距 + 26 呼吸），其余三边保持 12dp
                contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(history, key = { it.comicId }) { h ->
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onComicClick(h.comicId) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            // 缩略图 + 左下角徽标（v1.2.5）：历史行是手写行、不走 ComicCard，
                            // 所以徽标要在这里单叠一层。Box 只是给徽标提供对齐参照系，
                            // 不给尺寸 —— 尺寸仍由 AsyncImage 的 60×80 决定，几何零变化。
                            // 缩略图小，内边距用 3dp（卡片是 4dp）。
                            Box {
                                coil.compose.AsyncImage(
                                    model = ensureCover(h.cover, h.comicId),
                                    contentDescription = null,
                                    modifier = Modifier.width(60.dp).height(80.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp)),
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                                )
                                ComicBadgeChips(
                                    badges = cardBadges(h.comicId, LocalLibraryBadges.current),
                                    modifier = Modifier.align(Alignment.BottomStart).padding(3.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(h.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                if (h.author.isNotBlank()) Text(h.author, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                Text(
                                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(h.viewTime)),
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ===== ThemeSettingsScreen =====
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeSettingsScreen(
    prefs: PreferenceManager,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val currentTheme by prefs.theme.collectAsState(initial = "dark")
    val liquidGlass by prefs.liquidGlass.collectAsState(initial = false)
    val customThemes by prefs.customThemes.collectAsState(initial = emptyList())
    // 编辑器状态：showEditor 控制显隐，editing 为 null 表示新建模板
    var showEditor by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CustomTheme?>(null) }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("主题设置") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(12.dp).verticalScroll(rememberScrollState())) {
            Text("选择主题模式", fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 12.dp))

            Card(
                modifier = Modifier.fillMaxWidth().clickable { scope.launch { prefs.setTheme("system") } },
                colors = CardDefaults.cardColors(containerColor = if (currentTheme == "system") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = currentTheme == "system", onClick = { scope.launch { prefs.setTheme("system") } })
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text("跟随系统", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("自动检测系统深浅色", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Card(
                modifier = Modifier.fillMaxWidth().clickable { scope.launch { prefs.setTheme("dark") } },
                colors = CardDefaults.cardColors(containerColor = if (currentTheme == "dark") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = currentTheme == "dark", onClick = { scope.launch { prefs.setTheme("dark") } })
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text("深色模式", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("使用深色主题", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Card(
                modifier = Modifier.fillMaxWidth().clickable { scope.launch { prefs.setTheme("light") } },
                colors = CardDefaults.cardColors(containerColor = if (currentTheme == "light") MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = currentTheme == "light", onClick = { scope.launch { prefs.setTheme("light") } })
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text("浅色模式", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("使用浅色主题", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("液态玻璃", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("卡片、顶栏、底栏、按钮等使用玻璃（高斯模糊）样式", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(checked = liquidGlass, onCheckedChange = { e -> scope.launch { prefs.setLiquidGlass(e) } })
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "开启会导致手机电量消耗增快、温度升高",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 4.dp)
            )

            Spacer(modifier = Modifier.height(20.dp))

            // ===== 自定义主题区块 =====
            Text("自定义主题", fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 12.dp))

            customThemes.forEach { t ->
                val selected = currentTheme == t.id
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                        .border(if (selected) 2.dp else 0.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                        .clickable { scope.launch { prefs.setTheme(t.id) } },
                    colors = CardDefaults.cardColors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(t.name, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Spacer(modifier = Modifier.height(6.dp))
                            // 一排小色块预览
                            Row {
                                listOf(t.background, t.surface, t.surfaceVariant, t.primary, t.secondary, t.accent).forEach { c ->
                                    Box(modifier = Modifier.size(18.dp).clip(RoundedCornerShape(4.dp)).background(Color(c)).border(0.5.dp, Color.Gray, RoundedCornerShape(4.dp)))
                                    Spacer(modifier = Modifier.width(4.dp))
                                }
                            }
                        }
                        IconButton(onClick = { editing = t; showEditor = true }) { Icon(Icons.Filled.Edit, "编辑") }
                        IconButton(onClick = {
                            scope.launch {
                                val newList = customThemes.filter { it.id != t.id }
                                prefs.setCustomThemes(newList)
                                if (currentTheme == t.id) prefs.setTheme("dark")  // 删的是当前选中则回退深色
                            }
                        }) { Icon(Icons.Filled.Delete, "删除") }
                    }
                }
            }

            OutlinedButton(
                onClick = { editing = null; showEditor = true },
                modifier = Modifier.fillMaxWidth()
            ) { Icon(Icons.Filled.Add, "新建"); Spacer(modifier = Modifier.width(6.dp)); Text("新建主题") }
        }
    }

    // ===== 主题编辑器全屏覆盖层 =====
    if (showEditor) {
        ThemeEditorOverlay(
            initial = editing,
            onCancel = { showEditor = false },
            onSave = { theme ->
                scope.launch {
                    val newList = customThemes.filter { it.id != theme.id } + theme
                    prefs.setCustomThemes(newList)
                    if (editing == null) prefs.setTheme(theme.id)  // 新建则选中
                    showEditor = false
                }
            }
        )
    }
    }
}

// 主题编辑器：名称 + 深色底开关 + 9 个颜色行，全屏覆盖层
@Composable
private fun ThemeEditorOverlay(initial: CustomTheme?, onCancel: () -> Unit, onSave: (CustomTheme) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var dark by remember { mutableStateOf(initial?.dark ?: true) }
    var background by remember { mutableStateOf(initial?.background ?: 0xFF12151C) }
    var surface by remember { mutableStateOf(initial?.surface ?: 0xFF1A1E26) }
    var surfaceVariant by remember { mutableStateOf(initial?.surfaceVariant ?: 0xFF262C37) }
    var onBackground by remember { mutableStateOf(initial?.onBackground ?: 0xFFE8EAF2) }
    var onSurface by remember { mutableStateOf(initial?.onSurface ?: 0xFFE8EAF2) }
    var onSurfaceVariant by remember { mutableStateOf(initial?.onSurfaceVariant ?: 0xFFA2AABD) }
    var primary by remember { mutableStateOf(initial?.primary ?: 0xFF6FA8FF) }
    var secondary by remember { mutableStateOf(initial?.secondary ?: 0xFF9DBEFF) }
    var accent by remember { mutableStateOf(initial?.accent ?: 0xFFF0699B) }
    // 当前正在调色的目标：null 表示未打开调色对话框
    var picking by remember { mutableStateOf<((Long) -> Unit)?>(null) }
    var pickInitial by remember { mutableStateOf(0L) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(if (initial == null) "新建主题" else "编辑主题", fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("主题名称") }, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("深色底", fontSize = 15.sp, modifier = Modifier.weight(1f))
                Switch(checked = dark, onCheckedChange = { dark = it })
            }
            Spacer(modifier = Modifier.height(12.dp))

            @Composable
            fun colorRow(label: String, value: Long, onEdit: (Long) -> Unit) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { pickInitial = value; onEdit(value) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Box(modifier = Modifier.size(32.dp).clip(RoundedCornerShape(6.dp)).background(Color(value)).border(0.5.dp, Color.Gray, RoundedCornerShape(6.dp)))
                }
            }
            // 各颜色行：点击后记录 setter 并打开调色对话框
            colorRow("背景", background) { pickInitial = it; picking = { v -> background = v } }
            colorRow("表面", surface) { picking = { v -> surface = v } }
            colorRow("表面变体", surfaceVariant) { picking = { v -> surfaceVariant = v } }
            colorRow("背景文字", onBackground) { picking = { v -> onBackground = v } }
            colorRow("表面文字", onSurface) { picking = { v -> onSurface = v } }
            colorRow("次要文字", onSurfaceVariant) { picking = { v -> onSurfaceVariant = v } }
            colorRow("主色", primary) { picking = { v -> primary = v } }
            colorRow("次色", secondary) { picking = { v -> secondary = v } }
            colorRow("强调色", accent) { picking = { v -> accent = v } }

            Spacer(modifier = Modifier.height(20.dp))
            Row {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("取消") }
                Spacer(modifier = Modifier.width(12.dp))
                Button(onClick = {
                    val theme = CustomTheme(
                        id = initial?.id ?: UUID.randomUUID().toString(),
                        name = name.ifBlank { "自定义主题" },
                        dark = dark,
                        background = background, surface = surface, surfaceVariant = surfaceVariant,
                        onBackground = onBackground, onSurface = onSurface, onSurfaceVariant = onSurfaceVariant,
                        primary = primary, secondary = secondary, accent = accent
                    )
                    onSave(theme)
                }, modifier = Modifier.weight(1f)) { Text("保存") }
            }
        }
    }

    // 调色对话框
    picking?.let { setter ->
        ColorPickerDialog(
            initial = pickInitial,
            onPick = { v -> setter(v); picking = null },
            onDismiss = { picking = null }
        )
    }
}

// 调色对话框：R/G/B 三滑杆 + 预览 + 十六进制
@Composable
private fun ColorPickerDialog(initial: Long, onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    var r by remember { mutableStateOf(((initial shr 16) and 0xFF).toInt()) }
    var g by remember { mutableStateOf(((initial shr 8) and 0xFF).toInt()) }
    var b by remember { mutableStateOf((initial and 0xFF).toInt()) }
    val preview = Color(r, g, b)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择颜色") },
        text = {
            Column {
                Box(modifier = Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(8.dp)).background(preview).border(0.5.dp, Color.Gray, RoundedCornerShape(8.dp)))
                Spacer(modifier = Modifier.height(8.dp))
                Text("#%02X%02X%02X".format(r, g, b), fontSize = 13.sp)
                Spacer(modifier = Modifier.height(8.dp))
                Text("R $r", fontSize = 12.sp); Slider(value = r.toFloat(), onValueChange = { r = it.toInt() }, valueRange = 0f..255f)
                Text("G $g", fontSize = 12.sp); Slider(value = g.toFloat(), onValueChange = { g = it.toInt() }, valueRange = 0f..255f)
                Text("B $b", fontSize = 12.sp); Slider(value = b.toFloat(), onValueChange = { b = it.toInt() }, valueRange = 0f..255f)
            }
        },
        confirmButton = { TextButton(onClick = { onPick(0xFF000000 or ((r.toLong() and 0xFF) shl 16) or ((g.toLong() and 0xFF) shl 8) or (b.toLong() and 0xFF)) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
