package com.hongguotv.lite.data.content

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Series
import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.port.VideoCodec
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.MultiVideoRequest
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

/**
 * ContentPort 的行为接线测试：解析规则在 ParsersTest 里已覆盖，这里只验证
 * "端点选得对、映射串得对、失败分类落得对"。
 *
 * 2026-12-31 起搜索与联想改走 App 内接口（`/reading/bookapi/search/tab/v` 与 `.../suggest/v1/`，
 * V5 通用签名，游标分页）；官网网页接口已收紧（a_bogus/msToken 风控），不再兜底。
 * 取流走 `/novel/player/multi_video_model/player/v1`（V5 单 vid）。
 */
class ContentRepositoryTest {

    private class FakeTransport(val respond: (SignedRequest) -> String) : HttpTransport {
        val urls = mutableListOf<String>()
        val methods = mutableListOf<HttpMethod>()
        val requests = mutableListOf<SignedRequest>()
        override suspend fun text(request: SignedRequest): String {
            urls += request.url
            methods += request.method
            requests += request
            return respond(request)
        }
    }

    private val identity = DeviceIdentity("7123456789012345678", "8123456789012345678")

    private fun repository(
        decoders: DecoderCapabilities = DecoderCapabilities { true },
        diagnostics: DiagnosticsPort = SilentDiagnostics,
        clock: () -> Long = System::currentTimeMillis,
        respond: (SignedRequest) -> String,
    ): ContentRepository {
        val transport = FakeTransport(respond)
        return ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = decoders,
            diagnostics = diagnostics,
            clock = clock,
        ).also { repo -> this.transport = transport }
    }

    private var transport: FakeTransport? = null

    // ---------- 样本 ----------

    /** App 搜索的一张视频卡：外层 + 内层 `video_detail`（字段与 2026-12-31 探针样本一致）。 */
    private fun appVideo(id: String, title: String, count: Int = 80): JSONObject = JSONObject()
        .put("series_id", id).put("title", title).put("episode_cnt", count)
        .put("video_detail", JSONObject().put("series_id", id).put("series_title", title)
            .put("episode_cnt", count).put("series_cover", "https://img.example/$id.jpg")
            .put("series_intro", "简介").put("episode_right_text", "共$count 集")
            .put("category_schema", """[{"name":"古装"}]"""))

    private fun appRow(vararg videos: JSONObject) = JSONObject().put("video_data", JSONArray(videos.toList()))

    /** App 搜索一页（`search_tabs` 里只有 tab_type=11 综合有数据）。 */
    private fun appSearchBody(
        rows: List<JSONObject>,
        hasMore: Boolean = false,
        nextOffset: Int = 0,
        searchId: String = "",
        passback: String = "",
    ): String = JSONObject()
        .put("code", 0)
        .put("search_tabs", JSONArray().put(
            JSONObject().put("tab_type", 11).put("title", "综合")
                .put("has_more", hasMore).put("next_offset", nextOffset)
                .put("search_id", searchId).put("passback", passback)
                .put("data", JSONArray(rows)),
        ))
        .toString()

    private fun suggestBody(words: List<String>): String = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("query_result", JSONArray(words)))
        .toString()

    private fun planCard(id: String, title: String, count: Int, tag: String?, seasonIndex: Int = 0) = JSONObject()
        .put(
            "video_data",
            JSONObject().put("series_id", id).put("title", title).put("episode_cnt", count)
                .put("cover", "https://img.example/c.jpg").put("season_index", seasonIndex),
        )
        .put("tag_info", if (tag == null) JSONObject() else JSONObject().put("text", tag))

    private fun planResponse(cards: List<JSONObject>): String = JSONObject()
        .put("code", 0)
        .put("data", JSONArray().put(JSONObject().put("show_type", 547).put("video_data", JSONArray(cards))))
        .toString()

    private fun videoDetailResponse(
        code: Int = 0,
        seasonIndex: Int = 3,
        albumId: String = "7655951352136207384",
        id: String = "7",
    ): String = JSONObject()
        .put("code", code)
        .put("data", JSONObject().put("video_data", JSONObject()
            .put("series_id", id).put("series_title", "凡人测试书第三季").put("series_cover", "https://img.example/d.jpg")
            .put("series_intro", "简介").put("episode_cnt", 3)
            .put("season_index", seasonIndex).put("related_album_id", albumId)
            .put("video_list", JSONArray(listOf(
                JSONObject().put("vid", "100"),
                JSONObject().put("vid", "500"),
                JSONObject().put("vid", "900"),
                JSONObject().put("vid", "bad"),
            ))))).toString()

    private fun videoModelResponse(fallback: String = "https://example.com/stream"): String = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("video_model", JSONObject()
            .put("status", 10)
            .put("fallback_api", fallback).toString()))
        .toString()

    private fun streamInfo(videoList: JSONObject): String = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", videoList)))
        .toString()

    /** gzip 请求体 → JSON：视频包 body 是签名器压缩后发出的。 */
    private fun bodyJson(request: SignedRequest): JSONObject {
        val plain = java.util.zip.GZIPInputStream(request.body!!.inputStream()).readBytes()
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    /**
     * 旧端点响应 → 批量响应：把同一个 `video_model` 放进 vid 桶。
     * 批量桶内结构与旧端点同构，这是重构的立足点，测试也按这条事实搭。
     */
    private fun multiFrom(legacy: String = videoModelResponse(), vids: List<String> = listOf("123")): String {
        val root = JSONObject(legacy)
        val model = root.optJSONObject("data")?.opt("video_model") ?: JSONObject()
        val buckets = JSONObject()
        vids.forEach { vid ->
            buckets.put(vid, JSONObject().put("expire_time", 1_900_000_000L).put("video_model", model))
        }
        return JSONObject()
            .put("BaseResp", JSONObject().put("StatusCode", 0))
            .put("code", root.optInt("code", 0))
            .put("data", buckets)
            .toString()
    }

    /** 一组清晰度同时喂给"批量 → 二跳"这条路：选档逻辑与传输通道无关。 */
    private fun streamRoute(videoList: JSONObject): (SignedRequest) -> String = { request ->
        when {
            request.url.contains("/multi_video_model/") -> multiFrom(vids = requestVids(request))
            request.url.contains("/novel/player/video_model/") -> videoModelResponse()
            request.url.startsWith("https://example.com/") -> streamInfo(videoList)
            else -> throw IOException("未预期的请求：${request.url}")
        }
    }

    /** 批量响应的"桶内自带 video_list"形态：每集一个桶，地址按 vid 区分。 */
    private fun multiDirect(vids: List<String>): String {
        val buckets = JSONObject()
        vids.forEach { vid ->
            buckets.put(
                vid,
                JSONObject()
                    .put("expire_time", 1_900_000_000L)
                    .put(
                        "video_model",
                        JSONObject()
                            .put("status", 10).put("video_id", vid).put("url_expire", 1_900_000_000L)
                            .put(
                                "video_list",
                                JSONArray(listOf(
                                    JSONObject()
                                        .put("main_url", "https://cdn.example/$vid-720.mp4")
                                        .put(
                                            "video_meta",
                                            JSONObject().put("definition", "720p").put("vheight", 720)
                                                .put("codec_type", "h264"),
                                        ),
                                )),
                            ),
                    ),
            )
        }
        return JSONObject()
            .put("BaseResp", JSONObject().put("StatusCode", 0))
            .put("code", 0)
            .put("data", buckets)
            .toString()
    }

    /** 批量请求体里的 vid（gzip 解开后读 `mixed_video_id_map`）。 */
    private fun requestVids(request: SignedRequest): List<String> {
        val json = java.util.zip.GZIPInputStream(request.body!!.inputStream()).use { input ->
            JSONObject(input.readBytes().toString(Charsets.UTF_8))
        }
        val bucket = json.getJSONObject("mixed_video_id_map")
        val ids = bucket.getJSONArray(bucket.keys().next())
        return (0 until ids.length()).map { ids.getString(it) }
    }

    private fun route(
        request: SignedRequest,
        search: String,
        plan: String = planResponse(emptyList()),
        detail: String = "",
        suggest: String = suggestBody(emptyList()),
        model: String = videoModelResponse(),
    ): String = when {
        request.url.contains("/reading/bookapi/search/tab/v") -> search
        request.url.contains("/reading/bookapi/search/suggest/v1/") -> suggest
        request.url.contains("/reading/bookapi/plan/") -> plan
        request.url.contains("/novel/player/video_detail/") -> detail
        request.url.contains("/multi_video_model/") -> multiFrom(model, requestVids(request))
        request.url.startsWith("https://example.com/") -> streamInfo(JSONObject()
            .put("v0", JSONObject().put("vheight", 1080).put("codec_type", "h264").put("main_url", "https://example.com/a.mp4")))
        else -> throw IOException("未预期的请求：${request.url}")
    }

    // ---------- 搜索 ----------

    @Test
    fun searchCallsTheAppEndpointAndReturnsItemsWithCursor() = runTest {
        val repo = repository { request ->
            route(request, search = appSearchBody(
                rows = listOf(
                    appRow(appVideo("1", "万妖图录传第一季", 81)),
                    appRow(appVideo("2", "万妖图录传第二季", 53)),
                ),
                hasMore = true,
                nextOffset = 6,
                searchId = "####11@2026",
                passback = "6",
            ))
        }
        val out = repo.search("万妖图录传", ContentFilter.ALL)
        assertEquals(listOf("1", "2"), out.items.map { it.id })
        assertEquals(1, out.page)
        assertTrue(out.hasMore)

        val url = transport!!.urls.first()
        assertTrue("App 内搜索端点：$url", url.startsWith("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v?"))
        assertTrue("中文关键词由签名器统一编码：$url", url.contains("query=%E4%B8%87%E5%A6%96%E5%9B%BE%E5%BD%95%E4%BC%A0"))
        assertTrue(url.contains("tab_type=11"))
        assertTrue(url.contains("offset=0"))
        assertTrue("首页不带翻页会话", !url.contains("search_id=") && !url.contains("passback="))
        assertTrue("全部档不带筛选", !url.contains("selected_items="))

        val request = transport!!.requests.first()
        assertEquals("8662", request.headers["x-ss-dp"])
        assertTrue("x-reading-request 形如 毫秒-随机数", request.headers["x-reading-request"].orEmpty().matches(Regex("\\d+-\\d+")))
    }

    @Test
    fun searchShortFilterAppendsSelectedItems() = runTest {
        val repo = repository { request ->
            route(request, search = appSearchBody(listOf(appRow(appVideo("1", "真人剧甲", 60)))))
        }
        repo.search("甲", ContentFilter.SHORT)
        val url = transport!!.urls.first()
        assertTrue("真人剧档必须带 selected_items：$url", url.contains("selected_items=content_type_short_play"))
    }

    @Test
    fun searchNextPageCarriesThePreviousPagesCursor() = runTest {
        var calls = 0
        val repo = repository { request ->
            calls++
            if (calls == 1) {
                route(request, search = appSearchBody(
                    rows = listOf(appRow(appVideo("1", "某剧第一季", 80))),
                    hasMore = true, nextOffset = 6, searchId = "SID-1", passback = "6",
                ))
            } else {
                route(request, search = appSearchBody(rows = listOf(appRow(appVideo("2", "某剧第二季", 50))), hasMore = false))
            }
        }
        repo.search("某剧", ContentFilter.ALL)
        val second = repo.search("某剧", ContentFilter.ALL, page = 2)
        assertEquals(2, second.page)
        assertEquals(listOf("2"), second.items.map { it.id })
        assertFalse(second.hasMore)
        val url = transport!!.urls[1]
        assertTrue("下一页要带上一页的 offset：$url", url.contains("offset=6"))
        assertTrue("下一页要带 search_id：$url", url.contains("search_id=SID-1"))
        assertTrue("下一页要带 passback：$url", url.contains("passback=6"))
    }

    @Test
    fun searchNextOffsetThatDoesNotAdvanceIsNotStoredAsASession() = runTest {
        var calls = 0
        val repo = repository { request ->
            calls++
            route(request, search = appSearchBody(
                rows = listOf(appRow(appVideo("1", "某剧第一季", 80))),
                hasMore = true, nextOffset = 0, searchId = "SID-1", passback = "0",
            ))
        }
        val first = repo.search("某剧", ContentFilter.ALL)
        assertFalse("next_offset 不前进就不算还有下一页", first.hasMore)
        assertFailsWith<UpstreamError.SearchSessionExpired> { repo.search("某剧", ContentFilter.ALL, page = 2) }
        assertEquals("第 2 页不该再发请求", 1, calls)
    }

    @Test
    fun searchKeepsAtMostEightSessions() = runTest {
        var calls = 0
        val repo = repository { request ->
            calls++
            route(request, search = appSearchBody(
                rows = listOf(appRow(appVideo("1", "某剧第一季", 80))),
                hasMore = true, nextOffset = 6, searchId = "SID-$calls", passback = "6",
            ))
        }
        (1..9).forEach { index -> repo.search("某剧$index", ContentFilter.ALL) }
        assertFailsWith<UpstreamError.SearchSessionExpired> { repo.search("某剧1", ContentFilter.ALL, page = 2) }
        val second = repo.search("某剧9", ContentFilter.ALL, page = 2)
        assertEquals("最新的会话仍然可用", listOf("1"), second.items.map { it.id })
    }

    @Test
    fun searchSessionIsClearedWhenTheIdentityChanges() = runTest {
        var current = DeviceSnapshot(identity, DeviceProfile.DEFAULT)
        var renewals = 0
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot = current
            override suspend fun ensure(): DeviceSnapshot = current
            override suspend fun renew(reason: String): DeviceSnapshot {
                renewals++
                current = DeviceSnapshot(
                    DeviceIdentity("7111111111111111111", "8111111111111111111"),
                    DeviceProfile.of(1),
                    registeredAt = current.registeredAt,
                    renewedAt = 1L,
                )
                return current
            }
        }
        var searchCalls = 0
        var detailCalls = 0
        val transport = FakeTransport { request ->
            when {
                request.url.contains("/reading/bookapi/search/tab/v") -> {
                    searchCalls++
                    route(request, search = appSearchBody(
                        rows = listOf(appRow(appVideo("1", "某剧第一季", 80))),
                        hasMore = true, nextOffset = 6, searchId = "SID-1", passback = "6",
                    ))
                }
                request.url.contains("/novel/player/video_detail/") -> {
                    detailCalls++
                    if (detailCalls == 1) """{"code":263175,"data":{}}"""
                    else route(request, search = "", detail = videoDetailResponse())
                }
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        val repo = ContentRepository(transport, devices, DecoderCapabilities { true })
        repo.search("某剧", ContentFilter.ALL)
        repo.detail("7")
        assertEquals("详情被要求换设备后 renew 一次", 1, renewals)
        assertFailsWith<UpstreamError.SearchSessionExpired> { repo.search("某剧", ContentFilter.ALL, page = 2) }
        assertEquals("换身份后第 2 页不该再发请求", 1, searchCalls)
    }

    @Test
    fun searchPageBeyondOneWithoutASessionThrowsSessionExpired() = runTest {
        val repo = repository { request -> route(request, search = appSearchBody(emptyList())) }
        assertFailsWith<UpstreamError.SearchSessionExpired> { repo.search("某剧", ContentFilter.ALL, page = 2) }
    }

    @Test
    fun searchSessionExpiresAfterFiveMinutes() = runTest {
        var now = 1_000_000L
        val repo = repository(clock = { now }) { request ->
            route(request, search = appSearchBody(
                rows = listOf(appRow(appVideo("1", "某剧第一季", 80))),
                hasMore = true, nextOffset = 6, searchId = "SID-1", passback = "6",
            ))
        }
        repo.search("某剧", ContentFilter.ALL)
        now += 300_001L
        assertFailsWith<UpstreamError.SearchSessionExpired> { repo.search("某剧", ContentFilter.ALL, page = 2) }
    }

    @Test
    fun emptySearchResultIsNotAnError() = runTest {
        val repo = repository { request -> route(request, search = appSearchBody(emptyList(), hasMore = false)) }
        val out = repo.search("不存在的剧", ContentFilter.ALL)
        assertTrue(out.items.isEmpty())
        assertFalse(out.hasMore)
    }

    @Test
    fun searchRejectsAnInvalidPage() = runTest {
        val repo = repository { request -> route(request, search = appSearchBody(emptyList())) }
        assertFailsWith<IllegalArgumentException> { repo.search("凡人", ContentFilter.ALL, page = 0) }
    }

    // ---------- 联想 ----------

    @Test
    fun suggestReadsAppQueryResultWords() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/search/suggest/v1/") -> suggestBody(listOf("凡人测试书", "凡人修仙传"))
                else -> throw IOException("不应请求其它端点")
            }
        }
        val list = repo.suggest("凡人")
        assertEquals(listOf("凡人测试书", "凡人修仙传"), list.map { it.keyword })
        assertTrue("App 联想只给词，不带直达目标", list.all { it.target == null })
        val url = transport!!.urls.first()
        assertTrue("App 联想端点：$url", url.startsWith("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/suggest/v1/?"))
        assertTrue(url.contains("q=%E5%87%A1%E4%BA%BA"))
        assertTrue(url.contains("count=10"))
        assertEquals("8662", transport!!.requests.first().headers["x-ss-dp"])
    }

    @Test
    fun suggestFailureDegradesToEmptyList() = runTest {
        val repo = repository { throw IOException("offline") }
        assertTrue(repo.suggest("凡人").isEmpty())
    }

    // ---------- 详情 ----------

    @Test
    fun detailParsesEpisodesInServerOrder() = runTest {
        val repo = repository { request ->
            route(request, search = "", detail = videoDetailResponse())
        }
        val d = repo.detail("7")
        assertEquals("凡人测试书第三季", d.series.title)
        assertEquals(listOf("100", "500", "900"), d.episodes.map { it.vid })
        assertEquals(listOf(0, 1, 2), d.episodes.map { it.index })
        assertEquals("全 3 集", d.series.badge)
        assertEquals(3, d.series.season)
    }

    /**
     * 详情集数要落到 [Series.episodeCount]。
     *
     * 收藏详情的「更新」行靠它；为 0 时会退回**当前季**的集数，写成
     * 「更新到 第九季第90集」这种季号对、集数错的文案。
     */
    @Test
    fun detailCarriesEpisodeCountForFavoriteUpdates() = runTest {
        val repo = repository { request ->
            route(request, search = "", detail = videoDetailResponse())
        }
        val d = repo.detail("7")
        assertEquals("详情集数必须带出来，不能只写在 badge 里", 3, d.series.episodeCount)
    }

    @Test
    fun detailApiErrorBecomesRiskControl() = runTest {
        val repo = repository { request ->
            route(request, search = "", detail = videoDetailResponse(code = 110001))
        }
        val e = assertFailsWith<UpstreamError.RiskControl> { repo.detail("7") }
        assertEquals(110001, e.code)
    }

    @Test
    fun detailRejectsNonNumericId() = runTest {
        val repo = repository { "" }
        assertFailsWith<IllegalArgumentException> { repo.detail("abc") }
    }

    // ---------- 季线 ----------

    @Test
    fun seasonsMergesTheAnchorAndSortsOldToNew() = runTest {
        val repo = repository { request ->
            route(request, search = "", plan = planResponse(listOf(
                planCard("3", "凡人测试书第八季", 80, "第8季"),
                planCard("4", "凡人测试书第三季", 60, "第3季"),
            )))
        }
        val anchor = Series(id = "1", title = "凡人测试书第二季", season = 2, albumId = "album-1")
        val line = repo.seasons(anchor.id, anchor)
        assertEquals(listOf("1", "4", "3"), line.seasons.map { it.id })
        assertEquals(listOf(2, 3, 8), line.seasons.map { it.season })
    }

    /**
     * 搜索聚合把**搜索卡**当锚点：卡上没有 `albumId`，季号只从标题来。
     * plan 的相关作品又不含锚点本尊——不补一次详情，聚合结果就会丢掉锚点那一季
     * （实测魏家缺 S9、万妖缺 S1、聚宝缺 S14）。
     */
    @Test
    fun seasonsResolvesASearchCardAnchorThroughDetail() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/plan/") -> planResponse(listOf(
                    planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                    planCard("3", "魏家测试书第三季", 65, "第3季", seasonIndex = 3),
                ))
                request.url.contains("/novel/player/video_detail/") ->
                    videoDetailResponse(id = "9", seasonIndex = 9, albumId = "album-1")
                else -> ""
            }
        }
        val searchCard = Series(id = "9", title = "魏家测试书第九季", season = 9, albumId = "")
        val line = repo.seasons(searchCard.id, searchCard)
        assertEquals(listOf("2", "3", "9"), line.seasons.map { it.id })
        assertEquals(listOf(2, 3, 9), line.seasons.map { it.season })
        assertTrue(
            "锚点不在 plan 里时必须问一次详情：${transport!!.urls}",
            transport!!.urls.any { it.contains("/novel/player/video_detail/") },
        )
    }

    /** 篇名季（分宗篇）在搜索卡上季号是 0：同样要靠详情补出 season_index 与 album。 */
    @Test
    fun seasonsResolvesANoSeasonSearchCardThroughDetail() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/plan/") -> planResponse(listOf(
                    planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                ))
                request.url.contains("/novel/player/video_detail/") ->
                    videoDetailResponse(id = "1", seasonIndex = 1, albumId = "album-1")
                else -> ""
            }
        }
        val searchCard = Series(id = "1", title = "魏家测试书分宗篇", season = 0, albumId = "")
        val line = repo.seasons(searchCard.id, searchCard)
        assertEquals(listOf("1", "2"), line.seasons.map { it.id })
        assertEquals(listOf(1, 2), line.seasons.map { it.season })
    }

    /** 同一个搜索卡锚点第二次进聚合时不再补详情：证据在会话内复用（B3）。 */
    @Test
    fun seasonsReusesResolvedAnchorEvidenceWithinTheSession() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/plan/") -> planResponse(listOf(
                    planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                ))
                request.url.contains("/novel/player/video_detail/") ->
                    videoDetailResponse(id = "9", seasonIndex = 9, albumId = "album-1")
                else -> ""
            }
        }
        val searchCard = Series(id = "9", title = "魏家测试书第九季", season = 9, albumId = "")
        val first = repo.seasons(searchCard.id, searchCard)
        val second = repo.seasons(searchCard.id, searchCard)
        assertEquals(first.seasons.map { it.id }, second.seasons.map { it.id })
        assertEquals(
            "同一部剧的锚点详情只该补一次：${transport!!.urls}",
            1,
            transport!!.urls.count { it.contains("/novel/player/video_detail/") },
        )
    }

    @Test
    fun seasonsRequiresANumericId() = runTest {
        val repo = repository { "" }
        assertFailsWith<IllegalArgumentException> { repo.seasons("abc", null) }
    }

    /**
     * 2026-10-24 验收（第二次）：锚点本尊不在相关作品里时，靠**详情**给的季号并入。
     *
     * 分宗篇的详情响应有 `season_index=1` 与 `related_album_id`，它就是第 1 季；
     * 只按标题解析会得到 0（标题「魏家逆子成首辅分宗篇」没有「第N季」）。
     */
    @Test
    fun seasonsMergesTheAnchorUsingTheSeasonIndexFromDetail() = runTest {
        val repo = repository { request ->
            route(request, search = "", plan = planResponse(listOf(
                planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                planCard("3", "魏家测试书第三季", 65, "第3季", seasonIndex = 3),
            )))
        }
        val anchor = Series(id = "1", title = "魏家测试书分宗篇", season = 1, albumId = "7655951352136207384")
        val line = repo.seasons(anchor.id, anchor)
        assertEquals(listOf("1", "2", "3"), line.seasons.map { it.id })
        assertEquals(listOf(1, 2, 3), line.seasons.map { it.season })
    }

    /**
     * 同 IP 正传（详情里 `related_album_id` 为空、季号为 0）**不是**季线的第 1 季。
     * 把它并进来会顶掉真正的第 1 季（分宗篇）——维护者点名的就是这个坑。
     */
    @Test
    fun seasonsLeavesASameIpAnchorOutOfTheLine() = runTest {
        val repo = repository { request ->
            route(request, search = "", plan = planResponse(listOf(
                planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                planCard("3", "魏家测试书第三季", 65, "第3季", seasonIndex = 3),
            )))
        }
        val anchor = Series(id = "9", title = "魏家测试书", season = 0, albumId = "")
        val line = repo.seasons(anchor.id, anchor)
        assertEquals(listOf("2", "3"), line.seasons.map { it.id })
        assertEquals(listOf(2, 3), line.seasons.map { it.season })
    }

    /** 详情响应的 `season_index` / `related_album_id` 要落到模型上：季线并入靠它们判断。 */
    @Test
    fun detailReadsSeasonIndexAndAlbumId() = runTest {
        val repo = repository { request ->
            route(request, search = "", detail = videoDetailResponse(seasonIndex = 5, albumId = "album-42"))
        }
        val detail = repo.detail("7")
        assertEquals("详情给了季号时以它为准（标题只是第二来源）", 5, detail.series.season)
        assertEquals("album-42", detail.series.albumId)
    }

    /** 同 IP 正传的详情没有 `related_album_id`：模型据此知道自己不在任何季线里。 */
    @Test
    fun detailKeepsAnEmptyAlbumForSameIpWorks() = runTest {
        val repo = repository { request ->
            route(request, search = "", detail = videoDetailResponse(seasonIndex = 0, albumId = ""))
        }
        val detail = repo.detail("7")
        assertEquals("", detail.series.albumId)
        assertEquals("季号 0 时退回标题里的季号", 3, detail.series.season)
    }

    /**
     * 从同 IP 正传进系列页时，相关作品里只有第 2 季起——分宗篇（真正的第 1 季）不在卡片里。
     * 兜底：按基名搜一次，取"标题只比基名长几个字"的同名篇，用详情确认它是第 1 季。
     */
    @Test
    fun seasonsBackfillsTheFirstSeasonWhenTheAnchorIsSameIp() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/plan/") -> planResponse(listOf(
                    planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                ))
                request.url.contains("/reading/bookapi/search/tab/v") -> appSearchBody(listOf(
                    appRow(appVideo("9", "魏家测试书", 56)),
                    appRow(appVideo("1", "魏家测试书分宗篇", 90)),
                ))
                request.url.contains("/novel/player/video_detail/") -> videoDetailResponse(id = "1", seasonIndex = 1)
                else -> ""
            }
        }
        val anchor = Series(id = "9", title = "魏家测试书", season = 0, albumId = "")
        val line = repo.seasons(anchor.id, anchor)
        assertEquals(listOf("1", "2"), line.seasons.map { it.id })
        assertEquals(listOf(1, 2), line.seasons.map { it.season })
    }

    /** 候选的详情不是第 1 季（或不属于专辑）时不补：宁可少一季，也不能把别的剧塞进来。 */
    @Test
    fun seasonsDoesNotBackfillAFirstSeasonThatIsNotOne() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/reading/bookapi/plan/") -> planResponse(listOf(
                    planCard("2", "魏家测试书折桂篇", 64, "第2季", seasonIndex = 2),
                ))
                request.url.contains("/reading/bookapi/search/tab/v") -> appSearchBody(listOf(
                    appRow(appVideo("1", "魏家测试书分宗篇", 90)),
                ))
                request.url.contains("/novel/player/video_detail/") -> videoDetailResponse(id = "1", seasonIndex = 3)
                else -> ""
            }
        }
        val anchor = Series(id = "9", title = "魏家测试书", season = 0, albumId = "")
        val line = repo.seasons(anchor.id, anchor)
        assertEquals(listOf("2"), line.seasons.map { it.id })
    }

    // ---------- 取流 ----------

    @Test
    fun streamSelectsCompatibleQualityAndReportsFallback() = runTest {
        val repo = repository(respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 720).put("codec_type", "bytevc2").put("main_url", "https://example.com/bad"))
            .put("v1", JSONObject().put("vheight", 1080).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc"))))
        val info = repo.stream("123", 720)
        // 唯一兼容档 1080 超出请求上限：仍选它，但 fellBack 必须如实报告
        assertEquals("https://example.com/hevc", info.url)
        assertEquals(1080, info.height)
        assertTrue(info.fellBack)
    }

    @Test
    fun streamPrefersCompatibleWithinLimit() = runTest {
        val repo = repository(respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 720).put("codec_type", "bytevc2").put("main_url", "https://example.com/bad"))
            .put("v1", JSONObject().put("vheight", 480).put("codec_type", "h264").put("main_url", "https://example.com/avc"))
            .put("v2", JSONObject().put("vheight", 1080).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc"))))
        val info = repo.stream("123", 720)
        assertEquals("https://example.com/avc", info.url)
        assertEquals(480, info.height)
        assertFalse(info.fellBack)
    }

    @Test
    fun streamSkipsCodecsTheDeviceCannotDecode() = runTest {
        val repo = repository(decoders = DecoderCapabilities { it == VideoCodec.AVC }, respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 1080).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc"))
            .put("v1", JSONObject().put("vheight", 480).put("codec_type", "h264").put("main_url", "https://example.com/avc"))))
        val info = repo.stream("123", 1080)
        assertEquals("只支持 AVC 的设备要落到 AVC 档", "https://example.com/avc", info.url)
        assertEquals(480, info.height)
        assertFalse(info.fellBack)
    }

    @Test
    fun streamPrefersAvcAtTheSameHeight() = runTest {
        val repo = repository(respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 720).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc"))
            .put("v1", JSONObject().put("vheight", 720).put("codec_type", "h264").put("main_url", "https://example.com/avc"))))
        val info = repo.stream("123", 1080)
        assertEquals("同高度要优先 AVC", "https://example.com/avc", info.url)
    }

    /** 已知能解的档优先于未知编码：只支持 AVC 的设备上，1080 的未知编码不能盖掉 720 AVC。 */
    @Test
    fun streamPrefersKnownCodecOverUnknown() = runTest {
        val repo = repository(decoders = DecoderCapabilities { it == VideoCodec.AVC }, respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 1080).put("codec_type", "av1").put("main_url", "https://example.com/unknown"))
            .put("v1", JSONObject().put("vheight", 720).put("codec_type", "h264").put("main_url", "https://example.com/avc"))))
        val info = repo.stream("123", 1080)
        assertEquals("已知能解的档要优先于未知编码", "https://example.com/avc", info.url)
        assertEquals(720, info.height)
    }

    /** 所有档都超上限时的最低档也要同高度 AVC 优先，不能按 JSON key 顺序碰运气。 */
    @Test
    fun streamPrefersAvcWhenEveryTierIsOverTheLimit() = runTest {
        val repo = repository(respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 480).put("codec_type", "bytevc1").put("main_url", "https://example.com/hevc"))
            .put("v1", JSONObject().put("vheight", 480).put("codec_type", "h264").put("main_url", "https://example.com/avc"))))
        val info = repo.stream("123", 360)
        assertEquals("https://example.com/avc", info.url)
        assertTrue(info.fellBack)
    }

    @Test
    fun entirelyIncompatibleSourceFailsWithShape() = runTest {
        val repo = repository(respond = streamRoute(JSONObject()
            .put("v0", JSONObject().put("vheight", 720).put("codec_type", "ByteVC2").put("main_url", "https://example.com/bad"))))
        assertFailsWith<UpstreamError.Shape> { repo.stream("123", 720) }
    }

    @Test
    fun streamUsesTheV5PlaybackRouteWithTheInjectedIdentity() = runTest {
        val repo = repository { request -> route(request, search = "") }
        repo.stream("123", 1080)
        val first = transport!!.urls.first()
        assertTrue(
            "走 V5 播放端点（reading.snssdk.com）：$first",
            first.startsWith("https://reading.snssdk.com/novel/player/multi_video_model/player/v1"),
        )
        // 身份是注入的那一对；内置的固定值已被平台拉黑
        assertTrue("必须带注入的 device_id：$first", first.contains("device_id=${identity.deviceId}"))
        assertFalse("不能带内置身份：$first", first.contains("1905892595378490"))
        assertTrue("V5 query 必须带 _rticket：$first", first.contains("_rticket="))
        assertFalse("V5 播放 query 没有 ts：$first", first.contains("&ts="))
    }

    /** V5 一次只发当前一集；body 单 vid 字面量、gzip 后签名与 stub 覆盖压缩字节。 */
    @Test
    fun streamSendsOnlyTheCurrentVidWithGzipAndV5Headers() = runTest {
        val repo = repository { request -> route(request, search = "", detail = videoDetailResponse()) }
        repo.detail("7") // 详情不再把分集顺序交给取流：V5 一次只发当前 vid
        repo.stream("500", 720)

        val request = transport!!.requests.single { it.url.contains("/multi_video_model/") }
        assertEquals(listOf("500"), requestVids(request))
        assertTrue("必须是 POST", request.method == HttpMethod.POST)
        assertEquals("body 要 gzip", "gzip", request.headers["Content-Encoding"])
        assertEquals(
            "stub 覆盖压缩后的字节",
            java.security.MessageDigest.getInstance("MD5").digest(request.body).joinToString("") { "%02X".format(it) },
            request.headers["x-ss-stub"],
        )
        assertTrue("带 x-khronos", !request.headers["x-khronos"].isNullOrBlank())
        assertTrue("带 x-helios", !request.headers["x-helios"].isNullOrBlank())
        assertTrue("带 x-medusa", !request.headers["x-medusa"].isNullOrBlank())
        listOf("x-argus", "x-ladon", "x-gorgon").forEach { h ->
            assertFalse("V5 播放不该带 $h", request.headers.containsKey(h))
        }
        assertTrue("播放 UA 是 Cronet 版", request.headers.getValue("User-Agent").contains("Cronet/TTNetVersion"))
    }

    /** 每集各发一条 V5 请求，不再有批量凑集/结果缓存。 */
    @Test
    fun eachStreamSendsItsOwnV5Request() = runTest {
        val repo = repository { request -> multiDirect(requestVids(request)) }

        val first = repo.stream("100", 720)
        val again = repo.stream("100", 720)

        assertEquals("https://cdn.example/100-720.mp4", first.url)
        assertEquals("https://cdn.example/100-720.mp4", again.url)
        assertEquals("每集一条请求，不做缓存", 2, transport!!.requests.size)
    }

    /** 结构错误（data 缺桶）是端点/上游问题：不重试、不换设备。 */
    @Test
    fun shapeFailureIsNotRetried() = runTest {
        val repo = repository { request ->
            if (request.url.contains("/multi_video_model/")) """{"BaseResp":{"StatusCode":0},"code":0,"data":{}}"""
            else throw IOException("未预期的请求：${request.url}")
        }

        assertFailsWith<UpstreamError.Shape> { repo.stream("123", 720) }
        assertEquals("结构错误只打一次", 1, transport!!.requests.size)
    }

    /** 设备码换设备走 withDevice；换新失败时原样上抛，不做额外重试。 */
    @Test
    fun deviceRejectedCodeRenewsAndFailsWithoutRetry() = runTest {
        val renewals = mutableListOf<String>()
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot = DeviceSnapshot(identity, DeviceProfile.DEFAULT)
            override suspend fun ensure(): DeviceSnapshot = snapshot()
            override suspend fun renew(reason: String): DeviceSnapshot? {
                renewals += reason
                return null
            }
        }
        val transport = FakeTransport { """{"BaseResp":{"StatusCode":263175},"code":0,"data":{}}""" }
        val repo = ContentRepository(transport, devices, DecoderCapabilities { true })

        val error = assertFailsWith<UpstreamError.RiskControl> { repo.stream("123", 1080) }

        assertEquals(263175, error.code)
        assertEquals("必须先尝试换设备", listOf("risk-263175"), renewals)
        assertEquals("换新失败就上抛：只有一次取流请求", 1, transport.urls.size)
    }

    /** 限流码：退避后**原样重发同一签名 URL**（时间戳与签名都不重算）。 */
    @Test
    fun rateLimitedStreamResendsTheSameSignedRequest() = runTest {
        var calls = 0
        val repo = repository { request ->
            if (request.url.contains("/multi_video_model/")) {
                calls++
                if (calls == 1) return@repository """{"code":101143,"message":"频繁"}"""
            }
            multiDirect(requestVids(request))
        }

        val info = repo.stream("100", 720)

        assertEquals("https://cdn.example/100-720.mp4", info.url)
        assertEquals("失败一次、重发一次", 2, transport!!.urls.size)
        assertEquals("必须复用同一份签名", transport!!.urls[0], transport!!.urls[1])
    }

    /** FAST_REJECT 的禁言窗口比总窗还长：别原地等，直接失败让上层提示"稍后再试"。 */
    @Test
    fun longBanWindowFailsWithoutRetrying() = runTest {
        val repo = repository {
            """{"code":100,"message":"{\"minBanTime\":20,\"maxBanTime\":40}"}"""
        }

        val error = assertFailsWith<UpstreamError.RiskControl> { repo.stream("123", 720) }

        assertEquals(100, error.code)
        assertEquals("等得比总窗久就不重试", 1, transport!!.urls.size)
    }

    /** 禁言窗口在总窗内：按窗口等一次再重发。 */
    @Test
    fun shortBanWindowRetriesOnce() = runTest {
        var calls = 0
        val repo = repository { request ->
            if (request.url.contains("/multi_video_model/")) {
                calls++
                if (calls == 1) {
                    return@repository """{"code":100,"message":"{\"minBanTime\":2,\"maxBanTime\":2}"}"""
                }
            }
            multiDirect(requestVids(request))
        }

        val info = repo.stream("100", 720)

        assertEquals("https://cdn.example/100-720.mp4", info.url)
        assertEquals(2, transport!!.urls.size)
    }

    /** 总窗 10s 的停止条件：一直限流时最多重发 5 次（300+600+1200+2400+4800），再失败就上抛。 */
    @Test
    fun retryBudgetStopsAfterTheTenSecondWindow() = runTest {
        val repo = repository { """{"code":101143}""" }

        val error = assertFailsWith<UpstreamError.RiskControl> { repo.stream("123", 720) }

        assertEquals(101143, error.code)
        assertEquals("首发 + 5 次退避重发", 6, transport!!.urls.size)
    }

    /** 禁言窗口在 `BaseResp.StatusMessage` 这一层（真实响应就是这样），不能只读信封根。 */
    @Test
    fun banWindowIsReadFromTheBaseRespMessage() = runTest {
        val repo = repository {
            """{"BaseResp":{"StatusCode":100,"StatusMessage":"{\"minBanTime\":20,\"maxBanTime\":40}"},"code":0,"data":{}}"""
        }

        val error = assertFailsWith<UpstreamError.RiskControl> { repo.stream("123", 720) }

        assertEquals(100, error.code)
        assertEquals("窗口超过总窗：不重试", 1, transport!!.urls.size)
    }

    /** HTTP 429 是限流：退避重试，但用完预算也不回退旧端点。 */
    @Test
    fun http429IsRetriedButNeverFallsBack() = runTest {
        val repo = repository { throw UpstreamError.HttpStatus(429) }

        val error = assertFailsWith<UpstreamError.HttpStatus> { repo.stream("123", 720) }

        assertEquals(429, error.code)
        assertEquals("首发 + 5 次退避", 6, transport!!.urls.size)
        assertFalse("限流不回退旧端点", transport!!.urls.any { it.contains("/novel/player/video_model/") })
    }

    /** 只有 DASH 分片时明确报 `dynamic_video_list`，不混进"video_list 结构变了"。 */
    @Test
    fun dashOnlyResponseFailsWithAnExplicitPath() = runTest {
        val dash = JSONObject().put("video_model", JSONObject().put(
            "dynamic_video_list",
            JSONArray().put(JSONObject().put("main_url", "https://cdn.example/v-only.mp4")),
        ))
        val repo = repository { request ->
            when {
                request.url.contains("/multi_video_model/") -> JSONObject()
                    .put("BaseResp", JSONObject().put("StatusCode", 0)).put("code", 0)
                    .put("data", JSONObject().put("123", dash))
                    .toString()
                request.url.contains("/novel/player/video_model/") -> JSONObject()
                    .put("code", 0).put("data", dash).toString()
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }

        val error = assertFailsWith<UpstreamError.Shape> { repo.stream("123", 720) }
        assertEquals("dynamic_video_list", error.path)
    }

    /** 主 host 连不通时换 api5 备源重签一次，用户侧不感知。 */
    @Test
    fun multiFallsBackToTheApi5HostWhenReadingIsUnreachable() = runTest {
        val repo = repository { request ->
            when {
                request.url.startsWith("https://reading.snssdk.com/") ->
                    throw UpstreamError.Network(IOException("unreachable"))
                request.url.startsWith("https://api5-normal.fqnovel.com/") -> multiDirect(requestVids(request))
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }

        val info = repo.stream("100", 720)

        assertEquals("https://cdn.example/100-720.mp4", info.url)
        assertEquals("主备各一次", 2, transport!!.urls.size)
        assertTrue("第二次必须走备源：${transport!!.urls}", transport!!.urls[1].startsWith("https://api5-normal.fqnovel.com/"))
    }

    @Test
    fun streamRequestBodyMatchesTheV5Literal() {
        val body = String(MultiVideoRequest.body("123"), Charsets.UTF_8)
        assertEquals(
            """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["123"]},"dr_scene":"player"}""",
            body,
        )
    }

    /** 空体：同设备重签再试 1 次就成功（间隔 300ms 由测试时钟自动推进）。 */
    @Test
    fun emptyBodyRetriesOnceOnTheSameDeviceThenSucceeds() = runTest {
        var calls = 0
        val repo = repository { request ->
            if (request.url.contains("/multi_video_model/")) {
                calls++
                if (calls == 1) throw UpstreamError.EmptyBody()
            }
            multiDirect(requestVids(request))
        }

        val info = repo.stream("100", 720)

        assertEquals("https://cdn.example/100-720.mp4", info.url)
        assertEquals("同设备重签一次共两条", 2, transport!!.requests.size)
        assertEquals(
            "两次是同一台设备",
            listOf(identity.deviceId, identity.deviceId),
            transport!!.urls.map { Regex("device_id=(\\d+)").find(it)!!.groupValues[1] },
        )
    }

    /** 同设备两次空体 → 换设备重注册（最多 2 次）；新设备各再试 2 次。 */
    @Test
    fun twoEmptyAttemptsRenewTheDeviceUpToTwoResets() = runTest {
        class RenewingDevices : DeviceIdentitySource {
            var generation = 0
            val renewals = mutableListOf<String>()
            var current = DeviceSnapshot(identity, DeviceProfile.DEFAULT, cdid = "test-cdid")
            override fun snapshot(): DeviceSnapshot = current
            override suspend fun ensure(): DeviceSnapshot = current
            override suspend fun renew(reason: String): DeviceSnapshot {
                renewals += reason
                generation++
                current = DeviceSnapshot(
                    DeviceIdentity("712345678901234567$generation", "812345678901234567$generation"),
                    DeviceProfile.DEFAULT,
                    cdid = "test-cdid",
                )
                return current
            }
        }
        val devices = RenewingDevices()
        val transport = FakeTransport { throw UpstreamError.EmptyBody() }
        val repo = ContentRepository(transport, devices, DecoderCapabilities { true })

        assertFailsWith<UpstreamError.EmptyBody> { repo.stream("123", 720) }

        assertEquals("每台设备 2 次尝试、换 2 台（共 3 台）", 6, transport.urls.size)
        assertEquals(listOf("playback-empty", "playback-empty"), devices.renewals)
        val ids = transport.urls.map { Regex("device_id=(\\d+)").find(it)!!.groupValues[1] }
        assertEquals(
            "同一设备连续两次，换设备后换新 device_id",
            listOf(identity.deviceId, identity.deviceId, "7123456789012345671", "7123456789012345671", "7123456789012345672", "7123456789012345672"),
            ids,
        )
        assertTrue("URL 与签名器一起换到新身份", transport.urls[2].contains("iid=8123456789012345671"))
    }

    /** 换不了设备（固定身份 / 注册失败）：同设备 2 次后如实上抛空体。 */
    @Test
    fun emptyBodyStopsWhenRenewIsUnavailable() = runTest {
        val repo = repository { throw UpstreamError.EmptyBody() }

        assertFailsWith<UpstreamError.EmptyBody> { repo.stream("123", 720) }

        assertEquals("换不了设备就只试同设备 2 次", 2, transport!!.requests.size)
    }

    @Test
    fun streamRiskControlCodeBecomesRiskControl() = runTest {
        val repo = repository { """{"Code":9,"data":{}}""" }
        val e = assertFailsWith<UpstreamError.RiskControl> { repo.stream("123", 1080) }
        assertEquals(9, e.code)
    }

    /**
     * 平台明确要求换设备（263175）→ 换一台重试一次。
     *
     * 这是"一台设备只注册一次，平台让换才换"的落地点：平台要求换设备时 renew 一次并重试一次（无冷却）。
     */
    @Test
    fun deviceRejectedCodeRenewsTheDeviceAndRetriesOnce() = runTest {
        var detailCalls = 0
        val renewals = mutableListOf<String>()
        val transport = FakeTransport { request ->
            if (request.url.contains("/novel/player/video_detail/")) detailCalls++
            if (detailCalls == 1) """{"code":263175,"data":{}}"""
            else route(request, search = "", detail = videoDetailResponse())
        }
        var current = DeviceSnapshot(identity, DeviceProfile.DEFAULT)
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot = current
            override suspend fun ensure(): DeviceSnapshot = current
            override suspend fun renew(reason: String): DeviceSnapshot {
                renewals += reason
                current = DeviceSnapshot(
                    identity = DeviceIdentity("7111111111111111111", "8111111111111111111"),
                    profile = DeviceProfile.of(1),
                    registeredAt = current.registeredAt,
                    renewedAt = 1L,
                )
                return current
            }
        }
        val repo = ContentRepository(transport, devices, DecoderCapabilities { true })
        val detail = repo.detail("7")

        assertEquals("重试后要正常返回", 3, detail.episodes.size)
        assertEquals("只重试一次", 2, detailCalls)
        assertEquals(listOf("risk-263175"), renewals)
        assertTrue(
            "重试必须用新身份签名：${transport.urls.last()}",
            transport.urls.last().contains("device_id=7111111111111111111"),
        )
    }

    /** 内容端点的空体不换设备（空体换设备只发生在取流层，由 StreamResolver 按上限处理）。 */
    @Test
    fun emptyBodyDoesNotRenewTheDevice() = runTest {
        var renewals = 0
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot = DeviceSnapshot(identity, DeviceProfile.DEFAULT)
            override suspend fun ensure(): DeviceSnapshot = snapshot()
            override suspend fun renew(reason: String): DeviceSnapshot? {
                renewals++
                return null
            }
        }
        val repo = ContentRepository(
            FakeTransport { throw UpstreamError.EmptyBody() },
            devices,
            DecoderCapabilities { true },
        )

        assertFailsWith<UpstreamError.EmptyBody> { repo.detail("7") }

        assertEquals("空体不换设备", 0, renewals)
    }

    @Test
    fun nonRiskFailuresDoNotReRegister() = runTest {
        var renewals = 0
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot = DeviceSnapshot(identity, DeviceProfile.DEFAULT)
            override suspend fun ensure(): DeviceSnapshot = snapshot()
            override suspend fun renew(reason: String): DeviceSnapshot? {
                renewals++
                return null
            }
        }
        val repo = ContentRepository(
            FakeTransport { """{"code":0,"data":{}}""" },
            devices,
            DecoderCapabilities { true },
        )
        assertFailsWith<UpstreamError.Shape> { repo.detail("7") }
        assertEquals("结构错误不是风控，不要换设备", 0, renewals)
    }

}
