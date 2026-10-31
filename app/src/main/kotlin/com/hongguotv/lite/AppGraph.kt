package com.hongguotv.lite

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.hongguotv.core.port.ContentPort
import com.hongguotv.core.port.MediaPort
import com.hongguotv.core.port.Navigator
import com.hongguotv.core.protocol.DeviceProfile
import com.hongguotv.lite.data.artwork.ArtworkLoader
import com.hongguotv.lite.data.content.AndroidDecoderCapabilities
import com.hongguotv.lite.data.content.ContentRepository
import com.hongguotv.lite.data.content.DeviceSession
import com.hongguotv.lite.data.diagnostics.LogcatDiagnostics
import com.hongguotv.lite.data.http.OkHttpTransport
import com.hongguotv.lite.data.library.PrefsLibrary
import com.hongguotv.lite.data.library.SharedPreferencesStore
import com.hongguotv.lite.data.media.StreamTransport
import com.hongguotv.lite.data.update.OkHttpApkDownloader
import com.hongguotv.lite.data.update.SignedApkVerifier
import com.hongguotv.lite.data.update.UpdateManager
import com.hongguotv.lite.feature.catalog.CatalogFeature
import com.hongguotv.lite.feature.detail.DetailFeature
import com.hongguotv.lite.feature.player.PlayerFeature
import com.hongguotv.lite.uikit.ui.UiKit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/**
 * 依赖组装：**全工程唯一知道"哪个端口由谁实现"的地方**。
 *
 * 三个 feature 只认识 `core.port` 的接口；换上游、换存储、换取流实现都只改这个文件。
 * 它同时持有两样活东西的收摊责任：主线程作用域与封面线程池（[close]）。
 *
 * 这里刻意不做"按需创建"：端口实现都是无状态或自持缓存的单例，
 * 一次建好、随 Activity 一起销毁，比懒加载的判空分支干净。
 */
internal class AppGraph(
    private val context: Context,
    navigator: Navigator,
    /** 宿主的前台标志：配套画像在后台不新开请求（沿用"后台不跑"那条铁律）。 */
    private val isForeground: () -> Boolean = { true },
) {

    /** 诊断端口：五段探针与关键事件进 logcat（`adb logcat -s HongGuoTV`）。 */
    private val diagnostics = LogcatDiagnostics()

    /**
     * **主线程作用域只有一个**。它比页面活得久：写进度、写设置、跨季跳转都挂在它上面，
     * 所以页面被路由销毁时"还没写就被取消"这件事不会发生（S5 踩过的坑）。
     *
     * 兜底 handler（V1.0.0 审计 P1-3）：页面加载都各自兜了异常，这里只防漏网
     * （脏数据、库缺陷）——记进 logcat，不让一个未处理异常把整个进程带走。
     */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error ->
                // event 只带字段；堆栈另起一行打全，排查脏数据来源时用得上。
                diagnostics.event(
                    "scope.unhandled",
                    mapOf("error" to error.javaClass.simpleName, "message" to (error.message ?: "")),
                )
                Log.e(LogcatDiagnostics.TAG, "scope.unhandled", error)
            },
    )

    // 内容端点与取流共用一个客户端（超时口径 15/30/45s，见 OkHttpTransport），
    // 封面另起一个短超时的：一张封面不该占住搜索或取流的连接。
    private val http: OkHttpClient = OkHttpTransport.defaultClient()
    private val artworkHttp: OkHttpClient = ArtworkLoader.defaultClient()

    /** 安装包下载专用客户端：不设 `callTimeout`，弱网下不至于整包失败（口径见 `OkHttpTransport`）。 */
    private val downloadHttp: OkHttpClient = OkHttpTransport.downloadClient()

    /** 本地库：进度 / 收藏 / 设置三个端口的同一份事实（prefs 文件名 `native-library-v1` 不许改）。 */
    private val store = SharedPreferencesStore(context)
    private val library: PrefsLibrary = PrefsLibrary(store, diagnostics = diagnostics)

    private val transport = OkHttpTransport(http, diagnostics)

    /**
     * 更新检查（CNB 主源 + GitHub 备源）。清单请求共用内容客户端；
     * 节流时间戳单独放一个 prefs 文件，不混进 `native-library-v1`（那边是用户数据）。
     * 装包校验：包名/版本/签名钉死发布密钥，哈希对清单。
     */
    val updates: UpdateManager = UpdateManager(
        downloadDir = File(context.cacheDir, "update"),
        http = transport,
        downloader = OkHttpApkDownloader(downloadHttp),
        verifier = SignedApkVerifier(
            packageManager = context.packageManager,
            localPackage = BuildConfig.APPLICATION_ID,
            localVersionCode = BuildConfig.VERSION_CODE.toLong(),
        ),
        diagnostics = diagnostics,
        store = SharedPreferencesStore(context, "update-check-v1"),
        versionCode = BuildConfig.VERSION_CODE,
        versionName = BuildConfig.VERSION_NAME,
    )

    /**
     * 设备注册：**一台设备只注册一次**（2026-10-24 维护者口径）。
     *
     * 本地没有注册结果时启动就发一次匿名 `device_register`，之后一直用这一对身份；
     * 只有内容接口回风控特征时才换下一份平板档案（12 小时冷却）。搜索走官网、不需要身份，
     * 所以注册失败也不挡首页。
     *
     * 注册落盘单独放一个 prefs 文件：`library` 的写线程与这里的
     * `Dispatchers.IO` 会对同一个 `SharedPreferences` 文件并发 `commit()`，framework
     * 内部把活 map 交给磁盘线程写，并发修改就是 CME / 快照回退——`UpdateManager`
     * 早就是独立文件了，这里补齐。升级后老注册不迁移，重注册一次（一次匿名请求）。
     */
    private val devices = DeviceSession(SharedPreferencesStore(context, "device-session-v1"), transport, diagnostics)

    private val contentRepository = ContentRepository(
        http = transport,
        devices = devices,
        // 选清晰度时先避开本机解不了的编码：只支持 AVC 的老盒子不能再被分到 HEVC 码流
        decoders = AndroidDecoderCapabilities(),
        diagnostics = diagnostics,
        // 配套画像跟着进程走（没有定时器）；签名是 CPU 活，挂到 Default 上，别占起播那一帧
        scope = CoroutineScope(scope.coroutineContext + Dispatchers.Default),
        isForeground = isForeground,
    )
    private val content: ContentPort = contentRepository

    init {
        // 注册是后台动作：失败不炸启动，内容端点要用时会由 withDevice 再 ensure 一次
        scope.launch {
            runCatching { devices.ensure() }
            // 启动画像自己会 ensure 一次再签名（全新安装时构造期没有身份）
            runCatching { contentRepository.startPortraits() }
        }
        // 启动静默检查更新（UpdateManager 内部 24h 节流；失败静默，不炸启动）
        scope.launch { runCatching { updates.autoCheck() } }
    }

    /**
     * 宿主回前台：开启一个画像前台会话（冷启批/热启批由画像侧的会话闸去重——
     * 首启时 init 那次已经开过，这里就是 no-op）。
     * 不用 runCatching：它会吞 CancellationException，把取消伪装成普通失败，逐类型兜。
     */
    fun onHostResumed() {
        scope.launch {
            try {
                contentRepository.startPortraits()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 画像批失败静默：不阻塞前台恢复
            }
        }
    }

    /** 宿主退后台：一条 ug_session_duration(force) 收口，画像停手到下次前台。 */
    fun onHostPaused() {
        contentRepository.stopPortraits()
    }

    /**
     * 取流：`ContentPort.stream` + Range 分段 + CENC 逐样本解密，播放器只拿到一条可读流。
     * 分段请求的 UA 也取注册档案：从签名到 CDN 不能从平板切回手机。
     */
    private val media: MediaPort = StreamTransport.of(
        content = content,
        http = http,
        diagnostics = diagnostics,
        userAgent = { devices.snapshot()?.profile?.userAgent ?: DeviceProfile.DEFAULT.userAgent },
    )

    /** 封面端口。宿主在 `onTrimMemory` / 换路由时直接驱动它（`trim` / `cancelPage`）。 */
    val artwork: ArtworkLoader = ArtworkLoader(context, artworkHttp)

    /** 设计系统的唯一入口：令牌 + 封面端口 + 控件工厂。 */
    val ui: UiKit = UiKit(context, artwork = artwork)

    /** 目录类四页。启动页偏好只在这一处读一次（之后由目录页自己切）。 */
    val catalog: CatalogFeature = CatalogFeature(
        ui = ui,
        content = content,
        progress = library,
        favorites = library,
        settings = library,
        navigator = navigator,
        devices = devices,
        updates = updates,
        onInstallApk = ::installApk,
        scope = scope,
        versionName = BuildConfig.VERSION_NAME,
        initialTab = library.current().startupTab,
    )

    val detail: DetailFeature = DetailFeature(
        ui = ui,
        content = content,
        progress = library,
        favorites = library,
        settings = library,
        navigator = navigator,
        scope = scope,
    )

    val player: PlayerFeature = PlayerFeature(
        ui = ui,
        content = content,
        progress = library,
        favorites = library,
        settings = library,
        navigator = navigator,
        media = media,
        scope = scope,
        // 播放期上报：播放状态机报三件事实，协议与发送都在 data 层（这里只做接线）
        onPlaybackPageEntered = contentRepository::onPlaybackPageEntered,
        onPlaybackStarted = contentRepository::onPlaybackStarted,
        onPlaybackStopped = contentRepository::onPlaybackStopped,
    )

    /** 收摊：取消作用域、停封面线程池与更新下载、把排队中的本地写入落盘后停掉写线程。 */
    fun close() {
        scope.cancel()
        updates.shutdown()
        artwork.close()
        library.close()
    }

    /**
     * 拉起系统安装器（设置页「检查更新」→ 下载完 → 安装）。
     *
     * FileProvider 是唯一合规通道：targetSdk 24+ 禁止 file:// URI 跨应用共享。
     * Android 8+（API 26）起安装未知来源应用要用户逐应用授权——没有授权时不发
     * Intent（发了系统也会静默拒绝），给一句可操作的提示。
     */
    private fun installApk(apkPath: String) {
        val file = File(apkPath)
        if (!file.isFile) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                context,
                "请在系统设置中允许本应用「安装未知应用」后重试",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Toast.makeText(context, "无法启动安装器", Toast.LENGTH_SHORT).show() }
    }
}
