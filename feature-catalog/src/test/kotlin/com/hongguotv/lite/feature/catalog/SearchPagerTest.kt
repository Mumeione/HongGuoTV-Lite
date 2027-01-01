package com.hongguotv.lite.feature.catalog

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Detail
import com.hongguotv.core.model.SearchResult
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.StreamInfo
import com.hongguotv.core.model.Suggestion
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.UpstreamError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * 搜索/翻页流程（SearchPager）：请求顺序、聚合、失败归类、过期重搜与取消语义。
 *
 * 假端口记录每一次 search / seasons 调用；模型就是真实的 [SearchModel]，
 * 断言看「发了哪些请求、窗口停在哪一页、页面收到的结果标志是什么」。
 */
class SearchPagerTest {

    private fun series(id: String, title: String = "测试书", season: Int = 0) =
        Series(id = id, title = title, season = season)

    private fun page(ids: Iterable<String>, page: Int = 1, hasMore: Boolean = false, title: String = "测试书") =
        SearchResult(items = ids.map { series(it, title = "$title$it") }, page = page, hasMore = hasMore)

    private class FakeContent : ContentPort {
        val searchCalls = mutableListOf<Triple<String, ContentFilter, Int>>()
        val seasonsCalls = mutableListOf<String>()
        var onSearch: suspend (String, ContentFilter, Int) -> SearchResult = { _, _, _ -> SearchResult(emptyList()) }
        var onSeasons: suspend (String, Series?) -> SeasonLine = { _, _ -> SeasonLine(emptyList()) }

        override suspend fun search(keyword: String, filter: ContentFilter, page: Int): SearchResult {
            searchCalls += Triple(keyword, filter, page)
            return onSearch(keyword, filter, page)
        }

        override suspend fun suggest(keyword: String): List<Suggestion> = emptyList()

        override suspend fun detail(seriesId: String): Detail = error("搜索流程不取详情")

        override suspend fun seasons(seriesId: String, anchor: Series?): SeasonLine {
            seasonsCalls += seriesId
            return onSeasons(seriesId, anchor)
        }

        override suspend fun stream(vid: String, maxHeight: Int): StreamInfo = error("搜索流程不取流")
    }

    private fun load(
        pager: SearchPager,
        keyword: String = "测试书",
        filter: ContentFilter = ContentFilter.ALL,
        page: Int = 1,
        ascending: Boolean = false,
        onStateChanged: () -> Unit = {},
    ): SearchOutcome = runBlocking {
        pager.load(keyword, filter, page, ascending, onStateChanged)
    }

    // ---------- 第 1 页 ----------

    @Test
    fun firstSearchLoadsAndPresentsTheFirstPage() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> page((1..3).map { it.toString() }, page = page) }
        val snapshots = mutableListOf<Pair<Boolean, Int>>()
        val pager = SearchPager(content, model)

        val outcome = load(pager, keyword = " 测试书 ") { snapshots += model.loading to model.items.size }

        // 页面在发请求前先看到加载态：旧结果已清空
        assertEquals(listOf(true to 0), snapshots)
        assertEquals(listOf(Triple(" 测试书 ", ContentFilter.ALL, 1)), content.searchCalls)
        assertTrue(outcome.presented)
        assertNull(outcome.pageFailed)
        assertFalse(outcome.expiredRestart)
        assertFalse(outcome.superseded)
        assertEquals(1, model.page)
        assertEquals(listOf("1", "2", "3"), model.items.map { it.id })
        assertFalse(model.loading)
        assertEquals(" 测试书 ", model.keyword)
        assertNull(model.error)
    }

    @Test
    fun fullTitleHitAggregatesSeasonLineAndNotifiesWhileWaiting() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> SearchResult(listOf(series("1", "测试书", season = 1)), page = page) }
        content.onSeasons = { _, _ ->
            SeasonLine(listOf(series("1", "测试书", season = 1), series("2", "测试书第二季", season = 2)))
        }
        val snapshots = mutableListOf<Triple<Boolean, Int, Boolean>>()
        val pager = SearchPager(content, model)

        val outcome = load(pager) { snapshots += Triple(model.loading, model.items.size, model.anchor() != null) }

        // 两次状态变化：进加载态；结果已吸收、锚点命中但季线还没到手（占位「正在整理季线…」）
        assertEquals(listOf(Triple(true, 0, false), Triple(true, 0, true)), snapshots)
        // 只问了第 1 页搜索 + 一次季线；没有多余的详情请求
        assertEquals(listOf(Triple("测试书", ContentFilter.ALL, 1)), content.searchCalls)
        assertEquals(listOf("1"), content.seasonsCalls)
        assertTrue(outcome.presented)
        assertFalse(outcome.expiredRestart)
        assertTrue(model.aggregated)
        // 季线默认展示新→旧
        assertEquals(listOf("2", "1"), model.items.map { it.id })
        assertFalse(model.loading)
        assertNull(model.error)
    }

    @Test
    fun ascendingPresentsOldestSeasonFirst() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> SearchResult(listOf(series("1", "测试书", season = 1)), page = page) }
        content.onSeasons = { _, _ ->
            SeasonLine(listOf(series("1", "测试书", season = 1), series("2", "测试书第二季", season = 2)))
        }
        val pager = SearchPager(content, model)

        val outcome = load(pager, ascending = true)

        assertTrue(outcome.presented)
        assertEquals(listOf("1", "2"), model.items.map { it.id })
    }

    @Test
    fun seasonLineFailureFallsBackToPlainResults() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page ->
            SearchResult(listOf(series("1", "测试书", season = 1), series("9", "杂项")), page = page, hasMore = true)
        }
        content.onSeasons = { _, _ -> throw UpstreamError.Network(IOException("offline")) }
        val pager = SearchPager(content, model)

        val outcome = load(pager)

        assertTrue(outcome.presented)
        assertFalse(model.aggregated)
        assertEquals(listOf("1", "9"), model.items.map { it.id })
        assertNull("季线失败静默回退，不把搜索变成错误页", model.error)
        assertEquals(1, content.seasonsCalls.size)
        assertFalse(model.loading)
    }

    @Test
    fun singleSeasonLineDoesNotAggregate() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> SearchResult(listOf(series("1", "测试书", season = 1)), page = page) }
        content.onSeasons = { _, _ -> SeasonLine(listOf(series("1", "测试书", season = 1))) }
        val pager = SearchPager(content, model)

        val outcome = load(pager)

        assertTrue(outcome.presented)
        assertFalse("不足两季没有「线」可言", model.aggregated)
        assertEquals(listOf("1"), model.items.map { it.id })
    }

    // ---------- 翻页 ----------

    @Test
    fun windowAlreadyInMemoryNeedsNoRequest() {
        val model = SearchModel()
        val content = FakeContent()
        // 服务端一页 20 条 = 界面两页（10 张/页）
        content.onSearch = { _, _, page -> page((1..20).map { "p$it" }, page = page, hasMore = true) }
        val pager = SearchPager(content, model)
        load(pager)

        val outcome = load(pager, page = 2)

        assertTrue(outcome.presented)
        assertNull(outcome.pageFailed)
        assertEquals("只发过首页那一次请求", listOf(Triple("测试书", ContentFilter.ALL, 1)), content.searchCalls)
        assertEquals(2, model.page)
        assertEquals((11..20).map { "p$it" }, model.items.map { it.id })
        assertFalse(model.loading)
    }

    @Test
    fun missingWindowFetchesServerPagesInOrder() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page ->
            when (page) {
                1 -> page((1..10).map { "a$it" }, page = 1, hasMore = true)
                else -> page((11..20).map { "b$it" }, page = 2, hasMore = false)
            }
        }
        val pager = SearchPager(content, model)
        load(pager)

        val outcome = load(pager, page = 2)

        assertTrue(outcome.presented)
        assertEquals(
            listOf(Triple("测试书", ContentFilter.ALL, 1), Triple("测试书", ContentFilter.ALL, 2)),
            content.searchCalls,
        )
        assertEquals(2, model.page)
        assertEquals((11..20).map { "b$it" }, model.items.map { it.id })
        assertFalse(model.loading)
    }

    @Test
    fun pagingFailureKeepsTheCurrentWindowAndReportsOnlyPageFailure() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page ->
            when (page) {
                1 -> page((1..10).map { "a$it" }, page = 1, hasMore = true)
                else -> throw UpstreamError.HttpStatus(500)
            }
        }
        val pager = SearchPager(content, model)
        load(pager)

        val outcome = load(pager, page = 2)

        assertFalse(outcome.presented)
        assertFalse(outcome.expiredRestart)
        assertFalse(outcome.superseded)
        assertTrue(outcome.pageFailed is UpstreamError.HttpStatus)
        // 翻页失败：当前页与已有结果原样保留，错误态不落进模型
        assertEquals(1, model.page)
        assertEquals((1..10).map { "a$it" }, model.items.map { it.id })
        assertNull(model.error)
        assertFalse(model.loading)
    }

    @Test
    fun sessionExpiredOnPagingRestartsFromFirstPageAndReportsNotice() {
        val model = SearchModel()
        val content = FakeContent()
        var pageOneCalls = 0
        content.onSearch = { _, _, page ->
            when (page) {
                1 -> {
                    pageOneCalls++
                    page((1..10).map { "a$it" }, page = 1, hasMore = true)
                }
                else -> throw UpstreamError.SearchSessionExpired()
            }
        }
        val pager = SearchPager(content, model)
        load(pager)

        val outcome = load(pager, page = 2)

        assertTrue(outcome.presented)
        assertTrue("页面据此提示已过期并重搜", outcome.expiredRestart)
        assertNull(outcome.pageFailed)
        assertNull("重搜成功不落错误态", model.error)
        assertEquals("首页 → 过期翻页 → 回第 1 页重搜", 2, pageOneCalls)
        assertEquals(
            listOf(
                Triple("测试书", ContentFilter.ALL, 1),
                Triple("测试书", ContentFilter.ALL, 2),
                Triple("测试书", ContentFilter.ALL, 1),
            ),
            content.searchCalls,
        )
        assertEquals(1, model.page)
        assertEquals((1..10).map { "a$it" }, model.items.map { it.id })
        assertFalse(model.loading)
    }

    @Test
    fun expiredRestartWhoseFirstPageFailsBecomesFirstPageErrorWithNotice() {
        val model = SearchModel()
        val content = FakeContent()
        var pageOneCalls = 0
        content.onSearch = { _, _, page ->
            when (page) {
                1 -> {
                    pageOneCalls++
                    if (pageOneCalls == 1) page((1..10).map { "a$it" }, page = 1, hasMore = true)
                    else throw UpstreamError.Network(IOException("offline"))
                }
                else -> throw UpstreamError.SearchSessionExpired()
            }
        }
        val pager = SearchPager(content, model)
        load(pager)

        val outcome = load(pager, page = 2)

        assertFalse(outcome.presented)
        assertTrue("过期提示仍要告诉页面", outcome.expiredRestart)
        assertNull("首页失败走模型错误态，不走翻页提示", outcome.pageFailed)
        assertTrue(model.error is UpstreamError.Network)
        assertFalse(model.loading)
        assertEquals(1, model.page)
    }

    // ---------- 首页失败 / 作废 / 取消 ----------

    @Test
    fun firstPageFailureWritesModelError() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ -> throw UpstreamError.Network(IOException("offline")) }
        val snapshots = mutableListOf<Pair<Boolean, Int>>()
        val pager = SearchPager(content, model)

        val outcome = load(pager) { snapshots += model.loading to model.items.size }

        assertEquals(listOf(true to 0), snapshots)
        assertFalse(outcome.presented)
        assertNull(outcome.pageFailed)
        assertFalse(outcome.expiredRestart)
        assertTrue(model.error is UpstreamError.Network)
        assertFalse(model.loading)
        assertEquals(listOf(Triple("测试书", ContentFilter.ALL, 1)), content.searchCalls)
    }

    @Test
    fun supersededKeywordLeavesLoadingAndModelToTheNewSearch() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ ->
            // 模拟等待期间用户/新搜索把关键词换掉了
            model.keyword = "新词"
            SearchResult(listOf(series("1", "旧结果")))
        }
        val pager = SearchPager(content, model)

        val outcome = load(pager, keyword = "旧词")

        assertTrue(outcome.superseded)
        assertFalse(outcome.presented)
        assertNull(outcome.pageFailed)
        // 不作废新搜索的加载态，也不把旧结果塞进窗口
        assertEquals("新词", model.keyword)
        assertTrue(model.loading)
        assertTrue(model.items.isEmpty())
    }

    @Test
    fun cancellationIsNeverSwallowed() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ -> throw CancellationException("页面已离开") }
        val pager = SearchPager(content, model)

        try {
            load(pager)
            fail("取消必须原样抛出，不能当成失败")
        } catch (cancelled: CancellationException) {
            assertEquals("页面已离开", cancelled.message)
        }
        assertNull(model.error)
    }

    @Test
    fun sessionsExpiredBeforeAnyPagingStillBecomesFirstPageError() {
        // 第 1 页就会话过期不是翻页场景：按首页失败处理，不弹过期重搜提示
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ -> throw UpstreamError.SearchSessionExpired() }
        val pager = SearchPager(content, model)

        val outcome = load(pager)

        assertFalse(outcome.presented)
        assertFalse(outcome.expiredRestart)
        assertTrue(model.error is UpstreamError.SearchSessionExpired)
        assertSame(UpstreamError.SearchSessionExpired::class.java, model.error!!.javaClass)
    }
}
