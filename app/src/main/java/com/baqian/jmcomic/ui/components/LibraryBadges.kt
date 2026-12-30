package com.baqian.jmcomic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.baqian.jmcomic.data.local.DownloadEntity
import com.baqian.jmcomic.data.model.LibraryBadgeState

/**
 * 全站卡片徽标（v1.2.5）。
 *
 * ── 为什么是 CompositionLocal 而不是每个页面各自传参 ──────────────────────────
 * 徽标要出现在**每一个**卡片位：首页板块、最新上传、搜索、分类、收藏、历史、
 * 详情页相关推荐……如果每处都多一个 `badges: LibraryBadgeState` 参数，等于把这一个
 * 装饰性需求扩散到十几处签名里，任何一个页面漏传就静默丢徽标。
 * 用 `staticCompositionLocalOf`（而不是 `compositionLocalOf`）：状态在 NavHost 之上
 * 一次提供、生命周期内极少变化，static 版本没有读取侧快照追踪的开销，读数近乎免费；
 * 万一真变化了，CompositionLocalProvider 会让 provider 之下的读取者整段重组 —— 对
 * 「一次收藏 = 全站徽标刷新」这种低频事件完全可以接受，代价换来的是每张卡片零查询。
 *
 * 默认值 `LibraryBadgeState()` = 空表 = 没有徽标：任何忘记接 provider 的场景（预览、
 * 单测、新加的页面）都只会「不显示徽标」，而不是崩溃或显示脏数据。
 */
val LocalLibraryBadges = staticCompositionLocalOf { LibraryBadgeState() }

/** 把全站徽标快照供到下面整棵 UI 树；调用点在 MainApp，包住 NavHost。 */
@Composable
fun LibraryBadgesProvider(
    state: LibraryBadgeState,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalLibraryBadges provides state, content = content)
}

/**
 * 下载徽标三态。
 *
 * 只有「完成」和「未完成」两档是用户能感知的差别（未完成再细分运行中/暂停/失败意义不大：
 * 卡片上都是一枚“还没下完”的图标，点进去才有进度条）。NONE 表示这枚卡片没有下载记录。
 */
enum class DownloadBadge { NONE, PARTIAL, DONE }

/** 一张卡片最终该显示的徽标集合。纯数据，可直接参与 Compose 的稳定性判断。 */
data class CardBadges(
    val favorite: Boolean = false,
    val download: DownloadBadge = DownloadBadge.NONE
) {
    /** 两枚都没有时调用方不必渲染任何占位（不占位，避免封面留白） */
    val isEmpty: Boolean get() = !favorite && download == DownloadBadge.NONE
}

/**
 * 纯函数：算出这张卡片该显示哪些徽标。
 *
 * 收藏徽标有两个**互相独立**的抑制开关，语义不同，不要混用：
 *  - [showFavoriteButton] = 这张卡上**已经有一枚可点的收藏红心按钮**（卡片左上角）。
 *    再叠一枚只读红心徽标，用户会以为其中一个是开关。
 *  - [suppressFavoriteBadge] = **这一页整体就是收藏列表**。卡片上并没有红心按钮，
 *    但整页每张卡都必然收藏，「已收藏」徽标零信息量，只会糊在封面上。
 *    某处同时给两个开关（页面本身是收藏页、又给卡片配了红心按钮）也不会出问题 —— 就是更严格地不显示。
 *
 * @param comicId 漫画 id；空/空白直接判「无徽标」（脏数据不该变成一枚无名徽标）
 * @param state 全站徽标快照
 * @param showFavoriteButton 卡片自带的收藏红心按钮（见上）
 * @param suppressFavoriteBadge 整页都是收藏（见上）；只影响收藏徽标，**不影响**下载徽标的判定
 */
fun cardBadges(
    comicId: String,
    state: LibraryBadgeState,
    showFavoriteButton: Boolean = false,
    suppressFavoriteBadge: Boolean = false
): CardBadges {
    if (comicId.isBlank()) return CardBadges()
    val favorite = !showFavoriteButton && !suppressFavoriteBadge && comicId in state.favorites
    val status = state.downloads[comicId]
    val download = when {
        status == null -> DownloadBadge.NONE
        status == DownloadEntity.STATUS_DONE -> DownloadBadge.DONE
        else -> DownloadBadge.PARTIAL
    }
    return CardBadges(favorite = favorite, download = download)
}

/**
 * 徽标配色：暗底上要够亮但不过饱和，避免在浅色封面上被“吃掉”。
 *
 * 圆底不透明度 0.72 是**按白底封面 ≥3:1 反推的下限**（E-P1-4）：
 * 漫画封面大量是白底，而徽标圆底是黑色半透明叠在封面上，透明度直接决定下限对比度。
 *  - 0.58：白底合成后约 #6B6B6B，粉心 #FF6B81 只有 1.95:1、绿字 2.16:1 —— 不达标；
 *  - 0.72：白底 3.40:1、浅色占位封面（surfaceVariant 60%）3.62:1、深色占位 8.6:1，
 *    绿/白两枚图标也同步提到达标区间。再压 0.72 以下就掉到 3:1 之下，别再调回去。
 */
private val BadgeFavoriteTint = Color(0xFFFF6B81)
private val BadgeDoneTint = Color(0xFF7BE3A4)
private val BadgePartialTint = Color.White.copy(alpha = 0.85f)
private val BadgeBackground = Color.Black.copy(alpha = 0.72f)

/**
 * 卡片上的徽标行 —— 全站唯一实现。
 *
 * 只画 Row，**不负责位置**：调用方给 `modifier`（通常是
 * `Modifier.align(Alignment.BottomStart).padding(4.dp)`）。这样 ComicCard 的封面角落、
 * 历史页 60×80 的小缩略图、将来别的卡片位，位置与内边距各自由调用点决定，尺寸与配色统一。
 *
 * 两枚都没有时不渲染任何东西（连空 Row 都不留），保证封面布局与 v1.2.4 完全一致。
 */
@Composable
fun ComicBadgeChips(
    badges: CardBadges,
    modifier: Modifier = Modifier
) {
    if (badges.isEmpty) return
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (badges.favorite) {
            BadgeChip(
                icon = Icons.Filled.Favorite,
                tint = BadgeFavoriteTint,
                contentDescription = "已收藏"
            )
        }
        when (badges.download) {
            DownloadBadge.DONE -> BadgeChip(
                icon = Icons.Filled.DownloadDone,
                tint = BadgeDoneTint,
                contentDescription = "已下载"
            )
            DownloadBadge.PARTIAL -> BadgeChip(
                icon = Icons.Filled.Download,
                tint = BadgePartialTint,
                contentDescription = "已下载部分"
            )
            DownloadBadge.NONE -> Unit
        }
    }
}

/** 单枚徽标：18dp 半透明黑圆底 + 11dp 图标，保证在任意封面图上都能看清 */
@Composable
private fun BadgeChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    contentDescription: String
) {
    Box(
        modifier = Modifier.size(18.dp).clip(CircleShape).background(BadgeBackground),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(11.dp)
        )
    }
}