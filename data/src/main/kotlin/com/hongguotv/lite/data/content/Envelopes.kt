package com.hongguotv.lite.data.content

import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.Fields
import org.json.JSONObject

/**
 * 响应信封里的失败码。
 *
 * 内容端点与取流共用这一份：两处各写一遍时，码序恰好相反（一处 `code` 先、一处 `Code` 先），
 * 而且只有一处去读 `message`——结果就是"FAST_REJECT 的禁言窗口"看起来实现了、实际恒为空。
 *
 * 所有非 0 的业务码都建模成 [UpstreamError.RiskControl]（沿用既有错误类型），
 * "要不要重试 / 要不要换设备"由 `UpstreamCodes` 的表决定，不在这里分类。
 */
internal object Envelopes {

    fun failure(envelope: JSONObject): UpstreamError.RiskControl? {
        val base = envelope.optJSONObject(Fields.Envelope.BASE_RESP)
        val status = base?.optInt(Fields.Envelope.STATUS_CODE, 0) ?: 0
        val code = envelope.optInt(Fields.Envelope.CODE, envelope.optInt(Fields.Envelope.CODE_CAP, 0))
        val effective = if (status != 0) status else code
        if (effective == 0) return null
        // 禁言窗口在 message 里；不同端点把它放在三个位置之一，按序取第一个非空的
        val detail = sequenceOf(
            envelope.optString(Fields.Envelope.MESSAGE, ""),
            base?.optString(Fields.Envelope.MESSAGE, "").orEmpty(),
            base?.optString(Fields.Envelope.STATUS_MESSAGE, "").orEmpty(),
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        return UpstreamError.RiskControl(effective, detail)
    }
}
