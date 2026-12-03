package com.baqian.jmcomic.data.repository

import android.content.Context
import com.baqian.jmcomic.api.LOGIN_SERVER_BASE
import com.baqian.jmcomic.data.CloudSyncManager
import com.baqian.jmcomic.data.local.*
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 标签 + 计数（筛选面板 / 标签编辑弹窗共用） */
data class TagCount(val tag: String, val count: Int)

/**
 * 收藏文件树 + 标签的领域仓库（v1.1.1）。
 *
 * 为什么要单独一层而不是继续堆在 DataRepository 里：
 *  - DataRepository 已经是“全站 API + 数据库门面”，收藏树需要一堆「重排 / 上移 / 级联删除」的
 *    组合逻辑，这些步骤必须在一个地方原子地按顺序执行（先移子文件夹、再移本子、最后删自己）；
 *  - 新 UI 只依赖本类，DataRepository 里原有的收藏方法保持原语义，避免影响备份、回收站、同步。
 *
 * 所有方法都跑在 IO（Room 的 suspend DAO 自带调度），UI 不直接碰 DAO。
 */
class FavoritesRepository(private val repo: DataRepository, private val ctx: Context) {

    private val db get() = repo.db
    private val prefs by lazy { PreferenceManager(ctx) }
    private val gson = Gson()
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    // ───────────────────────────── 文件夹（树） ─────────────────────────────

    /** 某一层的子文件夹，按层内顺序 */
    suspend fun folders(parentId: String): List<FavoriteFolderEntity> = db.folderDao().getByParent(parentId)

    suspend fun allFolders(): List<FavoriteFolderEntity> = db.folderDao().getAll()

    suspend fun folder(id: String): FavoriteFolderEntity? = db.folderDao().getById(id)

    suspend fun createFolder(name: String, parentId: String = ""): String {
        // id 用「时间戳 + 纳秒尾巴」：比 UUID 短，且同一毫秒内连续建两个文件夹也不会撞主键
        val id = "f" + System.currentTimeMillis() + (System.nanoTime() % 1000).toString().padStart(3, '0')
        val order = db.folderDao().getByParent(parentId).size
        db.folderDao().insert(FavoriteFolderEntity(id = id, name = name.trim(), sortOrder = order, parentId = parentId))
        return id
    }

    suspend fun renameFolder(id: String, name: String) {
        if (name.isNotBlank()) db.folderDao().rename(id, name.trim())
    }

    /**
     * 移动文件夹到 newParentId 下（parentId="" 即根层）。
     * 拒绝把文件夹拖进自己或自己的子孙：否则会形成环，整棵子树从界面上“消失”（再也点不回来）。
     */
    suspend fun moveFolder(id: String, newParentId: String): Boolean {
        if (id == newParentId) return false
        if (isDescendant(newParentId, id)) return false
        val order = db.folderDao().getByParent(newParentId).size
        db.folderDao().move(id, newParentId, order)
        return true
    }

    /** 判断 maybeChild 是否是 ancestorId 的子孙（沿 parentId 往上走，最多 64 层防环） */
    private suspend fun isDescendant(maybeChild: String, ancestorId: String): Boolean {
        var cur = maybeChild
        var guard = 0
        while (cur.isNotEmpty() && guard++ < 64) {
            if (cur == ancestorId) return true
            cur = db.folderDao().getById(cur)?.parentId ?: ""
        }
        return false
    }

    /**
     * 删除文件夹。
     *
     * comicsToTrash = false（默认）：子文件夹上移到父层、本子上移到父层 —— 只删“这一个文件夹”，
     * 里面的东西都还在，符合文件树里删目录的直觉。
     * comicsToTrash = true：本子走回收站（可恢复），子文件夹仍然上移 —— 用户明确要“连本子一起删”。
     */
    suspend fun deleteFolder(id: String, comicsToTrash: Boolean = false) {
        val parent = db.folderDao().getById(id)?.parentId ?: ""
        // 1) 子文件夹先上移：必须在删自己之前做，否则子文件夹的 parentId 指向空号变成孤儿
        db.folderDao().reparentChildren(id, parent)
        renumberFolders(parent)

        // 2) 本子：上移到父层（保持原有相对顺序）或进回收站
        val items = db.favoriteItemDao().byFolder(id)
        if (items.isNotEmpty()) {
            if (comicsToTrash) {
                repo.moveFavoritesToTrash(items.map { it.comicId })
            } else {
                var next = db.favoriteItemDao().maxSort(parent) ?: -1
                for (it in items) {
                    db.favoriteItemDao().place(it.comicId, parent, ++next, System.currentTimeMillis())
                    // 兼容列也要跟着改：备份导出、回收站快照读的还是 cached_comics.favoriteFolder
                    repo.db.comicDao().updateFav(it.comicId, true, parent)
                }
            }
        }

        // 3) 最后删文件夹本身
        db.folderDao().delete(id)
        renumberFolders(parent)
    }

    private suspend fun renumberFolders(parentId: String) {
        db.folderDao().getByParent(parentId).forEachIndexed { i, f -> db.folderDao().setSort(f.id, i) }
    }

    /** 文件夹里直接有的本子数（不含子文件夹）。文件夹本身不计入收藏数，所以这里只数“内容” */
    suspend fun directCounts(): Map<String, Int> = db.favoriteItemDao().all().groupingBy { it.folderId }.eachCount()

    // ───────────────────────────── 本子位置 ─────────────────────────────

    suspend fun allItems(): List<FavoriteItemEntity> = db.favoriteItemDao().all()

    suspend fun itemsIn(folderId: String): List<FavoriteItemEntity> = db.favoriteItemDao().byFolder(folderId)

    /**
     * 兜底补位置行：同步 / 备份导入 / 老数据只会写 cached_comics，
     * 没有 favorite_items 行的话本子在树视图里会直接不见。进入收藏页时调用一次。
     */
    suspend fun ensureAllItems() {
        val favorites = repo.getLocalFavorites()
        val known = db.favoriteItemDao().all().map { it.comicId }.toHashSet()
        val missing = favorites.filter { it.id !in known }
        if (missing.isEmpty()) return
        val now = System.currentTimeMillis()
        // 每个文件夹各自取最大 sortIndex 往后排：不同文件夹的序号互不相干，
        // 用统一的根层最大值会让其它文件夹里出现重复序号（顺序不稳定）
        val nextByFolder = HashMap<String, Int>()
        val rows = missing.map { c ->
            val folder = c.favoriteFolder
            val next = (nextByFolder[folder] ?: (db.favoriteItemDao().maxSort(folder) ?: -1)) + 1
            nextByFolder[folder] = next
            FavoriteItemEntity(c.id, folder, next, now)
        }
        db.favoriteItemDao().upsertAll(rows)
    }

    /** 收藏动作完成后写入位置（folderId 来自收藏弹窗选择的文件夹） */
    suspend fun placeComic(comicId: String, folderId: String = "") {
        if (db.favoriteItemDao().byComic(comicId) != null) return
        val min = db.favoriteItemDao().minSort(folderId) ?: 0
        db.favoriteItemDao().upsert(FavoriteItemEntity(comicId, folderId, min - 1, System.currentTimeMillis()))
        repo.db.comicDao().updateFav(comicId, true, folderId)
    }

    /** 移到当前文件夹最前（sortIndex 取“当前最小值 - 1”，不必重排全层） */
    suspend fun moveComicToFront(comicId: String) {
        val item = db.favoriteItemDao().byComic(comicId) ?: return
        val min = db.favoriteItemDao().minSort(item.folderId) ?: 0
        db.favoriteItemDao().place(comicId, item.folderId, min - 1, System.currentTimeMillis())
    }

    /**
     * 把本子移到 targetFolderId 的第 targetIndex 位（拖拽落点）。
     * 目标层与来源层都会重编号 0..n-1：拖拽会让索引出现空洞/重复，
     * 只有连续编号才能让“按落点插入”与“下次拖拽”得到同一结果。
     */
    suspend fun moveComicTo(comicId: String, targetFolderId: String, targetIndex: Int) {
        val from = db.favoriteItemDao().byComic(comicId)?.folderId ?: ""
        val target = db.favoriteItemDao().byFolder(targetFolderId)
            .map { it.comicId }.filter { it != comicId }.toMutableList()
        val idx = targetIndex.coerceIn(0, target.size)
        target.add(idx, comicId)
        db.favoriteItemDao().place(comicId, targetFolderId, idx, System.currentTimeMillis())
        target.forEachIndexed { i, id -> db.favoriteItemDao().setSortIndex(id, i) }
        if (from != targetFolderId) {
            db.favoriteItemDao().byFolder(from).filter { it.comicId != comicId }
                .forEachIndexed { i, it -> db.favoriteItemDao().setSortIndex(it.comicId, i) }
        }
        // 兼容列：cached_comics.favoriteFolder 与树保持一致（备份/回收站/老代码都读它）
        repo.db.comicDao().updateFav(comicId, true, targetFolderId)
    }

    /** 同层重排：UI 给出「这一层最终顺序」，仓库只负责落库 */
    suspend fun reorder(folderId: String, orderedComicIds: List<String>) {
        orderedComicIds.forEachIndexed { i, id -> db.favoriteItemDao().setSortIndex(id, i) }
    }

    suspend fun removeComic(comicId: String) = db.favoriteItemDao().delete(comicId)

    // ───────────────────────────── 标签 ─────────────────────────────

    /**
     * 写入标签。source="jm" 用于收藏动作完成后把详情页 tags 镜像下来，
     * "custom" 用于用户自己加的词。写成功后尽力同步登录服（失败静默，绝不影响本地）。
     */
    suspend fun upsertTags(comicId: String, tags: List<String>, source: String = "jm") {
        if (comicId.isEmpty()) return
        val now = System.currentTimeMillis()
        val rows = tags.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { ComicTagEntity(comicId, it, source, now) }
            .toList()
        if (rows.isEmpty()) return
        db.comicTagDao().upsertAll(rows)
        runCatching { syncTagsToServer(listOf(comicId to rows.map { it.tag })) }
    }

    suspend fun tagRowsOf(comicId: String): List<ComicTagEntity> = db.comicTagDao().byComic(comicId)

    suspend fun tagsOf(comicId: String): List<String> = db.comicTagDao().byComic(comicId).map { it.tag }

    suspend fun deleteTag(comicId: String, tag: String) = db.comicTagDao().delete(comicId, tag)

    suspend fun deleteAllTags(comicId: String) = db.comicTagDao().deleteByComic(comicId)

    /** comicId → 标签列表，筛选/搜索用（一次全表读，几千行以内） */
    suspend fun tagMap(): Map<String, List<String>> =
        db.comicTagDao().all().groupBy({ it.comicId }, { it.tag })

    /** 本地统计（无网可用）：只统计收藏中的本子由调用方保证显式过滤，但标签行本身跟随收藏生命周期删除 */
    suspend fun localStats(): List<TagCount> = db.comicTagDao().stats().map { TagCount(it.tag, it.cnt) }

    /**
     * 筛选面板的标签统计：优先用登录服聚合（跨设备一致），失败/空结果回落本地。
     * 本机无网时延 6~8s 会让人以为卡死 —— 所以超时压得很短，失败立刻回落。
     */
    suspend fun tagStats(): List<TagCount> {
        val remote = runCatching { fetchServerStats() }.getOrNull()
        if (!remote.isNullOrEmpty()) return remote
        return localStats()
    }

    private suspend fun machineCode(): String =
        prefs.getOrInitMachineCode { CloudSyncManager.generateMachineCode(ctx) }

    /** GET /api/tags/stats?machine=… → [{"tag":"巨乳","count":12}, …]；任何异常都返回 null */
    private suspend fun fetchServerStats(): List<TagCount>? = withContext(Dispatchers.IO) {
        try {
            val mc = machineCode()
            if (mc.isEmpty()) return@withContext null
            val url = "${com.baqian.jmcomic.data.CloudSyncManager.baseUrl}/api/tags/stats?machine=" +
                java.net.URLEncoder.encode(mc, "UTF-8")
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val root = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                if (root.get("code")?.asInt != 200) return@withContext null
                val data = root.getAsJsonArray("data") ?: return@withContext null
                data.mapNotNull { el ->
                    val o = el.asJsonObject
                    val tag = o.get("tag")?.asString?.trim().orEmpty()
                    if (tag.isEmpty()) null else TagCount(tag, o.get("count")?.asInt ?: 0)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** POST /api/tags/sync {"machine":…,"items":[{"comic_id":…,"tags":[…]}]}；失败静默 */
    suspend fun syncTagsToServer(items: List<Pair<String, List<String>>>): Boolean = withContext(Dispatchers.IO) {
        try {
            val mc = machineCode()
            if (mc.isEmpty() || items.isEmpty()) return@withContext false
            val payload = linkedMapOf<String, Any?>(
                "machine" to mc,
                "items" to items.map { (id, tags) -> mapOf("comic_id" to id, "tags" to tags) }
            )
            val body = gson.toJson(payload).toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url("${com.baqian.jmcomic.data.CloudSyncManager.baseUrl}/api/tags/sync").post(body).build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 把 cached_comics.tags（老数据 / 刚收藏但没写标签的本子）补成 source="jm" 的标签行。
     * 只补「一行标签都没有」的本子，避免覆盖用户后来删掉的标签。
     */
    suspend fun seedTagsFromFavorites() {
        val favorites = repo.getLocalFavorites()
        if (favorites.isEmpty()) return
        val hasTags = db.comicTagDao().all().map { it.comicId }.toHashSet()
        val now = System.currentTimeMillis()
        val rows = mutableListOf<ComicTagEntity>()
        for (c in favorites) {
            if (c.id in hasTags) continue
            c.tags.split(',', '，', ';', '；')
                .asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .forEach { rows += ComicTagEntity(c.id, it, "jm", now) }
        }
        if (rows.isNotEmpty()) db.comicTagDao().upsertAll(rows)
    }
}
