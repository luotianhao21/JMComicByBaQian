package com.baqian.jmcomic.ui.profile

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val GB = 1024L * 1024 * 1024

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CacheSettingsScreen(
    prefs: PreferenceManager,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    val maxBytes by prefs.cacheMaxBytes.collectAsState(initial = PreferenceManager.DEFAULT_CACHE_MAX)
    var sizes by remember { mutableStateOf(Triple(0L, 0L, 0L)) }  // 阅读器, 封面, 收藏
    var showClearConfirm by remember { mutableStateOf(false) }

    // 进入时：先按上限清理一次，再统计
    LaunchedEffect(Unit) {
        launch(Dispatchers.IO) {
            CacheManager.evictIfNeeded(context, prefs.cacheMaxBytes.first())
            sizes = CacheManager.categorySizes(context)
        }
    }

    val total = sizes.first + sizes.second + sizes.third

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("缓存设置") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // ── 缓存占用 ──
            Text("缓存占用", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("当前缓存图片总大小", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(CacheManager.formatSize(total), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    HorizontalDivider()
                    CacheCategoryRow("阅读器内容缓存", sizes.first)
                    CacheCategoryRow("常规封面图片", sizes.second)
                    CacheCategoryRow("收藏中的收藏图片", sizes.third)
                }
            }
            Button(
                onClick = { showClearConfirm = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Icon(Icons.Filled.Delete, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("清空缓存")
            }

            HorizontalDivider()

            // ── 最大缓存空间 ──
            Text("最大缓存空间", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Text(
                "设为「无限」时不自动清理。超过上限时按 阅读器内容 → 常规封面 → 收藏图片 的顺序删除最旧文件，" +
                    "最近访问的（正在阅读/即将看到的）内容会受到保护。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            listOf(0L to "无限", 1 * GB to "1 GB", 2 * GB to "2 GB", 4 * GB to "4 GB", 8 * GB to "8 GB").forEach { (value, label) ->
                CacheOptionCard(label, value, maxBytes) {
                    scope.launch {
                        prefs.setCacheMaxBytes(value)
                        if (value > 0) {
                            launch(Dispatchers.IO) { CacheManager.evictIfNeeded(context, value) }
                        }
                        launch(Dispatchers.IO) { sizes = CacheManager.categorySizes(context) }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空缓存", fontWeight = FontWeight.Bold) },
            text = { Text("将删除全部缓存图片（${CacheManager.formatSize(total)}），下次浏览时会重新下载。确定继续？") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    scope.launch(Dispatchers.IO) {
                        CacheManager.clearAll(context)
                        sizes = CacheManager.categorySizes(context)
                        launch(Dispatchers.Main) { Toast.makeText(context, "缓存已清空", Toast.LENGTH_SHORT).show() }
                    }
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun CacheCategoryRow(label: String, bytes: Long) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 13.sp)
        Text(CacheManager.formatSize(bytes), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun CacheOptionCard(label: String, value: Long, current: Long, onSelect: (Long) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable { onSelect(value) },
        colors = CardDefaults.cardColors(containerColor = if (current == value) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = current == value, onClick = { onSelect(value) })
            Spacer(modifier = Modifier.width(12.dp))
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }
}
