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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 配套画像的行为：会话批怎么发、搜索批怎么发、失败是否冒泡、后台是否停手。
 *
 * 口径（2026-10-30 收窄版 spec）：冷启批 7 / 热启批 5 / 搜索 cue+plan / 退后台 1 条收口；
 * 批内按官方顺序串行；bookmall、content_extra_infos、search/tab 永不出现。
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

    private val identity = DeviceIdentity("7123456789012345678", "8123456789012345678")
    private val klink = "AAIA3lXaWjiDsN9MoLh6aFo6"
    private val snapshot = DeviceSnapshot(
        identity = identity,
        profile = DeviceProfile.DEFAULT,
        registeredAt = 1_000_000L,
        cdid = "test-cdid",
        klinkEgdi = klink,
    )
    private val signer = FullSuiteSigner(
        identity,
        DeviceProfile.DEFAULT,
        klinkEgdi = klink,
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
        snapshot = { snapshot },
    )

    private fun kind(url: String): String = when {
        url.contains("/service/settings/v3/") -> "settings"
        url.contains("/common?") -> "abtest"
        url.contains("/reading/bookapi/search/cue/v") -> "cue"
        url.contains("/reading/bookapi/read_history/list/v") -> "history"
        url.contains("/reading/bookapi/client_report/v") -> "report"
        url.contains("/reading/bookapi/plan/v?") -> "plan-search"
        url.contains("/reading/bookapi/plan/v:version/") -> "plan-playback"
        else -> "unknown"
    }

    /** 签名器输出的 body 已是 gzip 字节（x-ss-stub 覆盖的就是它），解压回来对信封做断言。 */
    private fun reportBody(request: SignedRequest): JSONObject {
        val plain = java.util.zip.GZIPInputStream(request.body!!.inputStream()).readBytes()
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    @Test
    fun `cold startup sends the session batch of seven in official order`() {
        val transport = FakeTransport()
        val record = Recording()
        val traffic = traffic(transport, record)

        traffic.onStartup()
        traffic.onStartup()

        assertEquals("会话进行中重复调用不该重复发", 7, transport.requests.size)
        assertEquals(
            listOf("settings", "abtest", "history", "report", "report", "report", "report"),
            transport.requests.map { kind(it.url) },
        )
        assertTrue("冷批诊断", record.events.any {
            it.first == "portrait.batch" && it.second["kind"] == "session-cold"
        })
    }

    @Test
    fun `report envelopes follow the captured shape`() {
        val transport = FakeTransport()
        traffic(transport).onStartup()

        val reports = transport.requests.filter { kind(it.url) == "report" }
        assertEquals(4, reports.size)
        val keys = reports.map { reportBody(it).getString("key") }
        assertEquals(
            listOf("ug_session_duration", "cold_attribution_request", "cold_attribution_response", "enter_category"),
            keys,
        )
        reports.forEach { request ->
            val body = reportBody(request)
            assertEquals("googleplay", body.getString("channel"))
            assertEquals("SM-T580", body.getString("device_type"))
            assertEquals("74332", body.getString("version_code"))
            assertEquals("test-cdid", body.getString("time_check"))
            assertTrue(
                "value 是内层 JSON 字符串：${body.getString("value").take(40)}",
                body.getString("value").startsWith("{"),
            )
            assertTrue(
                "公共 query 带 klink_egdi：${request.url.takeLast(120)}",
                request.url.contains("klink_egdi=$klink"),
            )
            assertEquals(HttpMethod.POST, request.method)
            assertEquals("gzip", request.headers["Content-Encoding"])
            assertTrue("x-ss-stub 必须有", request.headers.containsKey("x-ss-stub"))
        }
        val start = JSONObject(reportBody(reports[0]).getString("value"))
        assertEquals("start", start.getString("type"))
        assertTrue("start 打点 session_id 以 #0 结尾", reportBody(reports[0]).getString("session_id").endsWith("#0"))
        val response = JSONObject(reportBody(reports[2]).getString("value"))
        assertTrue(
            "attribution_response 带官方 toString blob",
            response.getString("data").contains("ColdStartAttributionModel"),
        )
        val enter = JSONObject(reportBody(reports[3]).getString("value"))
        assertEquals("冷启 is_first_launch=1", 1, enter.getInt("is_first_launch"))
    }

    @Test
    fun `warm startup after a background sends the reduced batch`() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onStartup()
        traffic.onBackground()
        val afterCold = transport.requests.size
        traffic.onStartup()

        val warm = transport.requests.drop(afterCold)
        assertEquals("热启批 5 条", 5, warm.size)
        assertEquals(
            listOf("settings", "abtest", "history", "report", "report"),
            warm.map { kind(it.url) },
        )
        val enter = JSONObject(reportBody(warm.last()).getString("value"))
        assertEquals("热启 is_first_launch=0", 0, enter.getInt("is_first_launch"))
    }

    @Test
    fun `background sends the force report once and stops`() {
        val transport = FakeTransport()
        val record = Recording()
        val traffic = traffic(transport, record)

        traffic.onBackground()
        assertEquals("没有会话就不发", 0, transport.requests.size)

        traffic.onStartup()
        val before = transport.requests.size
        traffic.onBackground()
        assertEquals(1, transport.requests.size - before)

        traffic.onBackground()
        assertEquals("第二条 force 不该出现", before + 1, transport.requests.size)
        val force = JSONObject(reportBody(transport.requests.last()).getString("value"))
        assertEquals("force", force.getString("type"))
        assertTrue("退后台诊断", record.events.any {
            it.first == "portrait.batch" && it.second["kind"] == "background"
        })
    }

    /** 冷启批在途时退后台：剩余项停发（后台零请求），force 报告排在批尾收口，不与批交错。 */
    @Test
    fun backgroundingMidBatchStopsTheRemainingSessionItems() {
        var traffic: CompanionTraffic? = null
        val transport = FakeTransport(respond = { request ->
            // 第一条（settings）发出后立刻退后台，模拟"批跑到一半用户按了 Home"
            if (request.url.contains("/service/settings/v3/")) traffic?.onBackground()
            "{}"
        })
        val record = Recording()
        traffic = traffic(transport, record)

        traffic!!.onStartup()

        assertEquals(
            "settings 之后的会话批项全停，只补一条 force 收口",
            listOf("settings", "report"),
            transport.requests.map { kind(it.url) },
        )
        assertTrue("停发要留痕：${record.events}", record.events.any {
            it.first == "portrait.aborted" && it.second["kind"] == "session-cold"
        })
    }

    @Test
    fun `search session sends cue and plan together on open`() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onSearchOpened(emptyList())
        traffic.onSearchOpened(emptyList())
        assertEquals("同一前台会话只发一批", 2, transport.requests.size)
        assertEquals(listOf("cue", "plan-search"), transport.requests.map { kind(it.url) })

        val plan = transport.requests.last()
        assertTrue("路径无 :version 后缀（官方搜索中间页形状）：${plan.url}", plan.url.contains("/reading/bookapi/plan/v?"))
        assertTrue("from=search_input_page", plan.url.contains("from=search_input_page"))
        assertTrue(
            "无历史时整个 search_histories 参数省略（官方 record 1211）：${plan.url}",
            !plan.url.contains("search_histories"),
        )
        assertTrue("client_ab_info 照样本固定", plan.url.contains("client_ab_info="))
        assertTrue("search_middle_page_version=5（官方 10-30 晚样本）", plan.url.contains("search_middle_page_version=5"))

        assertEquals("提交搜索不再发 plan（官方提交走 search/tab，维持 B 计划）", 2, transport.requests.size)
    }

    @Test
    fun `search plan carries real history terms when there are some`() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onSearchOpened(listOf("魏家逆子成首辅"))
        val plan = transport.requests.last { kind(it.url) == "plan-search" }
        assertTrue(
            "search_histories 是真实词的 JSON 数组：${plan.url}",
            plan.url.contains("search_histories=%5B%22%E9%AD%8F%E5%AE%B6%E9%80%86%E5%AD%90%E6%88%90%E9%A6%96%E8%BE%85%22%5D"),
        )

        // 新会话（后台后回前台）：历史词还在，cue+plan 重新成批
        traffic.onBackground()
        val afterCold = transport.requests.size
        traffic.onStartup()
        traffic.onSearchOpened(listOf("魏家逆子成首辅"))
        val secondBatch = transport.requests.drop(afterCold)
        assertEquals(
            "新会话搜索批还是 cue+plan 两条收尾",
            listOf("cue", "plan-search"),
            secondBatch.takeLast(2).map { kind(it.url) },
        )
    }

    @Test
    fun `dropped endpoints never appear in any batch`() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onStartup()
        traffic.onSearchOpened(emptyList())
        traffic.onBackground()

        transport.requests.forEach { request ->
            val url = request.url
            assertTrue("bookmall 不该出现：$url", !url.contains("bookmall"))
            assertTrue("content_extra_infos 不该出现：$url", !url.contains("content_extra_infos"))
            assertTrue("search/tab 维持 B 计划不发：$url", !url.contains("search/tab"))
            assertTrue("read_history 写路径不发：$url", !url.contains("read_history/update"))
        }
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

        assertEquals("七条都失败也要各记一条事件", 7, record.events.count { it.first == "portrait.failed" })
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
