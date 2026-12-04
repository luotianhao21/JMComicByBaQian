package com.baqian.jmcomic.ui.search

/**
 * 搜索结果是否该滚回顶部。
 *
 * 规则只有一句：**本次搜索序号比「已处理过的」更新，才算新的一次搜索**。
 *
 * 为什么不能简化成 `searchSeq > 0`：进详情页会离开组合，返回时组合重建、
 * `LaunchedEffect(searchSeq)` 会重跑。此时 seq 还是上次搜索留下的值，
 * 若按「>0 就滚顶」判断，用户滑到底点开一本再返回，列表会被弹回第一条 ——
 * 这正是被报的那个 bug。把「已处理」记在 ViewModel 里（跟着导航返回栈条目存活），
 * 返回时两者相等，位置就能保住。
 *
 * 抽成独立文件是为了能在纯 JVM 单测里直接调用（不牵扯 Compose）。
 */
internal fun shouldResetSearchScroll(searchSeq: Int, handledSeq: Int): Boolean = searchSeq > handledSeq