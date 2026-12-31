package com.hongguotv.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通用端点 `Signer.sign()` 的组装逻辑（底层向量在 [V5SigningTest] 里逐条比对）：
 * `_rticket` 逐毫秒步进命中 F13 分支、ts 秒与 ticket 毫秒一致、头由底层原语拼出来。
 */
class SignerTest {

    private val now = 1_800_500_000_000L
    private val body = """{"series_id":"123"}""".toByteArray()

    private fun signer() = Signer({ now }) { 0.5 }

    @Test
    fun ticketLoopLandsOnSupportedField13Branch() {
        val request = signer().sign("https://example.com/api", mapOf("q" to "测试一"), body)
        val query = request.url.substringAfter('?')
        val ts = query.split('&').first { it.startsWith("ts=") }.substringAfter('=').toInt()
        val ticket = query.split('&').first { it.startsWith("_rticket=") }.substringAfter('=').toLong()

        assertTrue("ticket 从 now 起逐毫秒步进：$ticket", ticket in now..(now + 255))
        assertEquals("ts 是 ticket 的秒", (ticket / 1000).toInt(), ts)
        val variant = F13V5.variant(sm3(query.toByteArray()), digest("MD5", body), ts)
        assertTrue("命中的必须是已实现分支 5/12：$variant", variant == 5 || variant == 12)
        assertTrue("x-khronos 跟 ts 一致", request.headers["x-khronos"] == ts.toString())
    }

    @Test
    fun headersAreBuiltFromTheSameQueryAndBody() {
        val request = signer().sign("https://example.com/api", mapOf("q" to "测试一"), body)
        val query = request.url.substringAfter('?')
        val ts = request.headers.getValue("x-khronos").toInt()

        // 注入 random=0.5：四个 32 位随机值都是 0x80000000 → gorgon=0（低 16 位），helios=0x80000000
        assertEquals(HeliosV5.sign(ts, 0x80000000.toInt()), request.headers["x-helios"])
        assertEquals(GorgonV5.sign(query, body, ts, 0), request.headers["x-gorgon"])
        // 真机布局的 x-medusa：base64 可解且长度稳定（内部含进程内递增计数，不能逐字节复算）
        val medusa = request.headers.getValue("x-medusa")
        assertTrue("x-medusa 应为 base64", medusa.length % 4 == 0 && medusa.isNotEmpty())
        }
}
