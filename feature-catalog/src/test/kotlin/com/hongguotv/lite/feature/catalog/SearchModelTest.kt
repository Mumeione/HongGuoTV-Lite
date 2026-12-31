package com.hongguotv.lite.feature.catalog

import com.hongguotv.core.model.SearchResult
import com.hongguotv.core.model.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索页的内存聚合状态（2026-12-31 换 App 搜索后）：
 * 条目按 App 搜索的游标页拉、拉过即缓存；完整剧名聚合季线后，展示序 = 季线（默认新→旧），
 * 翻页与正/倒序都在内存视图上滑窗/重排，窗口缺数据才补拉。
 * App 搜索只回答「还有没有下一页」，没有总页数/总条数：页数/总数只在聚合季线时存在。
 *
 * 这些是"用户按下一页/切排序会发生什么"的全部事实，纯 JVM 可断言。
 */
class SearchModelTest {

    private fun series(id: String, title: String, season: Int = 0) =
        Series(id = id, title = title, season = season)

    /** 「测试书第N季」家族（seasonKey 同基名），供锚点/季线用例使用。 */
    private fun seasonSeries(n: Int) = series("$n", "测试书第${n}季", season = n)

    private fun page(
        items: List<Series>,
        page: Int = 1,
        hasMore: Boolean = false,
    ) = SearchResult(items, page = page, hasMore = hasMore)

    // ---------- 非聚合（App 搜索原序） ----------

    @Test
    fun `page one shows ten items without an upstream total`() {
        val model = SearchModel()
        model.keyword = "随便"
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.present(1, ascending = false)
        assertEquals(10, model.items.size)
        assertEquals(1, model.page)
        assertTrue(model.hasSearched)
        assertFalse(model.aggregated)
        // App 搜索不返回总量：页数/总数只在聚合季线时存在
        assertNull(model.knownTotal)
        assertNull(model.pageCount)
        assertTrue("服务端还有下一页", model.hasNext)
    }

    @Test
    fun `turning to a fetched window reads memory without refetching`() {
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.absorb(page((11..20).map { series("$it", "剧$it") }, page = 2, hasMore = true))
        assertTrue(model.hasWindow(2))
        // 服务端还有第 3 页：下一页仍可拉
        assertEquals(3, model.nextServerPage())
        model.present(2, ascending = false)
        assertEquals((11..20).map { "$it" }, model.items.map { it.id })
    }

    /** 翻页预热只读内存：下一页没补拉过就返回空，绝不为此额外打上游。 */
    @Test
    fun `page items are available for prefetch only when already in memory`() {
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.present(1, ascending = false)
        assertTrue(model.pageItems(2, ascending = false).isEmpty())

        model.absorb(page((11..20).map { series("$it", "剧$it") }, page = 2, hasMore = true))
        assertEquals((11..20).map { "$it" }, model.pageItems(2, ascending = false).map { it.id })
        // 预热不切换当前窗口：用户还停在第 1 页
        assertEquals((1..10).map { "$it" }, model.items.map { it.id })
    }

    @Test
    fun `overlapping items from later pages are dropped against earlier data`() {
        // App 搜索实测第 2 页与第 1 页重复 1 条
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.absorb(page(listOf(series("10", "剧10"), series("11", "剧11")), page = 2, hasMore = false))
        model.present(2, ascending = false)
        // 第 1 页 10 条 + 第 2 页去重后 1 条，窗口第 2 页只多出 "11"
        assertEquals(listOf("11"), model.items.map { it.id })
    }

    @Test
    fun `re-absorbing the same page is stable`() {
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.absorb(page(listOf(series("11", "剧11")), page = 2, hasMore = false))
        model.absorb(page(listOf(series("11", "剧11")), page = 2, hasMore = false))
        assertTrue(model.hasWindow(2))
        model.present(2, ascending = false)
        assertEquals(listOf("11"), model.items.map { it.id })
    }

    @Test
    fun `a new search resets paging and cache`() {
        val model = SearchModel()
        model.absorb(page(listOf(series("1", "甲")), page = 1, hasMore = true))
        model.clearResult()
        assertEquals(1, model.page)
        assertNull(model.pageCount)
        assertTrue(model.items.isEmpty())
        assertFalse(model.hasSearched)
        assertFalse(model.hasNext)
    }

    // ---------- 锚点与聚合 ----------

    @Test
    fun `anchor matches only the full base name`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(3), seasonSeries(1), series("9", "别的剧"))))
        assertEquals("3", model.anchor()?.id)

        // 带季号的词不是完整基名：旧仓库口径，直接回搜索结果
        model.keyword = "测试书第三季"
        assertNull(model.anchor())
        model.keyword = "不相关的词"
        assertNull(model.anchor())
    }

    /** 同 IP 的无季号条目也会命中系列键：锚点必须优先取带季号的那张（它才在季线上）。 */
    @Test
    fun `anchor prefers the card that carries a season tag`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(series("9", "测试书"), seasonSeries(2))))
        assertEquals("2", model.anchor()?.id)
    }

    @Test
    fun `aggregated view shows only the season line`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(3), series("9", "别的剧"), seasonSeries(1)), hasMore = true))
        // 季线（旧→新）来自端口；存进模型后是新→旧。聚合态**只显示季线**：
        // 完整剧名的目的就是只看这部剧，第 1 页里的杂项（"别的剧"）不混进来
        model.setSeasonLine(listOf(seasonSeries(1), seasonSeries(3)))
        model.present(1, ascending = false)
        assertEquals(listOf("3", "1"), model.items.map { it.id })
        // 聚合后不再拉服务端的杂项页
        assertNull(model.nextServerPage())
        assertFalse(model.serverHasNext)
        assertEquals(2, model.knownTotal)
        assertEquals(1, model.pageCount)
        // 已缓存的第一页杂项也不会在排序切换后漏回来
        model.reorder(ascending = true)
        assertEquals(listOf("1", "3"), model.items.map { it.id })
        model.reorder(ascending = false)
        assertEquals(listOf("3", "1"), model.items.map { it.id })
    }

    /**
     * 完整剧名聚合的提交契约：第 1 页只吸收、不提交窗口；
     * 季线到手后由页面 `present` 一次成屏，用户不会看到"十张结果被整批换掉"。
     */
    @Test
    fun `a matched full title keeps the first page off screen until the season line arrives`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(3), series("9", "别的剧"))))
        assertTrue(model.hasSearched)
        assertTrue("命中锚点", model.anchor() != null)
        assertTrue("搜索结果不能先上屏", model.items.isEmpty())

        model.setSeasonLine(listOf(seasonSeries(1), seasonSeries(3)))
        model.present(1, ascending = false)
        assertEquals(listOf("3", "1"), model.items.map { it.id })
    }

    @Test
    fun `ascending puts oldest season first`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(3), seasonSeries(1))))
        model.setSeasonLine(listOf(seasonSeries(1), seasonSeries(3)))
        model.present(1, ascending = true)
        assertEquals(listOf("1", "3"), model.items.map { it.id })
    }

    @Test
    fun `season line spanning pages shows newest ten first then older ones`() {
        val model = SearchModel()
        model.keyword = "测试书"
        // 15 季：第 1 页 = 第 15–6 季，第 2 页 = 第 5–1 季
        val line = (1..15).map { seasonSeries(it) }
        model.absorb(page(listOf(line.last()), hasMore = false))
        model.setSeasonLine(line)
        model.present(1, ascending = false)
        assertEquals((15 downTo 6).map { "$it" }, model.items.map { it.id })
        assertEquals(2, model.pageCount)
        assertEquals(15, model.knownTotal)
        // 末页允许不满一页：窗口 2 = 季线第 11–15 项 = 第 5–1 季
        assertTrue(model.hasWindow(2))
        assertTrue(model.hasNext)
        model.present(2, ascending = false)
        assertEquals((5 downTo 1).map { "$it" }, model.items.map { it.id })
        assertFalse(model.hasNext)
    }

    @Test
    fun `aggregated model ignores rest pages absorbed afterwards`() {
        // 聚合后窗口缺口只可能来自"季线不足一页"：杂项页即使被吸收也不进视图
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(1)), hasMore = true))
        model.setSeasonLine(listOf(seasonSeries(1), seasonSeries(2)))
        model.absorb(page(listOf(series("9", "别的剧")), page = 2, hasMore = true))
        model.present(1, ascending = false)
        assertEquals(listOf("2", "1"), model.items.map { it.id })
    }

    @Test
    fun `season line request failing falls back to plain search results`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(1), series("9", "别的剧"))))
        // 季线请求失败 = 不调 setSeasonLine：视图就是搜索结果原序
        model.present(1, ascending = false)
        assertFalse(model.aggregated)
        assertEquals(listOf("1", "9"), model.items.map { it.id })
    }

    @Test
    fun `single season line does not aggregate`() {
        // 页面侧判 line.seasons.size < 2 才聚合；模型只负责存，回归由页面保证
        val model = SearchModel()
        model.setSeasonLine(listOf(seasonSeries(1)))
        assertTrue(model.aggregated)
        model.clearResult()
        assertFalse(model.aggregated)
    }

    // ---------- 补拉与分页 ----------

    @Test
    fun `window beyond cache needs fetching while the server has pages`() {
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        assertFalse(model.hasWindow(2))
        assertEquals(2, model.nextServerPage())
        model.absorb(page((11..20).map { series("$it", "剧$it") }, page = 2, hasMore = true))
        assertTrue(model.hasWindow(2))
        assertEquals(3, model.nextServerPage())
    }

    @Test
    fun `page count and total only exist when aggregated`() {
        val model = SearchModel()
        model.keyword = "测试书"
        model.absorb(page(listOf(seasonSeries(1), seasonSeries(2), series("9", "别的剧"))))
        assertNull(model.knownTotal)
        assertNull(model.pageCount)

        model.setSeasonLine(listOf(seasonSeries(1), seasonSeries(2)))
        assertEquals(2, model.knownTotal)
        assertEquals(1, model.pageCount)
    }

    @Test
    fun `hasNext survives a missing total via server hasMore`() {
        val model = SearchModel()
        model.absorb(page(listOf(series("1", "甲")), page = 1, hasMore = true))
        assertTrue(model.hasNext)
        // 服务端到头、已知数据不足一页：没有下一页
        model.absorb(page(emptyList(), page = 2, hasMore = false))
        model.present(1, ascending = false)
        assertFalse(model.hasNext)
    }

    @Test
    fun `hasNext also counts items already in memory beyond the current window`() {
        val model = SearchModel()
        model.absorb(page((1..10).map { series("$it", "剧$it") }, page = 1, hasMore = true))
        model.absorb(page((11..20).map { series("$it", "剧$it") }, page = 2, hasMore = false))
        model.present(1, ascending = false)
        // 服务端已到头，但第 2 页数据已在内存里
        assertTrue(model.hasNext)
        model.present(2, ascending = false)
        assertFalse(model.hasNext)
    }
}
