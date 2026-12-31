// SPDX-License-Identifier: Apache-2.0
// 移植自 openhongguo 0.4.2 internal/protocol/sign/f13_v5.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

/**
 * V5（v04.10.03）x-medusa field 13 的 20 字节 digest。
 *
 * SDK 按 query/body/ts 的哈希从 16 种算法里选一种；这里只实现 branch 5（MD5 变体）与
 * branch 12（96 轮 SHA 风格），其余返回 null，由调用方逐毫秒调整 `_rticket` 直到命中。
 */
internal object F13V5 {

    /** 选中的算法编号（0..15）：`getIV(getIV(getIV(0x20230928, sm3(query)), md5(body)), le32(ts)) & 15`。 */
    fun variant(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): Int {
        var v = 0x20230928
        v = getIv(v, querySm3)
        v = getIv(v, bodyMd5)
        v = getIv(v, le32(ts))
        return v and 15
    }

    fun supported(variant: Int): Boolean = variant == 5 || variant == 12

    /** 命中已实现分支时返回 20 字节；否则返回 null（调用方换 `_rticket` 重试）。 */
    fun digest(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray? {
        val head = when (variant(querySm3, bodyMd5, ts)) {
            5 -> headMd5(querySm3, bodyMd5, ts)
            12 -> headSha(querySm3, bodyMd5, ts)
            else -> return null
        }
        return head + tail(head)
    }

    /** 每个分支共用的 4 字节尾巴：对 head 前 8 字节做 APHash 变体，再钉两位。 */
    fun tail(head: ByteArray): ByteArray {
        var h = 0x20220420
        for (i in 0 until 8) {
            val cb = head[i].u()
            h = if (i and 1 == 0) {
                (h shl 7) xor cb xor (h ushr 3) xor h
            } else {
                (((h shl 11) or cb) xor (h ushr 5) xor h).inv()
            }
        }
        val out = le32(h)
        out[0] = (out[0].u() and 0xdb).toByte()
        out[3] = (out[3].u() xor 1).toByte()
        return out
    }

    /** 分支 5：64 字节单块 MD5 压缩的魔改版（IV/轮常量/填充/白化按 ts 旋转，消息字自定义顺序）。 */
    fun headMd5(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val input = ByteArray(52)
        querySm3.copyInto(input, 0, 0, 32)
        bodyMd5.copyInto(input, 32, 0, 16)
        le32(ts).copyInto(input, 48)
        fun w(at: Int): Int = input.i32(at, little = true)

        val pad = ByteArray(8) { ror8(V5Tables.f13V5Pad[it].toByte(), (ts - 1) and 7) }
        val m = intArrayOf(
            w(36), w(32), pad.i32(0, little = true), w(24),
            w(40), w(28), pad.i32(4, little = true), w(44),
            w(0), w(4), w(8), 0x1a0, // 0x1a0 = 52 字节的比特长度
            w(48), w(16), w(20), w(12),
        )
        val iv = IntArray(4) { ror(V5Tables.f13V5IV[it], (ts + 2) and 31) }
        var a = iv[0]
        var b = iv[1]
        var c = iv[2]
        var d = iv[3]
        for (i in 0 until 64) {
            val f = when (i / 16) {
                0 -> d xor (b and (c xor d))
                1 -> c xor (d and (b xor c))
                2 -> b xor c xor d
                else -> c xor (b or d.inv())
            }
            val k = ror(V5Tables.f13V5K[i], (ts + 3 + i / 16) and 31)
            val x = a + f + m[V5Tables.f13V5Order[i]] + k
            val nb = b + rol(x, V5Tables.f13V5Shift[i])
            a = d
            d = c
            c = b
            b = nb
        }
        val state = intArrayOf(a, b, c, d)
        val out = ByteArray(16)
        for (i in 0 until 4) {
            val v = (iv[i] + state[i]) xor ror(V5Tables.f13V5Final[i], (ts + 8) and 31)
            le32(v).copyInto(out, i * 4)
        }
        return out
    }

    /** 分支 12：96 轮 SHA 风格压缩，消息字扩展/轮函数与通用分支 0 相同，表按 ts 旋转。 */
    fun headSha(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val seed = 0x9d4a97c2.toInt()
        val count = seed + ts
        val table = IntArray(64) { ror(V5Tables.branch0TT[it], (count + 1) and 31) }
        val basePad = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
        val pad = ByteArray(4) { i ->
            val v = basePad[i]
            ((v or (v shl 8)) ushr ((count + 2) and 7)).toByte()
        }
        val input = ByteArray(64)
        querySm3.copyInto(input, 0, 0, 32)
        bodyMd5.copyInto(input, 32, 0, 16)
        le32(ts).copyInto(input, 48)
        pad.copyInto(input, 52)
        byteArrayOf(0, 0, 0, 0, 0, 0, 1, 0xa0.toByte()).copyInto(input, 56)

        val words = expandWords(input)
        val initial = IntArray(8) { ror(V5Tables.branch0Init[it], count) }
        val state = mixRounds(
            initial.copyOf(),
            intArrayOf(96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7),
            words,
            table,
            seed,
        )
        val result = ByteArray(32)
        for (i in 0 until 8) be32(state[i] + initial[i]).copyInto(result, i * 4)
        return ByteArray(16) { (result[it].toInt() xor result[it + 16].toInt()).toByte() }
    }

    private fun expandWords(data: ByteArray): IntArray {
        val di = IntArray(16 + 112)
        for (i in 0 until 16) di[i] = data.i32(i * 4)
        var di0 = di[0]
        for (i in 0 until 112) {
            val di1 = di[i + 1]
            val di14 = di[i + 14]
            val r1 = rol(di1, 14) xor rol(di1, 25) xor (di1 ushr 3)
            val r2 = rol(di14, 13) xor rol(di14, 15) xor (di14 ushr 10)
            di[16 + i] = di0 + di[i + 9] + r1 + r2
            di0 = di1
        }
        return di
    }

    private fun mixRounds(state: IntArray, rounds: IntArray, di: IntArray, tt: IntArray, ivV1: Int): IntArray {
        val s = state.toMutableList()
        for (i in 0 until rounds[0]) {
            val base = ivV1 + i
            val w = di[base and 127]
            fun idx(k: Int) = rounds[k]
            val n1 = ((s[idx(3)] xor s[idx(4)]) and s[idx(1)]) xor s[idx(3)]
            val n2 = rol(s[idx(1)], 26) xor rol(s[idx(1)], 21) xor rol(s[idx(1)], 7)
            val n4 = w + n1 + n2 + tt[base and 63] + s[idx(5)]
            val n5 = rol(s[idx(2)], 30) xor rol(s[idx(2)], 19) xor rol(s[idx(2)], 10)
            val n6 = (s[idx(2)] and s[idx(6)]) or ((s[idx(2)] or s[idx(6)]) and s[idx(7)])
            val n7 = n5 + n6
            val old = s[idx(9)]
            val last = s[s.size - 1]
            s.add(0, last)
            s.removeAt(s.size - 1)
            s[idx(10)] = n7 + n4
            s[idx(8)] = old + n4
        }
        return s.toIntArray()
    }

    private fun ror8(value: Byte, count: Int): Byte {
        val c = count and 7
        val v = value.u()
        return (((v ushr c) or (v shl (8 - c))) and 255).toByte()
    }
}
