package com.baqian.jmcomic.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 骨架屏（shimmer）组件集。
 *
 * 本轮（v1.1 UI 审计 P1-8 / P1-18 / P2-8）改了三件事，改法的“为什么”逐条写在各处：
 * 1. 颜色：不再只靠 10%–32% 的 tone 叠色（那只有 1.1–1.9:1，深色下几乎看不见），
 *    改成「从卡面出发、朝远离底色的方向混 40%」——深底混白 / 浅底混黑，
 *    实测相对卡面 2.8–3.6:1（附录算术见 [SKELETON_MIX_ALPHA]）。
 * 2. 动画：整块 alpha 呼吸 → 一条横向渐变扫光；并且**全页只有一组 infiniteTransition**，
 *    由 [SkeletonShimmer] 提供、所有 [SkeletonBox] 共享。单屏原本 27–36 组 60fps 动画的问题消失。
 * 3. 尺寸：与真实组件（ComicCard / ComicHorizontalRow / 历史行 / 标签卡）逐项对齐，
 *    数值集中在 [SkeletonSpec]，加载完成时不再整体跳一下。
 */

/** 骨架块尺寸单一可信源：数值直接来自真实组件，改这里 = 同时改骨架与真图。 */
object SkeletonSpec {
    /** 横向板块卡片宽：`ComicHorizontalRow` 的 `Box(Modifier.width(130.dp))` */
    val CardWidth: Dp = 130.dp
    /** 卡片文字区：`ComicCard` 的 `Column(Modifier.padding(6.dp).height(52.dp))` */
    val CardTextHeight: Dp = 52.dp
    val CardPadding: Dp = 6.dp
    /** 标题两行：真实 2 行 × lineHeight 16sp = 32dp；作者行占 16dp → 文字区共 48dp */
    val CardTitleLine: Dp = 14.dp
    val CardTitleGap: Dp = 4.dp
    val CardAuthorLine: Dp = 12.dp
    /** 板块标题行：真实 = TextButton(40dp) + 上下各 4dp = 48dp */
    val SectionHeaderHeight: Dp = 48.dp
    /** 「最新上传」标题：真实 = Spacer(8dp) + Text(18sp, 上下各 4dp) ≈ 40dp */
    val LatestHeaderHeight: Dp = 40.dp
    /** 观看历史行：真实 = Card(内边距 8dp×2) + 缩略图 80dp = 96dp */
    val HistoryRowHeight: Dp = 96.dp
    /** 单列块行（标签收藏）：真实 = 卡片 60dp + 4dp×2 外间距 = 68dp 一行 */
    val TagCardInnerPadding: Dp = 4.dp
    /** 详情页操作区行高：真实 = 开始阅读 / 收藏 / 下载三个按钮共同的 `height(46.dp)` */
    val ActionButtonHeight: Dp = 46.dp
    /** 详情页图标按钮宽：真实 = `Modifier.size(width = 44.dp, height = 46.dp)` 的收藏与下载 */
    val ActionIconWidth: Dp = 44.dp
}

/**
 * 灰块相对「它所处的表面」的混色强度。
 *
 * 为什么是 0.40：审计要求相对卡面 ≥2.5:1。按 token 算术：
 * - 深色卡面 #262C37，白 @0.40 → #7C7F85，对比 3.6:1（2.5:1 只需 0.28）
 * - 浅色卡面 #E5E8F0，黑 @0.40 → #8A8C90，对比 2.8:1（2.5:1 需要 0.36）
 * - 液态玻璃（surfaceVariant alpha 0.58）合成后卡面变化极小，仍在 2.6:1 以上
 * 取 0.40 同时满足深浅两套主题，并留出微光扫过时的余量。
 */
private const val SKELETON_MIX_ALPHA = 0.40f

/** 扫光条相对灰块的提亮比例（往“更亮的一端”混 45%，深浅主题都是“亮带扫过”） */
private const val SKELETON_SHEEN_ALPHA = 0.45f

/** 扫光一个周期时长；1.2s 是一次缓慢横掠，比 alpha 呼吸更不像“闪烁” */
private const val SKELETON_PERIOD_MS = 1200

/** 骨架默认底色：卡面（与 ComicCard 的 containerColor 完全同色），保证“相对卡面”的对比较可算 */
@Composable
private fun defaultSkeletonSurface(): Color =
    MaterialTheme.colorScheme.surfaceVariant.compositeOver(MaterialTheme.colorScheme.background)

/**
 * 灰块与底色之间的“骨头色”。
 *
 * 注意不要把 tone 直接乘 alpha 叠上去：onSurfaceVariant 在浅色主题下是深灰、
 * 深色主题下是浅灰，方向一致但强度不够（0.46 也只有 1.9–2.4:1）。
 * 这里改成「朝白或朝黑」的绝对方向混色，强度与主题无关，阅读器纯黑页也成立。
 */
private fun skeletonBone(surface: Color): Color {
    val away = if (surface.luminance() < 0.5f) Color.White else Color.Black
    return away.copy(alpha = SKELETON_MIX_ALPHA).compositeOver(surface)
}

/** 扫光条颜色：永远比骨头色更亮（深色主题往 onSurface 走，浅色主题往 background 走） */
@Composable
private fun skeletonSheen(bone: Color): Color {
    val lighter = if (bone.luminance() < 0.5f) MaterialTheme.colorScheme.onSurface
    else MaterialTheme.colorScheme.background
    return lerp(bone, lighter, SKELETON_SHEEN_ALPHA)
}

/**
 * 扫光相位（0..1）。
 *
 * 刻意用 `State` 而不是 `Float` 往下传：灰块在**绘制阶段**读 `.value`，
 * 于是每帧只重绘、不重组。若传 Float，读取点会回到 [SkeletonShimmer] 的组合作用域，
 * 等于每秒 60 次重组整屏骨架——那正是要修掉的问题。
 */
val LocalSkeletonProgress = staticCompositionLocalOf<State<Float>> { mutableFloatStateOf(0.33f) }

/**
 * 一页只开一组骨架动画。
 *
 * 用法：把会渲染骨架的那段内容整体包进来（可以包整个 LazyColumn，
 * 不必逐项包），页内所有 [SkeletonBox] 共享同一组 infiniteTransition；
 * `active = false` 时不创建动画，只提供一个静态相位。
 */
@Composable
fun SkeletonShimmer(active: Boolean = true, content: @Composable () -> Unit) {
    val progress: State<Float> = if (active) {
        val transition = rememberInfiniteTransition(label = "skeletonShimmer")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = SKELETON_PERIOD_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "skeletonPhase"
        )
    } else {
        // 非加载态：不建动画（省掉每分钟 3000 次空转的动画帧），相位固定在一个好看的位置
        remember { mutableFloatStateOf(0.33f) }
    }
    CompositionLocalProvider(LocalSkeletonProgress provides progress) { content() }
}

/**
 * 骨架块。
 *
 * @param on 这块灰块“坐在”什么颜色上；默认是卡片面。
 *           对比度是按它算的，所以换背景的调用方（例如阅读器纯黑页）最好把它一起传进来。
 */
@Composable
fun SkeletonBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(6.dp),
    on: Color = defaultSkeletonSurface()
) {
    val phase = LocalSkeletonProgress.current
    val bone = skeletonBone(on)
    val sheen = skeletonSheen(bone)
    Box(
        modifier = modifier
            .clip(shape)
            .drawBehind {
                // 底色（不透明，避免半透明灰块在液态玻璃卡面上二次混合而变糊）
                drawRect(color = bone)
                // 扫光：一条横向渐变带，相位 0..1 期间从左侧外沿平移到右侧外沿
                val band = size.width * 0.9f
                val centerX = -band + (size.width + band * 2f) * phase.value
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(sheen.copy(alpha = 0f), sheen, sheen.copy(alpha = 0f)),
                        start = Offset(centerX - band, 0f),
                        end = Offset(centerX + band, 0f)
                    )
                )
            }
    )
}

/**
 * 卡片骨架：封面（0.7 比例）+ 标题两行 + 作者行。
 *
 * 尺寸与 [ComicCard] 逐项一致：封面 [ComicCardCoverAspect]、卡片圆角 [ComicCardCornerRadius]，
 * 文字区 padding 6dp + 52dp，内部 48dp 的结构块再细分到 14/14/12（真实是 16sp 两行 + 11sp 一行）。
 *
 * 几何**不写字面量**：`ComicCard` 改了比例或圆角，这里跟着变，否则加载完成时会跳一下。
 *
 * @param width 固定宽度；横向板块传 [SkeletonSpec.CardWidth]（130dp），网格场景传 null 由 weight 分配
 */
@Composable
fun SkeletonComicCard(modifier: Modifier = Modifier, width: Dp? = null) {
    val face = defaultSkeletonSurface()
    Card(
        modifier = if (width != null) modifier.width(width) else modifier.fillMaxWidth(),
        shape = RoundedCornerShape(ComicCardCornerRadius),
        colors = CardDefaults.cardColors(containerColor = face)
    ) {
        Column {
            // 封面：与 ComicCard 的封面比例同源（同一个常量，不是抄来的 0.7f）
            SkeletonBox(
                modifier = Modifier.fillMaxWidth().aspectRatio(ComicCardCoverAspect),
                shape = RoundedCornerShape(topStart = ComicCardCornerRadius, topEnd = ComicCardCornerRadius),
                on = face
            )
            // 文字区：外框与真实卡片同一条 modifier（padding 6dp + 高度 52dp），内部结构 48dp
            Column(modifier = Modifier.padding(SkeletonSpec.CardPadding).height(SkeletonSpec.CardTextHeight)) {
                Column(modifier = Modifier.height(48.dp)) {
                    // 标题第一行
                    SkeletonBox(
                        modifier = Modifier.fillMaxWidth().height(SkeletonSpec.CardTitleLine),
                        shape = RoundedCornerShape(3.dp),
                        on = face
                    )
                    Spacer(modifier = Modifier.height(SkeletonSpec.CardTitleGap))
                    // 标题第二行（真实第二行通常不满行，给个短一点的长度更像文字）
                    SkeletonBox(
                        modifier = Modifier.fillMaxWidth(0.72f).height(SkeletonSpec.CardTitleLine),
                        shape = RoundedCornerShape(3.dp),
                        on = face
                    )
                    Spacer(modifier = Modifier.height(SkeletonSpec.CardTitleGap))
                    // 作者行
                    SkeletonBox(
                        modifier = Modifier.fillMaxWidth(0.45f).height(SkeletonSpec.CardAuthorLine),
                        shape = RoundedCornerShape(3.dp),
                        on = face
                    )
                }
            }
        }
    }
}

/**
 * 一行骨架卡。
 * @param cardWidth 不为 null 时按固定宽度排（横向板块 130dp），否则按 weight 均分（网格行）
 */
@Composable
fun SkeletonCardRow(
    count: Int = 3,
    modifier: Modifier = Modifier,
    spacing: Dp = 4.dp,
    cardWidth: Dp? = null
) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
        repeat(count) {
            if (cardWidth != null) {
                SkeletonComicCard(width = cardWidth)
            } else {
                SkeletonComicCard(modifier = Modifier.weight(1f))
            }
        }
    }
}

/**
 * 网格骨架：用于搜索/分类/收藏/下载等"按列数的卡片网格"。
 * 自身不可滚动（只做占位），由调用方用 Modifier.weight / fillMaxSize 控制高度。
 *
 * 间距默认（横向 4dp / 纵向 4dp）与搜索、分类两个真实网格完全一致，切换时不换列也不位移；
 * 下载页那种「2 列 8dp/12dp + 卡片下方还带状态行和动作行」的网格靠 [horizontalSpacing] /
 * [verticalSpacing] / [itemTail] 表达，**默认值保证原有三处调用零变化**。
 *
 * @param itemTail 每张卡下方的追加内容（下载页的状态行 + 动作行）。放在卡片同一列的 Column 里，
 *                 这样一行的总高度由卡片与尾巴共同决定，和真实 item 结构同构。
 */
@Composable
fun SkeletonGrid(
    count: Int = 12,
    columns: Int = 3,
    modifier: Modifier = Modifier,
    horizontalSpacing: Dp = 4.dp,
    verticalSpacing: Dp = 4.dp,
    itemTail: (@Composable () -> Unit)? = null
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns.coerceAtLeast(1)),
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        userScrollEnabled = false
    ) {
        // 骨架不需要跨数据集的稳定身份，按位置渲染即可
        items(count) {
            Column {
                SkeletonComicCard()
                itemTail?.invoke()
            }
        }
    }
}

/**
 * 板块标题行骨架。
 * 真实行高 = TextButton 的 40dp + 上下 padding 4dp×2 = 48dp（审计 P1-18 第 2 条），
 * 这里用同高容器 + 两块 18dp 的“标题/查看更多”占位，切换时不位移。
 */
@Composable
private fun SkeletonSectionHeader(titleWidth: Dp = 120.dp) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(SkeletonSpec.SectionHeaderHeight)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        SkeletonBox(modifier = Modifier.width(titleWidth).height(18.dp), shape = RoundedCornerShape(4.dp))
        SkeletonBox(modifier = Modifier.width(64.dp).height(18.dp), shape = RoundedCornerShape(4.dp))
    }
}

/**
 * 首页首屏骨架：一条横向板块（标题条 + 3 张 130dp 卡）+ 「最新上传」纵向网格。
 *
 * 横向卡用固定 130dp（真实 LazyRow 的卡片宽），屏幕放不下就用 clipToBounds 裁掉第 3 张，
 * 这与真实 LazyRow 首屏“两张半”的观感一致；原先按 weight 均分只有 106dp，切换时会横向抖一下。
 */
@Composable
fun SkeletonHomeFeed(modifier: Modifier = Modifier, rows: Int = 2) {
    Column(modifier = modifier.fillMaxWidth()) {
        // 横向板块：标题行（48dp）+ 3 张 130dp 卡
        SkeletonSectionHeader()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .padding(start = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            repeat(3) { SkeletonComicCard(width = SkeletonSpec.CardWidth) }
        }
        // 「最新上传」标题区（真实 = Spacer 8dp + Text 18sp 上下 4dp ≈ 40dp）
        Column(modifier = Modifier.fillMaxWidth().height(SkeletonSpec.LatestHeaderHeight)) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SkeletonBox(modifier = Modifier.width(96.dp).height(18.dp), shape = RoundedCornerShape(4.dp))
            }
        }
        // 最新上传网格：与真实 latest 网格同构（横向 8dp 外边距、3 列、4dp 间距）
        Column(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            repeat(rows.coerceAtLeast(1)) {
                SkeletonCardRow(count = 3, spacing = 4.dp)
            }
        }
    }
}

/**
 * 详情页骨架。
 *
 * 几何全部取自真实详情页（[com.baqian.jmcomic.ui.detail.ComicDetailScreen] 的 Ready 分支），
 * 老骨架有三处**结构性**不同构，切换时会整页跳一下，这里逐条修掉：
 *
 *  1. 操作区位置：老版本把「开始阅读 / 收藏」画在**封面右侧的窄栏**里（Column(weight 1f) 内部），
 *     真实布局是封面下方**整行**。宽度从 ~(屏宽-156dp)/2 变成整行三等分里的 weight(1f)，
 *     差出一两百 dp。
 *  2. 操作区构成：老版本是**两个等宽**按钮（weight 1f ×2）；真实是
 *     开始阅读 `weight(1f)`×46dp + 收藏 `44dp`×46dp + 下载 `44dp`×46dp，`spacedBy(8.dp)`。
 *  3. 圆角：老版本 24dp（近似方角药丸）；M3 的 `Button / OutlinedButton` 是 pill，
 *     这里用 [CircleShape]。
 *
 * 还有一处**内边距**要点：真实页各分区自己带 12dp 内边距
 * （`Row(padding(12.dp))`、`Row(padding(horizontal = 12.dp))`、
 * `Column(padding(horizontal = 12.dp, vertical = 8.dp))`），骨架统一收到最外层的
 * `.padding(12.dp)`；因此操作区**不能再加 horizontal padding**，
 * 否则左右各 24dp，比真实多 12dp，骨架消失时按钮行会往两边弹开。
 *
 * 垂直节奏（与真实页一致）：封面区 → 操作区 46dp（**中间没有 4dp**，真实页是紧贴的）→ 4dp → 作者区
 * （分隔线 + 16sp 标题 + 6dp + 28dp chips）→ 标签区 → 简介块 → 章节行 44dp ×5。
 * 分隔线按 1dp 细线画：它本身是 chrome 不是内容，画成厚灰块会被读成"多了一块内容"。
 */
@Composable
fun SkeletonDetail(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp)
    ) {
        // 封面 + 右侧文字列：120×160 封面、12dp 间距，与真实 Row 逐项一致
        Row(modifier = Modifier.fillMaxWidth()) {
            SkeletonBox(modifier = Modifier.width(120.dp).height(160.dp), shape = RoundedCornerShape(8.dp))
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                // 标题：真实 18sp，最多 3 行；骨架固定两行（行距 6dp），第二行不满行更像文字
                SkeletonBox(modifier = Modifier.fillMaxWidth().height(18.dp), shape = RoundedCornerShape(4.dp))
                Spacer(modifier = Modifier.height(6.dp))
                SkeletonBox(modifier = Modifier.fillMaxWidth(0.8f).height(18.dp), shape = RoundedCornerShape(4.dp))
                Spacer(modifier = Modifier.height(12.dp))
                // 作者 / 浏览 / 页数：真实 13sp 三行，行距 6dp
                SkeletonBox(modifier = Modifier.fillMaxWidth(0.55f).height(13.dp), shape = RoundedCornerShape(3.dp))
                Spacer(modifier = Modifier.height(6.dp))
                SkeletonBox(modifier = Modifier.fillMaxWidth(0.45f).height(13.dp), shape = RoundedCornerShape(3.dp))
                Spacer(modifier = Modifier.height(6.dp))
                SkeletonBox(modifier = Modifier.fillMaxWidth(0.4f).height(13.dp), shape = RoundedCornerShape(3.dp))
                // 本子号：真实 12sp 一行低对比度文字
                Spacer(modifier = Modifier.height(6.dp))
                SkeletonBox(modifier = Modifier.fillMaxWidth(0.35f).height(12.dp), shape = RoundedCornerShape(3.dp))
            }
        }
        // 注意：这里**不要**插 Spacer。真实页里封面 Row 与操作区 Row 是紧贴的，
        // `Spacer(4.dp)` 在操作区**之后**（ComicDetailScreen 的布局顺序）。
        // 操作区：**整行**，与真实一致的三块（weight(1f) / 44 / 44，间距 8dp，pill 圆角）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SkeletonBox(
                modifier = Modifier.weight(1f).height(SkeletonSpec.ActionButtonHeight),
                shape = CircleShape
            )
            SkeletonBox(
                modifier = Modifier.width(SkeletonSpec.ActionIconWidth).height(SkeletonSpec.ActionButtonHeight),
                shape = CircleShape
            )
            SkeletonBox(
                modifier = Modifier.width(SkeletonSpec.ActionIconWidth).height(SkeletonSpec.ActionButtonHeight),
                shape = CircleShape
            )
        }
        Spacer(modifier = Modifier.height(4.dp))

        // 作者区：真实 = Spacer(4dp) → HorizontalDivider → Column(vertical 8dp) → 16sp 标题 → 6dp → 28dp chips
        // 分隔线**紧贴**上面那个 4dp（真实页中间没有额外间距），所以这里不再插 8dp，
        // 否则骨架的作者区整体比真实低 8dp，内容上屏时会往上跳。
        SkeletonBox(modifier = Modifier.fillMaxWidth().height(1.dp), shape = RectangleShape)
        Spacer(modifier = Modifier.height(8.dp))
        SkeletonBox(modifier = Modifier.width(48.dp).height(16.dp), shape = RoundedCornerShape(4.dp))
        Spacer(modifier = Modifier.height(6.dp))
        // chips：真实 SuggestionChip height(28.dp)，行内 6dp、换行后 6dp（FlowRow）
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBox(modifier = Modifier.width(64.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
            SkeletonBox(modifier = Modifier.width(84.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
            SkeletonBox(modifier = Modifier.width(52.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBox(modifier = Modifier.width(72.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
            SkeletonBox(modifier = Modifier.width(44.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
        }
        Spacer(modifier = Modifier.height(8.dp))

        // 标签区：结构与作者区同构（真实同样是 16sp 标题 + 28dp chips）
        SkeletonBox(modifier = Modifier.fillMaxWidth().height(1.dp), shape = RectangleShape)
        Spacer(modifier = Modifier.height(8.dp))
        SkeletonBox(modifier = Modifier.width(48.dp).height(16.dp), shape = RoundedCornerShape(4.dp))
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBox(modifier = Modifier.width(52.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
            SkeletonBox(modifier = Modifier.width(64.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
            SkeletonBox(modifier = Modifier.width(76.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SkeletonBox(modifier = Modifier.width(60.dp).height(28.dp), shape = RoundedCornerShape(8.dp))
        }
        Spacer(modifier = Modifier.height(8.dp))

        // 简介块：真实 = 分隔线 + Column(12dp 内边距) + 16sp 标题 + 4dp + 3 行 14sp/20sp + 「展开更多」
        SkeletonBox(modifier = Modifier.fillMaxWidth().height(1.dp), shape = RectangleShape)
        Spacer(modifier = Modifier.height(12.dp))
        SkeletonBox(modifier = Modifier.width(48.dp).height(16.dp), shape = RoundedCornerShape(4.dp))
        Spacer(modifier = Modifier.height(4.dp))
        repeat(3) { i ->
            SkeletonBox(
                modifier = Modifier.fillMaxWidth(if (i == 2) 0.6f else 1f).height(14.dp),
                shape = RoundedCornerShape(3.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
        }
        SkeletonBox(modifier = Modifier.width(72.dp).height(13.dp), shape = RoundedCornerShape(3.dp))
        Spacer(modifier = Modifier.height(12.dp))

        // 章节区：真实 = 分隔线 + 16sp 标题(vertical 8dp) + 每章 Card(vertical 2dp + 内部 12dp + 18dp 图标 ≈ 44dp)
        SkeletonBox(modifier = Modifier.fillMaxWidth().height(1.dp), shape = RectangleShape)
        Spacer(modifier = Modifier.height(8.dp))
        SkeletonBox(modifier = Modifier.width(96.dp).height(16.dp), shape = RoundedCornerShape(4.dp))
        Spacer(modifier = Modifier.height(8.dp))
        repeat(5) {
            SkeletonBox(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).height(44.dp),
                shape = RoundedCornerShape(8.dp)
            )
        }
    }
}

/**
 * 块状骨架（分类方格 / 标签收藏行）。
 *
 * 两种形态分别对齐两个真实页面：
 * - `columns > 1`：方格网格，与 CategoriesScreen 的 `height(64.dp)` 方格 + 8dp 间距**逐像素相同**；
 * - `columns == 1`：单列卡片行，与 SubScreens 的标签卡同构（卡片内 4dp 上下内边距 + 8dp 行距），
 *   于是 `itemHeight = 52.dp` 时一行占 52 + 8 + 8 = 68dp，正是真实标签卡（60dp 卡 + 8dp 外间距）。
 */
@Composable
fun SkeletonBlockGrid(
    count: Int = 9,
    columns: Int = 3,
    itemHeight: Dp = 64.dp,
    modifier: Modifier = Modifier
) {
    val cols = columns.coerceAtLeast(1)
    val single = cols == 1
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        repeat((count + cols - 1) / cols) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(cols) {
                    if (single) {
                        Card(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(containerColor = defaultSkeletonSurface())
                        ) {
                            Box(modifier = Modifier.padding(vertical = SkeletonSpec.TagCardInnerPadding)) {
                                SkeletonBox(
                                    modifier = Modifier.fillMaxWidth().height(itemHeight),
                                    shape = RoundedCornerShape(6.dp)
                                )
                            }
                        }
                    } else {
                        SkeletonBox(
                            modifier = Modifier.weight(1f).height(itemHeight),
                            shape = RoundedCornerShape(12.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 列表行骨架：左缩略图 + 右文字（观看历史）。
 *
 * 真实历史条目 = LazyColumn(contentPadding 12dp, spacedBy 8dp) + Card(padding 8dp) + 60×80 缩略图，
 * 单行总高 96dp。骨架用同样的卡片外壳与 96dp 高度，切过去不会整体上移。
 */
@Composable
fun SkeletonListRows(count: Int = 6, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        repeat(count) {
            val face = defaultSkeletonSurface()
            Card(
                modifier = Modifier.fillMaxWidth().height(SkeletonSpec.HistoryRowHeight),
                shape = RoundedCornerShape(8.dp),
                colors = CardDefaults.cardColors(containerColor = face)
            ) {
                Row(modifier = Modifier.fillMaxSize().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SkeletonBox(
                        modifier = Modifier.width(60.dp).height(80.dp),
                        shape = RoundedCornerShape(6.dp),
                        on = face
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        SkeletonBox(modifier = Modifier.fillMaxWidth(0.8f).height(14.dp), shape = RoundedCornerShape(3.dp), on = face)
                        Spacer(modifier = Modifier.height(8.dp))
                        SkeletonBox(modifier = Modifier.fillMaxWidth(0.45f).height(12.dp), shape = RoundedCornerShape(3.dp), on = face)
                    }
                }
            }
        }
    }
}
