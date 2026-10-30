package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.FullSuiteSigner
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 配套画像的行为：发几次、发什么形状、失败是否冒泡、后台是否停手。
 *
 * 三条口径（见 CompanionTraffic 的类注释）：启动 ≤5、播放会话 ≤3、失败静默；
 * 没有定时器，所以"后台不跑"由"只在这两个前台动作触发 + 前台判定"来保证。
 */
class CompanionTrafficTest {

    private class FakeTransport(private val respond: (SignedRequest) -> String = { "{}" }) : HttpTransport {
        val requests = mutableListOf<SignedRequest>()
        override suspend fun text(request: SignedRequest): String {
            requests += request
            return respond(request)
        }
    }

    private class Recording : DiagnosticsPort {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) = Unit
        override fun event(name: String, fields: Map<String, Any?>) {
            events += name to fields
        }
    }

    private val signer = FullSuiteSigner(
        DeviceIdentity("7123456789012345678", "8123456789012345678"),
        DeviceProfile.DEFAULT,
    )

    private fun traffic(
        transport: FakeTransport,
        record: Recording = Recording(),
        foreground: () -> Boolean = { true },
        clock: () -> Long = { 1_000L },
    ) = CompanionTraffic(
        http = transport,
        sign = { endpoint, values, body -> signer.signWithBody(endpoint, values, body) },
        scope = CoroutineScope(Dispatchers.Unconfined),
        diagnostics = record,
        isForeground = foreground,
        clock = clock,
    )

    @Test
    fun startupSendsTheFourEndpointsOnceInOrder() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onStartup()
        traffic.onStartup()

        assertEquals("重复调用不该重复发", 4, transport.requests.size)
        val order = transport.requests.map { request ->
            when {
                request.url.contains("/service/settings/v3/") -> "settings"
                request.url.contains("/common?") -> "abtest"
                request.url.contains("/reading/bookapi/search/cue/v") -> "cue"
                request.url.contains("/reading/bookapi/read_history/list/v") -> "history"
                else -> "unknown"
            }
        }
        assertEquals(listOf("settings", "abtest", "cue", "history"), order)
    }

    /** settings 的形状最特殊：单字节 0x00 的 body、不 gzip、多一个 x-neptune 头。 */
    @Test
    fun settingsCarriesTheNulBodyAndNeptuneHeader() {
        val transport = FakeTransport()
        traffic(transport).onStartup()

        val settings = transport.requests.single { it.url.contains("/service/settings/v3/") }

        assertEquals(HttpMethod.POST, settings.method)
        assertEquals(1, settings.body!!.size)
        assertEquals(0, settings.body!![0].toInt())
        assertNull("settings 不压缩 body", settings.headers["Content-Encoding"])
        assertEquals("-8|50:51:59:30:40:47:49:39", settings.headers["x-neptune"])
        assertTrue("settings_time 要进 query：${settings.url}", settings.url.contains("settings_time="))
    }

    @Test
    fun requestFailuresAreSilent() {
        val record = Recording()
        val traffic = traffic(FakeTransport { throw IOException("offline") }, record)

        traffic.onStartup()

        assertEquals("四条都失败也要各记一条事件", 4, record.events.count { it.first == "portrait.failed" })
        assertEquals(0, record.events.count { it.first == "portrait.sent" })
    }

    @Test
    fun playbackSendsPlanAndCueWithTheSeriesId() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onPlayback("7")
        traffic.onPlayback("7")

        assertEquals("同一部剧只发一次", 2, transport.requests.size)
        val plan = transport.requests.single { it.url.contains("/reading/bookapi/plan/") }
        assertTrue("book_id 要带当前剧：${plan.url}", plan.url.contains("book_id=7"))
        assertTrue("filter_ids 同源：${plan.url}", plan.url.contains("filter_ids=7"))
        val cue = transport.requests.single { it.url.contains("/reading/bookapi/search/cue/v") }
        assertTrue("cue 的 last_book_id 用当前剧：${cue.url}", cue.url.contains("last_book_id=7"))
    }

    /** 一次播放会话最多 3 条：第一部剧发 2 条，第二部只剩 1 条（plan），第三部不发。 */
    @Test
    fun sessionBudgetStopsAfterThreeRequests() {
        val transport = FakeTransport()
        val record = Recording()
        val traffic = traffic(transport, record)

        traffic.onPlayback("1")
        traffic.onPlayback("2")
        traffic.onPlayback("3")

        assertEquals("3 = 2 + 1", 3, transport.requests.size)
        assertTrue("预算用尽要留痕", record.events.any { it.first == "portrait.skipped" })
    }

    @Test
    fun aNewSessionRefillsTheBudget() {
        val transport = FakeTransport()
        var now = 1_000L
        val traffic = traffic(transport, clock = { now })

        traffic.onPlayback("1")
        traffic.onPlayback("2")
        traffic.onPlayback("3")
        now += 31 * 60 * 1000L
        traffic.onPlayback("4")

        assertEquals("新会话重新给 3 条预算", 5, transport.requests.size)
    }

    @Test
    fun backgroundDoesNotSendPlaybackPortraits() {
        val transport = FakeTransport()
        val traffic = traffic(transport, foreground = { false })

        traffic.onPlayback("7")

        assertEquals(0, transport.requests.size)
    }

    /** `app_launch_time` 是启动时刻，不是每集的时间：形状要与抓包一致。 */
    @Test
    fun playbackCueKeepsTheLaunchTime() {
        val transport = FakeTransport()
        var now = 1_000L
        val traffic = traffic(transport, clock = { now })

        now = 50_000L
        traffic.onPlayback("7")

        val cue = transport.requests.single { it.url.contains("/reading/bookapi/search/cue/v") }
        assertTrue("必须用启动时刻：${cue.url}", cue.url.contains("app_launch_time=1000"))
    }

    @Test
    fun playbackIgnoresAnUnknownSeries() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onPlayback(null)
        traffic.onPlayback("not-an-id")

        assertEquals(0, transport.requests.size)
    }
}
