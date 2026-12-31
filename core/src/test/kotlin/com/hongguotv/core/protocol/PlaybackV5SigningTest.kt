package com.hongguotv.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

/**
 * 播放 V5 请求的形状（`multi_video_model/player/v1`）。
 *
 * 硬约束（来自 openhongguo 0.4.2 的代码口径）：
 * 1. query 是 29 项固定顺序、`_rticket` 占第 4 项、**没有 `ts`**；
 * 2. body 是单 vid 字面量（device_level=1），先 gzip，`x-ss-stub` 与签名都覆盖压缩字节；
 * 3. 只发 V5 头（khronos/helios/medusa/ss-stub + 少量匿名头），**不发** argus/ladon/gorgon。
 */
class PlaybackV5SigningTest {

    private val identity = DeviceIdentity("7123456789012345678", "8123456789012345678")
    private val profile = DeviceProfile.DEFAULT
    private val vid = "7100000000000000001"
    private val now = 1_800_500_000_000L

    private fun signer(cookies: Map<String, String> = emptyMap()) = PlaybackV5Signer(
        identity = identity,
        profile = profile,
        cookies = cookies,
        cdid = "test-cdid",
        clock = { now },
        random = { 0.5 },
    )

    private fun request(cookies: Map<String, String> = emptyMap()) =
        signer(cookies).signWithBody(Endpoints["videoMultiPlayer"], emptyMap(), MultiVideoRequest.body(vid))

    private fun queryPairs(url: String): List<Pair<String, String>> =
        url.substringAfter('?').split('&').map { part ->
            val i = part.indexOf('=')
            java.net.URLDecoder.decode(part.substring(0, i), "UTF-8") to
                java.net.URLDecoder.decode(part.substring(i + 1), "UTF-8")
        }

    private fun gunzip(data: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

    @Test
    fun queryHasTheFixedTwentyNineFieldsInOrder() {
        val pairs = queryPairs(request().url)
        assertEquals(
            listOf(
                "device_platform", "os", "ssmix", "_rticket", "cdid", "channel", "aid", "app_name",
                "version_code", "version_name", "manifest_version_code", "update_version_code",
                "resolution", "dpi", "device_type", "device_brand", "language", "os_api", "os_version",
                "ac", "host_abi", "dragon_device_type", "pv_player", "compliance_status",
                "need_personal_recommend", "player_so_load", "is_android_pad_screen", "iid", "device_id",
            ),
            pairs.map { it.first },
        )
        val q = pairs.toMap()
        assertEquals("android", q["device_platform"])
        assertEquals("a", q["ssmix"])
        assertEquals("test-cdid", q["cdid"])
        assertEquals("googleplay", q["channel"])
        assertEquals("8662", q["aid"])
        assertEquals("novelread", q["app_name"])
        assertEquals("74332", q["version_code"])
        assertEquals("7.4.3.32", q["version_name"])
        assertEquals("74332", q["manifest_version_code"])
        assertEquals("74332", q["update_version_code"])
        assertEquals("2048*1536", q["resolution"])
        assertEquals("264", q["dpi"])
        assertEquals("Z500M", q["device_type"])
        assertEquals("asus", q["device_brand"])
        assertEquals("zh", q["language"])
        assertEquals("24", q["os_api"])
        assertEquals("7.0", q["os_version"])
        assertEquals("wifi", q["ac"])
        assertEquals("arm64-v8a", q["host_abi"])
        assertEquals("pad", q["dragon_device_type"])
        assertEquals("74332", q["pv_player"])
        assertEquals("0", q["compliance_status"])
        assertEquals("1", q["need_personal_recommend"])
        assertEquals("1", q["player_so_load"])
        assertEquals("1", q["is_android_pad_screen"])
        assertEquals(identity.installId, q["iid"])
        assertEquals(identity.deviceId, q["device_id"])
        assertFalse("V5 播放 query 没有 ts", q.containsKey("ts"))
        val ticket = q.getValue("_rticket").toLong()
        assertTrue("ticket 从 now 起逐毫秒步进：$ticket", ticket in now..(now + 1023))
        // query 命中的 field 13 分支必须是已实现的 5/12
        val sent = request().body!!
        val variant = F13V5.variant(sm3(request().url.substringAfter('?').toByteArray()), digest("MD5", sent), (now / 1000).toInt())
        assertTrue("命中已实现分支：$variant", variant == 5 || variant == 12)
    }

    @Test
    fun bodyIsGzippedAndTheStubCoversTheSentBytes() {
        val request = request()
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("gzip", request.headers["Content-Encoding"])
        assertEquals("application/json; charset=utf-8", request.headers["Content-Type"])
        assertTrue("主 host 是 reading：${request.url}", request.url.startsWith("https://reading.snssdk.com/"))

        val sent = request.body!!
        val plain = MultiVideoRequest.body(vid)
        assertArrayEquals("发出的字节解压后是 V5 单 vid body", plain, gunzip(sent))
        assertEquals("x-ss-stub 覆盖压缩后的字节", digest("MD5", sent).hex().uppercase(), request.headers["x-ss-stub"])
        assertNotEquals("按明文算 stub 是错的", digest("MD5", plain).hex().uppercase(), request.headers["x-ss-stub"])
    }

    @Test
    fun requestBodyMatchesTheV5Literal() {
        assertEquals(
            """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$vid"]},"dr_scene":"player"}""",
            String(MultiVideoRequest.body(vid), Charsets.UTF_8),
        )
    }

    @Test
    fun headersCarryV5SetAndNoLegacySignatureHeaders() {
        val request = request(cookies = mapOf("install_id" to identity.installId, "ttreq" to "1abc"))
        val h = request.headers
        assertEquals((now / 1000).toString(), h["x-khronos"])
        listOf("x-helios", "x-medusa", "x-ss-stub", "x-reading-request").forEach {
            assertTrue("缺少 $it", !h[it].isNullOrBlank())
        }
        // 不允许出现旧全家桶
        listOf("x-argus", "x-ladon", "x-gorgon", "x-ss-req-ticket", "x-tt-request-tag", "sdk-version", "passport-sdk-version", "x-tt-dt").forEach {
            assertFalse("V5 播放不该带 $it", h.containsKey(it))
        }
        assertEquals("application/json; charset=utf-8,application/x-protobuf", h["Accept"])
        assertEquals("0", h["x-xs-from-web"])
        assertEquals("8662", h["x-ss-dp"])
        assertEquals("101", h["lc"])
        assertEquals("install_id=${identity.installId}; ttreq=1abc", h["Cookie"])
        assertTrue("x-reading-request 是 <ticket>-<数字>：${h["x-reading-request"]}", Regex("\\d{13}-\\d+").matches(h["x-reading-request"]!!))

        val expectedUa = "com.phoenix.read.oversea.gp/74332 (Linux; U; Android 7.0; zh_CN; Z500M; Build/NRD90M; " +
            "Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
        assertEquals(expectedUa, h["User-Agent"])
        assertEquals(
            "签名与 stub 之外的字段组合是一套固定的 V5 头，不夹带旧头",
            setOf(
                "User-Agent", "Accept", "x-xs-from-web", "x-ss-dp", "lc", "x-reading-request",
                "x-khronos", "x-helios", "x-medusa", "Content-Type", "x-ss-stub", "Content-Encoding", "Cookie",
            ),
            h.keys,
        )
    }

    @Test
    fun noCookiesMeansNoCookieHeader() {
        assertFalse(request().headers.containsKey("Cookie"))
    }

    @Test
    fun fallbackHostKeepsPathAndSignsAgain() {
        val alternate = Endpoints["videoMultiPlayer"].onFallbackHost()!!
        val request = signer().signWithBody(alternate, emptyMap(), MultiVideoRequest.body(vid))
        assertTrue("备源是 api5-normal：${request.url}", request.url.startsWith("https://api5-normal.fqnovel.com/"))
        assertTrue(request.url.contains("/novel/player/multi_video_model/player/v1?"))
        assertEquals("gzip", request.headers["Content-Encoding"])
    }

    @Test
    fun missingBodyFailsLoudly() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            signer().signWithBody(Endpoints["videoMultiPlayer"], emptyMap(), null)
        }
        assertTrue(error.message.orEmpty().contains("videoMultiPlayer"))
    }

    @Test
    fun wrongSignerForEndpointIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            signer().signWithBody(Endpoints["detail"], emptyMap(), ByteArray(2))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FullSuiteSigner(identity, profile).signWithBody(Endpoints["videoMultiPlayer"], emptyMap(), ByteArray(2))
        }
    }

    @Test
    fun registryDispatchesPlaybackBodySigningToV5() {
        val registry = SignerRegistry(listOf(FullSuiteSigner(identity, profile), signer(), PlainSigner(profile)))
        val request = registry.sign("videoMultiPlayer", emptyMap(), MultiVideoRequest.body(vid))
        assertEquals("gzip", request.headers["Content-Encoding"])
        assertTrue(request.url.startsWith("https://reading.snssdk.com/"))
        assertFalse(request.headers.containsKey("x-argus"))
    }
}
