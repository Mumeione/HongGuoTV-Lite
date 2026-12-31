package com.hongguotv.lite.data.probe

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.port.DecoderCapabilities
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.FullSuiteSigner
import com.hongguotv.core.protocol.HttpMethod
import com.hongguotv.core.protocol.QueryProfile
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.core.protocol.SignerKind
import com.hongguotv.lite.data.content.ContentRepository
import com.hongguotv.lite.data.content.DeviceSession
import com.hongguotv.lite.data.content.DeviceSnapshot
import com.hongguotv.lite.data.http.OkHttpTransport
import com.hongguotv.lite.data.library.ValidatingMemoryStore
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * App 内搜索/联想真网探针（2026-12-31，一次性调查；默认跳过）。
 *
 * ```sh
 * HGTV_PROBE=1 ./gradlew :data:testDebugUnitTest --tests '*AppSearchProbe*' --info --console=plain
 * ```
 *
 * 目的：在动生产代码之前先验证四件事：
 * 1. 用现有 GP 档案（7.4.3.32）+ 注册下发的 Cookie 直接签 `/reading/bookapi/search/tab/v` 能不能通；
 *    不通时只对搜索这一条请求换 openhongguo（7.3.9.32）/ hongguoTV（7.2.2.32）的版本字段再试；
 * 2. 短剧 tab（11）与 hongguoTV 用的漫剧 tab（19）各返回什么结构、`content_type` 等分类字段长什么样；
 * 3. 综合 tab 的 `selected_items` 筛选（真人剧 / 漫剧）有没有效；
 * 4. 翻页凭据（next_offset/search_id/passback）怎么给，以及 App 联想 `/reading/bookapi/search/suggest/v1/` 的响应。
 *
 * 原始响应体写到 `D:/tmp/app-search-probe/`，只在手动探针里落临时文件。
 */
class AppSearchProbe {

    private val apiOrigin = "https://api5-normal-sinfonlinea.fqnovel.com"
    private val outDir = File("D:/tmp/app-search-probe")

    private data class TryResult(val version: String, val status: Int, val body: String)

    @Test
    fun probe() {
        assumeTrue("设置 HGTV_PROBE=1 才跑真网探针", System.getenv("HGTV_PROBE") == "1")
        outDir.mkdirs()
        runBlocking {
            val transport = OkHttpTransport()
            val devices = DeviceSession(ValidatingMemoryStore(), transport)
            val snapshot = devices.ensure()
            println("[DEV] id=${mask(snapshot.identity.deviceId)} iid=${mask(snapshot.identity.installId)} " +
                "profile=${snapshot.profile.model}/${snapshot.profile.appVersion}(${snapshot.profile.versionCode}) " +
                "channel=${snapshot.profile.channel} pkg=${snapshot.profile.packageName}")
            println("[DEV] cookies=${snapshot.cookies.keys.sorted()} cdid=${if (snapshot.cdid.isBlank()) "empty" else "present"} " +
                "klink=${if (snapshot.klinkEgdi.isBlank()) "empty" else "present"}")

            val client = OkHttpTransport.defaultClient()
            val attempts = mutableListOf("7.4.3.32(自建档案)", "7.3.9.32(openhongguo通用)", "7.2.2.32(hongguoTV搜索)")

            fun snapshotFor(version: String): DeviceSnapshot = when (version) {
                "7.3.9.32" -> snapshot.copy(profile = snapshot.profile.copy(appVersion = "7.3.9.32", versionCode = 73932))
                "7.2.2.32" -> snapshot.copy(profile = snapshot.profile.copy(appVersion = "7.2.2.32", versionCode = 72232))
                else -> snapshot
            }

            fun send(path: String, query: List<Pair<String, String>>, version: String): TryResult {
                val snap = snapshotFor(version)
                val endpoint = Endpoint(
                    id = "appSearchProbe",
                    base = apiOrigin + path,
                    method = HttpMethod.GET,
                    signer = SignerKind.FULL,
                    queryProfile = QueryProfile.DEVICE,
                    query = query,
                    bodyTemplate = null,
                )
                val signer = FullSuiteSigner(snap.identity, snap.profile, snap.cookies, snap.cdid, snap.klinkEgdi)
                val signed: SignedRequest = signer.sign(endpoint, emptyMap())
                val headers = LinkedHashMap(signed.headers)
                // openhongguo 的 anonymousHeaders：搜索/联想固定带这三项（lc 签名器已有）
                headers["x-ss-dp"] = "8662"
                headers["lc"] = "101"
                headers["x-reading-request"] = "${System.currentTimeMillis()}-${(1..Int.MAX_VALUE).random()}"
                val builder = Request.Builder().url(signed.url)
                headers.forEach { (k, v) -> builder.header(k, v) }
                client.newCall(builder.get().build()).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    return TryResult(version, response.code, body)
                }
            }

            fun searchQuery(
                keyword: String,
                tab: String,
                offset: Int = 0,
                count: Int = 20,
                selected: String = "",
                searchId: String = "",
                passback: String = "",
            ): List<Pair<String, String>> = buildList {
                add("query" to keyword)
                add("tab_type" to tab)
                add("count" to count.toString())
                add("offset" to offset.toString())
                add("use_correct" to "true")
                add("bookshelf_search_plan" to "4")
                add("search_source" to "1")
                add("tab_name" to "feed")
                add("bookstore_tab" to "16")
                add("user_is_login" to "0")
                if (selected.isNotBlank()) add("selected_items" to selected)
                if (searchId.isNotBlank()) add("search_id" to searchId)
                if (passback.isNotBlank()) add("passback" to passback)
            }

            fun suggestQuery(keyword: String): List<Pair<String, String>> = listOf(
                "q" to keyword,
                "count" to "10",
                "search_source" to "1",
                "user_is_login" to "0",
            )

            fun call(tag: String, path: String, query: List<Pair<String, String>>, version: String, save: Boolean = true): TryResult {
                val r = send(path, query, version)
                println("[CALL] $tag v=$version -> HTTP ${r.status} bytes=${r.body.length}")
                if (r.status != 200 || r.body.isBlank()) {
                    println("       body: ${r.body.take(240).replace('\n', ' ')}")
                }
                if (save && r.body.isNotBlank()) {
                    File(outDir, "$tag.json").writeText(r.body, Charsets.UTF_8)
                }
                return r
            }

            // ---------- 1) 版本口径探测：短剧 tab(11) 搜「万妖图录传」 ----------
            var working = ""
            var first: TryResult? = null
            for (v in listOf("7.4.3.32", "7.3.9.32", "7.2.2.32")) {
                val r = call("probe_version_$v", "/reading/bookapi/search/tab/v", searchQuery("万妖图录传", "11"), v)
                if (r.status == 200 && r.body.isNotBlank()) {
                    val obj = runCatching { JSONObject(r.body) }.getOrNull()
                    val code = obj?.optString("code").orEmpty()
                    if (obj != null && (code.isEmpty() || code == "0") && (obj.optJSONArray("search_tabs")?.length() ?: 0) > 0) {
                        working = v
                        first = r
                        println("[VERSION] working=$v code='$code' tabs=${obj.optJSONArray("search_tabs")?.length()}")
                        break
                    }
                    println("[VERSION] v=$v 200 但无可用 search_tabs（code=$code）")
                }
            }
            if (working.isEmpty()) {
                println("[VERSION] 三个版本口径全部失败，探针结束")
                return@runBlocking
            }

            // ---------- 2) 分类/结构：短剧 tab(11) 各筛选 + 漫剧 tab(19) ----------
            fun summarize(tag: String, r: TryResult, targetTab: String?) {
                if (r.status != 200 || r.body.isBlank()) return
                val root = runCatching { JSONObject(r.body) }.getOrNull() ?: return
                val tabs = root.optJSONArray("search_tabs") ?: return
                println("  --- $tag tabs=${tabs.length()} ---")
                for (i in 0 until tabs.length()) {
                    val tab = tabs.optJSONObject(i) ?: continue
                    val type = tab.optString("tab_type").ifEmpty { tab.optString("type") }
                    val rows = tab.optJSONArray("data")?.length() ?: 0
                    println("  tab type=$type title='${tab.optString("title")}' rows=$rows has_more=${tab.opt("has_more")} " +
                        "next_offset=${tab.opt("next_offset")} search_id=${if (tab.has("search_id")) "Y" else "-"} " +
                        "passback=${if (tab.has("passback")) "Y" else "-"} keys=${tab.keys().asSequence().toList()}")
                    if (targetTab != null && type == targetTab) {
                        val rowsArr = tab.optJSONArray("data") ?: continue
                        val contentTypes = LinkedHashMap<String, Int>()
                        val genres = LinkedHashMap<String, Int>()
                        var shown = 0
                        for (j in 0 until rowsArr.length()) {
                            val row = rowsArr.optJSONObject(j) ?: continue
                            val videos = collectVideos(row)
                            if (j == 0) {
                                println("    row[0] keys=${row.keys().asSequence().toList()}")
                                videos.firstOrNull()?.let { v ->
                                    println("    video[0] keys=${v.keys().asSequence().toList().sorted()}")
                                }
                            }
                            for (v in videos) {
                                val ct = v.optString("content_type")
                                val genre = v.optString("genre")
                                if (ct.isNotEmpty()) contentTypes[ct] = (contentTypes[ct] ?: 0) + 1
                                if (genre.isNotEmpty()) genres[genre] = (genres[genre] ?: 0) + 1
                                if (shown < 5) {
                                    val picked = listOf(
                                        "series_id", "series_title", "title", "content_type", "genre", "sub_title",
                                        "tag_info", "episode_cnt", "is_multi_season", "season_index",
                                        "related_album_id", "video_type", "play_type", "score", "rec_text",
                                    ).mapNotNull { k -> v.opt(k)?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() }?.let { "$k=$it" } }
                                    println("    item[$shown] ${picked.joinToString(" | ").take(420)}")
                                    shown++
                                }
                            }
                        }
                        println("    content_type=${contentTypes.entries.joinToString { "${it.key}:${it.value}" }} " +
                            "genre=${genres.entries.joinToString { "${it.key}:${it.value}" }}")
                    }
                }
            }

            val cases = listOf(
                Triple("tab11_all", "11", ""),
                Triple("tab11_short", "11", "content_type_short_play"),
                Triple("tab11_comic", "11", "content_type_dynamic_comic"),
                Triple("tab11_ai_comic", "11", "content_type_ai_dynamic_comic"),
                Triple("tab19_all", "19", ""),
            )
            val keyword = "万妖图录传"
            for ((name, tab, selected) in cases) {
                Thread.sleep(500)
                val r = call("search_${name}", "/reading/bookapi/search/tab/v", searchQuery(keyword, tab, selected = selected), working)
                summarize(name, r, tab)
            }
            // 第二个关键词（真人剧向）
            for ((name, tab, selected) in listOf(
                Triple("weijia_tab11_all", "11", ""),
                Triple("weijia_tab11_short", "11", "content_type_short_play"),
                Triple("weijia_tab11_comic", "11", "content_type_dynamic_comic"),
            )) {
                Thread.sleep(500)
                val r = call("search_$name", "/reading/bookapi/search/tab/v", searchQuery("魏家逆子成首辅", tab, selected = selected), working)
                summarize(name, r, tab)
            }

            // ---------- 3) 翻页：从 tab11_all 的 next_offset 继续 ----------
            val firstObj = runCatching { JSONObject(first!!.body) }.getOrNull()
            val firstTab = firstObj?.optJSONArray("search_tabs")?.objects()?.firstOrNull { it.optString("tab_type") == "11" }
            val nextOffset = firstTab?.opt("next_offset")?.toString()?.toIntOrNull() ?: 0
            val searchId = firstTab?.optString("search_id").orEmpty()
            val passback = firstTab?.optString("passback").orEmpty()
            println("[PAGE] first has_more=${firstTab?.opt("has_more")} next_offset=$nextOffset search_id=${searchId.take(12)} passback=${passback.take(12)}")
            if (nextOffset > 0) {
                Thread.sleep(500)
                val p2 = call(
                    "search_page2_offset_only", "/reading/bookapi/search/tab/v",
                    searchQuery(keyword, "11", offset = nextOffset), working,
                )
                summarize("page2_offset_only", p2, "11")
                if (searchId.isNotBlank() || passback.isNotBlank()) {
                    Thread.sleep(500)
                    val p3 = call(
                        "search_page2_with_session", "/reading/bookapi/search/tab/v",
                        searchQuery(keyword, "11", offset = nextOffset, searchId = searchId, passback = passback), working,
                    )
                    summarize("page2_with_session", p3, "11")
                }
            }

            // ---------- 4) App 联想 ----------
            Thread.sleep(500)
            val sg = call("suggest_wan", "/reading/bookapi/search/suggest/v1/", suggestQuery("万妖"), working)
            if (sg.status == 200 && sg.body.isNotBlank()) {
                val o = runCatching { JSONObject(sg.body) }.getOrNull()
                println("[SUGGEST] code=${o?.opt("code")} keys=${o?.keys()?.asSequence()?.toList()} " +
                    "data keys=${o?.optJSONObject("data")?.keys()?.asSequence()?.toList()} raw=${sg.body.take(400)}")
            }
        }
    }

    /**
     * 生产链路验证（2026-12-31，App 搜索接入后）：走真实 ContentRepository，
     * 依次验证 全部搜索 → 第 2 页翻页 → 真人剧筛选 → App 联想。
     */
    @Test
    fun repositoryFlow() {
        assumeTrue("设置 HGTV_PROBE=1 才跑真网探针", System.getenv("HGTV_PROBE") == "1")
        runBlocking {
            val transport = OkHttpTransport()
            val devices = DeviceSession(ValidatingMemoryStore(), transport)
            val content = ContentRepository(
                http = transport,
                devices = devices,
                decoders = DecoderCapabilities { true },
            )
            val all = content.search("万妖图录传", ContentFilter.ALL, page = 1)
            println("[FLOW.ALL#1] items=${all.items.size} hasMore=${all.hasMore}")
            all.items.forEach { println("   ${it.id} | ${it.title} | eps=${it.episodeCount} | season=${it.season} | tags=${it.tags}") }
            if (all.hasMore) {
                val p2 = runCatching { content.search("万妖图录传", ContentFilter.ALL, page = 2) }
                p2.onSuccess { r ->
                    println("[FLOW.ALL#2] items=${r.items.size} hasMore=${r.hasMore}")
                    r.items.take(4).forEach { println("   p2 ${it.id} | ${it.title} | eps=${it.episodeCount}") }
                }.onFailure { println("[FLOW.ALL#2] FAIL ${it::class.java.simpleName}: ${it.message}") }
            }
            val short = runCatching { content.search("魏家逆子成首辅", ContentFilter.SHORT, page = 1) }
            short.onSuccess { r ->
                println("[FLOW.SHORT] items=${r.items.size} hasMore=${r.hasMore}")
                r.items.forEach { println("   ${it.id} | ${it.title} | eps=${it.episodeCount}") }
            }.onFailure { println("[FLOW.SHORT] FAIL ${it::class.java.simpleName}: ${it.message}") }
            val words = runCatching { content.suggest("万妖") }
            words.onSuccess { list -> println("[FLOW.SUGGEST] count=${list.size} words=${list.map { it.keyword }}") }
                .onFailure { println("[FLOW.SUGGEST] FAIL ${it::class.java.simpleName}: ${it.message}") }
        }
    }

    private fun collectVideos(row: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        fun addRaw(raw: Any?) {
            when (raw) {
                is JSONArray -> for (k in 0 until raw.length()) raw.optJSONObject(k)?.let { out += unwrap(it) }
                is JSONObject -> out += unwrap(raw)
            }
        }
        addRaw(row.opt("video_data"))
        for (key in listOf("video_detail_list", "video_detail", "video_list", "series_list", "video_info")) {
            val raw = row.opt(key)
            if (raw is JSONArray) addRaw(raw)
            else if (raw is JSONObject) {
                addRaw(raw.opt("video_detail_list"))
                addRaw(raw.opt("video_list"))
                addRaw(raw.opt("video_data"))
            }
        }
        return out
    }

    private fun unwrap(v: JSONObject): JSONObject {
        // 搜索卡片常见两层：外层 series_id / title，内层 video_detail 才是完整字段
        val detail = v.optJSONObject("video_detail")
        if (detail != null) {
            val merged = JSONObject(detail.toString())
            for (k in v.keys()) if (!merged.has(k)) merged.put(k, v.opt(k))
            return merged
        }
        return v
    }

    private fun JSONArray.objects(): List<JSONObject> =
        (0 until length()).mapNotNull { optJSONObject(it) }

    private fun mask(value: String): String = if (value.length <= 6) "***" else value.take(3) + "***" + value.takeLast(2)
}
