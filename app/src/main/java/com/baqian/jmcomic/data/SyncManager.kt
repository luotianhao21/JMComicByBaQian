package com.baqian.jmcomic.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.baqian.jmcomic.JMComicApp
import com.baqian.jmcomic.data.local.CachedComic
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.launch

object SyncManager {
    var isSyncing by mutableStateOf(false); private set
    var currentPage by mutableIntStateOf(0); private set
    var totalSynced by mutableIntStateOf(0); private set
    var showDoneToast by mutableStateOf(false)

    fun startSync(repo: DataRepository, onDone: (() -> Unit)? = null) {
        if (isSyncing) return
        isSyncing = true
        currentPage = 0
        totalSynced = 0
        showDoneToast = false

        JMComicApp.instance.appScope.launch {
            try {
                var page = 1
                val baseTime = System.currentTimeMillis()
                val seenIds = mutableSetOf<String>()
                while (page <= 500) {
                    val rawList = repo.getFavoritesRaw(page)
                    if (rawList.isEmpty()) break
                    currentPage = page
                    // 提取本页所有 ID，检测是否全部重复（API 超出实际页数后会重复返回）
                    val pageIds = rawList.mapNotNull { m ->
                        when (val v = m["id"] ?: m["aid"]) {
                            is Double -> v.toLong().toString()
                            is Number -> v.toLong().toString()
                            is String -> v.substringBefore('.').takeIf { it.isNotEmpty() }
                            else -> v?.toString()?.takeIf { it.isNotEmpty() }
                        }
                    }
                    val newIds = pageIds.filter { it !in seenIds }
                    if (pageIds.isNotEmpty() && newIds.isEmpty()) {
                        break
                    }
                    seenIds.addAll(pageIds)
                    rawList.forEachIndexed { idx, m ->
                        val id = when (val v = m["id"] ?: m["aid"]) {
                            is Double -> v.toLong().toString()
                            is Number -> v.toLong().toString()
                            is String -> v.substringBefore('.')
                            else -> v?.toString() ?: ""
                        }
                        if (id.isEmpty()) return@forEachIndexed
                        val serverTime = (m["addtime"] as? Double)?.toLong()
                            ?: (m["addtime"] as? String)?.toLongOrNull()
                            ?: (m["favorite_time"] as? Double)?.toLong()
                            ?: (m["create_time"] as? Double)?.toLong()
                        val addTime = if (serverTime != null && serverTime > 0) {
                            if (serverTime < 10000000000L) serverTime * 1000L else serverTime
                        } else {
                            baseTime - (page.toLong() * 100 + idx)
                        }
                        val existing = repo.db.comicDao().getById(id)
                        if (existing == null) {
                            val rawCover = m["image"]?.toString() ?: m["cover"]?.toString() ?: m["thumb"]?.toString() ?: ""
                            val coverUrl = if (rawCover.startsWith("http")) rawCover else {
                                val imgHost = JMComicApp.instance.api.getImgHost()
                                if (!imgHost.isNullOrEmpty()) "$imgHost/media/albums/${id}_3x4.jpg" else ""
                            }
                            repo.db.comicDao().insert(CachedComic(
                                id = id,
                                name = m["name"]?.toString() ?: m["title"]?.toString() ?: "",
                                author = ((m["author"] as? List<*>)?.joinToString(", ") ?: m["author"]?.toString()) ?: "",
                                tags = ((m["tags"] as? List<*>)?.joinToString(", ") ?: m["tags"]?.toString()) ?: "",
                                cover = coverUrl,
                                isFavorite = true,
                                addTime = addTime
                            ))
                        } else {
                            repo.db.comicDao().updateAddTime(id, addTime)
                        }
                        totalSynced++
                    }
                    page++
                }
            } catch (e: Exception) {
            }
            isSyncing = false
            showDoneToast = true
            onDone?.invoke()
        }
    }

    fun dismissToast() { showDoneToast = false }
}
