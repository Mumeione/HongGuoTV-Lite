package com.hongguotv.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端点表的结构约束。
 *
 * 这些断言的价值不在"测了解析器"，而在：表是可以手改的数据文件，改错一个字段在编译期
 * 完全看不出来，只会在实机上变成 200 空体。所以把"表必须满足的形状"钉在这里。
 */
class EndpointsTest {

    @Test
    fun bundledTableLoads() {
        assertEquals(
            setOf(
                "deviceRegister", "suggest", "seasonLine", "detail", "siteSearch", "videoModel",
                "videoModelHandshake", "videoMultiPlayer", "videoMultiPreload",
                "multiVideoDetailPreload", "videoPackPlayback", "commentList",
                "companionSettings", "companionAbtest", "companionCue", "companionHistory",
                "companionReport", "companionPlanSearch", "historyUpdate", "progressUpload",
            ),
            Endpoints.all.keys,
        )
        assertEquals(
            setOf("content", "stream", "reading", "api5", "is", "abtest", "site", "log"),
            Endpoints.hosts.keys,
        )
    }

    @Test
    fun everyEndpointIsWellFormed() {
        Endpoints.all.values.forEach { endpoint ->
            assertTrue("${endpoint.id} 的 base 必须是绝对地址", endpoint.base.startsWith("https://"))
            assertTrue("${endpoint.id} 的 base 不该带 query", !endpoint.base.contains('?'))
            when (endpoint.method) {
                HttpMethod.POST -> if (endpoint.binary) {
                    assertNull("${endpoint.id} 的 body 由调用方给，不该有模板", endpoint.bodyTemplate)
                } else {
                    assertNotNull("${endpoint.id} 是 POST，必须带 body 模板", endpoint.bodyTemplate)
                }
                HttpMethod.GET -> assertNull("${endpoint.id} 是 GET，不该带 body 模板", endpoint.bodyTemplate)
            }
        }
    }

    /** base 由 host + path 拼好，调用方不必再持有 hosts 表。 */
    @Test
    fun baseIsResolvedFromHostAndPath() {
        assertEquals(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/",
            Endpoints["videoModel"].base,
        )
        assertEquals(
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/",
            Endpoints["detail"].base,
        )
    }

    @Test
    fun contentEndpointsShareTheDeviceProfile() {
        listOf("seasonLine", "detail", "videoModel").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 用完整套件", SignerKind.FULL, endpoint.signer)
            assertEquals("$id 并入公共设备常量", QueryProfile.DEVICE, endpoint.queryProfile)
        }
    }

    @Test
    fun siteEndpointsAreUnsignedAndCarryTheirOwnQuery() {
        listOf("suggest", "siteSearch").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 走无签名通道", SignerKind.NONE, endpoint.signer)
            assertEquals("$id 不并入设备常量", QueryProfile.NONE, endpoint.queryProfile)
            assertFalse("$id 是官网接口，query 里不该有 ts", endpoint.query.any { it.first == "ts" })
        }
        assertTrue(Endpoints["suggest"].query.contains("app_id" to "8662"))
        assertTrue(Endpoints["siteSearch"].query.contains("page" to "\$page"))
    }

    @Test
    fun seasonLinePointsAtTheRelatedWorksCell() {
        val endpoint = Endpoints["seasonLine"]
        assertTrue(endpoint.base.contains("plan/v:version"))
        assertTrue(endpoint.query.contains("from" to "detail_page_more_related"))
        assertTrue(endpoint.query.contains("book_id" to "\$seriesId"))
    }

    @Test
    fun missingPlaceholderFailsLoudly() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            Endpoints["detail"].resolvedBody(emptyMap())
        }
        assertTrue("报错必须点名缺哪个参数：${error.message}", error.message.orEmpty().contains("seriesId"))
    }

    @Test
    fun postWithoutBodyIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) { Endpoints.load(tableOf(POST_WITHOUT_BODY)) }
        assertTrue(error.message.orEmpty().contains("body"))
    }

    @Test
    fun unknownSignerIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) { Endpoints.load(tableOf(UNKNOWN_SIGNER)) }
        assertTrue(error.message.orEmpty().contains("nope"))
    }

    @Test
    fun pathWithoutLeadingSlashIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { Endpoints.load(tableOf(RELATIVE_PATH)) }
    }

    /** path 占位符：表里允许写，最终地址由调用方填充（自建表仍可声明）。 */
    @Test
    fun pathPlaceholderIsFilledAtRequestTime() {
        val table = Endpoints.load(tableOf(PATH_WITH_PLACEHOLDER))
        val endpoint = table.endpoints.getValue("bad")
        assertTrue("base 仍是模板：${endpoint.base}", endpoint.base.endsWith("/search/\$keyword"))
        // url() 只填占位符不编码：编码是调用方的责任（统一走 urlEncode）
        assertEquals("https://example.com/search/%E5%87%A1%E4%BA%BA", endpoint.url(mapOf("keyword" to urlEncode("凡人"))))
        val error = assertThrows(IllegalArgumentException::class.java) { endpoint.url(emptyMap()) }
        assertTrue("报错必须点名缺哪个参数：${error.message}", error.message.orEmpty().contains("keyword"))
    }

    /** 官网搜索端点：无签名通道，query 带 keyword + page。 */
    @Test
    fun siteSearchGoesThroughTheUnsignedChannel() {
        val endpoint = Endpoints["siteSearch"]
        assertEquals(SignerKind.NONE, endpoint.signer)
        assertEquals(QueryProfile.NONE, endpoint.queryProfile)
        assertEquals(HttpMethod.GET, endpoint.method)
        assertTrue(endpoint.base.startsWith("https://hongguoduanju.com/api/search/result"))
        // keyword / page 都是 query 占位符：编码由 PlainSigner 统一做，调用方传原文
        assertEquals(listOf("aid" to "8662", "query" to "凡人", "page" to "2"), endpoint.resolvedQuery(mapOf(
            "keyword" to "凡人",
            "page" to "2",
        )))
    }

    @Test
    fun unknownHostIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) { Endpoints.load(tableOf(UNKNOWN_HOST)) }
        assertTrue(error.message.orEmpty().contains("nope"))
    }

    /** 批量取流：主 host = reading，备源 = api5（两族互通），body 自带且 gzip。 */
    @Test
    fun batchStreamEndpointsUseReadingWithApi5Fallback() {
        listOf("videoMultiPlayer", "videoMultiPreload").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 走完整套件", SignerKind.FULL, endpoint.signer)
            assertEquals("$id 并入公共设备常量", QueryProfile.DEVICE, endpoint.queryProfile)
            assertEquals("$id 是 POST", HttpMethod.POST, endpoint.method)
            assertTrue("$id 的 body 由调用方给", endpoint.binary)
            assertNull("$id 没有 body 模板", endpoint.bodyTemplate)
            assertTrue("$id 要 gzip", endpoint.gzipBody)
            assertTrue("$id 的 query 为空（参数全在 body 里）", endpoint.query.isEmpty())
            assertTrue("$id 主 host 是 reading：${endpoint.base}", endpoint.base.startsWith("https://reading.snssdk.com/"))
            val fallback = endpoint.onFallbackHost()
            assertTrue(
                "$id 的备源是 api5-normal：${fallback?.base}",
                fallback != null && fallback.base.startsWith("https://api5-normal.fqnovel.com/"),
            )
            assertEquals(
                "$id 的备用地址沿用同一个 path",
                "https://api5-normal.fqnovel.com" + endpoint.base.substringAfter("https://reading.snssdk.com"),
                fallback!!.base,
            )
        }
    }

    @Test
    fun fallbackHostIsOnlyUsedWhenAsked() {
        val endpoint = Endpoints["videoMultiPlayer"]
        assertNull("路径没切换时不该有备源副本的二段跳", endpoint.onFallbackHost()!!.onFallbackHost())
        assertEquals(
            "https://api5-normal.fqnovel.com/novel/player/multi_video_model/player/v1",
            endpoint.onFallbackHost()!!.base,
        )
    }

    @Test
    fun gzipOnGetIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            Endpoints.load(tableOf(GZIP_ON_GET))
        }
        assertTrue("报错要点名压缩：${error.message}", error.message.orEmpty().contains("压缩"))
    }

    @Test
    fun unknownFallbackHostIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            Endpoints.load(tableOf(UNKNOWN_FALLBACK))
        }
        assertTrue(error.message.orEmpty().contains("fallback"))
    }

    /** 配套画像：八个端点全部走完整套件 + 设备常量，settings 额外带 x-neptune。 */
    @Test
    fun companionEndpointsAreSignedDeviceRequests() {
        val expectedBases = mapOf(
            "companionSettings" to "https://is.snssdk.com/service/settings/v3/",
            "companionAbtest" to "https://abtest3-misc.zijieapi.com/common",
            "companionCue" to "https://api5-normal.fqnovel.com/reading/bookapi/search/cue/v",
            "companionHistory" to "https://api5-normal.fqnovel.com/reading/bookapi/read_history/list/v",
            "companionReport" to "https://api5-normal.fqnovel.com/reading/bookapi/client_report/v",
            "companionPlanSearch" to "https://api5-normal.fqnovel.com/reading/bookapi/plan/v",
            "historyUpdate" to "https://api5-normal.fqnovel.com/reading/bookapi/read_history/update/v",
            "progressUpload" to "https://api5-normal.fqnovel.com/reading/bookapi/read_progress/upload/v",
        )
        expectedBases.forEach { (id, base) ->
            val endpoint = Endpoints[id]
            assertEquals("$id 用完整套件", SignerKind.FULL, endpoint.signer)
            assertEquals("$id 并入公共设备常量", QueryProfile.DEVICE, endpoint.queryProfile)
            assertEquals("$id 要打抓包里的那个地址", base, endpoint.base)
        }
        assertEquals(
            setOf("x-neptune"),
            Endpoints["companionSettings"].headers.keys,
        )
        assertEquals(HttpMethod.POST, Endpoints["companionSettings"].method)
        assertTrue("settings 的 body 由调用方给（单个 0x00）", Endpoints["companionSettings"].binary)
        assertTrue("report 的 body 由调用方拼（信封 JSON），发送前 gzip", Endpoints["companionReport"].binary)
        assertTrue("report 要 gzip + x-ss-stub", Endpoints["companionReport"].gzipBody)
        listOf("historyUpdate", "progressUpload").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 是 POST", HttpMethod.POST, endpoint.method)
            assertTrue("$id 的 body 由调用方拼（当前剧/集动态）", endpoint.binary)
            assertTrue("$id 要 gzip + x-ss-stub", endpoint.gzipBody)
        }
        listOf("companionAbtest", "companionCue", "companionHistory", "companionPlanSearch").forEach { id ->
            assertEquals("$id 是 GET", HttpMethod.GET, Endpoints[id].method)
            assertTrue("$id 的请求头不该有额外项", Endpoints[id].headers.isEmpty())
        }
        assertTrue(
            "history 的 book_type 是占位符：官方每次爆发是同一形状的多个类型连发，不复制端点副本",
            Endpoints["companionHistory"].query.contains("book_type" to "\$bookType"),
        )
    }

    /** 取流握手组：四条新端点按 2026-10-31 官方 record 844/845/885/886 对齐。 */
    @Test
    fun handshakeEndpointsMatchTheCapturedShapes() {
        assertEquals(
            "https://reading.snssdk.com/novel/player/video_model/v1/",
            Endpoints["videoModelHandshake"].base,
        )
        assertEquals(
            "https://reading.snssdk.com/novel/player/multi_video_detail/preload/v1",
            Endpoints["multiVideoDetailPreload"].base,
        )
        assertEquals(
            "https://api5-normal.fqnovel.com/reading/distribution/video_pack_fields/video_playback/v1/",
            Endpoints["videoPackPlayback"].base,
        )
        assertEquals(
            "https://reading.snssdk.com/novel/commentapi/comment/list/\$bookId/v1",
            Endpoints["commentList"].base,
        )
        listOf("videoModelHandshake", "multiVideoDetailPreload", "commentList").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 是 POST", HttpMethod.POST, endpoint.method)
            assertTrue("$id 要 gzip", endpoint.gzipBody)
        }
        assertTrue(
            "video_model 握手 body 带 content_type=1001 且单 video_id 用剧 id",
            Endpoints["videoModelHandshake"].bodyTemplate!!.contains("\"content_type\":1001") &&
                Endpoints["videoModelHandshake"].bodyTemplate!!.contains("\"video_id\":\"\$seriesId\""),
        )
        assertTrue("detail preload body 带 image_shrink 固定串", Endpoints["multiVideoDetailPreload"].bodyTemplate!!.contains("image_shrink_datas_str"))
        assertEquals("video_pack 是 POST（record 885 实证，不是 GET）", HttpMethod.POST, Endpoints["videoPackPlayback"].method)
        assertTrue("video_pack 的 body 由调用方拼", Endpoints["videoPackPlayback"].binary)
        assertFalse("video_pack 官方样本是明文 body", Endpoints["videoPackPlayback"].gzipBody)
        assertEquals(setOf("comment-source", "server-channel"), Endpoints["commentList"].headers.keys)
    }

    private fun tableOf(endpoint: String): String =
        """{"hosts":{"h":"https://example.com"},"endpoints":{"bad":$endpoint}}"""

    private companion object {
        const val POST_WITHOUT_BODY =
            """{"host":"h","path":"/p","method":"POST","signer":"full","queryProfile":"device","query":[]}"""
        const val UNKNOWN_SIGNER =
            """{"host":"h","path":"/p","method":"GET","signer":"nope","queryProfile":"device","query":[]}"""
        const val RELATIVE_PATH =
            """{"host":"h","path":"p","method":"GET","signer":"full","queryProfile":"device","query":[]}"""

        // 原始字符串里反斜杠是字面量，所以用模板插入 $ 本身
        val PATH_WITH_PLACEHOLDER =
            """{"host":"h","path":"/search/${'$'}keyword","method":"GET","signer":"full","queryProfile":"device","query":[]}"""

        const val UNKNOWN_HOST =
            """{"host":"nope","path":"/p","method":"GET","signer":"full","queryProfile":"device","query":[]}"""

        const val GZIP_ON_GET =
            """{"host":"h","path":"/p","method":"GET","signer":"full","queryProfile":"device","query":[],"gzip":true}"""

        const val UNKNOWN_FALLBACK =
            """{"host":"h","fallbackHost":"nope","path":"/p","method":"POST","signer":"full","queryProfile":"device","query":[],"binary":true}"""
    }
}
