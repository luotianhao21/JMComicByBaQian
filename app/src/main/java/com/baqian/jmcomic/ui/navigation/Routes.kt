package com.baqian.jmcomic.ui.navigation

object Routes {
    const val SPLASH = "splash"
    const val HOME = "home"; const val CATEGORIES = "categories"; const val PROFILE = "profile"
    const val SEARCH = "search?query={query}"; const val COMIC_DETAIL = "comic_detail/{comicId}"
    const val COMIC_READER = "comic_reader/{chapterId}/{comicId}"; const val CATEGORY_FILTER = "category_filter/{filter}/{title}?mode={mode}&sid={sid}"
    const val FAVORITES = "favorites"; const val TAGS_FAVORITES = "tags_favorites"; const val HISTORY = "history"; const val THEME = "theme"; const val SETTINGS = "settings"; const val LOCAL_CDN = "local_cdn"; const val UPDATE = "update"; const val CACHE_SETTINGS = "cache_settings"; const val SETUP = "setup"; const val TRASH = "trash"; const val BACKUP = "backup"; const val CLOUD_SYNC = "cloud_sync"; const val DOWNLOADS = "downloads"
    fun search(q: String="") = "search?query=$q"; fun comicDetail(id: String) = "comic_detail/$id"
    fun comicReader(cid: String, aid: String) = "comic_reader/$cid/$aid"; fun catFilter(f: String, t: String, mode: String="filter", sid: String="") = "category_filter/$f/$t?mode=$mode&sid=$sid"
}
