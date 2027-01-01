package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.port.needsNewDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 换设备门卫：内容请求与取流都拿着设备身份来执行，**什么时候该换设备、换几台、重试几次**
 * 只在这里的两套策略里决定；换新成功后就地回调刷新签名器与身份快照。
 *
 * 两套策略是有意不同的（码表与上限见下，理由见各方法注释）：
 *
 * | 入口 | 触发换设备的失败 | 单次最多换几台 | 同设备重试 |
 * | --- | --- | --- | --- |
 * | [content]（搜索/联想/详情/季线，及取流的外层） | 平台明确码 263175 / 263176（[needsNewDevice]） | 1 | 换新后重试 1 次 |
 * | [stream]（取流） | 200 空体（`EmptyBody`） | 2 | 同设备连续 2 次空体才换（间隔 300ms） |
 *
 * 不换设备、也不重试的失败原样上抛：空体在内容层不换（会刷设备数）、限流等几秒就好、
 * 结构/解密/HTTP 错误是上游或内容问题。取流的限流退避与换备源仍留在 [StreamResolver]；
 * 设备本身的注册、落盘、档案轮换与注册失败后 60 秒退避仍归 [DeviceSession]（本类只调
 * `ensure` / `renew`，不碰存储）。
 */
internal class DeviceGate(
    private val devices: DeviceIdentitySource,
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    /** 身份快照生效（首次注册 / 换新成功）时调用：ContentRepository 用它刷新签名器并作废旧搜索游标。 */
    private val onIdentity: (DeviceSnapshot) -> Unit = {},
    /** 同设备两次取流尝试之间的等待；测试注入假等待，不真睡。 */
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {

    /**
     * 内容请求：先确保有身份，再执行 [action]。
     *
     * **只有平台明确要求换设备（263175 / 263176）才 renew 并重试一次**；空体不在这里换：
     * 取流空体由 [stream] 按次数上限处理；限流、HTTP 错、结构变化一律原样上抛。
     * 换新失败（退避挡住或注册失败）时旧身份仍可用，抛回原来的失败。
     */
    suspend fun <T> content(action: suspend () -> T): T {
        onIdentity(devices.ensure())
        return try {
            action()
        } catch (error: UpstreamError) {
            if (!error.needsNewDevice) throw error
            val code = (error as UpstreamError.RiskControl).code
            val renewed = devices.renew("risk-$code") ?: throw error
            onIdentity(renewed)
            action()
        }
    }

    /**
     * 取流：在 [content] 的平台码换新规则之内，再叠一层「空体」策略——
     * 同一台设备连续两次 200 空体才换（间隔 300ms），一次取流最多换 [MAX_DEVICE_RESETS] 台；
     * 换新失败或次数用尽时抛最后一次空体。每次尝试前的限流退避 / 备源切换在 [StreamResolver] 里，
     * 不在门卫的职责内。
     */
    suspend fun <T> stream(attempt: suspend () -> T): T = content { streamWithEmptyBodyPolicy(attempt) }

    private suspend fun <T> streamWithEmptyBodyPolicy(attempt: suspend () -> T): T {
        var resets = 0
        while (true) {
            var lastEmpty: UpstreamError.EmptyBody? = null
            for (index in 0 until SAME_DEVICE_ATTEMPTS) {
                if (index > 0) pause(RETRY_DELAY_MS)
                try {
                    return attempt()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (empty: UpstreamError.EmptyBody) {
                    lastEmpty = empty
                    diagnostics.event("stream.empty", mapOf("attempt" to index + 1, "resets" to resets))
                }
            }
            if (resets >= MAX_DEVICE_RESETS) throw lastEmpty!!
            resets++
            if (!renew("playback-empty")) throw lastEmpty!!
            diagnostics.event("stream.device_reset", mapOf("reset" to resets))
        }
    }

    /** 换一台设备并让新身份生效；返回 false = 没换成（退避挡住或注册失败），旧身份不变。 */
    private suspend fun renew(reason: String): Boolean {
        val renewed = devices.renew(reason) ?: return false
        onIdentity(renewed)
        return true
    }

    private companion object {
        /** 同一设备连续两次 200 空体才换设备（openhongguo ResolvePlayback：2 次尝试、间隔 300ms）。 */
        const val SAME_DEVICE_ATTEMPTS = 2

        /** 同设备两次尝试之间的间隔（openhongguo media.go：sleep 300ms）。 */
        const val RETRY_DELAY_MS = 300L

        /** 一次取流最多换 2 台设备（openhongguo Options.DeviceResets 默认 2）。 */
        const val MAX_DEVICE_RESETS = 2
    }
}
