package com.baqian.jmcomic.ui.profile

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.BackupManager
import com.baqian.jmcomic.data.ZipEntryInfo
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
    repo: DataRepository,
    prefs: PreferenceManager,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<List<ZipEntryInfo>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }

    // 导出全部配置
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            try {
                val entries = BackupManager.exportGlobal(context, repo)
                val out = context.contentResolver.openOutputStream(uri) ?: return@launch
                BackupManager.writeZip(out, entries)
                out.close()
                Toast.makeText(context, "导出成功", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }

    // 选择 .zip 并预览
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        selectedUri = uri
        scope.launch {
            busy = true
            try {
                val stream = context.contentResolver.openInputStream(uri) ?: return@launch
                preview = BackupManager.inspectZip(context, repo, stream)
                stream.close()
                if (preview.isEmpty()) Toast.makeText(context, "未识别到可导入的内容", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "读取失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("导入导出") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // ── 导出 ──
            Text("导出", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("将收藏、文件夹、标签、观看历史、搜索历史以及设置与登录信息打包为 .zip。", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(
                        onClick = {
                            val date = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.getDefault()).format(java.util.Date())
                            exportLauncher.launch("jmcomic_backup_$date.zip")
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    ) {
                        Icon(Icons.Filled.Save, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("导出全部配置为 .zip")
                    }
                }
            }

            HorizontalDivider()

            // ── 导入 ──
            Text("导入", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { pickLauncher.launch(arrayOf("application/zip")) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    ) {
                        Icon(Icons.Filled.FileOpen, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("选择 .zip 文件")
                    }

                    if (preview.isNotEmpty()) {
                        HorizontalDivider()
                        Text("预览", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        preview.forEach { info ->
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(info.category, fontSize = 14.sp)
                                Text("总数 ${info.total}  已存在 ${info.existing}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Button(
                            onClick = {
                                val uri = selectedUri ?: return@Button
                                scope.launch {
                                    busy = true
                                    try {
                                        val stream = context.contentResolver.openInputStream(uri) ?: return@launch
                                        val r = BackupManager.importFromZip(context, repo, stream, favoritesOnly = false)
                                        stream.close()
                                        val msg = buildString {
                                            append("收藏+${r.favoritesAdded} 文件夹+${r.foldersAdded} 标签+${r.tagsAdded} 历史+${r.historyAdded}")
                                            if (r.prefsRestored) append(" 设置已恢复")
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        preview = emptyList(); selectedUri = null
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "导入失败：${e.message}", Toast.LENGTH_SHORT).show()
                                    } finally { busy = false }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy
                        ) { Text("导入") }
                    }
                }
            }

            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}
