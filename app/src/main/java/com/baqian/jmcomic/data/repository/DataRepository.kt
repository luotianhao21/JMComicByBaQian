package com.baqian.jmcomic.data.repository

import android.content.Context
import androidx.room.Room
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.api.retryable
import com.baqian.jmcomic.data.local.*
import com.baqian.jmcomic.data.model.*
import com.google.gson.Gson
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.retry

class DataRepository(ctx: Context) {
    private val api get() = JMComicApp.instance.api
    private val prefs = PreferenceManager(ctx)
    // 迁移必须**全部**注册：漏一个，老用户升级时 Room 找不到路径就 fallbackToDestructiveMigration
    // 没配 → 直接抛 IllegalStateException（清空数据或崩），v7 的 author 列也依赖 MIGRATION_6_7。
    val db = Room.databaseBuilder(ctx.applicationContext, AppDatabase::class.java, "jmcomic.db").addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build()
    private val gson = Gson()

    /** 最近一次 /promote 返回的首页板块（含各板块内联漫画），供“查看更多”页直接复用，保证与首页横向预览一致。 */
    var cachedHomeSections: List<HomeSectionData> = emptyList()

    /** 将 Gson 解析的 ID（可能是 Double/String）转为干净的纯数字字符串（实现集中在装配器，避免两份） */
    private fun cleanId(v: Any?): String = ComicDetailAssembler.cleanId(v)

    /** 列表字段收敛规则同样交给装配器（纯函数，可 JVM 单测），这里只做桥接 */
    private fun parseList(data: Any?): List<Map<String,Any?>> = ComicDetailAssembler.parseList(data)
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

    /**
     * 给「已落库的收藏/回收站/历史」重建封面地址。
     *
     * 为什么必须在渲染时重建：库里的 cover 是**收藏那一刻**的绝对 URL。图片线路一换
     * （42.194 → 本地 CDN → 官方 CDN），旧 URL 就指向已经不存在的域名，卡片会一直转圈；
     * 而详情页每次都从 `/album` 重新解析，所以「详情能看、收藏里看不到」。
     * 这里用当前 imgHost + id 重建，host 变化后无需迁移数据。
     */
    fun coverFor(comicId: String, stored: String): String {
        val host = JMComicApp.instance.api.getImgHost().orEmpty()
        val live = com.baqian.jmcomic.api.UrlRules.coverUrl(host, comicId, "")
        // 库里的 `?v=` 保留：换封面后 update_at 会变，带 v 才能刷新缓存
        if (live.isEmpty()) return stored
        val v = stored.substringAfter("?v=", "")
        return if (v.isNotEmpty()) "$live?v=$v" else live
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
    private fun parseChapters(data: Any?) = ComicDetailAssembler.parseChapters(data)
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

    /**
     * 搜索（带 redirect_aid）。与 [searchComic] 同链路、同重试策略，只是多返回一个 id。
     *
     * 为什么需要：官方 `/search` 对本子号查询会返回 `content:[]` + `redirect_aid:"1494625"`，
     * 只认 content 的老逻辑会把它当成「无结果」。这里把 redirect_aid 透给 UI，
     * 让搜索页直接跳详情，而不是让用户对着一张空网格发呆。
     *
     * 为什么返回 Triple 而不是改 [searchComic] 的 Pair：设置页/分类页等既有调用点
     * 都在解构 Pair，改签名会连锁改动（本次改动范围要收敛）。
     *
     * 重试条件：只要 api 解析出非 null 就算成功（哪怕 content 与 redirect 都为空）。
     * 不能学旧写法按「内容非空」判失败 —— “真的没结果”是合法答案，
     * 那样会让每次空搜索白白多打 3 次请求（退避 300/900/2000ms），
     * 用户看到的是“搜个不存在的词要转三秒”。
     */
    suspend fun searchComicEx(q: String, p: Int = 1, s: String = ""): Triple<List<ComicItem>, Int, String> {
        val r = retryable { api.searchComicEx(q, p, s) } ?: return Triple(emptyList(), 0, "")
        val list = parseComics(r.list)
        val total = if (r.total > 0) r.total else list.size
        return Triple(list, total, r.redirectAid)
    }

    /**
     * 详情页第一段：只发**一次** `/album`，返回「基本信息 + 按需计算的相关推荐」。
     *
     * 拆分动机见 [ComicDetailParts]。这里必须一次请求拿全（不做二次网络请求）：
     * `related()` 只是把已经在手的 Map 映射成 ComicItem（封面归一读的是内存里的 imgHost），
     * 所以第二段的「加载/重试」不会额外打服务端，也不会让基本信息重新转圈。
     *
     * 顺带修掉的老 bug：原来 `parseComics(d["related_list"] ?: d)` 在字段缺失时把本子自己
     * 当相关推荐（自引用），现在缺失/类型不对一律空表。
     *
     * @return null 表示请求彻底失败（重试后仍空）——UI 侧据此显示失败态，不要当成「没有推荐」
     */
    suspend fun openComicDetail(id: String): ComicDetailParts? {
        val d = retryable { api.getComicDetail(id)?.takeIf { it.isNotEmpty() } } ?: return null
        db.detailDao().insert(CachedDetail(id, gson.toJson(d)))
        return ComicDetailAssembler.assemble(d, id, ::mapToComic)
    }

    /**
     * 兼容包装：老调用点（下载器取 `series`、旧详情页）继续用整块 [ComicDetail]。
     *
     * 行为与拆分前一致：一次 `/album` + 写 CachedDetail + 相关推荐一起映射好。
     * 新代码请直接用 [openComicDetail]，别走这条把两段又揉回一段的路。
     */
    suspend fun getComicDetail(id: String): ComicDetail? =
        openComicDetail(id)?.let { it.basic.copy(relatedComics = it.related()) }

    /**
     * 全站卡片徽标快照（收藏红心 + 下载状态）。
     *
     * 两条 Room Flow 合成一份状态：任一张表变化就自动重发，UI 侧 `collectAsStateWithLifecycle`
     * 即可，不需要每个页面各自查库。数据量很小（收藏 id 列表 + 下载记录行），
     * 全量映射的开销远低于逐卡查询。
     *
     * 失败处理是「先重试、再降级」两段：
     *  - `retry(2)`：Room 在极端情况（库损坏、迁移中断、磁盘满）会往 Flow 里抛异常，
     *    retry 会对上游**重新订阅**（Room 的 Flow 是冷流，重订阅=重开一次 InvalidationTracker 观察），
     *    间隔 500ms 再给两次机会 —— 一次抖动不该让全站徽标失明；
     *  - `catch`：连试三次仍失败才降级成空快照（徽标只是装饰性信息，**绝不能**把整页 UI 打崩）。
     *    catch 之后这条 Flow 就正常结束了，恢复靠 UI 侧 `collectAsStateWithLifecycle` 的
     *    onStop/onStart（切页返回、锁屏解锁）重新订阅，不需要额外重连逻辑。
     */
    fun libraryBadges(): Flow<LibraryBadgeState> = combine(
        db.comicDao().favoriteIdsFlow(),
        db.downloadDao().allFlow()
    ) { favoriteIds, downloads ->
        libraryBadgeState(favoriteIds, downloads.map { it.comicId to it.status })
    }
        // retry 的 predicate **只有一个参数**（cause）且必须返回 Boolean（true = 再试一次）；
        // 双参 (cause, attempt) 的形态是 retryWhen，混用会直接编译失败。
        // delay 后面要显式给出 true，只写 `{ delay(500) }` 会因为返回 Unit 编译不过。
        .retry(2) { delay(500L); true }
        .catch { emit(LibraryBadgeState()) }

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
        val pages0 = parsePages(d["images"], chapterId)
        // 服务端开了图片加密（img_token）时，把这一章的页地址换成 token：
        // 一次请求签一批，失败/老服务端返回空表就保持原地址，不影响阅读。
        val pages = if (pages0.isEmpty()) pages0 else {
            val signed = try { api.signImageUrls(pages0.map { it.image }) } catch (_: Exception) { emptyMap() }
            if (signed.isEmpty()) pages0
            else pages0.map { p -> signed[p.image]?.let { p.copy(image = it) } ?: p }
        }
        return ComicReadData(chapterId, d["name"]?.toString()?:"", totalPages, scrambleId, pages, d["addtime"]?.toString()?:"")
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

    /**
     * 收藏 / 取消收藏。
     *
     * v1.1.1 起同时维护两张新表（详情页的 FavoriteFolderDialog 不改，统一在这里挂钩）：
     *  - favorite_items：这个本子落在哪个文件夹、同层第几位；
     *  - comic_tags：把详情页带来的 tags 镜像成 source="jm" 的标签行，
     *    收藏完立刻能在「我的收藏 → 筛选」里按标签过滤，不需要再打开详情页。
     */
    suspend fun toggleFavorite(comic: ComicItem, folderId: String = "") {
        val e = db.comicDao().getById(comic.id)
        if (e?.isFavorite == true) {
            db.comicDao().updateFav(comic.id, false)
            // 取消收藏：位置行必须删掉，否则树视图会留下“点进去什么都没有”的幽灵条目；
            // 标签也一并清掉 —— 标签统计只算收藏中的本子，留着会污染筛选面板。
            db.favoriteItemDao().delete(comic.id)
            db.comicTagDao().deleteByComic(comic.id)
        } else {
            db.comicDao().insert(CachedComic(id=comic.id,name=comic.name,author=comic.author,tags=comic.tags,cover=comic.cover,isFavorite=true,favoriteFolder=folderId))
            val now = System.currentTimeMillis()
            // 新收藏排在本层最前（当前最小值 - 1），与老 UI「最新收藏在前」观感一致，且不必全层重排
            val min = db.favoriteItemDao().minSort(folderId) ?: 0
            db.favoriteItemDao().upsert(FavoriteItemEntity(comic.id, folderId, min - 1, now))
            val tagRows = comic.tags.split(',', '，', ';', '；').asSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .map { ComicTagEntity(comic.id, it, "jm", now) }.toList()
            if (tagRows.isNotEmpty()) db.comicTagDao().upsertAll(tagRows)
        }
    }
    /**
     * 取消收藏的唯一入口：`cached_comics` 之外还要清 `favorite_items`（树位置）与 `comic_tags`（标签），
     * 否则文件夹「N 本」虚高、筛选面板出现幽灵标签（AUDIT-v1.1.1 P1-1）。
     * 详情页/阅读页原先直接调 `comicDao().updateFav(false)`，绕过了这里。
     */
    suspend fun unfavorite(id: String) {
        db.comicDao().updateFav(id, false)
        db.favoriteItemDao().delete(id)
        db.comicTagDao().deleteByComic(id)
    }

    suspend fun toggleFavorite(c: CachedComic) {
        db.comicDao().updateFav(c.id, !c.isFavorite)
        if (c.isFavorite) {
            // 取消收藏时同样要清位置行与标签，见上面 toggleFavorite(ComicItem) 的说明
            db.favoriteItemDao().delete(c.id)
            db.comicTagDao().deleteByComic(c.id)
        }
    }
    suspend fun pinComic(id: String) { val e = db.comicDao().getById(id)?:return; db.comicDao().updatePin(id, !e.isPinned, if (e.isPinned) 0 else System.currentTimeMillis().toInt() and Int.MAX_VALUE) }
    suspend fun moveToFront(id: String) { db.comicDao().updateAddTime(id, System.currentTimeMillis()) }
    suspend fun deleteFavorites(ids: List<String>) { db.comicDao().deleteFavs(ids) }
    suspend fun getLocalFavorites(desc: Boolean = true) = if (desc) db.comicDao().getFavorites() else db.comicDao().getFavoritesAsc()
    suspend fun getLocalFavoritesByFolder(fid: String, desc: Boolean = true) = if (desc) db.comicDao().getFavoritesByFolder(fid) else db.comicDao().getFavoritesByFolderAsc(fid)
    suspend fun searchLocalFavorites(q: String) = db.comicDao().searchFavorites(q)
    /** 新建文件夹；parentId 非空即建子文件夹（v5 文件树） */
    suspend fun createFolder(name: String, parentId: String = ""): String {
        val id = "f" + System.currentTimeMillis() + (System.nanoTime() % 1000).toString().padStart(3, '0')
        db.folderDao().insert(FavoriteFolderEntity(id = id, name = name, sortOrder = db.folderDao().getByParent(parentId).size, parentId = parentId))
        return id
    }
    suspend fun getFolders() = db.folderDao().getAll()
    /** 删除文件夹本身：子文件夹上移到根层，本子留在原位（不动收藏内容） */
    suspend fun deleteFolder(id: String) { db.folderDao().reparentChildren(id, ""); db.folderDao().delete(id) }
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
        // v5：位置行与标签跟着走（回收站恢复时能回到原文件夹，见 restoreFromTrash）
        if (ids.isNotEmpty()) {
            db.favoriteItemDao().deleteByIds(ids)
            db.comicTagDao().deleteByComics(ids)
        }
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
            // v5：恢复位置行（不回到原文件夹就会在所有文件夹里都看不到这本）与标签镜像
            val now = System.currentTimeMillis()
            val min = db.favoriteItemDao().minSort(t.favoriteFolder) ?: 0
            db.favoriteItemDao().upsert(FavoriteItemEntity(t.id, t.favoriteFolder, min - 1, now))
            val tagRows = t.tags.split(',', '，', ';', '；').asSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .map { ComicTagEntity(t.id, it, "jm", now) }.toList()
            if (tagRows.isNotEmpty()) db.comicTagDao().upsertAll(tagRows)
        }
        db.trashDao().deleteByIds(ids)
    }
    suspend fun deleteTrashPermanently(ids: List<String>) = db.trashDao().deleteByIds(ids)
    suspend fun emptyTrash() = db.trashDao().clear()

    /** 删除文件夹：其中的漫画移入回收站（可恢复），再删除文件夹本身；子文件夹上移到根层 */
    suspend fun deleteFolderToTrash(id: String) {
        db.folderDao().reparentChildren(id, "")
        val comics = db.comicDao().getFavoritesByFolder(id)
        if (comics.isNotEmpty()) moveFavoritesToTrash(comics.map { it.id })
        // 位置表兜底：历史上可能有没有对应 cached_comics 行的残留 item
        db.favoriteItemDao().byFolder(id).forEach { db.favoriteItemDao().delete(it.comicId) }
        db.folderDao().delete(id)
    }

    // 缓存用户信息（跨页面保持）
    var cachedUserInfo: com.baqian.jmcomic.data.model.UserInfo? = null
}
