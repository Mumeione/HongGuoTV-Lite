package com.hongguotv.core.usecase

import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.UpstreamCodes

/**
 * 取流遇到限流时的原地重试节奏。
 *
 * 三条口径（与官方客户端一致）：
 * - 退避 `300ms × 2^n`，上限 5s；
 * - 总窗 10s：越过后不再原地等——重试是**原样重发同一签名 URL**，睡得比签名寿命还久没有意义；
 * - 禁言窗口比总窗还长时直接放弃，把决定权交给上层（用户看到"稍后再试"，而不是更久的转圈）。
 *
 * 不做抖动：同一台设备同时只有一条取流在重试，抖动只会让退避变慢，不会降低碰撞。
 * 纯函数：不 sleep、不读时钟，排期由调用方做（测试用虚拟时钟，不能真睡）。
 */
object StreamRetry {

    /** 原地重试的总时间窗。 */
    const val WINDOW_MS = 10_000L

    /** HTTP 层的限流码。 */
    private const val HTTP_TOO_MANY_REQUESTS = 429

    private const val BASE_MS = 300L
    private const val MAX_MS = 5_000L

    /** 业务码这一次该等多久再重发；null = 不该重试。 */
    fun delayMs(error: UpstreamError.RiskControl, attempt: Int): Long? =
        when (UpstreamCodes.retryPolicy(error.code)) {
            null -> null
            UpstreamCodes.RetryPolicy.BACKOFF -> backoffMs(attempt)
            UpstreamCodes.RetryPolicy.BAN_WINDOW -> {
                val ban = UpstreamCodes.banWindowMs(error.detail)
                if (ban == null) backoffMs(attempt) else ban.takeIf { it <= WINDOW_MS }
            }
        }

    /** HTTP 层的限流（429）同样按退避重来，其它状态码不重试。 */
    fun httpDelayMs(status: Int, attempt: Int): Long? =
        if (isRateLimited(status)) backoffMs(attempt) else null

    /** 429 是"等一等就好"，不是"端点坏了"，不该触发回退旧端点。 */
    fun isRateLimited(status: Int): Boolean = status == HTTP_TOO_MANY_REQUESTS

    /** 指数退避：300 / 600 / 1200 / 2400 / 4800，上限 5s。 */
    fun backoffMs(attempt: Int): Long = minOf(BASE_MS shl attempt.coerceIn(0, 5), MAX_MS)
}
