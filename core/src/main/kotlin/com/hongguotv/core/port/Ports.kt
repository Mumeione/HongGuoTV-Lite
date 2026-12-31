package com.hongguotv.core.port

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.Detail
import com.hongguotv.core.model.Episode
import com.hongguotv.core.model.FavoriteEntry
import com.hongguotv.core.model.HistoryEntry
import com.hongguotv.core.model.Progress
import com.hongguotv.core.model.SearchResult
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.Settings
import com.hongguotv.core.model.StreamInfo
import com.hongguotv.core.model.Suggestion
import com.hongguotv.core.model.UpdateState
import com.hongguotv.core.protocol.UpstreamCodes

/**
 * 端口 = 接缝。三个 feature 只认识这些接口，实现由 app 注入。
 *
 * 约定（每个端口的接口都包含这些，不只是方法签名）：
 * - 实现必须线程安全，调用方不保证在哪个线程调。
 * - 运行期失败一律以 [UpstreamError] 或 [LocalError] 抛出，不用魔法返回值。
 *   例外：端点表之类的静态配置错误属于**装配错误**，在启动时直接抛参数异常——
 *   把它们包成 UpstreamError 会让人误以为上游变了。
 * - 不返回"未过滤/已排序不清楚"的集合：语义写进返回类型名。
 */

/** 内容端口：5 个方法。上游的端点、签名、字段、季线排序全部藏在背后。 */
interface ContentPort {
    /**
     * 搜索：App 内搜索（`/reading/bookapi/search/tab/v`）。[page] 从 1 起；游标分页，
     * 第 N 页必须先取过第 N-1 页。会话过期/缺失时抛 [UpstreamError.SearchSessionExpired]。
     */
    suspend fun search(keyword: String, filter: ContentFilter, page: Int = 1): SearchResult
    /** 联想：App 内搜索联想（`/reading/bookapi/search/suggest/v1/`），输入辅助，失败静默为空。 */
    suspend fun suggest(keyword: String): List<Suggestion>

    /** 详情：分集清单以服务端顺序为准。 */
    suspend fun detail(seriesId: String): Detail

    /** 季线：旧 → 新。[anchor] 用于把本尊按季号并入（plan cell 不含锚点）；没有 `albumId` 的锚点会先补一次详情。 */
    suspend fun seasons(seriesId: String, anchor: Series?): SeasonLine

    /** 取流：返回解密后的地址与内容密钥。 */
    suspend fun stream(vid: String, maxHeight: Int): StreamInfo
}

/** 进度端口。写操作是"提交意图"，实现自行合并与节流；调用方不关心写盘时机。 */
interface ProgressPort {
    fun progressOf(seriesId: String): Progress?

    /** 历史按更新时间降序。[HistoryEntry] 同时给出作品元数据：历史页要标题与封面。 */
    fun history(limit: Int = 30): List<HistoryEntry>

    /** 已看高水位：最新记录之前各集都算看过；当前集看完则含当前集。**唯一**的"看过"事实。 */
    fun watchedUpTo(seriesId: String): Int
    suspend fun save(progress: Progress)

    /**
     * 补全**已有**历史行的作品元数据（标题 / 封面 / 分类）。
     *
     * [save] 只写进度，元数据靠"上次那条记录"沿用——旧版本落盘的记录里分类常常是空的，
     * 历史页的信息栏于是缺一段。播放页拿到详情时把完整 [Series] 递进来，把这一行补齐。
     * **只更新已存在的行**：不因为浏览详情就凭空造一条"看过"。
     */
    suspend fun rememberSeries(series: Series)
    suspend fun removeHistory(seriesId: String)
    suspend fun clearHistory()
}

/** 收藏端口。收藏的是系列（去季号的 base），不是单季。 */
interface FavoritesPort {
    fun all(): List<FavoriteEntry>
    fun isFavorite(seriesKey: String): Boolean
    fun entry(seriesKey: String): FavoriteEntry?
    suspend fun toggle(series: Series): Boolean
    /**
     * 把收藏的"当前季"换成 [series]：系列页里点了哪一季，之后卡片角标与「继续播放」就以它为准。
     * 不删任何季的进度——切换浏览不该抹掉"看过"的痕迹（旧行为）。
     */
    suspend fun setCurrentSeason(seriesKey: String, series: Series)
    /** 季线落库（LRU）。 */
    fun seasonLine(seriesKey: String): SeasonLine?
    fun rememberSeasonLine(seriesKey: String, line: SeasonLine)
    fun acknowledge(seriesId: String, totalEpisodes: Int, at: Long)
    /**
     * 上一次**整轮**检查（收藏页的自动轮或手动全量）的时间；0 = 从未跑过。
     *
     * 与单部的 `checkedAt` 分开：整轮节流看这一个值。拿 `max(checkedAt)` 代替的话，
     * 详情页/选季页做一次**单部**检查就会把整轮推后 6 小时——其余收藏永远轮不到。
     */
    fun lastCheckRoundAt(): Long
    /** 记下一次整轮检查。单部检查**不调**它。 */
    fun markCheckRound(at: Long)
}

/** 设置端口。读同步、写异步；六项偏好一个入口。 */
interface SettingsPort {
    fun current(): Settings
    suspend fun update(transform: (Settings) -> Settings)
}

/**
 * 设备身份的**手动**出口。
 *
 * 自动换新在 [ContentPort] 的实现里，但只在平台明确要求时（[needsNewDevice]：263175 / 263176）
 * 才换，且受 12 小时冷却约束（见 `DeviceSession.renew`）。冷却期内那是**静默失败**的——
 * 用户能做的只剩"等"或者清数据重装，后者不可接受。所以再开一个强制入口：
 * 只有用户明确按下「重新注册」时才走。
 */
interface DevicePort {
    /**
     * 强制重新注册一台设备（**忽略冷却**），用于"服务端把这台设备判成异常客户端"的场合。
     *
     * 成功返回 true：新身份已落盘，下一次内容请求就会带上它（签名器按最新快照重建）。
     * 失败返回 false：旧身份保持不变，仍然可用——换新失败不该让设备变成没身份。
     */
    suspend fun reRegister(): Boolean
}

/** 上游 `codec_type` 归一化后的编码种类。未知编码不在这里：放行与否由实现层决定。 */
enum class VideoCodec { AVC, HEVC }

/**
 * 设备的解码能力。取流选档先按它过滤，避免把本机解不了的码流（老盒子上的 HEVC）喂给播放器。
 *
 * 实现层不区分软硬解：平台 `MediaCodecList` 列出来就算能解——低配盒子的软解在 720P 以上
 * 通常不可用，把它做成用户可见的开关只会制造更多支持问题。
 */
fun interface DecoderCapabilities {
    fun supports(codec: VideoCodec): Boolean
}

/**
 * 媒体端口：把"地址 + 密钥"变成一个可读流。
 * 调用方拿到的是 [MediaStream]，不知道 Range、解密、MP4 索引的存在。
 */
interface MediaPort {
    suspend fun open(vid: String, maxHeight: Int): MediaStream
}

interface MediaStream {
    val length: Long
    /** 顺序读取；实现内部负责分段拉取与逐样本解密。 */
    fun read(offset: Long, size: Int): ByteArray
    fun close()
}

/** 导航端口。feature 之间唯一的通信方式：说"要去哪"，不说"怎么去"。 */
interface Navigator {
    fun toCatalog(tab: Int)
    fun toDetail(seriesId: String, resumeRecording: Boolean = false)
    fun toSeries(seriesKey: String)
    fun toPlayer(seriesId: String, episodeIndex: Int, positionMs: Long = 0)
    fun back()
}

/** 封面端口：调用方只给"要什么规格"，策略在实现里。 */
interface ArtworkPort {
    fun load(host: Any, url: String, spec: ArtworkSpec)

    /**
     * 预热一张封面：只取图进内存缓存，不贴图、不落盘。
     *
     * 用于翻页预热——下一页数据已在内存时先把封面取回来，翻过去直接命中。
     * 预热必须让位于可见卡：实现里优先级低于 [ArtworkSpec.PRIORITY_VISIBLE]。
     */
    fun prefetch(url: String, spec: ArtworkSpec)
    fun cancelPage(clearMemory: Boolean)
    fun trim(level: Int)
}

data class ArtworkSpec(
    val widthPx: Int,
    val heightPx: Int,
    /** 是否允许落盘（只有收藏/历史封面允许，避免占电视存储）。 */
    val persist: Boolean = false,
    val priority: Int = PRIORITY_VISIBLE,
) {
    companion object {
        /**
         * 优先级：**数值越小越先做**（沿用旧实现的排序口径）。
         * 光标当前所在项最先——用户马上要看到它。
         */
        const val PRIORITY_FOCUSED = 0
        /** 已在屏幕内但未聚焦：常规优先级（也是默认值）。 */
        const val PRIORITY_VISIBLE = 1
        /** 翻页预热：没有视图在等它，排在任何可见卡之后。 */
        const val PRIORITY_PREFETCH = 2
    }
}

/** 诊断端口：五段探针与关键日志的唯一出口，保证日志字段不随重构漂移。 */
interface DiagnosticsPort {
    fun stage(stage: Stage, ok: Boolean, detail: String)
    fun event(name: String, fields: Map<String, Any?>)

    enum class Stage { SIGN, CONNECT, PARSE, RESOLVE, DECRYPT }
}

/**
 * 更新端口：双源（CNB 主 / GitHub 备）检查与应用内下载。
 *
 * [check] 是挂调用方作用域的suspend：页面离开即取消，无副作用残留；
 * [download] 刻意**不是** suspend——下载必须活过页面切换（用户下载完可能已经翻回播放页），
 * 实现自备作用域，宿主收摊时负责停掉它。
 * 安装动作不在端口里：拉起安装器是 Android 组件行为（FileProvider/Intent），由 `app` 层
 * 拿 [UpdateState.ReadyToInstall] 的 apk 路径自己做。
 */
interface UpdatePort {
    val versionCode: Int
    val versionName: String

    /** 当前状态快照（设置页渲染用）。状态变化经 [onChange] 通知。 */
    fun state(): UpdateState

    /** 状态变化回调，单监听者（设置页）；传 null 摘除。回调线程由实现决定，消费方自行切主线程。 */
    fun onChange(listener: (() -> Unit)?)

    /** 手动检查（绕过 24h 节流）。结束时状态落在 UpToDate / Available / Failed。 */
    suspend fun check()

    /**
     * 下载 [UpdateState.Available] 里的版本。
     *
     * 也接受**下载类失败**（`UpdateFailure.DOWNLOAD / INCOMPLETE / VERIFICATION` 且清单还在）：
     * 那是"重试下载"，不是重新检查。其余状态调用是空操作。
     */
    fun download()

    /** 启动时的一次静默检查：24 小时节流；失败回落 [UpdateState.Idle]，不打扰用户。 */
    fun autoCheck()
}

/**
 * 不记任何东西。测试与"组装层还没接诊断"的场合用它，避免每个构造点写判空分支。
 *
 * 注意：**不要在 [DiagnosticsPort] 里给默认空实现**——那会让"忘了接诊断"变成静默通过；
 * 默认值应该是一个显式的对象，谁在构造时用了一目了然。
 */
object SilentDiagnostics : DiagnosticsPort {
    override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) = Unit
    override fun event(name: String, fields: Map<String, Any?>) = Unit
}

/** 失败分类：UI 只按类型映射文案，不再匹配中文字符串。 */
sealed class UpstreamError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Network(cause: Throwable) : UpstreamError("network", cause)
    class HttpStatus(val code: Int) : UpstreamError("http $code")
    /** 200 空体：风控的强特征，必须单独成类，绝不能归成"这部剧没有剧集"。 */
    class EmptyBody : UpstreamError("empty body")
    /** 结构变化：带上出错的字段路径，一眼看出上游改了哪个字段。 */
    class Shape(val path: String) : UpstreamError("shape $path")
    class RiskControl(val code: Int, val detail: String = "") : UpstreamError("risk control $code")
    class Decrypt(val step: String) : UpstreamError("decrypt $step")
    /** 设备注册失败（被拒或响应没有下发身份）：内容接口按设备放行，没有身份就取不到数据。 */
    class Device(val step: String) : UpstreamError("device $step")

    /**
     * 搜索翻页会话失效：App 搜索的下一页依赖上一页下发的 `search_id` / `passback`，
     * 过期或丢了就只能从第 1 页重搜。与网络失败分开，页面据此回到第 1 页而不是报错。
     */
    class SearchSessionExpired : UpstreamError("search session expired")
}

sealed class LocalError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Storage(cause: Throwable) : LocalError("storage", cause)
    class Corrupt(val partition: String, cause: Throwable?) : LocalError("corrupt $partition", cause)
}

/**
 * 是否属于"这台设备被拦"（风控）。
 *
 * 判据**只有这一份**：检查更新的失败分档读它。它回答"要不要给用户看风控文案"，
 * **不等同于"该换设备"**——换设备的判据是 [needsNewDevice]。
 */
val UpstreamError.isRiskControl: Boolean
    get() = this is UpstreamError.EmptyBody || this is UpstreamError.RiskControl

/**
 * 平台是否明确要求换设备（码表见 [UpstreamCodes.RENEW_CODES]）。
 *
 * 空体、限流码都不换：空体是流量画像问题，一集一换只会把设备数刷起来；限流等几秒就好。
 */
val UpstreamError.needsNewDevice: Boolean
    get() = this is UpstreamError.RiskControl && code in UpstreamCodes.RENEW_CODES
