package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import com.hongguotv.lite.data.http.OkHttpTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith

/**
 * 五段探针的接线测试：**只断言"打没打点、成败标没标对"**，不测日志格式。
 *
 * 这里刻意不 mock 日志：生产实现 `LogcatDiagnostics` 依赖 `android.util.Log`，
 * JVM 单测里没有它；探针只认 [DiagnosticsPort] 这个接缝。
 */
class DiagnosticsPipelineTest {

    private class Recording : DiagnosticsPort {
        val stages = mutableListOf<Triple<DiagnosticsPort.Stage, Boolean, String>>()
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()

        override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) {
            stages += Triple(stage, ok, detail)
        }

        override fun event(name: String, fields: Map<String, Any?>) {
            events += name to fields
        }

        fun has(stage: DiagnosticsPort.Stage, ok: Boolean): Boolean =
            stages.any { it.first == stage && it.second == ok }
    }

    private class FakeTransport(private val respond: (SignedRequest) -> String) : HttpTransport {
        override suspend fun text(request: SignedRequest): String = respond(request)
    }

    private fun repository(
        record: Recording,
        decoders: DecoderCapabilities = DecoderCapabilities { true },
        respond: (SignedRequest) -> String,
    ): ContentRepository =
        ContentRepository(
            http = FakeTransport(respond),
            devices = FixedDeviceIdentity(
                DeviceSnapshot(DeviceIdentity("7123456789012345678", "8123456789012345678"), DeviceProfile.DEFAULT),
            ),
            decoders = decoders,
            diagnostics = record,
        )

    // ---------- ContentPort 的四段 ----------

    @Test
    fun detailEmitsSignAndParseStagesAndOneEvent() = runTest {
        val record = Recording()
        val repo = repository(record) { detailBody() }

        repo.detail("7")

        assertTrue(record.has(DiagnosticsPort.Stage.SIGN, ok = true))
        assertTrue(record.has(DiagnosticsPort.Stage.PARSE, ok = true))
        val event = record.events.single { it.first == "detail.loaded" }.second
        assertEquals(2, event["episodes"])
    }

    @Test
    fun detailParseFailureIsReportedAsFailedParse() = runTest {
        val record = Recording()
        val repo = repository(record) { """{"code":0,"data":{}}""" }

        assertFailsWith<UpstreamError.Shape> { repo.detail("7") }

        assertTrue(record.stages.any { it.first == DiagnosticsPort.Stage.PARSE && !it.second })
        // 失败也要说明断在哪一段，detail 里带异常类型
        assertTrue(record.stages.single { it.first == DiagnosticsPort.Stage.PARSE }.third.contains("Shape"))
    }

    @Test
    fun streamEmitsResolveAndDecryptStages() = runTest {
        val record = Recording()
        val repo = repository(record, respond = streamResponder { badSeedFallback() })

        assertFailsWith<UpstreamError.Decrypt> { repo.stream("123", 720) }

        assertTrue(record.has(DiagnosticsPort.Stage.SIGN, ok = true))
        assertTrue(record.has(DiagnosticsPort.Stage.PARSE, ok = true))
        assertTrue(record.has(DiagnosticsPort.Stage.RESOLVE, ok = true))
        assertTrue(record.stages.any { it.first == DiagnosticsPort.Stage.DECRYPT && !it.second })
    }

    @Test
    fun resolveFailureIsReportedBeforeDecrypt() = runTest {
        val record = Recording()
        val repo = repository(record, respond = streamResponder { """{"video_info":{}}""" })

        assertFailsWith<UpstreamError.Shape> { repo.stream("123", 720) }

        assertTrue(record.stages.any { it.first == DiagnosticsPort.Stage.RESOLVE && !it.second })
        assertFalse(record.stages.any { it.first == DiagnosticsPort.Stage.DECRYPT })
    }

    /**
     * 所有档位的编码设备都不支持：退回最低档，并把「编码不受支持」写进诊断。
     * 真机上"换低清晰度也没用"只能靠这条事件定位。
     */
    @Test
    fun streamReportsWhenNoCodecIsSupported() = runTest {
        val record = Recording()
        val repo = repository(
            record,
            decoders = DecoderCapabilities { false },
            respond = streamResponder {
                streamBody(
                    JSONObject()
                        .put("v0", JSONObject().put("vheight", 1080).put("codec_type", "bytevc1").put("main_url", "https://example.com/high"))
                        .put("v1", JSONObject().put("vheight", 480).put("codec_type", "bytevc1").put("main_url", "https://example.com/low")),
                )
            },
        )

        val info = repo.stream("123", 720)

        assertEquals("https://example.com/low", info.url)
        assertEquals(480, info.height)
        val event = record.events.single { it.first == "stream.codec_unsupported" }.second
        assertTrue("事件要带上游给了哪些编码", event["available"].toString().contains("bytevc1"))
    }


    /** 上游新增编码（当前没见过的 `codec_type`）：放行并留一条诊断，不能静默判成"没有可用清晰度"。 */
    @Test
    fun streamAllowsUnknownCodecAndReportsIt() = runTest {
        val record = Recording()
        val repo = repository(
            record,
            decoders = DecoderCapabilities { false },
            respond = streamResponder {
                streamBody(
                    JSONObject().put(
                        "v0",
                        JSONObject().put("vheight", 720).put("codec_type", "av1").put("main_url", "https://example.com/av1"),
                    ),
                )
            },
        )

        val info = repo.stream("123", 720)

        assertEquals("https://example.com/av1", info.url)
        val event = record.events.single { it.first == "stream.codec_unknown" }.second
        assertTrue("诊断要带原样的 codec_type", event["types"].toString().contains("av1"))
        assertFalse(
            "未知编码不能算『编码不受支持』",
            record.events.any { it.first == "stream.codec_unsupported" },
        )
    }

    // ---------- CONNECT：OkHttpTransport 自己打 ----------

    @Test
    fun connectStageRecordsHostPathButNotQuery() = runBlocking {
        val record = Recording()
        val (port, close) = serveOnce("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
        try {
            val transport = OkHttpTransport(diagnostics = record)
            val text = transport.text(
                SignedRequest(HttpMethod.GET, "http://127.0.0.1:$port/reading?secret=1", emptyMap(), null),
            )
            assertEquals("ok", text)
            val stage = record.stages.single { it.first == DiagnosticsPort.Stage.CONNECT }
            assertTrue(stage.second)
            assertTrue(stage.third.contains("http://127.0.0.1:$port/reading"))
            assertFalse(stage.third.contains("secret"))
        } finally {
            close()
        }
    }

    @Test
    fun emptyBodyIsReportedAsFailedConnect() = runBlocking {
        val record = Recording()
        val (port, close) = serveOnce("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        try {
            val transport = OkHttpTransport(diagnostics = record)
            assertFailsWith<UpstreamError.EmptyBody> {
                transport.text(SignedRequest(HttpMethod.GET, "http://127.0.0.1:$port/empty", emptyMap(), null))
            }
            val stage = record.stages.single { it.first == DiagnosticsPort.Stage.CONNECT }
            assertFalse(stage.second)
            // 200 空体必须把状态码留在现场，否则分不清风控还是解析失败
            assertTrue(stage.third.contains("200 empty body"))
        } finally {
            close()
        }
    }

    /** 起一个只回一次的 HTTP 服务；返回端口与关闭函数。 */
    private fun serveOnce(rawResponse: String): Pair<Int, () -> Unit> {
        val server = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(4096))
                    socket.getOutputStream().apply {
                        write(rawResponse.toByteArray(Charsets.UTF_8))
                        flush()
                    }
                }
            }
            runCatching { server.close() }
        }
        return server.localPort to {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    // ---------- 样本 ----------

    private fun detailBody(): String = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("video_data", JSONObject()
            .put("series_id", "7").put("series_title", "测试书第三季").put("episode_cnt", 2)
            .put("video_list", JSONArray(listOf(
                JSONObject().put("vid", "100"),
                JSONObject().put("vid", "200"),
            )))))
        .toString()

    private fun videoModelBody(): String = JSONObject()
        .put("code", 0)
        .put("data", JSONObject()
            .put("video_model", JSONObject().put("fallback_api", "https://example.com/stream")))
        .toString()

    private fun streamBody(videoList: JSONObject): String = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", videoList)))
        .toString()

    /**
     * 取流的两条通道：批量端点回一个与旧端点同构的桶（桶内是 `video_model`），
     * 二跳地址交给 [fallback]。四段打点与走哪条通道无关，测试因此只看阶段。
     */
    private fun streamResponder(fallback: (SignedRequest) -> String): (SignedRequest) -> String = { request ->
        when {
            request.url.contains("/multi_video_model/") -> {
                val model = JSONObject(videoModelBody()).optJSONObject("data")?.opt("video_model") ?: JSONObject()
                JSONObject()
                    .put("BaseResp", JSONObject().put("StatusCode", 0)).put("code", 0)
                    .put("data", JSONObject().put("123", JSONObject().put("video_model", model)))
                    .toString()
            }
            request.url.contains("/novel/player/video_model/") -> videoModelBody()
            request.url.startsWith("https://example.com/") -> fallback(request)
            else -> throw IOException("未预期的请求：${request.url}")
        }
    }

    /** key_seed 不是合法 base64：能走到 DECRYPT 段，并在那一段失败。 */
    private fun badSeedFallback(): String = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject()
            // key_seed 在 video_info.data 这一层（不在单个清晰度条目里）
            .put("key_seed", "!!!")
            .put("video_list", JSONObject().put("v0", JSONObject()
                .put("vheight", 720).put("codec_type", "h264")
                .put("main_url", "https://example.com/a.mp4")))))
        .toString()
}
