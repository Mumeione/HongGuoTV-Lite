package com.hongguotv.lite.data.content

import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.MultiVideoRequest
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
 * 配套池 13 端点（8 个会话/搜索/播放上报 + 5 个取流握手），bookmall 与
 * content_extra_infos（"不喜欢"卡片）被明确剔除。
 *
 * **播放页不发 cue/plan，只发观剧行为与取流握手**（2026-10-31 请求级证据）：plan/v:version
 * (`from=single_col_same_ip_series`) 是 feed/书城"同 IP 系列卡"的行为，我们没有 feed，
 * 跟着发等于伪造界面上不存在的动作；cue 只在搜索页打开时出现。播放期走独立的一组
 * "观剧行为"上报（进播放页 / 起播 / 播放中时长 / 起播标记对），并在真实 player/v1
 * 前后补官方握手组（video_model/detailPreload → player → videoPack/comment/preload）——
 * 一台设备拉了流却零观看上报/零握手，正是 2026-10-31 被上游静默收回取流的表现。
 *
 * 硬约束：
 * - **发了就丢**：读完响应体即弃，失败静默（只在 [DiagnosticsPort] 留一条事件）；
 * - **按会话组织**（节奏来自 2026-10-30 平板真实首用观测：官方冷启一批请求在 4 秒内
 *   爆发，我们不刻意压时序）：冷启批 12 条 / 热启批 8 条（差在四个 client_report 打点），
 *   搜索批 plan + cue 各一，退后台一条 ug_session_duration(force) 后收口；播放期一撮
 *   按真实播放事件触发；批内**按官方顺序串行发送**，批间也串行（后发的批排队，不插队）；
 * - **后台不跑**：没有常驻定时器；批只由宿主的前后台切换与真实用户动作触发，
 *   批发送途中退到后台就停发剩余项；播放滚动是绑定播放会话的一次性延时协程，
 *   停播（退后台/离开播放页）即取消，不在后台重排。
 * - **形状如实**：参数照抓包逐字填（见 endpoints.json 的 companion* 条目），
 *   client_report 的 value 内层 JSON 与会话批/播放期样本（record 663/665/689/700/855、
 *   879/940/939/1097/1192）同构。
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
    /** 延时接缝：播放滚动只在这里等，单测换成脚本，不真等三秒/十秒。 */
    private val pause: suspend (Long) -> Unit = { delay(it) },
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

    /** 播放会话：一次进播放页一个独立 uuid，换集沿用、停播后重播换新。 */
    private var playback: PlaybackSession? = null

    private data class PlaybackTarget(
        val seriesId: String,
        val vid: String,
        val vidIndex: Int,
        val seasonIndex: Int,
    )

    private class PlaybackSession(
        val uuid: String,
        /** 播放会话起点（进播放页那一刻）：滚动上报的 duration 从这里累计。 */
        val startedAt: Long,
        var target: PlaybackTarget,
    ) {
        var active = true

        /** 本会话已经报过起播的 vid：重试/换清晰度的第二次 ready 不重复报。 */
        var startedVid: String? = null

        /** 起播标记对的 +3s 延时；停播即取消。 */
        var marker: Job? = null

        /** 时长滚动；停播即取消（后台零请求）。 */
        var rolling: Job? = null

        /** 三个滚动点已经发完：换集不再重启节奏（30 秒之后的官方节奏没有样本）。 */
        var rolledThrough = false

        /** 本会话握手组已经围绕哪个 vid 发过：重试/换清晰度不重复前置握手。 */
        var handshakeVid: String? = null
    }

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

    // ---------- 播放期 ----------

    /**
     * 进播放页、且取流请求就要发出（每集一次）：发 `enter_undertake_landing_page`。
     *
     * 换集沿用同一个播放会话 uuid（官方 record 879/949/1344 与三段滚动是同一支）；
     * 停播后再进页、或换一部剧才换新。没有设备档案时 [report] 返回 null，整条静默跳过。
     */
    fun onPlaybackPageEntered(seriesId: String, vid: String, vidIndex: Int, seasonIndex: Int) {
        val session = synchronized(lock) {
            val current = playback
            val target = PlaybackTarget(seriesId, vid, vidIndex, seasonIndex)
            if (current != null && current.active && current.target.seriesId == seriesId) {
                // 同一部剧的换集：uuid 与累计起点都不变，只更新"现在看的是哪一集"
                current.target = target
                current
            } else {
                current?.marker?.cancel()
                current?.rolling?.cancel()
                PlaybackSession(UUID.randomUUID().toString(), clock(), target).also { playback = it }
            }
        }
        val now = clock()
        fire(
            kind = "playback-enter",
            items = listOfNotNull(report(KEY_ENTER_UNDERTAKE, enterUndertakeValue(session, now))),
            mayProceed = { playbackActive(session) && isForeground() },
        )
    }

    /**
     * 起播成功（首帧，带集时长秒）：发 `video_play_new`，3 秒后再发起播标记对
     * （read_history/update + read_progress/upload），并在播放会话的 10/15/30 秒
     * 滚动报 ug_session_duration(force)。
     *
     * 同一会话同一 vid 的重复 ready（重试/换清晰度）直接忽略——官方每次起播只有一条。
     * [episodeDurationSec] 拿不到时传 0（样本口径允许 0，不阻断上报）。
     */
    fun onPlaybackStarted(vid: String, episodeDurationSec: Int) {
        // 后台起播不占"已报"名额：回前台按播放时还要再报一次（零后台请求铁律）
        if (!isForeground()) return
        val session = synchronized(lock) {
            val current = playback
            if (current != null && current.active) {
                current
            } else {
                // 退后台后重新按播放：没有新的进页动作，但仍是一次新的播放会话
                PlaybackSession(
                    uuid = UUID.randomUUID().toString(),
                    startedAt = clock(),
                    target = current?.target?.copy(vid = vid) ?: PlaybackTarget("", vid, 0, 0),
                ).also { playback = it }
            }
        }
        val duplicate = synchronized(lock) {
            if (session.startedVid == vid) {
                true
            } else {
                session.startedVid = vid
                false
            }
        }
        if (duplicate) return
        val now = clock()
        fire(
            kind = "playback-play",
            items = listOfNotNull(
                report(KEY_VIDEO_PLAY, videoPlayNewValue(session, episodeDurationSec.coerceAtLeast(0), now)),
            ),
            mayProceed = { playbackActive(session) && isForeground() },
        )
        scheduleStartMarkers(session)
        startRolling(session)
    }

    /** 停播（退后台/离开播放页）：滚动与起播标记停发，剩余滚动留一条 portrait.aborted。 */
    fun onPlaybackStopped() {
        var abortedRolling = false
        synchronized(lock) {
            val current = playback ?: return
            if (!current.active) return
            current.active = false
            current.marker?.cancel()
            current.marker = null
            val rolling = current.rolling
            current.rolling = null
            if (rolling?.isActive == true) {
                rolling.cancel()
                abortedRolling = true
            }
        }
        if (abortedRolling) diagnostics.event("portrait.aborted", mapOf("kind" to "playback-roll"))
    }

    private fun playbackActive(session: PlaybackSession): Boolean =
        synchronized(lock) { playback === session && session.active }

    // ---------- 取流握手组 ----------

    /**
     * player/v1 出发前的握手两发：`video_model/v1`（官方 844 形状）+ `multi_video_detail/preload/v1`
     * （845 形状）。挂起直到前置两发**走完队列**，player 才出去——官方时序里它们在 player 前
     * 1.3s，我们以"先于 player"为准，不人为压 1.3 秒（否则起播白等）。
     *
     * 只对当前播放目标生效：预取下一集、探针/单测直接调 stream 时 [playback] 的 vid 不匹配，
     * 整组跳过。同一会话同一 vid 只发一次前置（重试/换清晰度不重复）。
     *
     * 局部不变量：[handshakeVid] 在入队前置位、批被拦停（排队期间退后台）不回滚——
     * 回前台后的重试不再补发前置握手。握手是取流的风控佐证而非前提，为补发引入
     * 「批中止回调/回滚」复杂度不值；后续 vid 或下一次播放会话仍有自己的握手组。
     */
    suspend fun onStreamHandshakeBefore(vid: String) {
        val session = synchronized(lock) {
            val current = playback
            if (current == null || !current.active || current.target.vid != vid) return
            if (current.handshakeVid == vid) return
            current.handshakeVid = vid
            current
        }
        val target = synchronized(lock) { session.target }
        fire(
            kind = "playback-handshake-before",
            items = listOf(
                Planned("videoModelHandshake", mapOf("seriesId" to target.seriesId)),
                Planned("multiVideoDetailPreload", mapOf("seriesId" to target.seriesId)),
            ),
            mayProceed = { playbackActive(session) && isForeground() },
        )?.join()
    }

    /**
     * player/v1 返回后的握手三发：`video_pack_fields/video_playback`（885，POST 明文 body）→
     * `comment/list/<bookId>`（886，只发不解析）→ `multi_video_model/preload`（891，当前 vid）。
     * 三条进同一条串行队列，player 不在队列里但由调用方保证"返回后才叫"。
     */
    fun onStreamHandshakeAfter(vid: String) {
        val session = synchronized(lock) {
            val current = playback
            if (current == null || !current.active || current.target.vid != vid) return
            if (current.handshakeVid != vid) return
            current
        }
        val target = synchronized(lock) { session.target }
        fire(
            kind = "playback-handshake-after",
            items = listOf(
                Planned("videoPackPlayback", body = videoPackBody(target)),
                Planned("commentList", mapOf("bookId" to target.seriesId), commentBody(target)),
                Planned("videoMultiPreload", body = MultiVideoRequest.body(listOf(target.vid), MultiVideoRequest.SCENE_PRELOAD)),
            ),
            mayProceed = { playbackActive(session) && isForeground() },
        )
    }

    /**
     * video_pack_fields/video_playback 的 body（record 885，462 字节逐字恢复的形状）：
     * book_ids_map 1001 = 当前剧 id，item_ids_map 1004 = 当前 vid；
     * item_to_book_id_map 只有当前这一对（官方样本里是批次内多集，我们当前只确知这一集）。
     */
    private fun videoPackBody(target: PlaybackTarget): ByteArray = JSONObject().apply {
        put("pack_channel", "video_playback")
        put("book_ids_map", JSONObject().put("1001", JSONArray().put(numeric(target.seriesId))))
        put("book_req_fields_map", JSONObject().put("1001", JSONArray().put("first_query_danmaku_list_time")))
        put("item_ids_map", JSONObject().put("1004", JSONArray().put(numeric(target.vid))))
        put(
            "item_req_fields_map",
            JSONObject().put(
                "1004",
                JSONArray().put("first_query_danmaku_list_time").put("vote_interaction_list"),
            ),
        )
        put("source", 1)
        put(
            "biz_param",
            JSONObject().put(
                "interact_param",
                JSONObject()
                    .put("item_to_book_id_map", JSONObject().put(target.vid, numeric(target.seriesId)))
                    .put("source", 1),
            ),
        )
    }.toString().toByteArray(Charsets.UTF_8)

    /** comment/list 的 body（record 886 键集逐字）：book_id/group_id 是当前剧 id，只发不解析。 */
    private fun commentBody(target: PlaybackTarget): ByteArray = JSONObject().apply {
        put(
            "business_param",
            JSONObject().apply {
                put("book_id", target.seriesId)
                put("comment_sort_debug", false)
                put("end_offset_time", 0)
                put("hit_interaction_data_migration_ab", false)
                put("is_last_episode", false)
                put("item_count", 0)
                put("max_item_count", 0)
                put("need_count", true)
                put("need_danmaku_occlusion_face_data", false)
                put("outflow_comment_count", 0)
                put("para_index", 0)
                put("playlet_consume_duration_ms", 0)
                put("playlet_item_consume_duration_ms", 0)
                put("read_item_count", 0)
                put("req_type", 0)
                put("start_offset_time", 0)
                put("playlet_item_duration", 0)
            },
        )
        put("comment_source", 4)
        put("comment_type", 4)
        put("count", 20)
        put("group_id", target.seriesId)
        put("group_type", 1)
        put("server_channel", 26)
        put("sort", 1)
    }.toString().toByteArray(Charsets.UTF_8)

    /**
     * 起播后 3 秒的起播标记对。官方样本里 position/duration 都是 0——它标记"开始看了"，
     * 不是进度同步（播放中途的位置上报没有样本，不在本轮）。
     */
    private fun scheduleStartMarkers(session: PlaybackSession) {
        val target = synchronized(lock) { session.target }
        val job = scope.launch {
            pause(START_MARKER_DELAY_MS)
            if (!playbackActive(session) || !isForeground() || target.seriesId.isBlank()) {
                diagnostics.event("portrait.aborted", mapOf("kind" to "playback-marker"))
                return@launch
            }
            fire(
                kind = "playback-marker",
                items = listOf(
                    Planned("historyUpdate", body = historyUpdateBody(target, clock())),
                    Planned("progressUpload", body = progressUploadBody(target, clock())),
                ),
                mayProceed = { playbackActive(session) && isForeground() },
            )
        }
        synchronized(lock) {
            session.marker?.cancel()
            session.marker = job
        }
    }

    /**
     * 播放中的会话时长滚动：累计 10/15/30 秒各一条 force（样本 record 939/1097/1192 的
     * duration=10181/15006/30021，起点是进播放页那一刻）。30 秒之后官方样本没有覆盖，
     * 不自行加节奏；停播即取消。
     */
    private fun startRolling(session: PlaybackSession) {
        val existing = synchronized(lock) { session.rolling }
        if (existing?.isActive == true) return
        if (synchronized(lock) { session.rolledThrough }) return
        val job = scope.launch {
            var elapsed = 0L
            ROLLING_MARKS_MS.forEach { mark ->
                pause(mark - elapsed)
                elapsed = mark
                if (!playbackActive(session) || !isForeground()) {
                    diagnostics.event("portrait.aborted", mapOf("kind" to "playback-roll"))
                    return@launch
                }
                fire(
                    kind = "playback-roll",
                    items = listOfNotNull(
                        report(KEY_SESSION_DURATION, playbackDurationValue(session.uuid, clock() - session.startedAt)),
                    ),
                    mayProceed = { playbackActive(session) && isForeground() },
                )
            }
            synchronized(lock) { session.rolledThrough = true }
        }
        synchronized(lock) {
            session.rolling?.cancel()
            session.rolling = job
        }
    }

    /**
     * enter_undertake_landing_page 的内层 value：键集照 record 1344（detail → player 场景：
     * scene=video、position=player、book_id=当前剧集 id）。时间戳组用我们自己的真实时间线：
     * 落地/启动相关只能用启动时刻（我们没有 feed/商城首屏），进播放页时刻就是现在。
     */
    private fun enterUndertakeValue(session: PlaybackSession, now: Long): JSONObject = JSONObject().apply {
        put("surl_request_timestamp", launchedAt)
        put("enter_default_landing_page_timestamp", launchedAt)
        put("enter_undertake_page_timestamp", now)
        put("book_id", session.target.seriesId)
        put("app_start_timestamp", launchedAt)
        put("first_book_mall_req_timestamp", 0)
        put("local_time_ms", now)
        put("ug_session_uuid", session.uuid)
        put("privacy_dialog_confirm_timestamp", 0)
        put("scene", "video")
        put("book_id_match_surl", 0)
        put("cost_time", now)
        put("surl_response_timestamp", launchedAt)
        put("device_id_fetch_timestamp", launchedAt)
        put("app_log_init_timestamp", launchedAt)
        put("module_name", "first_launch")
        put("position", "player")
        put("video_feed_start_play_timestamp", now)
        put("is_first_start_default_landing", false)
        put("first_book_mall_resp_timestamp", 0)
        put("privacy_dialog_show_timestamp", 0)
        put("default_first_launch_scene", 7)
        put("network_type", "online_other")
        put("_event_v3", 1)
        put("event_v3_reserved_field_time_stamp", now)
        put("ab_sdk_version", AB_SDK_VERSION)
        put("cold_start_session_id", coldUuid)
    }

    /**
     * video_play_new 的内层 value：键集与固定字段照 record 940。物料 id 用当前 vid，
     * 推荐组/请求 id 我们拿不到真实值就留空串；推荐分数不是我们的数据，留 `{}`，
     * 不抄样本里另一台设备的分值。
     */
    private fun videoPlayNewValue(session: PlaybackSession, episodeDurationSec: Int, now: Long): JSONObject =
        JSONObject().apply {
            val target = session.target
            put("category_name", "推荐")
            put("consume_direction", "vertical")
            put("if_autoplay", 0)
            put("episode_duration", episodeDurationSec)
            put("if_full_screen", 0)
            put("previous_tab_name", "default")
            put("feed_content_rank", 1)
            put("handhold_status", -1)
            put("hand_status", 2)
            put("enter_category_type", "default")
            put("tab_name", "feed")
            put("previous_category_tab_type", -1)
            put("rank", 1)
            put("recommend_group_id", target.vid)
            put("material_sub_type", "pugc_actor_video")
            put("is_last_deep_consumed", 0)
            put("enter_tab_type", "default")
            put("position", "player")
            put("feed_type", "recommend")
            put("category_tab_type", 16)
            put("material_rank", 0)
            put("percent", 0)
            put("is_trailer", 0)
            put("speed", 1)
            put("background_color_info", "#1F1B1A")
            put("material_type", "pugc_material")
            put("is_highlight_clip", 0)
            put("is_highlight_start", 0)
            put("recommend_info", recommendInfoValue(session).toString())
            put("direction", "horizontal")
            put("video_rank", 1)
            put("user_status", 0)
            put("related_src_material_id", target.vid)
            put("feed_data_source", 0)
            put("src_material_id", target.vid)
            put("is_pip_mode", 0)
            put("play_type", "click")
            put("material_id", "")
            put("is_rest_or_sleep_notice", 0)
            put("quality", "720p")
            put("play_network_status", "online")
            put("cold_start_session_id", coldUuid)
            put("normal_session_id", "$ugUuid#1")
            put("is_hot_launch", 0)
            put("is_adaptive_speed", 1)
            put("is_first_launch", 1)
            put("local_time_ms", now)
            put("network_type", "online_other")
            put("_event_v3", 1)
            put("event_v3_reserved_field_time_stamp", now)
            put("ab_sdk_version", AB_SDK_VERSION)
            put("ug_session_uuid", session.uuid)
        }

    /** recommend_info 是官方二次序列化的内层字符串（record 940）；只填我们确实拥有的会话与物料。 */
    private fun recommendInfoValue(session: PlaybackSession): JSONObject = JSONObject().apply {
        put("channel_id", session.target.seriesId)
        put("request_id", "")
        put("rank", "1")
        put("normal_session_id", "$ugUuid#0")
        put("cold_start_session_id", coldUuid)
        put("queue_names", "shortplay,actorcontent")
        put("final_queue_name", "actorcontent")
        put("rec_reason_info", "{}")
        put("gid", session.target.vid)
        put("plan_id", "1")
        put("is_show_ad_flag", "0")
        put("series_pred_score", "{}")
    }

    /**
     * 起播标记的 history 一侧：键集照 record 1440（GP 播放期归档 936 同形）。
     * position/duration 全 0 是样本口径；book_type 恒 2（我们只取 1004 短剧桶）。
     */
    private fun historyUpdateBody(target: PlaybackTarget, now: Long): ByteArray = JSONObject().apply {
        put(
            "update_datas",
            JSONArray().put(
                JSONObject().apply {
                    put("book_id", numeric(target.seriesId))
                    put("book_type", PLAYBACK_BOOK_TYPE)
                    put("chapter_index", 0)
                    put("current_play_position", 0)
                    put("digged_count", 0)
                    put("duration", 0)
                    put("episode_cnt", 0)
                    put("is_delete", false)
                    put("is_interactive_game", false)
                    put("is_listen_mode", false)
                    put("is_multi_season", 0)
                    put("meet_guide_comment_tag", false)
                    put("origin_novel_book_id", 0)
                    put("player_accumulate_total_time", 0)
                    put("read_timestamp_ms", now)
                    put("recent_reads", 0)
                    put("retain_video_play_time", 0)
                    put("season_index", target.seasonIndex)
                    put("series_play_cnt", 0)
                    put("tone_id", 0)
                    put("update_timestamp_ms", 0)
                    put("use_soft_delete", false)
                    put("user_digg", false)
                    put("user_playlet_comment_flag", false)
                    put("vid", numeric(target.vid))
                    put("vid_index", target.vidIndex)
                },
            ),
        )
    }.toString().toByteArray(Charsets.UTF_8)

    /** 起播标记的进度一侧：键集照 record 1441（book_id/item_id 是字符串，进度全 0）。 */
    private fun progressUploadBody(target: PlaybackTarget, now: Long): ByteArray = JSONObject().apply {
        put(
            "books",
            JSONArray().put(
                JSONObject().apply {
                    put("book_id", target.seriesId)
                    put("book_type", PLAYBACK_BOOK_TYPE)
                    put("channel_id", 0)
                    put("check_timestamp", false)
                    put("cur_channel_id", 0)
                    put("current_play_time", 0)
                    put("is_listen_mode", false)
                    put("is_local_book", false)
                    put("item_id", target.vid)
                    put("listen_and_read", false)
                    put("page_index", 0)
                    put("page_progress_rate", 0.0)
                    put("paragraph_offset", 0)
                    put("player_cumulative_total_duration", 0)
                    put("progress_type", 0)
                    put("read_timestamp_ms", now)
                    put("tone_id", 0)
                    put("vid_index", target.vidIndex)
                },
            ),
        )
    }.toString().toByteArray(Charsets.UTF_8)

    /** JSON 数字形状照样本；超出 Long 的 id 只能退回字符串（形状损失比崩溃/伪造好）。 */
    private fun numeric(value: String): Any = value.toLongOrNull() ?: value

    private fun playbackDurationValue(uuid: String, durationMs: Long): JSONObject = JSONObject().apply {
        put("type", "force")
        put("duration", durationMs.coerceAtLeast(0))
        put("ug_session_uuid", uuid)
        put("gid", "")
        put("gid_time", 0)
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
            report(KEY_SESSION_DURATION, ugSessionValue(type = "start", durationMs = 0), coldStart = true)?.let { items += it }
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

    private fun report(key: String, value: JSONObject, coldStart: Boolean = false): Planned? {
        val body = reportBody(key, value.toString(), coldStart) ?: return null
        return Planned("companionReport", body = body)
    }

    /**
     * 信封（GP 样本逐字形状，键按官方字母序）：value 是**内层 JSON 的字符串**——
     * 官方二次序列化，我们同样先拼内层再塞进信封。
     *
     * `session_id` 的 #0 只用于 ug_session_duration(start)（record 700）；退后台收口与
     * 播放期滚动都是 #1（record 665/836/939）。内层 `ug_session_uuid` 另由调用方区分：
     * 会话批用本进程的 [ugUuid]，播放期用播放会话自己的 uuid。
     */
    private fun reportBody(key: String, valueText: String, coldStart: Boolean): ByteArray? {
        val snap = snapshot() ?: return null
        return JSONObject().apply {
            put("channel", snap.profile.channel)
            put("device_type", snap.profile.model)
            put("key", key)
            put("os_version", snap.profile.osVersion)
            put("platform", "android")
            put("session_id", "$ugUuid#${if (coldStart) 0 else 1}")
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
    private fun fire(kind: String, items: List<Planned>, mayProceed: () -> Boolean): Job? {
        if (items.isEmpty()) return null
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
            return job
        }
    }

    /** 会话批的前置条件：会话还开着（退后台即置否，剩余项停发）。 */
    private fun sessionStillActive(): Boolean = synchronized(lock) { sessionActive }

    /** 当前发送队列的队尾：所有批次经它串成一条链。 */
    private var pending: Job? = null

    private companion object {
        /** client_report 的四个会话 key + 三个播放期 key（GP 样本实录）。 */
        const val KEY_SESSION_DURATION = "ug_session_duration"
        const val KEY_ATTRIBUTION_REQUEST = "cold_attribution_request"
        const val KEY_ATTRIBUTION_RESPONSE = "cold_attribution_response"
        const val KEY_ENTER_CATEGORY = "enter_category"
        const val KEY_ENTER_UNDERTAKE = "enter_undertake_landing_page"
        const val KEY_VIDEO_PLAY = "video_play_new"

        /** 播放期滚动上报的累计时刻（record 939/1097/1192：10.18s / 15.0s / 30.0s）。 */
        val ROLLING_MARKS_MS = listOf(10_000L, 15_000L, 30_000L)

        /** 起播后到起播标记对的间隔（官方样本 936/948 与 1440/1441 只证明存在这一对）。 */
        const val START_MARKER_DELAY_MS = 3_000L

        /**
         * 播放期 history/update 与 progress/upload 的 book_type。
         * 取流桶 1004 是短剧；短剧样本（record 1440）用 2，feed 演员内容（936/948）用 4。
         * 我们只取 1004，所以恒 2——live 复测归所有者。
         */
        const val PLAYBACK_BOOK_TYPE = 2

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
