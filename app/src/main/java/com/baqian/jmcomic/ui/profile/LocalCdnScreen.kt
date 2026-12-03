package com.baqian.jmcomic.ui.profile

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsBackupRestore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.api.LocalCdn
import com.baqian.jmcomic.api.LocalCdnInterceptor
import com.baqian.jmcomic.data.local.CacheManager
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 「本地 CDN」设置页（局域网大硬盘机器上的图片缓存服务）。
 *
 * 地址、开关、测试连接、当前缓存统计、恢复默认。
 * 路由由 MainActivity/Routes 接（本页只暴露 `onBack`）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalCdnScreen(
    prefs: PreferenceManager,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    var url by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf(false) }     // 用户改过输入框就不再被 Flow 覆盖
    var busy by remember { mutableStateOf(false) }
    var tested by remember { mutableStateOf(false) }
    var ok by remember { mutableStateOf(false) }
    var latencyMs by remember { mutableStateOf(-1L) }
    var stats by remember { mutableStateOf<CdnStats?>(null) }
    var runtime by remember { mutableStateOf(LocalCdnInterceptor.statusText()) }

    // 首次进入读一次（DataStore 读取是 suspend，不能直接在 composition 里做）
    LaunchedEffect(Unit) {
        url = prefs.getLocalCdnUrl()
        enabled = prefs.getLocalCdnEnabled()
    }
    // 别处改动（恢复默认、云备份恢复）时同步；用户正在编辑就不打断
    LaunchedEffect(Unit) {
        prefs.localCdnUrl.collect { if (!editing) url = it }
    }

    fun save(next: String, nextEnabled: Boolean = enabled) {
        scope.launch {
            val normalized = LocalCdn.normalizeBase(next)
            prefs.setLocalCdnUrl(next.trim())
            prefs.setLocalCdnEnabled(nextEnabled)
            // 配置变了必须清失败计数，否则 60 秒冷却里改了地址也不生效
            LocalCdnInterceptor.updateConfig(normalized, nextEnabled)
            enabled = nextEnabled
            editing = false
            runtime = LocalCdnInterceptor.statusText()
            snackbar.showSnackbar(if (normalized.isEmpty()) "地址无效，已按原样保存" else "已保存")
        }
    }

    fun test() {
        scope.launch {
            busy = true
            tested = true
            ok = false
            stats = null
            val base = LocalCdn.normalizeBase(url)
            if (base.isEmpty()) {
                busy = false
                latencyMs = -1
                snackbar.showSnackbar("地址无效，先填 http://192.168.x.x:8091 这种地址")
                return@launch
            }
            val t0 = SystemClock.elapsedRealtime()
            val reachable = LocalCdn.probe(base)
            latencyMs = SystemClock.elapsedRealtime() - t0
            ok = reachable
            if (reachable) {
                // 服务回来了：清掉「连续失败 → 回落 60 秒」的状态，立刻恢复走本地
                LocalCdnInterceptor.reset()
                LocalCdnInterceptor.updateConfig(base, enabled)
                stats = parseStats(LocalCdn.statsJson(base))
            }
            runtime = LocalCdnInterceptor.statusText()
            busy = false
            val detail = LocalCdn.probeDetailed(base)
            snackbar.showSnackbar(
                when {
                    !detail.reachable -> "连接失败：检查地址/端口与同一局域网"
                    !detail.secretOk -> "服务在线，但密钥不一致（检查 cdn.secret 与 App 的 LOCAL_CDN_SECRET）"
                    else -> "连接成功（${latencyMs}ms，密钥已校验）"
                }
            )
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("本地 CDN") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── 开关 ──
            Text("本地图片缓存", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("优先从本地 CDN 取图", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "图先问局域网里那台大硬盘机器要；连不上/连续失败 2 次就自动回落公开 CDN，60 秒后再试。",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = { on ->
                        enabled = on
                        save(url, on)
                    })
                }
            }

            // ── 地址 ──
            Text("服务地址", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary)
            OutlinedTextField(
                value = url,
                onValueChange = { url = it; editing = true },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("例如 http://192.168.3.2:8091") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                supportingText = { Text("不写 http:// 会自动补；结尾斜杠会被忽略", fontSize = 11.sp) }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { save(url) }, modifier = Modifier.weight(1f)) {
                    Text("保存")
                }
                OutlinedButton(
                    onClick = { test() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f)
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    } else {
                        Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (busy) "测试中…" else "测试连接")
                }
            }

            // ── 测试结果 ──
            if (tested) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (ok) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (ok) "服务在线" else "连不上", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (latencyMs >= 0) "耗时 ${latencyMs} ms" else "耗时 —",
                            fontSize = 13.sp
                        )
                        Text("拦截器状态：$runtime", fontSize = 11.sp)
                    }
                }
            }

            // ── 缓存统计 ──
            val s = stats
            if (s != null) {
                Text("服务端缓存", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary)
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatRow("已缓存图片", "${s.blobs} 张")
                        StatRow("占用空间", CacheManager.formatSize(s.bytes))
                        StatRow("收藏保护(pin)", "${s.pinned} 张")
                        HorizontalDivider()
                        StatRow("磁盘使用率", "%.1f%%".format(s.usedPct))
                        StatRow("磁盘剩余", "%.0f MB".format(s.freeMb))
                        if (s.usedPct >= s.waterPct) {
                            Text(
                                "已超过淘汰水位（%.0f%%），服务端会按最近访问时间清理旧图".format(s.waterPct),
                                fontSize = 11.sp, color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // ── 恢复默认 ──
            HorizontalDivider()
            OutlinedButton(
                onClick = {
                    url = PreferenceManager.DEFAULT_LOCAL_CDN_URL
                    enabled = true
                    editing = false
                    stats = null
                    tested = false
                    ok = false
                    save(PreferenceManager.DEFAULT_LOCAL_CDN_URL, true)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.SettingsBackupRestore, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("恢复默认设置")
            }

            Text(
                "说明：链接里带 AES-256-GCM 加密的路径与过期时间，不含扩展名，局域网内抓到链接也改不了路径。" +
                    "同一 Wi-Fi 之外（比如流量上网）连不上本机时，会自动走公开 CDN，不影响阅读。",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 13.sp)
        Text(value, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** /stats 里本页用到的字段 */
private data class CdnStats(
    val blobs: Long,
    val bytes: Long,
    val pinned: Long,
    val usedPct: Double,
    val freeMb: Double,
    val waterPct: Double
)

private fun parseStats(raw: String?): CdnStats? {
    if (raw.isNullOrBlank()) return null
    return try {
        val o = JSONObject(raw)
        val disk = o.optJSONObject("disk")
        CdnStats(
            blobs = o.optLong("blobs", 0),
            bytes = o.optLong("bytes", 0),
            pinned = o.optLong("pinned", 0),
            usedPct = disk?.optDouble("used_pct", 0.0) ?: 0.0,
            freeMb = disk?.optDouble("free_mb", 0.0) ?: 0.0,
            waterPct = disk?.optDouble("water_pct", 88.0) ?: 88.0
        )
    } catch (e: Exception) {
        null
    }
}
