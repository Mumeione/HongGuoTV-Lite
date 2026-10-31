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
import com.hongguotv.core.protocol.Fields
import com.hongguotv.core.protocol.FullSuiteSigner
import com.hongguotv.core.protocol.PlainSigner
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.core.protocol.SignerRegistry
import com.hongguotv.lite.data.diagnostics.stageTimed
import com.hongguotv.lite.data.diagnostics.stageTimedSuspend
import com.hongguotv.lite.data.http.HttpTransport
import com.hongguotv.lite.data.internal.evictOldestUntil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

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
    /** 配套画像的宿主作用域。null = 不跑（单测与探针默认），生产由 AppGraph 传主线程作用域。 */
    private val scope: CoroutineScope? = null,
    /** 前台判定：后台不新开搜索批（会话批由宿主生命周期驱动，不受此限）。 */
    private val isForeground: () -> Boolean = { true },
) : ContentPort {

    /**
     * 当前身份对应的签名器。身份可能在运行期被风控换新（[DeviceIdentitySource.renew]），
     * 所以不能像以前那样在构造时就固化一份。
     *
     * 初始只有无签名通道：官网搜索不依赖设备身份，注册完成前也能用；
     * 内容端点走 [withDevice]，`apply` 之后才有 FULL 签名器——不会拿内置黑名单身份签名。
     */
    @Volatile
    private var signers: SignerRegistry = SignerRegistry(listOf(PlainSigner()))

    @Volatile
    private var applied: DeviceSnapshot? = null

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
        // 握手组只围绕真实 player/v1：画像侧按当前播放目标判断，预取/探针不会触发
        beforePlayer = { vid -> portraits?.onStreamHandshakeBefore(vid) },
        afterPlayer = { vid -> portraits?.onStreamHandshakeAfter(vid) },
    )

    /** 配套画像：发出去就丢。没有作用域（单测/探针）时整块不启用。 */
    private val portraits = scope?.let {
        CompanionTraffic(
            http = http,
            // 走统一的签名入口：五段探针里 SIGN 只有一个打点位置
            sign = { endpoint, values, body ->
                diagnostics.stageTimed(DiagnosticsPort.Stage.SIGN, endpoint.id) {
                    signers.sign(endpoint, values, body)
                }
            },
            scope = it,
            diagnostics = diagnostics,
            isForeground = isForeground,
            clock = clock,
            // client_report 的信封要设备档案（channel/机型/版本/cdid）；读当前已装的这份，
            // 不传的话四条打点会在生产里被静默跳过（冷启批退化成 8 条）
            snapshot = { applied },
        )
    }

    init {
        // 启动时已有注册结果就先用上：首个请求不必等一次 ensure 的挂起
        devices.snapshot()?.let(::apply)
    }

    /** 换一份身份后重建签名器。内容端点与取流读的是同一个 [signers]。 */
    private fun apply(snapshot: DeviceSnapshot) {
        if (applied == snapshot) return
        applied = snapshot
        signers = SignerRegistry(
            listOf(
                FullSuiteSigner(
                    snapshot.identity,
                    snapshot.profile,
                    snapshot.cookies,
                    snapshot.cdid,
                    snapshot.klinkEgdi,
                ),
                PlainSigner(snapshot.profile),
            ),
        )
    }

    /**
     * 带设备注册的请求：先确保有身份，再执行。
     *
     * **只有平台明确要求换设备（263175 / 263176）才 renew 并重试一次**。空体与限流码都不换：
     * 前者是流量画像问题，一集一换只会把设备数刷起来；后者等几秒就好（退避在
     * [StreamResolver] 里）。换新本身还有冷却（见 `DeviceSession.renew`）。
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

    // 官网搜索请求统一节流（最少间隔 400ms）。Mutex 保证并发安全（旧实现靠 synchronized + sleep）。
    private val siteGate = Mutex()
    private var lastSiteAt = 0L

    // ---------- 搜索 ----------

    /**
     * 官网**搜索**请求统一节流（最少间隔 400ms）：翻页会连着打同一个 host。
     * 联想不走这里——输入框自带 400ms 防抖，再排队只会让候选更慢。
     * Mutex 保证并发安全。
     */
    private suspend fun fetchSite(request: SignedRequest): String = siteGate.withLock {
        val wait = lastSiteAt + SITE_INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        lastSiteAt = System.currentTimeMillis()
        http.text(request)
    }

    override suspend fun search(keyword: String, filter: ContentFilter, page: Int): SearchResult {
        require(keyword.isNotBlank() && keyword.length <= 80) { "搜索词无效" }
        require(page >= 1) { "页码从 1 起：$page" }
        // 记录真实搜索词：下次打开搜索页时 plan 的 search_histories 用它（官方同形状）
        trackSearch(keyword)
        // 官网服务端分页：一页固定 10 条（页面自己也是一页 10 条）。界面按两行 10 张一页翻，
        // 翻页就是换一个 page 参数——不再在客户端拼"整条季线"。
        val signed = sign("siteSearch", mapOf("keyword" to keyword, "page" to page.toString()))
        val body = fetchSite(signed)
        val loaded = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "siteSearch") {
            Parsers.siteSearchPage(body)
        }
        val cards = Parsers.valid(loaded.cards)
        val items = Parsers.filterType(cards, filter).map { it.series }
        diagnostics.event(
            "search.results",
            mapOf(
                "chars" to keyword.length,
                "page" to loaded.page,
                "items" to items.size,
                "pages" to loaded.totalPages,
            ),
        )
        return SearchResult(
            items = items,
            page = loaded.page,
            totalPages = loaded.totalPages,
            totalCount = loaded.totalCount,
            hasMore = loaded.hasMore,
        )
    }

    // ---------- 联想 ----------

    override suspend fun suggest(keyword: String): List<Suggestion> {
        require(keyword.isNotBlank() && keyword.length <= 80) { "联想词无效" }
        // 搜索批画像（方案 B）：官方打开搜索页就是 plan + cue 两连发（plan 先，7 组样本里 6 组
        // 如此；"猜你想搜"与四个热榜的数据都在 plan 响应里）。这里以联想首帧为"打开搜索页"
        // 的信号，每会话一次。
        portraits?.onSearchOpened(searchTerms.toList())
        // 联想是输入辅助：网络与解析失败静默降级为空列表，不打断输入。
        // 端点换成官网的联想词接口（免签名、免设备注册），与搜索同一个来源。
        val signed = sign("suggest", mapOf("keyword" to keyword))
        // 联想不节流：输入框有 400ms 防抖，逐字都排队反而会拖慢候选
        val raw = runCatchingIo { http.text(signed) }.getOrElse { return emptyList() }
        val suggestions = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "suggest") {
            runCatching { Parsers.suggestList(raw) }.getOrElse {
                diagnostics.stage(DiagnosticsPort.Stage.PARSE, false, "suggest ${it.javaClass.simpleName}")
                emptyList()
            }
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
        // 批量取流要"当前 + 后续两集"：顺序表只有详情有这个信息，落在这里给 stream 用
        streams.rememberOrder(detail.series.id, detail.episodes.map { it.vid })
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

    /**
     * 启动画像：由组装层在启动时调一次。
     *
     * suspend 是因为它必须先 [DeviceIdentitySource.ensure] 把身份装进签名器——
     * 构造时的快照可能为空（全新安装），那时 [signers] 只有无签名通道，
     * 会话批的四个 full 端点全会静默失败。
     */
    suspend fun startPortraits() {
        if (portraits == null) return
        apply(devices.ensure())
        portraits.onStartup()
    }

    /**
     * 退后台收口：发一条 ug_session_duration(force) 后画像停手，直到下次前台会话。
     * 由组装层在宿主 `onPause` 时调用（"后台不跑 tick"铁律的配套面）。
     */
    fun stopPortraits() {
        portraits?.onBackground()
    }

    // ---------- 播放期上报（播放状态机 → 画像的数据桥） ----------

    /**
     * 进了播放页、取流请求就要发出。换集也走这里：同一播放会话沿用 uuid，
     * 画像侧只更新"现在看的是哪一集"。[vid] 是集标识，[vidIndex]/[seasonIndex]
     * 用于起播标记的 update_datas/books；协议组装全在 data 层。
     */
    fun onPlaybackPageEntered(seriesId: String, vid: String, vidIndex: Int, seasonIndex: Int) {
        portraits?.onPlaybackPageEntered(seriesId, vid, vidIndex, seasonIndex)
    }

    /** 起播成功（首帧）：[episodeDurationSec] 是引擎给的集时长秒，拿不到传 0。 */
    fun onPlaybackStarted(vid: String, episodeDurationSec: Int) {
        portraits?.onPlaybackStarted(vid, episodeDurationSec)
    }

    /** 停播（退后台/离开播放页）：播放期上报停手。 */
    fun onPlaybackStopped() {
        portraits?.onPlaybackStopped()
    }

    /** 本进程的真实搜索词（最新在尾，去重，上限 [SEARCH_HISTORY_MAX]）。 */
    private val searchTerms = ArrayDeque<String>()

    /** 快照"本次之前的词"再落本次：首搜历史为空数组，重复搜索保留旧词。 */
    private fun trackSearch(term: String): List<String> = synchronized(searchTerms) {
        val history = searchTerms.toList()
        searchTerms.remove(term)
        searchTerms.addLast(term)
        while (searchTerms.size > SEARCH_HISTORY_MAX) searchTerms.removeFirst()
        history
    }

    /** 取流的状态与编排都在 [StreamResolver]；这里只负责"先确保有身份，再交给它"。 */
    override suspend fun stream(vid: String, maxHeight: Int): StreamInfo = withDevice {
        streams.stream(vid, maxHeight)
    }


    private companion object {
        /** 官网请求最少间隔：补搜多季时限流的实测安全值（旧行为）。 */
        const val SITE_INTERVAL_MS = 400L

        /** 搜索历史进画像的上限：官方 search_histories 也是近几条，不是全量。 */
        const val SEARCH_HISTORY_MAX = 5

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
