package com.baqian.jmcomic.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.download.ComicDownloader
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.repository.DataRepository
import com.baqian.jmcomic.ui.components.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(
    prefs: PreferenceManager,
    repo: DataRepository,
    onFavorites: () -> Unit,
    onTagsFav: () -> Unit,
    onHistory: () -> Unit,
    onTrash: () -> Unit,
    onBackup: () -> Unit,
    onCloudSync: () -> Unit,
    onSettings: () -> Unit,
    onComicClick: (String) -> Unit,
    onDownloads: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val cloudLoggedIn by prefs.cloudLoggedIn.collectAsState(initial = false)
    val cloudUser by prefs.cloudUser.collectAsState(initial = "")
    val cloudEmail by prefs.cloudEmail.collectAsState(initial = "")
    var favCount by remember { mutableIntStateOf(0) }
    var dlCount by remember { mutableIntStateOf(0) }

    // 下载完成/删除后回到本页要看到最新数量：用下载状态做 key，重进页面也会重读
    val liveDownloads by ComicDownloader.states.collectAsState()

    LaunchedEffect(liveDownloads) {
        try { favCount = repo.db.comicDao().getFavCount() } catch (_: Exception) {}
        try { dlCount = repo.db.downloadDao().count() } catch (_: Exception) {}
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = { TopAppBar(windowInsets = WindowInsets(0, 0, 0, 0), title = { Text("我的") }, scrollBehavior = scrollBehavior) }
    ) { padding ->
        val scrollState = rememberScrollState()
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(scrollState).padding(bottom = 96.dp)
        ) {
            // ── 云端账户卡（点击进入云端同步）──
            Card(
                modifier = Modifier.fillMaxWidth().padding(12.dp).clickable { onCloudSync() },
                colors = CardDefaults.cardColors(
                    containerColor = if (cloudLoggedIn) MaterialTheme.colorScheme.primaryContainer
                                     else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                if (cloudLoggedIn) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CloudDone, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(cloudUser.ifEmpty { "用户" }, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Text(cloudEmail, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("已登录云端账户 · 点击同步收藏数据", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(72.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("登录 / 注册云端账户", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                                Text("同步收藏 · 标签 · 历史到云端", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            ProfileMenuItem(Icons.Filled.Favorite, "我的收藏", badge = "$favCount") { onFavorites() }
            ProfileMenuItem(Icons.Filled.Download, "我的下载", badge = if (dlCount > 0) "$dlCount" else "") { onDownloads() }
            ProfileMenuItem(Icons.Filled.Label, "标签收藏") { onTagsFav() }
            ProfileMenuItem(Icons.Filled.History, "观看历史") { onHistory() }
            ProfileMenuItem(Icons.Filled.Delete, "回收站") { onTrash() }
            ProfileMenuItem(Icons.Filled.CloudSync, "云端同步") { onCloudSync() }
            ProfileMenuItem(Icons.Filled.ImportExport, "导入导出配置") { onBackup() }
            ProfileMenuItem(Icons.Filled.Settings, "设置") { onSettings() }
        }
        BackToTopButton(
            visible = scrollState.value > 0,
            onClick = { scope.launch { scrollState.animateScrollTo(0) } },
            modifier = Modifier.align(Alignment.BottomEnd)
        )
        }
    }
}

@Composable
private fun ProfileMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    badge: String = "",
    isDestructive: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = title,
            fontSize = 16.sp,
            modifier = Modifier.weight(1f),
            color = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
        if (badge.isNotEmpty()) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(badge, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
            }
        }
        Icon(Icons.Filled.ChevronRight, null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
