package com.baqian.jmcomic.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.baqian.jmcomic.data.model.ComicItem
import com.baqian.jmcomic.data.model.HomeSectionData
import com.baqian.jmcomic.data.repository.DataRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 首页 ViewModel — 持有所有首页数据与 UI 状态。
 * 生命周期绑定到 Activity，在 Home → Detail → 返回 Home 的过程中不会被销毁，
 * 从而保证数据与滚动位置不丢失。
 */
class HomeViewModel : ViewModel() {

    // ── 分块数据（来自 GET /promote 单次请求） ──
    var sections by mutableStateOf<List<HomeSectionData>>(emptyList())
        private set
    var sectionLoading by mutableStateOf(false)
        private set

    // ── 最新上传（无限滚动） ──
    var latestList by mutableStateOf<List<ComicItem>>(emptyList())
        private set
    var latestPage by mutableIntStateOf(1)
        private set
    var hasMoreLatest by mutableStateOf(true)
        private set
    var isLoadingMore by mutableStateOf(false)
        private set

    // ── 全局状态 ──
    var isRefreshing by mutableStateOf(false)
        private set
    private var refreshJob: Job? = null
    var hasInitiallyLoaded by mutableStateOf(false)
        private set
    /** 最近一次加载是否失败：用于区分「确实为空」与「加载失败」，避免误显示空态 */
    var lastLoadFailed by mutableStateOf(false)
        private set

    // ── 滚动位置（用于返回时恢复） ──
    var savedScrollIndex by mutableIntStateOf(0)
    var savedScrollOffset by mutableIntStateOf(0)

    /** 首次加载 / 下拉刷新 / 点击主页按钮刷新 */
    fun loadData(repo: DataRepository) {
        if (isRefreshing) return
        refreshJob = viewModelScope.launch {
            if (!hasInitiallyLoaded) sectionLoading = true
            isRefreshing = true
            var failed = false

            // 单次请求获取所有分块
            try {
                sections = repo.getHomePromote()
            } catch (_: Exception) { failed = true /* keep old data */ }

            // 最新上传
            try {
                latestList = repo.getHomeLatest(1)
                latestPage = 1
                hasMoreLatest = latestList.size >= 20
            } catch (_: Exception) { failed = true /* keep old data */ }

            lastLoadFailed = failed
            sectionLoading = false
            isRefreshing = false
            hasInitiallyLoaded = true
        }
    }

    /** 取消正在进行的刷新（如用户刷新时上推页面） */
    fun cancelRefresh() {
        refreshJob?.cancel()
        isRefreshing = false
        sectionLoading = false
        // 首屏加载被用户中断时也要结束「首屏骨架」，否则会一直停在骨架态
        hasInitiallyLoaded = true
    }

    /** 加载更多最新上传 */
    fun loadMoreLatest(repo: DataRepository) {
        if (isLoadingMore || !hasMoreLatest) return
        viewModelScope.launch {
            isLoadingMore = true
            try {
                val more = repo.getHomeLatest(latestPage + 1)
                if (more.isEmpty()) hasMoreLatest = false
                else {
                    latestList = latestList + more
                    latestPage++
                }
            } catch (_: Exception) {
                hasMoreLatest = false
            }
            isLoadingMore = false
        }
    }
}
