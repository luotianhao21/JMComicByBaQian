package com.baqian.jmcomic.ui.favorites

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.compose.LocalImageLoader
import coil.request.ImageRequest
import com.baqian.jmcomic.api.LocalCdn
import com.baqian.jmcomic.ui.components.ComicCardCornerRadius
import com.baqian.jmcomic.ui.components.ComicCardCoverAspect
import com.baqian.jmcomic.ui.components.ComicCardTextBlockHeight
import com.baqian.jmcomic.ui.components.CoverPlaceholder

/**
 * 文件夹卡片：与 ComicCard **同宽 / 同高 / 同圆角**（三个值都取自 ComicComponents 的共享常量）。
 *
 * 为什么必须同尺寸：文件夹和本子混排在同一个 3 列 LazyVerticalGrid 里，
 * 高度差一像素整行就会错位、拖拽落点判定也跟着偏。
 *
 * 封面区用「前 4 本封面拼图」代替单图：一眼能看出文件夹里大概是什么内容；
 * 不足 4 张就单图铺满，一本都没有就画文件夹图标占位。
 */
@Composable
fun FolderCard(
    name: String,
    count: Int,
    previews: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    imageLoader: ImageLoader? = null,
) {
    val loader = imageLoader ?: LocalImageLoader.current
    val shape = RoundedCornerShape(ComicCardCornerRadius)
    // 拖拽悬停：整卡换描边 + 封面区叠一层主色薄雾，明确表示「松手就进这个文件夹」
    val border = if (highlighted) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null

    Card(
        modifier = modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick),
        shape = shape,
        border = border,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
                .compositeOver(MaterialTheme.colorScheme.background)
        )
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(ComicCardCoverAspect)
                    .clip(RoundedCornerShape(topStart = ComicCardCornerRadius, topEnd = ComicCardCornerRadius))
            ) {
                when {
                    previews.isEmpty() -> FolderEmptyCover()
                    previews.size < 4 -> AsyncImage(
                        model = pinnedCoverModel(previews.first()),
                        imageLoader = loader,
                        contentDescription = name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    else -> FolderMosaic(previews.take(4), loader, name)
                }

                if (highlighted) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
                    )
                }

                // 文件夹角标：拼图容易看成普通封面，加个图标说明「这里是目录」
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                    shape = RoundedCornerShape(4.dp),
                    color = Color.Black.copy(alpha = 0.55f)
                ) {
                    Icon(
                        Icons.Filled.Folder,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.padding(3.dp).size(14.dp)
                    )
                }
            }

            // 文字区高度与 ComicCard 完全一致：名称两行 + 数量一行，多出来的字全部省略
            Column(modifier = Modifier.padding(6.dp).height(ComicCardTextBlockHeight)) {
                Text(
                    text = name,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 16.sp
                )
                Text(
                    text = if (count > 0) "$count 本" else "空文件夹",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 2×2 封面拼图：每张各占 1/4，中间留 1dp 缝以免糊成一片 */
@Composable
private fun FolderMosaic(previews: List<String>, loader: ImageLoader, name: String) {
    Column(modifier = Modifier.fillMaxSize()) {
        previews.chunked(2).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                row.forEach { url ->
                    AsyncImage(
                        model = pinnedCoverModel(url),
                        imageLoader = loader,
                        contentDescription = name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxHeight().weight(1f).padding(0.5.dp)
                    )
                }
            }
        }
    }
}

/**
 * 文件夹预览用的封面请求：带 `X-Pin: 1`，命中本地 CDN 时把这几张 pin 住。
 *
 * 文件夹卡片只出现在收藏页，里面的封面也全是收藏项，所以这里无需开关、一律 pin。
 * 用 `remember(url)` 缓存住请求对象，避免每次重组都新建（与 ComicCard 的处理一致）。
 */
@Composable
private fun pinnedCoverModel(url: String): ImageRequest {
    val context = LocalContext.current
    return remember(url) {
        ImageRequest.Builder(context)
            .data(url)
            .addHeader(LocalCdn.PIN_HEADER, "1")
            .crossfade(true)
            .build()
    }
}

/** 空文件夹封面：柔和底色 + 线稿文件夹图标（与 CoverPlaceholder 同风格，不刺眼） */
@Composable
private fun FolderEmptyCover() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CoverPlaceholder()
        Icon(
            Icons.Filled.Folder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(30.dp)
        )
    }
}
