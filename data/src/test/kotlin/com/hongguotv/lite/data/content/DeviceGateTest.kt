package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * 换设备门卫的两套策略：
 * - 内容请求：只在平台明确码 263175 / 263176 时换一台并重试一次；其余失败原样抛、不换；
 * - 取流：同设备连续两次空体才换（间隔 300ms），最多换 2 台，换不成或次数用尽抛最后一次空体；
 *   平台码规则同样覆盖取流（外层 content 包裹）。
 * 断言看「调用了哪些 ensure / renew、身份生效了几次、等了多久、发了哪些诊断事件」。
 */
private fun snapshot(id: String) = DeviceSnapshot(
    identity = DeviceIdentity(id, id),
    profile = DeviceProfile.DEFAULT,
    cdid = "cdid-$id",
)

class DeviceGateTest {

    private class FakeDevices(initial: DeviceSnapshot?) : DeviceIdentitySource {
        var current: DeviceSnapshot? = initial
        val calls = mutableListOf<String>()
        var ensureError: Throwable? = null
        var renewFails = false
        var renewCount = 0

        override fun snapshot(): DeviceSnapshot? = current

        override suspend fun ensure(): DeviceSnapshot {
            calls += "ensure"
            ensureError?.let { throw it }
            return current ?: error("测试没配置初始身份")
        }

        override suspend fun renew(reason: String): DeviceSnapshot? {
            calls += "renew:$reason"
            if (renewFails) return null
            renewCount++
            val nextId = "200000000$renewCount"
            val next = DeviceSnapshot(
                identity = DeviceIdentity(nextId, nextId),
                profile = DeviceProfile.DEFAULT,
                cdid = "cdid-$nextId",
            )
            current = next
            return next
        }
    }

    private class RecordingDiagnostics : DiagnosticsPort {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) = Unit
        override fun event(name: String, fields: Map<String, Any?>) {
            events += name to fields
        }
    }

    private class Harness {
        val devices = FakeDevices(snapshot("1000000001"))
        val diagnostics = RecordingDiagnostics()
        val applied = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        val gate = DeviceGate(
            devices = devices,
            diagnostics = diagnostics,
            onIdentity = { applied += it.identity.deviceId },
            pause = { pauses += it },
        )
    }

    // ---------- 内容请求策略 ----------

    @Test
    fun contentEnsuresIdentityBeforeRunningTheAction() = runBlocking {
        val h = Harness()
        val result = h.gate.content { "ok" }
        assertEquals("ok", result)
        assertEquals(listOf("ensure"), h.devices.calls)
        assertEquals(listOf("1000000001"), h.applied)
    }

    @Test
    fun contentRenewsOnceAndRetriesOnBothPlatformRenewCodes() {
        for (code in listOf(263175, 263176)) {
            val h = Harness()
            var attempts = 0
            val result = runBlocking {
                h.gate.content {
                    attempts++
                    if (attempts == 1) throw UpstreamError.RiskControl(code)
                    "ok"
                }
            }
            assertEquals("码 $code 换新后重试成功", "ok", result)
            assertEquals(2, attempts)
            assertEquals(listOf("ensure", "renew:risk-$code"), h.devices.calls)
            assertEquals(listOf("1000000001", "2000000001"), h.applied)
        }
    }

    @Test
    fun contentDoesNotRenewOrRetryOnOtherFailures() {
        val failures = listOf(
            UpstreamError.EmptyBody(),
            UpstreamError.RiskControl(101143, "throttle"),
            UpstreamError.Network(IOException("offline")),
            UpstreamError.HttpStatus(500),
            UpstreamError.Shape("data"),
            UpstreamError.Decrypt("key"),
        )
        for (failure in failures) {
            val h = Harness()
            var attempts = 0
            val thrown = try {
                runBlocking { h.gate.content { attempts++; throw failure } }
                null
            } catch (error: UpstreamError) {
                error
            }
            assertSame("${failure.javaClass.simpleName} 原样上抛", failure, thrown)
            assertEquals("不重试", 1, attempts)
            assertEquals("不换设备", listOf("ensure"), h.devices.calls)
            assertEquals(listOf("1000000001"), h.applied)
        }
    }

    @Test
    fun contentKeepsOldIdentityWhenRenewFails() {
        val h = Harness()
        h.devices.renewFails = true
        val failure = UpstreamError.RiskControl(263175)
        var attempts = 0
        val thrown = try {
            runBlocking { h.gate.content { attempts++; throw failure } }
            null
        } catch (error: UpstreamError) {
            error
        }
        assertSame("换新失败抛回原来的失败", failure, thrown)
        assertEquals(1, attempts)
        assertEquals(listOf("ensure", "renew:risk-263175"), h.devices.calls)
        assertEquals("新身份没生效，旧身份保持", listOf("1000000001"), h.applied)
    }

    @Test
    fun contentRetriesOnlyOnceWhenTheRetryAsksToRenewAgain() {
        val h = Harness()
        var attempts = 0
        val thrown = try {
            runBlocking { h.gate.content { attempts++; throw UpstreamError.RiskControl(263175) } }
            null
        } catch (error: UpstreamError) {
            error
        }
        assertTrue(thrown is UpstreamError.RiskControl)
        assertEquals(2, attempts)
        assertEquals("只换一次、只重试一次", listOf("ensure", "renew:risk-263175"), h.devices.calls)
        assertEquals(listOf("1000000001", "2000000001"), h.applied)
    }

    @Test
    fun ensureFailurePropagatesWithoutRunningTheAction() {
        val h = Harness()
        h.devices.ensureError = UpstreamError.Network(IOException("offline"))
        try {
            runBlocking { h.gate.content { fail("ensure 失败不该执行动作") } }
            fail("应抛出 ensure 的失败")
        } catch (error: UpstreamError.Network) {
            assertEquals("offline", error.cause?.message)
        }
        assertEquals(listOf("ensure"), h.devices.calls)
        assertTrue(h.applied.isEmpty())
    }

    @Test
    fun contentCancellationPropagatesWithoutRenewOrApply() {
        val h = Harness()
        try {
            runBlocking { h.gate.content { throw CancellationException("页面已离开") } }
            fail("取消必须原样抛出")
        } catch (cancelled: CancellationException) {
            assertEquals("页面已离开", cancelled.message)
        }
        assertEquals(listOf("ensure"), h.devices.calls)
        assertEquals(listOf("1000000001"), h.applied)
    }

    // ---------- 取流策略 ----------

    @Test
    fun streamRetriesSameDeviceOnceBeforeRenewing() {
        val h = Harness()
        var attempts = 0
        val result = runBlocking {
            h.gate.stream {
                attempts++
                if (attempts == 1) throw UpstreamError.EmptyBody()
                "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(2, attempts)
        assertEquals(listOf(300L), h.pauses)
        assertEquals("同设备重试成功不换设备", listOf("ensure"), h.devices.calls)
        assertEquals(listOf("1000000001"), h.applied)
        assertEquals(
            listOf("stream.empty" to mapOf("attempt" to 1, "resets" to 0)),
            h.diagnostics.events,
        )
    }

    @Test
    fun streamRenewsAfterTwoEmptyBodiesOnTheSameDevice() {
        val h = Harness()
        var attempts = 0
        val result = runBlocking {
            h.gate.stream {
                attempts++
                if (attempts <= 2) throw UpstreamError.EmptyBody()
                "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(listOf("ensure", "renew:playback-empty"), h.devices.calls)
        assertEquals(listOf("1000000001", "2000000001"), h.applied)
        // 换设备那一轮从第一次尝试开始，不额外等待
        assertEquals(listOf(300L), h.pauses)
        assertEquals(
            listOf(
                "stream.empty" to mapOf("attempt" to 1, "resets" to 0),
                "stream.empty" to mapOf("attempt" to 2, "resets" to 0),
                "stream.device_reset" to mapOf("reset" to 1),
            ),
            h.diagnostics.events,
        )
    }

    @Test
    fun streamStopsAfterTwoDeviceResets() {
        val h = Harness()
        var attempts = 0
        val thrown = try {
            runBlocking { h.gate.stream { attempts++; throw UpstreamError.EmptyBody() } }
            null
        } catch (error: UpstreamError) {
            error
        }
        assertTrue(thrown is UpstreamError.EmptyBody)
        assertEquals("3 台设备 × 同设备 2 次 = 6 次尝试", 6, attempts)
        assertEquals(listOf("ensure", "renew:playback-empty", "renew:playback-empty"), h.devices.calls)
        assertEquals(listOf("1000000001", "2000000001", "2000000002"), h.applied)
        assertEquals(listOf(300L, 300L, 300L), h.pauses)
        assertEquals(2, h.diagnostics.events.count { it.first == "stream.device_reset" })
        assertEquals(6, h.diagnostics.events.count { it.first == "stream.empty" })
        assertEquals(
            "attempt 计回 1 / resets 递增",
            listOf(
                mapOf("attempt" to 1, "resets" to 0),
                mapOf("attempt" to 2, "resets" to 0),
                mapOf("attempt" to 1, "resets" to 1),
                mapOf("attempt" to 2, "resets" to 1),
                mapOf("attempt" to 1, "resets" to 2),
                mapOf("attempt" to 2, "resets" to 2),
            ),
            h.diagnostics.events.filter { it.first == "stream.empty" }.map { it.second },
        )
    }

    @Test
    fun streamStopsWhenRenewIsRefusedWithoutStartingAnotherRound() {
        val h = Harness()
        h.devices.renewFails = true
        var attempts = 0
        try {
            runBlocking { h.gate.stream { attempts++; throw UpstreamError.EmptyBody() } }
            fail("换新失败应按空体上抛")
        } catch (error: UpstreamError.EmptyBody) {
            // expected
        }
        assertEquals("同设备两次就停，不再来一轮", 2, attempts)
        assertEquals(listOf("ensure", "renew:playback-empty"), h.devices.calls)
        assertEquals(listOf("1000000001"), h.applied)
        // 换新失败的这一轮不记 device_reset（旧实现先 renew 成功才记）
        assertEquals(0, h.diagnostics.events.count { it.first == "stream.device_reset" })
    }

    @Test
    fun streamPropagatesPlatformRenewCodeToTheContentPolicy() {
        val h = Harness()
        var attempts = 0
        val result = runBlocking {
            h.gate.stream {
                attempts++
                if (attempts == 1) throw UpstreamError.RiskControl(263175)
                "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(2, attempts)
        assertEquals(listOf("ensure", "renew:risk-263175"), h.devices.calls)
        assertEquals(listOf("1000000001", "2000000001"), h.applied)
        assertTrue("平台码直接在外层换新，不走空体等待", h.pauses.isEmpty())
    }

    @Test
    fun streamCancellationPropagatesWithoutPauseOrRenew() {
        val h = Harness()
        try {
            runBlocking { h.gate.stream { throw CancellationException("页面已离开") } }
            fail("取消必须原样抛出")
        } catch (cancelled: CancellationException) {
            assertEquals("页面已离开", cancelled.message)
        }
        assertEquals(listOf("ensure"), h.devices.calls)
        assertTrue(h.pauses.isEmpty())
        assertTrue(h.diagnostics.events.isEmpty())
    }
}
