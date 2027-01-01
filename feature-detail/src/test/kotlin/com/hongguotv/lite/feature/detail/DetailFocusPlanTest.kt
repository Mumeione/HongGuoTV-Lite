package com.hongguotv.lite.feature.detail

import com.hongguotv.lite.uikit.focus.FocusDirection
import com.hongguotv.lite.uikit.focus.FocusKey
import com.hongguotv.lite.uikit.focus.FocusSection
import com.hongguotv.lite.uikit.focus.FocusSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情两页共用的焦点计划：段顺序、方向键出口、落焦阶梯与绑定 key 清单。
 *
 * 用纯数据断言，不需要 View——两页只管把「哪些键在屏上」填进 [DetailFocusState]。
 */
class DetailFocusPlanTest {

    private fun cells(count: Int, prefix: String = "ep:"): List<FocusKey> =
        (1..count).map { FocusKey("$prefix$it") }

    private fun stripKey(id: String) = FocusSections.slots(listOf(FocusKey(id)))

    private fun DetailFocusPlan.presentSections(): List<FocusSection> = sections.filterNotNull()

    // ---------- 剧集详情页（无排序键 / 无附加键） ----------

    private val episodeKeys = DetailFocusKeys(
        check = FocusKey("detail:check"),
        retry = FocusKey("detail:retry"),
        play = FocusKey("detail:play"),
        pick = FocusKey("detail:pick"),
        favorite = FocusKey("detail:favorite"),
    )

    private val episodeCheck = episodeKeys.check
    private val episodeRetry = episodeKeys.retry
    private val episodePlay = episodeKeys.play
    private val episodePick = episodeKeys.pick
    private val episodeFavorite = episodeKeys.favorite

    @Test
    fun episodeReadyWithCheckAndRetryKeepsSectionsAndExits() {
        val grid = cells(20)
        val plan = DetailFocusPlanBuilder.build(
            episodeKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = true,
                retryVisible = true,
                gridKeys = grid,
                gridColumns = 20,
            ),
        )

        // 段顺序：检查 → 重试 → 动作列 → 分集格
        val sections = plan.presentSections()
        assertEquals(4, sections.size)
        assertEquals(listOf(episodeCheck), sections[0].slots)
        assertEquals(listOf(episodeRetry), sections[1].slots)
        assertEquals(listOf(episodePlay, episodePick, episodeFavorite), sections[2].slots)
        assertEquals(grid, sections[3].slots)
        assertEquals(20, sections[3].columns)
        assertTrue(sections[3].flanked)

        // 进页落主操作；侧栏按右直接进主操作
        assertEquals(listOf(episodePlay), plan.ladder)
        assertEquals(episodePlay, plan.sideEntry)

        val exits = plan.visualExits
        assertEquals("检查键按下回主操作", episodePlay, exits.target(episodeCheck, FocusDirection.DOWN))
        assertEquals("检查键按右也回主操作", episodePlay, exits.target(episodeCheck, FocusDirection.RIGHT))
        assertEquals("检查键按上夹住自己", episodeCheck, exits.target(episodeCheck, FocusDirection.UP))
        assertEquals("检查键按左夹住自己", episodeCheck, exits.target(episodeCheck, FocusDirection.LEFT))
        assertEquals("主操作按上回检查键", episodeCheck, exits.target(episodePlay, FocusDirection.UP))
        assertEquals("主操作按左回检查键", episodeCheck, exits.target(episodePlay, FocusDirection.LEFT))
        assertEquals("选集按左夹住自己", episodePick, exits.target(episodePick, FocusDirection.LEFT))
        assertEquals("收藏按左夹住自己", episodeFavorite, exits.target(episodeFavorite, FocusDirection.LEFT))
        // 没有长条：行首 / 行尾夹住自己，不撞侧栏或动作列
        assertEquals(grid.first(), exits.target(grid.first(), FocusDirection.LEFT))
        assertEquals(grid[19], exits.target(grid[19], FocusDirection.RIGHT))
        assertNull("行内交给几何", exits.target(grid[1], FocusDirection.LEFT))

        // 绑定清单含全部段内 key（不含不存在的排序键）
        assertEquals(
            listOf(episodeCheck, episodeRetry, episodePlay, episodePick, episodeFavorite) + grid,
            plan.keys,
        )
    }

    @Test
    fun episodeLoadingWithoutDetailHasNoActionsOrLadder() {
        val plan = DetailFocusPlanBuilder.build(
            episodeKeys,
            DetailFocusState(
                loaded = false,
                checkVisible = false,
                retryVisible = true,
                gridKeys = emptyList(),
                gridColumns = 20,
            ),
        )

        // 只有重试键成段；动作列与分集格被丢弃
        val sections = plan.presentSections()
        assertEquals(1, sections.size)
        assertEquals(listOf(episodeRetry), sections.first().slots)
        assertNull(plan.sections[2])
        assertNull(plan.sections[3])
        assertTrue(plan.ladder.isEmpty())
        assertNull(plan.sideEntry)
        assertNull("没有内容可落的方向键", plan.visualExits.target(episodePlay, FocusDirection.UP))
        assertEquals(listOf(episodeRetry), plan.keys)
    }

    @Test
    fun episodeWithoutCheckClampsThePrimaryActionAndStaysOffTheHeader() {
        val grid = cells(20)
        val plan = DetailFocusPlanBuilder.build(
            episodeKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = false,
                retryVisible = false,
                gridKeys = grid,
                gridColumns = 20,
            ),
        )

        val exits = plan.visualExits
        assertEquals("没有检查键：主操作按左夹住自己", episodePlay, exits.target(episodePlay, FocusDirection.LEFT))
        assertNull("主操作按上不声明出口，交给焦点图跨段", exits.target(episodePlay, FocusDirection.UP))
        assertTrue(plan.presentSections().none { section -> episodeCheck in section.slots })
        assertEquals(listOf(episodePlay, episodePick, episodeFavorite) + grid, plan.keys)
    }

    @Test
    fun episodeStripsTakeRowEdgesAndJoinTheBindingList() {
        val grid = cells(14)
        val left = stripKey("detail:prev")
        val right = stripKey("detail:next")
        val plan = DetailFocusPlanBuilder.build(
            episodeKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = false,
                retryVisible = false,
                gridKeys = grid,
                gridColumns = 20,
                leftFlank = left,
                rightFlank = right,
            ),
        )

        // 有长条的一侧不再夹住自己，交给焦点图的侧翼段
        assertNull(plan.visualExits.target(grid.first(), FocusDirection.LEFT))
        assertNull(plan.visualExits.target(grid[13], FocusDirection.RIGHT))
        // 长条的 key 也在绑定清单里（只声明段、不给 View = 永远选不中）
        assertTrue(FocusKey("detail:prev") in plan.keys)
        assertTrue(FocusKey("detail:next") in plan.keys)
        assertEquals(left, plan.leftFlank)
        assertEquals(right, plan.rightFlank)
    }

    // ---------- 选季页（有排序键 / 有降级附加键） ----------

    private val seasonKeys = DetailFocusKeys(
        check = FocusKey("series:check"),
        retry = FocusKey("series:retry"),
        play = FocusKey("series:play"),
        pick = FocusKey("series:pick"),
        favorite = FocusKey("series:favorite"),
        sort = FocusKey("series:sort"),
        detailOnly = FocusKey("series:detail"),
    )

    private val seasonCheck = seasonKeys.check
    private val seasonRetry = seasonKeys.retry
    private val seasonPlay = seasonKeys.play
    private val seasonPick = seasonKeys.pick
    private val seasonFavorite = seasonKeys.favorite
    private val seasonSort = seasonKeys.sort!!
    private val seasonDetailOnly = seasonKeys.detailOnly!!

    @Test
    fun seasonReadyWithSortAndCardsWiresSortAndCardExits() {
        val cards = cells(7, prefix = "season:")
        val left = stripKey("series:prev")
        val right = stripKey("series:next")
        val plan = DetailFocusPlanBuilder.build(
            seasonKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = true,
                retryVisible = false,
                detailOnlyVisible = false,
                sortVisible = true,
                gridKeys = cards,
                gridColumns = 7,
                leftFlank = left,
                rightFlank = right,
            ),
        )

        // 段顺序：检查 → 动作列 → 排序 → 季卡
        val sections = plan.presentSections()
        assertEquals(4, sections.size)
        assertEquals(listOf(seasonCheck), sections[0].slots)
        assertEquals(listOf(seasonPlay, seasonPick, seasonFavorite), sections[1].slots)
        assertEquals(listOf(seasonSort), sections[2].slots)
        assertEquals(cards, sections[3].slots)
        assertEquals(7, sections[3].columns)
        assertTrue(sections[3].flanked)

        assertEquals(listOf(seasonPlay), plan.ladder)
        assertEquals(seasonPlay, plan.sideEntry)

        val exits = plan.visualExits
        assertEquals("排序按上回检查键", seasonCheck, exits.target(seasonSort, FocusDirection.UP))
        assertEquals("排序按左夹住自己", seasonSort, exits.target(seasonSort, FocusDirection.LEFT))
        assertEquals("排序按右夹住自己", seasonSort, exits.target(seasonSort, FocusDirection.RIGHT))
        assertEquals("排序按下回第一张季卡", cards.first(), exits.target(seasonSort, FocusDirection.DOWN))
        assertEquals("季卡按上固定回排序键", seasonSort, exits.target(cards.first(), FocusDirection.UP))
        assertEquals("主操作按上回检查键", seasonCheck, exits.target(seasonPlay, FocusDirection.UP))
        assertEquals("主操作按左回检查键", seasonCheck, exits.target(seasonPlay, FocusDirection.LEFT))
        // 季卡被长条包夹：行缘交给侧翼，不再夹住自己
        assertNull(exits.target(cards.first(), FocusDirection.LEFT))
        assertNull(exits.target(cards[6], FocusDirection.RIGHT))
        // 排序键与检查键、动作列都在绑定清单里；长条也在
        assertEquals(
            listOf(seasonCheck, seasonPlay, seasonPick, seasonFavorite, seasonSort) + cards +
                listOf(FocusKey("series:prev"), FocusKey("series:next")),
            plan.keys,
        )
    }

    @Test
    fun seasonDegradedSingleSeasonShowsOnlyDetailEntryAndActions() {
        val plan = DetailFocusPlanBuilder.build(
            seasonKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = false,
                retryVisible = false,
                detailOnlyVisible = true,
                sortVisible = false,
                gridKeys = emptyList(),
                gridColumns = 7,
            ),
        )

        val sections = plan.presentSections()
        assertEquals(2, sections.size)
        assertEquals(listOf(seasonDetailOnly), sections[0].slots)
        assertEquals(listOf(seasonPlay, seasonPick, seasonFavorite), sections[1].slots)
        assertNull("检查段不出现", plan.sections[0])
        assertNull("排序段不出现", plan.sections[4])
        assertNull("季卡段为空", plan.sections[5])
        assertEquals(listOf(seasonPlay), plan.ladder)
        assertEquals(seasonPlay, plan.sideEntry)

        val exits = plan.visualExits
        assertEquals("没有检查键：主操作按左夹住自己", seasonPlay, exits.target(seasonPlay, FocusDirection.LEFT))
        assertNull("没有检查键：主操作按上交给焦点图", exits.target(seasonPlay, FocusDirection.UP))
        assertNull("没有季卡就没有排序键的按下出口", exits.target(seasonSort, FocusDirection.DOWN))
        assertEquals(listOf(seasonDetailOnly, seasonPlay, seasonPick, seasonFavorite), plan.keys)
    }

    @Test
    fun seasonSingleSideStripClampsOnlyTheSideThatHasNoStrip() {
        val cards = cells(10, prefix = "season:")
        val right = stripKey("series:next")
        val plan = DetailFocusPlanBuilder.build(
            seasonKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = true,
                retryVisible = false,
                sortVisible = true,
                gridKeys = cards,
                gridColumns = 7,
                leftFlank = null,
                rightFlank = right,
            ),
        )

        // 第一页只有右侧「下一组」：左缘夹住自己，右缘交给长条
        assertEquals(cards.first(), plan.visualExits.target(cards.first(), FocusDirection.LEFT))
        assertNull(plan.visualExits.target(cards[6], FocusDirection.RIGHT))
        assertEquals(cards[7], plan.visualExits.target(cards[7], FocusDirection.LEFT))
        assertTrue(FocusKey("series:next") in plan.keys)
        assertTrue(FocusKey("series:prev") !in plan.keys)
        assertNull("没有提供的长条为 null", plan.leftFlank)
    }

    @Test
    fun seasonWithoutAnchorKeepsOnlyHeaderEntriesAndNoLadder() {
        val plan = DetailFocusPlanBuilder.build(
            seasonKeys,
            DetailFocusState(
                loaded = false,
                checkVisible = false,
                retryVisible = true,
                detailOnlyVisible = true,
                sortVisible = false,
                gridKeys = emptyList(),
                gridColumns = 7,
            ),
        )

        val sections = plan.presentSections()
        assertEquals(2, sections.size)
        assertEquals(listOf(seasonRetry), sections[0].slots)
        assertEquals(listOf(seasonDetailOnly), sections[1].slots)
        assertTrue(plan.ladder.isEmpty())
        assertNull(plan.sideEntry)
        assertEquals(listOf(seasonRetry, seasonDetailOnly), plan.keys)
        assertTrue("加载失败态不应出现动作列", plan.sections[3] == null)
    }

    @Test
    fun seasonSortVisibleWithoutCheckStillClampsAndHasNoUpExit() {
        val cards = cells(7, prefix = "season:")
        val plan = DetailFocusPlanBuilder.build(
            seasonKeys,
            DetailFocusState(
                loaded = true,
                checkVisible = false,
                retryVisible = false,
                sortVisible = true,
                gridKeys = cards,
                gridColumns = 7,
            ),
        )

        val exits = plan.visualExits
        assertNull("没有检查键：排序按上不声明出口", exits.target(seasonSort, FocusDirection.UP))
        assertEquals("排序按左仍夹住自己", seasonSort, exits.target(seasonSort, FocusDirection.LEFT))
        assertEquals("排序按右仍夹住自己", seasonSort, exits.target(seasonSort, FocusDirection.RIGHT))
        assertEquals("排序按下仍回第一张季卡", cards.first(), exits.target(seasonSort, FocusDirection.DOWN))
        assertTrue(FocusKey("series:sort") in plan.keys)
    }
}
