package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DevicePort
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.port.UpstreamError
import com.hongguotv.core.protocol.DeviceIdentity
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.DeviceRegister
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import com.hongguotv.lite.data.library.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

/**
 * 一台设备在平台上的身份：`device_id` + `install_id` + 注册档案 + 下发的 Cookie。
 *
 * 三者必须一起用：query 里的 `device_id/iid`、x-medusa 里的机型/系统、
 * 注册下发的 Cookie 是"同一台设备"的三份描述。拆开用（比如只换 id 不换机型）
 * 比不注册更容易被风控挑出来。
 */
data class DeviceSnapshot(
    val identity: DeviceIdentity,
    val profile: DeviceProfile,
    val cookies: Map<String, String> = emptyMap(),
    /** 首次注册时间（毫秒）。 */
    val registeredAt: Long = 0,
    /** 最近一次"风控后换新"的时间（0 = 从未换过）。 */
    val renewedAt: Long = 0,
    /** 注册时用的 cdid：之后每个请求的 query 都要带同一个值（官方就是同一个）。 */
    val cdid: String = "",
    /**
     * 注册响应下发的设备证明 token（klink_egdi）：之后每个签名请求的公共 query 末尾
     * 都带它。响应缺失时为空串——设备照常可用，只是 query 不带这一项（不阻塞播放）。
     */
    val klinkEgdi: String = "",
)

/**
 * 内容端点的身份来源。生产是 [DeviceSession]，单测/探针用 [FixedDeviceIdentity]。
 *
 * 单独抽接口而不是直接传 `DeviceIdentity`：身份可能在运行期被**风控换新**，
 * 签名器必须每次取当前值，而不是在构造时固化一份。
 */
interface DeviceIdentitySource {
    /** 当前身份；还没注册过时为 null。 */
    fun snapshot(): DeviceSnapshot?

    /** 确保有身份：没注册就先注册，并发调用收敛成一次请求。失败抛 [UpstreamError]。 */
    suspend fun ensure(): DeviceSnapshot

    /** 换一台设备（新身份 + 下一份平板档案）。最近注册失败退避期内返回 null。 */
    suspend fun renew(reason: String): DeviceSnapshot?
}

/** 固定身份：单测与真网探针用，不发起注册。 */
class FixedDeviceIdentity(private val value: DeviceSnapshot) : DeviceIdentitySource {
    override fun snapshot(): DeviceSnapshot = value
    override suspend fun ensure(): DeviceSnapshot = value
    override suspend fun renew(reason: String): DeviceSnapshot? = null
}

/**
 * 设备注册与身份落盘：**一台设备只注册一次**（2026-10-24 维护者口径）。
 *
 * 以前本机每次启动随机生成一对数字当身份（`AnonymousIdentity`）——那等于每次启动都
 * 在服务端变成一台新设备，既拿不到搜索数据，也在把设备数刷起来。现在只有一条路：
 *
 * 1. 启动时 [ensure]：本地没有注册结果就发一次匿名 `device_register`，成功后
 *    id / 档案 / Cookie 一起落盘；以后每次启动都读这一份，**不再注册**；
 * 2. 平台要求换设备（`needsNewDevice`）或取流 200 空体时 [renew]：换下一份平板档案 + 一对新身份。
 *    没有冷却——什么时候换、换几台由 [DeviceGate] 的两套策略决定（内容：平台码换 1 台；取流：同设备
 *    2 次空体才换、最多 2 台），本类不判断原因，只执行换新、轮换档案与失败退避；
 * 3. 注册请求本身不带账号、不带签名头，模拟的是匿名游客。
 */
class DeviceSession(
    private val store: KeyValueStore,
    private val http: HttpTransport,
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
) : DeviceIdentitySource, DevicePort {

    private val mutex = Mutex()

    @Volatile
    private var current: DeviceSnapshot? = load()

    /**
     * 升级挂起：load 读到旧 schema（2，缺 klink_egdi）时置位——ensure 先补一次注册，
     * 失败就回落旧档案（schema 3 但响应缺字段的档案不算"待升级"，避免每次启动都重注册）。
     */
    @Volatile
    private var upgradePending = false

    /** 上次注册失败的现场：失败后 60 秒内不再发请求，避免每个内容请求都重注册一遍。 */
    @Volatile
    private var failureAt = 0L

    @Volatile
    private var failure: Throwable? = null

    override fun snapshot(): DeviceSnapshot? = current

    override suspend fun ensure(): DeviceSnapshot {
        current?.takeIf { !upgradePending }?.let { return it }
        blocked()?.let { throw it }
        return mutex.withLock {
            current?.takeIf { !upgradePending }?.let { return it }
            blocked()?.let { throw it }
            val pending = current
            if (pending != null) {
                // 旧 schema（2）档案补 klink：同机型换一份新身份，失败就回退旧档案继续用
                // （spec 口径：重注册失败不阻塞播放，旧身份不带 klink 仍是合法设备）
                upgradePending = false
                try {
                    registerOnce(DeviceProfile.indexOf(pending.profile), renewed = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    diagnostics.event(
                        "device.klink_upgrade_failed",
                        mapOf("error" to error.javaClass.simpleName),
                    )
                    pending
                }
            } else {
                register(nextProfileIndex = 0, renewed = false)
            }
        }
    }

    /** 退避期内的上次失败；过了退避期返回 null（允许再试一次）。 */
    private fun blocked(): Throwable? =
        failure?.takeIf { clock() - failureAt < FAILURE_BACKOFF_MS }

    override suspend fun renew(reason: String): DeviceSnapshot? = rotate(reason)

    /**
     * 手动换一台设备：与自动换新同一条路，只受"注册失败后 60 秒退避"约束（防失败风暴/连点）。
     */
    override suspend fun reRegister(): Boolean = rotate(MANUAL_REASON) != null

    private suspend fun rotate(reason: String): DeviceSnapshot? {
        // 刚失败过的这一分钟不发请求：自动换新与手动点击都一样
        blocked()?.let { return null }
        val base = current ?: try {
            ensure()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return null
        }
        return mutex.withLock {
            val fresh = current ?: base
            // 换新失败不要把旧身份丢掉：旧身份还能继续试，丢掉只会让下次请求连签名都没有
            val next = try {
                register(nextProfileIndex = DeviceProfile.indexOf(fresh.profile) + 1, renewed = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnostics.event("device.renew_failed", mapOf("reason" to reason))
                return@withLock null
            }
            diagnostics.event("device.renewed", mapOf("reason" to reason, "model" to next.profile.model))
            next
        }
    }

    private suspend fun register(nextProfileIndex: Int, renewed: Boolean): DeviceSnapshot = try {
        registerOnce(nextProfileIndex, renewed).also {
            failure = null
            failureAt = 0
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        failure = error
        failureAt = clock()
        throw error
    }

    private suspend fun registerOnce(nextProfileIndex: Int, renewed: Boolean): DeviceSnapshot {
        val profile = DeviceProfile.of(nextProfileIndex)
        val now = clock()
        // 一次注册生成一个 cdid，注册 body 与之后所有 query 共用它
        val cdid = UUID.randomUUID().toString()
        val body = DeviceRegister.payload(
            profile = profile,
            now = now,
            randomId = { UUID.randomUUID().toString() },
            random = random,
            cdid = cdid,
        )
        val request = SignedRequest(
            method = HttpMethod.POST,
            url = DeviceRegister.url(),
            headers = DeviceRegister.headers(body, profile, now),
            // Content-Type 必须带 `tt-data=a`：OkHttp 会用 RequestBody 的 media type 覆盖同名头，
            // 只写 `application/octet-stream` 会把参数丢掉（服务端可能因此回 device_id=0）
            contentType = "application/octet-stream;tt-data=a",
            body = body,
        )
        val response = http.response(request)
        val registered = DeviceRegister.parse(response.body, response.setCookies)
            ?: throw UpstreamError.Device("rejected")
        if (registered.klinkEgdi.isBlank()) {
            // 负例留痕：档案可以不带 klink 继续用，但要知道"这份档案不全"
            diagnostics.event("device.klink_missing", emptyMap())
        }
        val snapshot = DeviceSnapshot(
            identity = DeviceIdentity(registered.deviceId, registered.installId),
            profile = profile,
            cookies = registered.cookies,
            registeredAt = if (renewed) current?.registeredAt ?: now else now,
            renewedAt = if (renewed) now else current?.renewedAt ?: 0L,
            cdid = cdid,
            klinkEgdi = registered.klinkEgdi,
        )
        persist(snapshot)
        diagnostics.event(
            "device.registered",
            mapOf(
                "new_user" to registered.newUser,
                "model" to profile.model,
                "api" to profile.osApi,
                "renewed" to renewed,
            ),
        )
        return snapshot
    }

    /** 写内存与磁盘只在注册成功后发生：失败时旧身份保持可用。 */
    private suspend fun persist(snapshot: DeviceSnapshot) {
        current = snapshot
        val encoded = encode(snapshot)
        // 注册一次才写一次，但不要在 Main 上落盘：SharedPreferences.commit 是同步磁盘写。
        // 落盘失败不反悔内存态（current 已是新身份）：磁盘满时本次会话照常用新身份、
        // 重启后重新注册；抛出去反而会把一次成功的注册变成内容请求失败。
        withContext(Dispatchers.IO) {
            runCatching { store.commit(mapOf(KEY_REGISTRATION to encoded)) }
                .onFailure {
                    diagnostics.event("device.persist", mapOf("error" to it.javaClass.simpleName))
                }
        }
    }

    private fun load(): DeviceSnapshot? {
        val raw = store.all()[KEY_REGISTRATION] as? String ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val snapshot = decode(json) ?: return null
        // schema 2 = klink_egdi 定案前的档案：能用，但要升级补全（ensure 里重注册一次）
        if (json.optInt("schema", 0) < SCHEMA) upgradePending = true
        return snapshot
    }

    private fun encode(snapshot: DeviceSnapshot): String = JSONObject().apply {
        put("schema", SCHEMA)
        put("device_id", snapshot.identity.deviceId)
        put("install_id", snapshot.identity.installId)
        put("registered_at", snapshot.registeredAt)
        put("renewed_at", snapshot.renewedAt)
        put("cdid", snapshot.cdid)
        // 不落空串：旧档案升级（schema 2→3）靠的是版本号，不是空字段
        if (snapshot.klinkEgdi.isNotBlank()) put("klink_egdi", snapshot.klinkEgdi)
        put(
            "cookies",
            JSONObject().apply { snapshot.cookies.forEach { (name, value) -> put(name, value) } },
        )
        put("profile", JSONObject().apply {
            put("model", snapshot.profile.model)
            put("brand", snapshot.profile.brand)
            put("manufacturer", snapshot.profile.manufacturer)
            put("os_version", snapshot.profile.osVersion)
            put("os_api", snapshot.profile.osApi)
            put("build_id", snapshot.profile.buildId)
            put("resolution", snapshot.profile.resolution)
            put("dpi", snapshot.profile.dpi)
            put("rom", snapshot.profile.rom)
            put("rom_version", snapshot.profile.romVersion)
            put("display_density", snapshot.profile.displayDensity)
            put("channel", snapshot.profile.channel)
            put("cpu_abi", snapshot.profile.cpuAbi)
            // 签名 query / UA / pad 判定都读档案的这几项（渠道口径与语言），重启后必须原样回来
            put("package_name", snapshot.profile.packageName)
            put("app_version", snapshot.profile.appVersion)
            put("version_code", snapshot.profile.versionCode)
            put("language", snapshot.profile.language)
            put("ua_locale", snapshot.profile.uaLocale)
            put("dragon_device_type", snapshot.profile.dragonDeviceType)
        })
    }.toString()

    private fun decode(json: JSONObject): DeviceSnapshot? {
        // 只有"比当前新"的 schema 才当未注册：本程序读不懂的新结构，硬解析只会
        // 拿到半份档案（缺字段的默认值会伪装成真身份）。旧 schema 在 load() 里
        // 标记升级，身份照常可用——旧机器仍是合法设备
        if (json.optInt("schema", 0) > SCHEMA) return null
        return runCatching {
            val p = json.getJSONObject("profile")
            val profile = DeviceProfile(
                model = p.getString("model"),
                brand = p.getString("brand"),
                manufacturer = p.getString("manufacturer"),
                osVersion = p.getString("os_version"),
                osApi = p.getInt("os_api"),
                buildId = p.getString("build_id"),
                resolution = p.getString("resolution"),
                dpi = p.getInt("dpi"),
                rom = p.getString("rom"),
                romVersion = p.getString("rom_version"),
                displayDensity = p.optString("display_density", "mdpi"),
                channel = p.optString("channel", DeviceProfile.DEFAULT.channel),
                cpuAbi = p.optString("cpu_abi", "arm64-v8a"),
                packageName = p.optString("package_name", DeviceProfile.DEFAULT.packageName),
                appVersion = p.optString("app_version", DeviceProfile.DEFAULT.appVersion),
                versionCode = p.optInt("version_code", DeviceProfile.DEFAULT.versionCode),
                language = p.optString("language", DeviceProfile.DEFAULT.language),
                uaLocale = p.optString("ua_locale", DeviceProfile.DEFAULT.uaLocale),
                dragonDeviceType = p.optString("dragon_device_type", DeviceProfile.DEFAULT.dragonDeviceType),
            )
            val cookies = json.optJSONObject("cookies")?.let { obj ->
                buildMap { obj.keys().forEach { key -> obj.optString(key).takeIf { it.isNotBlank() }?.let { put(key, it) } } }
            }.orEmpty()
            DeviceSnapshot(
                identity = DeviceIdentity(json.getString("device_id"), json.getString("install_id")),
                profile = profile,
                cookies = cookies,
                registeredAt = json.optLong("registered_at", 0L),
                renewedAt = json.optLong("renewed_at", 0L),
                cdid = json.optString("cdid", ""),
                klinkEgdi = json.optString("klink_egdi", ""),
            )
        }.getOrNull()
    }

    companion object {
        /** 注册结果在本地库里的键。改名 = 已装机的用户全部重新注册一遍，不要动。 */
        const val KEY_REGISTRATION = "device-registration"

        /**
         * 落盘结构版本。2 = GP 渠道口径；3 = 档案补 klink_egdi（2026-10-30 定案）。
         * 旧 schema 不整份丢弃：身份照常可用，ensure 时静默重注册一次补全，
         * 失败回退旧档案继续用——升级不能把一台能用的设备变成不能用的。
         */
        private const val SCHEMA = 3

        /** 手动重新注册的诊断口径：日志里要能分清"风控自动换的"与"用户按的"。 */
        private const val MANUAL_REASON = "manual"

        /** 注册失败后的退避：一分钟内不再为下一个内容请求重试注册。 */
        const val FAILURE_BACKOFF_MS = 60 * 1000L
    }
}
