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
 * 口径（2026-10-31 定）：冷启批 12 / 热启批 8 / 搜索 plan+cue / 退后台 1 条收口；
 * 批内按官方顺序串行；播放页零配套（这里没有播放入口，播放场景的回归在 ContentRepositoryTest）；
 * bookmall、content_extra_infos、read_history 写路径、search/tab 永不出现。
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
        else -> "unknown"
    }

    /** history 六连的 book_type（query 里唯一会变的那一项）。 */
    private fun bookType(url: String): String =
        Regex("book_type=(\\d+)").find(url)?.groupValues?.get(1) ?: "none"

    /** 签名器输出的 body 已是 gzip 字节（x-ss-stub 覆盖的就是它），解压回来对信封做断言。 */
    private fun reportBody(request: SignedRequest): JSONObject {
        val plain = java.util.zip.GZIPInputStream(request.body!!.inputStream()).readBytes()
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    @Test
    fun `cold startup sends the session batch of twelve in official order`() {
        val transport = FakeTransport()
        val record = Recording()
        val traffic = traffic(transport, record)

        traffic.onStartup()
        traffic.onStartup()

        assertEquals("会话进行中重复调用不该重复发", 12, transport.requests.size)
        assertEquals(
            listOf(
                "settings", "abtest",
                "report", "report", "report", "report",
                "history", "history", "history", "history", "history", "history",
            ),
            transport.requests.map { kind(it.url) },
        )
        assertEquals(
            "冷启打点顺序照官方冷启窗（record 663 → 689 → 700 → 855）",
            listOf(
                "cold_attribution_request",
                "cold_attribution_response",
                "ug_session_duration",
                "enter_category",
            ),
            transport.requests.filter { kind(it.url) == "report" }.map { reportBody(it).getString("key") },
        )
        assertEquals(
            "history 六连固定序 5,0,1,2,3,4",
            listOf("5", "0", "1", "2", "3", "4"),
            transport.requests.filter { kind(it.url) == "history" }.map { bookType(it.url) },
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
        val byKey = reports.associateBy { reportBody(it).getString("key") }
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
        val start = byKey.getValue("ug_session_duration")
        assertEquals("start", JSONObject(reportBody(start).getString("value")).getString("type"))
        assertTrue(
            "start 打点 session_id 以 #0 结尾",
            reportBody(start).getString("session_id").endsWith("#0"),
        )
        reports.filter { it !== start }.forEach { request ->
            assertTrue(
                "其余打点 session_id 以 #1 结尾：${request.url}",
                reportBody(request).getString("session_id").endsWith("#1"),
            )
        }
        val response = JSONObject(reportBody(byKey.getValue("cold_attribution_response")).getString("value"))
        assertTrue(
            "attribution_response 带官方 toString blob",
            response.getString("data").contains("ColdStartAttributionModel"),
        )
        val enter = JSONObject(reportBody(byKey.getValue("enter_category")).getString("value"))
        assertEquals("enter_category 只在冷启批发，恒为首次启动", 1, enter.getInt("is_first_launch"))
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
        assertEquals("热启批 8 条", 8, warm.size)
        assertEquals(
            listOf("settings", "abtest", "history", "history", "history", "history", "history", "history"),
            warm.map { kind(it.url) },
        )
        assertTrue(
            "热启不该有 client_report（官方热启窗口零打点）：${warm.map { it.url }}",
            warm.none { kind(it.url) == "report" },
        )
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
    fun `search session sends plan before cue on open`() {
        val transport = FakeTransport()
        val traffic = traffic(transport)

        traffic.onSearchOpened(emptyList())
        traffic.onSearchOpened(emptyList())
        assertEquals("同一前台会话只发一批", 2, transport.requests.size)
        assertEquals("官方 7 组里 plan 先 cue 后 6 组", listOf("plan-search", "cue"), transport.requests.map { kind(it.url) })

        val plan = transport.requests.first()
        assertTrue("路径无 :version 后缀（官方搜索中间页形状）：${plan.url}", plan.url.contains("/reading/bookapi/plan/v?"))
        assertTrue("from=search_input_page", plan.url.contains("from=search_input_page"))
        assertTrue(
            "无历史时整个 search_histories 参数省略（官方 record 1211）：${plan.url}",
            !plan.url.contains("search_histories"),
        )
        assertTrue("client_ab_info 照样本固定", plan.url.contains("client_ab_info="))
        assertTrue("search_middle_page_version=5（官方 10-30 晚样本）", plan.url.contains("search_middle_page_version=5"))

        val cue = transport.requests.last()
        assertTrue("cue 的 last_book_id 用新会话的 0：${cue.url}", cue.url.contains("last_book_id=0"))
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

        // 新会话（后台后回前台）：历史词还在，plan + cue 重新成批
        traffic.onBackground()
        val afterCold = transport.requests.size
        traffic.onStartup()
        traffic.onSearchOpened(listOf("魏家逆子成首辅"))
        val secondBatch = transport.requests.drop(afterCold)
        assertEquals(
            "新会话搜索批还是 plan + cue 两条收尾",
            listOf("plan-search", "cue"),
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
            assertTrue("播放上下文的 plan/v:version 已整块删除：$url", !url.contains("/plan/v:version"))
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

        assertEquals("十二条都失败也要各记一条事件", 12, record.events.count { it.first == "portrait.failed" })
        assertEquals(0, record.events.count { it.first == "portrait.sent" })
    }
}
