package com.hongguotv.lite.data.probe

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.MediaStream
import com.hongguotv.core.protocol.MultiVideoRequest
import com.hongguotv.core.protocol.PlaybackV5Signer
import com.hongguotv.lite.data.content.ContentRepository
import com.hongguotv.lite.data.content.DeviceSession
import com.hongguotv.lite.data.http.OkHttpTransport
import com.hongguotv.lite.data.library.ValidatingMemoryStore
import com.hongguotv.lite.data.media.HttpRangeReader
import com.hongguotv.lite.data.media.StreamTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 真网探针（V5 签名重建验收用）。**默认跳过**，只在手动确认时跑：
 *
 * ```sh
 * HGTV_PROBE=1 ./gradlew :data:testDebugUnitTest --tests '*V5StreamProbe*' --info --console=plain
 * ```
 *
 * 依次验证：匿名注册 → 直签一条 V5 播放请求（不经过 ContentRepository，单看服务端是否接受签名）
 * → `ContentRepository.stream` 拿到流与密钥 → 媒体读 1024 字节。任何一段失败先看是哪段。
 */
class V5StreamProbe {

    @Test
    fun probe() {
        assumeTrue("设置 HGTV_PROBE=1 才跑真网探针", System.getenv("HGTV_PROBE") == "1")
        runBlocking {
            val diagnostics = PrintingDiagnostics()
            val transport = OkHttpTransport(diagnostics = diagnostics)
            // 内存 store：每次探针注册一台新设备，不污染真机落盘
            val devices = DeviceSession(ValidatingMemoryStore(), transport, diagnostics)
            val snapshot = devices.ensure()
            println("  profile=${snapshot.profile.model} channel=${snapshot.profile.channel} " +
                "app=${snapshot.profile.packageName}/${snapshot.profile.versionCode}")

            val content = ContentRepository(
                http = transport,
                devices = devices,
                decoders = DecoderCapabilities { true },
                diagnostics = diagnostics,
            )

            // 1) 搜「万妖图录传」拿一部已上线剧 → 详情拿第一集 vid。
            //    搜索走 App 内接口（要设备身份）；失败时退回本地样本里的真实 series id 再试详情。
            val found = runCatching { content.search("万妖图录传", ContentFilter.ALL) }.getOrNull()
            val searchIds = found?.items?.filter { it.released }?.map { it.id }.orEmpty()
            val fallbackIds = listOf(
                "7689342243148139582", "7696063528179878937", "7686103003983531032", "7658596289956826136",
            )
            var anchorId: String? = null
            var detail: com.hongguotv.core.model.Detail? = null
            for (id in searchIds + fallbackIds) {
                val d = runCatching { content.detail(id) }.getOrNull()
                if (d != null && d.episodes.isNotEmpty()) {
                    anchorId = id
                    detail = d
                    break
                }
            }
            val candidateId = anchorId ?: run {
                println("[DETAIL] 全部候选都没有分集，探针结束")
                return@runBlocking
            }
            val detailOk = detail!!
            val vid = detailOk.episodes.first().vid
            println("[DETAIL] ${detailOk.series.title} episodes=${detailOk.episodes.size} firstVid=$vid")

            // 2) 直接签一条 V5 播放请求（绕开 ContentRepository 的内部重试/换设备）
            val signer = PlaybackV5Signer(snapshot.identity, snapshot.profile, snapshot.cookies, snapshot.cdid)
            val signed = signer.signWithBody(
                com.hongguotv.core.protocol.Endpoints["videoMultiPlayer"],
                emptyMap(),
                MultiVideoRequest.body(vid),
            )
            println("[V5.DIRECT] url=${signed.url.substringBefore('?')} headers=${signed.headers.keys}")
            val startedDirect = System.nanoTime()
            runCatching { transport.text(signed) }
                .onSuccess { raw -> println("[V5.DIRECT] ok ${(System.nanoTime() - startedDirect) / 1_000_000}ms bytes=${raw.length}") }
                .onFailure { e -> println("[V5.DIRECT] FAIL ${e::class.java.simpleName} ${e.message}") }

            // 3) 走 ContentRepository.stream（含空体重试/换设备）
            val stream = runCatching { content.stream(vid, maxHeight = 1080) }.getOrNull()
            if (stream == null) {
                println("[STREAM] FAIL（见上方诊断）")
            } else {
                println("[STREAM] ok height=${stream.height} fellBack=${stream.fellBack} key=${stream.key != null}")
                println("  host=${stream.url.substringAfter("://").substringBefore('/')}")

                // 4) 媒体层：解析 CENC 索引 + 读 1024 字节
                val fixed = object : com.hongguotv.core.port.ContentPort by content {
                    override suspend fun stream(vid: String, maxHeight: Int) = stream
                }
                val media = StreamTransport(
                    content = fixed,
                    readerFor = { url -> HttpRangeReader(OkHttpTransport.defaultClient(), url) },
                    diagnostics = diagnostics,
                )
                val opened = runCatching { media.open(vid, 1080) }.getOrNull()
                if (opened == null) {
                    println("[MEDIA] FAIL")
                } else {
                    val head = runCatching { opened.read(0, 1024) }.getOrNull()
                    println("[MEDIA] length=${opened.length} read=${head?.size}")
                    opened.close()
                }
            }

            // 5) 通用端点 V5 签名是否也被接受：详情/季线各打一次，并打出非空证据
            val detailAgain = runCatching { content.detail(candidateId) }
            println("[DETAIL.V5] ok=${detailAgain.isSuccess} episodes=${detailAgain.getOrNull()?.episodes?.size}")
            val seasons = runCatching { content.seasons(candidateId, detailOk.series) }
            println("[SEASONS.V5] ok=${seasons.isSuccess} seasons=${seasons.getOrNull()?.seasons?.size}")
            // 再取一集（换设备/重试链路跑一遍）
            detailOk.episodes.getOrNull(1)?.let { second ->
                val again = runCatching { content.stream(second.vid, maxHeight = 1080) }.getOrNull()
                println("[STREAM#2] ${again?.let { "${it.height}p" } ?: "FAIL"}")
            }
        }
    }

    private class PrintingDiagnostics : DiagnosticsPort {
        override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) {
            println("    [${stage.name}] ${if (ok) "ok" else "FAIL"} $detail")
        }

        override fun event(name: String, fields: Map<String, Any?>) {
            println("    [EVENT] $name ${fields.entries.joinToString(" ") { (k, v) -> "$k=$v" }}")
        }
    }
}
