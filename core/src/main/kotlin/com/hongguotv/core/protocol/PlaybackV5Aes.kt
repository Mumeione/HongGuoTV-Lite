// SPDX-License-Identifier: Apache-2.0
// 移植自 openhongguo 0.4.2 internal/protocol/sign/aes.go + playback_v5_aes.go（Apache-2.0，归属见 NOTICE.md）。
package com.hongguotv.core.protocol

/**
 * V5（v04.10.03）x-medusa 的专用 AES 载体。
 *
 * 与常见 AES 不同：S 盒按 `ts & 3` 选 1024 字节 S 盒里的一段，初始字/行序同样按段切换；
 * 它不是加密数据，而是把 32 字节明文按位映射进整段报文（[encrypt] 的 `wire → compact` 位交换）
 * 再把 32 字节密文以块首位的方式嵌回去——直接照抄 openhongguo 的实现，不要按标准 AES 理解。
 */
internal object PlaybackV5Aes {

    private val CON2 = arrayOf(
        intArrayOf(2, 0, 3, 1),
        intArrayOf(1, 3, 2, 0),
        intArrayOf(3, 2, 1, 0),
        intArrayOf(2, 3, 1, 0),
    )
    private val ORDER = arrayOf(
        intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
        intArrayOf(0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7),
        intArrayOf(0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7),
        intArrayOf(0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7),
    )
    private val INITIAL = intArrayOf(0xbbb5de72.toInt(), 0xd4638d5b.toInt(), 0x92a5f73b.toInt(), 0x89f8a1c9.toInt())
    private val WIRE = intArrayOf(6, 5, 3, 4, 2, 7, 1, 0)
    private val COMPACT = intArrayOf(1, 7, 3, 6, 2, 0, 4, 5)

    fun encrypt(data: ByteArray, key: ByteArray, iv: ByteArray, timestamp: Int): ByteArray {
        val word = timestamp and 3
        val box = IntArray(256) { V5Tables.playbackV5Sbox[word * 256 + it].u() }
        val cipher = Cipher(box, CON2[word], ORDER[word], expandKeys(key, INITIAL[word], box))

        val plain = ByteArray(32)
        for (i in 0 until 31) {
            for (j in 0 until 8) {
                val at = i * 8 + j
                if (at < data.size && ((data[at].u() ushr WIRE[j]) and 1) != 0) {
                    plain[i] = (plain[i].u() or (1 shl COMPACT[j])).toByte()
                }
            }
        }
        plain[31] = 1
        val first = cipher.block(xor(plain.copyOfRange(0, 16), iv))
        val bits = first + cipher.block(xor(plain.copyOfRange(16, 32), first))

        val out = data.copyOf()
        for (i in 0 until 31) {
            for (j in 0 until 8) {
                val at = i * 8 + j
                if (at < out.size) {
                    val mask = 1 shl WIRE[j]
                    val bit = if (((bits[i].u() ushr COMPACT[j]) and 1) != 0) mask else 0
                    out[at] = ((out[at].u() and mask.inv()) or bit).toByte()
                }
            }
        }
        return byteArrayOf(bits[31]) + out
    }

    private fun expandKeys(key: ByteArray, init: Int, box: IntArray): Array<IntArray> {
        val expanded = ByteArray(48)
        val block = le32(init) + le32(init) + le32(init) + le32(init)
        xor(block, key).copyInto(expanded, 0)
        var rounds = 8
        for (i in 4 until 12) {
            val at = 4 * (i - 1)
            var a = expanded[at].u()
            var b = expanded[at + 1].u()
            var c = expanded[at + 2].u()
            var d = expanded[at + 3].u()
            if (i and 3 == 0) {
                val t = ((init ushr (rounds and 24)) xor box[b]) and 255
                b = box[c]
                c = box[d]
                d = box[a]
                a = t
            }
            rounds += 2
            expanded[at + 4] = (a xor expanded[at - 12].u()).toByte()
            expanded[at + 5] = (b xor expanded[at - 11].u()).toByte()
            expanded[at + 6] = (c xor expanded[at - 10].u()).toByte()
            expanded[at + 7] = (d xor expanded[at - 9].u()).toByte()
        }
        return Array(12) { i -> IntArray(4) { j -> expanded[i * 4 + j].u() } }
    }

    private class Cipher(
        private val box: IntArray,
        private val con2: IntArray,
        private val order: IntArray,
        private val keys: Array<IntArray>,
    ) {
        fun block(value: ByteArray): ByteArray {
            val state = Array(4) { i -> IntArray(4) { j -> value[i * 4 + j].u() } }
            fun addCon(offset: Int) {
                for (i in 0..3) for (j in 0..3) state[i][j] = state[i][j] xor keys[offset + i][con2[j]]
            }
            addCon(0)
            for (round in 1..2) {
                for (i in 0..3) for (j in 0..3) state[i][j] = box[state[i][j]]
                val beforeSub = Array(4) { state[it].copyOf() }
                for (i in 0..3) state[i] = beforeSub[con2[i]].copyOf()
                val flat = IntArray(16) { state[it / 4][it % 4] }
                for (p in 0..15) state[p / 4][p % 4] = flat[order[p]]
                if (round == 1) {
                    for (i in 0..3) {
                        val old = state[i].copyOf()
                        for (j in 0..3) state[i][j] = old[con2[j]]
                    }
                    for (i in 0..3) {
                        val t = state[0][i] xor state[1][i] xor state[2][i] xor state[3][i]
                        val u = state[0][i]
                        state[0][i] = state[0][i] xor t xor xt(state[0][i] xor state[1][i])
                        state[1][i] = state[1][i] xor t xor xt(state[1][i] xor state[2][i])
                        state[2][i] = state[2][i] xor t xor xt(state[2][i] xor state[3][i])
                        state[3][i] = state[3][i] xor t xor xt(state[3][i] xor u)
                    }
                }
                addCon(round * 4)
            }
            for (i in 0..3) for (j in 0..3) state[i][j] = state[i][j] xor keys[4 + i][j]
            return ByteArray(16) { state[it / 4][it % 4].toByte() }
        }

        private fun xt(x: Int): Int = ((x shl 1) xor (if (x and 128 != 0) 0x1b else 0)) and 255
    }
}
