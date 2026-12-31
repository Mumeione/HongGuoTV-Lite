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
                "deviceRegister", "appSearch", "appSearchShort", "appSuggest", "seasonLine", "detail",
                "videoMultiPlayer",
            ),
            Endpoints.all.keys,
        )
        assertEquals(
            setOf("content", "reading", "api5", "log"),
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
            "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/",
            Endpoints["detail"].base,
        )
        assertEquals(
            "https://reading.snssdk.com/novel/player/multi_video_model/player/v1",
            Endpoints["videoMultiPlayer"].base,
        )
    }

    @Test
    fun contentEndpointsShareTheDeviceProfile() {
        listOf("appSearch", "appSearchShort", "appSuggest", "seasonLine", "detail").forEach { id ->
            val endpoint = Endpoints[id]
            assertEquals("$id 用完整套件", SignerKind.FULL, endpoint.signer)
            assertEquals("$id 并入公共设备常量", QueryProfile.DEVICE, endpoint.queryProfile)
        }
    }

    @Test
    fun appSearchEndpointsCarryTheirOwnBusinessQuery() {
        val all = Endpoints["appSearch"]
        assertEquals(HttpMethod.GET, all.method)
        assertEquals(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            all.base,
        )
        // 业务参数顺序即签名顺序：与 2026-12-31 探针实测通过的 App 搜索 query 一致
        assertEquals(
            listOf(
                "query", "tab_type", "count", "offset", "use_correct", "bookshelf_search_plan",
                "search_source", "tab_name", "bookstore_tab", "user_is_login",
            ),
            all.query.map { it.first },
        )
        assertEquals("11", all.query.first { it.first == "tab_type" }.second)
        assertTrue(Endpoints["appSearchShort"].query.contains("selected_items" to "content_type_short_play"))
        assertEquals("真人剧筛选在综合 tab 上", "11", Endpoints["appSearchShort"].query.first { it.first == "tab_type" }.second)
    }

    @Test
    fun appSearchResolvesPlaceholdersFromCallerValues() {
        val resolved = Endpoints["appSearch"].resolvedQuery(mapOf("keyword" to "凡人", "offset" to "6"))
        assertEquals("凡人", resolved.first { it.first == "query" }.second)
        assertEquals("6", resolved.first { it.first == "offset" }.second)
        val error = assertThrows(IllegalArgumentException::class.java) {
            Endpoints["appSearch"].resolvedQuery(emptyMap())
        }
        assertTrue("报错必须点名缺哪个参数：${error.message}", error.message.orEmpty().contains("keyword"))
    }

    @Test
    fun appSuggestCarriesThePrefixQuery() {
        val endpoint = Endpoints["appSuggest"]
        assertEquals(HttpMethod.GET, endpoint.method)
        assertTrue(endpoint.base.endsWith("/reading/bookapi/search/suggest/v1/"))
        assertEquals(listOf("q", "count", "search_source", "user_is_login"), endpoint.query.map { it.first })
        assertEquals("凡人", endpoint.resolvedQuery(mapOf("keyword" to "凡人")).first().second)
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

    @Test
    fun unknownHostIsRejected() {
        val error = assertThrows(IllegalArgumentException::class.java) { Endpoints.load(tableOf(UNKNOWN_HOST)) }
        assertTrue(error.message.orEmpty().contains("nope"))
    }

    /** 批量取流：主 host = reading，备源 = api5（两族互通），body 自带且 gzip。 */
    @Test
    fun batchStreamEndpointUsesReadingWithApi5Fallback() {
        val endpoint = Endpoints["videoMultiPlayer"]
        assertEquals("走播放 V5 签名", SignerKind.V5, endpoint.signer)
        assertEquals("公共参数由 V5 固定顺序自建，不走 VendorConstants", QueryProfile.NONE, endpoint.queryProfile)
        assertEquals("是 POST", HttpMethod.POST, endpoint.method)
        assertTrue("body 由调用方给", endpoint.binary)
        assertNull("没有 body 模板", endpoint.bodyTemplate)
        assertTrue("要 gzip", endpoint.gzipBody)
        assertTrue("表内 query 为空（29 项固定参数由 V5 签名器自建）", endpoint.query.isEmpty())
        assertTrue("主 host 是 reading：${endpoint.base}", endpoint.base.startsWith("https://reading.snssdk.com/"))
        val fallback = endpoint.onFallbackHost()
        assertTrue(
            "备源是 api5-normal：${fallback?.base}",
            fallback != null && fallback.base.startsWith("https://api5-normal.fqnovel.com/"),
        )
        assertEquals(
            "备用地址沿用同一个 path",
            "https://api5-normal.fqnovel.com" + endpoint.base.substringAfter("https://reading.snssdk.com"),
            fallback!!.base,
        )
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
