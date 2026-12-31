// SPDX-License-Identifier: Apache-2.0
// 移植自 openhongguo 0.4.2 internal/protocol/sign/helios.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

import java.io.ByteArrayOutputStream

/**
 * V5（v04.10.03）的 x-helios：34 轮 ARX 加密 `"<ts>-646637794-8662"`，密钥由
 * `md5(le32(random) || "8662")` 的十六进制 ASCII 扩散；`random` 明文放在结果前 4 字节。
 */
internal object HeliosV5 {

    private const val LICENSE = "646637794"
    private const val AID = "8662"

    fun sign(ts: Int, random: Int): String {
        val seed = digest("MD5", le32(random) + AID.toByteArray())
        val ascii = seed.hex().toByteArray()
        val words = LongArray(4) { ascii.i64(it * 8, little = true) }
        val table = diffuse(words)

        var text = "$ts-$LICENSE-$AID".toByteArray()
        val padding = (16 - text.size % 16).toByte()
        text += ByteArray(padding.toInt()) { padding }

        val out = ByteArrayOutputStream()
        out.write(le32(random))
        var at = 0
        while (at < text.size) {
            var a = text.i64(at, little = true)
            var b = text.i64(at + 8, little = true)
            for (i in 0 until 34) {
                val key = table[i]
                b = key xor (a + java.lang.Long.rotateRight(b, 8))
                a = b xor java.lang.Long.rotateRight(a, 61)
            }
            out.write(le64(a))
            out.write(le64(b))
            at += 16
        }
        return out.toByteArray().base64()
    }

    private fun diffuse(words: LongArray): LongArray {
        val table = ArrayList<Long>(40)
        table.add(words[0])
        var b0 = words[0]
        var b8 = words[1]
        val queue = ArrayDeque<Long>()
        queue.add(words[2])
        queue.add(words[3])
        for (i in 0L until 34L) {
            var x8 = java.lang.Long.rotateRight(b8, 8) + b0
            x8 = x8 xor i
            queue.addLast(x8)
            x8 = x8 xor java.lang.Long.rotateRight(b0, 61)
            table.add(x8)
            b0 = x8
            b8 = queue.removeFirst()
        }
        return table.toLongArray()
    }
}
