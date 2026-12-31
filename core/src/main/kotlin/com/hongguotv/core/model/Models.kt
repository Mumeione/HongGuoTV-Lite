package com.hongguotv.core.model

/**
 * 领域模型。刻意与协议字段解耦：这里的字段名谈的是业务，不是上游 JSON。
 * 上游改字段名，只影响 data 层的映射，不影响这些类型。
 */

data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val intro: String = "",
    val badge: String = "",
    val tags: String = "",
    /** 季号；0 = 单季或未知。仅用于收藏 base 键与季线定序。 */
    val season: Int = 0,
    /**
     * 所属专辑 id（详情响应的 `related_album_id`）。空串 = 同 IP 作品，不属于任何季线。
     *
     * 这是"这一部是不是某系列的一季"的唯一硬证据：同 IP 作品的详情里这个字段是空的，
     * 而它们的标题同样会带「第一季」——靠标题判断会把同 IP 全部塞进季线（2026-10-24 踩过）。
     */
    val albumId: String = "",
    /** false = 未上线季（episode_cnt=0）：保留在季线中但不可点击、不参与连播。 */
    val released: Boolean = true,
    /**
     * 该季现在的集数（上游 episode_cnt）。收藏页要回答"更新到多少集"，
     * 靠解析 badge 文案太脆，把它作为数据带出来。
     */
    val episodeCount: Int = 0,
)

data class Episode(
    /** 播放标识。上游会重签，永不落盘播放地址，只落盘这个。 */
    val vid: String,
    val index: Int,
)

data class Detail(
    val series: Series,
    /** 播出顺序以服务端为准，本地不重排。 */
    val episodes: List<Episode>,
)

/** 季线：同一系列的各个季，旧 → 新。同 IP 卡片按产品决策不进入此类型。 */
data class SeasonLine(val seasons: List<Series>)

/**
 * 取流结果。高度与"是否降级"是两个独立事实——
 * 旧实现把它们拼成 `"720P（兼容资源）"` 一个展示串，导致调用方必须再解析中文。
 */
data class StreamInfo(
    val url: String,
    /** CENC 内容密钥；null = 未加密。 */
    val key: ByteArray?,
    val height: Int?,
    val fellBack: Boolean,
)

data class Progress(
    val seriesId: String,
    val episodeVid: String,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val updatedAt: Long,
)

/**
 * 一条观看历史 = 进度 + 这部剧的元数据。
 *
 * 光有 [Progress] 画不出历史页：卡片要标题与封面，而进度里只有 id。
 * 本地库本来就按"作品 + 进度"存历史行，端口把它如实交出来，不做第二次查询。
 */
data class HistoryEntry(
    val series: Series,
    val progress: Progress,
)

data class FavoriteEntry(
    val series: Series,
    val addedAt: Long,
    val status: FavoriteStatus,
    /**
     * 收藏的系列键（去季号归一化标题）。
     * 收藏与季线都以它为索引——**不要让调用方从 title 猜**：series.title 在这里被换成了基名，
     * 但那是实现的约定，不是类型能保证的事实。实现必须填：只有它知道真正的基名。
     */
    val seriesKey: String,
    /** 季线里的最新季号；0 = 未知。 */
    val latestSeason: Int = 0,
    /**
     * 最新（或当前）一季现在有多少集；0 = 未知。
     * 多季剧取季线里最新已上线季的集数，单季剧取检查更新时的详情集数——
     * 收藏卡片的"更新到多少集"靠它，不再显示"已是最新"这种没有信息量的状态。
     */
    val latestEpisodes: Int = 0,
    /** 最近一次「检查更新」的时间；0 = 从未检查。有效期用它判断。 */
    val checkedAt: Long = 0,
    /**
     * **当前季**已知的集数（检查更新记录的 total）；0 = 未知。
     *
     * 与 [latestEpisodes] 分工：那个是"最新一季现在多少集"（给角标看），
     * 这个是"上一次检查时当前季多少集"（给本轮判定"涨没涨"用）。多季剧两者可能指向不同季。
     */
    val currentEpisodes: Int = 0,
)

enum class FavoriteStatus { UP_TO_DATE, NEW_SEASON, UNCHECKED, FAILED }

/**
 * 搜索片库：只剩两档。App 搜索把漫剧与 AI 剧拆成两类、又各有交叉（AI 剧同样是 content_type=1004），
 * 三档时用户分不清「漫剧」含不含 AI 剧（2026-12-31 维护者实测拍板）；
 * 只保留「全部」与「真人剧」，默认全部。
 */
enum class ContentFilter { ALL, SHORT }

enum class FrameMode { FIT, ZOOM, FILL }

data class Settings(
    val quality: Int = 1080,
    val speed: Float = 1f,
    val frame: FrameMode = FrameMode.FIT,
    val autoNext: Boolean = true,
    val filter: ContentFilter = ContentFilter.ALL,
    val startupTab: Int = 0,
    val seasonSortAsc: Boolean = false,
)

/**
 * 搜索结果一页。
 * - [items]：这一页已解析好的条目（界面按 10 张一页再切窗口）
 * - [page]：端口页号（从 1 起）
 * - [hasMore]：上游是否还有下一页
 *
 * App 搜索按 `offset` 游标翻页，**不返回总页数/总条数**：翻页必须带着上一页下发的
 * `search_id` / `passback`，所以端口层要求"第 N 页之前先取过第 N-1 页"；
 * 会话失效会抛 [com.hongguotv.core.port.UpstreamError.SearchSessionExpired]。
 *
 * 季线不在这里：搜索卡没有 `albumId`，按标题算出的"季线"既不全也不可信。
 * 要完整季线一律走 `ContentPort.seasons`。
 */
data class SearchResult(
    val items: List<Series>,
    val page: Int = 1,
    val hasMore: Boolean = false,
)

/** 建议联想：允许不完整（实测会漏个别季），只作输入辅助。 */
data class Suggestion(val keyword: String, val target: Series?)
