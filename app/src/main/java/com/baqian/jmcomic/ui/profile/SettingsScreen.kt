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
    onServerClick: () -> Unit = {},
    onLocalCdnClick: () -> Unit = {},
    onUpdateClick: () -> Unit = {},
    serverEpoch: Int = 0,
) {
    val api = JMComicApp.instance.api
    val serverUrl by prefs.serverUrl.collectAsState(initial = PreferenceManager.DEFAULT_SERVER_URL)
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
    val serverEnabled by prefs.serverEnabled.collectAsState(initial = true)
    // 真正生效的线路在 api.mode（运行态），偏好里的 address/enabled 只是配置。
    // 旧实现读偏好，于是“改了地址”或“已自动降级直连”时 UI 说谎（P0-2）
    var apiMode by remember { mutableStateOf(api.mode) }
    var serverTesting by remember { mutableStateOf(false) }
    var serverTestText by remember { mutableStateOf<String?>(null) }
    var serverTestOk by remember { mutableStateOf(true) }
    var serverResetTip by remember { mutableStateOf(false) }
    var serverResetOk by remember { mutableStateOf(true) }
    // 配置上“想走代理”与运行态不同，用于给出一句解释
    val configuredProxy = serverEnabled && serverUrl.isNotBlank()
    val proxyMode = apiMode == JMComicAPI.ApiMode.PROXY
    val scope = rememberCoroutineScope()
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

    // 进页面读一次运行态；从「修改服务器地址」返回（serverEpoch 变化）时再读一次，
    // 否则改了线路回到设置页仍显示旧模式，用户会以为没生效（P0-2）
    LaunchedEffect(serverEpoch) { apiMode = api.mode }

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

            // ── 服务端（可选的自建 API 代理；默认直连 JM，不经过任何公网中转）──
            SectionTitle("服务端")
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // 当前生效线路（读 api.mode，不是偏好）
                    Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Dns, null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("当前线路", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(
                                // 代理态显示实际服务地址；直连态说清楚是官方线路
                                if (proxyMode) serverUrl else "直连 JM 官方线路（未使用代理）",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            // 配了服务器却没走代理 = 探活失败已自动降级，必须解释一句，否则用户以为配置无效
                            if (!proxyMode && configuredProxy) {
                                Text(
                                    "服务器暂不可用，已自动直连",
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        Text(
                            if (proxyMode) "代理" else "直连",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.primary
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f))
                    // 修改服务器地址
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onServerClick() }.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("修改服务器地址", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // 测试连接（内联显示结果与耗时）
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = !serverTesting) {
                                serverTesting = true; serverTestText = null; serverResetTip = false
                                scope.launch {
                                    val t0 = android.os.SystemClock.elapsedRealtime()
                                    // 判定基准是“运行态是不是代理”，不是偏好：
                                    // 配置了地址但已降级直连时，探服务器地址毫无意义，必须测真实线路（P1-19）
                                    val useProxy = api.mode == JMComicAPI.ApiMode.PROXY && serverUrl.isNotBlank()
                                    val ok = if (useProxy) {
                                        // 代理态探 {url}/jm/health；成功即保持代理
                                        runCatching { api.applyServerUrl(serverUrl) }.getOrDefault(false)
                                    } else {
                                        // 直连态必须真打一次业务接口。bootstrap() 的契约是“永远返回可用模式”
                                        // （失败也 enterDirect），拿它当体检结果会给出假绿勾
                                        val data = runCatching { api.getComicLatest(1) }.getOrNull()
                                        // 有 body 且不是错误对象才算通；全线路挂掉时 parse 返回 null
                                        data != null && data.isNotEmpty() && data["error"] == null && data["errors"] == null
                                    }
                                    val ms = android.os.SystemClock.elapsedRealtime() - t0
                                    serverTestOk = ok
                                    serverTestText = (if (ok) "✓ " else "✗ ") + (if (useProxy) "服务器" else "直连 JM") +
                                        (if (ok) "可用" else "不可用") + " · ${ms}ms"
                                    // 测试可能改变运行态（代理成功后切 PROXY / 降级为直连），刷新展示
                                    apiMode = api.mode
                                    serverTesting = false
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("测试连接", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        when {
                            serverTesting -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            serverTestText != null -> Text(
                                serverTestText!!,
                                fontSize = 12.sp,
                                color = if (serverTestOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                            else -> Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    // 恢复默认
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(enabled = !serverTesting) {
                                serverTesting = true
                                scope.launch {
                                    prefs.setServerUrl(PreferenceManager.DEFAULT_SERVER_URL)
                                    prefs.setServerEnabled(true)
                                    // 同 P0-1：只写偏好不生效，必须就地应用
                                    val ok = runCatching { api.applyServerUrl(PreferenceManager.DEFAULT_SERVER_URL) }.getOrDefault(false)
                                    apiMode = api.mode
                                    serverTestText = null
                                    serverResetTip = true
                                    serverResetOk = ok
                                    serverTesting = false
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("恢复默认", fontSize = 15.sp, modifier = Modifier.weight(1f))
                        when {
                            serverResetTip && serverResetOk -> Text("已恢复默认地址", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            // 默认地址也连不上时必须说清楚，别让用户以为“恢复默认就好了”
                            serverResetTip -> Text("已恢复默认，但服务器当前不可用（已直连 JM）", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                            else -> Text(PreferenceManager.DEFAULT_SERVER_URL, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            HorizontalDivider()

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
