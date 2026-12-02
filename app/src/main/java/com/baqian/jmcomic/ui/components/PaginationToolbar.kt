package com.baqian.jmcomic.ui.components

import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.baqian.jmcomic.data.local.PreferenceManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

// 展开态各行固定高度（dp），用于点按分区判定
private const val H_COLLAPSE = 34f
private const val H_UP = 40f
private const val H_PAGE = 30f
private const val H_DOWN = 40f
private const val TOOLBAR_WIDTH = 46f
private const val COLLAPSED_HEIGHT = 48f
private const val EXPANDED_HEIGHT = H_COLLAPSE + H_UP + H_PAGE + H_DOWN

/**
 * 侧边可拖拽翻页工具栏。
 * - 长按工具栏任意位置即可拖拽，松手自动吸附到最近的左/右边
 * - 点按对应区域：收起 / 上一页 / 页码跳转 / 下一页
 * - 位置（左/右 + 垂直比例）持久化；受 prefs.pagToolbarEnabled 控制
 */
@Composable
fun DraggablePaginationToolbar(
    currentPage: Int,
    totalPages: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onJumpToPage: (Int) -> Unit,
    prefs: PreferenceManager,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current.density
    val enabled by prefs.pagToolbarEnabled.collectAsState(initial = true)
    if (!enabled) return

    var side by remember { mutableStateOf("right") }
    var yFraction by remember { mutableStateOf(0.4f) }
    var collapsed by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var toolbarSize by remember { mutableStateOf(IntSize.Zero) }
    var dragPos by remember { mutableStateOf<Offset?>(null) }
    var isDocked by remember { mutableStateOf(true) }
    var grabLocal by remember { mutableStateOf(Offset.Zero) }
    var snapJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    var showJump by remember { mutableStateOf(false) }
    var jumpPage by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        side = prefs.pagToolbarSide.first()
        yFraction = prefs.pagToolbarY.first()
        loaded = true
    }

    if (showJump) {
        AlertDialog(
            onDismissRequest = { showJump = false },
            title = { Text("跳转到页面") },
            text = {
                OutlinedTextField(
                    value = jumpPage,
                    onValueChange = { jumpPage = it.filter { c -> c.isDigit() } },
                    label = { Text("页码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = jumpPage.toIntOrNull()
                    if (p != null && p in 1..totalPages) { onJumpToPage(p); showJump = false }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showJump = false }) { Text("取消") } }
        )
    }

    val gestureModifier = Modifier.pointerInput(collapsed) {
        toolbarGestures(
            collapsed = collapsed,
            onTapZone = { zone ->
                if (collapsed) {
                    if (zone == 0) collapsed = false
                } else {
                    when (zone) {
                        0 -> collapsed = true
                        1 -> if (currentPage > 1) onPrev()
                        2 -> showJump = true
                        3 -> if (currentPage < totalPages) onNext()
                    }
                }
            },
            onLongPressStart = { local ->
                snapJob?.cancel()
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                grabLocal = local
                val maxScrollY = (containerSize.height - toolbarSize.height).coerceAtLeast(0)
                val baseX = if (side == "left") 0f else (containerSize.width - toolbarSize.width).toFloat()
                val baseY = (yFraction * containerSize.height).coerceIn(0f, maxScrollY.toFloat())
                dragPos = Offset(baseX, baseY)
                isDocked = true
            },
            onDrag = { local ->
                // 绝对坐标跟随：工具栏基点 = 手指绝对坐标 - 抓取偏移，1:1 跟手无漂移
                val cur = dragPos
                if (cur != null) {
                    val newPos = cur + (local - grabLocal)
                    dragPos = newPos
                    if (containerSize.width > 0 && toolbarSize.width > 0) {
                        val thresh = 6f * density
                        isDocked = newPos.x <= thresh || newPos.x >= containerSize.width - toolbarSize.width - thresh
                    }
                }
            },
            onDragEnd = {
                val pos = dragPos
                if (pos != null && containerSize.width > 0 && toolbarSize.width > 0) {
                    val maxScrollY = (containerSize.height - toolbarSize.height).coerceAtLeast(1)
                    val newSide = if (pos.x + toolbarSize.width / 2f < containerSize.width / 2f) "left" else "right"
                    val targetX = if (newSide == "left") 0f else (containerSize.width - toolbarSize.width).toFloat()
                    val clampedTopY = pos.y.coerceIn(0f, maxScrollY.toFloat())
                    val newY = (clampedTopY / containerSize.height).coerceIn(0f, 1f)
                    // 丝滑吸附到边缘
                    snapJob = scope.launch {
                        animate(
                            initialValue = pos.x,
                            targetValue = targetX,
                            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)
                        ) { v, _ -> dragPos = Offset(v, clampedTopY) }
                        side = newSide; yFraction = newY
                        isDocked = true
                        dragPos = null
                        prefs.setPagToolbar(newSide, newY)
                    }
                } else {
                    dragPos = null
                    isDocked = true
                }
            }
        )
    }

    // 折叠/展开过渡：弹性高度 + 内容交叉淡化
    val expandFraction by animateFloatAsState(
        targetValue = if (collapsed) 0f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "expand"
    )
    val animatedHeight = (COLLAPSED_HEIGHT + (EXPANDED_HEIGHT - COLLAPSED_HEIGHT) * expandFraction).dp
    // 离边时方正边角弹性变圆角
    val edgeRadius by animateDpAsState(
        targetValue = if (isDocked) 0.dp else 12.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "edgeRadius"
    )
    val innerRadius = 12.dp

    Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { containerSize = it.size }) {
        if (loaded) {
            val onPrimary = MaterialTheme.colorScheme.onSurfaceVariant
            val accent = MaterialTheme.colorScheme.primary
            // 弹性动画会过冲到负值，圆角钳制为非负避免崩溃
            val safeEdge = edgeRadius.coerceAtLeast(0.dp)
            val shape = if (side == "left")
                RoundedCornerShape(topStart = safeEdge, bottomStart = safeEdge, topEnd = innerRadius, bottomEnd = innerRadius) else
                RoundedCornerShape(topStart = innerRadius, bottomStart = innerRadius, topEnd = safeEdge, bottomEnd = safeEdge)

            Surface(
                modifier = Modifier
                    .width(TOOLBAR_WIDTH.dp)
                    .height(animatedHeight)
                    .graphicsLayer {
                        // 在绘制阶段读取位移状态，避免拖拽时触发重组/重排，保证跟手
                        // 以左上角相对容器高度锚定（与工具栏高度无关）：切换形态时左上角不动，向下伸缩
                        val maxScrollY = (containerSize.height - toolbarSize.height).coerceAtLeast(0)
                        val baseX = if (side == "left") 0f else (containerSize.width - toolbarSize.width).toFloat()
                        val baseY = (yFraction * containerSize.height).coerceIn(0f, maxScrollY.toFloat())
                        val p = dragPos ?: Offset(baseX, baseY)
                        translationX = p.x
                        translationY = p.y.coerceIn(0f, maxScrollY.toFloat())
                    }
                    .onGloballyPositioned { if (toolbarSize != it.size) toolbarSize = it.size }
                    .then(gestureModifier),
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 8.dp,
                tonalElevation = 4.dp
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // 展开内容
                    Column(modifier = Modifier.fillMaxWidth().alpha(expandFraction.coerceIn(0f, 1f))) {
                        ToolbarRow(H_COLLAPSE) {
                            Icon(
                                if (side == "left") Icons.Filled.ChevronLeft else Icons.Filled.ChevronRight,
                                "收起", modifier = Modifier.size(20.dp), tint = onPrimary
                            )
                        }
                        ToolbarRow(H_UP) {
                            Icon(
                                Icons.Filled.KeyboardArrowUp, "上一页", modifier = Modifier.size(24.dp),
                                tint = if (currentPage > 1) accent else onPrimary.copy(alpha = 0.35f)
                            )
                        }
                        Box(
                            modifier = Modifier.fillMaxWidth().height(H_PAGE.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (totalPages >= 9999) "$currentPage" else "$currentPage/$totalPages",
                                fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        ToolbarRow(H_DOWN) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown, "下一页", modifier = Modifier.size(24.dp),
                                tint = if (currentPage < totalPages) accent else onPrimary.copy(alpha = 0.35f)
                            )
                        }
                    }
                    // 折叠把手
                    Box(
                        modifier = Modifier.fillMaxSize().alpha((1f - expandFraction).coerceIn(0f, 1f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (side == "left") Icons.Filled.ChevronRight else Icons.Filled.ChevronLeft,
                            "展开", modifier = Modifier.size(24.dp), tint = accent
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolbarRow(height: Float, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().height(height.dp),
        contentAlignment = Alignment.Center
    ) { content() }
}

/** 统一手势：短按触发分区点击，长按进入拖拽。 */
private suspend fun PointerInputScope.toolbarGestures(
    collapsed: Boolean,
    onTapZone: (Int) -> Unit,
    onLongPressStart: (Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
) {
    // 分区边界（像素）：PointerInputScope 本身是 Density，可直接 toPx()
    val y1 = H_COLLAPSE.dp.toPx()
    val y2 = y1 + H_UP.dp.toPx()
    val y3 = y2 + H_PAGE.dp.toPx()
    val zoneForY: (Float) -> Int = { y ->
        if (collapsed) 0 else when {
            y < y1 -> 0
            y < y2 -> 1
            y < y3 -> 2
            else -> 3
        }
    }
    while (true) {
        try {
            awaitPointerEventScope {
                val down = awaitFirstDown(requireUnconsumed = false)
                val longPress = awaitLongPressOrCancellation(down.id)
                if (longPress == null) {
                    // 长按前已抬手 → 视为点按；立即退出作用域，避免使用已被取消的指针流
                    onTapZone(zoneForY(down.position.y))
                    return@awaitPointerEventScope
                }
                // 长按成功，作用域健康，进入拖拽
                onLongPressStart(down.position)
                var dragging = true
                while (dragging) {
                    val change = awaitPointerEvent().changes.firstOrNull()
                    if (change == null || !change.pressed) {
                        dragging = false
                    } else {
                        onDrag(change.position)
                        change.consume()
                    }
                }
                onDragEnd()
            }
        } catch (e: CancellationException) {
            throw e // 尊重真正的协程取消（如页面退出）
        } catch (e: Exception) {
            // 其它手势异常自愈，继续监听下一次手势
        }
    }
}
