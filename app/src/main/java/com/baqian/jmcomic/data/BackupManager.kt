package com.baqian.jmcomic.data

import android.content.Context
import androidx.datastore.preferences.core.*
import com.baqian.jmcomic.data.local.*
import com.baqian.jmcomic.data.repository.DataRepository
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 偏好条目：通用序列化 DataStore 里的所有设置/登录/阅读器配置 */
data class PrefEntry(val name: String, val type: String, val value: String)

/** 导入结果汇总 */
data class ImportResult(val favoritesAdded:Int, val foldersAdded:Int, val tagsAdded:Int, val historyAdded:Int, val searchAdded:Int, val prefsRestored:Boolean)

/** 导入前预览：每个类别的总数与已存在数 */
data class ZipEntryInfo(val category:String, val total:Int, val existing:Int)

object BackupManager {
    private val gson = Gson()

    // ZIP 内条目文件名
    private const val FAV = "favorites.json"
    private const val FOLDERS = "folders.json"
    private const val TAGS = "tags.json"
    private const val HISTORY = "history.json"
    private const val SEARCH = "search_history.json"
    private const val PREFS = "preferences.json"

    /** 导出全部配置：收藏/文件夹/标签/观看历史/搜索历史/偏好 */
    suspend fun exportGlobal(ctx: Context, repo: DataRepository): Map<String,String> = withContext(Dispatchers.IO) {
        val map = LinkedHashMap<String,String>()
        map[FAV] = gson.toJson(repo.getLocalFavorites())
        map[FOLDERS] = gson.toJson(repo.getFolders())
        map[TAGS] = gson.toJson(repo.getLocalTagsFavorite())
        map[HISTORY] = gson.toJson(repo.getWatchHistory())
        map[SEARCH] = gson.toJson(repo.getAllSearchHistory())
        map[PREFS] = gson.toJson(exportPrefs(ctx))
        map
    }

    /** 仅导出选中的收藏（附带它们所在的文件夹，便于导入时还原分类） */
    suspend fun exportFavorites(ctx: Context, repo: DataRepository, comics: List<CachedComic>): Map<String,String> = withContext(Dispatchers.IO) {
        val map = LinkedHashMap<String,String>()
        map[FAV] = gson.toJson(comics)
        val folderIds = comics.map { it.favoriteFolder }.filter { it.isNotEmpty() }.distinct().toSet()
        if (folderIds.isNotEmpty()) {
            val folders = repo.getFolders().filter { it.id in folderIds }
            if (folders.isNotEmpty()) map[FOLDERS] = gson.toJson(folders)
        }
        map
    }

    /** 通用序列化 DataStore 全部偏好 */
    private suspend fun exportPrefs(ctx: Context): List<PrefEntry> {
        val prefs = ctx.dataStore.data.first()
        return prefs.asMap().map { (k, v) ->
            val type = when (v) {
                is String -> "String"; is Int -> "Int"; is Long -> "Long"
                is Boolean -> "Boolean"; is Float -> "Float"; is Double -> "Double"
                else -> "String"
            }
            PrefEntry(k.name, type, v.toString())
        }
    }

    /** 把偏好合并写回 DataStore */
    private suspend fun importPrefs(ctx: Context, entries: List<PrefEntry>) {
        ctx.dataStore.edit { p ->
            for (e in entries) {
                when (e.type) {
                    "String" -> p[stringPreferencesKey(e.name)] = e.value
                    "Int" -> e.value.toIntOrNull()?.let { p[intPreferencesKey(e.name)] = it }
                    "Long" -> e.value.toLongOrNull()?.let { p[longPreferencesKey(e.name)] = it }
                    "Boolean" -> e.value.toBooleanStrictOrNull()?.let { p[booleanPreferencesKey(e.name)] = it }
                    "Float" -> e.value.toFloatOrNull()?.let { p[floatPreferencesKey(e.name)] = it }
                    "Double" -> e.value.toDoubleOrNull()?.let { p[doublePreferencesKey(e.name)] = it }
                }
            }
        }
    }

    /** 写出 ZIP */
    fun writeZip(out: OutputStream, entries: Map<String,String>) {
        ZipOutputStream(out.buffered()).use { zos ->
            for ((name, json) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(json.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    /** 读入 ZIP 成 文件名→JSON */
    fun readZip(input: InputStream): Map<String,String> {
        val map = LinkedHashMap<String,String>()
        ZipInputStream(input.buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    map[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return map
    }

    private inline fun <reified T> parseList(json: String?): List<T> {
        if (json.isNullOrBlank()) return emptyList()
        return try { gson.fromJson(json, object : TypeToken<List<T>>(){}.type) ?: emptyList() } catch (_: Exception) { emptyList() }
    }

    /** 导入收藏（去重）：返回新增数量。缺失的文件夹会自动创建（名字取自 folderNameMap，否则用兜底名） */
    private suspend fun importFavorites(repo: DataRepository, comics: List<CachedComic>, folderNameMap: Map<String,String> = emptyMap()): Int {
        var added = 0
        val existingFolders = repo.getFolders().map { it.id }.toMutableSet()
        var order = existingFolders.size
        for (c in comics) {
            // 自动创建缺失的文件夹
            val fid = c.favoriteFolder
            if (fid.isNotEmpty() && fid !in existingFolders) {
                val name = folderNameMap[fid]?.takeIf { it.isNotEmpty() } ?: "未命名文件夹"
                repo.db.folderDao().insert(FavoriteFolderEntity(id=fid, name=name, sortOrder=order++))
                existingFolders.add(fid)
            }
            val existing = repo.db.comicDao().getById(c.id)
            when {
                existing == null -> { repo.db.comicDao().insert(c.copy(isFavorite=true)); added++ }
                !existing.isFavorite -> { repo.db.comicDao().updateFav(c.id, true, c.favoriteFolder); added++ }
                // 已是收藏，跳过
            }
        }
        return added
    }

    /**
     * 从 ZIP 导入。favoritesOnly=true 时只导入收藏（去重）；
     * 否则还导入文件夹/标签/历史/搜索历史/偏好。
     */
    suspend fun importFromZip(ctx: Context, repo: DataRepository, input: InputStream, favoritesOnly: Boolean): ImportResult = withContext(Dispatchers.IO) {
        val map = readZip(input)
        // 先导入文件夹并构建 id→名 映射，收藏导入时缺失的文件夹会自动创建
        val folders = parseList<FavoriteFolderEntity>(map[FOLDERS])
        val folderNameMap = folders.associate { it.id to it.name }
        for (f in folders) repo.db.folderDao().insert(f)
        val favAdded = importFavorites(repo, parseList<CachedComic>(map[FAV]), folderNameMap)
        if (favoritesOnly) return@withContext ImportResult(favAdded, folders.size, 0, 0, 0, false)

        val tags = parseList<FavoriteTagEntity>(map[TAGS])
        for (t in tags) repo.db.tagDao().insert(t)
        val history = parseList<WatchHistory>(map[HISTORY])
        for (h in history) repo.db.watchHistoryDao().insert(h)
        val search = parseList<SearchHistory>(map[SEARCH])
        for (s in search) repo.db.searchHistoryDao().insert(s)

        var prefsRestored = false
        val prefJson = map[PREFS]
        if (!prefJson.isNullOrBlank()) {
            importPrefs(ctx, parseList<PrefEntry>(prefJson))
            prefsRestored = true
        }
        ImportResult(favAdded, folders.size, tags.size, history.size, search.size, prefsRestored)
    }

    /** 导入前预览：统计每个类别的总数与已存在数 */
    suspend fun inspectZip(ctx: Context, repo: DataRepository, input: InputStream): List<ZipEntryInfo> = withContext(Dispatchers.IO) {
        val map = readZip(input)
        val result = mutableListOf<ZipEntryInfo>()

        val favs = parseList<CachedComic>(map[FAV])
        if (favs.isNotEmpty()) {
            var existing = 0
            for (c in favs) if (repo.db.comicDao().getById(c.id)?.isFavorite == true) existing++
            result += ZipEntryInfo("我的收藏", favs.size, existing)
        }
        val folders = parseList<FavoriteFolderEntity>(map[FOLDERS])
        if (folders.isNotEmpty()) {
            val ids = repo.getFolders().map { it.id }.toSet()
            result += ZipEntryInfo("收藏文件夹", folders.size, folders.count { it.id in ids })
        }
        val tags = parseList<FavoriteTagEntity>(map[TAGS])
        if (tags.isNotEmpty()) {
            val fvs = repo.getLocalTagsFavorite().map { it.filterVal }.toSet()
            result += ZipEntryInfo("标签收藏", tags.size, tags.count { it.filterVal in fvs })
        }
        val history = parseList<WatchHistory>(map[HISTORY])
        if (history.isNotEmpty()) {
            val ids = repo.getWatchHistory().map { it.comicId }.toSet()
            result += ZipEntryInfo("观看历史", history.size, history.count { it.comicId in ids })
        }
        val search = parseList<SearchHistory>(map[SEARCH])
        if (search.isNotEmpty()) result += ZipEntryInfo("搜索历史", search.size, 0)
        if (!map[PREFS].isNullOrBlank()) result += ZipEntryInfo("设置与登录", parseList<PrefEntry>(map[PREFS]).size, 0)

        result
    }
}
