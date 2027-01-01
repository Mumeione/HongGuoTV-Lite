package com.hongguotv.core.usecase

import com.hongguotv.core.model.FavoriteEntry
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.FavoritesPort

/**
 * 单部「检查更新」的结果（剧集详情页 / 选季页那一颗键）。
 *
 * [Failed] = 这一次季线请求没问成（风控、网络、脏数据都收在这里，页面只说「稍后重试」）。
 * [Done] 只交回**事实**：拿到的季线、刷新后的锚点作品、记进检查时间的集数、刷新后的收藏行；
 * 「有没有新季」与文案仍由 `DetailText` 从这些事实派生（文案只有一处）。
 */
sealed interface SingleCheckOutcome {
    data object Failed : SingleCheckOutcome

    data class Done(
        /** 本次拿到的季线（原样交回：页面上面那份 `line` 只在两季以上时才会换成它）。 */
        val line: SeasonLine,
        /** 写回之后收藏行里的锚点作品；收藏行不存在时就是传入的那一季。 */
        val series: Series,
        /** 记进 `acknowledge` 的集数；0 = 只刷新检查时间（集数未知，不拿别的季顶）。 */
        val episodes: Int,
        /** 刷新后的收藏行；收藏行已不存在时为 null。 */
        val entry: FavoriteEntry?,
    ) : SingleCheckOutcome
}

/**
 * 收藏「单部检查更新」：收口剧集详情页与选季页各写一遍的那段流程。
 *
 * 规则与收藏页整轮检查（[FavoriteUpdateCheck]）是**两套探针**，不要互相套用：
 * - 整轮检查为了 100 部省请求：缓存里不足两季就先问详情；
 * - 单部检查是用户按了一次键、要一个答案：固定问一次季线（`seasons()` 在锚点缺专辑证据时
 *   自己会补详情），所以单季剧也能当场发现「刚上线了第二季」。
 *
 * 写回与整轮检查共用同一份落库约定：两季以上才落季线；`acknowledge` 记在**本次检查的那一季**
 * （传入的 [Series]）上，旧收藏行指向别的季也不会写偏。集数来源由入口决定：详情页给页面已有的
 * 详情集数（[knownEpisodes] 非 null），选季页不给（取季线里本次所查那一季的那一格，缺则 0）。
 * 是否把季线里的锚点写回收藏行当前季由 [updateCurrentSeason] 决定（选季页需要，剧集详情页不做）。
 * 兜底只覆盖季线请求：取消原样抛出，其余 Exception 归为 [SingleCheckOutcome.Failed]；
 * 写回阶段的异常不在这里吞（与页面原实现一致）。
 */
object SingleFavoriteCheck {
    suspend fun run(
        content: ContentPort,
        favorites: FavoritesPort,
        seriesKey: String,
        series: Series,
        knownEpisodes: Int?,
        /** 选季页 = true：把季线里锚点那一格的元数据写回收藏行当前季；剧集详情页 = false（旧行为只落季线）。 */
        updateCurrentSeason: Boolean,
        clock: () -> Long = System::currentTimeMillis,
    ): SingleCheckOutcome {
        // 用户按的是「检查」，不能拿缓存顶：一次季线请求换来这次结果
        val line = loadCatching { content.seasons(series.id, series) } ?: return SingleCheckOutcome.Failed
        if (line.seasons.size >= 2) {
            favorites.rememberSeasonLine(seriesKey, line)
            if (updateCurrentSeason) {
                // 锚点本尊带着详情元数据（封面 / 分类 / 集数）：写回收藏行，旧收藏的 albumId 一起补全
                line.seasons.firstOrNull { it.id == series.id }?.let {
                    favorites.setCurrentSeason(seriesKey, it)
                }
            }
        }
        val refreshed = favorites.entry(seriesKey)
        val episodes = knownEpisodes ?: line.seasons.firstOrNull { it.id == series.id }?.episodeCount ?: 0
        favorites.acknowledge(series.id, episodes, clock())
        return SingleCheckOutcome.Done(line = line, series = refreshed?.series ?: series, episodes = episodes, entry = refreshed)
    }
}
