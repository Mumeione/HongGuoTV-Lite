package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 配套请求（设备画像）：发出去就丢，不解析、不落盘、不进 UI。
 *
 * 为什么要它：官方设备注册后会持续产生 settings / abtest / 搜索默认词 / 历史这类流量，
 * 我们过去"注册完直接取流"，在风控眼里就是爬虫。这里只补形状，不改任何业务结果。
 *
 * **画像口径（2026-10-30 所有者定）**：只搜剧 + 看剧，不登录、不收藏、无 feed 互动——
 * 配套池收窄为 6 端点，bookmall 与 content_extra_infos（"不喜欢"卡片）被明确剔除。
 *
 * **播放页零配套**（2026-10-31 请求级证据）：官方专属播放页窗口内零 cue 零 plan；
 * plan/v:version(`from=single_col_same_ip_series`) 是 feed/书城"同 IP 系列卡"的行为，
 * 我们没有 feed，跟着发等于伪造界面上不存在的动作；cue 只在搜索页打开时出现。
 * 所以起播/换集/换清晰度都不该产生任何画像请求。
 *
 * 硬约束：
 * - **发了就丢**：读完响应体即弃，失败静默（只在 [DiagnosticsPort] 留一条事件）；
 * - **按会话组织**（节奏来自 2026-10-30 平板真实首用观测：官方冷启一批请求在 4 秒内
 *   爆发，我们不刻意压时序）：冷启批 12 条 / 热启批 8 条（差在四个 client_report 打点），
 *   搜索批 plan + cue 各一，退后台一条 ug_session_duration(force) 后收口；批内**按官方
 *   顺序串行发送**，批间也串行（后发的批排队，不插队）；
 * - **后台不跑**：没有定时器；批只由宿主的前后台切换与真实用户动作触发，
 *   批发送途中退到后台就停发剩余项；
 * - **形状如实**：参数照抓包逐字填（见 endpoints.json 的 companion* 条目），
 *   client_report 的 value 内层 JSON 与 GP 样本（record 663/665/689/700/855）同构。
 */
internal class CompanionTraffic(
    private val http: HttpTransport,
    /** 端点 + 参数 + body → 已签名请求。身份会被换新，所以传函数。 */
    private val sign: (Endpoint, Map<String, String>, ByteArray?) -> SignedRequest,
    /** 宿主作用域：请求跟着进程走，不另起线程池。 */
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    /** 前台判定：搜索批后台不新开（会话批由宿主生命周期驱动，不受此限）。 */
    private val isForeground: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    /** 当前设备档案：client_report 信封（channel/机型/版本/cdid）从这来。 */
    private val snapshot: () -> DeviceSnapshot? = { null },
) {

    private data class Planned(
        val endpointId: String,
        val values: Map<String, String> = emptyMap(),
        val body: ByteArray? = null,
        /** 副本端点（如去掉可选参数行的 planSearch）：给了就优先用它，否则按 id 回表。 */
        val endpoint: Endpoint? = null,
    )

    private val lock = Any()

    /** 启动时刻：`app_launch_time` / `settings_time` 都从这里来。 */
    private val launchedAt = clock()

    /** 官方 session_id = "<uuid>#<n>"：uuid 进程内不变，冷启会话的 uuid 单独一支。 */
    private val ugUuid = UUID.randomUUID().toString()
    private val coldUuid = UUID.randomUUID().toString()

    private var sessionActive = false
    private var sessionStartedAt = 0L

    /** 首个会话 = 冷启动（cold_attribution 与 is_first_launch=1 只发这一次）。 */
    private var coldDone = false

    /** 搜索批的会话闸：每个前台会话最多一批（plan + cue）。 */
    private var searchOpenedThisSession = false

    /** 前台会话开始（冷启/热启都走这里；会话进行中重复调用是 no-op）。 */
    fun onStartup() {
        val (cold, planned) = synchronized(lock) {
            if (sessionActive) return
            sessionActive = true
            sessionStartedAt = clock()
            searchOpenedThisSession = false
            val cold = !coldDone
            coldDone = true
            cold to buildSessionBatch(cold)
        }
        fire(
            kind = if (cold) "session-cold" else "session-warm",
            items = planned,
            mayProceed = ::sessionStillActive,
        )
    }

    /** 退后台：一条 ug_session_duration(force) 收口，之后到下次 [onStartup] 前不再发。 */
    fun onBackground() {
        val planned = synchronized(lock) {
            if (!sessionActive) return
            sessionActive = false
            listOfNotNull(report(KEY_SESSION_DURATION, ugSessionValue(type = "force", durationMs = clock() - sessionStartedAt)))
        }
        // force 是收口报告，不受前台检查拦停（它记录的就是刚结束的前台时长）
        fire(kind = "background", items = planned, mayProceed = { true })
    }

    /**
     * 打开搜索页：plan + cue 两连发。"猜你想搜"与四个榜——短剧/漫剧热搜榜、热点话题榜、
     * 预约榜——的数据都内嵌在 plan 的 54KB 响应里，没有独立的榜单请求。
     *
     * 主序按官方样本：7 组里 plan 先 cue 后 6 组（record 1211→1212 相隔 109ms、2482→2520、
     * 5691→5701、6164→6171、6613→6617、1672→1678），唯一反序那次是播放返回搜索页重开。
     * 每个前台会话最多一次。
     * [history] 是本进程的真实搜索词（不含未发生的本次）；官方无历史时整个
     * search_histories 参数省略（record 1211），有历史才带（record 6164）。
     */
    fun onSearchOpened(history: List<String>) {
        val planned = synchronized(lock) {
            if (searchOpenedThisSession) return
            searchOpenedThisSession = true
            listOfNotNull(planSearch(history), cue())
        }
        fire(kind = "search", items = planned, mayProceed = { isForeground() })
    }

    /** 搜索中间页 plan：无历史时去掉 search_histories 行（官方两个形状都有样本）。 */
    private fun planSearch(history: List<String>): Planned {
        val base = Endpoints["companionPlanSearch"]
        val endpoint = if (history.isEmpty()) {
            base.copy(query = base.query.filterNot { it.first == "search_histories" })
        } else {
            base
        }
        return Planned(
            endpoint.id,
            mapOf(
                "appLaunchTime" to launchedAt.toString(),
                "searchHistories" to JSONArray(history).toString(),
            ),
            endpoint = endpoint,
        )
    }

    // ---------- 会话批 ----------

    /**
     * 冷启批 12 条：settings → abtest → cold_attribution 一对 → ug_session_duration(start)
     * → enter_category → history 六连；热启批 8 条：settings → abtest → history 六连。
     *
     * 热启不带 client_report：官方六次热启爆发（10:37:28、10:41:31、10:50:31、16:14:12、
     * 16:16:09、16:20:34）零打点，ug_start 与 enter_category 只在冷启窗出现过。
     * 冷启顺序照 record 663 → 689 → 700 → 855。
     */
    private fun buildSessionBatch(cold: Boolean): List<Planned> {
        val now = clock()
        val items = mutableListOf(
            Planned(
                "companionSettings",
                mapOf("settingsTime" to (launchedAt / 1000).toString()),
                // 形状见 endpoints.json 的 companionSettings（body 特殊，不在代码里复述）
                byteArrayOf(0),
            ),
            Planned("companionAbtest"),
        )
        // 报告体要用设备档案（channel/机型/版本/cdid）：批前已经 ensure 过一次，
        // 拿不到只可能是签名器还没装好——这四条整条跳过，settings/abtest/history 照发
        if (cold) {
            report(KEY_ATTRIBUTION_REQUEST, coldAttributionRequestValue(now))?.let { items += it }
            report(KEY_ATTRIBUTION_RESPONSE, coldAttributionResponseValue(now))?.let { items += it }
            report(KEY_SESSION_DURATION, ugSessionValue(type = "start", durationMs = 0))?.let { items += it }
            report(KEY_ENTER_CATEGORY, enterCategoryValue(now))?.let { items += it }
        }
        // 官方是随 feed 模块载入的一撮六种 book_type（record 1246/1452/1454/1457/1459/1466，
        // 冷启后 ~11s）；我们无定时器，只能放批尾——顺序对、间隔是已知妥协
        HISTORY_BOOK_TYPES.forEach { type ->
            items += Planned("companionHistory", mapOf("bookType" to type))
        }
        return items
    }

    // ---------- client_report 信封与内层 value ----------

    private fun report(key: String, value: JSONObject): Planned? {
        val body = reportBody(key, value.toString()) ?: return null
        return Planned("companionReport", body = body)
    }

    /**
     * 信封（GP 样本逐字形状，键按官方字母序）：value 是**内层 JSON 的字符串**——
     * 官方二次序列化，我们同样先拼内层再塞进信封。
     */
    private fun reportBody(key: String, valueText: String): ByteArray? {
        val snap = snapshot() ?: return null
        return JSONObject().apply {
            put("channel", snap.profile.channel)
            put("device_type", snap.profile.model)
            put("key", key)
            put("os_version", snap.profile.osVersion)
            put("platform", "android")
            // 官方样本：start 打点带 #0，其余 #1
            put("session_id", "$ugUuid#${if (key == KEY_SESSION_DURATION) 0 else 1}")
            put("time_check", snap.cdid)
            put("timestamp", clock())
            put("value", valueText)
            put("version_code", snap.profile.versionCode.toString())
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun ugSessionValue(type: String, durationMs: Long): JSONObject = JSONObject().apply {
        put("type", type)
        put("duration", durationMs)
        put("ug_session_uuid", ugUuid)
        put("gid", "")
        put("gid_time", 0)
    }

    private fun coldAttributionRequestValue(now: Long): JSONObject = JSONObject().apply {
        put("device_did", "")
        put("device_imei", "")
        put("gd_label", "enter_launch")
        put("local_time_ms", now)
        put("network_type", "online_other")
        put("_event_v3", 1)
        put("event_v3_reserved_field_time_stamp", now)
        put("ab_sdk_version", AB_SDK_VERSION)
        put("cold_start_session_id", coldUuid)
        put("ug_session_uuid", ugUuid)
    }

    /**
     * cold_attribution_response 的 value：一张 Java toString 泄漏大 blob（record 689 逐字），
     * 动态的只有首装时间、本地时间戳与会话 uuid——其余照样本固定。
     */
    private fun coldAttributionResponseValue(now: Long): JSONObject {
        val snap = snapshot()
        val firstInstall = ((snap?.registeredAt ?: 0L) / 1000).toString()
        val text = ATTRIBUTION_RESPONSE_TEMPLATE
            .replace("@firstInstallTime@", firstInstall)
            .replace("@localTimeMs@", now.toString())
            .replace("@eventTs@", now.toString())
            .replace("@coldUuid@", coldUuid)
            .replace("@ugUuid@", ugUuid)
            .replace("@abSdkVersion@", AB_SDK_VERSION)
        return JSONObject(text)
    }

    private fun enterCategoryValue(now: Long): JSONObject = JSONObject().apply {
        put("category_tab_type", 16)
        put("previous_bottom_tab_type", -1)
        put("category_name", "推荐")
        put("is_hot_launch", 0)
        put("tab_name", "feed")
        put("previous_category_tab_type", -1)
        put("category_type", 16)
        put("enter_type", "default")
        put("rank", "4")
        // 只在冷启批发（热启窗口官方没有这个打点），所以恒为 1
        put("is_first_launch", 1)
        put("local_time_ms", now)
        put("network_type", "online_other")
        put("_event_v3", 1)
        put("event_v3_reserved_field_time_stamp", now)
        put("ab_sdk_version", AB_SDK_VERSION)
        put("cold_start_session_id", coldUuid)
        put("ug_session_uuid", ugUuid)
    }

    // ---------- 发送 ----------

    /**
     * 搜索默认词请求：`last_book_id=0` 是官方新会话的合法形状（表示这次启动还没消费过内容）；
     * 接本地"最近播放"留待以后，本轮固定 0。
     */
    private fun cue() = Planned(
        "companionCue",
        mapOf("appLaunchTime" to launchedAt.toString(), "lastBookId" to "0"),
    )

    /**
     * 批内**串行**发送（一个协程按顺序走完）：官方一批请求几乎同时出现但先后有序，
     * 并发 launch 会打乱顺序——时间与顺序是这次改造的硬要求。
     *
     * 批间也串行：后发的批排在前一批的 Job 之后，不插队——冷启批在途时退后台，
     * force 报告必须排在批尾收口，而不是与批内剩余项交错。
     *
     * [mayProceed] 在每条发送前复查：会话批要求会话还开着（退后台即停）、
     * 搜索批要求还在前台；不满足就丢弃剩余项并留一条诊断。
     */
    private fun fire(kind: String, items: List<Planned>, mayProceed: () -> Boolean) {
        if (items.isEmpty()) return
        diagnostics.event("portrait.batch", mapOf("kind" to kind, "count" to items.size))
        synchronized(lock) {
            val previous = pending
            // LAZY 启动：先把队尾换成自己再开跑——同步调度器（Unconfined）会把协程体
            // 内联执行完，默认 launch 的赋值发生在体跑完之后，嵌套批次就读不到队尾了
            val job = scope.launch(start = CoroutineStart.LAZY) {
                previous?.join()
                items.forEach { item ->
                    if (!mayProceed()) {
                        diagnostics.event("portrait.aborted", mapOf("kind" to kind))
                        return@launch
                    }
                    // 失败静默：配套请求不该影响播放，也不该把异常抛进宿主作用域
                    val sent = try {
                        val request = sign(item.endpoint ?: Endpoints[item.endpointId], item.values, item.body)
                        http.text(request)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    diagnostics.event(
                        if (sent) "portrait.sent" else "portrait.failed",
                        mapOf("endpoint" to item.endpointId),
                    )
                }
            }
            pending = job
            job.start()
        }
    }

    /** 会话批的前置条件：会话还开着（退后台即置否，剩余项停发）。 */
    private fun sessionStillActive(): Boolean = synchronized(lock) { sessionActive }

    /** 当前发送队列的队尾：所有批次经它串成一条链。 */
    private var pending: Job? = null

    private companion object {
        /** client_report 的四个 key（GP 样本实录）。 */
        const val KEY_SESSION_DURATION = "ug_session_duration"
        const val KEY_ATTRIBUTION_REQUEST = "cold_attribution_request"
        const val KEY_ATTRIBUTION_RESPONSE = "cold_attribution_response"
        const val KEY_ENTER_CATEGORY = "enter_category"

        /** ab_sdk_version：服务端下发的 AB 票，官方每请求实时变；我们按样本固定值填形状。 */
        const val AB_SDK_VERSION = "18271539,18684335,18350769"

        /**
         * history 六连的 book_type 固定序：官方每次 burst 都发五六种类型（近似并发加载，
         * 顺序不固定），我们按这个序发全，不复制五个端点副本。
         */
        val HISTORY_BOOK_TYPES = listOf("5", "0", "1", "2", "3", "4")

        /**
         * cold_attribution_response 的内层 value（GP 样本 record 689 逐字结构）。
         * 动态位：@firstInstallTime@（注册时刻，秒）、@localTimeMs@ / @eventTs@（本地毫秒）、
         * @coldUuid@ / @ugUuid@（本进程会话 uuid）。其余字段是官方 toString 泄漏的固定形状。
         */
        val ATTRIBUTION_RESPONSE_TEMPLATE = """
            {"device_did":"","need_show_age":false,"data":"ColdStartAttributionModel{type=4, info=null, operation='5', url='null', text='null', location='2', needGenderSelect=false, nextPopup=false, popRed=0, returnText='', returnUrlAfterLogin='', subOperation='', firstInstallTime='@firstInstallTime@', bookId='null', prefConfig = '{\"GenderStyle\":\"0\",\"NeedShowAge\":false,\"NeedShowGender\":false,\"NeedShowGenderDayLimit\":0,\"ShowGenderLaunchTimesLimit\":0,\"ShowTiming\":\"0\"}'}","multi_materials_cold_start_ab":"v0","type":4,"timeout":10000,"is_first_launch":1,"bookid":"null","landing_event":"[\"enter_category\",\"enter_undertake_landing_page\",\"video_play_new\",\"read_profile_enter\",\"show_listen_window\",\"community_page_init\",\"cold_attribution_request\",\"cold_attribution_response\"]","device_imei":"","cost_time":1221,"gd_label":"enter_launch","pop_red":0,"is_danben":"false","ug_lhnew_coldstart":"","sub_operation":"","gd_lable":"enter_launch","error_msg":"SUCCESS","need_show_gender":false,"follow_under_take_version_extra":"{\"redpack_presend_remind\":{\"style\":\"top_snackbar\",\"position\":[\"video_detail\",\"video_feed\",\"store\"]},\"take_cash_guide\":{\"total_time\":2,\"style\":\"top_snackbar\",\"position\":[\"video_detail\",\"video_feed\"],\"button_action\":\"jump_to_take_cash_page\",\"style_version\":\"v3\"}}","is_video_mute":"0","genre_type":"null","booktype":"null","novel_cold_start_book_mall_pre_load":"1","hit_danlie_ab":"true","follow_under_take_version":"v2","location":"2","thread_time":673,"preference_transfer_to_cyber_studio":"true","operation":"5","schema_list":"[{\"launch_time\":1,\"scheme_list\":[\"sslocal://main?tabName=seriesmall&tab_type=16\"]}]","show_login_page_before_bookmall":false,"local_time_ms":@localTimeMs@,"network_type":"online_other","_event_v3":1,"event_v3_reserved_field_time_stamp":@eventTs@,"ab_sdk_version":"@abSdkVersion@","cold_start_session_id":"@coldUuid@","ug_session_uuid":"@ugUuid@"}
        """.trimIndent()
    }
}
