// SPDX-License-Identifier: Apache-2.0
// 移植自 openhongguo 0.4.2 internal/protocol/sign/gorgon.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

/** x-gorgon：key 的 byte1/byte5 取 x-medusa 的 field 10 flags，SDK code 固定 0x040a0300。 */
internal object GorgonV5 {

    private const val SDK_CODE = 0x040a0300

    fun sign(
        query: String,
        body: ByteArray?,
        ts: Int,
        random: Int,
        flags: ByteArray = MedusaV5.DEVICE_FLAGS,
    ): String {
        val queryMd5 = digest("MD5", query.toByteArray())
        val bodyMd5 = if (body != null) digest("MD5", body) else ByteArray(16)
        val input = ByteArray(20)
        queryMd5.copyInto(input, 0, 0, 4)
        bodyMd5.copyInto(input, 4, 0, 4)
        // 8..11 保持零
        le32(SDK_CODE).copyInto(input, 12)
        be32(ts).copyInto(input, 16)

        val key = intArrayOf(0x4a, flags[0].u(), 0x16, (random ushr 8) and 255, 0x47, 0x6c, flags[1].u(), random and 255)
        val out = rc4(input, key)
        val n = out.size
        for (i in 0 until n) {
            val value = out[i].u()
            val swapped = ((value ushr 4) or (value shl 4)) and 255
            val next = if (i + 1 < n) out[i + 1].u() else out[0].u()
            val reversed = Integer.reverse((next xor swapped) and 255) ushr 24
            out[i] = (reversed xor 20).inv().toByte()
        }
        val result = ByteArray(6 + n)
        result[0] = 0x84.toByte()
        result[1] = 0x04
        result[2] = (random and 255).toByte()
        result[3] = ((random ushr 8) and 255).toByte()
        result[4] = flags[0]
        result[5] = flags[1]
        out.copyInto(result, 6)
        return result.hex()
    }

    /** RC4 变体（初始化只搬移不交换，照抄上游）。 */
    private fun rc4(data: ByteArray, key: IntArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + key[i % key.size]) and 255
            s[i] = s[j]
        }
        val out = ByteArray(data.size)
        j = 0
        var k = 0
        for (n in data.indices) {
            k++
            val x = s[k and 255]
            j += x
            val y = s[j and 255]
            s[k and 255] = y
            out[n] = (data[n].u() xor s[(y + y) and 255]).toByte()
        }
        return out
    }
}
