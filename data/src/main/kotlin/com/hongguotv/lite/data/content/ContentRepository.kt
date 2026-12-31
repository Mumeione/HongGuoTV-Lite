package com.hongguotv.lite.data.content

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Detail
import com.hongguotv.core.model.Episode
import com.hongguotv.core.model.SearchResult
import com.hongguotv.core.model.SeasonKeys
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.SeriesIds
import com.hongguotv.core.model.StreamInfo
import com.hongguotv.core.model.Suggestion
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.port.needsNewDevice
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.Fields
import com.hongguotv.core.protocol.FullSuiteSigner
import com.hongguotv.core.protocol.PlainSigner
import com.hongguotv.core.protocol.PlaybackV5Signer
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.core.protocol.SignerRegistry
import com.hongguotv.lite.data.diagnostics.stageTimed
import com.hongguotv.lite.data.diagnostics.stageTimedSuspend
import com.hongguotv.lite.data.http.HttpTransport
import com.hongguotv.lite.data.internal.evictOldestUntil
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * [ContentPort] 的上游实现。端点、签名、字段名全部经 core 的表与常量，
 * 这里只谈业务：搜索、联想、详情、季线、取流。
 *
 * 行为基准是旧仓库 ContentRepository（只读参照），差异只有两处且都是分类升级：
 * 运行期失败从 IOException 换成 [UpstreamError] 家族；取流结果把"高度"与"是否降级"
 * 拆成两个独立事实，不再拼中文展示串。
 */
class ContentRepository(
    private val http: HttpTransport,
    /**
     * 设备身份来源。**内容端点与取流共用这一份**：内置的固定值已被平台拉黑，
     * 带它签名的取流请求一律 200 空体（看起来像"所有影片都放不了"）。
     *
     * 没有默认值：默认成内置那对等于把"所有影片都放不了"设成出厂状态。
     * 生产由 `AppGraph` 传 [DeviceSession]（注册下发的一对），测试传 [FixedDeviceIdentity]。
     */
    private val devices: DeviceIdentitySource,
    /**
     * 设备解码能力。生产由 `AppGraph` 注入 `AndroidDecoderCapabilities`；
     * 单测与真网探针传 `DecoderCapabilities { true }`（探针只验证协议，不验证本机解码）。
     */
    private val decoders: DecoderCapabilities,
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    /** 时间源。取流缓存的过期判断要走它，单测才能把"5 分钟后"拨快。 */
    private val clock: () -> Long = System::currentTimeMillis,
) : ContentPort {

    /**
     * 当前身份对应的签名器。身份可能在运行期被风控换新（[DeviceIdentitySource.renew]），
     * 所以不能像以前那样在构造时就固化一份。
     *
     * 初始只有无签名通道（表里只剩 deviceRegister 声明的 none，不经过内容请求）；
     * 搜索/联想/详情/季线全部走 [withDevice]，`apply` 之后才有 FULL 签名器——不会拿内置黑名单身份签名。
     */
    @Volatile
    private var signers: SignerRegistry = SignerRegistry(listOf(PlainSigner()))

    @Volatile
    private var applied: DeviceSnapshot? = null

    /** 搜索翻页会话（上一页下发的游标）：键是关键词 + 片库，翻页必须按页顺序走。 */
    private data class SearchKey(val keyword: String, val filter: ContentFilter)

    private data class SearchCursor(
        val page: Int,
        val offset: Int,
        val searchId: String,
        val passback: String,
        val updatedAt: Long,
    )

    // 声明在 init 之前：init 里的 apply() 会清一次会话表
    private val searchLock = Any()
    private val searchCursors = LinkedHashMap<SearchKey, SearchCursor>()

    /**
     * 取流。签名走 [signers] 的当前值（身份可能被换新），因此传的是函数而不是快照；
     * 第二跳的 UA 与注册档案同源。
     */
    private val streams = StreamResolver(
        http = http,
        sign = { endpoint, values, body ->
            diagnostics.stageTimed(DiagnosticsPort.Stage.SIGN, endpoint.id) {
                signers.sign(endpoint, values, body)
            }
        },
        decoders = decoders,
        userAgent = { applied?.profile?.userAgent },
        diagnostics = diagnostics,
        clock = clock,
        renewDevice = ::renewDevice,
    )

    init {
        // 启动时已有注册结果就先用上：首个请求不必等一次 ensure 的挂起
        devices.snapshot()?.let(::apply)
    }

    /** 换一份身份后重建签名器（并作废旧身份下的搜索游标）。内容端点与取流读的是同一个 [signers]。 */
    private fun apply(snapshot: DeviceSnapshot) {
        if (applied == snapshot) return
        applied = snapshot
        synchronized(searchLock) { searchCursors.clear() }
        signers = SignerRegistry(
            listOf(
                FullSuiteSigner(
                    snapshot.identity,
                    snapshot.profile,
                    snapshot.cookies,
                    snapshot.cdid,
                    snapshot.klinkEgdi,
                ),
                PlaybackV5Signer(
                    snapshot.identity,
                    snapshot.profile,
                    snapshot.cookies,
                    snapshot.cdid,
                ),
                PlainSigner(snapshot.profile),
            ),
        )
    }

    /** 取流空体时换设备：注册下一套档案并把新身份灌进签名器；失败返回 false（旧身份仍可用）。 */
    private suspend fun renewDevice(reason: String): Boolean {
        val renewed = devices.renew(reason) ?: return false
        apply(renewed)
        return true
    }

    /**
     * 带设备注册的请求：先确保有身份，再执行。
     *
     * **只有平台明确要求换设备（263175 / 263176）才 renew 并重试一次**。空体不在这里换：
     * 取流空体由 [StreamResolver] 按"同设备重签 1 次 → 换设备 ≤2 次"处理；限流等几秒就好
     * （退避在 [StreamResolver] 里）。
     */
    private suspend fun <T> withDevice(action: suspend () -> T): T {
        apply(devices.ensure())
        return try {
            action()
        } catch (error: UpstreamError) {
            if (!error.needsNewDevice) throw error
            val code = (error as UpstreamError.RiskControl).code
            val renewed = devices.renew("risk-$code") ?: throw error
            apply(renewed)
            action()
        }
    }

    /**
     * 签名统一入口。端点 id 是日志里唯一允许出现的"请求目标"——
     * query 与 body 含设备号/时间戳，不能进日志。
     */
    private fun sign(endpoint: String, values: Map<String, String>): SignedRequest =
        diagnostics.stageTimed(DiagnosticsPort.Stage.SIGN, endpoint) {
            signers.sign(endpoint, values)
        }

    /** 自带 body 的签名（批量取流）：压缩与 `x-ss-stub` 都在签名器里按实际发出的字节完成。 */
    private fun sign(endpoint: String, values: Map<String, String>, body: ByteArray?): SignedRequest =
        diagnostics.stageTimed(DiagnosticsPort.Stage.SIGN, endpoint) {
            signers.sign(endpoint, values, body)
        }

    // ---------- 搜索 ----------

    /** 搜索/联想专用签名：端点可能按片库或翻页会话追加 query（Endpoint.copy），所以收 Endpoint 本身。 */
    private fun signWith(endpoint: Endpoint, values: Map<String, String>): SignedRequest =
        diagnostics.stageTimed(DiagnosticsPort.Stage.SIGN, endpoint.id) {
            signers.sign(endpoint, values, null)
        }

    /**
     * App 搜索/联想的两个固定头（openhongguo 的 anonymousHeaders 口径，2026-12-31 探针实测通过）：
     * `lc` 已在签名器里；`x-reading-request` 是每次请求现生成的 `<毫秒>-<31位随机>`，不参与签名。
     */
    private fun SignedRequest.withSearchHeaders(): SignedRequest {
        val now = clock()
        return copy(
            headers = headers + mapOf(
                "x-ss-dp" to "8662",
                "x-reading-request" to "$now-${Random.nextInt(1, Int.MAX_VALUE)}",
            ),
        )
    }

    override suspend fun search(keyword: String, filter: ContentFilter, page: Int): SearchResult {
        require(keyword.isNotBlank() && keyword.length <= 80) { "搜索词无效" }
        require(page >= 1) { "页码从 1 起：$page" }
        return withDevice {
            val key = SearchKey(keyword, filter)
            if (page == 1) synchronized(searchLock) { searchCursors.remove(key) }
            val cursor = if (page == 1) null else synchronized(searchLock) {
                val saved = searchCursors[key]
                if (saved != null && saved.page == page - 1 && clock() - saved.updatedAt in 0..SEARCH_SESSION_TTL_MS) {
                    saved
                } else {
                    searchCursors.remove(key)
                    null
                }
            }
            if (page > 1 && cursor == null) throw UpstreamError.SearchSessionExpired()

            val base = Endpoints[if (filter == ContentFilter.SHORT) "appSearchShort" else "appSearch"]
            val endpoint = if (cursor == null) base else base.copy(
                query = base.query + buildList {
                    if (cursor.searchId.isNotBlank()) add(Fields.Search.SEARCH_ID to cursor.searchId)
                    if (cursor.passback.isNotBlank()) add(Fields.Search.PASSBACK to cursor.passback)
                },
            )
            val offset = cursor?.offset ?: 0
            val signed = signWith(endpoint, mapOf("keyword" to keyword, "offset" to offset.toString()))
                .withSearchHeaders()
            val body = http.text(signed)
            val loaded = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, base.id) {
                Parsers.appSearchPage(body)
            }
            // 没有前进的 next_offset 不算还有下一页（防游标原地打转）
            val hasMore = loaded.hasMore && loaded.nextOffset > offset
            synchronized(searchLock) {
                searchCursors.remove(key)
                if (hasMore) {
                    searchCursors[key] = SearchCursor(
                        page = page,
                        offset = loaded.nextOffset,
                        searchId = loaded.searchId,
                        passback = loaded.passback,
                        updatedAt = clock(),
                    )
                    searchCursors.evictOldestUntil(SEARCH_SESSION_LIMIT)
                }
            }
            diagnostics.event(
                "search.results",
                mapOf(
                    "chars" to keyword.length,
                    "page" to page,
                    "items" to loaded.items.size,
                    "more" to hasMore,
                ),
            )
            SearchResult(items = loaded.items, page = page, hasMore = hasMore)
        }
    }

    // ---------- 联想 ----------

    override suspend fun suggest(keyword: String): List<Suggestion> {
        require(keyword.isNotBlank() && keyword.length <= 80) { "联想词无效" }
        // 联想是输入辅助：网络与解析失败静默降级为空列表，不打断输入。
        // App 联想端点要设备身份（走 withDevice）；输入框自带 400ms 防抖，这里不再节流。
        val suggestions = runCatchingIo {
            withDevice {
                val signed = signWith(Endpoints["appSuggest"], mapOf("keyword" to keyword)).withSearchHeaders()
                val raw = http.text(signed)
                diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "appSuggest") {
                    Parsers.appSuggestList(raw)
                }
            }
        }.getOrElse {
            diagnostics.stage(DiagnosticsPort.Stage.PARSE, false, "suggest ${it.javaClass.simpleName}")
            emptyList()
        }
        diagnostics.event("suggest.results", mapOf("chars" to keyword.length, "count" to suggestions.size))
        return suggestions
    }

    // ---------- 详情 ----------

    override suspend fun detail(seriesId: String): Detail = withDevice { loadDetail(seriesId) }

    private suspend fun loadDetail(seriesId: String): Detail {
        require(SeriesIds.ID.matches(seriesId)) { "剧集 id 无效：$seriesId" }
        // 全集顺序以服务端下发为准（本地不重排）；官网详情页 2026-10 起全网 404，不再回退。
        val signed = sign("detail", mapOf("seriesId" to seriesId))
        val raw = http.text(signed)
        val detail = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "detail") {
            val envelope = runCatching { JSONObject(raw) }.getOrElse { throw UpstreamError.Shape("body") }
            Envelopes.failure(envelope)?.let { throw it }
            val vd = envelope.optJSONObject(Fields.Envelope.DATA)?.optJSONObject(Fields.Detail.VIDEO_DATA)
                ?: throw UpstreamError.Shape("data.video_data")
            val vids = (vd.optJSONArray(Fields.Detail.VIDEO_LIST)?.objects() ?: emptyList())
                .map { it.optString(Fields.Detail.VID) }
                .filter { SeriesIds.ID.matches(it) }
                .distinct()
            if (vids.isEmpty()) throw UpstreamError.Shape("data.video_data.video_list")
            val title = vd.str(Fields.Detail.SERIES_TITLE).ifEmpty { vd.str(Fields.Detail.SERIES_NAME) }
            // 详情集数同时写进 badge 与 episodeCount：收藏详情的「更新」靠后者；
            // 只写 badge 会让并入季线的锚点季集数为 0，回退成「第九季第90集」这种错文案。
            val total = vd.optInt(Fields.Detail.EPISODE_CNT, 0).takeIf { it > 0 } ?: vids.size
            val series = Series(
                id = vd.str(Fields.Detail.SERIES_ID).ifEmpty { seriesId },
                title = title,
                cover = Parsers.cleanUrl(vd.str(Fields.Detail.SERIES_COVER)),
                intro = vd.str(Fields.Detail.SERIES_INTRO),
                badge = "全 $total 集",
                tags = Parsers.detailTags(vd),
                // 详情的 season_index 是权威季号（「分宗篇」这种标题不带季号的季也能定序）；
                // 没有时退回标题解析（老数据/单季剧）
                season = vd.optInt(Fields.Detail.SEASON_INDEX, 0).takeIf { it > 0 }
                    ?: SeasonKeys.seasonNumber(title),
                // 空 = 同 IP 作品：它不属于任何季线，季线并入时据此把它挡在外面
                albumId = vd.str(Fields.Detail.RELATED_ALBUM_ID),
                episodeCount = total,
            )
            Detail(series, vids.mapIndexed { index, vid -> Episode(vid, index) })
        }
        diagnostics.event("detail.loaded", mapOf("episodes" to detail.episodes.size, "season" to detail.series.season))
        return detail
    }

    // ---------- 季线 ----------

    override suspend fun seasons(seriesId: String, anchor: Series?): SeasonLine =
        // 端口只传 Series（无介质信息）：季线的介质不被任何消费方使用，传播链到 port 为止。
        withDevice { planCells(seriesId, anchor) }

    /**
     * plan 接口返回「相关作品」cell（show_type=547）：本系列全部季（第 2 季起）自带季标签与集数；
     * 锚点本尊不在卡片里（如分宗篇=第 1 季），按其**详情给的**季号并入。
     *
     * 并入的两个条件（缺一不可）：锚点有季号，且它属于某张专辑（`albumId` 非空）。
     * 同 IP 正传的详情没有 `related_album_id`、季号也是 0——把它并进来会被当成第 1 季，
     * 顶掉真正的分宗篇（2026-10-24 维护者点名的坑）。
     *
     * 搜索卡/旧收藏行的锚点没有 `albumId`，又不一定在相关作品里：先问一次详情补齐证据，
     * 失败静默（少一季比整页错误态好）。这是搜索聚合不缺锚点季的唯一保证。
     */
    private suspend fun planCells(seriesId: String, anchor: Series?): SeasonLine {
        require(SeriesIds.ID.matches(seriesId)) { "剧集 id 无效：$seriesId" }
        val signed = sign("seasonLine", mapOf("seriesId" to seriesId))
        val raw = http.text(signed)
        val entries = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "seasonLine") {
            val data = runCatching { JSONObject(raw).optJSONArray(Fields.Envelope.DATA) ?: JSONArray() }
                .getOrElse { throw UpstreamError.Shape("body") }
            Parsers.planCell(data).toMutableList()
        }
        // 搜索卡/旧收藏行没有 albumId：plan 的相关作品又不含锚点本尊，直接按
        // "有季号 + 专辑"并入会把锚点那一季丢掉（实测魏家缺 S9、万妖缺 S1、聚宝缺 S14）。
        val resolved = resolveAnchor(entries, anchor)
        if (resolved != null && entries.none { it.second.id == resolved.id } && resolved.isSeriesSeason) {
            entries += resolved.season to resolved
        }
        val line = SeasonLine(entries.sortedBy { it.first }.map { it.second })
        diagnostics.event("seasons.loaded", mapOf("seasons" to line.seasons.size))
        // 锚点不是本系列的一季（同 IP 正传）时，相关作品里只有第 2 季起：
        // 用一次搜索 + 一次详情把第 1 季补回来，否则这一页永远少一季（维护者实测）。
        val missingFirst = line.seasons.isNotEmpty() && line.seasons.none { it.season == 1 } &&
            (resolved == null || !resolved.isSeriesSeason)
        if (!missingFirst) return line
        val base = resolved?.let { SeasonKeys.seasonKey(it.title) }.orEmpty()
        if (base.isBlank()) return line
        val first = backfillFirstSeason(base, excludeId = seriesId) ?: return line
        return SeasonLine((line.seasons + first).sortedBy { it.season })
    }

    /**
     * 搜索卡锚点的详情证据：id → 详情补出的 `season_index` / `albumId`。
     *
     * 搜索聚合每搜一次，无 `albumId` 的锚点都要补一次详情；同一部剧反复搜/翻页时这条证据不变。
     * 缓存把"每部剧一次详情"压在会话内，避免搜索路径重复请求（B3）。
     * 不用 `LruCache`：这里只是十几条小对象，按最近使用淘汰即可。
     */
    private val anchorEvidence = LinkedHashMap<String, Series>()
    private val anchorEvidenceLock = Any()

    private fun anchorEvidenceOf(id: String): Series? = synchronized(anchorEvidenceLock) {
        anchorEvidence.remove(id)?.also { anchorEvidence[id] = it }
    }

    private fun rememberAnchorEvidence(id: String, series: Series) {
        synchronized(anchorEvidenceLock) {
            anchorEvidence.remove(id)
            anchorEvidence[id] = series
            anchorEvidence.evictOldestUntil(ANCHOR_EVIDENCE_LIMIT)
        }
    }

    /**
     * 锚点没有专辑证据、又不在 plan 的相关作品里时，问一次详情把 `season_index` / `albumId` 补齐。
     *
     * 失败静默：已经拿到的相关作品仍然可用，少一季比整页变错误态好。
     * 详情返回的 id 与请求不一致时不采信——宁可少一季，也不把别的剧并进来。
     */
    private suspend fun resolveAnchor(
        entries: List<Pair<Int, Series>>,
        anchor: Series?,
    ): Series? {
        if (anchor == null || anchor.albumId.isNotBlank()) return anchor
        if (entries.any { it.second.id == anchor.id }) return anchor
        if (!SeriesIds.ID.matches(anchor.id)) return anchor
        anchorEvidenceOf(anchor.id)?.let { return it }
        val detail = try {
            loadDetail(anchor.id)
        } catch (error: UpstreamError) {
            diagnostics.event("seasons.anchor_failed", mapOf("reason" to error.javaClass.simpleName))
            return anchor
        }
        if (detail.series.id != anchor.id) {
            diagnostics.event("seasons.anchor_mismatch", mapOf("requested" to anchor.id, "got" to detail.series.id))
            return anchor
        }
        rememberAnchorEvidence(anchor.id, detail.series)
        return detail.series
    }

    /** 锚点是不是某条季线的一季：有季号，且属于某张专辑（同 IP 作品两个条件都不满足）。 */
    private val Series.isSeriesSeason: Boolean get() = season > 0 && albumId.isNotBlank()

    /**
     * 找系列的第 1 季：按基名搜一次，取"标题只比基名长几个字、自己不带季号"的同名篇
     * （分宗篇这类），再用详情确认它确实 `season_index = 1` 且属于某张专辑。
     *
     * 这条兜底只在锚点是同 IP 作品、且季线缺第 1 季时才会走；失败静默，不影响已经拿到的季线。
     * 两个候选封顶：一次进页多三次请求已经是极限，不能为了补一季把页面拖成转圈。
     */
    private suspend fun backfillFirstSeason(base: String, excludeId: String): Series? {
        val page = runCatchingIo { search(base, ContentFilter.ALL, 1) }.getOrNull() ?: return null
        val candidates = page.items.asSequence()
            .filter { item ->
                item.id != excludeId && item.season == 0 &&
                    SeasonKeys.normalizeTitle(item.title).let { it.startsWith(base) && it.length - base.length in 1..4 }
            }
            .sortedByDescending { it.episodeCount }
            .take(MAX_FIRST_SEASON_CANDIDATES)
        for (candidate in candidates) {
            val detail = runCatchingIo { detail(candidate.id) }.getOrNull() ?: continue
            if (detail.series.season == 1 && detail.series.albumId.isNotBlank()) return detail.series
        }
        return null
    }

    // ---------- 取流 ----------

    /** 取流的状态与编排都在 [StreamResolver]；这里只负责"先确保有身份，再交给它"。 */
    override suspend fun stream(vid: String, maxHeight: Int): StreamInfo = withDevice {
        streams.stream(vid, maxHeight)
    }


    private companion object {
        /** 搜索翻页会话有效期：上游 search_id/passback 只在短时间内有效（旧仓库口径 5 分钟）。 */
        const val SEARCH_SESSION_TTL_MS = 300_000L

        /** 最多同时保留几条搜索会话：用户换关键词/片库就换一条，旧的丢掉即可。 */
        const val SEARCH_SESSION_LIMIT = 8

        /** 补第 1 季时最多试几个候选：一次进页多三次请求已经是极限，不能为了补一季把页面拖成转圈。 */
        const val MAX_FIRST_SEASON_CANDIDATES = 2

        /** 搜索卡锚点证据缓存上限：会话内同一部剧最多补一次详情。 */
        const val ANCHOR_EVIDENCE_LIMIT = 16
    }
}

/**
 * 标准库 runCatching 会把 CancellationException 一并捕获——取消不是失败，
 * 吞掉它会破坏结构化并发（调用方以为请求还在跑）。包 suspend 调用一律走这里。
 */
private inline fun <T> runCatchingIo(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
