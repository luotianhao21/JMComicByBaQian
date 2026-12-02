package com.baqian.jmcomic.ui.setup

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.launch

private data class ServerTest(val ok: Boolean, val ms: Long)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerSetupScreen(prefs: PreferenceManager, onSaved: () -> Unit = {}, onBack: () -> Unit) {
    val api = JMComicApp.instance.api
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    var url by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ServerTest?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    // 预填已保存地址（为空则填默认值，方便用户直接改）
    LaunchedEffect(Unit) {
        val saved = runCatching { prefs.getServerUrl() }.getOrDefault("")
        url = saved.ifBlank { PreferenceManager.DEFAULT_SERVER_URL }
    }

    fun test() {
        if (testing) return
        val u = url.trim().trimEnd('/')
        if (u.isEmpty()) { error = "请输入服务器地址，或留空保存以直连 JM"; result = null; return }
        if (!u.startsWith("http://") && !u.startsWith("https://")) { error = "地址需以 http:// 或 https:// 开头"; result = null; return }
        scope.launch {
            testing = true; error = null; result = null
            val t0 = SystemClock.elapsedRealtime()
            // 用 probeServer 而不是 testServer(applyServerUrl)：后者成功就会切到 PROXY，
            // 一次“只是试试”的点击不该改变运行态（保存才改变）
            val ok = runCatching { api.probeServer(u) }.getOrDefault(false)
            result = ServerTest(ok, SystemClock.elapsedRealtime() - t0)
            testing = false
        }
    }

    fun save() {
        if (saving) return
        val u = url.trim().trimEnd('/')
        if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) {
            error = "地址需以 http:// 或 https:// 开头"; return
        }
        scope.launch {
            saving = true; error = null
            // 留空 = 关闭自定义服务器，直接连接 JM 官方线路
            runCatching {
                if (u.isEmpty()) { prefs.setServerUrl(""); prefs.setServerEnabled(false) }
                else { prefs.setServerUrl(u); prefs.setServerEnabled(true) }
            }
            // 关键：写偏好不会影响已在运行的 API（bootstrap 有 30s 记忆键，冷启动后没有第二次机会），
            // 必须就地把它应用出去，否则用户要杀进程重启才生效（AUDIT-UI P0-1）
            val applied = if (u.isEmpty()) {
                // 空地址：applyServerUrl("") 内部直接 enterDirect，返回 false 属于预期语义
                runCatching { api.applyServerUrl("") }; true
            } else {
                runCatching { api.applyServerUrl(u) }.getOrDefault(false)
            }
            saving = false
            // 无论是否可达都算“已保存”，让设置页回来时重读运行态
            onSaved()
            if (applied) {
                onBack()
            } else {
                // 保存但不可用：留在本页说清楚，用户可改地址、点测试、或留空保存走直连；
                // 若直接 onBack，设置页会显示一个连不上的地址而不知道原因
                error = "已保存，但当前不可用：$u 无响应。可修改地址后重试，或留空保存以直连 JM 官方线路"
            }
        }
    }

    fun restoreDefault() {
        if (testing || saving) return
        url = PreferenceManager.DEFAULT_SERVER_URL
        result = null; error = null
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("服务器设置") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Dns, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    "留空或关闭则直接连接 JM 官方线路",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = url,
                onValueChange = { url = it; if (error != null) error = null; result = null },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !testing && !saving,
                shape = RoundedCornerShape(12.dp),
                label = { Text("服务器地址") },
                placeholder = { Text(PreferenceManager.DEFAULT_SERVER_URL) },
                leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                isError = error != null,
                supportingText = {
                    Text(
                        "形如 " + PreferenceManager.DEFAULT_SERVER_URL + "，末尾无需斜杠",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { test() })
            )

            if (error != null) Text(error!!, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)

            // 测试连接结果（内联反馈，不用 Toast）
            result?.let { r ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        if (r.ok) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (r.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                    Text(
                        if (r.ok) "连接正常 · ${r.ms}ms" else "连接失败 · ${r.ms}ms",
                        fontSize = 13.sp,
                        color = if (r.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }

            OutlinedButton(
                onClick = { test() },
                enabled = !testing && !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(24.dp)
            ) {
                if (testing) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("正在测试…", fontSize = 15.sp)
                } else {
                    Text("测试连接", fontSize = 15.sp)
                }
            }

            Button(
                onClick = { save() },
                enabled = !testing && !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(24.dp)
            ) {
                if (saving) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(modifier = Modifier.width(10.dp))
                }
                Text("保存", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }

            TextButton(
                onClick = { restoreDefault() },
                enabled = !testing && !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("恢复默认", fontSize = 14.sp) }
        }
    }
}
