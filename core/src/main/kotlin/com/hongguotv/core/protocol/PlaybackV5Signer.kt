// SPDX-License-Identifier: Apache-2.0
// 播放 V5 签名器：移植自 openhongguo 0.4.2 internal/protocol/sign/playback_v5.go +
// internal/protocol/playback_v5.go + sdk/media.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

import java.security.SecureRandom
import java.net.URLEncoder
import java.util.UUID

/**
 * 播放取流（`/novel/player/multi_video_model/player/v1`）的 V5 签名。
 *
 * 与通用端点（[Signer]）差在三处，都是上游 2026-11-16 起的硬要求：
 * 1. query 是 29 项固定顺序（`_rticket` 占第 4 位、**没有 `ts`**、无遥测块/klink_egdi）；
 * 2. body 先 gzip，签名与 `x-ss-stub` 都覆盖压缩后的字节；
 * 3. 只发 V5 头（`x-khronos`/`x-helios`/`x-medusa`/`x-ss-stub` 等），**不发** `x-argus`/`x-ladon`/`x-gorgon`。
 */
class PlaybackV5Signer internal constructor(
    private val identity: DeviceIdentity,
    private val profile: DeviceProfile,
    private val cookies: Map<String, String>,
    private val cdid: String,
    private val clock: () -> Long,
    private val random: () -> Double,
) : RequestSigner {

    constructor(
        identity: DeviceIdentity,
        profile: DeviceProfile = DeviceProfile.DEFAULT,
        cookies: Map<String, String> = emptyMap(),
        cdid: String = "",
    ) : this(identity, profile, cookies, cdid, System::currentTimeMillis, { randomUnit() })

    override val kind = SignerKind.V5

    /** 旧档案可能没落盘 cdid；实例内固定一份，保证同一进程的请求用它自己一致的值。 */
    private val fallbackCdid: String = UUID.randomUUID().toString()

    override fun sign(endpoint: Endpoint, values: Map<String, String>): SignedRequest =
        signWithBody(endpoint, values, null)

    override fun signWithBody(endpoint: Endpoint, values: Map<String, String>, body: ByteArray?): SignedRequest {
        require(endpoint.signer == kind) {
            "端点 ${endpoint.id} 声明用 ${endpoint.signer.id}，不该走 ${kind.id}"
        }
        require(body != null) { "端点 ${endpoint.id} 是 POST，必须自带 body" }
        val sent = if (endpoint.gzipBody) gzipBytes(body) else body
        val now = clock()
        val ts = (now / 1000).toInt()
        for (offset in 0 until ATTEMPTS) {
            val ticket = now + offset
            val query = queryPairs(ticket).joinToString("&") { (key, value) ->
                "${encode(key)}=${encode(value)}"
            }
            val input = MedusaV5.input(query, sent, ts) ?: continue
            val ent = entropy()
            val env = MedusaV5.envFor(query, identity.deviceId)
            val headers = linkedMapOf(
                "User-Agent" to playbackUserAgent(profile),
                "Accept" to "application/json; charset=utf-8,application/x-protobuf",
                "x-xs-from-web" to "0",
                "x-ss-dp" to "8662",
                "lc" to "101",
                "x-reading-request" to readingRequestId(ticket),
                "x-khronos" to ts.toString(),
                "x-helios" to HeliosV5.sign(ts, ent.helios),
                "x-medusa" to MedusaV5.assemble(
                    input,
                    identity.deviceId,
                    env,
                    MedusaRandom(message = ent.message, key = ent.key, packed = ent.packed),
                ),
                "Content-Type" to "application/json; charset=utf-8",
                "x-ss-stub" to digest("MD5", sent).hex().uppercase(),
            )
            if (endpoint.gzipBody) headers["Content-Encoding"] = "gzip"
            if (cookies.isNotEmpty()) headers["Cookie"] = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
            return SignedRequest(endpoint.method, endpoint.url(values) + "?" + query, headers, sent)
        }
        error("无法生成播放请求签名")
    }

    /** 29 项固定顺序（顺序本身是签名输入，2026-11-18 抓包口径）。 */
    private fun queryPairs(ticket: Long): List<Pair<String, String>> {
        val kind = profile.dragonDeviceType
        val pad = if (kind == "pad") "1" else "0"
        val version = profile.versionCode.toString()
        return listOf(
            "device_platform" to "android",
            "os" to "android",
            "ssmix" to "a",
            "_rticket" to ticket.toString(),
            "cdid" to cdid.ifEmpty { fallbackCdid },
            "channel" to profile.channel,
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to version,
            "version_name" to profile.appVersion,
            "manifest_version_code" to version,
            "update_version_code" to version,
            "resolution" to profile.signingResolution,
            "dpi" to profile.dpi.toString(),
            "device_type" to profile.model,
            "device_brand" to profile.brand,
            "language" to profile.language,
            "os_api" to profile.osApi.toString(),
            "os_version" to profile.osVersion,
            "ac" to "wifi",
            "host_abi" to profile.cpuAbi,
            "dragon_device_type" to kind,
            "pv_player" to version,
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to pad,
            "iid" to identity.installId,
            "device_id" to identity.deviceId,
        )
    }

    private class Entropy(val message: Int, val key: Int, val packed: Int, val helios: Int)

    private fun randU32(): Int = (random() * 4294967296.0).toLong().toInt()

    private fun entropy(): Entropy {
        val a = randU32()
        val b = randU32()
        val c = randU32()
        val d = randU32()
        return Entropy(
            message = a and 0x7fffffff,
            key = b and 0x7fffffff,
            packed = c and 0x7fffffff,
            helios = d,
        )
    }

    /** `x-reading-request`：`<ticket 毫秒>-<31 位随机>`（openhongguo ReadingRequestID）。 */
    private fun readingRequestId(ticket: Long): String = "$ticket-${randU32() and 0x7fffffff}"

    companion object {
        private const val ATTEMPTS = 1024
        private val SECURE_RANDOM = SecureRandom()
        private fun randomUnit(): Double = (SECURE_RANDOM.nextLong() ushr 11).toDouble() / (1L shl 53)

        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")

        /** 播放取流的 UA：与通用端点 UA 不同（末段是 Cronet/Quic 版本，没有 tt-ok）。 */
        fun playbackUserAgent(profile: DeviceProfile): String =
            "${profile.packageName}/${profile.versionCode} (Linux; U; Android ${profile.osVersion}; zh_CN; " +
                "${profile.model}; Build/${profile.buildId}; " +
                "Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
    }
}
