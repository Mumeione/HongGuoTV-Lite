package com.hongguotv.lite.data.content

import com.hongguotv.core.model.SeriesIds
import com.hongguotv.core.model.StreamInfo
import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.port.VideoCodec
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.Fields
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.MediaCrypto
import com.hongguotv.core.protocol.MultiVideoRequest
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.core.usecase.StreamRetry
import com.hongguotv.lite.data.diagnostics.stageTimed
import com.hongguotv.lite.data.diagnostics.stageTimedSuspend
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * 取流：批量端点优先，端点级失败回退旧的单 vid 端点。
 *
 * 单独成类是因为它自己带四份状态（结果缓存 / 分集顺序 / 连续失败数 / 停用截止），
 * 而 [ContentRepository] 的其余部分（搜索、详情、季线）都是无状态映射；混在一起时
 * 改取流总要碰同一个文件里的无关代码。
 *
 * 回退只认**端点级**问题：结构变了、HTTP 错、连不通。风控（空体 / 风控码）是设备被拦，
 * 换端点拿不到不同的结果；解密失败是内容本身，同样不换。网络抖动只影响这一次，
 * 不计入"端点坏了"的连续次数——否则电视 Wi-Fi 抖两下就要在旧端点上待十分钟。
 */
internal class StreamResolver(
    private val http: HttpTransport,
    /** 端点 → 已签名请求。身份会在运行期被换新，所以传函数而不是快照。 */
    private val sign: (Endpoint, Map<String, String>, ByteArray?) -> SignedRequest,
    private val decoders: DecoderCapabilities,
    /** 第二跳（无签名 GET）要带的 UA：与注册档案同源，不能从平板切回手机。 */
    private val userAgent: () -> String? = { null },
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * 真实 player/v1 请求前后的握手组（画像侧）。[beforePlayer] 是挂起函数：它返回时
     * 前置握手已经发完，player 才出发，顺序由同一条队列保证；[afterPlayer] 只入队不阻塞解析。
     */
    private val beforePlayer: suspend (String) -> Unit = {},
    private val afterPlayer: (String) -> Unit = {},
) {

    private data class StreamKey(val vid: String, val maxHeight: Int)

    private data class CachedStream(val info: StreamInfo, val expiresAt: Long)

    /** 取流结果缓存。只存"同批里带回来的其它集"，当前请求的那一集不进缓存。 */
    private val cache = LinkedHashMap<StreamKey, CachedStream>()

    /** 最近几部剧的分集顺序：批量请求靠它凑"当前 + 后续两集"。 */
    private val orders = LinkedHashMap<String, List<String>>()

    @Volatile
    private var failures = 0

    @Volatile
    private var disabledUntil = 0L

    /** 详情解析完把顺序表交进来（批量凑集只有这一个来源）。 */
    fun rememberOrder(seriesId: String, vids: List<String>) {
        if (vids.isEmpty()) return
        synchronized(orders) {
            orders.remove(seriesId)
            orders[seriesId] = vids
            while (orders.size > EPISODE_ORDER_LIMIT) {
                val eldest = orders.keys.firstOrNull() ?: break
                orders.remove(eldest)
            }
        }
    }

    suspend fun stream(vid: String, maxHeight: Int): StreamInfo {
        require(SeriesIds.ID.matches(vid)) { "剧集 id 无效：$vid" }
        cached(vid, maxHeight)?.let {
            diagnostics.event("stream.cache_hit", mapOf("height" to maxHeight))
            return it
        }
        if (clock() < disabledUntil) return legacy(vid, maxHeight)
        return try {
            multi(vid, maxHeight).also { failures = 0 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: UpstreamError) {
            if (!isEndpointTrouble(error)) {
                // 风控要能从日志里认出来：空体没有 code，风控码有
                diagnostics.event(
                    "stream.multi_risk",
                    mapOf("reason" to error.javaClass.simpleName, "code" to (error as? UpstreamError.RiskControl)?.code),
                )
                throw error
            }
            if (error !is UpstreamError.Network) failures++
            diagnostics.event(
                "stream.multi_failed",
                mapOf("reason" to error.javaClass.simpleName, "streak" to failures),
            )
            if (failures >= STICKY_FAILURES) {
                disabledUntil = clock() + STICKY_MS
                diagnostics.event("stream.multi_disabled", mapOf("ms" to STICKY_MS))
            }
            legacy(vid, maxHeight)
        }
    }

    /** 端点级问题才回退；429 是限流（退避后仍失败也不该换端点）。 */
    private fun isEndpointTrouble(error: UpstreamError): Boolean = when (error) {
        is UpstreamError.Shape, is UpstreamError.Network -> true
        is UpstreamError.HttpStatus -> !StreamRetry.isRateLimited(error.code)
        else -> false
    }

    /**
     * 批量端点：当前 vid + 顺序表里的后续两集一次取回（凑不出就只发自己）。
     * 响应里其它集能直接解析的一并进缓存——片尾预取因此不必再发一次签名请求。
     */
    private suspend fun multi(vid: String, maxHeight: Int): StreamInfo {
        val batch = batchFor(vid)
        val scene = MultiVideoRequest.SCENE_PLAYER
        // 官方取流是一个握手组（2026-10-31 record 844/845 → 882 → 885/886/891）：
        // 前置两发先发完再让 player 出去；后置三发在 player 返回后立刻入队。
        beforePlayer(vid)
        val envelope = fetchEnvelope(
            MultiVideoRequest.endpointId(scene),
            emptyMap(),
            MultiVideoRequest.body(batch, scene),
        )
        afterPlayer(vid)
        val data = envelope.optJSONObject(Fields.Envelope.DATA) ?: throw UpstreamError.Shape("data")
        val entry = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "stream.multi") {
            Parsers.multiEntry(data, vid)
        }
        val info = parseEntry(entry, maxHeight, diagnostics)
        diagnostics.event("stream.multi_ok", mapOf("buckets" to data.length(), "batch" to batch.size))
        warmBatch(data, maxHeight, skip = vid)
        return info
    }

    /** 主 host 连不通时换备源重签一次；HTTP 错不换（换 host 解决不了端点语义问题）。 */
    private suspend fun fetchEnvelope(
        endpointId: String,
        values: Map<String, String>,
        body: ByteArray?,
    ): JSONObject {
        val endpoint = Endpoints[endpointId]
        // 主备共用一份退避预算：换 host 不等于重新获得 10 秒
        val budget = RetryBudget()
        return try {
            sendWithRetry(sign(endpoint, values, body), endpointId, budget)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (network: UpstreamError.Network) {
            val alternate = endpoint.onFallbackHost() ?: throw network
            diagnostics.event("stream.host_fallback", mapOf("endpoint" to endpointId))
            sendWithRetry(sign(alternate, values, body), endpointId, budget)
        }
    }

    /**
     * 发一次并处理信封里的失败码：限流时**原样重发同一份已签名请求**。
     *
     * 签名与时间戳都不重算——重算出来的 URL 与客户端声称的时间会对不上，
     * 在上游看来反而更像异常客户端；这也是"退避总窗只有 10 秒"的原因。
     */
    private suspend fun sendWithRetry(
        request: SignedRequest,
        endpointId: String,
        budget: RetryBudget,
    ): JSONObject {
        while (true) {
            val raw = try {
                http.text(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (status: UpstreamError.HttpStatus) {
                val wait = StreamRetry.httpDelayMs(status.code, budget.attempts) ?: throw status
                if (!pause(wait, budget, endpointId, status.code)) throw status
                continue
            }
            val envelope = runCatching { JSONObject(raw) }.getOrElse { throw UpstreamError.Shape("body") }
            val failure = Envelopes.failure(envelope) ?: return envelope
            val wait = StreamRetry.delayMs(failure, budget.attempts) ?: throw failure
            if (!pause(wait, budget, endpointId, failure.code)) throw failure
        }
    }

    /** 记一条诊断、扣预算、睡。预算不够返回 false，由调用方抛出**原来的**失败。 */
    private suspend fun pause(wait: Long, budget: RetryBudget, endpointId: String, code: Int): Boolean {
        if (!budget.spend(wait, StreamRetry.WINDOW_MS)) return false
        diagnostics.event(
            "stream.retry_wait",
            mapOf("endpoint" to endpointId, "ms" to wait, "code" to code, "attempt" to budget.attempts),
        )
        delay(wait)
        return true
    }

    /** 原地重试的预算：只累加"计划等待"，跨主备 host 共享。 */
    private class RetryBudget {
        var spent = 0L
            private set
        var attempts = 0
            private set

        /** 记下一次等待；超出总窗返回 false（调用方据此上抛原失败）。 */
        fun spend(wait: Long, windowMs: Long): Boolean {
            if (spent + wait > windowMs) return false
            spent += wait
            attempts++
            return true
        }
    }

    /**
     * 桶 → 流信息。桶内自带 `video_list` 时直接用它（批量端点就是这样），
     * 没有时才走 `fallback_api` 二跳；只有 `dynamic_video_list` 的 DASH 形态单独报出来。
     */
    private suspend fun parseEntry(entry: JSONObject, maxHeight: Int, diag: DiagnosticsPort): StreamInfo {
        val model = Parsers.videoModel(entry)
        val rows = Parsers.qualityRowsFromInfo(model)
        if (rows.isNotEmpty()) return toStreamInfo(model, rows, maxHeight, diag)
        if (Parsers.isDashOnly(model)) throw dashUnsupported(diag)
        val info = secondHop(entry)
        val fallbackRows = Parsers.qualityRowsFromInfo(info)
        if (fallbackRows.isEmpty()) {
            if (Parsers.isDashOnly(info)) throw dashUnsupported(diag)
            throw UpstreamError.Shape(Fields.Stream.VIDEO_LIST)
        }
        return toStreamInfo(info, fallbackRows, maxHeight, diag)
    }

    private fun dashUnsupported(diag: DiagnosticsPort): UpstreamError {
        diag.event("stream.dash_unsupported", emptyMap())
        return UpstreamError.Shape(Fields.Stream.DYNAMIC_VIDEO_LIST)
    }

    /** 第二跳是无签名 GET；UA 仍用注册档案那份，不能从平板切回手机。 */
    private suspend fun secondHop(entry: JSONObject): JSONObject {
        val fallback = Parsers.fallbackUrl(entry)
        val headers = userAgent()?.let { mapOf("User-Agent" to it) }.orEmpty()
        return diagnostics.stageTimedSuspend(DiagnosticsPort.Stage.RESOLVE, "stream.fallback") {
            runCatching {
                JSONObject(http.text(SignedRequest(HttpMethod.GET, fallback, headers, null)))
                    .optJSONObject(Fields.Stream.VIDEO_INFO)?.optJSONObject(Fields.Envelope.DATA)
            }.getOrNull() ?: throw UpstreamError.Shape("video_info.data")
        }
    }

    /**
     * 旧的单 vid 端点：批量端点粘住后的回退路径，**保持 1.0.3 的行为**（单次请求、不重试、不换 host）。
     * 批量端点刚失败时再打一串重发请求，只会把限流弄得更糟。
     */
    private suspend fun legacy(vid: String, maxHeight: Int): StreamInfo {
        val raw = http.text(sign(Endpoints["videoModel"], mapOf("vid" to vid), null))
        val entry = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "stream.model") {
            val envelope = runCatching { JSONObject(raw) }.getOrElse { throw UpstreamError.Shape("body") }
            Envelopes.failure(envelope)?.let { throw it }
            envelope.optJSONObject(Fields.Envelope.DATA) ?: throw UpstreamError.Shape("data")
        }
        return parseEntry(entry, maxHeight, diagnostics)
    }

    /** 一档都不落的解析尾巴：编码过滤、选档、地址解密、内容密钥。 */
    private fun toStreamInfo(
        info: JSONObject,
        rows: List<QualityRow>,
        maxHeight: Int,
        diag: DiagnosticsPort,
    ): StreamInfo {
        val unknownCodecs = rows.map { it.codecType }.distinct().filter { Parsers.videoCodec(it) == null }
        if (unknownCodecs.isNotEmpty()) {
            diag.event(
                "stream.codec_unknown",
                mapOf("types" to unknownCodecs.joinToString(",") { it.ifBlank { "(missing)" } }),
            )
        }
        val pick = pickQuality(rows, maxHeight)
        val selected = pick.row
        val item = selected.json
        var url = Parsers.cleanUrl(item.str(Fields.Stream.MAIN_URL))
        val seed = info.str(Fields.Stream.KEY_SEED)
        if (seed.isNotEmpty()) {
            url = diag.stageTimed(DiagnosticsPort.Stage.DECRYPT, "stream.url") {
                runCatching { MediaCrypto.decryptUrl(url, seed) }.getOrElse { throw UpstreamError.Decrypt("url") }
            }
        }
        diag.stageTimed(DiagnosticsPort.Stage.PARSE, "stream.mainUrl") {
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw UpstreamError.Shape("main_url")
        }
        val key = item.str(Fields.Stream.SPADE_A).takeIf { it.isNotEmpty() }?.let { seedValue ->
            diag.stageTimed(DiagnosticsPort.Stage.DECRYPT, "stream.key") {
                runCatching { MediaCrypto.deriveKey(seedValue) }.getOrElse { throw UpstreamError.Decrypt("key") }
            }
        }
        // 一个支持档都没有：退回整张表的最低档，并把原因留给诊断（能不能解由播放器最终判定）
        if (pick.codecUnsupported) {
            diag.event(
                "stream.codec_unsupported",
                mapOf(
                    "available" to rows.map { it.codecType }.distinct().joinToString(","),
                    "height" to selected.height,
                ),
            )
        }
        diag.event(
            "stream.selected",
            mapOf(
                "height" to selected.height,
                "fellBack" to pick.overLimit,
                "encrypted" to (key != null),
                "qualities" to rows.size,
            ),
        )
        return StreamInfo(
            url = url,
            key = key,
            height = selected.height.takeIf { it > 0 },
            fellBack = pick.overLimit,
        )
    }

    private data class QualityPick(
        val row: QualityRow,
        /** 所有可选档位都超出 [maxHeight]：这是"兼容资源"。 */
        val overLimit: Boolean,
        /** 没有任何已知档位的编码被设备支持，只能退回最低档碰运气。 */
        val codecUnsupported: Boolean,
    )

    /**
     * 选档：先过滤设备解不了的已知编码，再取不超过上限的最高档（同高度 AVC 优先）。
     * 已知编码一档都不可用时才试**未知编码**——上游新增编码默认放行，但不能盖掉已知能解的档；
     * 连未知档也没有才退回整张表的最低档，并让调用方记"编码不受支持"。
     */
    private fun pickQuality(rows: List<QualityRow>, maxHeight: Int): QualityPick {
        val supported = rows.filter { it.codec?.let(decoders::supports) == true }
        val unknown = rows.filter { it.codec == null }
        pickWithin(supported, maxHeight)?.let { return QualityPick(it, overLimit = false, codecUnsupported = false) }
        pickWithin(unknown, maxHeight)?.let { return QualityPick(it, overLimit = false, codecUnsupported = false) }
        supported.lastOrNull()?.let { return QualityPick(pickLowest(supported), overLimit = true, codecUnsupported = false) }
        unknown.lastOrNull()?.let { return QualityPick(pickLowest(unknown), overLimit = true, codecUnsupported = false) }
        val lowest = pickLowest(rows)
        return QualityPick(lowest, overLimit = lowest.height > maxHeight, codecUnsupported = true)
    }

    /** 候选里取不超过上限的最高档；同高度 AVC 优先（AVC 的兼容性最好）。 */
    private fun pickWithin(rows: List<QualityRow>, maxHeight: Int): QualityRow? {
        val within = rows.filter { it.height <= maxHeight }
        if (within.isEmpty()) return null
        return preferAvcAt(within.first().height, within)
    }

    /** 候选里取最低档；同高度同样优先 AVC，不能按 JSON key 顺序碰运气。 */
    private fun pickLowest(rows: List<QualityRow>): QualityRow = preferAvcAt(rows.last().height, rows)

    private fun preferAvcAt(height: Int, rows: List<QualityRow>): QualityRow {
        val sameHeight = rows.filter { it.height == height }
        return sameHeight.firstOrNull { it.codec == VideoCodec.AVC } ?: sameHeight.first()
    }

    private val QualityRow.codec: VideoCodec? get() = Parsers.videoCodec(codecType)

    // ---------- 缓存与凑集 ----------

    /**
     * 同批里的其它集直接解析进缓存；需要二跳的跳过（留给真请求），并记一条 partial，
     * 免得"预取没合并"这件事在日志里看不出来。
     */
    private fun warmBatch(data: JSONObject, maxHeight: Int, skip: String) {
        var cached = 0
        var skipped = 0
        data.keys().forEach { other ->
            if (other == skip) return@forEach
            if (cached(other, maxHeight) != null) return@forEach
            val entry = data.optJSONObject(other) ?: return@forEach
            val model = runCatching { Parsers.videoModel(entry) }.getOrNull() ?: return@forEach
            val rows = Parsers.qualityRowsFromInfo(model)
            if (rows.isEmpty()) {
                skipped++
                return@forEach
            }
            val info = runCatching { toStreamInfo(model, rows, maxHeight, SilentDiagnostics) }.getOrNull()
                ?: return@forEach
            put(other, maxHeight, info, expireAt(entry))
            cached++
        }
        if (cached > 0) diagnostics.event("stream.batch_ready", mapOf("cached" to cached))
        if (skipped > 0) diagnostics.event("stream.batch_partial", mapOf("skipped" to skipped))
    }

    /** 缓存的硬上限是「5 分钟」与「桶级 expire_time」取小：地址过期的风险不由 TTL 独自承担。 */
    private fun expireAt(entry: JSONObject): Long {
        val expireSeconds = entry.optLong(Fields.Stream.EXPIRE_TIME, 0L)
        val upper = clock() + STREAM_CACHE_MS
        return if (expireSeconds <= 0L) upper else minOf(upper, expireSeconds * 1000)
    }

    private fun cached(vid: String, maxHeight: Int): StreamInfo? = synchronized(cache) {
        val key = StreamKey(vid, maxHeight)
        val hit = cache.remove(key) ?: return null
        if (hit.expiresAt <= clock()) return null
        cache[key] = hit
        hit.info
    }

    private fun put(vid: String, maxHeight: Int, info: StreamInfo, expiresAt: Long) {
        synchronized(cache) {
            cache[StreamKey(vid, maxHeight)] = CachedStream(info, expiresAt)
            while (cache.size > STREAM_CACHE_LIMIT) {
                val eldest = cache.keys.firstOrNull() ?: break
                cache.remove(eldest)
            }
        }
    }

    private fun seriesContaining(vid: String): String? =
        orders.entries.firstOrNull { vid in it.value }?.key

    private fun batchFor(vid: String): List<String> = synchronized(orders) {
        val order = seriesContaining(vid)?.let(orders::get) ?: return listOf(vid)
        val at = order.indexOf(vid)
        order.subList(at, minOf(at + BATCH_SIZE, order.size)).toList()
    }

    private companion object {
        /** 批量取流一次带几集：官方样本是"当前 + 后续"，最多 3 个（含自己）。 */
        const val BATCH_SIZE = 3

        /** 缓存时长上限。上游地址本身约 6 小时有效，这里只是"预取到播放"的过渡窗口。 */
        const val STREAM_CACHE_MS = 5 * 60 * 1000L

        /** 缓存最多几条：一集一条，够覆盖片尾预取的两三集。 */
        const val STREAM_CACHE_LIMIT = 8

        /** 记住最近几部剧的分集顺序（切来切去时不必重新进详情）。 */
        const val EPISODE_ORDER_LIMIT = 3

        /** 连续几次端点级失败后回退并粘住旧端点；网络抖动不计入。 */
        const val STICKY_FAILURES = 2

        /** 粘住时长：够走完一次真机排查，又不至于把故障状态带过整个会话。 */
        const val STICKY_MS = 10 * 60 * 1000L
    }
}
