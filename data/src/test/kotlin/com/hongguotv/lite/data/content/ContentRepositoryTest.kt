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
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
 * 2026-10-24 起上游换了两条路：搜索走官网 `/api/search/result`（服务端分页，一页 10 条），
 * 取流走 `/novel/player/video_model/v1/`（`video_id` 单值）。后者要求设备身份不在黑名单里，
 * 所以这里的每个请求都带同一对注入的匿名身份。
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
        respond: (SignedRequest) -> String,
    ): ContentRepository {
        val transport = FakeTransport(respond)
        return ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = decoders,
            diagnostics = diagnostics,
        ).also { repo -> this.transport = transport }
    }

    private var transport: FakeTransport? = null

    // ---------- 样本 ----------

    private fun seriesJson(id: String, title: String, celebs: Boolean) = JSONObject()
        .put("series_id", id).put("series_name", title)
        .put("celebrities", if (celebs) JSONArray().put(JSONObject().put("nickname", "某演员")) else JSONArray())

    private fun searchBody(
        items: List<JSONObject>,
        page: Int = 1,
        pages: Int = 1,
        total: Int = items.size,
        hasMore: Boolean = false,
    ): String = JSONObject()
        .put("searchList", JSONArray(items))
        .put("pageNum", page)
        .put("totalPages", pages)
        .put("totalCount", total.toString())
        .put("hasMore", hasMore)
        .toString()

    private fun suggestBody(rows: List<JSONObject>): String = JSONObject()
        .put("suggest_list", JSONArray(rows))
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

    /** gzip 请求体 → JSON：握手与视频包 body 都是签名器压缩后发出的。 */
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
        request.url.contains("/api/search/result") -> search
        request.url.contains("/incent_resource/suggestion") -> suggest
        request.url.contains("/reading/bookapi/plan/") -> plan
        request.url.contains("/novel/player/video_detail/") -> detail
        request.url.contains("/multi_video_model/") -> multiFrom(model, requestVids(request))
        request.url.contains("/novel/player/video_model/") -> model
        request.url.startsWith("https://example.com/") -> streamInfo(JSONObject()
            .put("v0", JSONObject().put("vheight", 1080).put("codec_type", "h264").put("main_url", "https://example.com/a.mp4")))
        else -> throw IOException("未预期的请求：${request.url}")
    }

    // ---------- 搜索 ----------

    @Test
    fun searchReturnsOnePageWithUpstreamPaging() = runTest {
        val repo = repository { request ->
            route(request, search = searchBody(
                items = listOf(
                    seriesJson("1", "万妖图录传第一季", celebs = false),
                    seriesJson("2", "万妖图录传第二季", celebs = false),
                ),
                page = 1,
                pages = 21,
                total = 204,
                hasMore = true,
            ))
        }
        val out = repo.search("万妖图录传", ContentFilter.ALL)
        assertEquals(listOf("1", "2"), out.items.map { it.id })
        assertEquals(1, out.page)
        assertEquals(21, out.totalPages)
        assertEquals(204, out.totalCount)
        assertTrue(out.hasMore)
    }

    @Test
    fun searchAsksForTheRequestedPage() = runTest {
        val repo = repository { request ->
            route(request, search = searchBody(listOf(seriesJson("1", "某剧第二季", celebs = false)), page = 3))
        }
        val out = repo.search("某剧", ContentFilter.ALL, page = 3)
        assertEquals(3, out.page)
        val url = transport!!.urls.first()
        assertTrue("第 3 页要带 page=3：$url", url.contains("page=3"))
        // keyword 由 PlainSigner 统一编码，调用方不预编码
        assertTrue("关键词必须编码进 query：$url", url.contains("query=%E6%9F%90%E5%89%A7"))
    }

    @Test
    fun searchFiltersByMedia() = runTest {
        val repo = repository { request ->
            route(request, search = searchBody(listOf(
                seriesJson("1", "漫剧甲", celebs = false),
                seriesJson("2", "真人乙", celebs = true),
            )))
        }
        assertEquals(listOf("1"), repo.search("漫剧甲", ContentFilter.COMIC).items.map { it.id })
        assertEquals(listOf("2"), repo.search("漫剧甲", ContentFilter.SHORT).items.map { it.id })
        assertEquals(2, repo.search("漫剧甲", ContentFilter.ALL).items.size)
    }

    @Test
    fun emptySearchListIsAnEmptyResultNotAnError() = runTest {
        val repo = repository { request -> route(request, search = searchBody(emptyList())) }
        val out = repo.search("不存在的剧", ContentFilter.ALL)
        assertTrue(out.items.isEmpty())
        assertEquals(1, out.totalPages)
    }

    @Test
    fun searchUrlShapeIsOwnedByTheEndpointTable() = runTest {
        val repo = repository { request ->
            route(request, search = searchBody(listOf(seriesJson("1", "凡人测试书", celebs = false))))
        }
        repo.search("凡人", ContentFilter.ALL)
        val first = transport!!.urls.first()
        assertTrue("官网搜索接口：$first", first.startsWith("https://hongguoduanju.com/api/search/result?"))
        assertTrue(first.contains("aid=8662"))
        assertTrue(first.contains("page=1"))
    }

    @Test
    fun searchRejectsAnInvalidPage() = runTest {
        val repo = repository { request -> route(request, search = searchBody(emptyList())) }
        assertFailsWith<IllegalArgumentException> { repo.search("凡人", ContentFilter.ALL, page = 0) }
    }

    // ---------- 联想 ----------

    @Test
    fun suggestReadsTheWebsiteSuggestList() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/incent_resource/suggestion") -> suggestBody(listOf(
                    JSONObject().put("name", "凡人测试书").put("keyword", "凡人测试书")
                        .put("video_data", JSONObject().put("series_id", "1").put("series_cover", "https://img.example/a.jpg")),
                    JSONObject().put("name", "凡人修仙传").put("keyword", "凡人修仙传").put("video_data", JSONObject()),
                ))
                else -> throw IOException("不应请求其它端点")
            }
        }
        val list = repo.suggest("凡人")
        assertEquals(listOf("凡人测试书", "凡人修仙传"), list.map { it.keyword })
        assertEquals("1", list[0].target?.id)
        assertTrue("空 video_data 只能当查询词", list[1].target == null)
        assertTrue(transport!!.urls.first().contains("app_id=8662"))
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
                request.url.contains("/api/search/result") -> searchBody(listOf(
                    JSONObject().put("series_id", "9").put("series_name", "魏家测试书")
                        .put("episode_cnt", 56).put("celebrities", JSONArray()),
                    JSONObject().put("series_id", "1").put("series_name", "魏家测试书分宗篇")
                        .put("episode_cnt", 90).put("celebrities", JSONArray()),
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
                request.url.contains("/api/search/result") -> searchBody(listOf(
                    JSONObject().put("series_id", "1").put("series_name", "魏家测试书分宗篇")
                        .put("episode_cnt", 90).put("celebrities", JSONArray()),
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
    fun streamUsesTheBatchRouteWithTheInjectedIdentity() = runTest {
        val repo = repository { request -> route(request, search = "") }
        repo.stream("123", 1080)
        val first = transport!!.urls.first()
        assertTrue(
            "首选批量端点（reading.snssdk.com）：$first",
            first.startsWith("https://reading.snssdk.com/novel/player/multi_video_model/player/v1"),
        )
        // 身份是注入的那一对；内置的固定值已被平台拉黑（字面量：LEGACY 已收进 core 测试作用域）
        assertTrue("必须带注入的 device_id：$first", first.contains("device_id=${identity.deviceId}"))
        assertFalse("不能带内置身份：$first", first.contains("1905892595378490"))
    }

    /** 批量请求要带"当前 + 后续两集"：顺序表来自详情，凑不出就只发自己。 */
    @Test
    fun batchCarriesTheCurrentAndTheNextTwoEpisodes() = runTest {
        val repo = repository { request -> route(request, search = "", detail = videoDetailResponse()) }
        repo.detail("7") // 顺序：100、500、900
        repo.stream("500", 720)

        val batch = transport!!.requests.first { it.url.contains("/multi_video_model/") }
        assertEquals(listOf("500", "900"), requestVids(batch))
        assertTrue("必须是 POST", batch.method == HttpMethod.POST)
        assertTrue("body 要 gzip：${batch.headers}", batch.headers["Content-Encoding"] == "gzip")
    }

    /** 同批里其它集在第一次响应里就带了 video_list：预取必须命中缓存，不再发一次签名请求。 */
    @Test
    fun prefetchHitsTheBatchCacheWithoutASecondRequest() = runTest {
        val repo = repository { request ->
            when {
                request.url.contains("/novel/player/video_detail/") -> videoDetailResponse()
                request.url.contains("/multi_video_model/") -> multiDirect(requestVids(request))
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        repo.detail("7") // 顺序：100、500、900 —— 批量请求因此一次带回三集
        val transport = transport!!
        val first = repo.stream("100", 720)
        assertEquals("https://cdn.example/100-720.mp4", first.url)
        val afterFirst = transport.requests.size

        val next = repo.stream("500", 720)
        assertEquals("预取不该再发请求", afterFirst, transport.requests.size)
        assertEquals("https://cdn.example/500-720.mp4", next.url)
    }

    /** 批量端点结构性失败 → 回退旧端点；用户侧的播放不受影响。 */
    @Test
    fun batchFailureFallsBackToTheLegacyEndpoint() = runTest {
        var multiCalls = 0
        val repo = repository { request ->
            when {
                request.url.contains("/multi_video_model/") -> {
                    multiCalls++
                    """{"BaseResp":{"StatusCode":0},"code":0,"data":{}}"""
                }
                request.url.contains("/novel/player/video_model/") -> videoModelResponse()
                request.url.startsWith("https://example.com/") -> streamInfo(JSONObject()
                    .put("v0", JSONObject().put("vheight", 720).put("codec_type", "h264").put("main_url", "https://example.com/a.mp4")))
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        val info = repo.stream("123", 720)

        assertEquals("https://example.com/a.mp4", info.url)
        assertEquals(1, multiCalls)
        assertTrue(
            "回退必须真的打旧端点：${transport!!.urls}",
            transport!!.urls.any { it.contains("/novel/player/video_model/") },
        )
    }

    /** 连续两次端点级失败后粘住旧端点：不能每集都白等一次批量请求。 */
    @Test
    fun repeatedBatchFailuresStickToTheLegacyEndpoint() = runTest {
        var multiCalls = 0
        val repo = repository { request ->
            when {
                request.url.contains("/multi_video_model/") -> {
                    multiCalls++
                    """{"BaseResp":{"StatusCode":0},"code":0,"data":{}}"""
                }
                request.url.contains("/novel/player/video_model/") -> videoModelResponse()
                request.url.startsWith("https://example.com/") -> streamInfo(JSONObject()
                    .put("v0", JSONObject().put("vheight", 720).put("codec_type", "h264").put("main_url", "https://example.com/a.mp4")))
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        listOf("100", "500", "900").forEach { repo.stream(it, 720) }

        assertEquals("两次失败后不再试批量", 2, multiCalls)
    }

    /** 设备码只换设备、不换端点：换新失败（冷却中）时原样上抛，不额外打旧端点。 */
    @Test
    fun deviceRejectedCodeDoesNotFallBackToTheLegacyEndpoint() = runTest {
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
        assertEquals("不换端点：只有一次批量请求", 1, transport.urls.size)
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

    /**
     * 启动画像必须在**注册之后**签名：全新安装时构造期的快照为空，
     * 那时 signers 里只有无签名通道，会话批的四个 full 端点会全部静默失败。
     */
    @Test
    fun startPortraitsRegistersBeforeSigning() = runTest {
        var current: DeviceSnapshot? = null
        val devices = object : DeviceIdentitySource {
            override fun snapshot(): DeviceSnapshot? = current
            override suspend fun ensure(): DeviceSnapshot =
                DeviceSnapshot(identity, DeviceProfile.DEFAULT).also { current = it }
            override suspend fun renew(reason: String): DeviceSnapshot? = null
        }
        val transport = FakeTransport { "{}" }
        val repo = ContentRepository(
            http = transport,
            devices = devices,
            decoders = DecoderCapabilities { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.startPortraits()

        val settings = transport.requests.single { it.url.contains("/service/settings/v3/") }
        assertTrue("必须带注册下发的身份：${settings.url}", settings.url.contains("device_id=${identity.deviceId}"))
    }

    /**
     * 冷启批要真的凑满 12 条：client_report 的信封要用设备档案（channel/机型/版本/cdid），
     * 组装层不把快照交给画像，四条打点会被静默跳过——生产上冷启批退化成 8 条，与热启同形。
     */
    @Test
    fun coldStartSendsTheWholeTwelveRequestBatch() = runTest {
        val transport = FakeTransport { "{}" }
        val repo = ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = DecoderCapabilities { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.startPortraits()

        val portraits = transport.urls.filter { url ->
            listOf("/service/settings/v3/", "/abtest3-misc.zijieapi.com/", "/reading/bookapi/").any(url::contains)
        }
        assertEquals("冷启批 12 条：$portraits", 12, portraits.size)
        assertEquals(
            "四条打点一条都不能少",
            4,
            portraits.count { it.contains("/reading/bookapi/client_report/v") },
        )
        assertEquals(
            "history 六种 book_type 都要发",
            6,
            portraits.count { it.contains("/reading/bookapi/read_history/list/v") },
        )
    }

    /**
     * 取流握手组：一次真实 player/v1 前后必须依次出现
     * enter_undertake → video_model(844) → detailPreload(845) → player/v1 →
     * videoPack(885) → comment(886) → multiPreload(891)。
     * 前置两发由握手的挂起等待保证在 player 之前完成。
     */
    @Test
    fun playbackHandshakeWrapsTheMultiPlayerInOfficialOrder() = runTest {
        val transport = FakeTransport { request ->
            when {
                request.url.contains("/novel/player/video_detail/") -> videoDetailResponse()
                request.url.contains("/novel/player/video_model/v1/") -> "{}"
                request.url.contains("/novel/player/multi_video_detail/preload/v1") -> "{}"
                request.url.contains("/novel/player/multi_video_model/player/v1") -> multiDirect(requestVids(request))
                request.url.contains("/reading/distribution/video_pack_fields/") -> "{}"
                request.url.contains("/novel/commentapi/comment/list/") -> "{}"
                request.url.contains("/novel/player/multi_video_model/preload/v1") -> "{}"
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        val repo = ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = DecoderCapabilities { true },
            diagnostics = SilentDiagnostics,
            clock = { 1_000_000L },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.detail("7")
        repo.onPlaybackPageEntered("7", "100", 0, 3)
        repo.stream("100", 720)

        val order = transport.requests.map { request ->
            when {
                request.url.contains("/reading/bookapi/client_report/v") -> "enter"
                request.url.contains("/novel/player/video_model/v1/") -> "video-model"
                request.url.contains("/novel/player/multi_video_detail/preload/v1") -> "detail-preload"
                request.url.contains("/novel/player/multi_video_model/player/v1") -> "player"
                request.url.contains("/reading/distribution/video_pack_fields/") -> "video-pack"
                request.url.contains("/novel/commentapi/comment/list/") -> "comment"
                request.url.contains("/novel/player/multi_video_model/preload/v1") -> "multi-preload"
                else -> "other"
            }
        }.filter { it != "other" }
        assertEquals(
            listOf("enter", "video-model", "detail-preload", "player", "video-pack", "comment", "multi-preload"),
            order,
        )

        val handshake = transport.requests.first { it.url.contains("/novel/player/video_model/v1/") }
        val model = bodyJson(handshake)
        assertEquals("video_model 844 用当前剧集 id", "7", model.getString("video_id"))
        assertEquals(1001, model.getInt("content_type"))

        val detailPreload = bodyJson(transport.requests.first { it.url.contains("/multi_video_detail/preload") })
        assertEquals("7", detailPreload.getString("series_id"))

        val pack = transport.requests.first { it.url.contains("/reading/distribution/video_pack_fields/") }
        assertEquals(HttpMethod.POST, pack.method)
        assertTrue("video_pack body 由调用方拼", pack.body != null)
        assertFalse("record 885 是明文 body", pack.headers.containsKey("Content-Encoding"))
        val packJson = JSONObject(String(pack.body!!, Charsets.UTF_8))
        assertEquals("video_playback", packJson.getString("pack_channel"))
        assertEquals(
            "当前剧 id 进 book_ids_map 1001",
            7L,
            packJson.getJSONObject("book_ids_map").getJSONArray("1001").getLong(0),
        )
        assertEquals(
            "当前 vid 进 item_ids_map 1004",
            100L,
            packJson.getJSONObject("item_ids_map").getJSONArray("1004").getLong(0),
        )

        val comment = transport.requests.first { it.url.contains("/novel/commentapi/comment/list/") }
        assertEquals("4", comment.headers["comment-source"])
        assertEquals("26", comment.headers["server-channel"])
        assertEquals("7", bodyJson(comment).getJSONObject("business_param").getString("book_id"))
        assertEquals(
            "评论 path 用当前剧 id",
            "https://reading.snssdk.com/novel/commentapi/comment/list/7/v1",
            comment.url.substringBefore('?'),
        )
    }

    /**
     * **只调用 [ContentRepository.stream] 的路径**零画像请求：播放页的观剧上报走独立的数据桥
     * （`onPlaybackPageEntered/Started/Stopped`，回归在 CompanionTrafficTest 与
     * PlaybackSessionTest），取流本身不加任何 cue/plan 或播放期上报。
     *
     * 顺带把"被裁端点"的回归也钉在这里：bookmall / content_extra_infos /
     * search/tab 在取流路径同样不得出现；history 写端点只能由播放数据桥触发，不能由
     * stream 自己发。
     */
    @Test
    fun streamingSendsNoPortraitRequests() = runTest {
        val transport = FakeTransport { request ->
            when {
                request.url.contains("/novel/player/video_detail/") -> videoDetailResponse()
                request.url.contains("/multi_video_model/") -> multiDirect(requestVids(request))
                else -> throw IOException("未预期的请求：${request.url}")
            }
        }
        val repo = ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = DecoderCapabilities { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.detail("7")
        repo.stream("100", 720)
        repo.stream("500", 1080)

        val played = transport.urls.dropWhile { !it.contains("/novel/player/video_detail/") }
        assertTrue("播放路径只该有取流请求：$played", played.all { it.contains("/novel/player/") })
        assertTrue(
            "播放场景零画像请求：${transport.urls}",
            transport.urls.none { url ->
                listOf("/service/settings/v3/", "/reading/bookapi/", "/abtest3-misc.zijieapi.com/").any(url::contains)
            },
        )
        transport.urls.forEach { url ->
            assertTrue("bookmall 不该出现：$url", !url.contains("bookmall"))
            assertTrue("content_extra_infos 不该出现：$url", !url.contains("content_extra_infos"))
            assertTrue("read_history 写路径不该出现：$url", !url.contains("read_history/update"))
            assertTrue("search/tab 不该出现：$url", !url.contains("search/tab"))
        }
    }

    /** 当前请求的那一集不进缓存：重进播放必须重新取，缓存只服务"同批带回的其它集"。 */
    @Test
    fun theRequestedEpisodeIsNotCached() = runTest {
        val repo = repository { request -> multiDirect(requestVids(request)) }

        repo.stream("100", 720)
        repo.stream("100", 720)

        assertEquals("当前集不该命中缓存", 2, transport!!.requests.size)
    }

    /** 200 空体是设备被拦，不是端点坏了：一次请求都不多打，也不回退。 */
    @Test
    fun emptyBodyDoesNotFallBackToTheLegacyEndpoint() = runTest {
        val repo = repository { throw UpstreamError.EmptyBody() }

        assertFailsWith<UpstreamError.EmptyBody> { repo.stream("123", 720) }

        assertEquals("空体不该换端点", 1, transport!!.urls.size)
    }

    @Test
    fun streamRequestCarriesTheSingleVideoIdBody() {
        // FakeTransport 不暴露 body；这里用端点表直接验形状（body 只认 video_id 单值）
        val body = String(Endpoints["videoModel"].resolvedBody(mapOf("vid" to "123"))!!)
        assertTrue(body.contains(""""video_id":"123""""))
        assertFalse(body.contains("mixed_video_id_map"))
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
     * 这是"一台设备只注册一次，平台让换才换"的落地点：换新有 12 小时冷却，
     * 所以只重试一次，冷却在 DeviceSession 里。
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

    /** 空体不再换设备：它是流量画像问题，一集一换只会把设备数刷起来。 */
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

    /** 搜索批（方案 B，2026-10-31 主序修订）：联想首帧 = 打开搜索页，plan → cue 两连发；
     *  提交搜索不再发 plan（官方提交走 search/tab，维持 B 计划）。 */
    @Test
    fun suggestFiresTheSearchBatchPlanThenCue() = runTest {
        val transport = FakeTransport { request ->
            route(request, search = searchBody(emptyList()), suggest = suggestBody(emptyList()))
        }
        val repo = ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = DecoderCapabilities { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.suggest("魏")
        val batch = transport.urls.filter {
            it.contains("/reading/bookapi/plan/v?") || it.contains("/reading/bookapi/search/cue/v")
        }
        assertEquals("打开搜索页两连发", 2, batch.size)
        assertTrue("官方主序 plan 先 cue 后：$batch", batch[0].contains("/reading/bookapi/plan/v?"))
        val plan = batch[0]
        assertTrue("无历史时 search_histories 整个省略：$plan", !plan.contains("search_histories"))
        assertTrue("from=search_input_page", plan.contains("from=search_input_page"))

        repo.suggest("魏家")
        assertEquals("同一会话不重发", 2, transport.urls.count { it.contains("/reading/bookapi/plan/v?") || it.contains("/reading/bookapi/search/cue/v") })
    }

    /** 搜索提交记录真实词：下个前台会话打开搜索页时，plan 的 search_histories 带上它。 */
    @Test
    fun searchSubmitFeedsTheNextSearchBatchHistory() = runTest {
        val transport = FakeTransport { request ->
            route(request, search = searchBody(emptyList()), suggest = suggestBody(emptyList()))
        }
        val repo = ContentRepository(
            http = transport,
            devices = FixedDeviceIdentity(DeviceSnapshot(identity, DeviceProfile.DEFAULT)),
            decoders = DecoderCapabilities { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        repo.search("魏家逆子成首辅", ContentFilter.ALL)
        assertEquals("提交搜索不发 plan", 0, transport.urls.count { it.contains("/reading/bookapi/plan/v?") })

        // 退后台→回前台 = 新前台会话，再进搜索页：历史词进 search_histories
        repo.stopPortraits()
        repo.startPortraits()
        repo.suggest("魏")
        val plan = transport.urls.single { it.contains("/reading/bookapi/plan/v?") }
        assertTrue(
            "历史词进 search_histories：$plan",
            plan.contains("search_histories=%5B%22%E9%AD%8F%E5%AE%B6%E9%80%86%E5%AD%90%E6%88%90%E9%A6%96%E8%BE%85%22%5D"),
        )
    }
}
