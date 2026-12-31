package com.hongguotv.lite.data.content

import com.hongguotv.core.model.SeasonKeys
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.SeriesIds
import com.hongguotv.core.model.Suggestion
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.port.VideoCodec
import com.hongguotv.core.protocol.CoverUrls
import com.hongguotv.core.protocol.Fields
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "").trim()

/**
 * App 内搜索的一页（`/reading/bookapi/search/tab/v`，`tab_type=11` 综合）：
 * 卡片 + 游标分页事实。上游不给总页数/总条数，只回答「还有没有下一页」与下一页的 offset；
 * `search_id` / `passback` 必须原样带回下一页请求。
 */
internal data class AppSearchPage(
    val items: List<Series>,
    val hasMore: Boolean,
    val nextOffset: Int,
    val searchId: String,
    val passback: String,
)

/**
 * 上游 JSON → 领域模型的全部映射。字段名一律经 [Fields]，映射规则以旧仓库为验收基准。
 * 结构不合预期抛 [UpstreamError.Shape]（带上字段路径），不静默吞掉。
 */
internal object Parsers {

    /**
     * 上游给的地址有两个毛病：JSON 里的转义（`\/`、`&amp;`），以及有一部分封面是 HEIC 变体
     * （API 23 解不了，见 `CoverUrls`）。两件事都在这里一次做完——所有封面都经过这一个入口。
     */
    fun cleanUrl(s: String): String = CoverUrls.normalize(
        s.replace("\\/", "/").replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&").replace("&amp;", "&"),
    )

    /**
     * 卡片分类。上游给分类有三种形态，必须按顺序试，少试一种就会丢分类：
     * 1. `tags` 数组（可能为空 / 只有 id）；
     * 2. `category_list` 数组（旧网页卡片形态）；
     * 3. `category_schema`——**字符串形式的 JSON 数组**（plan / 相关作品 / App 搜索卡片都用它，
     *    旧实现完全没读，于是季线卡片永远没有分类）。
     */
    private fun cardTags(o: JSONObject): String {
        val names = jsonNames(o.optJSONArray(Fields.Card.TAGS))
            .ifEmpty { jsonNames(o.optJSONArray(Fields.Card.CATEGORY_LIST)) }
            .ifEmpty { jsonNames(schemaArray(o)) }
        return names.distinct().take(5).joinToString(" · ")
    }

    /** `category_schema` 是 JSON 字符串：解不开就当没有分类，不让坏字段拖垮整张卡片。 */
    private fun schemaArray(o: JSONObject): JSONArray? {
        val raw = o.str(Fields.Card.CATEGORY_SCHEMA)
        if (raw.isEmpty()) return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private fun jsonNames(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index)
            (obj?.str(Fields.Card.NAME) ?: array.optString(index)).takeIf { it.isNotBlank() }
        }
    }

    /**
     * App 内搜索一页：`search_tabs[]` 里 `tab_type=11`（综合）的 `data[]` 行。
     *
     * 行有两种带货形态：
     * - `show_type=369` 单部剧：行里 `video_data` 是 1 条视频；
     * - `show_type=612` 系列剧卡：多季放在 `lynx_data.cell_data[].video_data` 里（`lynx_data`
     *   可能是 JSON 对象或 JSON 字符串，两种都认）。
     * 其余行（相关搜索、百科等）没有视频，直接跳过。
     *
     * 卡片外层给 `title/series_id/cover`，内层 `video_detail` 才给完整的剧名/封面/简介/集数/分类；
     * 两层合并读取，缺字段时互相兜底。**分类不在这里判**：两档片库由服务端 `selected_items` 过滤，
     * 客户端只原样展示。
     */
    fun appSearchPage(body: String): AppSearchPage {
        val root = runCatching { JSONObject(body) }.getOrElse { throw UpstreamError.Shape("body") }
        Envelopes.failure(root)?.let { throw it }
        val tabs = root.optJSONArray(Fields.Search.SEARCH_TABS)
            ?: throw UpstreamError.Shape(Fields.Search.SEARCH_TABS)
        val tab = tabs.objects().firstOrNull { it.optInt(Fields.Search.TAB_TYPE) == Fields.Search.TAB_COMPREHENSIVE }
            ?: return AppSearchPage(emptyList(), hasMore = false, nextOffset = 0, searchId = "", passback = "")
        val items = mutableListOf<Series>()
        for (row in tab.optJSONArray(Fields.Search.DATA)?.objects() ?: emptyList()) {
            for (video in videosOf(row)) {
                videoSeries(video)?.let { items += it }
            }
        }
        return AppSearchPage(
            items = items.filter { SeriesIds.ID.matches(it.id) && it.title.isNotBlank() }.distinctBy { it.id },
            hasMore = boolOf(tab.opt(Fields.Search.HAS_MORE)),
            nextOffset = intOf(tab.opt(Fields.Search.NEXT_OFFSET), 0),
            searchId = tab.str(Fields.Search.SEARCH_ID),
            passback = tab.str(Fields.Search.PASSBACK),
        )
    }

    /** 一行里的全部视频：先 `video_data`，再解 `lynx_data.cell_data[].video_data`（系列剧卡）。 */
    private fun videosOf(row: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        fun add(raw: Any?) {
            when (raw) {
                is JSONArray -> raw.objects().forEach { out += it }
                is JSONObject -> out += raw
            }
        }
        add(row.opt(Fields.Card.VIDEO_DATA))
        val lynx = when (val raw = row.opt(Fields.Search.LYNX_DATA)) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        }
        lynx?.optJSONArray(Fields.Search.CELL_DATA)?.objects()?.forEach { cell ->
            add(cell.opt(Fields.Card.VIDEO_DATA))
        }
        return out
    }

    /** 一张搜索视频卡 → [Series]。字段缺失/形态不对返回 null（由调用方按脏行丢弃）。 */
    private fun videoSeries(video: JSONObject): Series? {
        val detail = video.optJSONObject(Fields.Card.VIDEO_DETAIL)
        fun text(key: String): String = detail?.str(key).orEmpty().ifEmpty { video.str(key) }
        val id = text(Fields.Card.SERIES_ID)
        val title = text(Fields.Card.SERIES_TITLE).ifEmpty { text(Fields.Card.TITLE) }
        if (!SeriesIds.ID.matches(id) || title.isBlank()) return null
        val count = intOf(detail?.opt(Fields.Card.EPISODE_CNT) ?: video.opt(Fields.Card.EPISODE_CNT), 0)
        val rightText = text(Fields.Card.EPISODE_RIGHT_TEXT)
        val cover = text(Fields.Card.SERIES_COVER).ifEmpty { text(Fields.Card.COVER) }
        return Series(
            id = id,
            title = title,
            cover = cleanUrl(cover),
            intro = text(Fields.Card.SERIES_INTRO).ifEmpty { text(Fields.Card.VIDEO_DESC) },
            badge = if (count > 0) "全 $count 集" else rightText,
            tags = tagsFromSchema(text(Fields.Card.CATEGORY_SCHEMA)),
            season = SeasonKeys.seasonNumber(title),
            episodeCount = count,
        )
    }

    private fun tagsFromSchema(raw: String): String {
        if (raw.isEmpty()) return ""
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return ""
        return jsonNames(array).distinct().take(5).joinToString(" · ")
    }

    /** 上游计数/偏移两种形态都有：数字与数字字符串。 */
    private fun intOf(value: Any?, fallback: Int): Int = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull() ?: fallback
        else -> fallback
    }

    /** `has_more` 也有 true/false、1/0、"1"/"true" 三种写法。 */
    private fun boolOf(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.trim() == "1" || value.trim().equals("true", ignoreCase = true)
        else -> false
    }

    /**
     * App 联想词：`data.query_result` 是词表（首选），`data.query_result_v2[].name` 是带内容 ID 的完整形态
     * （兜底）。联想只是输入辅助，这里统一产出 [Suggestion.keyword] 供输入框候选点击后直接搜索。
     */
    fun appSuggestList(body: String): List<Suggestion> {
        val root = runCatching { JSONObject(body) }.getOrElse { throw UpstreamError.Shape("body") }
        Envelopes.failure(root)?.let { throw it }
        val data = root.optJSONObject(Fields.Suggest.DATA) ?: return emptyList()
        val words = data.optJSONArray(Fields.Suggest.QUERY_RESULT)?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optString(index, "").trim().takeIf { it.isNotEmpty() }
            }
        }.orEmpty().ifEmpty {
            data.optJSONArray(Fields.Suggest.QUERY_RESULT_V2)?.objects().orEmpty()
                .map { it.str(Fields.Suggest.NAME).trim() }
                .filter { it.isNotEmpty() }
        }
        return words.filter { it.length <= 80 }.distinct().take(10).map { Suggestion(it, null) }
    }

    /**
     * plan 响应解析（纯函数，供单测）：data 里 show_type=547 的 cell 即「相关作品」。
     *
     * **判定只看卡片自己的季号，绝不看标题**（2026-10-24 第二次验收）：
     * 同 IP 作品的标题同样叫「…3D版第一季」「…月落篇第二季」，按标题兜底会把它们全当成
     * 本系列的季——维护者实测一条季线 37 季、一屏全是「第一季」。
     * `tag_info.text` 写「同IP」的卡片、或 `season_index` 缺失且标签解析不出季号的卡片，
     * 一律不进季线（产品口径：一部剧只有一个制作组能活）。
     *
     * 季号优先取 `season_index`（服务端序号），标签是展示文案、只作后备。
     */
    fun planCell(data: JSONArray): List<Pair<Int, Series>> {
        val cell = data.objects().firstOrNull { it.optInt(Fields.Plan.SHOW_TYPE) == Fields.Plan.SHOW_TYPE_RELATED }
            ?: return emptyList()
        val seasons = mutableListOf<Pair<Int, Series>>()
        for (card in cell.optJSONArray(Fields.Plan.VIDEO_DATA)?.objects() ?: emptyList()) {
            val o = card.optJSONObject(Fields.Plan.VIDEO_DATA) ?: card
            val id = o.str(Fields.Card.SERIES_ID)
            if (!SeriesIds.ID.matches(id)) continue
            val count = o.optInt(Fields.Card.EPISODE_CNT, 0)
            val title = o.str(Fields.Card.TITLE).ifEmpty { o.str(Fields.Card.SERIES_NAME) }
            val tag = card.optJSONObject(Fields.Plan.TAG_INFO)?.str(Fields.Plan.TAG_TEXT).orEmpty()
            // 标签写明「同IP」（可能带后缀，如「同IP作品」）= 服务端自己说它不是本系列，别猜
            if (tag.startsWith(SAME_IP_TAG, ignoreCase = true)) continue
            val n = o.optInt(Fields.Plan.SEASON_INDEX, 0).takeIf { it > 0 }
                ?: SeasonKeys.seasonNumber(tag)
            // 两个来源都读不出季号 = 同 IP 无季标签条目，不进入季线
            if (n <= 0) continue
            seasons += n to Series(
                id = id,
                title = title,
                cover = cleanUrl(o.str(Fields.Card.COVER)),
                intro = o.str(Fields.Card.VIDEO_DESC),
                badge = if (count > 0) "全 $count 集" else SeriesBadge.UNRELEASED,
                // 季线卡片自己也有分类（category_schema）；读不到时由 ContentRepository 从锚点传播
                tags = cardTags(o),
                season = n,
                released = count > 0,
                episodeCount = count,
            )
        }
        // 同一季号只留一张：服务端偶尔把两个制作组的「第 N 季」都塞进相关作品，
        // 取集数更多的那个（口径：只认市场认可的那个制作组，不让页面出现两张「第N季」）。
        return seasons.groupBy { it.first }.values.map { group ->
            group.maxByOrNull { it.second.episodeCount }!!
        }
    }

    /** 相关作品卡片上"不是本系列"的标签文案（服务端原文，大小写不敏感地比）。 */
    private const val SAME_IP_TAG = "同IP"

    /** 详情响应没有 tags 字段：分类在 category_schema（JSON 字符串），再退 secondary_infos 里 data_type=3 的标签位。 */
    fun detailTags(vd: JSONObject): String {
        val schema = runCatching { JSONArray(vd.str(Fields.Detail.CATEGORY_SCHEMA)).objects().map { it.str(Fields.Card.NAME) } }
            .getOrDefault(emptyList())
        val names = schema.filter { it.isNotBlank() }.ifEmpty {
            runCatching {
                (vd.optJSONArray(Fields.Detail.SECONDARY_INFOS)?.objects() ?: emptyList())
                    .filter { it.optInt(Fields.Detail.DATA_TYPE) == Fields.Detail.DATA_TYPE_CATEGORY }
                    .map { it.str(Fields.Detail.CONTENT) }
            }.getOrDefault(emptyList()).filter { it.isNotBlank() }
        }
        return names.distinct().take(5).joinToString(" · ")
    }

    /**
     * 取流响应的 `data`（含 `video_model`）→ fallback_api 地址。历史上有对象/数组/字符串三种形态，全兼容；
     * 解不出合法地址抛 Shape——宁可响亮失败，不拿空串往下走。
     */
    fun fallbackUrl(entry: JSONObject): String {
        val model = videoModel(entry)
        val raw = model.opt(Fields.Stream.FALLBACK_API)
        val fallback = when (raw) {
            is JSONObject -> raw.str(Fields.Stream.FALLBACK_API)
            is JSONArray -> raw.optString(0)
            null -> ""
            else -> runCatching { JSONObject(raw.toString()).str(Fields.Stream.FALLBACK_API) }.getOrDefault(raw.toString())
        }
        if (!fallback.startsWith("https://")) throw UpstreamError.Shape(Fields.Stream.FALLBACK_API)
        return fallback
    }

    /**
     * 内层 `video_model`：V5 响应给的是**字符串化 JSON**，旧形状给对象；两种都认。
     * 它同时是"桶内地址来源"与"解析入口"，所以单独成函数，不再各写一遍。
     */
    fun videoModel(entry: JSONObject): JSONObject = when (val raw = entry.opt(Fields.Stream.VIDEO_MODEL)) {
        is JSONObject -> raw
        is String -> runCatching { JSONObject(raw) }.getOrElse { throw UpstreamError.Shape(Fields.Stream.VIDEO_MODEL) }
        else -> throw UpstreamError.Shape(Fields.Stream.VIDEO_MODEL)
    }

    /** 取流响应 `data` 里按 vid 取桶；缺这一条说明服务端没给该集（挂掉/无版权），按结构错处理。 */
    fun multiEntry(data: JSONObject, vid: String): JSONObject =
        data.optJSONObject(vid) ?: throw UpstreamError.Shape("data.$vid")

    /**
     * 取流信息的 `video_list`：**两种形态**。
     * - 对象：键就是清晰度标签（旧形状二跳回来的是这种）；
     * - 数组：每档一个对象，清晰度在 `video_meta.definition`、密钥在 `encrypt_info.spade_a`
     *   （V5 桶内是这种，2026-10-30 抓包）。
     *
     * 数组形态在这里**拍平成对象形态的字段名**（main_url / codec_type / spade_a），
     * 下游选档与解密因此只有一套代码。
     */
    fun qualityRowsFromInfo(info: JSONObject): List<QualityRow> = when (val list = info.opt(Fields.Stream.VIDEO_LIST)) {
        is JSONObject -> qualityRows(list)
        is JSONArray -> qualityRows(list)
        else -> emptyList()
    }

    fun qualityRows(rows: JSONArray): List<QualityRow> = rows.objects()
        .mapNotNull(::arrayRow)
        .sortedByDescending { it.height }

    /** 数组形态的一档 → 与对象形态同名的扁平行；不支持的编码直接丢。 */
    private fun arrayRow(item: JSONObject): QualityRow? {
        val url = item.str(Fields.Stream.MAIN_URL)
        if (url.isEmpty()) return null
        val meta = item.optJSONObject(Fields.Stream.VIDEO_META)
        val codec = meta?.str(Fields.Stream.CODEC_TYPE).orEmpty().ifEmpty { item.str(Fields.Stream.CODEC_TYPE) }
        if (incompatible(codec)) return null
        // 高度口径与对象形态一致：definition 优先，逐层退到 vheight/quality，最后才交给 qualityNumber 兜底
        val heightText = meta?.str(Fields.Stream.DEFINITION).orEmpty()
            .ifEmpty { meta?.optInt(Fields.Stream.VHEIGHT, 0)?.takeIf { it > 0 }?.toString().orEmpty() }
            .ifEmpty { item.str(Fields.Stream.VHEIGHT) }
            .ifEmpty { item.str(Fields.Stream.QUALITY) }
        val seed = item.optJSONObject(Fields.Stream.ENCRYPT_INFO)?.str(Fields.Stream.SPADE_A).orEmpty()
            .ifEmpty { item.str(Fields.Stream.SPADE_A) }
        val flat = JSONObject()
            .put(Fields.Stream.MAIN_URL, url)
            .put(Fields.Stream.CODEC_TYPE, codec)
            .put(Fields.Stream.SPADE_A, seed)
        return QualityRow(qualityNumber(heightText), codec, flat)
    }

    /** 这些编码在 Android 的 MP4 提取器里可能只有音轨没有视频轨：两种形态共用一条判据。 */
    private fun incompatible(codecType: String): Boolean =
        codecType.lowercase() in Fields.Stream.INCOMPATIBLE_CODECS

    /** DASH 形态：没有 muxed 的 `video_list`，只有分片视频/音轨。短剧不走，认出来是为了说清原因。 */
    fun isDashOnly(info: JSONObject): Boolean =
        info.opt(Fields.Stream.VIDEO_LIST) == null &&
            (info.optJSONArray(Fields.Stream.DYNAMIC_VIDEO_LIST)?.length() ?: 0) > 0

    /** "720P"/"1920"/"v0" → 质量数字。legacy 编码位缺失时按 key 兜底（旧行为）。 */
    fun qualityNumber(value: String): Int = Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt()
        ?: mapOf("1920" to 1080, "1280" to 720, "1024" to 576, "854" to 480, "640" to 360)[value]
        ?: value.toIntOrNull() ?: 0

    /** `codec_type` → 编码种类；未知返回 null——上游新增编码时默认放行，不能静默误杀。 */
    fun videoCodec(codecType: String): VideoCodec? = when (codecType.lowercase()) {
        "h264" -> VideoCodec.AVC
        "bytevc1" -> VideoCodec.HEVC
        else -> null
    }

    /**
     * 清晰度候选：过滤空地址与不兼容编码（ByteVC2 在 Android 的 MP4 提取器里可能只有音轨没有视频轨），
     * 按质量降序。
     */
    fun qualityRows(videoList: JSONObject): List<QualityRow> =
        videoList.keys().asSequence()
            .mapNotNull { key -> videoList.optJSONObject(key)?.let { key to it } }
            .filter { (_, o) ->
                o.str(Fields.Stream.MAIN_URL).isNotEmpty() && !incompatible(o.str(Fields.Stream.CODEC_TYPE))
            }
            .map { (key, o) ->
                QualityRow(
                    height = qualityNumber(
                        o.str(Fields.Stream.QUALITY_DESC).ifEmpty {
                            o.str(Fields.Stream.HEIGHT).ifEmpty {
                                o.str(Fields.Stream.VHEIGHT).ifEmpty {
                                    o.str(Fields.Stream.QUALITY).ifEmpty { key }
                                }
                            }
                        },
                    ),
                    codecType = o.str(Fields.Stream.CODEC_TYPE),
                    json = o,
                )
            }
            .sortedByDescending { it.height }
            .toList()
}

/**
 * 一档清晰度。`codecType` 保留原样：编码种类由 [Parsers.videoCodec] 派生，
 * 不认识的值（包括缺失）由选档方放行并留诊断。
 */
internal data class QualityRow(
    val height: Int,
    val codecType: String,
    val json: JSONObject,
)

/** 徽标文案是协议的一部分（"未上线"决定 released 派生），集中在这一处。 */
internal object SeriesBadge {
    const val UNRELEASED = "未上线"
}
