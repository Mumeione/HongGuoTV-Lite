package com.hongguotv.lite.feature.detail

import com.hongguotv.lite.uikit.focus.FocusExits
import com.hongguotv.lite.uikit.focus.FocusKey
import com.hongguotv.lite.uikit.focus.FocusSection
import com.hongguotv.lite.uikit.focus.FocusSections

/**
 * 详情两页（剧集详情 / 选季）各自的焦点 key 命名。
 *
 * 两页 key 前缀不同（`detail:*` / `series:*`），这里只把「哪个角色叫什么名」传进来，
 * 不合并命名——焦点记忆按 key 字符串存在 feature 层，改名会让老记忆失效。
 */
internal data class DetailFocusKeys(
    val check: FocusKey,
    val retry: FocusKey,
    val play: FocusKey,
    val pick: FocusKey,
    val favorite: FocusKey,
    /** 选季页的排序键；剧集详情页没有，传 null。 */
    val sort: FocusKey? = null,
    /** 选季页降级态的「查看剧集详情」键；剧集详情页没有，传 null。 */
    val detailOnly: FocusKey? = null,
)

/**
 * 提交焦点计划那一刻页面上的事实——**哪些东西在屏上，由页面判**（两页的显隐规则本来就不同），
 * 本模块只负责「已知这些在屏上之后，段怎么排、方向键往哪落、默认焦点放哪」。
 *
 * [loaded] = 主操作列（播放 / 选集 / 收藏）在屏上。[gridColumns] 是分集格 / 季卡的列数。
 * 长条侧翼已经按「可用」过滤过（不可用或整对隐藏时传 null），与页面的 `SideStrips` 口径一致。
 */
internal data class DetailFocusState(
    val loaded: Boolean,
    val checkVisible: Boolean,
    val retryVisible: Boolean,
    val detailOnlyVisible: Boolean = false,
    val sortVisible: Boolean = false,
    val gridKeys: List<FocusKey> = emptyList(),
    val gridColumns: Int,
    val leftFlank: FocusSection? = null,
    val rightFlank: FocusSection? = null,
)

/**
 * 一次详情页的焦点计划：段、方向键出口、落焦阶梯与侧栏入口。
 *
 * 纯数据、不碰 View。页面通过 [keys] 拿到需要绑定的全部 key（段里的 + 两侧长条），
 * 再按 key 取到自己的 View 交给 `DetailPage.submitFocus`——漏绑一个 key 就会表现为
 * 「声明了但按不到」，所以 [keys] 是唯一的绑定清单。
 */
internal data class DetailFocusPlan(
    val sections: List<FocusSection?>,
    val ladder: List<FocusKey>,
    val sideEntry: FocusKey?,
    val leftFlank: FocusSection?,
    val rightFlank: FocusSection?,
    val visualExits: FocusExits,
) {
    /** 本次计划涉及的焦点 key：各段里的（去掉空槽）加上左右长条。顺序即段序。 */
    val keys: List<FocusKey>
        get() = buildList {
            sections.filterNotNull().forEach { section -> section.slots.filterNotNull().forEach(::add) }
            leftFlank?.slots?.filterNotNull()?.let(::addAll)
            rightFlank?.slots?.filterNotNull()?.let(::addAll)
        }.distinct()
}

/**
 * 详情两页的焦点装配。
 *
 * 收拢的是两页各自手写的那段「收集 views → 拼 FocusExits → 列 sections → 给落焦阶梯与侧栏入口」。
 * 规则逐条来自两页原有实现，差异只在「有没有排序键 / 附加键」：
 *
 * - 动作列：主操作（播放）按上 / 左回检查键（有检查键时）；选集 / 收藏按左夹住自己；
 *   没检查键时主操作按上不声明出口（交给焦点图跨段）、按左夹住自己。
 * - 检查键：按下 / 按右回主操作，上 / 左夹住自己。
 * - 选季页排序键：左右夹住自己、按上回检查键（没有检查键就不声明上出口）。
 * - 季卡：按上固定回排序键、排序键按下回第一张卡（不按矩形距离二选一）。
 * - 网格行缘：没有长条的一侧夹住自己。
 * - 落焦阶梯：加载完成后是主操作；侧栏按右直接进主操作。
 */
internal object DetailFocusPlanBuilder {

    fun build(keys: DetailFocusKeys, state: DetailFocusState): DetailFocusPlan {
        val actionKeys = if (state.loaded) listOf(keys.play, keys.pick, keys.favorite) else emptyList()
        val sortKey = keys.sort
        val detailOnlyKey = keys.detailOnly

        var exits = FocusExits.NONE
        if (state.checkVisible) exits += detailCheckExits(keys.check, keys.play)
        if (state.loaded) {
            exits += detailActionExits(keys.play, keys.pick, keys.favorite, keys.check.takeIf { state.checkVisible })
        }
        if (sortKey != null) {
            if (state.sortVisible) {
                exits += sortExits(sortKey, check = keys.check.takeIf { state.checkVisible })
            }
            if (state.gridKeys.isNotEmpty()) {
                exits += FocusExits.up(sortKey, state.gridKeys) +
                    FocusExits.down(state.gridKeys.first(), listOf(sortKey))
            }
        }
        exits += gridEdgeExits(state.gridKeys, state.gridColumns, state.leftFlank, state.rightFlank)

        return DetailFocusPlan(
            sections = listOf(
                if (state.checkVisible) FocusSections.section(listOf(keys.check), 1) else null,
                if (state.retryVisible) FocusSections.section(listOf(keys.retry), 1) else null,
                if (state.detailOnlyVisible && detailOnlyKey != null) FocusSections.section(listOf(detailOnlyKey), 1) else null,
                // 动作列是竖排的：上下在键间移动
                FocusSections.section(actionKeys, 1),
                if (state.sortVisible && sortKey != null) FocusSections.section(listOf(sortKey), 1) else null,
                // 分集格 / 季卡被左右长条包夹（行首按左、行尾按右落到长条上）
                FocusSections.section(state.gridKeys, state.gridColumns, flanked = true),
            ),
            ladder = if (state.loaded) listOf(keys.play) else emptyList(),
            sideEntry = if (state.loaded) keys.play else null,
            leftFlank = state.leftFlank,
            rightFlank = state.rightFlank,
            visualExits = exits,
        )
    }
}
