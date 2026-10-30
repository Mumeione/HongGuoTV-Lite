package com.hongguotv.core.usecase

import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.UpstreamCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 限流退避的口径：300ms×2ⁿ、上限 5s、总窗 10s、FAST_REJECT 读禁言窗口。
 * 纯函数，不 sleep——排期由调用方做，测试只断言"该等多久 / 该不该等"。
 */
class StreamRetryTest {

    private fun failure(code: Int, detail: String = "") = UpstreamError.RiskControl(code, detail)

    @Test
    fun nonRetryableCodeGetsNoDelay() {
        assertNull("内容不可用不重试", StreamRetry.delayMs(failure(101136), 0))
        assertNull("换设备码不重试", StreamRetry.delayMs(failure(UpstreamCodes.RENEW_DEVICE), 0))
    }

    @Test
    fun retryableCodesBackOffExponentiallyUntilTheCap() {
        val schedule = (0..6).map { StreamRetry.delayMs(failure(UpstreamCodes.FREQUENCY_BLOCK), it) }
        assertEquals(listOf(300L, 600L, 1200L, 2400L, 4800L, 5000L, 5000L), schedule)
    }

    @Test
    fun fastRejectUsesTheBanWindow() {
        val detail = """{"minBanTime":4,"maxBanTime":8,"banRate":1}"""
        assertEquals("取中值：(4+8)/2 秒", 6_000L, StreamRetry.delayMs(failure(UpstreamCodes.FAST_REJECT, detail), 0))
    }

    @Test
    fun fastRejectWithoutAWindowFallsBackToBackoff() {
        assertEquals(300L, StreamRetry.delayMs(failure(UpstreamCodes.FAST_REJECT, "频繁"), 0))
        assertEquals(600L, StreamRetry.delayMs(failure(UpstreamCodes.FAST_REJECT), 1))
    }

    @Test
    fun banWindowLongerThanTheTotalWindowIsNotRetried() {
        val detail = """{"minBanTime":20,"maxBanTime":40}"""
        assertNull("等 30 秒比签名寿命还长，不如直接失败", StreamRetry.delayMs(failure(UpstreamCodes.FAST_REJECT, detail), 0))
    }

    @Test
    fun banWindowAcceptsASingleBound() {
        assertEquals(5_000L, UpstreamCodes.banWindowMs("""{"minBanTime":5}"""))
        assertEquals(7_000L, UpstreamCodes.banWindowMs("""{"maxBanTime":7}"""))
    }

    @Test
    fun banWindowIgnoresGarbage() {
        assertNull(UpstreamCodes.banWindowMs(""))
        assertNull(UpstreamCodes.banWindowMs("频繁"))
        assertNull(UpstreamCodes.banWindowMs("""{"minBanTime":0,"maxBanTime":0}"""))
    }

    @Test
    fun httpTooManyRequestsBacksOffButOtherStatusesDoNot() {
        assertEquals(300L, StreamRetry.httpDelayMs(429, 0))
        assertEquals(1200L, StreamRetry.httpDelayMs(429, 2))
        assertNull(StreamRetry.httpDelayMs(500, 0))
        assertNull(StreamRetry.httpDelayMs(403, 0))
    }

    @Test
    fun totalWindowFitsFiveEscalatingWaits() {
        val total = (0..4).sumOf { StreamRetry.backoffMs(it) }
        assertEquals("300+600+1200+2400+4800", 9_300L, total)
        assertTrue("五次退避要落在 10 秒总窗内：$total", total <= StreamRetry.WINDOW_MS)
    }
}
