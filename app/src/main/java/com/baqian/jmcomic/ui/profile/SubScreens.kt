package com.baqian.jmcomic.ui.profile

import android.widget.Toast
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
import com.baqian.jmcomic.data.local.FavoriteTagEntity
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.local.TrashItem
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

/** 确保封面 URL 有效：若为空则用 imgHost 动态构建 */
private fun ensureCover(cover: String, id: String): String {
    if (cover.startsWith("http")) return cover
    val imgHost = com.baqian.jmcomic.JMComicApp.instance.api.getImgHost()
    return if (!imgHost.isNullOrEmpty() && id.isNotEmpty()) "$imgHost/media/albums/${id}_3x4.jpg" else cover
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

// ===== FavoritesScreen =====
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FavoritesScreen(
    repo: DataRepository,
    onComicClick: (String) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val coverReloadSignal = remember { mutableIntStateOf(0) }
    var favorites by remember { mutableStateOf<List<CachedComic>>(emptyList()) }
    var folders by remember { mutableStateOf<List<FavoriteFolderEntity>>(emptyList()) }
    var selectedFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var batchMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sortDesc by rememberSaveable { mutableStateOf(true) }  // true=最新在前(DESC), false=最早在前(ASC)
    var longPressTarget by remember { mutableStateOf<CachedComic?>(null) }
    var showSyncDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var folderToDelete by remember { mutableStateOf<FavoriteFolderEntity?>(null) }
    var exportComics by remember { mutableStateOf<List<CachedComic>>(emptyList()) }

    val context = LocalContext.current

    fun load() {
        scope.launch {
            loading = true
            try {
                favorites = when {
                    searchQuery.isNotBlank() -> repo.searchLocalFavorites(searchQuery.trim())
                    selectedFolder != null -> repo.getLocalFavoritesByFolder(selectedFolder!!, sortDesc)
                    else -> repo.getLocalFavorites(sortDesc)
                }
                folders = repo.getFolders()
            } catch (_: Exception) {}
            loading = false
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
    LaunchedEffect(selectedFolder, searchQuery, sortDesc) { load() }

    // 长按操作弹窗
    if (longPressTarget != null) {
        AlertDialog(
            onDismissRequest = { longPressTarget = null },
            title = { Text(longPressTarget!!.name, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
            text = {
                Column {
                    TextButton(onClick = {
                        scope.launch { repo.pinComic(longPressTarget!!.id); longPressTarget = null; load() }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.PushPin, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (longPressTarget!!.isPinned) "取消置顶" else "置顶")
                    }
                    TextButton(onClick = {
                        scope.launch { repo.moveToFront(longPressTarget!!.id); longPressTarget = null; load() }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.VerticalAlignTop, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("移到最前")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { longPressTarget = null }) { Text("取消") } }
        )
    }

    CompositionLocalProvider(LocalCoverReloadSignal provides coverReloadSignal) {
    Box(modifier = Modifier.fillMaxSize()) {
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("我的收藏") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                actions = {
                    if (!batchMode) {
                        // 导入收藏
                        IconButton(onClick = { importLauncher.launch(arrayOf("application/zip")) }) {
                            Icon(Icons.Filled.FileOpen, "导入收藏")
                        }
                        // 云端同步
                        IconButton(onClick = {
                            if (!com.baqian.jmcomic.data.SyncManager.isSyncing) {
                                com.baqian.jmcomic.data.SyncManager.startSync(repo) { load() }
                                showSyncDialog = true
                            } else {
                                showSyncDialog = true
                            }
                        }) {
                            Icon(Icons.Filled.CloudSync, "同步收藏")
                        }
                    }
                    if (batchMode) {
                        // 导出选中
                        TextButton(onClick = {
                            exportComics = favorites.filter { it.id in selectedIds }
                            val date = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault()).format(java.util.Date())
                            exportLauncher.launch("jmcomic_favorites_$date.zip")
                        }) { Text("导出") }
                        // 全选
                        TextButton(onClick = { selectedIds = favorites.map { it.id }.toSet() }) { Text("全选") }
                        // 删除选中（移入回收站）
                        TextButton(onClick = { showDeleteDialog = true }) {
                            Text("删除 (${selectedIds.size})", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { if (batchMode) { selectedIds = emptySet() }; batchMode = !batchMode }) {
                        Text(if (batchMode) "取消" else "批量")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            SearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                onSearch = {},
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                placeholder = "搜索收藏..."
            )

            // 排序选择
            Row(
                modifier = Modifier.padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(selected = sortDesc, onClick = { sortDesc = true }, label = { Text("最新收藏", fontSize = 12.sp) })
                FilterChip(selected = !sortDesc, onClick = { sortDesc = false }, label = { Text("最早收藏", fontSize = 12.sp) })
            }

            if (folders.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.height(40.dp).padding(bottom = 8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        FolderChip(name = "全部", selected = selectedFolder == null, onClick = { selectedFolder = null })
                    }
                    items(folders) { folder ->
                        // 长按删除文件夹（其中的漫画移入回收站）
                        FolderChip(
                            name = folder.name,
                            selected = selectedFolder == folder.id,
                            onClick = { selectedFolder = if (selectedFolder == folder.id) null else folder.id },
                            onLongClick = { folderToDelete = folder }
                        )
                    }
                }
            }

            if (loading) {
                // 加载中：卡片骨架（列数与收藏网格一致），不显示空态
                SkeletonGrid(
                    count = 9,
                    columns = 3,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp)
                )
            } else if (favorites.isEmpty()) {
                EmptyState(if (searchQuery.isNotBlank()) "无匹配结果" else "暂无收藏")
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = gridState,
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    // 底部留白 96dp（60 悬浮栏 + 10 边距 + 26 呼吸）：否则最后一行被悬浮导航栏压住
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    items(favorites.size) { i ->
                        val fav = favorites[i]
                        Box {
                            ComicCard(
                                comic = ComicItem(fav.id, fav.name, fav.author, fav.tags, cover = ensureCover(fav.cover, fav.id)),
                                onClick = {
                                    if (batchMode) {
                                        selectedIds = if (fav.id in selectedIds) selectedIds - fav.id else selectedIds + fav.id
                                    } else {
                                        onComicClick(fav.id)
                                    }
                                },
                                onLongClick = { if (!batchMode) longPressTarget = fav },
                                imageLoader = com.baqian.jmcomic.JMComicApp.instance.favoriteLoader
                            )
                            if (batchMode && fav.id in selectedIds) {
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
    }

    // 右下角按钮组：回到顶部 + 重加载失败封面
    BottomRightButtons(
        showBackToTop = gridState.firstVisibleItemIndex > 0 && !com.baqian.jmcomic.data.SyncManager.isSyncing,
        onBackToTop = { scope.launch { gridState.animateScrollToItem(0) } },
        onReloadCovers = { coverReloadSignal.intValue++ }
    )

    // 同步进度弹窗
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

    // 同步完成提示
    if (com.baqian.jmcomic.data.SyncManager.showDoneToast) {
        LaunchedEffect(Unit) {
            com.baqian.jmcomic.data.SyncManager.dismissToast()
            load()
        }
        AlertDialog(
            onDismissRequest = { com.baqian.jmcomic.data.SyncManager.dismissToast() },
            title = { Text("同步完成") },
            text = { Text("共同步 ${com.baqian.jmcomic.data.SyncManager.totalSynced} 条收藏") },
            confirmButton = { TextButton(onClick = { com.baqian.jmcomic.data.SyncManager.dismissToast() }) { Text("确定") } }
        )
    }

    // 右下角浮动同步指示按钮
    if (com.baqian.jmcomic.data.SyncManager.isSyncing && !showSyncDialog) {
        FloatingActionButton(
            onClick = { showSyncDialog = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).size(48.dp),
            containerColor = MaterialTheme.colorScheme.primaryContainer
        ) {
            Icon(Icons.Filled.CloudSync, "同步中", modifier = Modifier.size(24.dp))
        }
    }

    // 删除选中确认弹窗（移入回收站）
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除选中") },
            text = { Text("确定删除选中的 ${selectedIds.size} 本？将移入回收站。") },
            confirmButton = { TextButton(onClick = {
                showDeleteDialog = false
                val ids = selectedIds.toList()
                selectedIds = emptySet(); batchMode = false
                scope.launch { repo.moveFavoritesToTrash(ids); load() }
            }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } }
        )
    }

    // 长按删除文件夹确认弹窗（其中漫画移入回收站，可恢复）
    if (folderToDelete != null) {
        AlertDialog(
            onDismissRequest = { folderToDelete = null },
            title = { Text("删除文件夹") },
            text = { Text("确认删除文件夹「${folderToDelete!!.name}」及其中的漫画吗？删除后会移动至回收站，可恢复。") },
            confirmButton = { TextButton(onClick = {
                val fid = folderToDelete!!.id
                folderToDelete = null
                if (selectedFolder == fid) selectedFolder = null
                scope.launch { repo.deleteFolderToTrash(fid); load() }
            }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { folderToDelete = null }) { Text("取消") } }
        )
    }

    } // end Box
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
                                imageLoader = com.baqian.jmcomic.JMComicApp.instance.favoriteLoader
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
                    val comic = ComicItem(id = h.comicId, name = h.name, author = h.author, cover = ensureCover(h.cover, h.comicId))
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onComicClick(h.comicId) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            coil.compose.AsyncImage(
                                model = ensureCover(h.cover, h.comicId),
                                contentDescription = null,
                                modifier = Modifier.width(60.dp).height(80.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp)),
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop
                            )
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
