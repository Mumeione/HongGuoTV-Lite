package com.hongguotv.core.usecase

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Detail
import com.hongguotv.core.model.FavoriteEntry
import com.hongguotv.core.model.FavoriteStatus
import com.hongguotv.core.model.SearchResult
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.StreamInfo
import com.hongguotv.core.model.Suggestion
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.FavoritesPort
import com.hongguotv.core.port.UpstreamError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CancellationException

/**
 * 单部「检查更新」的规则：恒问一次季线（不探详情）、两季以上才落季线、锚点写回当前季、
 * 记进检查时间的集数来源由入口决定、失败/取消各走各的路。
 */
class SingleFavoriteCheckTest {

    private val at = 9_999L

    private fun series(
        id: String = "1",
        title: String = "测试书",
        season: Int = 1,
        cover: String = "old",
        episodeCount: Int = 90,
        albumId: String = "album-1",
    ) = Series(id = id, title = title, season = season, cover = cover, episodeCount = episodeCount, albumId = albumId)

    private fun entry(series: Series) = FavoriteEntry(
        series = series,
        addedAt = 1L,
        status = FavoriteStatus.UP_TO_DATE,
        seriesKey = "测试书",
    )

    private class FakeContent(private val answer: () -> SeasonLine) : ContentPort {
        val calls = mutableListOf<String>()

        override suspend fun search(keyword: String, filter: ContentFilter, page: Int): SearchResult =
            error("检查更新不搜索")

        override suspend fun suggest(keyword: String): List<Suggestion> = error("检查更新不联想")

        override suspend fun detail(seriesId: String): Detail = error("单部检查不探详情")

        override suspend fun seasons(seriesId: String, anchor: Series?): SeasonLine {
            calls += "seasons:$seriesId"
            return answer()
        }

        override suspend fun stream(vid: String, maxHeight: Int): StreamInfo = error("检查更新不取流")
    }

    private class FakeFavorites(initial: FavoriteEntry?) : FavoritesPort {
        var stored: FavoriteEntry? = initial
        val remembered = mutableListOf<Pair<String, SeasonLine>>()
        val acknowledged = mutableListOf<Triple<String, Int, Long>>()
        val currentSeasons = mutableListOf<Pair<String, Series>>()

        override fun all(): List<FavoriteEntry> = listOfNotNull(stored)

        override fun isFavorite(seriesKey: String): Boolean = stored?.seriesKey == seriesKey

        override fun entry(seriesKey: String): FavoriteEntry? = stored?.takeIf { it.seriesKey == seriesKey }

        override suspend fun toggle(series: Series): Boolean = false

        override suspend fun setCurrentSeason(seriesKey: String, series: Series) {
            currentSeasons += seriesKey to series
            stored = stored?.takeIf { it.seriesKey == seriesKey }?.copy(series = series.copy(title = seriesKey))
        }

        override fun seasonLine(seriesKey: String): SeasonLine? = null

        override fun rememberSeasonLine(seriesKey: String, line: SeasonLine) {
            remembered += seriesKey to line
        }

        override fun acknowledge(seriesId: String, totalEpisodes: Int, at: Long) {
            acknowledged += Triple(seriesId, totalEpisodes, at)
        }

        override fun lastCheckRoundAt(): Long = 0L

        override fun markCheckRound(at: Long) = Unit
    }

    private fun run(
        content: FakeContent,
        favorites: FakeFavorites,
        series: Series = series(),
        knownEpisodes: Int? = null,
        updateCurrentSeason: Boolean = true,
    ): SingleCheckOutcome = runBlocking {
        SingleFavoriteCheck.run(
            content = content,
            favorites = favorites,
            seriesKey = "测试书",
            series = series,
            knownEpisodes = knownEpisodes,
            updateCurrentSeason = updateCurrentSeason,
            clock = { at },
        )
    }

    @Test
    fun multiSeasonLineIsStoredAndItsAnchorBecomesTheCurrentSeason() {
        val anchor = series()
        val fresh = anchor.copy(cover = "new", episodeCount = 100, badge = "全 100 集")
        val second = Series(id = "2", title = "测试书第二季", season = 2, episodeCount = 104)
        val line = SeasonLine(listOf(fresh, second))
        val content = FakeContent { line }
        val favorites = FakeFavorites(entry(anchor))

        val done = run(content, favorites) as SingleCheckOutcome.Done

        // 单部检查只问季线一次，不先探详情
        assertEquals(listOf("seasons:1"), content.calls)
        assertEquals("测试书" to line, favorites.remembered.single())
        assertEquals("1", favorites.currentSeasons.single().second.id)
        // 刷新后的锚点带回季线里的新元数据
        assertEquals("new", done.series.cover)
        assertEquals(100, done.episodes)
        assertEquals(listOf(Triple("1", 100, at)), favorites.acknowledged)
        assertEquals(done.series, done.entry?.series)
    }

    @Test
    fun detailPageEpisodesWinOverTheSeasonLineCell() {
        val anchor = series()
        val line = SeasonLine(listOf(anchor.copy(episodeCount = 100), Series(id = "2", title = "测试书第二季", season = 2)))
        val content = FakeContent { line }
        val favorites = FakeFavorites(entry(anchor))

        val done = run(content, favorites, knownEpisodes = 104, updateCurrentSeason = false) as SingleCheckOutcome.Done

        // 剧集详情页手里已有详情集数：记进检查时间的是它，不是季线里那一格；
        // 且剧集详情页不把锚点写回收藏行的当前季（旧行为只落季线）
        assertEquals(104, done.episodes)
        assertEquals(listOf(Triple("1", 104, at)), favorites.acknowledged)
        assertTrue(favorites.currentSeasons.isEmpty())
    }

    @Test
    fun singleSeasonLineIsNotStoredButItsAnchorCellStillCountsAsEpisodes() {
        val anchor = series()
        val line = SeasonLine(listOf(anchor.copy(episodeCount = 100)))
        val content = FakeContent { line }
        val favorites = FakeFavorites(entry(anchor))

        val done = run(content, favorites) as SingleCheckOutcome.Done

        // 少于两季没有「线」可言：不落季线、不动当前季
        assertTrue(favorites.remembered.isEmpty())
        assertTrue(favorites.currentSeasons.isEmpty())
        // 选季页没有集数清单：季线里带了锚点那一格就记它的集数
        assertEquals(100, done.episodes)
        assertEquals(listOf(Triple("1", 100, at)), favorites.acknowledged)
        assertEquals(anchor, done.series)
    }

    @Test
    fun missingAnchorWithoutKnownEpisodesAcknowledgesZero() {
        val anchor = series()
        val line = SeasonLine(
            listOf(
                Series(id = "2", title = "测试书第二季", season = 2, episodeCount = 80),
                Series(id = "3", title = "测试书第三季", season = 3, episodeCount = 90),
            ),
        )
        val content = FakeContent { line }
        val favorites = FakeFavorites(entry(anchor))

        val done = run(content, favorites, knownEpisodes = null) as SingleCheckOutcome.Done

        // 本尊不在线里又没给已知集数：只刷新检查时间，不拿别的季的数字顶
        assertEquals(0, done.episodes)
        assertEquals(listOf(Triple("1", 0, at)), favorites.acknowledged)
    }

    @Test
    fun aLineWithoutTheAnchorStillStoresTheLineAndKeepsTheAnchor() {
        val anchor = series()
        val line = SeasonLine(
            listOf(
                Series(id = "2", title = "测试书第二季", season = 2, episodeCount = 80),
                Series(id = "3", title = "测试书第三季", season = 3, episodeCount = 90),
            ),
        )
        val content = FakeContent { line }
        val favorites = FakeFavorites(entry(anchor))

        val done = run(content, favorites, knownEpisodes = 90) as SingleCheckOutcome.Done

        assertEquals("测试书" to line, favorites.remembered.single())
        assertTrue(favorites.currentSeasons.isEmpty())
        // 锚点不在线里：acknowledge 仍记在收藏的这一季上，集数取入口给的那份
        assertEquals(listOf(Triple("1", 90, at)), favorites.acknowledged)
        assertEquals(anchor, done.series)
        assertEquals(anchor, done.entry?.series)
    }

    @Test
    fun missingFavoriteEntryFallsBackToTheGivenSeries() {
        val anchor = series()
        val content = FakeContent { SeasonLine(listOf(anchor.copy(episodeCount = 100), Series(id = "2", title = "测试书第二季", season = 2))) }
        val favorites = FakeFavorites(null)

        val done = run(content, favorites, knownEpisodes = 90) as SingleCheckOutcome.Done

        assertNull(done.entry)
        assertEquals(anchor, done.series)
        assertEquals(listOf(Triple("1", 90, at)), favorites.acknowledged)
    }

    @Test
    fun episodePageModeLeavesTheFavoriteRowAloneAndAcknowledgesTheCheckedSeason() {
        // 收藏行当前季（id=9）与正在看的这一季（id=1）不是同一季：检查只记在正在看的这一季上
        val otherSeason = Series(id = "9", title = "测试书", season = 9, cover = "old-cover", episodeCount = 88)
        val checked = series(id = "1", cover = "detail-cover", episodeCount = 90)
        val line = SeasonLine(
            listOf(
                checked.copy(cover = "line-cover", episodeCount = 100),
                Series(id = "2", title = "测试书第二季", season = 2, episodeCount = 104),
            ),
        )
        val favorites = FakeFavorites(entry(otherSeason))
        val content = FakeContent { line }

        val done = run(content, favorites, series = checked, knownEpisodes = 104, updateCurrentSeason = false) as SingleCheckOutcome.Done

        assertEquals("两季以上仍要落季线", "测试书" to line, favorites.remembered.single())
        assertTrue("剧集详情页不改写收藏行的当前季", favorites.currentSeasons.isEmpty())
        assertEquals("收藏行保持原样", otherSeason, done.entry?.series)
        assertEquals("确认记在正在检查的那一季上", listOf(Triple("1", 104, at)), favorites.acknowledged)
        assertEquals(104, done.episodes)
    }

    @Test
    fun seasonPageModeAcknowledgesTheLineCellOfTheCheckedSeason() {
        val checked = series(id = "1", episodeCount = 90)
        val line = SeasonLine(listOf(checked.copy(episodeCount = 100), Series(id = "2", title = "测试书第二季", season = 2)))
        val favorites = FakeFavorites(entry(checked))
        val content = FakeContent { line }

        val done = run(content, favorites, knownEpisodes = null, updateCurrentSeason = true) as SingleCheckOutcome.Done

        assertEquals("选季页把锚点写回当前季", "1", favorites.currentSeasons.single().second.id)
        assertEquals(100, done.episodes)
        assertEquals(listOf(Triple("1", 100, at)), favorites.acknowledged)
    }

    @Test
    fun upstreamFailureBecomesFailedWithoutAnyWriteBack() {
        val favorites = FakeFavorites(entry(series()))
        val content = FakeContent { throw UpstreamError.EmptyBody() }

        assertSame(SingleCheckOutcome.Failed, run(content, favorites))

        assertTrue(favorites.remembered.isEmpty())
        assertTrue(favorites.currentSeasons.isEmpty())
        assertTrue(favorites.acknowledged.isEmpty())
    }

    @Test
    fun nonUpstreamFailureIsContainedAsFailed() {
        // 端口契约只承诺 UpstreamError，但解析层的 require 会抛别的异常；一次检查失败不该炸页面
        val favorites = FakeFavorites(entry(series()))
        val content = FakeContent { throw IllegalStateException("脏季线") }

        assertSame(SingleCheckOutcome.Failed, run(content, favorites))
        assertTrue(favorites.acknowledged.isEmpty())
    }

    @Test
    fun cancellationIsNeverSwallowed() {
        val favorites = FakeFavorites(entry(series()))
        val content = FakeContent { throw CancellationException("页面已离开") }

        try {
            run(content, favorites)
            fail("取消必须原样抛出，不能当成检查失败")
        } catch (cancelled: CancellationException) {
            assertEquals("页面已离开", cancelled.message)
        }
        assertTrue(favorites.acknowledged.isEmpty())
    }
}
