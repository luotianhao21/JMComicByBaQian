package com.baqian.jmcomic.data.model

/**
 * 全站卡片徽标的聚合状态（v1.2.5）。
 *
 * 为什么要一个聚合快照：收藏红心与「已下载/下载中」徽标出现在**每一个**卡片位（首页、搜索、
 * 分类、收藏、历史、下载页）。如果每张卡片各自去查一次 DB，一屏 20 张卡就是 20 次查询；
 * 这里改成「两条 Flow 合成一份全站快照」，UI 侧只读内存里的 Set / Map，O(1) 判定。
 *
 * 纯数据类：不引 Room、不引 Context，方便 JVM 单测与 Compose 稳定跳过重组。
 *
 * @param favorites 收藏中的 comicId 集合（来源 cached_comics.isFavorite=1）
 * @param downloads comicId → DownloadEntity.STATUS_*（0 运行中 / 1 完成 / 2 暂停 / 3 失败）
 */
data class LibraryBadgeState(
    val favorites: Set<String> = emptySet(),
    val downloads: Map<String, Int> = emptyMap()
)

/**
 * 徽标聚合映射（纯函数，便于 JVM 单测）。
 *
 * 入参刻意用「id 列表 + (id, status) 列表」而不是 Room 实体：本文件保持零 Android/Room 依赖，
 * 实体到二元组的转换留在 [com.baqian.jmcomic.data.repository.DataRepository.libraryBadges] 里做。
 *
 * 规则：
 *  - 收藏 id 去重成 Set；空串丢弃（脏数据不该变成一枚“无名徽标”）；
 *  - 下载状态按 comicId 建索引，重复 id 以最后一次为准（DB 主键唯一，正常不会重复）；
 *  - 空表进来就是「没有任何徽标」，UI 不需要额外判空。
 */
fun libraryBadgeState(
    favoriteIds: List<String>,
    downloads: List<Pair<String, Int>>
): LibraryBadgeState = LibraryBadgeState(
    favorites = favoriteIds.asSequence().filter { it.isNotEmpty() }.toSet(),
    downloads = downloads.asSequence()
        .filter { it.first.isNotEmpty() }
        .associate { it.first to it.second }
)
