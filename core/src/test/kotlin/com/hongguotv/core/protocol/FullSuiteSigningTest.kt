package com.hongguotv.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 完整签名套件的**请求组装**测试。
 *
 * [SignerTest] 只覆盖四个底层原语（hash / gorgon / helios / medusa）的向量比对，
 * 不覆盖 `sign()` 本身的组装逻辑：128 次 `_rticket` 试探、头集合、body 指纹。
 * 这一层出一个错，搜索与详情就会全线 403，而底层原语测试依然全绿。
 */
class FullSuiteSigningTest {

    private val now = 1_800_500_000_000L
    private fun signer() = Signer({ now }) { 0.5 }

    @Test
    fun producesCompleteHeaderSetForBodyRequest() {
        val body = """{"series_id":"123"}""".toByteArray()
        val headers = signer().sign("https://example.com/api", mapOf("q" to "测试"), body).headers

        listOf("x-gorgon", "x-helios", "x-medusa", "x-ladon", "x-argus", "lc", "passport-sdk-version").forEach {
            assertTrue("完整套件缺少 $it", headers.containsKey(it))
        }
        assertFalse("官方 GP 不发 x-tt-dt（record 885/945），空头也别带", headers.containsKey("x-tt-dt"))
        assertTrue("带 body 必须声明 Content-Type", headers.containsKey("Content-Type"))
        assertEquals("x-khronos 必须是秒", (now / 1000).toString(), headers["x-khronos"])
        assertEquals("x-ss-stub 必须是大写 MD5", digest("MD5", body).hex().uppercase(), headers["x-ss-stub"])
    }

    /** 只有 GET 才不带 body 相关头；带了反而会被拒。 */
    @Test
    fun omitsBodyHeadersForGetRequest() {
        val headers = signer().sign("https://example.com/api", mapOf("q" to "x"), null).headers
        assertFalse("无 body 不得带 x-ss-stub", headers.containsKey("x-ss-stub"))
        assertFalse("无 body 不得带 Content-Type", headers.containsKey("Content-Type"))
    }

    /**
     * ticket 循环是这套签名最反直觉的一处：`_rticket` 要一直试到 x-medusa field 13 命中
     * 已实现的分支（5 / 12）。命不中时服务端直接 200 空体，所以这里把它钉住。
     */
    @Test
    fun ticketLoopLandsOnImplementedField13Branch() {
        val body = """{"series_id":"123"}""".toByteArray()
        val request = signer().sign("https://example.com/api", mapOf("q" to "测试"), body)
        val query = request.url.substringAfter('?')

        val ts = query.split('&').first { it.startsWith("ts=") }.substringAfter('=').toInt()
        val variant = F13V5.variant(sm3(query.toByteArray()), digest("MD5", body), ts)
        assertTrue("field 13 分支必须是 5 或 12：$variant", variant == 5 || variant == 12)
        assertTrue("query 必须带 ts", query.split('&').any { it.startsWith("ts=") })
        assertTrue("query 必须带 _rticket", query.split('&').any { it.startsWith("_rticket=") })
    }

}
