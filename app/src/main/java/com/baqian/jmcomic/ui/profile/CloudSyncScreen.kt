package com.baqian.jmcomic.ui.profile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.BackupManager
import com.baqian.jmcomic.data.CloudSyncManager
import com.baqian.jmcomic.data.CloudSyncMeta
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 云端同步页：
 *  - 未登录：登录 / 注册（用户名、密码、确认密码、邮箱，邮箱格式校验）
 *  - 已登录：账户信息 + 云端备份元数据 + 上传 / 下载恢复 / 退出
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSyncScreen(
    prefs: PreferenceManager,
    repo: DataRepository,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    val loggedIn by prefs.cloudLoggedIn.collectAsState(initial = false)
    val cloudUser by prefs.cloudUser.collectAsState(initial = "")
    val cloudEmail by prefs.cloudEmail.collectAsState(initial = "")
    val lastSync by prefs.lastSyncAt.collectAsState(initial = 0L)

    var meta by remember { mutableStateOf<CloudSyncMeta?>(null) }
    var busy by remember { mutableStateOf(false) }

    // 已登录时拉取云端备份元数据
    LaunchedEffect(loggedIn) {
        if (!loggedIn) { meta = null; return@LaunchedEffect }
        val token = prefs.getCloudToken()
        CloudSyncManager.fetchMeta(token).onSuccess { meta = it }
    }

    fun appVersion(): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.8" }
        catch (_: Exception) { "1.0.8" }

    suspend fun machineCode(): String =
        prefs.getOrInitMachineCode { CloudSyncManager.generateMachineCode(ctx) }

    // 上传：导出全局 zip → 上传
    fun doUpload() {
        scope.launch {
            busy = true
            try {
                val token = prefs.getCloudToken()
                val entries = BackupManager.exportGlobal(ctx, repo)
                val baos = ByteArrayOutputStream()
                BackupManager.writeZip(baos, entries)
                CloudSyncManager.uploadBackup(token, baos.toByteArray()).fold(
                    onSuccess = {
                        meta = it
                        prefs.setLastSyncAt(System.currentTimeMillis())
                        snackbar.showSnackbar("已上传到云端（${fmtBytes(it.size)}）")
                    },
                    onFailure = { snackbar.showSnackbar("上传失败：${it.message}") }
                )
            } catch (e: Exception) { snackbar.showSnackbar("上传失败：${e.message}") }
            busy = false
        }
    }

    // 下载：拉取 zip → 全量恢复（恢复后重写当前云会话，避免被备份里的偏好覆盖）
    fun doDownload() {
        scope.launch {
            busy = true
            try {
                val token = prefs.getCloudToken()
                val user = cloudUser; val email = cloudEmail
                CloudSyncManager.downloadBackup(token).fold(
                    onSuccess = { bytes ->
                        val r = BackupManager.importFromZip(ctx, repo, ByteArrayInputStream(bytes), favoritesOnly = false)
                        // 备份中的偏好可能覆盖当前云会话，重新写回
                        prefs.saveCloudLogin(token, user, email, 0)
                        prefs.setLastSyncAt(System.currentTimeMillis())
                        snackbar.showSnackbar("已恢复：收藏+${r.favoritesAdded} 文件夹+${r.foldersAdded} 标签+${r.tagsAdded} 历史+${r.historyAdded}")
                    },
                    onFailure = { snackbar.showSnackbar("下载失败：${it.message}") }
                )
            } catch (e: Exception) { snackbar.showSnackbar("下载失败：${e.message}") }
            busy = false
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("云端同步") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(16.dp).animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (loggedIn) {
                // ── 账户卡片 ──
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CloudDone, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(cloudUser.ifEmpty { "用户" }, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Text(cloudEmail, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(10.dp))
                        InfoRow("云端备份", if (meta != null) fmtBytes(meta!!.size) else "暂无")
                        InfoRow("云端时间", meta?.updatedAt?.let { fmtTime(it) } ?: "—")
                        InfoRow("本机同步", if (lastSync > 0) fmtTime(lastSync) else "从未")
                    }
                }
                Button(onClick = { doUpload() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.CloudUpload, null); Spacer(Modifier.width(8.dp)); Text("上传备份到云端")
                }
                Button(onClick = { doDownload() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.CloudDownload, null); Spacer(Modifier.width(8.dp)); Text("从云端恢复")
                }
                TextButton(
                    onClick = { scope.launch { prefs.cloudLogout(); snackbar.showSnackbar("已退出云端账户") } },
                    enabled = !busy,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text("退出云端账户", color = MaterialTheme.colorScheme.error)
                }
            } else {
                AuthCard(
                    busy = busy,
                    onLogin = { u, p ->
                        scope.launch {
                            busy = true
                            CloudSyncManager.login(u, p, machineCode(), appVersion()).fold(
                                onSuccess = { (t, user) ->
                                    prefs.saveCloudLogin(t, user.username, user.email, user.id)
                                    snackbar.showSnackbar("登录成功，欢迎 ${user.username}")
                                },
                                onFailure = { snackbar.showSnackbar(it.message ?: "登录失败") }
                            )
                            busy = false
                        }
                    },
                    onRegister = { u, p, c, e ->
                        scope.launch {
                            busy = true
                            CloudSyncManager.register(u, p, c, e, machineCode(), appVersion()).fold(
                                onSuccess = { (t, user) ->
                                    prefs.saveCloudLogin(t, user.username, user.email, user.id)
                                    snackbar.showSnackbar("注册成功，已自动登录")
                                },
                                onFailure = { snackbar.showSnackbar(it.message ?: "注册失败") }
                            )
                            busy = false
                        }
                    }
                )
            }
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

/** 登录 / 注册表单（可切换），注册含邮箱格式校验 */
@Composable
private fun AuthCard(
    busy: Boolean,
    onLogin: (String, String) -> Unit,
    onRegister: (String, String, String, String) -> Unit
) {
    var isRegister by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var showPwd by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    val emailOk = email.matches(Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$"))
    val confirmMismatch = confirm.isNotEmpty() && confirm != password
    val emailInvalid = email.isNotEmpty() && !emailOk

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Cloud, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(if (isRegister) "注册云端账户" else "登录云端账户", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }
            OutlinedTextField(
                value = username,
                onValueChange = { if (!busy) { username = it; localError = null } },
                label = { Text("用户名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy
            )
            OutlinedTextField(
                value = password,
                onValueChange = { if (!busy) { password = it; localError = null } },
                label = { Text("密码") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showPwd = !showPwd }) {
                        Icon(if (showPwd) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, null)
                    }
                }
            )
            AnimatedVisibility(isRegister, enter = fadeIn(), exit = fadeOut()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { if (!busy) { confirm = it; localError = null } },
                        label = { Text("确认密码") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    if (confirmMismatch) {
                        Text("两次密码不一致", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    }
                    OutlinedTextField(
                        value = email,
                        onValueChange = { if (!busy) { email = it; localError = null } },
                        label = { Text("邮箱") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    )
                    if (emailInvalid) {
                        Text("邮箱格式不正确", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    }
                }
            }
            if (localError != null) Text(localError!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            Button(
                onClick = {
                    if (isRegister) {
                        when {
                            username.isBlank() -> localError = "请输入用户名"
                            password.length < 6 -> localError = "密码至少 6 位"
                            password != confirm -> localError = "两次密码不一致"
                            !emailOk -> localError = "邮箱格式不正确"
                            else -> onRegister(username.trim(), password, confirm, email.trim())
                        }
                    } else {
                        when {
                            username.isBlank() -> localError = "请输入用户名"
                            password.isBlank() -> localError = "请输入密码"
                            else -> onLogin(username.trim(), password)
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (isRegister) "注 册" else "登 录") }
            TextButton(
                onClick = { isRegister = !isRegister; localError = null },
                enabled = !busy,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) { Text(if (isRegister) "已有账户？去登录" else "没有账户？去注册") }
        }
    }
}

private fun fmtBytes(b: Long): String {
    if (b <= 0) return "0 B"
    val u = arrayOf("B", "KB", "MB", "GB"); var i = 0; var v = b.toDouble()
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return "%.1f %s".format(v, u[i])
}

private fun fmtTime(t: String): String = t.replace("T", " ").take(19)
private fun fmtTime(t: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(t))
