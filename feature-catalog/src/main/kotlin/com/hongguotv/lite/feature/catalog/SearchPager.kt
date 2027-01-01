package com.hongguotv.lite.feature.catalog

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.UpstreamError

/**
 * 一次搜索/翻页的结果——页面据此决定 toast、落焦与是否重画，不自己判断过程。
 */
internal sealed interface SearchOutcome {
    /** 模型已经切到目标页（含完整剧名聚合完成、或过期后重搜成功的第 1 页），页面把光标交给第一张卡并重画。 */
    data object Presented : SearchOutcome

    /** 首页失败（含过期重搜又失败）：错误已写进 `SearchModel.error`，页面按错误态展示。 */
    data object FirstPageFailed : SearchOutcome

    /** 翻页失败：当前页与已取到的窗口原样保留，页面只提示一句，不把已有结果换成错误态。 */
    data class PageFailed(val error: UpstreamError) : SearchOutcome

    /** 等待期间搜索词已被新搜索替换：本次结果作废，页面什么都不做。 */
    data object Superseded : SearchOutcome
}

/**
 * 搜索/翻页流程：只谈「发哪些请求、结果怎么进内存窗口、会话过期怎么退回第 1 页、失败怎么归类」，
 * 不碰任何 View。
 *
 * 职责边界：
 * - 第 1 页清空旧结果再取；命中完整剧名锚点时补拉一次季线，两季以上才切聚合视图；
 *   季线请求失败静默回退普通结果。补季线前调用 [onWaitingSeasonLine]（页面据此挂占位）。
 * - 翻页只在内存窗口缺数据时按服务端页号顺序补拉；窗口够用则纯内存切换、不发请求。
 * - 翻页会话过期（`SearchSessionExpired`）：先调用 [onExpired]（页面据此提示），再清空结果、
 *   从第 1 页重搜；重搜失败按首页失败返回，重搜期间搜索词被替换仍保留已提示的事实。
 * - 翻页失败（其余 `UpstreamError`）：保留当前页，返回 [SearchOutcome.PageFailed]；
 *   首页失败写进 `model.error` 并返回 [SearchOutcome.FirstPageFailed]。
 * - 取消原样抛出（不吞）；搜索词被替换返回 [SearchOutcome.Superseded] 且不动 `loading`。
 *
 * 调用分两步：[begin] 同步把界面状态置为加载中（并清掉旧结果），调用方先画一帧；
 * 再调用 [load] 做网络请求。这样「点下搜索立即进加载态」不依赖协程调度时机。
 */
internal class SearchPager(
    private val content: ContentPort,
    private val model: SearchModel,
) {

    /**
     * 同步准备界面状态：[page] ≤ 1 时清空旧结果，写入关键词并进入加载态。
     * 不碰输入框/联想/键盘等页面自己的状态，那些由页面在调用前处理。
     */
    fun begin(keyword: String, page: Int) {
        if (page <= 1) model.clearResult()
        model.keyword = keyword
        model.loading = true
    }

    /**
     * 执行一次搜索或翻页（[page] 从 1 起；[page] > 1 表示翻页），调用前须先 [begin]。
     *
     * [ascending] 是此刻的「季线正序」开关；只影响聚合视图的窗口顺序，不改变请求。
     * [onWaitingSeasonLine] 命中锚点等待季线时调用；[onExpired] 翻页会话过期、即将清空重搜时调用。
     */
    suspend fun load(
        keyword: String,
        filter: ContentFilter,
        page: Int,
        ascending: Boolean,
        onWaitingSeasonLine: () -> Unit = {},
        onExpired: () -> Unit = {},
    ): SearchOutcome {
        val firstPage = page <= 1
        var asFirstPage = firstPage
        try {
            if (firstPage) {
                if (!loadFirstPage(keyword, filter, ascending, onWaitingSeasonLine)) return SearchOutcome.Superseded
            } else {
                try {
                    if (!fetchMissingPages(keyword, filter, page)) return SearchOutcome.Superseded
                    model.loading = false
                    model.present(page, ascending)
                } catch (_: UpstreamError.SearchSessionExpired) {
                    if (model.keyword != keyword) return SearchOutcome.Superseded
                    // 翻页凭据只在短时间内有效：先通知页面（提示由页面说），再回到第 1 页重搜
                    onExpired()
                    asFirstPage = true
                    model.clearResult()
                    model.keyword = keyword
                    if (!loadFirstPage(keyword, filter, ascending, onWaitingSeasonLine)) {
                        return SearchOutcome.Superseded
                    }
                }
            }
        } catch (error: UpstreamError) {
            if (model.keyword != keyword) return SearchOutcome.Superseded
            model.loading = false
            return if (asFirstPage) {
                model.error = error
                SearchOutcome.FirstPageFailed
            } else {
                SearchOutcome.PageFailed(error)
            }
        }
        return SearchOutcome.Presented
    }

    /** 第 1 页：取结果 → 命中完整剧名锚点则补季线聚合（失败静默回退）→ 切到第 1 页。 */
    private suspend fun loadFirstPage(
        keyword: String,
        filter: ContentFilter,
        ascending: Boolean,
        onWaitingSeasonLine: () -> Unit,
    ): Boolean {
        val result = content.search(keyword, filter, 1)
        if (model.keyword != keyword) return false
        model.absorb(result)
        val anchor = model.anchor()
        if (anchor != null) {
            onWaitingSeasonLine()
            val line = try {
                content.seasons(anchor.id, anchor)
            } catch (_: UpstreamError) {
                null
            }
            if (model.keyword != keyword) return false
            if (line != null && line.seasons.size >= 2) model.setSeasonLine(line.seasons)
        }
        model.loading = false
        model.present(1, ascending)
        return true
    }

    /** 窗口缺数据时按服务端页号顺序补拉；返回 false = 搜索词已被替换，结果作废。 */
    private suspend fun fetchMissingPages(keyword: String, filter: ContentFilter, page: Int): Boolean {
        while (!model.hasWindow(page)) {
            val next = model.nextServerPage() ?: break
            val fetched = content.search(keyword, filter, next)
            if (model.keyword != keyword) return false
            model.absorb(fetched)
        }
        return true
    }
}
