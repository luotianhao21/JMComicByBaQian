package com.baqian.jmcomic.data.repository

import android.content.Context
import androidx.room.Room
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.retryable
import com.baqian.jmcomic.data.local.*
import com.baqian.jmcomic.data.model.*
import com.google.gson.Gson

class DataRepository(ctx: Context) {
    private val api get() = JMComicApp.instance.api
    private val prefs = PreferenceManager(ctx)
    val db = Room.databaseBuilder(ctx.applicationContext, AppDatabase::class.java, "jmcomic.db").addMigrations(MIGRATION_2_3, MIGRATION_3_4).fallbackToDestructiveMigration().build()
    private val gson = Gson()

    /** 最近一次 /promote 返回的首页板块（含各板块内联漫画），供“查看更多”页直接复用，保证与首页横向预览一致。 */
    var cachedHomeSections: List<HomeSectionData> = emptyList()

    /** 将 Gson 解析的 ID（可能是 Double/String）转为干净的纯数字字符串 */
    private fun cleanId(v: Any?): String = when (v) {
        is Double -> v.toLong().toString()
        is Number -> v.toLong().toString()
        is String -> v.substringBefore('.')  // "1454718.0" → "1454718"
        else -> v?.toString() ?: ""
    }

    private fun parseList(data: Any?): List<Map<String,Any?>> {
        val raw: List<*> = when (data) {
            is Map<*,*> -> {
                @Suppress("UNCHECKED_CAST")
                val m = data as Map<String,Any?>
                val content = m["content"] as? List<*> ?: emptyList<Any?>()
                val list = m["list"] as? List<*> ?: content
                val models = m["models"] as? List<*> ?: list
                val d = m["data"] as? List<*> ?: models
                m["categories"] as? List<*> ?: d
            }
            is List<*> -> data
            else -> emptyList<Any?>()
        }
        @Suppress("UNCHECKED_CAST")
        return raw.filterIsInstance<Map<String,Any?>>()
    }
    private fun mapToComic(m: Map<String,Any?>): ComicItem {
        val id = cleanId(m["id"] ?: m["aid"] ?: m["nid"])
        val rawCover = m["image"]?.toString() 
            ?: m["cover"]?.toString() 
            ?: m["thumb"]?.toString() 
            ?: m["img"]?.toString() 
            ?: m["photo"]?.toString()
            ?: m["cover_url"]?.toString()
            ?: ""
        // 封面必须是有效 HTTP URL，否则用 CDN 构造（带 ?v=update_at 防缓存脏图）
        val coverUrl = resolveCover(rawCover, id, coverVersion(m))
        return ComicItem(
            id = id,
            name = m["name"]?.toString() ?: m["title"]?.toString() ?: "",
            author = ((m["author"] as? List<*>)?.joinToString(", ") ?: m["author"]?.toString()) ?: "",
            tags = ((m["tags"] as? List<*>)?.joinToString(", ") ?: m["tags"]?.toString()) ?: "",
            cover = coverUrl,
            totalViews = m["total_views"]?.toString() ?: m["views"]?.toString() ?: "",
            totalLikes = m["likes"]?.toString() ?: m["total_likes"]?.toString() ?: "",
            totalImages = (m["total_photos"] as? Double)?.toInt() 
                ?: (m["total"] as? Double)?.toInt() 
                ?: (m["total_images"] as? Double)?.toInt() 
                ?: 0,
            description = m["description"]?.toString() ?: m["desc"]?.toString() ?: "",
            updateDate = m["update_date"]?.toString() ?: m["addtime"]?.toString() ?: ""
        )
    }

    /** 封面缓存版本号：优先 update_at（列表项），退而取 addtime；非正数/缺失就不带 ?v= */
    private fun coverVersion(m: Map<String,Any?>): String {
        val v = m["update_at"] ?: m["addtime"] ?: m["update_time"] ?: return ""
        val sec = when (v) {
            is Number -> v.toLong()
            is String -> v.substringBefore('.').trim().toLongOrNull() ?: return ""
            else -> return ""
        }
        return if (sec > 0) sec.toString() else ""
    }

    /**
     * 封面地址归一（实测三类形态）：
     *  - 绝对 URL：原样用（PROXY 模式服务端可能已改写到本机）；
     *  - 官方相对路径：书库 `/media/library/…`、小说 `/media/novels/…`、头像 `/media/users/…`
     *    → 补 imgHost 前缀（不能套 albums 规则，否则 404）；
     *  - 空值：按官方封面规则 {imgHost}/media/albums/{id}_3x4.jpg?v=update_at 拼。
     */
    private fun resolveCover(raw: String, comicId: String, version: String): String {
        if (raw.startsWith("http")) return raw
        val imgHost = JMComicApp.instance.api.getImgHost().orEmpty().trimEnd('/')
        if (raw.startsWith("/")) return if (imgHost.isEmpty()) raw else "$imgHost$raw"
        return buildCoverUrl(comicId, version)
    }

    private fun buildCoverUrl(comicId: String, version: String = ""): String {
        val imgHost = JMComicApp.instance.api.getImgHost().orEmpty()
        // 封面走缩略图 /media/albums/{id}_3x4.jpg（不加密），不是阅读页原图；
        // 规则集中在 UrlRules（可单元测试）：空 host/空 id 返回空串，有 update_at 时带 ?v= 防旧缓存。
        return com.baqian.jmcomic.api.UrlRules.coverUrl(imgHost, comicId, version)
    }
    private fun parseComics(data: Any?): List<ComicItem> {
        val list = parseList(data)
        return list.map { mapToComic(it) }
    }
    private fun parseChapters(data: Any?) = parseList(data).map { 
        val sortInt = (it["sort"] as? Double)?.toInt() ?: (it["sort"] as? String)?.toIntOrNull() ?: 0
        val name = it["name"]?.toString()?.takeIf { it.isNotEmpty() } ?: "第${sortInt}话"
        ChapterItem(id = cleanId(it["id"]), name = name, sort = sortInt, addTime = it["addtime"]?.toString() ?: "")
    }
    private fun parsePages(data: Any?, chapterId: String = "") = parseList(data).map {
        val page = (it["page"] as? Number)?.toInt() ?: (it["page"] as? String)?.toIntOrNull() ?: 0
        val raw = it["image"]?.toString()?.takeIf { s -> s.isNotBlank() }
            ?: it["img"]?.toString()?.takeIf { s -> s.isNotBlank() }
            ?: ""
        PageImage(page = page, image = resolvePageUrl(raw, chapterId, page))
    }

    /**
     * 阅读页图片地址归一：
     *  - 绝对 URL 原样用（官方 DIRECT 返回的就是绝对地址）；
     *  - 相对路径补 imgHost 前缀（代理层简化响应时可能出现相对路径）；
     *  - 空值且知道章节 id/页码时，按官方规则拼 {imgHost}/media/photos/{id}/{page:05d}.webp。
     */
    private fun resolvePageUrl(raw: String, chapterId: String, page: Int): String {
        if (raw.startsWith("http")) return raw
        val imgHost = JMComicApp.instance.api.getImgHost().orEmpty().trimEnd('/')
        if (imgHost.isEmpty()) return raw
        if (raw.isNotEmpty()) return if (raw.startsWith("/")) "$imgHost$raw" else "$imgHost/$raw"
        val cid = cleanId(chapterId)
        if (cid.isEmpty() || page <= 0) return ""
        return "$imgHost/media/photos/$cid/${"%05d".format(page)}.webp"
    }

    suspend fun getHomeLatest(p: Int=1) = parseComics(api.getComicLatest(p))
    suspend fun getHomePromoteList(p: Int=1,id: String="") = parseComics(api.getComicPromoteList(p,id))
    suspend fun getDailyList(p: Int=1,f: String="") = parseComics(api.getDailyList(p,f))
    suspend fun getWeekly(f: String="") = parseComics(api.getWeekly(f))
    suspend fun getSerialization(p: Int=1,f: String="") = parseComics(api.getSerialization(p,f))
    suspend fun getNovels(p: Int=1) = parseComics(api.getNovels(p))
    suspend fun getLatestHanime() = parseComics(api.getLatestHanime())
    suspend fun getRandomRecommend() = parseComics(api.getRandomRecommend())

    /**
     * 获取首页所有分块（来自 GET /promote 单次请求）。
     * 服务器返回一个 section 数组，每个 section 含 id/title/type/content。
     * 空响应视为失败并重试（3 次 / 退避 300-900-2000ms），避免首页直接空白。
     */
    suspend fun getHomePromote(): List<HomeSectionData> {
        val data = retryable { api.getComicPromote()?.takeIf { it.isNotEmpty() } } ?: return emptyList()
        val sections = parseList(data)
        val result = sections.mapNotNull { section ->
            val title = section["title"]?.toString() ?: return@mapNotNull null
            val type = section["type"]?.toString() ?: ""
            val content = section["content"]
            val comics = parseComics(content)
            if (comics.isEmpty()) return@mapNotNull null
            HomeSectionData(
                id = section["id"]?.toString() ?: "",
                title = title,
                type = type,
                filterVal = section["filter_val"]?.toString() ?: "",
                comics = comics
            )
        }
        cachedHomeSections = result
        return result
    }

    /**
     * 搜索。排序值由 API 层收敛（只放行 ""/mv/mp/tf），t 参数保留但被忽略；
     * total 取服务端 data["total"]，分页粒度是 [com.baqian.jmcomic.api.SEARCH_PAGE_SIZE] = 80。
     */
    suspend fun searchComic(q: String, p: Int=1, s: String="mr", t: String="a"): Pair<List<ComicItem>,Int> {
        val data = retryable { api.searchComic(q, p, s, t)?.takeIf { it.isNotEmpty() } }
            ?: return emptyList<ComicItem>() to 0
        val list = parseComics(data)
        val total = when (val v = data["total"] ?: data["count"]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: 0
            else -> 0
        }.let { if (it > 0) it else list.size }
        return list to total
    }

    suspend fun getComicDetail(id: String): ComicDetail? {
        val d = retryable { api.getComicDetail(id)?.takeIf { it.isNotEmpty() } } ?: return null
        db.detailDao().insert(CachedDetail(id, gson.toJson(d)))
        val series = parseChapters(d["series"])
        // 如果 album 没有 series，则漫画本身就是章节（用自身 id）
        val chapters = if (series.isEmpty()) listOf(ChapterItem(id = cleanId(d["id"]).ifEmpty { id }, name = d["name"]?.toString() ?: "第1话", sort = 1))
                       else series
        return ComicDetail(mapToComic(d), chapters, (d["tags"] as? List<*>)?.map{it.toString()}?: emptyList(), (d["author"] as? List<*>)?.map{it.toString()}?: emptyList(), parseComics(d["related_list"] ?: d))
    }

    /**
     * 阅读页数据。
     * images[].image 可能是相对路径 → 补 imgHost；缺失时按官方规则拼；
     * scramble_id 兼容 String / Double（服务端不同实现给的类型不一样）。
     */
    suspend fun getComicRead(chapterId: String): ComicReadData? {
        val d = retryable { api.getComicRead(chapterId)?.takeIf { it.isNotEmpty() } } ?: return null
        db.chapterDao().insert(CachedChapter(chapterId, d["aid"]?.toString()?:"", gson.toJson(d)))
        val totalPages = (d["total_page"] as? Number)?.toInt()
            ?: (d["total"] as? Number)?.toInt()
            ?: (d["total_page"] as? String)?.toIntOrNull()
            ?: 0
        val scrambleId = when (val v = d["scramble_id"]) {
            is Double -> v.toLong()
            is Number -> v.toLong()
            is String -> v.substringBefore('.').trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return ComicReadData(chapterId, d["name"]?.toString()?:"", totalPages, scrambleId, parsePages(d["images"], chapterId), d["addtime"]?.toString()?:"")
    }

    suspend fun getComicChapters(id: String) = parseChapters(api.getComicChapters(id)?.get("series"))
    suspend fun getHotTags(): List<String> { val d = api.getHotTags(); return parseList(d).map{it["name"]?.toString()?:""} }
    suspend fun getCategories(): List<CategoryItem> { val d = api.getCategories(); return parseList(d).map{CategoryItem(it["id"]?.toString()?:"", it["name"]?.toString()?:"", it["filter_val"]?.toString()?:"")} }
    /**
     * 分类/标签筛选。排序值 s 原样透传给 API 层，由它用 normalizeSearchSort 收敛后
     * 作为独立的 `o` 参数下发（审计 P1-7：排序必须走 `o`，拼进 filter 会被服务端忽略）。
     * s 默认 "" 保持两参调用兼容。
     */
    suspend fun getCategoriesFilter(f: String = "", p: Int = 1, s: String = "") =
        parseComics(api.getCategoriesFilter(f, p, s))

    /** 收藏列表：走统一重试，失败返回空列表（不抛到 UI） */
    suspend fun getFavorites(p: Int=1): List<ComicItem> =
        retryable { api.getFavorites(p)?.takeIf { it.isNotEmpty() } }?.let { parseComics(it) } ?: emptyList()

    /** 获取收藏原始数据（含 addtime），用于同步时保留云端时间 */
    suspend fun getFavoritesRaw(p: Int=1): List<Map<String,Any?>> {
        val raw = retryable { api.getFavorites(p)?.takeIf { it.isNotEmpty() } }
        return parseList(raw)
    }
    suspend fun getFavoriteFolders() = parseList(api.getFavoriteFolders()).map { com.baqian.jmcomic.data.model.CategoryItem(it["id"]?.toString()?:"", it["name"]?.toString()?:"", it["count"]?.toString()?:"0") }
    suspend fun getTagsFavorite() = parseList(api.getTagsFavorite()).map { TagFavorite(it["id"]?.toString()?:"", it["name"]?.toString()?:"", it["filter_val"]?.toString()?:"") }
    suspend fun getHistory(p: Int=1) = parseComics(api.getHistory(p))

    suspend fun login(u: String, p: String): Result<UserInfo> {
        // 清除旧 token，避免过期 JWT 干扰登录请求
        api.setJwtToken(null); api.setAvsCookie(null)
        val d = api.login(u,p)
        if (d==null) return Result.failure(Exception("网络错误"))
        if (d.containsKey("errorMsg")) return Result.failure(Exception(d["errorMsg"].toString()))
        val ui = UserInfo(uid=(d["uid"] as? Double)?.toInt()?:0,username=d["username"]?.toString()?:u,email=d["email"]?.toString()?:"",level=(d["level"] as? Double)?.toInt()?:0,levelName=d["levelname"]?.toString()?:"",coin=(d["coin"] as? Double)?.toInt()?:0,exp=(d["exp"] as? Double)?.toInt()?:0,expMax=(d["exp_max"] as? Double)?.toInt()?:0,favorites=(d["favorites"] as? Double)?.toInt()?:0)
        prefs.saveLogin(u,p,api.getJwtToken()?:"",api.getAvsCookie()?:"",ui.uid); cachedUserInfo = ui
        prefs.saveUserInfo(gson.toJson(ui))
        return Result.success(ui)
    }

    suspend fun restoreLogin(): Boolean {
        val j = prefs.getSavedJwt(); if (j.isEmpty()) return false
        api.setJwtToken(j); api.setAvsCookie(prefs.getSavedAvs())
        // PROXY 模式：恢复登录后把登录态推给自建服务端（供图片同步/代取阅读页），失败静默
        try { api.pushToken(prefs.getUsername()) } catch (_: Exception) {}
        // 恢复缓存的用户信息
        if (cachedUserInfo == null) {
            try {
                val json = prefs.getUserInfoJson()
                if (json.isNotEmpty()) cachedUserInfo = gson.fromJson(json, com.baqian.jmcomic.data.model.UserInfo::class.java)
            } catch (_: Exception) {}
        }
        return true
    }

    suspend fun toggleFavorite(comic: ComicItem, folderId: String = "") {
        val e = db.comicDao().getById(comic.id)
        if (e?.isFavorite == true) db.comicDao().updateFav(comic.id, false)
        else db.comicDao().insert(CachedComic(id=comic.id,name=comic.name,author=comic.author,tags=comic.tags,cover=comic.cover,isFavorite=true,favoriteFolder=folderId))
    }
    suspend fun toggleFavorite(c: CachedComic) { db.comicDao().updateFav(c.id, !c.isFavorite) }
    suspend fun pinComic(id: String) { val e = db.comicDao().getById(id)?:return; db.comicDao().updatePin(id, !e.isPinned, if (e.isPinned) 0 else System.currentTimeMillis().toInt() and Int.MAX_VALUE) }
    suspend fun moveToFront(id: String) { db.comicDao().updateAddTime(id, System.currentTimeMillis()) }
    suspend fun deleteFavorites(ids: List<String>) { db.comicDao().deleteFavs(ids) }
    suspend fun getLocalFavorites(desc: Boolean = true) = if (desc) db.comicDao().getFavorites() else db.comicDao().getFavoritesAsc()
    suspend fun getLocalFavoritesByFolder(fid: String, desc: Boolean = true) = if (desc) db.comicDao().getFavoritesByFolder(fid) else db.comicDao().getFavoritesByFolderAsc(fid)
    suspend fun searchLocalFavorites(q: String) = db.comicDao().searchFavorites(q)
    suspend fun createFolder(name: String): String { val id=System.currentTimeMillis().toString(); db.folderDao().insert(FavoriteFolderEntity(id,name,(db.folderDao().getAll().size))); return id }
    suspend fun getFolders() = db.folderDao().getAll()
    suspend fun deleteFolder(id: String) = db.folderDao().delete(id)
    suspend fun renameFolder(id: String, n: String) = db.folderDao().rename(id,n)
    suspend fun addTagFavorite(name: String, fv: String) { db.tagDao().insert(FavoriteTagEntity(fv,name)) }
    suspend fun removeTags(fvs: List<String>) { db.tagDao().delete(fvs) }
    suspend fun getLocalTagsFavorite() = db.tagDao().getAll()
    suspend fun addSearchHistory(q: String) { db.searchHistoryDao().deleteByQuery(q); db.searchHistoryDao().insert(SearchHistory(query=q)) }
    suspend fun getSearchHistory() = db.searchHistoryDao().getRecent()
    suspend fun clearSearchHistory() = db.searchHistoryDao().clear()

    // 观看历史
    suspend fun addWatchHistory(comic: ComicItem) {
        db.watchHistoryDao().insert(WatchHistory(comicId=comic.id, name=comic.name, author=comic.author, cover=comic.cover))
    }
    suspend fun getWatchHistory() = db.watchHistoryDao().getAll()
    suspend fun clearWatchHistory() = db.watchHistoryDao().clear()
    suspend fun getAllSearchHistory() = db.searchHistoryDao().getAll()

    // 回收站
    suspend fun moveFavoritesToTrash(ids: List<String>) {
        // 删除时快照文件夹名，文件夹之后被删也不影响回收站显示分类
        val folderNames = db.folderDao().getAll().associate { it.id to it.name }
        for (id in ids) {
            val c = db.comicDao().getById(id) ?: continue
            if (!c.isFavorite) continue
            db.trashDao().insert(TrashItem(id=c.id,name=c.name,author=c.author,tags=c.tags,cover=c.cover,favoriteFolder=c.favoriteFolder,folderName=folderNames[c.favoriteFolder]?:"",addTime=c.addTime))
        }
        db.comicDao().deleteFavs(ids)
    }
    suspend fun getTrash() = db.trashDao().getAll()
    suspend fun restoreFromTrash(ids: List<String>) {
        val all = db.trashDao().getAll().associateBy { it.id }
        val existingFolders = db.folderDao().getAll().map { it.id }.toMutableSet()
        var order = existingFolders.size
        for (id in ids) {
            val t = all[id] ?: continue
            // 文件夹若已被删，按快照名重建，保证恢复后归类与顺序不变
            if (t.favoriteFolder.isNotEmpty() && t.favoriteFolder !in existingFolders) {
                db.folderDao().insert(FavoriteFolderEntity(id=t.favoriteFolder,name=t.folderName.ifEmpty { "未命名文件夹" },sortOrder=order++))
                existingFolders.add(t.favoriteFolder)
            }
            db.comicDao().insert(CachedComic(id=t.id,name=t.name,author=t.author,tags=t.tags,cover=t.cover,isFavorite=true,favoriteFolder=t.favoriteFolder,addTime=t.addTime))
        }
        db.trashDao().deleteByIds(ids)
    }
    suspend fun deleteTrashPermanently(ids: List<String>) = db.trashDao().deleteByIds(ids)
    suspend fun emptyTrash() = db.trashDao().clear()

    /** 删除文件夹：其中的漫画移入回收站（可恢复），再删除文件夹本身 */
    suspend fun deleteFolderToTrash(id: String) {
        val comics = db.comicDao().getFavoritesByFolder(id)
        if (comics.isNotEmpty()) moveFavoritesToTrash(comics.map { it.id })
        db.folderDao().delete(id)
    }

    // 缓存用户信息（跨页面保持）
    var cachedUserInfo: com.baqian.jmcomic.data.model.UserInfo? = null
}
