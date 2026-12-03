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
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.ImageDescrambler
import com.baqian.jmcomic.api.JMComicAPI
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    prefs: PreferenceManager,
    repo: DataRepository,
    onBack: () -> Unit,
    onCacheClick: () -> Unit,
    onThemeClick: () -> Unit,
    onLocalCdnClick: () -> Unit = {},
    onUpdateClick: () -> Unit = {},
) {
    val api = JMComicApp.instance.api
    // ── 登录服务器（账号 / 云同步 / 标签 / 云端更新）──
    // 注意：这不是「API 代理」，图片不走它；图片只来自 本地缓存 → 本地 CDN → JM 官方 CDN
    val loginServerUrl by prefs.loginServerUrl.collectAsState(initial = com.baqian.jmcomic.api.LOGIN_SERVER_BASE)
    var loginTesting by remember { mutableStateOf(false) }
    var loginTestText by remember { mutableStateOf<String?>(null) }
    var loginTestOk by remember { mutableStateOf(true) }
    var showLoginEdit by remember { mutableStateOf(false) }
    var loginEditText by remember { mutableStateOf(loginServerUrl) }
    var loginResetTip by remember { mutableStateOf(false) }
    val localCdnUrl by prefs.localCdnUrl.collectAsState(initial = PreferenceManager.DEFAULT_LOCAL_CDN_URL)
    val localCdnEnabled by prefs.localCdnEnabled.collectAsState(initial = true)
    // 本地 CDN 探活结果（后台每 30~60s 更新一次），这里 3s 轮询读取即可
    var localCdnAvailable by remember { mutableStateOf(com.baqian.jmcomic.api.LocalCdnInterceptor.isAvailable()) }
    LaunchedEffect(Unit) {
        while (true) {
            localCdnAvailable = com.baqian.jmcomic.api.LocalCdnInterceptor.isAvailable()
            kotlinx.coroutines.delay(3000)
        }
    }
    val scope = rememberCoroutineScope()

    // 登录服务器地址编辑
    if (showLoginEdit) {
        AlertDialog(
            onDismissRequest = { showLoginEdit = false },
            title = { Text("登录服务器地址") },
            text = {
                Column {
                    OutlinedTextField(
                        value = loginEditText,
                        onValueChange = { loginEditText = it },
                        singleLine = true,
                        label = { Text("例如 http://124.221.150.117") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "只影响登录/云同步/标签/更新；图片始终来自本地缓存、本地 CDN 或 JM 官方 CDN。",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        prefs.setLoginServerUrl(loginEditText.trim())
                        loginTestText = null
                        showLoginEdit = false
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showLoginEdit = false }) { Text("取消") } }
        )
    }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    val toolbarEnabled by prefs.pagToolbarEnabled.collectAsState(initial = true)
    val descramble by prefs.descrambleMethod.collectAsState(initial = 0)
    val isLoggedIn by prefs.isLoggedIn.collectAsState(initial = false)
    var showLoginDialog by remember { mutableStateOf(false) }
    var loggingIn by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }
    var jmUsername by remember { mutableStateOf("") }

    LaunchedEffect(isLoggedIn) {
        if (isLoggedIn) {
            try { jmUsername = prefs.getUserInfoJson().let { if (it.isNotEmpty()) com.google.gson.Gson().fromJson(it, com.baqian.jmcomic.data.model.UserInfo::class.java)?.username ?: "" else "" } } catch (_: Exception) {}
        } else { jmUsername = "" }
    }

    if (showLoginDialog) {
        JmLoginDialog(
            loggingIn = loggingIn,
            error = loginError,
            onDismiss = { showLoginDialog = false; loginError = null },
            onLogin = { u, p ->
                scope.launch {
                    loggingIn = true; loginError = null
                    repo.login(u, p).fold(
                        onSuccess = { ui -> repo.cachedUserInfo = ui; showLoginDialog = false },
                        onFailure = { loginError = it.message ?: "登录失败" }
                    )
                    loggingIn = false
                }
            }
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("设置") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // ── 账户 ──
            SectionTitle("账户")
            Card(
                modifier = Modifier.fillMaxWidth().clickable { if (!isLoggedIn) showLoginDialog = true },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.AccountCircle, null, modifier = Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("绑定 JMComic 用户", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (isLoggedIn) "已绑定：$jmUsername" else "登录后可同步 JMComic 端收藏",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isLoggedIn) {
                        TextButton(onClick = { scope.launch { prefs.logout(); repo.cachedUserInfo = null } }) {
                            Text("解绑", color = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            HorizontalDivider()

            // ── 登录服务器（账号 / 云同步 / 标签 / 云端更新；与图片无关）──
            SectionTitle("登录服务器")
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("当前地址", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(
                                loginServerUrl, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                            Text(
                                "用于登录、云端同步、标签与检查更新；图片不经过它",
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            if (loginServerUrl == com.baqian.jmcomic.api.LOGIN_SERVER_BASE) "默认" else "自定义",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.primary
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f))
                    // 修改地址
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable { loginEditText = loginServerUrl; showLoginEdit = true }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("修改地址", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 测试连通（打 /health，与 App 实际用的是同一个地址）
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = !loginTesting) {
                                loginTesting = true; loginTestText = null; loginResetTip = false
                                scope.launch {
                                    val t0 = android.os.SystemClock.elapsedRealtime()
                                    val url = loginServerUrl.trimEnd('/') + "/health"
                                    val ok = runCatching {
                                        val c = okhttp3.OkHttpClient.Builder()
                                            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                                            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS).build()
                                        c.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.isSuccessful }
                                    }.getOrDefault(false)
                                    val ms = android.os.SystemClock.elapsedRealtime() - t0
                                    loginTestOk = ok
                                    loginTestText = (if (ok) "✓ 可用" else "✗ 不可用") + " · ${ms}ms"
                                    loginTesting = false
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("测试连接", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        when {
                            loginTesting -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            loginTestText != null -> Text(
                                loginTestText!!, fontSize = 12.sp,
                                color = if (loginTestOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                            else -> Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    // 恢复默认
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable {
                                scope.launch {
                                    prefs.setLoginServerUrl(com.baqian.jmcomic.api.LOGIN_SERVER_BASE)
                                    loginResetTip = true
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("恢复默认", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Text(
                            if (loginResetTip) "已恢复默认" else com.baqian.jmcomic.api.LOGIN_SERVER_BASE,
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ── 本地 CDN（局域网大硬盘缓存，v1.1.1）──
            SectionTitle("本地 CDN")
            Card(
                modifier = Modifier.fillMaxWidth().clickable { onLocalCdnClick() },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("资源缓存服务器", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            // 开关是「用户想不想用」，available 是「现在能不能用」——
                            // 本机离线时只显示地址会让用户以为已经生效（实际上图片走官方 CDN）
                            Text(
                                when {
                                    !localCdnEnabled -> "已关闭（图片走 JM 官方 CDN）"
                                    localCdnAvailable -> localCdnUrl
                                    else -> "$localCdnUrl · 未连接，暂走官方 CDN"
                                },
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                        Text(if (localCdnEnabled) "开启" else "关闭", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            HorizontalDivider()

            // ── 关于 / 更新 ──
            SectionTitle("关于")
            Card(
                modifier = Modifier.fillMaxWidth().clickable { onUpdateClick() },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("检查更新", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "当前版本 " + com.baqian.jmcomic.api.UpdateChecker.currentVersionName(
                                androidx.compose.ui.platform.LocalContext.current
                            ),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            HorizontalDivider()

            // ── 常规设置 ──
            SectionTitle("常规设置")
            // 主题设置（点击进入主题设置页，含深浅色与液态玻璃开关）
            Card(
                modifier = Modifier.fillMaxWidth().clickable { onThemeClick() },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("主题设置", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Card(
                modifier = Modifier.fillMaxWidth().clickable { onCacheClick() },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("缓存设置", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("查看缓存占用与上限、清空缓存", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            HorizontalDivider()

            // ── 功能设置 ──
            SectionTitle("功能设置")
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("翻页工具栏", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text("在翻页页面侧边显示快捷翻页工具栏", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = toolbarEnabled,
                        onCheckedChange = { scope.launch { prefs.setPagToolbarEnabled(it) } }
                    )
                }
            }

            HorizontalDivider()

            // ── 解密方法 ──
            SectionTitle("解密方法")
            DescrambleOptionCard("MD5 值解密", "推荐 · 精确匹配源码算法", 0, descramble) {
                scope.launch { prefs.setDescrambleMethod(it); ImageDescrambler.method = it }
            }
            DescrambleOptionCard("图片边缘平滑度解密", "自动检测 · 适合 MD5 失效的情况", 1, descramble) {
                scope.launch { prefs.setDescrambleMethod(it); ImageDescrambler.method = it }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun DescrambleOptionCard(title: String, desc: String, value: Int, current: Int, onSelect: (Int) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable { onSelect(value) },
        colors = CardDefaults.cardColors(containerColor = if (current == value) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = current == value, onClick = { onSelect(value) })
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text(desc, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun JmLoginDialog(
    loggingIn: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onLogin: (String, String) -> Unit
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!loggingIn) onDismiss() },
        title = { Text("绑定 JMComic 用户") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !loggingIn
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !loggingIn,
                    trailingIcon = {
                        var visible by remember { mutableStateOf(false) }
                        IconButton(onClick = { visible = !visible }) {
                            Icon(if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, null)
                        }
                    }
                )
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                if (loggingIn) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onLogin(username.trim(), password) },
                enabled = username.isNotBlank() && password.isNotBlank() && !loggingIn
            ) { Text("登录") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !loggingIn) { Text("取消") }
        }
    )
}
