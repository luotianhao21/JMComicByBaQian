package com.baqian.jmcomic.ui.detail

import com.baqian.jmcomic.data.model.ComicDetail
import com.baqian.jmcomic.data.model.ComicItem

/**
 * 详情页两段式加载的**纯状态模型**（零 Android / 零 Compose 依赖，可直接 JVM 单测）。
 *
 * 背景：`/album` 一次就带回 info + series + tags + author + related_list，
 * 但相关推荐要先逐项归一封面（拼 imgHost）才能上屏，而首屏真正需要的只有
 * 标题 / 封面 / 作者 / 章节 / 按钮状态。把两段拆开的状态就落在这两个 sealed interface 上：
 * 基本信息一就绪就上屏（骨架消失），相关推荐自己走「加载 → 就绪 / 失败重试 / 无则隐藏」。
 *
 * 为什么状态要显式建模，而不是用 `comic: ComicDetail?` + `loading: Boolean` + `error: String?` 三个变量：
 *  - 三变量能表达 2³ = 8 种组合，其中一半是非法态（例如 loading=true 且有 detail），
 *    UI 侧每次都要重新判断「现在到底该画什么」，历史 bug 多来自这里；
 *  - 拆成两段后组合数翻倍（16 种），必须由类型收敛成 3 + 4 种合法态。
 */

/** 第一段：本子主体信息。 */
sealed interface BasicPhase {
    /** 首屏请求中：整页骨架。 */
    data object Loading : BasicPhase

    /** 主体信息就绪：立刻渲染，**不再等相关推荐**。 */
    data class Ready(val detail: ComicDetail) : BasicPhase

    /** 请求彻底失败（重试用尽 / 网络异常）：整页失败态 + 重试 + 返回。 */
    data class Failed(val message: String) : BasicPhase
}

/** 第二段：相关推荐。 */
sealed interface RelatedPhase {
    /** 正在映射相关推荐（首屏或单个分区重试）：只画该分区的骨架，不影响主体。 */
    data object Loading : RelatedPhase

    /** 有推荐可渲染：至少 1 项。空列表不会走到这里，见 [relatedPhaseOf]。 */
    data class Ready(val items: List<ComicItem>) : RelatedPhase

    /**
     * 服务端没有给推荐（字段缺失 / 类型不对 / 空数组）：**整区连标题带分隔线一起隐藏**。
     *
     * 为什么不复用 `Ready(emptyList())`：空列表在 UI 上等于「整个分区不渲染」，
     * 而「加载失败」必须留下可见的错误提示 + 重试入口。两者若共用同一个状态，
     * 调用方只能靠 `isEmpty()` 再分叉，等于把「该不该隐藏分区」的语义散到渲染代码里；
     * 更糟的是失败会被空列表吞掉——用户看到的是「这页没有相关推荐」，
     * 而不是「推荐没加载出来，点这里重试」。
     * 用独立的 Absent 把「本来就没有」与「本该有但失败了」在类型层分开。
     */
    data object Absent : RelatedPhase

    /** 相关推荐映射失败（单分区失败，主体照常可用）：显示内联提示 + 重试。 */
    data class Failed(val message: String) : RelatedPhase
}

/**
 * 把 `ComicDetailParts.related()` 的结果收敛成 [RelatedPhase]。
 *
 * 规则：`null`（上游给不出列表）与空列表一律 [RelatedPhase.Absent] —— 两种情况在 UI 上
 * 都是「这个分区不存在」，没有可展示的内容，也不该显示空标题或空网格。
 * 非空才进入 [RelatedPhase.Ready]，所以渲染侧可以放心 `Ready.items.forEach`，不必再判空。
 */
fun relatedPhaseOf(items: List<ComicItem>?): RelatedPhase =
    if (items.isNullOrEmpty()) RelatedPhase.Absent else RelatedPhase.Ready(items)