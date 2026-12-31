// SPDX-License-Identifier: Apache-2.0
// 通用端点签名器（V5 签名族：medusa v04.10.03 / helios / gorgon）。
// 移植自 openhongguo 0.4.2 internal/protocol/sign/request.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

import java.net.URLEncoder
import java.security.SecureRandom

/**
 * 内容端点的完整签名套件（V5）：
 * - x-medusa：v04.10.03，真机 36 字段信封、field 21=369、flags 全零；
 * - x-helios：license `646637794`；
 * - x-gorgon：flags 版（key 取 field 10 前两字节）；
 * - x-argus / x-ladon：**四字节时间戳占位**——通用端点上游仍接受，openhongguo 也这么发；
 * - `_rticket` 逐毫秒步进，直到 x-medusa field 13 命中已实现分支（5 或 12）。
 *
 * 播放取流不走这里（见 [PlaybackV5Signer]：不带 argus/ladon/gorgon）。
 */
internal class Signer private constructor(
    private val identity: DeviceIdentity,
    /**
     * 注册与签名共用的设备档案（机型 / 系统 / 分辨率）：**不能与注册时的档案分家**，
     * 否则"注册是平板、签名是手机"，风控直接判异常。
     */
    private val profile: DeviceProfile,
    /** 注册下发的 Cookie（`install_id` / `ttreq` / `store-region`）：有就随签名请求带上。 */
    private val cookies: Map<String, String>,
    private val clock: () -> Long,
    private val random: () -> Double,
) {
    /** 测试用：固定时钟与随机源，身份是内置的那一对（签名样本 oracle 就是按它生成的）。 */
    constructor(
        clock: () -> Long = System::currentTimeMillis,
        random: () -> Double = Math::random,
    ) : this(DeviceIdentity.LEGACY, DeviceProfile.SIGNING_SAMPLE, emptyMap(), clock, random)

    /** 测试用：指定档案 + 固定时钟/随机，用来断言"档案变了签名跟着变"。 */
    internal constructor(
        identity: DeviceIdentity,
        profile: DeviceProfile,
        clock: () -> Long,
        random: () -> Double,
    ) : this(identity, profile, emptyMap(), clock, random)

    /** 生产用：换一份注册下发的身份 + 档案 + Cookie，query 与 x-medusa 同步换。 */
    constructor(
        identity: DeviceIdentity,
        profile: DeviceProfile = DeviceProfile.DEFAULT,
        cookies: Map<String, String> = emptyMap(),
    ) : this(identity, profile, cookies, System::currentTimeMillis, { randomUnit() })

    data class Request(val url: String, val headers: Map<String, String>, val body: ByteArray?)

    private class Entropy(
        val message: Int,
        val key: Int,
        val packed: Int,
        val gorgon: Int,
        val helios: Int,
    )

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
            gorgon = d and 0xffff,
            helios = d,
        )
    }

    fun sign(base: String, values: Map<String, String>, body: ByteArray? = null): Request {
        val now = clock()
        var ticket = now
        var ts = (now / 1000).toInt()
        var query = ""
        var input: MedusaV5.Input? = null
        for (offset in 0 until ATTEMPTS) {
            ticket = now + offset
            ts = (ticket / 1000).toInt()
            query = encode(values + mapOf("ts" to ts.toString(), "_rticket" to ticket.toString()))
            input = MedusaV5.input(query, body, ts)
            if (input != null) break
        }
        val medusa = input ?: error("无法生成请求签名")
        val ent = entropy()
        val env = MedusaV5.envFor(query, identity.deviceId)
        val headers = linkedMapOf(
            "User-Agent" to profile.userAgent,
            "Accept" to "application/json; charset=utf-8,application/x-protobuf",
            "x-ss-req-ticket" to ticket.toString(),
            "x-tt-request-tag" to "t=0;n=0",
            "sdk-version" to "2",
            "lc" to "101",
            // passport-sdk-version / bdturing / lc 照 GP 7.4.3.32 官方样本（record 885/945，
            // 2026-10-31 对齐；官方也不发 x-tt-dt）
            "passport-sdk-version" to "5051452",
            "x-xs-from-web" to "0",
            "x-khronos" to ts.toString(),
            "x-ladon" to be32(ts).base64(),
            "x-argus" to le32(ts).base64(),
            "x-gorgon" to GorgonV5.sign(query, body, ts, ent.gorgon),
            "x-helios" to HeliosV5.sign(ts, ent.helios),
            "x-medusa" to MedusaV5.assemble(
                medusa,
                identity.deviceId,
                env,
                MedusaRandom(message = ent.message, key = ent.key, packed = ent.packed),
            ),
            "x-tt-store-region" to "cn-sc",
            "x-tt-store-region-src" to "did",
        )
        // 注册下发的 Cookie 随所有签名请求带上：这是"同一台设备"的另一半证据
        if (cookies.isNotEmpty()) headers["Cookie"] = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
        if (body != null) {
            headers["Content-Type"] = "application/json; charset=UTF-8"
            headers["x-vc-bdturing-sdk-version"] = "4.1.1.cn"
            headers["x-ss-stub"] = digest("MD5", body).hex().uppercase()
        }
        return Request("$base?$query", headers, body)
    }

    companion object {
        private const val ATTEMPTS = 256

        // Math.random 是 48-bit LCG 全局单例——它喂了 x-medusa / x-helios 的全部
        // 防重放随机量，nonce 可预测 = 服务端去重形同虚设。生产默认换 CSPRNG；
        // 测试构造的注入口保留，向量测试走 MedusaV5/HeliosV5 的显式入参。
        private val SECURE_RANDOM = SecureRandom()

        /** 与 `Math.random` 同域 [0,1) 的 CSPRNG 取值：53 位精度，取不到 1.0。 */
        private fun randomUnit(): Double = (SECURE_RANDOM.nextLong() ushr 11).toDouble() / (1L shl 53)

        fun encode(values: Map<String, String>): String =
            values.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")
    }
}

