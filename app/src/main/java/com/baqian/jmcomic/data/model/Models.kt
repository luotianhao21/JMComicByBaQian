package com.baqian.jmcomic.data.model

data class ComicItem(
    val id: String = "", val name: String = "", val author: String = "",
    val tags: String = "", val description: String = "", val cover: String = "",
    val totalViews: String = "", val totalLikes: String = "", val totalImages: Int = 0,
    val category: String = "", val createDate: String = "", val updateDate: String = ""
)

data class ChapterItem(
    val id: String = "", val name: String = "", val sort: Int = 0, val addTime: String = ""
)

data class ComicDetail(
    val info: ComicItem = ComicItem(),
    val series: List<ChapterItem> = listOf(),
    val tags: List<String> = listOf(),
    val author: List<String> = listOf(),
    val relatedComics: List<ComicItem> = listOf()
)

data class PageImage(val page: Int = 0, val image: String = "")

data class ComicReadData(
    val chapterId: String = "", val chapterName: String = "",
    val totalPages: Int = 0, val scrambleId: Long = 0,
    val images: List<PageImage> = listOf(),
    val addTime: String = ""
)

data class UserInfo(
    val uid: Int = 0, val username: String = "", val email: String = "",
    val level: Int = 0, val levelName: String = "", val coin: Int = 0,
    val exp: Int = 0, val expMax: Int = 0, val favorites: Int = 0
)

data class CategoryItem(
    val id: String = "", val name: String = "", val filterVal: String = ""
)

data class TagFavorite(
    val id: String = "", val name: String = "", val filterVal: String = ""
)

/** 首页分块数据（来自 GET /promote） */
data class HomeSectionData(
    val id: String = "",
    val title: String = "",
    val type: String = "",
    val filterVal: String = "",
    val comics: List<ComicItem> = emptyList()
)
