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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 配套画像的行为：会话批怎么发、搜索批怎么发、失败是否冒泡、后台是否停手。
 *
 * 口径（2026-10-31 定）：冷启批 12 / 热启批 8 / 搜索 plan+cue / 退后台 1 条收口 /
 * 播放期一撮（进播放页 → 起播 → 起播标记对 → 10/15/30 秒滚动）；批内按官方顺序串行；
 * bookmall、content_extra_infos、search/tab 永不出现。
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
        pause: suspend (Long) -> Unit = { delay(it) },
    ) = CompanionTraffic(
        http = transport,
        sign = { endpoint, values, body -> signer.signWithBody(endpoint, values, body) },
        scope = scope,
        diagnostics = record,
        isForeground = foreground,
        clock = clock,
        snapshot = { snapshot },
        pause = pause,
    )

    private fun kind(url: String): String = when {
        url.contains("/service/settings/v3/") -> "settings"
        url.contains("/common?") -> "abtest"
        url.contains("/reading/bookapi/search/cue/v") -> "cue"
        url.contains("/reading/bookapi/read_history/list/v") -> "history"
        url.contains("/reading/bookapi/read_history/update/v") -> "history-update"
        url.contains("/reading/bookapi/read_progress/upload/v") -> "progress-upload"
        url.contains("/reading/bookapi/client_report/v") -> "report"
        url.contains("/reading/bookapi/plan/v?") -> "plan-search"
        url.contains("/novel/player/video_model/v1/") -> "video-model-handshake"
        url.contains("/novel/player/multi_video_detail/preload/v1") -> "detail-preload"
        url.contains("/reading/distribution/video_pack_fields/") -> "video-pack"
        url.contains("/novel/commentapi/comment/list/") -> "comment"
        url.contains("/novel/player/multi_video_model/preload/v1") -> "multi-preload"
        else -> "unknown"
    }

    /** history 六连的 book_type（query 里唯一会变的那一项）。 */
    private fun bookType(url: String): String =
        Regex("book_type=(\\d+)").find(url)?.groupValues?.get(1) ?: "none"

    /** 签名器输出的 body 已是 gzip 字节（x-ss-stub 覆盖的就是它），解压回来对信封做断言。 */
    private fun reportBody(request: SignedRequest): JSONObject = jsonBody(request)

    /** history/update 与 progress/upload 的 body 也是 gzip（签名器按实际字节压缩）。 */
    private fun jsonBody(request: SignedRequest): JSONObject {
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
            assertEquals(DeviceProfile.DEFAULT.model, body.getString("device_type"))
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
    fun `dropped endpoints never appear in session or search batches`() {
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
            assertTrue("会话/搜索批不发 history 写路径：$url", !url.contains("read_history/update"))
            assertTrue("播放上下文的 plan/v:version 已整块删除：$url", !url.contains("/plan/v:version"))
        }
    }

    // ---------- 播放期 ----------

    /**
     * 一次播放的请求顺序与官方一致：enter（取流前）→ video_play_new → 起播标记对
     * → ug_session_duration(force) 10/15/30 秒滚动。滚动 duration 从进播放页起累计。
     */
    @Test
    fun `one playback sends enter then play then markers then rolling force`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onPlaybackStarted(VID, 49)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "report", "report", "history-update", "progress-upload",
                "report", "report", "report",
            ),
            transport.requests.map { kind(it.url) },
        )
        val reports = transport.requests.filter { kind(it.url) == "report" }
        assertEquals(
            "播放期 report 的 key 顺序",
            listOf(
                "enter_undertake_landing_page", "video_play_new",
                "ug_session_duration", "ug_session_duration", "ug_session_duration",
            ),
            reports.map { reportBody(it).getString("key") },
        )

        val enter = JSONObject(reportBody(reports[0]).getString("value"))
        val playbackUuid = enter.getString("ug_session_uuid")
        assertEquals("book_id 是当前剧集 id", SERIES, enter.getString("book_id"))
        assertEquals("video", enter.getString("scene"))
        assertEquals("player", enter.getString("position"))
        assertNotEquals(
            "播放会话 uuid 独立于普通会话 uuid",
            reportBody(reports[0]).getString("session_id").substringBefore('#'),
            playbackUuid,
        )

        val video = JSONObject(reportBody(reports[1]).getString("value"))
        assertEquals("集时长秒", 49, video.getInt("episode_duration"))
        assertEquals(playbackUuid, video.getString("ug_session_uuid"))
        assertTrue("video_play_new 的固定字段照样本", video.getString("category_name") == "推荐")

        val history = jsonBody(transport.requests.single { kind(it.url) == "history-update" })
        val update = history.getJSONArray("update_datas").getJSONObject(0)
        assertEquals(SERIES.toLong(), update.getLong("book_id"))
        assertEquals("我们只取 1004 短剧桶 → book_type=2", 2, update.getInt("book_type"))
        assertEquals(VID.toLong(), update.getLong("vid"))
        assertEquals(0, update.getInt("vid_index"))
        assertEquals(1, update.getInt("season_index"))

        val progress = jsonBody(transport.requests.single { kind(it.url) == "progress-upload" })
        val book = progress.getJSONArray("books").getJSONObject(0)
        assertEquals(SERIES, book.getString("book_id"))
        assertEquals(2, book.getInt("book_type"))
        assertEquals(VID, book.getString("item_id"))

        val forces = reports.drop(2).map { JSONObject(reportBody(it).getString("value")) }
        assertEquals(
            "滚动上报累计 10/15/30 秒",
            listOf(10_000L, 15_000L, 30_000L),
            forces.map { it.getLong("duration") },
        )
        assertTrue(
            "同一播放会话的滚动都用同一个 uuid",
            forces.all { it.getString("ug_session_uuid") == playbackUuid },
        )
    }

    /** 换集：enter/video/标记对重发，滚动沿用同一播放会话的 uuid 与累计时长。 */
    @Test
    fun `switching episodes re-announces and keeps the same playback uuid`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onPlaybackStarted(VID, 45)
        advanceTimeBy(3_100)
        runCurrent()

        traffic.onPlaybackPageEntered(SERIES, VID_2, 1, 1)
        traffic.onPlaybackStarted(VID_2, 50)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "report", "report", "history-update", "progress-upload",
                "report", "report", "history-update", "progress-upload",
                "report", "report", "report",
            ),
            transport.requests.map { kind(it.url) },
        )
        val reports = transport.requests.filter { kind(it.url) == "report" }
        val playbackReports = reports.map {
            reportBody(it).getString("key") to JSONObject(reportBody(it).getString("value"))
        }
        val enters = playbackReports.filter { it.first == "enter_undertake_landing_page" }.map { it.second }
        val videos = playbackReports.filter { it.first == "video_play_new" }.map { it.second }
        val playbackUuid = enters.first().getString("ug_session_uuid")
        assertEquals("换集沿用播放会话 uuid", playbackUuid, enters.last().getString("ug_session_uuid"))

        assertEquals(listOf(45, 50), videos.map { it.getInt("episode_duration") })
        assertEquals(playbackUuid, videos.last().getString("ug_session_uuid"))

        val updates = transport.requests.filter { kind(it.url) == "history-update" }
        val second = jsonBody(updates.last()).getJSONArray("update_datas").getJSONObject(0)
        assertEquals(VID_2.toLong(), second.getLong("vid"))
        assertEquals(1, second.getInt("vid_index"))

        val forces = playbackReports.filter { it.first == "ug_session_duration" }.map { it.second }
        assertEquals(
            "滚动时长从进播放页起累计，不随换集重置",
            listOf(10_000L, 15_000L, 30_000L),
            forces.map { it.getLong("duration") },
        )
    }

    /** 退后台：滚动停发并留 portrait.aborted；回前台重新播放换一支新 uuid。 */
    @Test
    fun `background stops rolling and a replay gets a new playback uuid`() = runTest {
        val record = Recording()
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            record,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onPlaybackStarted(VID, 45)
        advanceTimeBy(10_100)
        runCurrent()
        val firstUuid = transport.requests
            .filter { kind(it.url) == "report" }
            .map { reportBody(it).getString("key") to JSONObject(reportBody(it).getString("value")) }
            .filter { it.first == "ug_session_duration" }
            .last().second.getString("ug_session_uuid")
        traffic.onPlaybackStopped()
        assertTrue(
            "停发要留痕：${record.events}",
            record.events.any { it.first == "portrait.aborted" && it.second["kind"] == "playback-roll" },
        )

        val before = transport.requests.size
        advanceUntilIdle()
        assertEquals("退后台后剩余滚动一条不发", before, transport.requests.size)

        traffic.onPlaybackStarted(VID, 45)
        advanceUntilIdle()
        val replay = transport.requests.drop(before)
            .filter { kind(it.url) == "report" }
            .map { reportBody(it).getString("key") to JSONObject(reportBody(it).getString("value")) }
            .first { it.first == "video_play_new" }
            .second
        assertNotEquals("回前台重新播放换新播放会话 uuid", firstUuid, replay.getString("ug_session_uuid"))
    }

    // ---------- 取流握手组 ----------

    @Test
    fun `stream handshake sends pre and post groups in official order`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onStreamHandshakeBefore(VID)
        traffic.onStreamHandshakeAfter(VID)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "report", "video-model-handshake", "detail-preload",
                "video-pack", "comment", "multi-preload",
            ),
            transport.requests.map { kind(it.url) },
        )

        val model = jsonBody(transport.requests.first { kind(it.url) == "video-model-handshake" })
        assertEquals("844 的 video_id 是当前剧集 id", SERIES, model.getString("video_id"))
        assertEquals(1001, model.getInt("content_type"))

        val detail = jsonBody(transport.requests.first { kind(it.url) == "detail-preload" })
        assertEquals("845 的 series_id", SERIES, detail.getString("series_id"))

        val pack = transport.requests.first { kind(it.url) == "video-pack" }
        assertNull("885 是明文 body", pack.headers["Content-Encoding"])
        val packJson = JSONObject(String(pack.body!!, Charsets.UTF_8))
        assertEquals("video_playback", packJson.getString("pack_channel"))
        assertEquals(
            SERIES.toLong(),
            packJson.getJSONObject("book_ids_map").getJSONArray("1001").getLong(0),
        )
        assertEquals(
            VID.toLong(),
            packJson.getJSONObject("item_ids_map").getJSONArray("1004").getLong(0),
        )

        val comment = jsonBody(transport.requests.first { kind(it.url) == "comment" })
        assertEquals(SERIES, comment.getJSONObject("business_param").getString("book_id"))
        assertEquals(SERIES, comment.getString("group_id"))

        val preload = jsonBody(transport.requests.first { kind(it.url) == "multi-preload" })
        assertEquals("preload", preload.getString("dr_scene"))
        assertEquals(VID, preload.getJSONObject("mixed_video_id_map").getJSONArray("1004").getString(0))
    }

    @Test
    fun `switching episodes re-sends the handshake for the new vid`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onStreamHandshakeBefore(VID)
        traffic.onStreamHandshakeAfter(VID)
        advanceUntilIdle()
        val first = transport.requests.size

        traffic.onPlaybackPageEntered(SERIES, VID_2, 1, 1)
        traffic.onStreamHandshakeBefore(VID_2)
        traffic.onStreamHandshakeAfter(VID_2)
        advanceUntilIdle()

        val second = transport.requests.drop(first)
        assertEquals(
            listOf(
                "report", "video-model-handshake", "detail-preload",
                "video-pack", "comment", "multi-preload",
            ),
            second.map { kind(it.url) },
        )
        val packJson = JSONObject(
            String(second.first { kind(it.url) == "video-pack" }.body!!, Charsets.UTF_8),
        )
        assertEquals(
            VID_2.toLong(),
            packJson.getJSONObject("item_ids_map").getJSONArray("1004").getLong(0),
        )
    }

    @Test
    fun `stopping playback drops the post handshake`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onStreamHandshakeBefore(VID)
        traffic.onPlaybackStopped()
        traffic.onStreamHandshakeAfter(VID)
        advanceUntilIdle()

        assertTrue(
            "停播后不再发后置握手：${transport.requests.map { it.url }}",
            transport.requests.none {
                kind(it.url) in setOf("video-pack", "comment", "multi-preload")
            },
        )
    }

    /** 集时长缺失：episode_duration=0，不抛异常、不停更。 */
    @Test
    fun `missing episode duration is reported as zero`() = runTest {
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onPlaybackStarted(VID, 0)
        advanceUntilIdle()

        val video = transport.requests
            .filter { kind(it.url) == "report" }
            .map { reportBody(it) }
            .single { it.getString("key") == "video_play_new" }
            .let { JSONObject(it.getString("value")) }
        assertEquals(0, video.getInt("episode_duration"))
    }

    /** 后台零请求：后台起播不占"已报"名额，回前台后的起播才真正发出。 */
    @Test
    fun `a start while background waits for the next foreground start`() = runTest {
        var foreground = false
        val transport = FakeTransport()
        val traffic = traffic(
            transport,
            foreground = { foreground },
            clock = { 1_000_000L + testScheduler.currentTime },
            scope = this,
        )

        traffic.onPlaybackPageEntered(SERIES, VID, 0, 1)
        traffic.onPlaybackStarted(VID, 45)
        advanceUntilIdle()
        assertEquals("后台一条请求都不发", 0, transport.requests.size)

        foreground = true
        traffic.onPlaybackStarted(VID, 45)
        advanceUntilIdle()
        assertEquals(
            "回前台后的起播 + 标记对 + 滚动（进页那条已被前台闸丢弃）",
            listOf("report", "history-update", "progress-upload", "report", "report", "report"),
            transport.requests.map { kind(it.url) },
        )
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

    private companion object {
        const val SERIES = "7696852099853716505"
        const val VID = "7696872718448217113"
        const val VID_2 = "7696872718448217999"
    }
}

