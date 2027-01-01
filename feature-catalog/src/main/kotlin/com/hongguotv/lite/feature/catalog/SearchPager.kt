package com.hongguotv.lite.feature.catalog

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.UpstreamError

/**
 * 一次搜索/翻页的结果——页面据此决定 toast、落焦与是否重画，不自己判断过程。
 *
 * - [presented]：模型已经切到目标页（含完整剧名聚合完成、或过期后重搜的第 1 页），页面应
 *   把光标交给第一张结果卡并重画。
 * - [pageFailed]：翻页失败（会话过期的自动重搜也算在翻页侧）；当前页与已取到的窗口原样保留，
 *   页面只提示一句，不把已有结果换成错误态。
 * - [expiredRestart]：翻页时会话过期、已清空并自动从第 1 页重搜（提示文案由页面说）。
 * - [superseded]：等待期间搜索词已被新搜索替换，本次结果作废，页面什么都不做。
 *   首页失败时 [presented] 为 false 且 [pageFailed] 为 null——错误已写进 [SearchModel.error]。
 */
internal data class SearchOutcome(
    val presented: Boolean = false,
    val pageFailed: UpstreamError? = null,
    val expiredRestart: Boolean = false,
    val superseded: Boolean = false,
) {
    companion object {
        val SUPERSEDED = SearchOutcome(superseded = true)
    }
}

/**
 * 搜索/翻页流程：只谈「发哪些请求、结果怎么进内存窗口、会话过期怎么退回第 1 页、失败怎么归类」，
 * 不碰任何 View。
 *
 * 行为基准是 2026-12-31 App 内搜索改造后的 SearchPage 内联实现（逐条对齐）：
 * - 第 1 页清空旧结果再取；命中完整剧名锚点时补拉一次季线，两季以上才切聚合视图；
 *   季线请求失败静默回退普通结果。补季线前先通知一次状态变化（占位「正在整理季线…」）。
 * - 翻页只在内存窗口缺数据时按服务端页号顺序补拉；窗口够用则纯内存切换、不发请求。
 * - 翻页会话过期（`SearchSessionExpired`）：清空结果、从第 1 页重搜——重搜失败按首页失败展示，
 *   但过期这件事仍通过 [SearchOutcome.expiredRestart] 告诉页面。
 * - 翻页失败（其余 `UpstreamError`）：保留当前页，交给页面提示；首页失败写进 `model.error`。
 * - 取消原样抛出（不吞），搜索词被替换则返回 [SearchOutcome.SUPERSEDED] 且不动 `loading`。
 *
 * 为什么在这里而不是底层：游标、TTL 与页序由仓库内部保证，页面只关心「这一页能不能拿到」；
 * 把「窗口/重试/过期重来」收在页面旁的这一个模块里，可用假端口在 JVM 上测完整个流程。
 */
internal class SearchPager(
    private val content: ContentPort,
    private val model: SearchModel,
) {

    /**
     * 执行一次搜索或翻页（[page] 从 1 起；[page] > 1 表示翻页）。
     *
     * [ascending] 是此刻的「季线正序」开关；只影响聚合视图的窗口顺序，不改变请求。
     * [onStateChanged] 在两类时点调用：进入加载态（已清空旧结果/恢复上一屏）与命中锚点等待季线。
     * 方法返回后页面应再调用一次自己的渲染，把最终结果画出来。
     */
    suspend fun load(
        keyword: String,
        filter: ContentFilter,
        page: Int,
        ascending: Boolean,
        onStateChanged: () -> Unit = {},
    ): SearchOutcome {
        val firstPage = page <= 1
        if (firstPage) model.clearResult()
        model.keyword = keyword
        model.loading = true
        onStateChanged()

        var asFirstPage = firstPage
        var expiredRestart = false
        try {
            if (firstPage) {
                if (!loadFirstPage(keyword, filter, ascending, onStateChanged)) return SearchOutcome.SUPERSEDED
            } else {
                try {
                    if (!fetchMissingPages(keyword, filter, page)) return SearchOutcome.SUPERSEDED
                    model.loading = false
                    model.present(page, ascending)
                } catch (_: UpstreamError.SearchSessionExpired) {
                    if (model.keyword != keyword) return SearchOutcome.SUPERSEDED
                    // 翻页凭据只在短时间内有效：过期就回到第 1 页重搜，不把当前页换成错误
                    expiredRestart = true
                    asFirstPage = true
                    model.clearResult()
                    model.keyword = keyword
                    if (!loadFirstPage(keyword, filter, ascending, onStateChanged)) {
                        return SearchOutcome(expiredRestart = true, superseded = true)
                    }
                }
            }
        } catch (error: UpstreamError) {
            if (model.keyword != keyword) return SearchOutcome.SUPERSEDED
            model.loading = false
            return if (asFirstPage) {
                model.error = error
                SearchOutcome(expiredRestart = expiredRestart)
            } else {
                // 翻页失败：保留当前页，只提示一句
                SearchOutcome(pageFailed = error)
            }
        }
        return SearchOutcome(presented = true, expiredRestart = expiredRestart)
    }

    /** 第 1 页：取结果 → 命中完整剧名锚点则补季线聚合（失败静默回退）→ 切到第 1 页。 */
    private suspend fun loadFirstPage(
        keyword: String,
        filter: ContentFilter,
        ascending: Boolean,
        onStateChanged: () -> Unit,
    ): Boolean {
        val result = content.search(keyword, filter, 1)
        if (model.keyword != keyword) return false
        model.absorb(result)
        val anchor = model.anchor()
        if (anchor != null) {
            onStateChanged()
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
