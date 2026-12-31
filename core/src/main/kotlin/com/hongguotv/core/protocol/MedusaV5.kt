// SPDX-License-Identifier: Apache-2.0
// 移植自 openhongguo 0.4.2 internal/protocol/sign/{medusa_v5.go,medusa_device.go,medusa.go,proto.go,prim.go}
// （Apache-2.0，归属见 NOTICE.md）。字段序与常量一律照抄，改动只应来自上游实现更新。
package com.hongguotv.core.protocol

import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicLong

/** 真机/模拟器进程环境。真机布局（[device] 非空）报 369，模拟器布局报 377——上游 2026-11-23 起拒 377。 */
internal data class MedusaEnv(
    val pid: Long = 4321,
    val ppid: Long = 1234,
    val launchMillis: Long = 0,
    val clock18: Long = 766353820,
    val clock19: Long = 16,
    val clock20: Long = -1072050540,
    val channel: String = "xiaomi_8662_64",
    val unH: Long = 2398682137L,
    val sts: Long = 27L,
    val fkd: Long = 1963693275L,
    val pd: Long = 1442983616L,
    val lp: String = "2|520830913092|521433182354|2078052786766|1081701896",
    val fl: String = "0|0|2523408538|2586339478|997724116|0|0|0|0|606600138",
    val status: Long = STATUS_DEVICE,
    val device: MedusaDevice? = null,
) {
    companion object {
        const val STATUS_DEVICE = 369L
        const val STATUS_EMULATOR = 377L
    }
}

/** 请求声明的设备（model/brand/os/版本来自 query，存储/内存/安装时间按 deviceID 稳定派生）。 */
internal data class MedusaDevice(
    val appVersion: String,
    val model: String,
    val brand: String,
    val osVersion: String,
    val installMillis: Long,
    val storageGb: Float,
    val storageFreeGb: Float,
    val memoryGb: Float,
    val memoryFreeGb: Float,
)

/** SDK 每次签名抽的三个 rand() 值（31 位）。 */
internal data class MedusaRandom(val message: Int, val key: Int, val packed: Int)

internal object MedusaV5 {

    val MAGIC: ByteArray = hex("2d4b4fca49750d433fb5ae2c226dcc56")
    private val SIGN_KEY: ByteArray = hex("b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d")
    private const val LICENSE = "646637794"
    private const val APP_ID = "8662"
    private const val VERSION = 5
    private const val SDK_VERSION = "v04.10.03-ml-android"
    private const val SDK_CODE = 0x040a0300
    private const val ENV_VERSION = "v04.10.03.04-bugfix"
    private const val PACKED_HEAD = 0xca
    private const val NOT_SET = "!notset!"
    private const val NO_PERM = "!noperm!"
    private const val NO_PERM_INT = -888888L
    private const val UNSET_INT = -999999L
    private const val UNSET_COUNTER = 694367L

    /** 干净真机的 field 10：全零。非零风险位（如 04 05）会触发空体（2026-12 起）。 */
    val DEVICE_FLAGS = ByteArray(8)
    /** 模拟器布局的 field 10（仅向量回放用；线上只用真机布局）。 */
    val EMULATOR_FLAGS = byteArrayOf(0x08, 0, 0, 0, 0, 0, 0, 0)

    /** 一次签名的输入摘要。 */
    class Input internal constructor(
        val querySm3: ByteArray,
        val bodyMd5: ByteArray,
        val digest: ByteArray,
        val ts: Int,
    )

    /**
     * 算 query 的 SM3、body 的 MD5 与 field 13 digest；field 13 选中了未实现分支时返回 null，
     * 调用方调整 `_rticket` 重试。
     */
    fun input(query: String, body: ByteArray?, ts: Int): Input? {
        val querySm3 = sm3(query.toByteArray())
        val bodyMd5 = if (body != null) digest("MD5", body) else ByteArray(16)
        val d = F13V5.digest(querySm3, bodyMd5, ts) ?: return null
        return Input(querySm3, bodyMd5, d, ts)
    }

    /** 打包 x-medusa（字段序、flags、env 布局照抄上游）。[env] 带 [MedusaEnv.device] 时用真机布局。 */
    fun assemble(input: Input, deviceId: String, env: MedusaEnv, rnd: MedusaRandom): String =
        seal(message(input, deviceId, env, rnd), input, rnd, if (env.device != null) DEVICE_FLAGS else EMULATOR_FLAGS)

    private fun message(input: Input, deviceId: String, env: MedusaEnv, rnd: MedusaRandom): ByteArray {
        val ts = input.ts
        val device = env.device
        val counters = if (device != null) {
            protoSInt(1, nextCount()) + protoSInt(2, 5) + protoSInt(3, UNSET_COUNTER) + protoSInt(5, UNSET_COUNTER)
        } else {
            protoSInt(1, UNSET_COUNTER) + protoSInt(2, UNSET_COUNTER) + protoSInt(3, UNSET_COUNTER) + protoSInt(5, UNSET_COUNTER)
        }
        return concat(
            protoBytes(1, MAGIC),
            protoSInt(2, VERSION.toLong()),
            protoSInt(3, rnd.message.toLong() and 0x7fffffffL),
            protoString(4, APP_ID),
            protoString(5, deviceId),
            protoString(6, LICENSE),
            if (device != null) protoString(7, device.appVersion) else ByteArray(0),
            protoString(8, SDK_VERSION),
            protoSInt(9, SDK_CODE.toLong()),
            protoBytes(10, if (device != null) DEVICE_FLAGS else EMULATOR_FLAGS),
            protoSInt(12, ts.toLong()),
            protoBytes(13, input.digest),
            protoBytes(14, input.querySm3.copyOf(6)),
            protoBytes(15, counters),
            protoSInt(17, ts.toLong()),
            protoString(20, "none"),
            protoSInt(21, env.status),
            protoBytes(23, envBlock(ts, deviceId, env, rnd)),
            protoString(24, envJson(env)),
        )
    }

    private fun envBlock(ts: Int, deviceId: String, env: MedusaEnv, rnd: MedusaRandom): ByteArray {
        val device = env.device
        if (device != null) {
            var uptime = ts.toLong() - env.launchMillis / 1000
            if (uptime < 1) uptime = 1
            val nowMillis = ts.toLong() * 1000 + (rnd.message.toLong() and 0x7fffffffL) % 1000
            return concat(
                protoSInt(1, uptime),
                protoString(6, ENV_VERSION),
                protoSInt(7, env.pid),
                protoString(8, env.channel),
                protoBytes(12, deviceBlock(deviceId, env, nowMillis)),
                protoEmpty(13),
                protoString(14, device.appVersion.ifEmpty { NOT_SET }),
                protoSInt(15, env.ppid),
                protoSInt(18, ts.toLong() + env.clock18),
                protoSInt(19, ts.toLong() + env.clock19),
                protoSInt(20, ts.toLong() + env.clock20),
            )
        }
        return concat(
            protoString(6, ENV_VERSION),
            protoSInt(7, env.pid),
            protoString(8, env.channel),
            protoBytes(12, emulatorDevice(deviceId, env)),
            protoEmpty(13),
            protoString(14, NOT_SET),
            protoSInt(15, env.ppid),
            protoSInt(18, ts.toLong() + env.clock18),
            protoSInt(19, ts.toLong() + env.clock19),
            protoSInt(20, ts.toLong() + env.clock20),
        )
    }

    /** 模拟器布局的 field 12：大部分字段是 `!notset!` / -999999，安装时间类填 launchMillis。 */
    private fun emulatorDevice(deviceId: String, env: MedusaEnv): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(concat(protoSInt(1, 1), protoString(3, APP_ID), protoString(4, deviceId)))
        for (tag in 5..40) {
            when {
                tag == 5 || tag == 6 || tag in 11..13 || tag == 15 || tag == 22 || tag in 30..37 ->
                    out.write(protoString(tag, NOT_SET))
                tag in 7..10 || tag == 14 || tag in 23..25 || tag == 27 || tag == 29 || tag == 38 ->
                    out.write(protoSInt(tag, UNSET_INT))
                tag in 16..21 -> out.write(protoFloat(tag, UNSET_INT.toFloat()))
                tag == 26 || tag == 28 || tag == 40 -> out.write(protoSInt(tag, env.launchMillis))
                else -> Unit
            }
        }
        return out.toByteArray()
    }

    /** 真机布局的 field 12（36 个字段，2026-11-25 起必需；缺了空体）。 */
    private fun deviceBlock(deviceId: String, env: MedusaEnv, nowMillis: Long): ByteArray {
        val d = env.device!!
        fun str(tag: Int, s: String) = protoString(tag, s.ifEmpty { NOT_SET })
        return concat(
            protoSInt(1, 1),
            protoString(3, APP_ID),
            protoString(4, deviceId),
            protoString(5, NOT_SET),
            protoString(6, NO_PERM),
            protoSInt(7, NO_PERM_INT),
            protoSInt(8, NO_PERM_INT),
            protoSInt(9, 2),
            protoSInt(10, NO_PERM_INT),
            protoString(11, NOT_SET),
            protoString(12, "Asia/Shanghai,8"),
            protoString(13, "zh_CN"),
            protoSInt(14, 8),
            protoFloat(16, d.storageGb),
            protoFloat(17, d.storageFreeGb),
            protoFloat(18, d.memoryGb),
            protoFloat(19, d.memoryFreeGb),
            protoFloat(20, d.storageGb * 2f),
            protoFloat(21, d.storageFreeGb * 2f),
            str(22, d.osVersion),
            protoSInt(23, 60),
            protoSInt(24, 10),
            protoSInt(25, d.installMillis),
            protoSInt(26, env.launchMillis + 540),
            protoSInt(27, d.installMillis),
            protoSInt(28, nowMillis),
            protoSInt(29, 1),
            str(30, d.model),
            str(31, d.brand),
            protoString(32, NOT_SET),
            protoString(33, NOT_SET),
            protoString(34, NOT_SET),
            str(35, d.brand),
            protoString(36, NOT_SET),
            protoSInt(38, 3),
            protoSInt(40, env.launchMillis),
        )
    }

    private fun envJson(env: MedusaEnv): String =
        """{"cmr":16777216,"cmr2":16777216,"un_h":${env.unH},"vpn":0,"sts":${env.sts},"kd":0,"fkd":${env.fkd},"pd":${env.pd},"lp":"${env.lp}","fl":"${env.fl}","dyn":"","do":0,"tk":true}"""

    private fun seal(message: ByteArray, input: Input, rnd: MedusaRandom, flags: ByteArray): String {
        val ts = input.ts
        val (hash, seed) = keyHash(SIGN_KEY, rnd.key)
        val transformed = ByteArray(flags.size + message.size)
        flags.copyInto(transformed, 0)
        xmxor(message, hash).copyInto(transformed, flags.size)
        reverse(transformed)
        for (i in transformed.indices) transformed[i] = (transformed[i].u() xor seed[(i.inv()) and 3].u()).toByte()
        val check = 0x18000001 or
            ((input.querySm3[0].u() and 63) shl 14) or
            ((input.digest[0].u() and 63) shl 8)
        val packed = concat(
            byteArrayOf(PACKED_HEAD.toByte()),
            le32(rnd.packed),
            le32(check),
            transformed,
            byteArrayOf((rnd.key ushr 16).toByte(), (rnd.key ushr 24).toByte()),
        )
        val key = digest("MD5", SIGN_KEY.copyOfRange(0, 16))
        val iv = digest("MD5", SIGN_KEY.copyOfRange(16, 32))
        val encrypted = PlaybackV5Aes.encrypt(packed, key, iv, ts)
        val prefix = concat(le32(VERSION), MAGIC)
        for (i in prefix.indices) prefix[i] = (prefix[i].u() xor ((ts ushr ((i and 3) * 8)) and 255)).toByte()
        return concat(prefix, byteArrayOf(rnd.key.toByte(), (rnd.key ushr 8).toByte(), 0, 1), encrypted).base64()
    }

    private fun keyHash(signKey: ByteArray, random: Int): Pair<ByteArray, ByteArray> {
        val buf = concat(signKey, le32(random), signKey)
        val hash = sm3(buf)
        val d1 = (random ushr 16) and 255
        var d2 = ((d1 shl 11) or (random ushr 24)) xor (d1 ushr 5) xor d1
        d2 = d2.inv()
        return hash to le32(d2)
    }

    private fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
        val n = data.size
        val encoded = ByteArray(n)
        for (i in 0 until n) {
            val at = (i * 4) and 28
            val d0 = key[at].u()
            val d1 = key[at + 1].u()
            val v = data[i].u()
            var d2 = (((v shl 4) or (v ushr 4)) and 255) + d0
            d2 = d2.inv() xor d1
            d2 = (((d2 and 255) shl 3) or ((d2 and 255) ushr 5)) and 255
            d2 = (d2 + d1) and 255
            d2 = (d2 xor d0) and 255
            encoded[n - i - 1] = d2.inv().toByte()
        }
        val last = encoded[n - 1].u() xor encoded[n - 2].u()
        val first = encoded[0].u()
        encoded[0] = ((last.inv() and 255) + first).toByte()
        encoded[1] = ((encoded[0].u() xor encoded[n - 1].u() xor 254) + encoded[1].u()).toByte()
        val shifted = ((encoded[1].u() shl 3) or (encoded[1].u() ushr 5)) and 255
        val fix2 = (((last - first) and 255) xor (shifted xor 2)) and 255
        encoded[2] = ((encoded[2].u() + fix2) and 255).toByte()
        for (i in 0 until n - 4) {
            val sh = ((encoded[i + 2].u() shl 3) or (encoded[i + 2].u() ushr 5)) and 255
            val temp = (sh xor encoded[i + 1].u() xor (i + 3)) and 255
            encoded[i + 3] = (((temp.inv() and 255) + encoded[i + 3].u()) and 255).toByte()
        }
        encoded[n - 1] = (encoded[n - 1].u() xor encoded[n - 2].u()).toByte()
        var sum = 0L
        for (i in 1 until n) sum += encoded[i].u()
        encoded[0] = ((encoded[0].u() xor encoded[1].u()) + (sum and 255)).toByte()
        return encoded
    }

    private fun reverse(data: ByteArray) {
        var i = 0
        var j = data.size - 1
        while (i < j) {
            val t = data[i]
            data[i] = data[j]
            data[j] = t
            i++
            j--
        }
    }

    // ---------- 设备信封派生 / 进程环境 ----------

    /** 按 query 描述的真机派生存储/内存/安装时间（deviceID 相同则结果稳定）。 */
    fun deviceOf(query: String, deviceId: String): MedusaDevice? {
        val model = queryValue(query, "device_type")
        if (model.isEmpty()) return null
        val h = digest("SHA-256", ("medusa-device\u0000" + deviceId).toByteArray())
        fun pick(i: Int, n: Long): Int = ((h.i32(i * 4, little = true).toLong() and 0xffffffffL) % n).toInt()
        val storage = floatArrayOf(106.83f, 108.57f, 229.36f, 233.91f, 487.62f)[pick(0, 5)] + pick(1, 400) / 1000f
        val memory = floatArrayOf(5.37f, 7.42f, 11.18f, 15.07f)[pick(2, 4)] + pick(3, 90) / 1000f
        val day = 24L * 60 * 60 * 1000
        return MedusaDevice(
            appVersion = queryValue(query, "version_name"),
            model = model,
            brand = queryValue(query, "device_brand"),
            osVersion = queryValue(query, "os_version"),
            installMillis = INSTALL_ANCHOR - day - pick(4, 20 * day),
            storageGb = storage,
            storageFreeGb = storage * (0.25f + pick(5, 500) / 1000f),
            memoryGb = memory,
            memoryFreeGb = 0.35f + pick(6, 900) / 1000f,
        )
    }

    private const val INSTALL_ANCHOR = 1795440816000L

    private val counter = AtomicLong(-1)

    /** field 15 的第一个计数：真机上随每次签名递增（进程内）。 */
    private fun nextCount(): Long {
        if (counter.get() < 0) {
            counter.compareAndSet(-1, 20 + (System.nanoTime() and 0x7fffffffL) % 100)
        }
        return counter.incrementAndGet()
    }

    private val processEnvLock = Any()
    @Volatile
    private var processEnv: MedusaEnv? = null

    /** 进程级环境（PID/PPID/启动时间首次使用时固定）。 */
    fun processEnv(): MedusaEnv {
        processEnv?.let { return it }
        synchronized(processEnvLock) {
            processEnv?.let { return it }
            val now = System.currentTimeMillis()
            val nano = System.nanoTime()
            val env = MedusaEnv(
                pid = 3000 + (nano % 25000),
                ppid = 500 + ((nano / 25000) % 700),
                launchMillis = now,
            )
            processEnv = env
            return env
        }
    }

    /** 请求级环境：进程环境 + 按 query 描述的设备。 */
    fun envFor(query: String, deviceId: String): MedusaEnv =
        processEnv().copy(device = deviceOf(query, deviceId))

    /** 从 query 里取一个 URL 解码后的参数值；没有或解析失败返回空串（同 Go url.ParseQuery）。 */
    fun queryValue(query: String, name: String): String {
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq < 0) part else part.substring(0, eq)
            val value = if (eq < 0) "" else part.substring(eq + 1)
            if (decode(key) == name) return decode(value)
        }
        return ""
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    // ---------- protobuf 手写编码 ----------

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (v ushr 7 != 0L) {
            out.write(((v and 127L) or 128L).toInt())
            v = v ushr 7
        }
        out.write((v and 127L).toInt())
        return out.toByteArray()
    }

    private fun zigzag(value: Long): Long = (value shl 1) xor (value shr 63)

    private fun protoKey(tag: Int, wire: Int): ByteArray = varint((tag.toLong() shl 3) or wire.toLong())

    private fun protoBytes(tag: Int, body: ByteArray): ByteArray {
        if (body.isEmpty()) return ByteArray(0)
        return concat(protoKey(tag, 2), varint(body.size.toLong()), body)
    }

    private fun protoString(tag: Int, s: String): ByteArray = protoBytes(tag, s.toByteArray())

    private fun protoSInt(tag: Int, value: Long): ByteArray = concat(protoKey(tag, 0), varint(zigzag(value)))

    private fun protoFloat(tag: Int, value: Float): ByteArray =
        concat(protoKey(tag, 5), le32(value.toRawBits()))

    private fun protoEmpty(tag: Int): ByteArray = protoKey(tag, 2) + byteArrayOf(0)

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }
}

