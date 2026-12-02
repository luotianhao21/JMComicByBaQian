package com.baqian.jmcomic.ui.theme

import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeChild
import dev.chrisbanes.haze.materials.HazeMaterials

/**
 * 液态玻璃全局开关，由 [JMComicTheme] 依据用户偏好提供。
 * 开启后：主题把各类表面色半透明化；交互组件（导航栏、回到顶部、刷新、卡片等）
 * 进一步用 Haze 对背后内容做真实的高斯模糊折射（liquid-glass 观感）。
 */
val LocalLiquidGlass = staticCompositionLocalOf { false }

/** 全局 Haze 状态：液态玻璃开启时由 MainApp 提供（NavHost 为模糊源）；关闭时为 null。 */
val LocalHazeState = staticCompositionLocalOf<HazeState?> { null }

@Composable
fun liquidGlassEnabled(): Boolean = LocalLiquidGlass.current

/** 玻璃模式下的半透明色；关闭时返回原色。 */
@Composable
fun glassColor(base: Color, alpha: Float = 0.60f): Color =
    if (liquidGlassEnabled()) base.copy(alpha = alpha) else base

/** 玻璃高光描边（细边模拟玻璃边缘反光）。 */
@Composable
fun Modifier.glassBorder(shape: Shape): Modifier =
    if (liquidGlassEnabled()) this.border(0.7.dp, Color.White.copy(alpha = 0.18f), shape) else this

/** 轻量玻璃质感：外投影 + 高光描边（无背景模糊时用）。 */
@Composable
fun Modifier.glassEdge(shape: Shape, elevation: Dp = 10.dp): Modifier =
    if (liquidGlassEnabled()) this.shadow(elevation, shape).border(0.8.dp, Color.White.copy(alpha = 0.22f), shape) else this

/**
 * 液态玻璃背景折射模糊：液态玻璃开启且存在 Haze 源时，用 Haze 对背后内容做真实模糊；
 * 否则回退到 [glassEdge]（投影 + 高光边）的轻量玻璃质感。
 */
@Composable
fun Modifier.glassBlur(shape: Shape): Modifier {
    if (!liquidGlassEnabled()) return this
    val state = LocalHazeState.current ?: return this.glassEdge(shape)
    return this.hazeChild(state, shape, HazeMaterials.regular())
}
