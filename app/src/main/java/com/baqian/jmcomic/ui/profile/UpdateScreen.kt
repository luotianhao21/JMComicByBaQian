package com.baqian.jmcomic.ui.profile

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.api.UpdateChecker
import com.baqian.jmcomic.api.UpdateInfo
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 版本更新页（独立页面，路由由队长接）。
 *
 * 交互约定：
 *  - 「检查更新」强制跳过 6h 节流；启动时的后台检查走 `UpdateChecker.check(force = false)`。
 *  - 失败 / 已是最新 **一律用页内 inline 文本**，不弹 Toast —— Toast 一闪而过，
 *    用户往往没看清就没了，还会和“检查中”状态抢注意力。
 *  - 下载进度、SHA-256 校验结果、安装器拉起结果都在这一个页面上闭环，
 *    用户不需要去别处找反馈。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { PreferenceManager(ctx) }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    // 本机版本：只在进入页面时读一次（安装新包后本页会随进程重启，不需要热更新）
    val currentName = remember { UpdateChecker.currentVersionName(ctx) }
    val currentCode = remember { UpdateChecker.currentVersionCode(ctx) }
    val lastCheck by prefs.lastUpdateCheck.collectAsState(initial = 0L)

    var checking by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<UpdateInfo?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    // 系统「安装未知应用」开关：没开时安装器会直接拒绝，先在这页说清楚
    val canInstall = remember(update) { UpdateChecker.canInstall(ctx) }

    fun setStatus(text: String?, isError: Boolean = false) {
        status = text
        statusIsError = isError
    }

    fun doCheck() {
        if (checking || downloading) return
        scope.launch {
            checking = true
            setStatus(null)
            UpdateChecker.check(ctx, force = true).fold(
                onSuccess = { info ->
                    update = info
                    progress = 0
                    if (info == null) setStatus("当前已是最新版本（v$currentName）")
                    else setStatus("发现新版本 v${info.versionName}")
                },
                onFailure = { e ->
                    update = null
                    // 网络失败只提示原因，不弹窗、不打断用户
                    setStatus("检查失败：${e.message ?: "网络不可用"}", isError = true)
                }
            )
            checking = false
        }
    }

    fun doDownloadAndInstall(info: UpdateInfo) {
        if (downloading) return
        scope.launch {
            downloading = true
            progress = 0
            setStatus("正在下载…")
            UpdateChecker.download(ctx, info) { p ->
                // 回调在 IO 线程：切回主线程写 Compose state（每 1% 一次，最多 100 次）
                scope.launch { progress = p }
            }.fold(
                onSuccess = { file ->
                    progress = 100
                    if (!UpdateChecker.canInstall(ctx)) {
                        setStatus(
                            "已下载完成，但系统未允许本应用安装未知来源应用：请到「设置 → 安装未知应用」允许后，再点一次「立即更新」",
                            isError = true
                        )
                    } else {
                        try {
                            UpdateChecker.install(ctx, file)
                            setStatus("已下载并校验通过，正在拉起系统安装器…")
                        } catch (e: Exception) {
                            setStatus("无法拉起安装器：${e.message ?: "未知错误"}", isError = true)
                        }
                    }
                },
                onFailure = { e ->
                    setStatus("下载失败：${e.message ?: "网络不可用"}", isError = true)
                }
            )
            downloading = false
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("检查更新") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // ── 当前版本 ──
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.SystemUpdate, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text("JMComic By BaQian", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    UpdateInfoRow("当前版本", "v$currentName（$currentCode）")
                    UpdateInfoRow("更新通道", "stable")
                    UpdateInfoRow("上次检查", if (lastCheck > 0) fmtUpdateTime(lastCheck) else "从未")
                }
            }

            // ── 新版本信息 ──
            update?.let { info ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.NewReleases, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Text("新版本 v${info.versionName}", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            if (info.force) {
                                Spacer(Modifier.width(8.dp))
                                AssistChip(onClick = {}, label = { Text("强制更新", fontSize = 11.sp) })
                            }
                        }
                        UpdateInfoRow("版本号", info.versionCode.toString())
                        UpdateInfoRow("安装包", fmtUpdateSize(info.size))
                        if (info.changelog.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text("更新说明", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(
                                info.changelog,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 19.sp
                            )
                        }
                    }
                }
            }

            // ── 操作按钮 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { doCheck() },
                    enabled = !checking && !downloading,
                    modifier = Modifier.weight(1f).height(46.dp)
                ) {
                    if (checking) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (checking) "检查中…" else "检查更新")
                }
                update?.let { info ->
                    Button(
                        onClick = { doDownloadAndInstall(info) },
                        enabled = !downloading && !checking,
                        modifier = Modifier.weight(1f).height(46.dp)
                    ) {
                        Icon(Icons.Filled.SystemUpdateAlt, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (downloading) "下载中…" else "立即更新")
                    }
                }
            }

            // ── 跳过此版本（force 包不给跳）──
            update?.let { info ->
                if (!info.force) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                prefs.setSkipVersion(info.versionCode)
                                update = null
                                progress = 0
                                setStatus("已跳过 v${info.versionName}，之后不再提示（除非手动检查）")
                            }
                        },
                        enabled = !downloading,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) { Text("跳过此版本", fontSize = 13.sp) }
                }
            }

            // ── 下载进度 ──
            if (downloading) {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                    )
                    Text("$progress%", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // ── 状态 / 失败原因（inline，不弹 Toast）──
            status?.let {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        if (statusIsError) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
                        null,
                        Modifier.size(16.dp),
                        tint = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        it,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (update != null && !canInstall) {
                Text(
                    "提示：系统未允许本应用「安装未知应用」。下载完成后需先授权，安装器才会弹出。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 小号灰字信息行（本页专用，避免与其它 profile 页面的同名私有组件冲突） */
@Composable
private fun UpdateInfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

private fun fmtUpdateSize(bytes: Long): String = when {
    bytes <= 0 -> "大小未知"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

private fun fmtUpdateTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
