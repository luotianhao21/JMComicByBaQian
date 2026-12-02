package com.baqian.jmcomic.ui.theme

// 自定义主题数据模型：颜色用 Long 存 ARGB（如 0xFF121212），方便 Color(long) 转换；整体用 Gson 序列化存入 DataStore
data class CustomTheme(
    val id: String,           // UUID 字符串
    val name: String,
    val dark: Boolean,        // 是否深色底（决定状态栏明暗）
    val background: Long,
    val surface: Long,
    val surfaceVariant: Long,
    val onBackground: Long,
    val onSurface: Long,
    val onSurfaceVariant: Long,
    val primary: Long,
    val secondary: Long,
    val accent: Long          // tertiary
)
