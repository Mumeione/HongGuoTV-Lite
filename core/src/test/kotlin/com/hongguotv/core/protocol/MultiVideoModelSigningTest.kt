package com.hongguotv.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/**
 * 批量取流端点的请求形状。
 *
 * 三条硬约束（协议口径见 PROTOCOL.md「端点表」与「取流」）：
 * 1. body 是**调用方拼的 JSON**，表里没有模板；
 * 2. 发送前 gzip，并补 `Content-Encoding: gzip`；
 * 3. `x-ss-stub` 覆盖**压缩后**的字节——顺序颠倒（先算 stub 再压缩）服务端直接拒。
 *
 * 这里只断言"发出去的东西长什么样"，不断言 Signer 内部怎么算。
 */
class MultiVideoModelSigningTest {

    private val identity = DeviceIdentity("7123456789012345678", "8123456789012345678")

    private fun signer() = FullSuiteSigner(identity, DeviceProfile.DEFAULT)

    /** 与官方抓包同形状的最小 body：biz_param + dr_scene + 单桶多 vid。 */
    private val body = """
        {"biz_param":{"detail_page_version":0,"device_level":3,"disable_digg_stat":false,
        "disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,
        "use_os_player":false,"use_server_dns":true,"use_server_dns_scene":"cold_start_stage",
        "video_platform":1024},"dr_scene":"player",
        "mixed_video_id_map":{"1004":["7100000000000000001","7100000000000000002"]}}
    """.trimIndent().replace("\n", "").toByteArray()

    @Test
    fun batchBodyIsGzippedAndTheStubCoversTheSentBytes() {
        val request = signer().signWithBody(Endpoints["videoMultiPlayer"], emptyMap(), body)

        assertEquals(HttpMethod.POST, request.method)
        assertEquals("gzip", request.headers["Content-Encoding"])
        assertTrue("主 host 是 reading：${request.url}", request.url.startsWith("https://reading.snssdk.com/"))

        val sent = request.body!!
        assertArrayEquals("发出的字节解压后必须还是原文", body, gunzip(sent))
        assertEquals(
            "stub 必须按压缩后的字节算",
            digest("MD5", sent).hex().uppercase(),
            request.headers["x-ss-stub"],
        )
        assertNotEquals(
            "按明文算 stub 是错的",
            digest("MD5", body).hex().uppercase(),
            request.headers["x-ss-stub"],
        )
    }

    @Test
    fun fallbackHostKeepsThePathAndSignsAgain() {
        val alternate = Endpoints["videoMultiPlayer"].onFallbackHost()!!
        val request = signer().signWithBody(alternate, emptyMap(), body)

        assertTrue("备源是 api5-normal：${request.url}", request.url.startsWith("https://api5-normal.fqnovel.com/"))
        assertTrue(
            "path 不变：${request.url}",
            request.url.contains("/novel/player/multi_video_model/player/v1?"),
        )
        assertEquals("gzip", request.headers["Content-Encoding"])
    }

    @Test
    fun preloadSharesTheSameShape() {
        val request = signer().signWithBody(Endpoints["videoMultiPreload"], emptyMap(), body)
        assertTrue(request.url.contains("/multi_video_model/preload/v1?"))
        assertEquals("gzip", request.headers["Content-Encoding"])
    }

    /** binary POST 忘了给 body 必须响亮失败：空 body 的 POST 比不发更招风控。 */
    @Test
    fun missingBodyForBinaryPostFailsLoudly() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            signer().signWithBody(Endpoints["videoMultiPlayer"], emptyMap(), null)
        }
        assertTrue("报错要点名端点：${error.message}", error.message.orEmpty().contains("videoMultiPlayer"))
    }

    @Test
    fun unsignedChannelRejectsBody() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            PlainSigner().signWithBody(Endpoints["siteSearch"], emptyMap(), body)
        }
        assertTrue("报错要点名端点：${error.message}", error.message.orEmpty().contains("siteSearch"))
    }

    @Test
    fun registryDispatchesBodySigningToTheFullSuite() {
        val registry = SignerRegistry(listOf(signer(), PlainSigner()))
        val request = registry.sign("videoMultiPlayer", emptyMap(), body)
        assertEquals("gzip", request.headers["Content-Encoding"])
        assertTrue(request.url.startsWith("https://reading.snssdk.com/"))
    }

    private fun gunzip(data: ByteArray): ByteArray =
        GZIPInputStream(data.inputStream()).use { input ->
            ByteArrayOutputStream().also { out -> input.copyTo(out) }.toByteArray()
        }
}
