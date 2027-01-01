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
 * 搜索/翻页流程（SearchPager）：同步落加载态、请求顺序、聚合、失败归类、过期重搜与取消语义。
 *
 * 假端口记录每一次 search / seasons 调用；模型就是真实的 [SearchModel]，
 * 断言看「发了哪些请求、窗口停在哪一页、页面收到的结果类型与事件顺序是什么」。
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
        onWaitingSeasonLine: () -> Unit = {},
        onExpired: () -> Unit = {},
    ): SearchOutcome {
        pager.begin(keyword, page)
        return runBlocking { pager.load(keyword, filter, page, ascending, onWaitingSeasonLine, onExpired) }
    }

    // ---------- 第 1 页 ----------

    @Test
    fun beginSynchronouslyEntersLoadingBeforeAnyRequest() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> page((1..3).map { it.toString() }, page = page) }
        val pager = SearchPager(content, model)

        pager.begin(" 测试书 ", 1)

        // begin 是同步的：旧结果清掉、关键词写入、立刻处于加载态，不依赖协程调度
        assertTrue(model.loading)
        assertTrue(model.items.isEmpty())
        assertFalse(model.hasSearched)
        assertEquals(" 测试书 ", model.keyword)
        assertTrue(content.searchCalls.isEmpty())

        val waiting = mutableListOf<Unit>()
        val outcome = runBlocking {
            pager.load(" 测试书 ", ContentFilter.ALL, 1, ascending = false, onWaitingSeasonLine = { waiting += Unit })
        }

        assertSame(SearchOutcome.Presented, outcome)
        assertTrue("没有命中完整剧名锚点，不进入等待季线", waiting.isEmpty())
        assertEquals(listOf(Triple(" 测试书 ", ContentFilter.ALL, 1)), content.searchCalls)
        assertEquals(1, model.page)
        assertEquals(listOf("1", "2", "3"), model.items.map { it.id })
        assertFalse(model.loading)
        assertNull(model.error)
    }

    @Test
    fun fullTitleHitAggregatesSeasonLineAndReportsWaitingForIt() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> SearchResult(listOf(series("1", "测试书", season = 1)), page = page) }
        content.onSeasons = { _, _ ->
            SeasonLine(listOf(series("1", "测试书", season = 1), series("2", "测试书第二季", season = 2)))
        }
        val waiting = mutableListOf<Triple<Boolean, Int, Boolean>>()
        val pager = SearchPager(content, model)

        val outcome = load(pager, onWaitingSeasonLine = { waiting += Triple(model.loading, model.items.size, model.anchor() != null) })

        // 等待季线时：结果已吸收、锚点命中、仍在加载态且窗口为空（页面据此显示「正在整理季线…」）
        assertEquals(listOf(Triple(true, 0, true)), waiting)
        assertSame(SearchOutcome.Presented, outcome)
        // 只问了第 1 页搜索 + 一次季线；没有多余的详情请求
        assertEquals(listOf(Triple("测试书", ContentFilter.ALL, 1)), content.searchCalls)
        assertEquals(listOf("1"), content.seasonsCalls)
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

        assertSame(SearchOutcome.Presented, outcome)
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

        assertSame(SearchOutcome.Presented, outcome)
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

        assertSame(SearchOutcome.Presented, outcome)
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

        assertSame(SearchOutcome.Presented, outcome)
        assertEquals("只发过首页那一次请求", listOf(Triple("测试书", ContentFilter.ALL, 1)), content.searchCalls)
        assertEquals(2, model.page)
        assertEquals((11..20).map { "p$it" }, model.items.map { it.id })
        assertFalse(model.loading)
    }

    @Test
    fun beginOnLaterPageKeepsTheCurrentWindowUntilResultsArrive() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, page -> page((1..10).map { "a$it" }, page = page, hasMore = true) }
        val pager = SearchPager(content, model)
        load(pager)

        pager.begin("测试书", 2)

        // 翻页在请求前保留当前页与已有结果，只标加载中
        assertTrue(model.loading)
        assertEquals(1, model.page)
        assertEquals((1..10).map { "a$it" }, model.items.map { it.id })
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

        assertSame(SearchOutcome.Presented, outcome)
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

        assertTrue(outcome is SearchOutcome.PageFailed)
        assertTrue((outcome as SearchOutcome.PageFailed).error is UpstreamError.HttpStatus)
        // 翻页失败：当前页与已有结果原样保留，错误态不落进模型
        assertEquals(1, model.page)
        assertEquals((1..10).map { "a$it" }, model.items.map { it.id })
        assertNull(model.error)
        assertFalse(model.loading)
    }

    // ---------- 会话过期 ----------

    @Test
    fun sessionExpiredOnPagingNotifiesBeforeRestartingFromFirstPage() {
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
        val notices = mutableListOf<String>()

        val outcome = load(pager, page = 2, onExpired = { notices += "expired" })

        assertSame(SearchOutcome.Presented, outcome)
        assertEquals("过期当场通知页面（提示文案由页面说）", listOf("expired"), notices)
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
    fun expiredRestartWhoseFirstPageFailsBecomesFirstPageErrorAfterNotice() {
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
        val notices = mutableListOf<String>()

        val outcome = load(pager, page = 2, onExpired = { notices += "expired" })

        assertSame(SearchOutcome.FirstPageFailed, outcome)
        assertEquals("即使重搜失败，过期提示也已经发生过", listOf("expired"), notices)
        assertTrue(model.error is UpstreamError.Network)
        assertFalse(model.loading)
        assertEquals(1, model.page)
    }

    @Test
    fun expiredRetrySupersededByNewKeywordKeepsTheExpiryNotice() {
        val model = SearchModel()
        val content = FakeContent()
        var pageOneCalls = 0
        content.onSearch = { _, _, page ->
            when (page) {
                1 -> {
                    pageOneCalls++
                    if (pageOneCalls == 1) {
                        page((1..10).map { "a$it" }, page = 1, hasMore = true)
                    } else {
                        // 过期重搜的首页请求还没回来，用户已经发起了新搜索
                        model.keyword = "新词"
                        SearchResult(emptyList())
                    }
                }
                else -> throw UpstreamError.SearchSessionExpired()
            }
        }
        val pager = SearchPager(content, model)
        load(pager)
        val notices = mutableListOf<String>()

        val outcome = load(pager, page = 2, onExpired = { notices += "expired" })

        assertSame(SearchOutcome.Superseded, outcome)
        assertEquals("搜索词被替换也保留已经发生的过期提示（与旧实现一致）", listOf("expired"), notices)
        assertEquals("新词", model.keyword)
    }

    // ---------- 首页失败 / 作废 / 取消 ----------

    @Test
    fun firstPageFailureWritesModelError() {
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ -> throw UpstreamError.Network(IOException("offline")) }
        val pager = SearchPager(content, model)

        val outcome = load(pager)

        assertSame(SearchOutcome.FirstPageFailed, outcome)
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

        assertSame(SearchOutcome.Superseded, outcome)
        // 不作废新搜索的加载态，也不把旧结果塞进窗口
        assertEquals("新词", model.keyword)
        assertTrue(model.loading)
        assertTrue(model.items.isEmpty())
    }

    @Test
    fun cancellationOnFirstPageIsNeverSwallowed() {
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
    fun sessionsExpiredOnFirstPageBecomesFirstPageErrorWithoutExpiryNotice() {
        // 第 1 页就会话过期不是翻页场景：按首页失败处理，不触发过期提示
        val model = SearchModel()
        val content = FakeContent()
        content.onSearch = { _, _, _ -> throw UpstreamError.SearchSessionExpired() }
        val pager = SearchPager(content, model)
        val notices = mutableListOf<String>()

        val outcome = load(pager, onExpired = { notices += "expired" })

        assertSame(SearchOutcome.FirstPageFailed, outcome)
        assertTrue(model.error is UpstreamError.SearchSessionExpired)
        assertTrue(notices.isEmpty())
    }
}
