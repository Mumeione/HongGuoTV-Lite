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
     * 空体换设备：丢弃当前身份并注册下一套档案（成功后 ContentRepository 会刷新签名器）。
     * 返回 false = 没换成（注册被退避挡住/失败），调用方按空体失败上抛。
     */
    private val renewDevice: suspend (String) -> Boolean = { false },
) {

    /**
     * 取流主路（V5，单 vid）：同上设备连续两次 200 空体才换设备，换最多 2 台；
     * 其它错误按原分类上抛（限流由 [sendWithRetry] 退避、网络失败换备源一次）。
     *
     * 这里不再有批量凑集/结果缓存/旧端点回退：V5 一次只发当前一集，每集一条请求；
     * 片尾预取由 [EpisodePrefetcher] 独立调用本方法完成。
     */
    suspend fun stream(vid: String, maxHeight: Int): StreamInfo {
        require(SeriesIds.ID.matches(vid)) { "剧集 id 无效：$vid" }
        var resets = 0
        while (true) {
            var lastEmpty: UpstreamError.EmptyBody? = null
            for (attempt in 0 until SAME_DEVICE_ATTEMPTS) {
                if (attempt > 0) delay(RETRY_DELAY_MS)
                try {
                    return fetch(vid, maxHeight)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (empty: UpstreamError.EmptyBody) {
                    lastEmpty = empty
                    diagnostics.event("stream.empty", mapOf("attempt" to attempt + 1, "resets" to resets))
                }
            }
            if (resets >= MAX_DEVICE_RESETS) throw lastEmpty!!
            resets++
            if (!renewDevice("playback-empty")) throw lastEmpty!!
            diagnostics.event("stream.device_reset", mapOf("reset" to resets))
        }
    }

    /** 发一次 V5 取流（主 host 连不通时换备源重签一次；HTTP 错不换）。 */
    private suspend fun fetch(vid: String, maxHeight: Int): StreamInfo {
        val endpoint = Endpoints[MultiVideoRequest.endpointId(MultiVideoRequest.SCENE_PLAYER)]
        val body = MultiVideoRequest.body(vid)
        // 主备共用一份退避预算：换 host 不等于重新获得 10 秒
        val budget = RetryBudget()
        val envelope = try {
            sendWithRetry(sign(endpoint, emptyMap(), body), endpoint.id, budget)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (network: UpstreamError.Network) {
            val alternate = endpoint.onFallbackHost() ?: throw network
            diagnostics.event("stream.host_fallback", mapOf("endpoint" to endpoint.id))
            sendWithRetry(sign(alternate, emptyMap(), body), endpoint.id, budget)
        }
        val data = envelope.optJSONObject(Fields.Envelope.DATA) ?: throw UpstreamError.Shape("data")
        val entry = diagnostics.stageTimed(DiagnosticsPort.Stage.PARSE, "stream.multi") {
            Parsers.multiEntry(data, vid)
        }
        return parseEntry(entry, maxHeight, diagnostics)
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

    private companion object {
        /** 同一设备连续两次 200 空体才换设备（openhongguo ResolvePlayback：2 次尝试、间隔 300ms）。 */
        const val SAME_DEVICE_ATTEMPTS = 2

        /** 同设备两次尝试之间的间隔（openhongguo media.go：sleep 300ms）。 */
        const val RETRY_DELAY_MS = 300L

        /** 一次取流最多换 2 台设备（openhongguo Options.DeviceResets 默认 2）。 */
        const val MAX_DEVICE_RESETS = 2
    }
}
