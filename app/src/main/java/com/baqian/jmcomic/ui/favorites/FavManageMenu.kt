package com.baqian.jmcomic.ui.favorites

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt

/**
 * 管理菜单的一项。
 * children 非空 = 二级菜单（本项目只用来放「移入文件夹」，动态列出当前层的文件夹）。
 */
data class FavMenuAction(
    val label: String,
    val icon: ImageVector,
    val danger: Boolean = false,
    val enabled: Boolean = true,
    val children: List<FavMenuAction> = emptyList(),
    val onClick: () -> Unit = {},
)

private val MENU_WIDTH = 210.dp
private val ROW_HEIGHT = 44.dp
private val HEADER_HEIGHT = 36.dp
private val MENU_PAD = 6.dp
private val MENU_GAP = 6.dp

/**
 * 卡片管理菜单（原地长按弹出）。
 *
 * 定位方式：调用方给的是卡片在**容器坐标**里的矩形（由 `onGloballyPositioned` 的
 * `boundsInRoot()` 减去容器原点得到），这里用 `Popup` + `Alignment.TopStart` + offset
 * 摆放 —— Popup 的 offset 是相对**调用点父布局**的左上角，所以只要 Popup 写在同一个
 * 容器 Box 里，坐标就是一致的，不会出现「状态栏高度差」导致的偏移。
 *
 * 上下翻转：卡片上方放不下就放到下方；两侧同样夹紧在容器内。
 * 二级菜单（移入文件夹）在原地切换内容，不再叠一层弹窗 —— 弹窗套弹窗容易丢 back 键。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FavManageMenu(
    anchor: Rect,
    containerSize: Size,
    actions: List<FavMenuAction>,
    onDismiss: () -> Unit,
) {
    // 二级菜单栈：空 = 一级菜单
    var path by remember { mutableStateOf<List<FavMenuAction>>(emptyList()) }
    val current = path.lastOrNull()
    val entries = current?.children ?: actions

    val density = LocalDensity.current
    val headerH = if (current != null) HEADER_HEIGHT else 0.dp
    val menuH = ROW_HEIGHT * entries.size + headerH + MENU_PAD * 2

    val wpx = with(density) { MENU_WIDTH.toPx() }
    val hpx = with(density) { menuH.toPx() }
    val gapPx = with(density) { MENU_GAP.toPx() }

    // 默认放在卡片上方（手指正压着卡片，上方不挡视线）；上方空间不足则翻到下方
    var y = anchor.top - hpx - gapPx
    if (y < 0f) y = anchor.bottom + gapPx
    if (y + hpx > containerSize.height) y = (containerSize.height - hpx).coerceAtLeast(0f)
    var x = anchor.left
    if (x + wpx > containerSize.width) x = (containerSize.width - wpx).coerceAtLeast(0f)
    if (x < 0f) x = 0f

    Popup(
        alignment = Alignment.TopStart,
        offset = IntOffset(x.roundToInt(), y.roundToInt()),
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = true,              // 让返回键先关菜单
            dismissOnClickOutside = true,
            clippingEnabled = false,
            usePlatformDefaultWidth = false,
        )
    ) {
        Card(
            modifier = Modifier.width(MENU_WIDTH),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
                    .compositeOver(MaterialTheme.colorScheme.background)
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
        ) {
            Column(modifier = Modifier.padding(vertical = MENU_PAD)) {
                if (current != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(HEADER_HEIGHT)
                            .clickable { path = path.dropLast(1) }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.ArrowBack, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(current.label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
                entries.forEach { action ->
                    val tint = when {
                        !action.enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        action.danger -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ROW_HEIGHT)
                            .clickable(enabled = action.enabled) {
                                if (action.children.isNotEmpty()) {
                                    path = path + action
                                } else {
                                    action.onClick()
                                    onDismiss()
                                }
                            }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(action.icon, null, modifier = Modifier.size(18.dp), tint = tint)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            action.label,
                            fontSize = 13.sp,
                            color = tint,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (action.children.isNotEmpty()) {
                            Icon(
                                Icons.Filled.ChevronRight, null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
