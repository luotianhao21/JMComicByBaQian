package com.baqian.jmcomic.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.baqian.jmcomic.data.local.PreferenceManager

private val DarkScheme = darkColorScheme(primary=DarkPrimary,secondary=DarkSecondary,tertiary=Accent,background=DarkBg,surface=DarkSurface,surfaceVariant=DarkSurfaceVariant,onPrimary=Color.White,onSecondary=Color.White,onTertiary=Color.White,onBackground=DarkOnBg,onSurface=DarkOnSurface,onSurfaceVariant=DarkOnSurfaceVariant)
private val LightScheme = lightColorScheme(primary=LightPrimary,secondary=LightSecondary,tertiary=Accent,background=LightBg,surface=LightSurface,surfaceVariant=LightSurfaceVariant,onPrimary=Color.White,onSecondary=Color.White,onTertiary=Color.White,onBackground=LightOnBg,onSurface=LightOnSurface,onSurfaceVariant=LightOnSurfaceVariant)

@Composable
fun JMComicTheme(prefs: PreferenceManager, content: @Composable () -> Unit) {
    val themeMode by prefs.theme.collectAsState(initial="dark")
    val customPrimary by prefs.primary.collectAsState(initial=DarkPrimary.toArgb())
    val liquidGlass by prefs.liquidGlass.collectAsState(initial=false)
    val customThemes by prefs.customThemes.collectAsState(initial=emptyList())
    val systemDark = isSystemInDarkTheme()
    // 若 themeMode 命中某个自定义主题 id，则用其配色；否则走默认深/浅色
    val activeCustom = customThemes.find { it.id == themeMode }
    val isDark = if (activeCustom != null) activeCustom.dark else when(themeMode) { "light"->false; "system"->systemDark; else->true }
    val baseScheme = if (activeCustom != null) {
        val base = if (activeCustom.dark) darkColorScheme() else lightColorScheme()
        base.copy(
            background = Color(activeCustom.background),
            surface = Color(activeCustom.surface),
            surfaceVariant = Color(activeCustom.surfaceVariant),
            onBackground = Color(activeCustom.onBackground),
            onSurface = Color(activeCustom.onSurface),
            onSurfaceVariant = Color(activeCustom.onSurfaceVariant),
            primary = Color(activeCustom.primary),
            secondary = Color(activeCustom.secondary),
            tertiary = Color(activeCustom.accent),
        )
    } else if (isDark) DarkScheme else LightScheme
    // 液态玻璃：把各类表面色半透明化，Material3 组件（卡片 / TopAppBar / NavigationBar / 按钮 / 输入框 / 对话框等）随之呈现玻璃质感
    val scheme = if (liquidGlass) baseScheme.copy(
        surface = baseScheme.surface.copy(alpha = 0.60f),
        surfaceVariant = baseScheme.surfaceVariant.copy(alpha = 0.58f),
        surfaceContainerLowest = baseScheme.surfaceContainerLowest.copy(alpha = 0.55f),
        surfaceContainerLow = baseScheme.surfaceContainerLow.copy(alpha = 0.58f),
        surfaceContainer = baseScheme.surfaceContainer.copy(alpha = 0.60f),
        surfaceContainerHigh = baseScheme.surfaceContainerHigh.copy(alpha = 0.64f),
        surfaceContainerHighest = baseScheme.surfaceContainerHighest.copy(alpha = 0.68f),
        secondaryContainer = baseScheme.secondaryContainer.copy(alpha = 0.60f),
        tertiaryContainer = baseScheme.tertiaryContainer.copy(alpha = 0.60f),
    ) else baseScheme
    val view = LocalView.current
    SideEffect { (view.context as Activity).window.statusBarColor = baseScheme.background.toArgb(); WindowCompat.getInsetsController((view.context as Activity).window, view).isAppearanceLightStatusBars = !isDark }
    CompositionLocalProvider(LocalLiquidGlass provides liquidGlass) {
        MaterialTheme(colorScheme=scheme, content=content)
    }
}
