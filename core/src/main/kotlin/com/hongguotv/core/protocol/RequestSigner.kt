package com.hongguotv.core.protocol

/** 签名后的完整请求。带 method，调用方不必再回表里查一次。 */
data class SignedRequest(
    val method: HttpMethod,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
    /** 请求体的 Content-Type：注册接口是 octet-stream，其余都是 JSON。 */
    val contentType: String = "application/json; charset=utf-8",
)

/**
 * 端点 → 请求。各套实现对应 [SignerKind]，由端点表的 `signer` 字段选择。
 *
 * 为什么要有这个接口：不同签名通道的 query 组成、头集合完全不同，而"哪个端点用哪套"
 * 是上游的事实，不该分散在调用点的分支里。换策略时改表一行，调用方不动。
 */
interface RequestSigner {
    val kind: SignerKind

    fun sign(endpoint: Endpoint, values: Map<String, String>): SignedRequest

    /**
     * 自带 body 的签名：用于 `binary` 端点（body 是动态拼出来的，表里写不成模板）。
     *
     * 压缩与 `x-ss-stub` 的先后顺序是**协议约束**（见 PROTOCOL.md「端点表」），
     * 所以两者都落在这里：压缩完再签，stub 自然覆盖实际发出的字节。
     * 默认实现直接拒绝——无签名通道没有 body 语义，静默忽略会让调用方以为请求发出去了。
     */
    fun signWithBody(endpoint: Endpoint, values: Map<String, String>, body: ByteArray?): SignedRequest =
        throw IllegalArgumentException("端点 ${endpoint.id} 的签名通道 ${kind.id} 不接受自带 body")
}

/** 按端点的 queryProfile 组装参数表；顺序 = 公共常量 → 端点参数，签名覆盖这个顺序。 */
private fun Endpoint.mergedQuery(
    values: Map<String, String>,
    identity: DeviceIdentity,
    profile: DeviceProfile = DeviceProfile.DEFAULT,
    cdid: String = "",
    klinkEgdi: String = "",
): LinkedHashMap<String, String> {
    val merged = LinkedHashMap<String, String>()
    if (queryProfile == QueryProfile.DEVICE) {
        merged.putAll(VendorConstants.device(identity, profile, cdid, klinkEgdi))
    }
    resolvedQuery(values).forEach { (key, value) -> merged[key] = value }
    return merged
}

/** 内容端点用：并入公共设备常量，query 含 ts，带五件套头。 */
class FullSuiteSigner internal constructor(
    private val crypto: Signer,
    private val identity: DeviceIdentity,
    private val profile: DeviceProfile = DeviceProfile.DEFAULT,
    /** 注册时用的 cdid：query 与注册 body 必须同值。 */
    private val cdid: String = "",
    /** 注册响应下发的设备证明 token；空 = 档案里没有，query 不带这一项。 */
    private val klinkEgdi: String = "",
) : RequestSigner {

    constructor(
        identity: DeviceIdentity,
        profile: DeviceProfile = DeviceProfile.DEFAULT,
        cookies: Map<String, String> = emptyMap(),
        cdid: String = "",
        klinkEgdi: String = "",
    ) : this(Signer(identity = identity, profile = profile, cookies = cookies), identity, profile, cdid, klinkEgdi)

    override val kind = SignerKind.FULL

    override fun sign(endpoint: Endpoint, values: Map<String, String>): SignedRequest =
        signWithBody(endpoint, values, null)

    override fun signWithBody(
        endpoint: Endpoint,
        values: Map<String, String>,
        body: ByteArray?,
    ): SignedRequest {
        require(endpoint.signer == kind) {
            "端点 ${endpoint.id} 声明用 ${endpoint.signer.id}，不该走 ${kind.id}"
        }
        val raw = body ?: endpoint.resolvedBody(values)
        // 空 body 的 POST 在上游看来是畸形请求，比不发更糟；GET 带 body 同理（签名覆盖的字节
        // 与传输层实际发送的不一致，谁也说不清服务端会怎么读）。
        require(raw != null || endpoint.method == HttpMethod.GET) {
            "端点 ${endpoint.id} 是 POST，必须自带 body"
        }
        require(raw == null || endpoint.method == HttpMethod.POST) {
            "端点 ${endpoint.id} 是 GET，不接受 body"
        }
        val sent = raw?.let { if (endpoint.gzipBody) gzipBytes(it) else it }
        val request = crypto.sign(
            endpoint.url(values),
            endpoint.mergedQuery(values, identity, profile, cdid, klinkEgdi),
            sent,
        )
        // 端点自带头先铺底，签名器算出来的头覆盖同名项：端点可以把头写错，但不能改签名
        val headers = linkedMapOf<String, String>().apply {
            putAll(endpoint.headers)
            putAll(request.headers)
            if (endpoint.gzipBody) put("Content-Encoding", "gzip")
        }
        return SignedRequest(endpoint.method, request.url, headers, request.body)
    }
}

/**
 * 无签名通道：不带任何签名头，query 原样拼接（值经 [urlEncode]）。
 * 目前端点表里只有设备注册声明 `none`，而注册请求由 `DeviceRegister` 自建、不走这里；
 * 保留它是为了签名注册表的完整性（[SignerKind.NONE] 仍要有实现）。
 *
 * UA 仍然带**注册档案那份**（平板机型 + 对应 Android 版本）：无签名不等于可以
 * 用另一台设备的身份，同一个 App 在服务端看来必须始终是同一台机器。
 */
class PlainSigner(private val profile: DeviceProfile = DeviceProfile.DEFAULT) : RequestSigner {

    override val kind = SignerKind.NONE

    override fun sign(endpoint: Endpoint, values: Map<String, String>): SignedRequest {
        require(endpoint.signer == kind) {
            "端点 ${endpoint.id} 声明用 ${endpoint.signer.id}，不该走 ${kind.id}"
        }
        // 当前表里所有 none 签名端点的 queryProfile 都是 none（见 endpoints.json），
        // 设备常量本就进不来——直接用 resolvedQuery，不再借"LEGACY 身份当默认值"的那条路径。
        // 若未来出现"none 签名 + device 档案"的端点，这里要显式注入身份，不能回到默认值。
        val query = endpoint.resolvedQuery(values).joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value)}"
        }
        val url = endpoint.url(values) + if (query.isEmpty()) "" else "?$query"
        return SignedRequest(
            method = endpoint.method,
            url = url,
            headers = linkedMapOf(
                "User-Agent" to profile.userAgent,
                "Accept-Language" to RequestDefaults.ACCEPT_LANGUAGE,
            ),
            body = null,
        )
    }
}

/**
 * HTTP 公共头默认值。签名请求的头集合（含 UA）由各 Signer 组装，不走这里；
 * 这里服务"连档案都还没有"的无签名通道（图片、兜底地址），默认就是平板档案。
 */
object RequestDefaults {
    val USER_AGENT: String = DeviceProfile.DEFAULT.userAgent
    const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9"
}

/**
 * 签名实现的注册表：按端点声明的 [SignerKind] 派发。
 * data 层的 ContentPort 实现从这里取，不再自己判断"这个端点该用哪套"。
 *
 * 签名器集合不设默认值：默认表会悄悄装出一台"内置拉黑身份"的签名器，
 * 现象是全应用回 200 空体、与"这部剧没剧集"无法区分——装配必须显式给。
 */
class SignerRegistry(
    signers: List<RequestSigner>,
) {

    private val byKind: Map<SignerKind, RequestSigner> = signers.associateBy { it.kind }

    fun forEndpoint(id: String): RequestSigner = forKind(Endpoints[id].signer)

    fun forKind(kind: SignerKind): RequestSigner =
        byKind[kind] ?: throw IllegalStateException("没有注册 ${kind.id} 的签名实现")

    fun sign(endpointId: String, values: Map<String, String>): SignedRequest =
        forEndpoint(endpointId).sign(Endpoints[endpointId], values)

    /** 自带 body 的端点（V5 取流）：body 由 data 层拼，签名与压缩都在这条路上完成。 */
    fun sign(endpointId: String, values: Map<String, String>, body: ByteArray?): SignedRequest =
        forEndpoint(endpointId).signWithBody(Endpoints[endpointId], values, body)

    /** 指定端点对象的签名：备用 host 是 `Endpoint` 的副本，按 id 取不到。 */
    fun sign(endpoint: Endpoint, values: Map<String, String>, body: ByteArray?): SignedRequest =
        forKind(endpoint.signer).signWithBody(endpoint, values, body)
}
