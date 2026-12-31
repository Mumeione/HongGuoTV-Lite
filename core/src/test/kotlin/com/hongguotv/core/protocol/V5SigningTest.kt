package com.hongguotv.core.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V5 签名的黄金向量（来自 openhongguo 0.4.2 的 `internal/protocol/sign/testdata/`，
 * 由真实 SDK 在模拟器里产出）。三份文件都要逐条过：
 * - `f13_v5.txt`：x-medusa field 13 的 16 分支 digest；
 * - `medusa_v5.tsv`：x-medusa 整包；
 * - `headers_v5.tsv`：x-gorgon 与 x-helios。
 */
class V5SigningTest {

    private fun resource(path: String): String = javaClass.getResource(path)!!.readText()

    private fun lines(path: String): List<String> = resource(path).lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()

    @Test
    fun field13DigestMatchesSdkVectors() {
        var heads = 0
        var tails = 0
        for (line in lines("/protocol/v5/f13_v5.txt")) {
            val parts = line.split(':')
            val raw = hex(parts[0])
            val variant = parts[1].toInt()
            val want = hex(parts[2])
            assertEquals(raw.size, 52)
            assertEquals(want.size, 20)
            val sm3 = raw.copyOfRange(0, 32)
            val body = raw.copyOfRange(32, 48)
            val ts = raw.i32(48, little = true)
            val head = want.copyOfRange(0, 16)

            assertEquals("tail mismatch (variant $variant)", want.copyOfRange(16, 20).toList(), F13V5.tail(head).toList())
            tails++
            when (variant) {
                5 -> {
                    assertEquals("head mismatch (variant 5)", head.toList(), F13V5.headMd5(sm3, body, ts).toList())
                    heads++
                }
                12 -> {
                    assertEquals("head mismatch (variant 12)", head.toList(), F13V5.headSha(sm3, body, ts).toList())
                    heads++
                }
            }
        }
        assertTrue("too few heads: $heads", heads >= 60)
        assertTrue("too few tails: $tails", tails >= 320)
    }

    @Test
    fun digestPicksTheImplementedBranchForTheVariant() {
        val sm3 = sm3("query=abc".toByteArray())
        val body = digest("MD5", "body".toByteArray())
        var seen5 = false
        var seen12 = false
        for (ts in 1763460000 until 1763463000) {
            val variant = F13V5.variant(sm3, body, ts)
            val got = F13V5.digest(sm3, body, ts)
            assertEquals("ts $ts variant $variant", F13V5.supported(variant), got != null)
            if (variant == 5 && got != null) {
                assertEquals(F13V5.headMd5(sm3, body, ts).toList(), got.copyOfRange(0, 16).toList())
                seen5 = true
            }
            if (variant == 12 && got != null) {
                assertEquals(F13V5.headSha(sm3, body, ts).toList(), got.copyOfRange(0, 16).toList())
                seen12 = true
            }
        }
        assertTrue("样本时间窗内应同时覆盖 branch 5 与 12", seen5 && seen12)
    }

    @Test
    fun medusaMatchesSdkVectors() {
        var n = 0
        for (line in lines("/protocol/v5/medusa_v5.tsv")) {
            val cols = line.split('\t')
            assertEquals(7, cols.size)
            val rawUrl = cols[0]
            val bodyHex = cols[1]
            val ts = cols[2].toInt()
            val deviceId = cols[3]
            val envJson = JSONObject(cols[4])
            val rndJson = JSONObject(cols[5])
            val want = cols[6]
            val body = if (bodyHex == "-") null else hex(bodyHex)

            val env = MedusaEnv(
                pid = envJson.getLong("PID"),
                ppid = envJson.getLong("PPID"),
                launchMillis = envJson.getLong("LaunchMillis"),
                clock18 = envJson.getLong("Clock18"),
                clock19 = envJson.getLong("Clock19"),
                clock20 = envJson.getLong("Clock20"),
                channel = envJson.getString("Channel"),
                unH = envJson.getLong("UnH"),
                fkd = envJson.getLong("Fkd"),
                pd = envJson.getLong("Pd"),
                sts = envJson.getLong("Sts"),
                lp = envJson.getString("Lp"),
                fl = envJson.getString("Fl"),
                // 向量来自模拟器：Go 测试同样先置 377，设备布局为 nil
                status = MedusaEnv.STATUS_EMULATOR,
                device = null,
            )
            val rnd = MedusaRandom(
                message = rndJson.getInt("Message"),
                key = rndJson.getInt("Key"),
                packed = rndJson.getInt("Packed"),
            )
            val query = rawUrl.substringAfter('?')
            val input = MedusaV5.input(query, body, ts)
            assertNotNull("vector $n selects an unsupported field-13 variant", input)
            val got = MedusaV5.assemble(input!!, deviceId, env, rnd)
            assertEquals("vector $n (ts $ts, body ${body != null})", want, got)
            n++
        }
        assertTrue("only $n vectors", n >= 8)
    }

    @Test
    fun gorgonAndHeliosMatchSdkVectors() {
        var n = 0
        for (line in lines("/protocol/v5/headers_v5.tsv")) {
            val cols = line.split('\t')
            val rawUrl = cols[0]
            val bodyHex = cols[1]
            val ts = cols[2].toInt()
            val wantGorgon = cols[3]
            val wantHelios = cols[4]
            val body = if (bodyHex == "-") null else hex(bodyHex)
            val query = rawUrl.substringAfter('?')

            // x-gorgon 的随机数在生成物字节 2-3（结果里明文带出）
            val gorgonBytes = hex(wantGorgon)
            val random = gorgonBytes[2].u() or (gorgonBytes[3].u() shl 8)
            // 向量是模拟器 flags 下产出的（字节 4-5 = 08 00），与 Go 测试一致
            val gotGorgon = GorgonV5.sign(query, body, ts, random, MedusaV5.EMULATOR_FLAGS)
            assertEquals("x-gorgon = $wantGorgon", wantGorgon, gotGorgon)

            val heliosBytes = decode64(wantHelios)
            val heliosRandom = heliosBytes.i32(0, little = true)
            assertEquals("x-helios = $wantHelios", wantHelios, HeliosV5.sign(ts, heliosRandom))
            n++
        }
        assertTrue("only $n vectors", n >= 8)
    }

    @Test
    fun gorgonCarriesTheMedusaFlags() {
        val emulator = GorgonV5.sign("a=1", null, 1763460000, 0x1234, MedusaV5.EMULATOR_FLAGS)
        assertTrue("模拟器 flags 头部：$emulator", emulator.startsWith("8404" + "3412" + "0800"))
        val device = GorgonV5.sign("a=1", null, 1763460000, 0x1234)
        assertTrue("真机 flags 字节 4-5 全零：$device", device.startsWith("8404" + "3412" + "0000"))
        assertTrue("flags 参与加密流，不只是字节摆设", !emulator.endsWith(device.substring(12)))
    }

    @Test
    fun deviceLayoutReportsRealDeviceShape() {
        val query = "device_platform=android&device_type=Z500M&device_brand=asus&os_version=7.0" +
            "&version_name=7.4.3.32&device_id=1234567890123456"
        val device = MedusaV5.deviceOf(query, "1234567890123456")
        assertNotNull(device)
        assertEquals("Z500M", device!!.model)
        assertEquals("asus", device.brand)
        assertEquals("7.0", device.osVersion)
        assertEquals("7.4.3.32", device.appVersion)
        // 同一 deviceID 派生结果稳定，不同 deviceID 不同
        assertEquals(device, MedusaV5.deviceOf(query, "1234567890123456"))
        val other = MedusaV5.deviceOf(query, "1234567890123457")!!
        assertTrue("存储/安装时间应按 deviceID 派生", other.installMillis != device.installMillis || other.storageFreeGb != device.storageFreeGb)
        assertTrue("安装时间应早于 2026-11-23", device.installMillis < 1795440816000L)
        assertTrue("剩余空间小于总量", device.storageFreeGb < device.storageGb && device.memoryFreeGb < device.memoryGb)

        // 进 message 时带 369 与真机字段（挑一个 F13 命中已实现分支的 ts）
        var ts = 1763460000
        var input: MedusaV5.Input? = null
        while (input == null && ts < 1763460200) input = MedusaV5.input(query, null, ts++)
        assertNotNull("应能在 200ms 内挑到 F13 分支", input)
        val env = MedusaV5.envFor(query, "1234567890123456")
        assertEquals(MedusaEnv.STATUS_DEVICE, env.status)
        val packed = MedusaV5.assemble(input!!, "1234567890123456", env, MedusaRandom(1, 2, 3))
        assertTrue(packed.isNotEmpty())
    }
}
