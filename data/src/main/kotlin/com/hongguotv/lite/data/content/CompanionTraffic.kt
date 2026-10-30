package com.hongguotv.lite.data.content

import com.hongguotv.core.model.SeriesIds
import com.hongguotv.core.port.DiagnosticsPort
import com.hongguotv.core.port.SilentDiagnostics
import com.hongguotv.core.protocol.Endpoint
import com.hongguotv.core.protocol.Endpoints
import com.hongguotv.core.protocol.SignedRequest
import com.hongguotv.lite.data.http.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 配套请求（设备画像）：发出去就丢，不解析、不落盘、不进 UI。
 *
 * 为什么要它：官方设备注册后会持续产生 settings / abtest / 搜索默认词 / 历史这类流量，
 * 我们过去"注册完直接取流"，在风控眼里就是爬虫。这里只补形状，不改任何业务结果。
 *
 * 四条硬约束：
 * - **发了就丢**：读完响应体即弃，失败静默（只在 [DiagnosticsPort] 留一条事件）；
 * - **有预算**：启动一次最多 [STARTUP_BUDGET] 条；播放会话按令牌算，最多 [PLAYBACK_BUDGET] 条，
 *   停手超过 [SESSION_GAP_MS] 视为新会话（重新进播放页）；
 * - **后台不跑**：没有定时器；播放画像还要求宿主报告"当前在前台"，后台不新开请求；
 *   宿主作用域由组装层给（主线程 scope 挂 Default 调度，签名不落在起播那一帧上）；
 * - **形状如实**：参数照抓包填（见 endpoints.json 的 companion* 条目），不发半成品请求。
 *
 * 只上形状完整的 5 个端点；client_report / content_extra_infos 还没有逐字请求体样本，
 * 补到样本后往 onStartup / onPlayback 的列表里加一行即可。
 */
internal class CompanionTraffic(
    private val http: HttpTransport,
    /** 端点 + 参数 + body → 已签名请求。身份会被换新，所以传函数。 */
    private val sign: (Endpoint, Map<String, String>, ByteArray?) -> SignedRequest,
    /** 宿主作用域：请求跟着进程走，不另起线程池。 */
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticsPort = SilentDiagnostics,
    /** 前台判定：后台不新开播放画像。 */
    private val isForeground: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private data class Planned(
        val endpointId: String,
        val values: Map<String, String> = emptyMap(),
        val body: ByteArray? = null,
    )

    private val lock = Any()

    /** 启动时刻：`app_launch_time` / `settings_time` 都从这里来。 */
    private val launchedAt = clock()

    private var startupSent = false

    /** 发过播放画像的剧：同一部剧在一次会话里不重复发。 */
    private val playedSeries = LinkedHashSet<String>()

    /** 播放会话剩余预算，停手超过 [SESSION_GAP_MS] 补满。 */
    private var sessionTokens = PLAYBACK_BUDGET

    private var lastPortraitAt = 0L

    fun onStartup() {
        synchronized(lock) {
            if (startupSent) return
            startupSent = true
        }
        fire(
            listOf(
                Planned(
                    "companionSettings",
                    mapOf("settingsTime" to (launchedAt / 1000).toString()),
                    // 形状见 endpoints.json 的 companionSettings（body 特殊，不在代码里复述）
                    byteArrayOf(0),
                ),
                Planned("companionAbtest"),
                cue(lastBookId = "0"),
                Planned("companionHistory"),
            ),
        )
    }

    /** 播放会话画像：受前台与令牌双重约束，最多 [PLAYBACK_BUDGET] 条。 */
    fun onPlayback(seriesId: String?) {
        if (seriesId == null || !SeriesIds.ID.matches(seriesId)) return
        if (!isForeground()) return
        val planned = listOf(Planned("companionPlan", mapOf("seriesId" to seriesId)), cue(seriesId))
        val allowed = synchronized(lock) {
            val now = clock()
            if (now - lastPortraitAt > SESSION_GAP_MS) sessionTokens = PLAYBACK_BUDGET
            if (!playedSeries.add(seriesId)) return
            while (playedSeries.size > SERIES_MEMORY) {
                val eldest = playedSeries.firstOrNull() ?: break
                playedSeries.remove(eldest)
            }
            val send = minOf(sessionTokens, planned.size)
            if (send > 0) {
                sessionTokens -= send
                lastPortraitAt = now
            }
            send
        }
        if (allowed <= 0) {
            diagnostics.event("portrait.skipped", mapOf("reason" to "session_budget"))
            return
        }
        fire(planned.take(allowed))
    }

    /** 搜索默认词请求：`last_book_id` 就是"最近消费的那部剧"，新会话填 0。 */
    private fun cue(lastBookId: String) = Planned(
        "companionCue",
        mapOf("appLaunchTime" to launchedAt.toString(), "lastBookId" to lastBookId),
    )

    private fun fire(items: List<Planned>) {
        items.forEach { item ->
            scope.launch {
                // 失败静默：配套请求不该影响播放，也不该把异常抛进宿主作用域
                val sent = try {
                    val request = sign(Endpoints[item.endpointId], item.values, item.body)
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
    }

    private companion object {
        /** 启动最多 5 条（当前列表 4 条）。 */
        const val STARTUP_BUDGET = 5

        /** 一次播放会话最多 3 条。 */
        const val PLAYBACK_BUDGET = 3

        /** 停手超过这个时长算新的播放会话。 */
        const val SESSION_GAP_MS = 30 * 60 * 1000L

        /** 去重记忆的剧数上限。 */
        const val SERIES_MEMORY = 20
    }
}
