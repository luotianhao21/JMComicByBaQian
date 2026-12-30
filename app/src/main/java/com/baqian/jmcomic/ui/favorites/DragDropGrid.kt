package com.baqian.jmcomic.ui.favorites

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil.ImageLoader
import com.baqian.jmcomic.data.local.CachedComic
import com.baqian.jmcomic.data.local.FavoriteFolderEntity
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.ui.components.ComicCard
import com.baqian.jmcomic.ui.components.ComicCardCornerRadius

/**
 * 收藏网格里的一格：可能是文件夹，也可能是本子。
 * 用 sealed class + 稳定 key（f_ / c_ 前缀）：文件夹与本子必须共用一个 LazyVerticalGrid，
 * 列数/滚动才一致；key 加前缀是为了两边 id 不撞车（否则会复用错位、拖拽高亮串格）。
 */
sealed class FavCell(val key: String) {
    data class Folder(
        val entity: FavoriteFolderEntity,
        val count: Int,
        val previews: List<String>
    ) : FavCell("f_${entity.id}")

    data class Comic(
        val entity: CachedComic,
        val tags: List<String>
    ) : FavCell("c_${entity.id}")
}

/** 拖拽期间的瞬时状态：只在网格内部使用，不放进 ViewModel（换页就丢，符合直觉） */
private class DragState {
    var draggedKey by mutableStateOf<String?>(null)
    var offset by mutableStateOf(Offset.Zero)
    var startRoot by mutableStateOf(Offset.Zero)
    var hoverFolderKey by mutableStateOf<String?>(null)
    var targetIndex by mutableStateOf(-1)

    /** 每个格子最近一次布局的根坐标矩形，用于「落点命中判定」 */
    val rects = mutableStateMapOf<String, Rect>()
}

/**
 * 收藏网格：文件夹 + 本子混排，支持「长按拖动排序 / 拖进文件夹 / 原地长按弹菜单」。
 *
 * 手势分工（本文件最需要小心的地方）：
 *  - 长按 → 拖动：`pointerInput` 自己实现，**在 Initial 阶段**取事件。
 *    为什么不用 detectDragGesturesAfterLongPress：它和卡片内部 combinedClickable 的长按检测
 *    会互相 consume（子节点先收到 Main 阶段事件），拖动会时灵时不灵。
 *    走 Initial 阶段 = 父节点先拿到事件，拖动一旦成立就先 consume，卡片的长按/点击自动作废；
 *    长按成立之前一律不消费，列表滚动与单击照常。
 *  - 原地长按（400ms 内没有任何位移）→ 弹管理菜单。**与拖动互斥**：
 *    菜单一旦弹出，本次手势立即结束，不会再变成拖动；拖动一旦开始也不会再弹菜单。
 *  - 拖到文件夹卡片上 → 整卡高亮，松手移入；在空白/本子上松手 → 按落点重排同层 sortIndex。
 *
 * 已知限制：拖拽期间不自动滚动（长列表需要先把目标滚进视野）。自动滚动与落点命中判定
 * 的坐标换算会互相打架，收益不值这个复杂度。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FavoritesGrid(
    cells: List<FavCell>,
    gridState: LazyGridState,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    /** 传 null = 用全局单例（cache_cover），与详情页共享缓存 */
    imageLoader: ImageLoader? = null,
    contentPadding: PaddingValues,
    onComicClick: (CachedComic) -> Unit,
    onFolderClick: (FavoriteFolderEntity) -> Unit,
    /** 原地长按：回调里拿到卡片在**根坐标**中的矩形，调用方自己换算成弹窗坐标 */
    onLongPressMenu: (FavCell, Rect) -> Unit,
    onMoveIntoFolder: (comicId: String, folderId: String) -> Unit,
    onReorder: (comicId: String, targetIndex: Int) -> Unit,
    /** 关闭拖拽（全部本子模式 / 搜索态）时长按仍然弹管理菜单，只是不进入拖动 */
    dragEnabled: Boolean = true,
    columns: Int = 3,
    modifier: Modifier = Modifier,
) {
    val ctrl = remember { DragState() }
    val haptic = LocalHapticFeedback.current

    // 回调闭包会捕获最新的 cells / 当前文件夹，pointerInput 里若直接捕获会拿到旧值
    val curOnMoveInto by rememberUpdatedState(onMoveIntoFolder)
    val curOnReorder by rememberUpdatedState(onReorder)
    val curOnMenu by rememberUpdatedState(onLongPressMenu)

    /** 落点 → 目标：先看有没有命中文件夹，否则取离落点最近的本子位 */
    fun resolveTarget(rootPos: Offset, draggedKey: String): Pair<FavCell.Folder?, Int> {
        cells.firstOrNull { it is FavCell.Folder && ctrl.rects[it.key]?.contains(rootPos) == true }
            ?.let { return (it as FavCell.Folder) to -1 }
        val comics = cells.filterIsInstance<FavCell.Comic>().filter { it.key != draggedKey }
        if (comics.isEmpty()) return null to -1
        // 插入位语义：命中最近的格子后，再看落点在它「之后」还是「之前」。
        // 只取 0..size-1 会导致最后一个位置永远拖不到（AUDIT-v1.1.1 P1-6）。
        var best = comics.size
        var bestDist = Float.MAX_VALUE
        comics.forEachIndexed { i, c ->
            val r = ctrl.rects[c.key] ?: return@forEachIndexed
            val d = (r.center - rootPos).getDistance()
            if (d < bestDist) {
                bestDist = d
                val sameRow = kotlin.math.abs(rootPos.y - r.center.y) < r.height / 2f
                val after = if (sameRow) rootPos.x > r.center.x else rootPos.y > r.center.y
                best = if (after) i + 1 else i
            }
        }
        return null to best.coerceIn(0, comics.size)
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = contentPadding,
    ) {
        items(cells, key = { it.key }, contentType = { if (it is FavCell.Folder) "folder" else "comic" }) { cell ->
            val dragged = ctrl.draggedKey == cell.key
            val hovered = ctrl.hoverFolderKey == cell.key
            Box(
                modifier = Modifier
                    .onGloballyPositioned { c -> ctrl.rects[cell.key] = c.boundsInRoot() }
                    .zIndex(if (dragged) 1f else 0f)
                    // 变换放在**内层**：若把 translation 加在带 pointerInput 的这一层，
                    // Compose 会用变换后的坐标派发事件，位移被自己抵消 → 跟手漂移（AUDIT-v1.1.1 P1-5）
                    .pointerInput(cell.key, selectionMode, dragEnabled) {
                        // 只有本子可拖：文件夹顺序由 sortOrder 管，且拖文件夹还要处理
                        // “拖进自己的子孙”这类非法落点，收益低、风险高（需求也只要求本子可拖）。
                        val comic = cell as? FavCell.Comic ?: return@pointerInput
                        if (selectionMode) return@pointerInput
                        awaitFavGesture(
                            longPressTimeout = viewConfiguration.longPressTimeoutMillis,
                            menuDelayMs = 400L,
                            allowDrag = dragEnabled,
                            onLongPress = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                            onDragStart = { localDown ->
                                val rect = ctrl.rects[cell.key]
                                ctrl.startRoot = (rect?.topLeft ?: Offset.Zero) + localDown
                                ctrl.draggedKey = cell.key
                                ctrl.offset = Offset.Zero
                                ctrl.hoverFolderKey = null
                                ctrl.targetIndex = -1
                            },
                            onDrag = { delta ->
                                ctrl.offset = delta
                                val (folder, index) = resolveTarget(ctrl.startRoot + delta, cell.key)
                                ctrl.hoverFolderKey = folder?.key
                                ctrl.targetIndex = index
                            },
                            onMenu = { ctrl.rects[cell.key]?.let { curOnMenu(cell, it) } },
                            onDrop = {
                                val hover = cells.firstOrNull { it.key == ctrl.hoverFolderKey } as? FavCell.Folder
                                val index = ctrl.targetIndex
                                if (hover != null) curOnMoveInto(comic.entity.id, hover.entity.id)
                                else if (index >= 0) curOnReorder(comic.entity.id, index)
                            },
                            onReset = {
                                ctrl.draggedKey = null
                                ctrl.offset = Offset.Zero
                                ctrl.hoverFolderKey = null
                                ctrl.targetIndex = -1
                            },
                        )
                    }
            ) {
              Box(
                modifier = Modifier.graphicsLayer {
                    if (dragged) {
                        translationX = ctrl.offset.x
                        translationY = ctrl.offset.y
                        // 轻微放大 + 投影：让「拿起来了」一眼可见；其它卡片不做让位动画，
                        // 但网格是固定格子布局，跳过动画也不会错位（只是原地留下空位）
                        scaleX = 1.06f
                        scaleY = 1.06f
                        shadowElevation = 10.dp.toPx()
                        shape = RoundedCornerShape(ComicCardCornerRadius)
                    }
                }
              ) {
                when (cell) {
                    is FavCell.Folder -> FolderCard(
                        name = cell.entity.name.ifBlank { "未命名文件夹" },
                        count = cell.count,
                        previews = cell.previews,
                        highlighted = hovered,
                        imageLoader = imageLoader,
                        onClick = { onFolderClick(cell.entity) },
                    )

                    is FavCell.Comic -> {
                        ComicCard(
                            comic = ComicItem(
                                id = cell.entity.id,
                                name = cell.entity.name,
                                author = cell.entity.author,
                                tags = cell.entity.tags,
                                cover = cell.entity.cover,
                            ),
                            onClick = { onComicClick(cell.entity) },
                            // 长按交给我们自己的手势：传空实现，避免卡片把长按当成“重刷封面”。
                            // 卡片的可点击语义（涟漪/TalkBack）仍然由它内部的 combinedClickable 提供。
                            onLongClick = {},
                            imageLoader = imageLoader,
                            // 收藏页的封面一律 pin 住：本地 CDN 磁盘到水位淘汰时不会删掉它们
                            pinCover = true,
                            suppressFavoriteBadge = true,
                        )
                        if (selectionMode && cell.entity.id in selectedIds) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp)
                            )
                        }
                    }
                }
              }
            }
        }
    }
}

/**
 * 收藏卡片手势：长按 → （原地不动 400ms → 菜单）或（有位移 → 拖动 → 松手落点）。
 *
 * 全程在 [PointerEventPass.Initial] 取事件：长按成立前**不消费**任何事件，
 * 列表还能正常滚动、单击还能进详情；长按成立后才开始 consume，
 * 卡片内部 clickable 的点击/长按随之作废 —— 这就是“拖动与长按菜单互斥”的落地方式。
 */
private suspend fun PointerInputScope.awaitFavGesture(
    longPressTimeout: Long,
    menuDelayMs: Long,
    allowDrag: Boolean,
    onLongPress: () -> Unit,
    onDragStart: (Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onMenu: () -> Unit,
    onDrop: () -> Unit,
    onReset: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)

        // 阶段 0：等长按超时。期间抬手或位移超过 touchSlop → 不是我们的手势（滚动/点击照常）
        val gaveUp = withTimeoutOrNull(longPressTimeout) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val ch = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                if (ch.changedToUpIgnoreConsumed()) return@withTimeoutOrNull true
                if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                    return@withTimeoutOrNull true
                }
            }
            @Suppress("UNREACHABLE_CODE") true
        }
        if (gaveUp != null) return@awaitEachGesture

        onLongPress()

        // 不允许拖动（全部本子 / 搜索态）：长按直接弹菜单，不再等 400ms
        if (!allowDrag) { onMenu(); return@awaitEachGesture }

        // 阶段 1：menuDelayMs 内没有位移 → 原地长按，弹管理菜单（弹完即结束，不会再变成拖动）
        var moved = false
        var last = Offset.Zero
        val dragging = withTimeoutOrNull(menuDelayMs) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val ch = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                if (ch.changedToUpIgnoreConsumed()) return@withTimeoutOrNull false
                val d = ch.position - down.position
                if (d.getDistance() > 0f) {
                    moved = true
                    last = d
                    ch.consume()
                    return@withTimeoutOrNull true
                }
            }
            false
        }
        if (dragging != true || !moved) {
            onMenu()
            return@awaitEachGesture
        }

        // 阶段 2：真正拖动，松手时回调落点
        onDragStart(down.position)
        onDrag(last)
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                if (ch.changedToUpIgnoreConsumed()) break
                val d = ch.position - down.position
                if (d != last) {
                    last = d
                    ch.consume()
                    onDrag(d)
                }
            }
            onDrop()
        } finally {
            onReset()
        }
    }
}
