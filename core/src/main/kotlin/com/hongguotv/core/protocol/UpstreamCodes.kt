package com.hongguotv.core.protocol

import org.json.JSONObject

/**
 * 上游业务码里与"重试 / 换设备"有关的那一批。
 *
 * 只收**我们会据此做决定**的码；其余码不在这里，默认行为是"不重试、不换设备"。
 * 加一个码只改 [RETRY_POLICY] / [RENEW_CODES] 这两张表，调用方按表查。
 */
object UpstreamCodes {

    /** 限流：message 里带禁言窗口（JSON）。 */
    const val FAST_REJECT = 100

    /** 频控 / 反爬规则命中：同一族，退避后重试。 */
    const val FREQUENCY_BLOCK = 101143
    const val HIT_SHARK_RULE = 101144

    /** SDK 码表里与限流同组、没有名字的那个码。 */
    const val SERVER_THROTTLE = 1000003

    /** 平台明确要求换设备的两个码（同一语义下发在两处）。 */
    const val RENEW_DEVICE = 263175
    const val RENEW_DEVICE_SECOND = 263176

    /** 退避重试的策略：指数退避，或先读禁言窗口。 */
    enum class RetryPolicy { BACKOFF, BAN_WINDOW }

    private val RETRY_POLICY = mapOf(
        FAST_REJECT to RetryPolicy.BAN_WINDOW,
        FREQUENCY_BLOCK to RetryPolicy.BACKOFF,
        HIT_SHARK_RULE to RetryPolicy.BACKOFF,
        SERVER_THROTTLE to RetryPolicy.BACKOFF,
    )

    /** 换设备判据的唯一来源。 */
    val RENEW_CODES = setOf(RENEW_DEVICE, RENEW_DEVICE_SECOND)

    /** 这个码能不能原地重试；null = 不能。 */
    fun retryPolicy(code: Int): RetryPolicy? = RETRY_POLICY[code]

    /**
     * 禁言窗口（毫秒）：`message` 是 `{"minBanTime":秒,"maxBanTime":秒,...}` 的 JSON 字符串。
     * 两个都给时取中值（官方客户端口径）；只给一个就用它；解不出来返回 null。
     */
    fun banWindowMs(message: String): Long? {
        if (message.isBlank()) return null
        val json = runCatching { JSONObject(message) }.getOrNull() ?: return null
        val min = json.optLong("minBanTime", 0L)
        val max = json.optLong("maxBanTime", 0L)
        val seconds = when {
            min > 0 && max > 0 -> (min + max) / 2
            min > 0 -> min
            max > 0 -> max
            else -> return null
        }
        return seconds * 1000
    }
}
