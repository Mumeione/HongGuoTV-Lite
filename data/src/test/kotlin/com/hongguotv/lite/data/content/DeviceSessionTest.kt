package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpResponse
import com.hongguotv.lite.data.http.HttpTransport
import com.hongguotv.lite.data.library.KeyValueStore
import com.hongguotv.lite.data.library.ValidatingMemoryStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

/**
 * 设备注册的落盘与"只注册一次"：一台设备在服务端只能是一台设备。
 *
 * 这些断言挡的是旧实现的行为——每次启动随机换一对 id，等于每开机一次就多一台设备。
 */
class DeviceSessionTest {

    private class RegisterTransport(
        /** 第 [calls] 次注册的响应；默认每次下发一对新 id（真实服务端就是这样）。 */
        private val bodyFor: (Int) -> String = { call ->
            """{"device_id":${4175314086266698L + call},"install_id":${4175314086270794L + call},"new_user":1}"""
        },
        private val cookies: List<String> = listOf("install_id=4175314086270795; Path=/", "ttreq=1\$abc; Path=/"),
        private val latencyMs: Long = 0,
    ) : HttpTransport {
        var calls = 0
            private set
        val requests = mutableListOf<SignedRequest>()

        override suspend fun text(request: SignedRequest): String = error("注册要读 Set-Cookie，必须走 response")

        override suspend fun response(request: SignedRequest): HttpResponse {
            calls++
            requests += request
            if (latencyMs > 0) delay(latencyMs)
            return HttpResponse(bodyFor(calls), cookies)
        }
    }

    private fun session(
        store: KeyValueStore,
        transport: HttpTransport,
        clock: () -> Long = { 1_000_000L },
    ): DeviceSession = DeviceSession(store, transport, clock = clock)

    private class Recording : DiagnosticsPort {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) = Unit
        override fun event(name: String, fields: Map<String, Any?>) {
            events += name to fields
        }
    }

    @Test
    fun `first ensure registers once and writes the identity to disk`() = runTest {
        val store = ValidatingMemoryStore()
        val transport = RegisterTransport()
        val devices = session(store, transport)

        val snapshot = devices.ensure()
        assertEquals("4175314086266699", snapshot.identity.deviceId)
        assertEquals("4175314086270795", snapshot.identity.installId)
        assertEquals(DeviceProfile.DEFAULT, snapshot.profile)
        assertEquals("1\$abc", snapshot.cookies["ttreq"])
        assertEquals(1, transport.calls)
        assertNotNull("注册结果必须落盘", store.all()[DeviceSession.KEY_REGISTRATION])

        // 第二次 ensure 不再发请求
        devices.ensure()
        assertEquals(1, transport.calls)
    }

    @Test
    fun `a restarted app reads the stored identity instead of registering again`() = runTest {
        val store = ValidatingMemoryStore()
        session(store, RegisterTransport()).ensure()

        val nextTransport = RegisterTransport()
        val restarted = session(store, nextTransport)
        assertNotNull("启动时就能拿到身份", restarted.snapshot())
        assertEquals("4175314086266699", restarted.ensure().identity.deviceId)
        assertEquals("重启不应重新注册", 0, nextTransport.calls)
    }

    @Test
    fun `concurrent ensure collapses into one registration`() = runTest {
        val transport = RegisterTransport(latencyMs = 50)
        val devices = session(ValidatingMemoryStore(), transport)
        coroutineScope {
            List(8) { async { devices.ensure() } }.awaitAll()
        }
        assertEquals("并发首次请求只注册一次", 1, transport.calls)
    }

    @Test
    fun `every renew rotates to the next tablet without a cooldown`() = runTest {
        val transport = RegisterTransport()
        val devices = session(ValidatingMemoryStore(), transport)
        val first = devices.ensure()
        assertEquals(1, transport.calls)

        // 2026-12 起没有 12 小时冷却：空体场景由取流层限次（同设备 2 次 → 换设备 ≤2 次）
        val second = devices.renew("EmptyBody")
        assertNotNull(second)
        assertEquals(2, transport.calls)
        assertEquals("换新要轮换机型，不能还是同一台", DeviceProfile.of(1), second!!.profile)
        assertEquals("首次注册时间保留", first.registeredAt, second.registeredAt)
        assertEquals("换新必须拿到一对新身份", DeviceIdentity("4175314086266700", "4175314086270796"), second.identity)

        val third = devices.renew("EmptyBody")
        assertNotNull(third)
        assertEquals(3, transport.calls)
        assertEquals("再换一次 → 第三份档案", DeviceProfile.of(2), third!!.profile)
    }

    @Test
    fun `manual re-register shares the renew path and rotates the profile`() = runTest {
        val now = 1_000_000L
        val transport = RegisterTransport()
        val devices = session(ValidatingMemoryStore(), transport) { now }
        devices.ensure()
        assertEquals(1, transport.calls)

        assertTrue(devices.reRegister())
        assertEquals(2, transport.calls)
        assertEquals("换新仍要轮换机型", DeviceProfile.of(1), devices.snapshot()!!.profile)
        assertEquals("renewedAt 照常刷新", now, devices.snapshot()!!.renewedAt)
    }

    @Test
    fun `a failed manual re-register keeps the old identity usable`() = runTest {
        var now = 1_000_000L
        val store = ValidatingMemoryStore()
        val devices = session(store, RegisterTransport()) { now }
        val first = devices.ensure()

        val rejecting = DeviceSession(store, RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" }), clock = { now })
        assertEquals(first.identity, rejecting.ensure().identity)
        // 失败返回 false，不抛：按钮只需要知道"没换成"，旧身份还在
        assertFalse(rejecting.reRegister())
        assertEquals("失败后旧身份必须还能用", first.identity, rejecting.snapshot()?.identity)
    }

    @Test
    fun `a manual re-register right after a failed one does not hammer the endpoint`() = runTest {
        var now = 1_000_000L
        val store = ValidatingMemoryStore()
        session(store, RegisterTransport()).ensure()

        val rejecting = RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" })
        val devices = DeviceSession(store, rejecting, clock = { now })
        assertFalse(devices.reRegister())
        assertEquals(1, rejecting.calls)

        // 连点：退避期内不再发注册请求（否则一次风控能被点出几十台设备）
        now += 10_000
        assertFalse(devices.reRegister())
        assertEquals(1, rejecting.calls)

        // 过了退避期才真的再试一次
        now += 60_000
        assertFalse(devices.reRegister())
        assertEquals(2, rejecting.calls)
    }

    @Test
    fun `a rejected registration does not clobber an existing identity`() = runTest {
        var now = 1_000_000L
        val store = ValidatingMemoryStore()
        val good = RegisterTransport()
        val devices = session(store, good) { now }
        val first = devices.ensure()

        val rejecting = RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" })
        val failing = DeviceSession(store, rejecting, clock = { now })
        // 新实例从盘上读到的仍是旧身份；换新失败时必须保留它
        assertEquals(first.identity, failing.ensure().identity)
        assertNull(failing.renew("EmptyBody"))
        assertEquals(first.identity, failing.ensure().identity)
    }

    @Test
    fun `a rejected first registration surfaces a device error`() = runTest {
        val devices = session(ValidatingMemoryStore(), RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" }))
        assertFailsWith<UpstreamError.Device> { devices.ensure() }
        assertNull(devices.snapshot())
    }

    @Test
    fun `a failed registration backs off for a minute`() = runTest {
        var now = 1_000_000L
        val transport = RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" })
        val devices = session(ValidatingMemoryStore(), transport) { now }
        assertFailsWith<UpstreamError.Device> { devices.ensure() }
        assertEquals(1, transport.calls)

        // 退避期内：下一个内容请求不再打注册接口
        now += 30_000
        assertFailsWith<UpstreamError.Device> { devices.ensure() }
        assertEquals(1, transport.calls)

        // 过了退避期才允许再试一次
        now += 60_000
        assertFailsWith<UpstreamError.Device> { devices.ensure() }
        assertEquals(2, transport.calls)
    }

    @Test
    fun `corrupted stored registration falls back to registering again`() = runTest {
        val store = ValidatingMemoryStore(mapOf(DeviceSession.KEY_REGISTRATION to "{not-json"))
        val transport = RegisterTransport()
        val devices = session(store, transport)
        assertNull("坏数据不能当身份用", devices.snapshot())
        assertEquals("4175314086266699", devices.ensure().identity.deviceId)
        assertEquals(1, transport.calls)
    }

    @Test
    fun `registration request is an unsigned octet stream to the documented endpoint`() = runTest {
        val transport = RegisterTransport()
        session(ValidatingMemoryStore(), transport).ensure()
        val request = transport.requests.single()
        assertEquals(HttpMethod.POST, request.method)
        assertTrue(request.url, request.url.startsWith("https://log5-applog-lf.fqnovel.com/service/2/device_register/"))
        assertEquals("application/octet-stream;tt-data=a", request.contentType)
        assertTrue("body 是二进制 ttEncrypt，不是文本", (request.body?.size ?: 0) > 100)
        assertEquals(
            "body 的 MD5 大写",
            java.security.MessageDigest.getInstance("MD5").digest(request.body).joinToString("") { "%02X".format(it) },
            request.headers["x-ss-stub"],
        )
        // 不能带签名头
        assertTrue(request.headers.keys.none { it.startsWith("x-gorgon") || it.startsWith("x-medusa") })
    }

    @Test
    fun `stored json is the only source of truth across instances`() = runTest {
        val store = ValidatingMemoryStore()
        session(store, RegisterTransport()).ensure()
        val raw = JSONObject(store.all()[DeviceSession.KEY_REGISTRATION] as String)
        assertEquals("4175314086266699", raw.getString("device_id"))
        assertEquals("落盘带结构版本，升级迁移靠它", 3, raw.getInt("schema"))
        assertEquals(DeviceProfile.DEFAULT.model, raw.getJSONObject("profile").getString("model"))
        assertEquals(DeviceProfile.DEFAULT.osVersion, raw.getJSONObject("profile").getString("os_version"))
        // 身份与档案是一起存的：只存 id 会让下次启动用错机型
        assertEquals(DeviceProfile.DEFAULT.osApi, raw.getJSONObject("profile").getInt("os_api"))
    }

    /** 渠道口径与语言/pad 判定都读档案：落盘与重启必须往返，不能悄悄回到默认值。 */
    @Test
    fun `channel and language fields of the profile survive a restart`() = runTest {
        val store = ValidatingMemoryStore()
        store.commit(mapOf(
            DeviceSession.KEY_REGISTRATION to JSONObject()
                .put("schema", 3)
                .put("device_id", "7123456789012345678")
                .put("install_id", "8123456789012345678")
                .put("cdid", "cdid-1")
                .put("klink_egdi", "k")
                .put("profile", JSONObject()
                    .put("model", "Z500M").put("brand", "asus").put("manufacturer", "asus")
                    .put("os_version", "7.0").put("os_api", 24).put("build_id", "NRD90M")
                    .put("resolution", "2048x1536").put("dpi", 264).put("rom", "NRD90M")
                    .put("rom_version", "Z500M_NRD90M release-keys").put("display_density", "xhdpi")
                    .put("channel", "googleplay").put("cpu_abi", "arm64-v8a")
                    .put("package_name", "com.example.pkg").put("app_version", "9.9.9")
                    .put("version_code", 99999).put("language", "en")
                    .put("ua_locale", "en_US").put("dragon_device_type", "phone"))
                .toString(),
        ))
        val parsed = session(store, RegisterTransport()).snapshot()!!.profile
        assertEquals("com.example.pkg", parsed.packageName)
        assertEquals("9.9.9", parsed.appVersion)
        assertEquals(99999, parsed.versionCode)
        assertEquals("en", parsed.language)
        assertEquals("en_US", parsed.uaLocale)
        assertEquals("phone", parsed.dragonDeviceType)

        // 反过来：新注册写回盘上的 JSON 也要带这六项（下次启动不再回落默认值）
        val fresh = ValidatingMemoryStore()
        session(fresh, RegisterTransport()).ensure()
        val saved = JSONObject(fresh.all()[DeviceSession.KEY_REGISTRATION] as String).getJSONObject("profile")
        assertEquals(DeviceProfile.DEFAULT.packageName, saved.getString("package_name"))
        assertEquals(DeviceProfile.DEFAULT.appVersion, saved.getString("app_version"))
        assertEquals(DeviceProfile.DEFAULT.versionCode, saved.getInt("version_code"))
        assertEquals(DeviceProfile.DEFAULT.language, saved.getString("language"))
        assertEquals(DeviceProfile.DEFAULT.uaLocale, saved.getString("ua_locale"))
        assertEquals(DeviceProfile.DEFAULT.dragonDeviceType, saved.getString("dragon_device_type"))
    }

    /** 注册用的 cdid 要落盘并复用到 query：注册 body 与请求各用一个随机值就是自相矛盾。 */
    @Test
    fun `the registration cdid is persisted for later queries`() = runTest {
        val store = ValidatingMemoryStore()
        val devices = session(store, RegisterTransport())

        val snapshot = devices.ensure()

        assertTrue("cdid 不能为空", snapshot.cdid.isNotBlank())
        val raw = JSONObject(store.all()[DeviceSession.KEY_REGISTRATION] as String)
        assertEquals("落盘的 cdid 要与内存态一致", snapshot.cdid, raw.getString("cdid"))
    }

    /** 旧落盘结构（没有 schema 字段）= 另一套包名/版本/UA：视为未注册，重注册一次。 */
    @Test
    fun `a snapshot from the old channel profile is re-registered once`() = runTest {
        val store = ValidatingMemoryStore(
            mapOf(
                DeviceSession.KEY_REGISTRATION to JSONObject()
                    .put("device_id", "4175314086266699")
                    .put("install_id", "4175314086270795")
                    .put("profile", JSONObject().put("model", "SM-T580").put("brand", "samsung")
                        .put("manufacturer", "samsung").put("os_version", "8.1.0").put("os_api", 27)
                        .put("build_id", "M1AJQ.T580XXU4CTK1").put("resolution", "1920x1200")
                        .put("dpi", 240).put("rom", "x").put("rom_version", "y"))
                    .toString(),
            ),
        )
        val transport = RegisterTransport()
        val devices = session(store, transport)

        // 无 schema 的残档也算"待升级"：旧身份可回退，但 ensure 会先补一次注册
        assertEquals("4175314086266699", devices.snapshot()?.identity?.deviceId)
        val upgraded = devices.ensure()
        assertEquals("只重注册一次", 1, transport.calls)
        assertEquals("4175314086266699", upgraded.identity.deviceId)
    }

    @Test
    fun `identity shape is validated when loading`() = runTest {
        val store = ValidatingMemoryStore(
            mapOf(
                DeviceSession.KEY_REGISTRATION to JSONObject()
                    .put("device_id", "not-a-number")
                    .put("install_id", "800000000000000002")
                    .put("profile", JSONObject().put("model", "SM-T580"))
                    .toString(),
            ),
        )
        val devices = session(store, RegisterTransport())
        assertNull(devices.snapshot())
        assertEquals(DeviceIdentity("4175314086266699", "4175314086270795"), devices.ensure().identity)
    }

    @Test
    fun `register response klink_egdi lands in the snapshot and on disk`() = runTest {
        val store = ValidatingMemoryStore()
        val transport = RegisterTransport(bodyFor = {
            """{"device_id":4175314086266699,"install_id":4175314086270795,"new_user":1,"klink_egdi":"AAIA3lXaWjiDsN9MoLh6aFo6","device_token":"AAA3OP7X"}"""
        })
        val devices = session(store, transport)

        val snapshot = devices.ensure()
        assertEquals("AAIA3lXaWjiDsN9MoLh6aFo6", snapshot.klinkEgdi)

        val stored = JSONObject(store.all()[DeviceSession.KEY_REGISTRATION] as String)
        assertEquals("落盘结构升级到 schema 3", 3, stored.getInt("schema"))
        assertEquals("AAIA3lXaWjiDsN9MoLh6aFo6", stored.getString("klink_egdi"))
    }

    @Test
    fun `a schema-2 snapshot from before klink is re-registered once`() = runTest {
        val store = ValidatingMemoryStore(
            mapOf(
                DeviceSession.KEY_REGISTRATION to schema2Snapshot("4175314086266699", "4175314086270795"),
            ),
        )
        val transport = RegisterTransport(bodyFor = {
            """{"device_id":5175314086266699,"install_id":5175314086270795,"new_user":1,"klink_egdi":"AAKIZb6omN7ncDq0"}"""
        })
        val devices = session(store, transport)

        // 旧档案仍然可用（不阻塞播放），只是缺 klink
        assertEquals("4175314086266699", devices.snapshot()?.identity?.deviceId)
        val snapshot = devices.ensure()
        assertEquals("升级重注册恰好一次", 1, transport.calls)
        assertEquals("5175314086266699", snapshot.identity.deviceId)
        assertEquals("AAKIZb6omN7ncDq0", snapshot.klinkEgdi)
    }

    @Test
    fun `a failed upgrade re-register falls back to the old snapshot`() = runTest {
        val store = ValidatingMemoryStore(
            mapOf(
                DeviceSession.KEY_REGISTRATION to schema2Snapshot("4175314086266699", "4175314086270795"),
            ),
        )
        // 平台拒绝注册（device_id=0）：升级失败
        val transport = RegisterTransport(bodyFor = { """{"device_id":0,"install_id":0}""" })
        val devices = session(store, transport)

        val snapshot = devices.ensure()
        assertEquals("旧档案回退继续用，不阻塞播放", "4175314086266699", snapshot.identity.deviceId)
        assertEquals("", snapshot.klinkEgdi)
        assertEquals("只尝试了一次升级", 1, transport.calls)

        devices.ensure()
        assertEquals("同一进程内不再反复尝试", 1, transport.calls)
    }

    private fun schema2Snapshot(deviceId: String, installId: String): String = JSONObject()
        .put("schema", 2)
        .put("device_id", deviceId)
        .put("install_id", installId)
        .put("cdid", "old-cdid")
        .put("profile", JSONObject().put("model", "SM-T580").put("brand", "samsung")
            .put("manufacturer", "samsung").put("os_version", "8.1.0").put("os_api", 27)
            .put("build_id", "M1AJQ.T580XXU4CTK1").put("resolution", "1920x1200")
            .put("dpi", 240).put("rom", "x").put("rom_version", "y"))
        .toString()

    @Test
    fun `a response without klink_egdi still yields a usable snapshot`() = runTest {
        val record = Recording()
        val transport = RegisterTransport() // 默认响应没有 klink_egdi
        val devices = DeviceSession(ValidatingMemoryStore(), transport, diagnostics = record)

        val snapshot = devices.ensure()
        assertEquals("", snapshot.klinkEgdi)
        assertNotNull("设备仍然可用", snapshot.identity)
        assertTrue(
            "缺 klink 要留诊断：${record.events}",
            record.events.any { it.first == "device.klink_missing" },
        )
    }

    @Test
    fun `persist failure does not fail registration`() = runTest {
        // 磁盘满 = commit 抛异常：注册本身成功过，落盘失败不该把这次注册变成内容请求失败；
        // 内存态（current）已在写盘前更新，重启后重新注册即可
        val throwing = object : KeyValueStore {
            override fun all(): Map<String, Any?> = emptyMap()
            override fun commit(values: Map<String, Any?>) = throw IllegalStateException("disk full")
        }
        val transport = RegisterTransport()
        val devices = session(throwing, transport)

        val snapshot = devices.ensure()
        assertEquals("4175314086266699", snapshot.identity.deviceId)
        assertEquals(1, transport.calls)
        // 本次会话继续用内存态身份，不会因为写盘失败而重复注册
        assertEquals(snapshot, devices.snapshot())
    }
}
