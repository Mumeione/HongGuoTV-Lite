package com.hongguotv.lite.data.content

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Series
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.Fields
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上游 JSON → 模型的映射规则，样本结构与旧仓库测试一致（行为基准）。 */
class ParsersTest {

    // ---------- App 内搜索（tab_type=11 综合） ----------

    private fun appVideo(
        id: String,
        title: String,
        count: Int = 81,
        cover: String = "https://p3-reading-sign.fqnovelpic.com/novel-pic/abc~tplv-81nmtwyey9-superreso-aifit:600:0.image?lk3s=x&x-expires=1&x-signature=y",
        schema: String = """[{"name":"古装"},{"name":"玄幻"}]""",
    ) = JSONObject()
        .put("series_id", id).put("title", title).put("episode_cnt", count).put("cover", cover)
        .put("video_detail", JSONObject().put("series_id", id).put("series_title", title)
            .put("episode_cnt", count).put("series_cover", cover).put("series_intro", "简介")
            .put("episode_right_text", "共$count 集").put("category_schema", schema))

    private fun appBody(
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

    @Test
    fun appSearchPageReadsSingleAndSeriesCards() {
        val seriesCard = JSONObject().put(
            "lynx_data",
            JSONObject().put("cell_data", JSONArray(listOf(
                JSONObject().put("video_data", JSONArray().put(appVideo("2", "万妖图录传第二季", 53))),
                JSONObject().put("video_data", JSONArray().put(appVideo("3", "万妖图录传第三季", 58))),
            ))),
        )
        val page = Parsers.appSearchPage(appBody(
            rows = listOf(
                JSONObject().put("show_type", 369).put("video_data", JSONArray().put(appVideo("1", "万妖图录传第一季"))),
                JSONObject().put("show_type", 462).put("book_data", JSONArray()).put("book_id", "x"),
                seriesCard,
                // 重复的 id 只留第一张；脏 id / 空标题丢弃
                JSONObject().put("video_data", JSONArray().put(appVideo("1", "重复第一季"))),
                JSONObject().put("video_data", JSONArray().put(appVideo("bad", "脏 id"))),
                JSONObject().put("video_data", JSONArray().put(JSONObject().put("series_id", "9").put("title", ""))),
            ),
            hasMore = true,
            nextOffset = 6,
            searchId = "####11@20261231161740",
            passback = "6",
        ))
        assertEquals(listOf("1", "2", "3"), page.items.map { it.id })
        assertEquals("万妖图录传第一季", page.items[0].title)
        assertEquals("全 81 集", page.items[0].badge)
        assertEquals(81, page.items[0].episodeCount)
        assertEquals("简介", page.items[0].intro)
        assertEquals("古装 · 玄幻", page.items[0].tags)
        assertEquals(listOf(1, 2, 3), page.items.map { it.season })
        assertTrue("封面签名/变体参数原样保留（非 HEIC 不换变体）", page.items[0].cover.endsWith("x-signature=y"))
        assertTrue(page.hasMore)
        assertEquals(6, page.nextOffset)
        assertEquals("####11@20261231161740", page.searchId)
        assertEquals("6", page.passback)
    }

    @Test
    fun appSearchPageAcceptsLynxDataAsAJsonString() {
        val lynx = JSONObject().put("cell_data", JSONArray().put(
            JSONObject().put("video_data", JSONArray().put(appVideo("2", "万妖图录传第二季", 53))),
        ))
        val body = JSONObject().put("code", "0").put("search_tabs", JSONArray().put(
            JSONObject().put("tab_type", 11).put("has_more", 1).put("next_offset", "20")
                .put("data", JSONArray().put(JSONObject().put("lynx_data", lynx.toString()))),
        )).toString()
        val page = Parsers.appSearchPage(body)
        assertEquals(listOf("2"), page.items.map { it.id })
        assertTrue("数字/字符串两种 has_more 都认", page.hasMore)
        assertEquals(20, page.nextOffset)
    }

    @Test
    fun appSearchPageReturnsEmptyWhenShortPlayTabIsMissing() {
        val body = JSONObject().put("code", 0).put("search_tabs", JSONArray().put(JSONObject().put("tab_type", 29)))
            .toString()
        val page = Parsers.appSearchPage(body)
        assertTrue(page.items.isEmpty())
        assertFalse(page.hasMore)
    }

    @Test
    fun appSearchPageRequiresSearchTabsAndRejectsAFailureEnvelope() {
        assertThrows(UpstreamError.Shape::class.java) { Parsers.appSearchPage("""{"code":0}""") }
        assertThrows(UpstreamError.Shape::class.java) { Parsers.appSearchPage("<!doctype html><html></html>") }
        assertThrows(UpstreamError.RiskControl::class.java) { Parsers.appSearchPage("""{"code":110001,"message":"risk"}""") }
    }

    // ---------- App 联想 ----------

    @Test
    fun appSuggestListReadsQueryResultWords() {
        val body = JSONObject().put("code", 0).put("data", JSONObject()
            .put("query_result", JSONArray(listOf("万妖图录传第一季", "万妖图录传", "万妖图录")))
            .put("query_result_v2", JSONArray().put(JSONObject().put("name", "不该用到")))).toString()
        val list = Parsers.appSuggestList(body)
        assertEquals(listOf("万妖图录传第一季", "万妖图录传", "万妖图录"), list.map { it.keyword })
        assertTrue("纯词条联想没有直达目标", list.all { it.target == null })
    }

    @Test
    fun appSuggestListFallsBackToV2NamesAndDropsBlank() {
        val body = JSONObject().put("code", 0).put("data", JSONObject()
            .put("query_result", JSONArray())
            .put("query_result_v2", JSONArray(listOf(
                JSONObject().put("name", "万妖图录传"), JSONObject().put("name", "  "), JSONObject().put("name", "万妖图录传"),
            )))).toString()
        assertEquals(listOf("万妖图录传"), Parsers.appSuggestList(body).map { it.keyword })
    }

    // ---------- plan 季线 ----------

    private fun planCard(id: String, title: String, count: Int, tag: String?, seasonIndex: Int = 0) = JSONObject()
        .put(
            "video_data",
            JSONObject().put("series_id", id).put("title", title).put("episode_cnt", count)
                .put("cover", "https://img.example/c.jpg").put("season_index", seasonIndex),
        )
        .put("tag_info", if (tag == null) JSONObject() else JSONObject().put("text", tag))

    private fun planResponse(cards: List<JSONObject>): JSONArray = JSONArray()
        .put(JSONObject().put("show_type", 547).put("cell_name", "相关作品").put("video_data", JSONArray(cards)))

    @Test
    fun planCellCollectsTaggedSeasonsAndDropsSameIp() {
        val seasons = Parsers.planCell(planResponse(listOf(
            planCard("3", "测试书第八季", 80, "第8季"),
            planCard("4", "测试书第五季", 50, "第五季"),
            planCard("9", "同 IP 无季标签", 30, null),
            planCard("bad", "脏 id", 10, "第1季"),
        )))
        // 同 IP 与脏 id 都不进季线；季号取 tag_info 的权威值
        assertEquals(listOf(8, 5), seasons.map { it.first })
        assertEquals(listOf("3", "4"), seasons.map { it.second.id })
        assertEquals("全 80 集", seasons[0].second.badge)
        assertTrue(seasons[0].second.released)
    }

    @Test
    fun planCellMarksUnreleasedSeasons() {
        val seasons = Parsers.planCell(planResponse(listOf(planCard("5", "测试书第九季", 0, "第9季"))))
        assertFalse(seasons[0].second.released)
        assertEquals("未上线", seasons[0].second.badge)
    }

    /**
     * 2026-10-24 验收（第二次）：**同 IP 卡片一律不进季线**，哪怕它标题里带「第一季」。
     *
     * 实测相关作品里混着同 IP 作品的「3D 版第一季」「月落镇魔第二季」——它们各有各的季号，
     * 按标题兜底会把 37 张卡全塞进同一条季线（维护者截图：一屏全是「第一季」）。
     * 判定只看**服务端给的季号**：`tag_info.text` 能解析出「第N季」或带 `season_index` 才是本系列，
     * 写「同IP」的一律不是。
     */
    @Test
    fun planCellDropsSameIpCardsEvenWhenTheTitleCarriesASeasonTag() {
        val seasons = Parsers.planCell(planResponse(listOf(
            planCard("2", "测试书第二季", 64, "第2季", seasonIndex = 2),
            planCard("90", "测试书3D版第一季", 69, "同IP", seasonIndex = 1),
            planCard("91", "测试书：月落篇第二季", 58, "同IP", seasonIndex = 2),
        )))
        assertEquals(listOf("2"), seasons.map { it.second.id })
    }

    /** 卡片自带 `season_index` 时以它为准（标签是展示文案，可能写成「第九季」而序号是 9）。 */
    @Test
    fun planCellPrefersSeasonIndexOverTheTagText() {
        val seasons = Parsers.planCell(planResponse(listOf(planCard("3", "测试书", 80, "第2季", seasonIndex = 3))))
        assertEquals(listOf(3), seasons.map { it.first })
        assertEquals(3, seasons[0].second.season)
    }

    @Test
    fun planCellWithoutTheRelatedWorksCellIsEmpty() {
        val empty = JSONArray().put(JSONObject().put("show_type", 999).put("video_data", JSONArray()))
        assertEquals(0, Parsers.planCell(empty).size)
    }

    // ---------- 取流 ----------

    private fun videoList(vararg rows: Triple<Int, String, String>): JSONObject {
        val list = JSONObject()
        rows.forEachIndexed { index, (height, codec, url) ->
            list.put("video_$index", JSONObject().put("vheight", height).put("codec_type", codec).put("main_url", url))
        }
        return list
    }

    @Test
    fun qualityRowsSortDescendingAndDropIncompatibleCodecs() {
        val rows = Parsers.qualityRows(videoList(
            Triple(720, "bytevc2", "https://a/1"),
            Triple(1080, "ByteVC2", "https://a/2"),
            Triple(480, "h264", "https://a/3"),
            Triple(360, "bvc2", "https://a/4"),
        ))
        assertEquals(listOf(480), rows.map { it.height })
    }

    @Test
    fun qualityNumberReadsTheLegacyLabels() {
        assertEquals(1080, Parsers.qualityNumber("1080P"))
        // 1920/1024 是宽度标签，旧实现按表映射到高度口径
        assertEquals(1080, Parsers.qualityNumber("1920"))
        assertEquals(576, Parsers.qualityNumber("1024"))
        assertEquals(0, Parsers.qualityNumber("v9"))
    }

    @Test
    fun fallbackUrlAcceptsAllThreeHistoricShapes() {
        assertEquals(
            "https://cdn.example/v.mp4",
            Parsers.fallbackUrl(JSONObject().put("video_model", JSONObject().put("fallback_api", "https://cdn.example/v.mp4"))),
        )
        assertEquals(
            "https://cdn.example/v.mp4",
            Parsers.fallbackUrl(JSONObject().put("video_model", JSONObject().put("fallback_api", JSONArray().put("https://cdn.example/v.mp4")))),
        )
        assertEquals(
            "https://cdn.example/v.mp4",
            Parsers.fallbackUrl(JSONObject().put("video_model", """{"fallback_api":"https://cdn.example/v.mp4"}""")),
        )
    }

    @Test
    fun fallbackUrlRejectsNonHttps() {
        assertThrows(UpstreamError.Shape::class.java) {
            Parsers.fallbackUrl(JSONObject().put("video_model", JSONObject().put("fallback_api", "http://cdn.example/v.mp4")))
        }
    }

    // ---------- 批量端点（multi_video_model）的两种形态 ----------

    /** 批量桶内的 `video_list` 是数组：清晰度在 video_meta、密钥在 encrypt_info，要拍平成对象形态。 */
    @Test
    fun arrayVideoListIsFlattenedIntoTheLegacyShape() {
        val item = fun(def: String, codec: String, url: String) = JSONObject()
            .put("main_url", url)
            .put("video_meta", JSONObject().put("definition", def).put("vheight", 0).put("codec_type", codec))
            .put("encrypt_info", JSONObject().put("encrypt", true).put("spade_a", "spade-$def"))
        val info = JSONObject().put(
            "video_list",
            JSONArray(listOf(
                item("360p", "bytevc2", "https://cdn.example/360.mp4"),
                item("720p", "bytevc1", "https://cdn.example/720.mp4"),
                item("1080p", "h264", "https://cdn.example/1080.mp4"),
            )),
        )

        val rows = Parsers.qualityRowsFromInfo(info)

        assertEquals("不兼容编码要丢，其余按高度降序", listOf(1080, 720), rows.map { it.height })
        assertEquals("h264", rows[0].codecType)
        assertEquals("https://cdn.example/1080.mp4", rows[0].json.str(Fields.Stream.MAIN_URL))
        assertEquals("密钥要拍平到 spade_a", "spade-1080p", rows[0].json.str(Fields.Stream.SPADE_A))
    }

    /** 对象形态（旧端点二跳回来）走同一入口，行为不变。 */
    @Test
    fun objectVideoListStillWorksThroughTheSameEntry() {
        val info = JSONObject().put("video_list", videoList(Triple(720, "h264", "https://a/1")))
        assertEquals(listOf(720), Parsers.qualityRowsFromInfo(info).map { it.height })
    }

    @Test
    fun videoModelAcceptsBothStringAndObject() {
        assertEquals("https://cdn.example/v.mp4", Parsers.fallbackUrl(JSONObject()
            .put("video_model", """{"fallback_api":"https://cdn.example/v.mp4"}""")))
        assertEquals("https://cdn.example/v.mp4", Parsers.fallbackUrl(JSONObject()
            .put("video_model", JSONObject().put("fallback_api", "https://cdn.example/v.mp4"))))
        assertThrows(UpstreamError.Shape::class.java) { Parsers.videoModel(JSONObject()) }
    }

    @Test
    fun multiEntrySelectsTheBucketByVid() {
        val data = JSONObject()
            .put("100", JSONObject().put("expire_time", 1))
            .put("200", JSONObject().put("expire_time", 2))
        assertEquals(2, Parsers.multiEntry(data, "200").optInt("expire_time"))
        assertThrows(UpstreamError.Shape::class.java) { Parsers.multiEntry(data, "300") }
    }

    /** DASH：只有分片视频/音轨，没有 muxed 的 video_list。 */
    @Test
    fun dashOnlyIsRecognisedSeparately() {
        val dash = JSONObject().put(
            "dynamic_video_list",
            JSONArray().put(JSONObject().put("main_url", "https://cdn.example/v-only.mp4")),
        )
        assertTrue(Parsers.isDashOnly(dash))
        assertFalse(Parsers.isDashOnly(JSONObject().put("video_list", JSONArray())))
        assertFalse(Parsers.isDashOnly(JSONObject().put("video_list", videoList(Triple(720, "h264", "https://a/1")))))
    }
}
