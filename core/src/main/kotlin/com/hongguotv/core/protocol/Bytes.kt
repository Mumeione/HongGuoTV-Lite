// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun Byte.u() = toInt() and 255
internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0)
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.u()) }
// 不用 JDK 自带的 Base64：那个类从 API 26 才有，本项目最低支持 API 23（说明见 Base64Codec）
internal fun decode64(s: String): ByteArray = Base64Codec.decode(s)
internal fun ByteArray.base64(): String = Base64Codec.encode(this)
internal fun le32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
internal fun be32(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
internal fun le64(n: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
internal fun ByteArray.i32(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int
internal fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffffffffL
internal fun ByteArray.i64(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long
internal fun digest(algorithm: String, value: ByteArray): ByteArray = MessageDigest.getInstance(algorithm).digest(value)
internal fun aes(mode: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/$mode/NoPadding").run {
    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(data)
}
internal fun xor(a: ByteArray, b: ByteArray) = ByteArray(a.size) { (a[it].u() xor b[it % b.size].u()).toByte() }
internal fun rol(v: Int, n: Int) = Integer.rotateLeft(v, n)
internal fun ror(v: Int, n: Int) = Integer.rotateRight(v, n)

/** F13 V5 的分支哈希用的 32 位滚动函数（移植自 openhongguo sign/prim.go:getIV）。 */
internal fun getIv(iv: Int, data: ByteArray): Int {
    var value = iv
    for (i in data.indices) {
        val b = data[i].u()
        value = if (i and 1 == 0) {
            (value ushr 4) xor value xor (value shl 6) xor b
        } else {
            ((value ushr 7) xor value xor (b or (value shl 12))).inv()
        }
    }
    return value
}

/** 请求体压缩。压缩与 stub 的先后顺序见 PROTOCOL.md「端点表」，这里只提供字节操作。 */
internal fun gzipBytes(data: ByteArray): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()
