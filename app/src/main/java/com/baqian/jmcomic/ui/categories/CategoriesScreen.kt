package com.baqian.jmcomic.ui.categories

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.local.FavoriteTagEntity
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CategoriesScreen(
    repo: DataRepository,
    onCategoryClick: (String, String) -> Unit,
    onComicClick: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var tags by remember { mutableStateOf<List<FavoriteTagEntity>>(emptyList()) }
    var showAddDialog by remember { mutableStateOf(false) }
    var tagToDelete by remember { mutableStateOf<FavoriteTagEntity?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        try { tags = repo.getLocalTagsFavorite() } catch (_: Exception) {}
        loading = false
    }

    val presetCategories = remember {
        listOf(
            "最新A漫" to "latest",
            "禁漫书库" to "week",
            "萝莉" to "loli",
            "触手" to "tentacle",
            "催眠" to "hypnosis",
            "皮物" to "skinsuit",
            "附身" to "possession",
            "魅魔" to "succubus",
            "怪物女孩" to "monster_girl",
        )
    }

    if (showAddDialog) {
        AddTagDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name, filterVal ->
                scope.launch {
                    repo.addTagFavorite(name, filterVal)
                    tags = repo.getLocalTagsFavorite()
                }
                showAddDialog = false
            }
        )
    }

    // 删除标签确认
    if (tagToDelete != null) {
        AlertDialog(
            onDismissRequest = { tagToDelete = null },
            title = { Text("删除标签") },
            text = { Text("确定删除「${tagToDelete!!.name}」？") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        repo.removeTags(listOf(tagToDelete!!.filterVal))
                        tags = repo.getLocalTagsFavorite()
                    }
                    tagToDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { tagToDelete = null }) { Text("取消") } }
        )
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(windowInsets = WindowInsets(0, 0, 0, 0), title = { Text("分类") }, scrollBehavior = scrollBehavior)
        }
    ) { padding ->
        if (loading) {
            // 加载中：方块骨架（与真实分类格 64dp 对齐），不先闪一下空态
            Box(modifier = Modifier.fillMaxSize().padding(padding).padding(top = 8.dp)) {
                SkeletonBlockGrid(count = 9, columns = 3, itemHeight = 64.dp)
            }
        } else {
            val gridState = rememberLazyGridState()
            Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = gridState,
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 96.dp)
            ) {
                items(presetCategories) { (name, filter) ->
                    CategoryGridItem(name, onClick = { onCategoryClick(filter, name) })
                }

                items(tags.size) { i ->
                    val tag = tags[i]
                    CategoryGridItem(tag.name,
                        onClick = { onCategoryClick(tag.filterVal, tag.name) },
                        onLongClick = { tagToDelete = tag }
                    )
                }

                item {
                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth().height(64.dp).clickable { showAddDialog = true },
                        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Filled.Add, contentDescription = "添加标签", modifier = Modifier.size(20.dp))
                                Text("添加标签", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            BackToTopButton(
                visible = gridState.firstVisibleItemIndex > 0,
                onClick = { scope.launch { gridState.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd)
            )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CategoryGridItem(name: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    Card(
        modifier = Modifier.fillMaxWidth().height(64.dp).combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick
        ),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = name,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(4.dp)
            )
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
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
