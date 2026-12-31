package com.hongguotv.core.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** URL 编码：空格 → %20、~ 保留。path 占位符与无签名 query 共用同一个口径。 */
fun urlEncode(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20").replace("%7E", "~")

/** 端点用哪套签名。各套的 query 组成与头集合完全不同，混用会被风控判为异常并返回 200 空体。 */
enum class SignerKind(val id: String) {
    /** 完整套件：x-gorgon + x-helios + x-medusa + x-ladon + x-argus，query 含 ts（V5 签名族）。 */
    FULL("full"),

    /** 播放 V5：29 项固定 query（无 ts）、gzip body、只发 V5 四头，不带 argus/ladon/gorgon。 */
    V5("v5"),

    /** 无签名：不带任何签名头（目前只有设备注册声明 none；注册请求由 DeviceRegister 自建）。 */
    NONE("none");

    companion object {
        fun of(id: String): SignerKind =
            entries.firstOrNull { it.id == id } ?: throw IllegalArgumentException("未知签名策略：$id")
    }
}

/** 端点自带 query 之外，是否还要并入一套公共设备常量。 */
enum class QueryProfile(val id: String) {
    /** 并入 [VendorConstants.device]（版本取自设备档案，身份由签名器注入）。内容端点用。 */
    DEVICE("device"),

    /** 不并入任何公共常量：端点自带全部参数（设备注册、无签名通道）。 */
    NONE("none");

    companion object {
        fun of(id: String): QueryProfile =
            entries.firstOrNull { it.id == id } ?: throw IllegalArgumentException("未知 query 配置：$id")
    }
}

enum class HttpMethod {
    GET, POST;

    companion object {
        fun of(value: String): HttpMethod = when (value.uppercase()) {
            "GET" -> GET
            "POST" -> POST
            else -> throw IllegalArgumentException("只支持 GET/POST：$value")
        }
    }
}

/**
 * 一个上游端点。字段名照着 endpoints.json，不谈业务语义——语义在 data 层的映射里。
 *
 * 占位符写作 `$name`（path、query、body 通用），由调用方按需传入；缺参数直接抛错，
 * 不静默拼空串。静默空串是这类代码最常见的事故形态：请求发出去了，上游返 200 空体，
 * 最后报"没有剧集"。path 里的占位符要求调用方传**已 URL 编码**的值——
 * [urlEncode] 是统一口径，不要自己另写一套编码。
 */
data class Endpoint(
    val id: String,
    /** host + path 原样拼好；path 含占位符时它仍是模板，取最终地址用 [url]。调用方不必再持有 hosts 表。 */
    val base: String,
    val method: HttpMethod,
    val signer: SignerKind,
    val queryProfile: QueryProfile,
    /** 顺序即协议：签名覆盖 query 的字节顺序。 */
    val query: List<Pair<String, String>>,
    val bodyTemplate: String?,
    /**
     * POST 的 body 由调用方直接给（表里没有模板）：设备注册是 `ttEncrypt(gzip(JSON))`，
     * 取流是单 vid 字面量 JSON（`MultiVideoRequest`）——两者都不可能写成静态模板。
     * 这类端点 `resolvedBody` 返回 null，body 走 `RequestSigner.signWithBody`。
     */
    val binary: Boolean = false,
    /** 备用 host 的完整地址（只换 host，path 不变）；null = 没有备源。 */
    val fallbackBase: String? = null,
    /** POST body 发送前 gzip；与 `x-ss-stub` 的关系见 PROTOCOL.md「端点表」。 */
    val gzipBody: Boolean = false,
    /**
     * 端点自带的额外请求头（端点表目前没有端点声明；设备注册的 `x-neptune` 在 `DeviceRegister` 内），
     * 合并规则见 PROTOCOL.md「端点表」。
     */
    val headers: Map<String, String> = emptyMap(),
) {
    /** 最终请求地址：base 的占位符填好（无占位符时等于 base）。query 不在这里拼。 */
    fun url(values: Map<String, String>): String = fill(base, values)

    /** 同一个端点换到备用 host 的副本；没有备源时返回 null。 */
    fun onFallbackHost(): Endpoint? = fallbackBase?.let { copy(base = it, fallbackBase = null) }

    fun resolvedQuery(values: Map<String, String>): List<Pair<String, String>> =
        query.map { (key, value) -> key to fill(value, values) }

    fun resolvedBody(values: Map<String, String>): ByteArray? =
        bodyTemplate?.let { fill(it, values).toByteArray() }

    private fun fill(template: String, values: Map<String, String>): String =
        PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[1]
            values[name] ?: throw IllegalArgumentException("端点 $id 缺少参数：$name")
        }

    private companion object {
        val PLACEHOLDER = Regex("\\$([A-Za-z_][A-Za-z0-9_]*)")
    }
}

/** 端点表：hosts + endpoints。构造失败即视为表坏了，不做兜底。 */
data class EndpointTable(
    val hosts: Map<String, String>,
    val endpoints: Map<String, Endpoint>,
)

object Endpoints {

    private const val RESOURCE = "/endpoints.json"

    /** 这些头由签名器/传输层决定，端点自己写会破坏请求（签名、压缩、Cookie、UA）。 */
    private val FORBIDDEN_HEADERS =
        setOf("content-type", "content-length", "content-encoding", "cookie", "user-agent", "host")

    private val table: EndpointTable by lazy { load(resourceText()) }

    val hosts: Map<String, String> get() = table.hosts

    val all: Map<String, Endpoint> get() = table.endpoints

    operator fun get(id: String): Endpoint =
        table.endpoints[id] ?: throw IllegalArgumentException("端点表里没有 $id（可用：${table.endpoints.keys}）")

    /** 纯解析入口，供测试直接喂 JSON。 */
    fun load(json: String): EndpointTable {
        val root = JSONObject(json)
        val hostsJson = root.optJSONObject("hosts") ?: throw IllegalArgumentException("端点表缺少 hosts")
        val hosts = LinkedHashMap<String, String>()
        hostsJson.keys().forEach { hosts[it] = hostsJson.getString(it) }

        val endpointsJson = root.optJSONObject("endpoints") ?: throw IllegalArgumentException("端点表缺少 endpoints")
        val endpoints = LinkedHashMap<String, Endpoint>()
        endpointsJson.keys().forEach { id -> endpoints[id] = parseEndpoint(id, endpointsJson.getJSONObject(id), hosts) }
        if (endpoints.isEmpty()) throw IllegalArgumentException("端点表为空")
        return EndpointTable(hosts, endpoints)
    }

    private fun parseEndpoint(id: String, o: JSONObject, hosts: Map<String, String>): Endpoint {
        val hostKey = o.getString("host")
        val host = hosts[hostKey] ?: throw IllegalArgumentException("端点 $id 引用了未知 host：$hostKey")

        val path = o.getString("path")
        require(path.startsWith("/")) { "端点 $id 的 path 必须以 / 开头：$path" }
        // path 支持 $name 占位符；缺参不在解析时报——等调用方填充时响亮失败，
        // 因为"表里写了占位符但没人填"与"调用方少传了参数"是两种错误，后一种才有修复价值。

        val method = HttpMethod.of(o.getString("method"))
        val binary = o.optBoolean("binary", false)
        val body = if (o.has("body")) o.getString("body") else null
        if (method == HttpMethod.POST) {
            require(body != null || binary) { "端点 $id 是 POST，必须有 body 模板（或声明 binary）" }
        }
        if (method == HttpMethod.GET) require(body == null) { "端点 $id 是 GET，不该有 body 模板" }
        require(!(binary && body != null)) { "端点 $id 的 binary 与 body 模板不能并存" }

        val gzipBody = o.optBoolean("gzip", false)
        require(!gzipBody || method == HttpMethod.POST) { "端点 $id 只有 POST 能压缩 body" }

        // 备用 host：只在连不通时换地址，path 与 query 一字不动（签名按换后的 URL 重算）
        val fallbackBase = o.optString("fallbackHost", "").takeIf { it.isNotBlank() }?.let { key ->
            val fallback = hosts[key] ?: throw IllegalArgumentException("端点 $id 引用了未知 fallbackHost：$key")
            fallback + path
        }

        val queryJson = o.optJSONArray("query") ?: JSONArray()
        val query = (0 until queryJson.length()).map { i ->
            val pair = queryJson.getJSONArray(i)
            require(pair.length() == 2) { "端点 $id 的 query 第 $i 项必须是两个元素的数组" }
            pair.getString(0) to pair.getString(1)
        }

        // 端点自带头：合并顺序与禁用名单见 PROTOCOL.md「端点表」
        val headers = o.optJSONObject("headers")?.let { json ->
            buildMap { json.keys().forEach { key -> put(key, json.optString(key)) } }
        }.orEmpty()
        val signerKind = SignerKind.of(o.getString("signer"))
        require(headers.isEmpty() || signerKind == SignerKind.FULL) {
            "端点 $id 的 headers 只对 full 签名生效（none 通道不会发它们）"
        }
        headers.keys.forEach { key ->
            require(key.lowercase() !in FORBIDDEN_HEADERS) { "端点 $id 不能自带 $key：它会破坏请求语义" }
        }

        return Endpoint(
            id = id,
            base = host + path,
            method = method,
            signer = signerKind,
            queryProfile = QueryProfile.of(o.getString("queryProfile")),
            query = query,
            bodyTemplate = body,
            binary = binary,
            fallbackBase = fallbackBase,
            gzipBody = gzipBody,
            headers = headers,
        )
    }

    private fun resourceText(): String =
        Endpoints::class.java.getResourceAsStream(RESOURCE)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalStateException("缺少资源 $RESOURCE；它必须随 core 一起打包")
}
