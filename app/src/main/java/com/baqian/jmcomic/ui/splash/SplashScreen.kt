package com.baqian.jmcomic.ui.splash

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.ImageDescrambler
import com.baqian.jmcomic.api.JMComicAPI
import com.baqian.jmcomic.data.local.PreferenceManager
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// 启动页固定的原始品牌配色（不随用户主题/液态玻璃变化，保持经典蓝灰观感）
private val SplashBg = Color(0xFF121212)
private val SplashPrimary = Color(0xFF2196F3)
private val SplashPrimaryContainer = Color(0xFF1E3A5F)
private val SplashOnPrimaryContainer = Color(0xFFFFFFFF)
private val SplashOnSurfaceVariant = Color(0xFFB0B0B0)
private val SplashSurfaceVariant = Color(0xFF2C2C2C)
private val SplashError = Color(0xFFF44336)
private val SplashFieldText = Color(0xFFEDEDED)

/**
 * 启动状态机：
 * CONNECTING 自动连接（已配置过的用户）→ WELCOME 首装欢迎态 / SETUP 探活失败 → 表单暴露；
 * TESTING / DIRECT 是表单内的进行中态。
 * WELCOME 与 SETUP 的区别只在文案与配色：WELCOME 中性地邀请用户填写，SETUP 才是红字报错。
 */
private enum class Phase { CONNECTING, WELCOME, SETUP, TESTING, DIRECT }

@Composable
fun SplashScreen(
    prefs: PreferenceManager,
    repo: DataRepository,
    onReady: () -> Unit
) {
    val api = JMComicApp.instance.api
    val scope = rememberCoroutineScope()

    var phase by remember { mutableStateOf(Phase.CONNECTING) }
    var status by remember { mutableStateOf("正在连接…") }
    var url by remember { mutableStateOf(PreferenceManager.DEFAULT_SERVER_URL) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    // 已经开始收尾（恢复登录态 → 进首页）；看门狗据此不再抢状态，避免把“正在进入”改成报错
    var entering by remember { mutableStateOf(false) }

    val needSetup = phase != Phase.CONNECTING
    val busy = phase == Phase.TESTING || phase == Phase.DIRECT

    // 成功后统一收尾：恢复登录态 → 让动画收尾 → 进首页
    suspend fun finishAndEnter(msg: String) {
        entering = true
        status = msg
        try { repo.restoreLogin() } catch (_: Exception) {}
        try { ImageDescrambler.method = prefs.descrambleMethod.first() } catch (_: Exception) {}
        status = "正在进入…"
        delay(250)
        onReady()
    }

    // 直接连接：关闭自定义服务器，走 JM 官方线路
    fun connectDirect() {
        if (busy) return
        scope.launch {
            phase = Phase.DIRECT; inlineError = null; status = "正在直连 JM…"
            try { prefs.setServerEnabled(false) } catch (_: Exception) {}
            // bootstrap 恒返回可用模式（PROXY/DIRECT）；抛异常才视为初始化失败
            val mode = runCatching { api.bootstrap() }.getOrNull()
            if (mode == null) { phase = Phase.SETUP; status = "服务器不可用"; inlineError = "直连失败，请检查网络后重试"; return@launch }
            // 用户已经做出选择：从此不再进欢迎态（下次启动直接按直连走）
            runCatching { prefs.setSetupDone(true) }
            finishAndEnter("直连成功")
        }
    }

    // 连接：先探活，再保存地址并 bootstrap
    fun connect() {
        if (busy) return
        val u = url.trim().trimEnd('/')
        if (u.isEmpty()) { inlineError = "请输入服务器地址"; return }
        if (!u.startsWith("http://") && !u.startsWith("https://")) { inlineError = "地址需以 http:// 或 https:// 开头"; return }
        scope.launch {
            phase = Phase.TESTING; inlineError = null; status = "正在测试服务器…"
            val ok = runCatching { api.testServer(u) }.getOrDefault(false)
            if (!ok) { phase = Phase.SETUP; status = "服务器不可用"; inlineError = "连接失败：该地址无响应，请检查地址或服务端状态"; return@launch }
            try { prefs.setServerUrl(u); prefs.setServerEnabled(true) } catch (_: Exception) {}
            status = "正在连接…"
            val mode = runCatching { api.bootstrap() }.getOrNull()
            if (mode == null) { phase = Phase.SETUP; status = "服务器不可用"; inlineError = "地址已保存，但初始化失败，可重试或直接连接 JM"; return@launch }
            // 连接成功即视为配置完成，下次启动不再进欢迎态
            runCatching { prefs.setSetupDone(true) }
            finishAndEnter(if (mode == JMComicAPI.ApiMode.PROXY) "连接成功" else "已连接（直连）")
        }
    }

    LaunchedEffect(Unit) {
        // 兜底预算：read/探活/初始化任何一步卡住或抛异常，8s 内必须落到可操作界面，
        // 绝不能让用户对着转圈（P2-6）
        val startedAt = SystemClock.elapsedRealtime()
        val budgetMs = 8_000L
        // 剩余预算；已超支时给 800ms 而不是 0，避免把一次本可成功的快速探活直接判死
        fun left(): Long = (budgetMs - (SystemClock.elapsedRealtime() - startedAt)).coerceIn(800L, budgetMs)

        runCatching {
            // setup_done=false 表示用户从未完成过线路配置（首装/清数据）：直接进欢迎态。
            // 旧实现靠 getServerUrl() 是否为空判断，而它恒返回默认地址 → 首装必然先探 2.4s 再报红（P1-3）
            val done = prefs.isSetupDone()
            val enabled = prefs.serverEnabled.first()
            val savedUrl = prefs.getServerUrl()
            if (savedUrl.isNotBlank()) url = savedUrl

            // v1.1.3：公网代理下线后，默认就是直连 JM（图片走本地缓存/本地 CDN/官方 CDN）。
            // 没配地址 = 不需要任何表单，直接进首页；「自定义服务器」只在设置里作为可选项。
            if (savedUrl.isBlank()) {
                status = "正在连接 JM…"
                withTimeoutOrNull(left()) { api.bootstrap() }
                if (!done) runCatching { prefs.setSetupDone(true) }
                finishAndEnter("已连接 JM")
                return@runCatching
            }

            if (!done) {
                phase = Phase.WELCOME
                status = "可直接开始，或填写自建服务器地址"
                inlineError = null
                return@runCatching
            }

            // 用户自己在设置里关掉了服务端：按直连进首页，不打扰（P1-3 的“不打扰”分支）。
            // 仍走一次 bootstrap：它此时不做探测、只保证 host/img 就绪，成本近乎为零
            if (!enabled) {
                status = "正在连接 JM…"
                withTimeoutOrNull(left()) { api.bootstrap() }
                finishAndEnter("直连成功")
                return@runCatching
            }

            status = "正在连接服务器…"
            val mode = withTimeoutOrNull(left()) { api.bootstrap() }
            when (mode) {
                // null = 超时或被取消：交给下面的 SETUP 分支，给出可操作提示
                null -> {
                    phase = Phase.SETUP
                    status = "服务器不可用"
                    inlineError = "连接超时，可重试或直接连接 JM"
                }
                JMComicAPI.ApiMode.PROXY -> finishAndEnter("连接成功")
                // 配了服务器但探活失败 → API 已自动降级直连，仍把地址交还给用户修正
                else -> {
                    phase = Phase.SETUP
                    status = "服务器不可用"
                    inlineError = "无法连接该服务器（已可直连 JM），请检查地址或网络"
                }
            }
        }.onFailure { e ->
            // 协程取消要原样抛出：否则离开启动页时会被当成“初始化出错”闪一下红字
            if (e is kotlinx.coroutines.CancellationException) throw e
            // 任何未预料的异常都兜底到 SETUP：有表单就有出路，不会困在启动页
            phase = Phase.SETUP
            status = "服务器不可用"
            inlineError = "初始化出错（${e.message ?: e.javaClass.simpleName}），可重试或直接连接 JM"
        }
    }

    // 看门狗：不管卡在读盘、互斥锁还是探活上，总耗时到 8s 就交出可操作界面。
    // 启动页唯一的死法就是“永远转圈”，这里做最后一道保险（P2-6）
    LaunchedEffect(Unit) {
        delay(8_000)
        if (phase == Phase.CONNECTING && !entering) {
            phase = Phase.SETUP
            status = "服务器不可用"
            inlineError = "连接超时，可重试或直接连接 JM"
        }
    }

    // 入场动画（淡入 + 轻微放大）
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, tween(durationMillis = 650, easing = FastOutSlowInEasing)) }
    // 露出表单时品牌区整体上移，为输入框腾出空间
    val brandShift by animateDpAsState(if (needSetup) (-60).dp else 0.dp, tween(420, easing = FastOutSlowInEasing), label = "brandShift")

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(SplashPrimaryContainer.copy(alpha = 0.45f), SplashBg)))
    ) {
        Column(modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 24.dp, vertical = 20.dp)) {
            // ── 品牌区（居中，表单出现时上移）──
            Column(
                // clipToBounds：键盘弹起导致品牌区被压缩时不与下方表单重叠
                modifier = Modifier.weight(1f).fillMaxWidth().offset(y = brandShift).clipToBounds(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .graphicsLayer {
                            alpha = appear.value
                            val s = 0.8f + 0.2f * appear.value
                            scaleX = s; scaleY = s
                        }
                        .background(SplashPrimaryContainer, shape = CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.AutoStories,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = SplashOnPrimaryContainer
                    )
                }
                Spacer(modifier = Modifier.height(20.dp))
                Text("JMComic", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = SplashPrimary, modifier = Modifier.alpha(appear.value))
                Text("By BaQian", fontSize = 14.sp, color = SplashOnSurfaceVariant, modifier = Modifier.alpha(appear.value))
                Spacer(modifier = Modifier.height(28.dp))
                // 状态行：连接中显示圆形进度，失败时只留状态文字
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.alpha(appear.value)
                ) {
                    if (phase == Phase.CONNECTING) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = SplashPrimary)
                    }
                    Text(status, fontSize = 14.sp, color = if (phase == Phase.SETUP) SplashError.copy(alpha = 0.85f) else SplashOnSurfaceVariant)
                }
                if (phase == Phase.CONNECTING) {
                    Spacer(modifier = Modifier.height(16.dp))
                    LinearProgressIndicator(modifier = Modifier.width(200.dp).alpha(appear.value), color = SplashPrimary)
                }
            }

            // ── 服务器地址表单（自动连接失败后展开）──
            AnimatedVisibility(
                visible = needSetup,
                enter = fadeIn(tween(260)) + expandVertically(tween(320)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(200))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        // WELCOME 是首装欢迎态，不能说“不可用”（用户还没配过，谈不上失败）
                        if (phase == Phase.WELCOME) "可直接使用 JM 官方线路，或填写你的自建服务器地址（用于封面加速与云端同步）。"
                        else "自定义服务器不可用，可填写地址重试，或直接连接 JM 官方线路。",
                        fontSize = 12.sp,
                        color = SplashOnSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it; if (inlineError != null) inlineError = null },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        enabled = !busy,
                        shape = RoundedCornerShape(12.dp),
                        label = { Text("服务器地址") },
                        placeholder = { Text(PreferenceManager.DEFAULT_SERVER_URL, color = SplashOnSurfaceVariant.copy(alpha = 0.5f)) },
                        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null, tint = SplashPrimary) },
                        isError = inlineError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { connect() }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = SplashFieldText,
                            unfocusedTextColor = SplashFieldText,
                            disabledTextColor = SplashOnSurfaceVariant,
                            cursorColor = SplashPrimary,
                            focusedBorderColor = SplashPrimary,
                            unfocusedBorderColor = SplashSurfaceVariant,
                            errorBorderColor = SplashError,
                            focusedContainerColor = SplashSurfaceVariant.copy(alpha = 0.35f),
                            unfocusedContainerColor = SplashSurfaceVariant.copy(alpha = 0.25f),
                            disabledContainerColor = SplashSurfaceVariant.copy(alpha = 0.15f),
                            focusedLabelColor = SplashPrimary,
                            unfocusedLabelColor = SplashOnSurfaceVariant,
                            errorLabelColor = SplashError,
                            focusedPlaceholderColor = SplashOnSurfaceVariant.copy(alpha = 0.5f),
                            unfocusedPlaceholderColor = SplashOnSurfaceVariant.copy(alpha = 0.5f)
                        )
                    )
                    // 内联错误提示（不使用 Toast）
                    if (inlineError != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(inlineError!!, fontSize = 12.sp, color = SplashError, modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { connect() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SplashPrimary, contentColor = Color.White)
                    ) {
                        if (phase == Phase.TESTING) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text("正在测试…", fontSize = 16.sp)
                        } else {
                            Text("连接", fontSize = 16.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    TextButton(
                        onClick = { connectDirect() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        if (phase == Phase.DIRECT) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = SplashPrimary)
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            if (phase == Phase.DIRECT) "正在直连…" else "直接连接 JM（跳过服务器）",
                            fontSize = 13.sp,
                            color = SplashOnSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
