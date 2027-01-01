package com.hongguotv.lite.feature.player

import android.content.Context
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.hongguotv.core.model.FrameMode
import com.hongguotv.core.port.MediaStream
import com.hongguotv.lite.uikit.token.Tokens
import com.hongguotv.lite.uikit.token.UiTier

/**
 * media3 的解码类错误码：`ERROR_CODE_DECODING_*`（3000 段）到 `ERROR_CODE_DRM_*`（4000 段）。
 *
 * 单独拎出来是因为它决定"要不要自动重试"：区间错一位，用户就会看到
 * "这台电视根本解不了的编码被自动重试三次"。判定不碰 media3 类型，可以脱离设备单测。
 */
private val DECODE_ERROR_CODES = 3_000..4_999

internal fun isDecodeFailure(errorCode: Int): Boolean = errorCode in DECODE_ERROR_CODES

/**
 * media3 的实现。**media3 只出现在两个文件里**（本文件与 `StreamDataSource`，后者是"端口流 → media3
 * DataSource"的适配），模块边界由此成立：app 拿不到 ExoPlayer 类型，换播放器实现时
 * 状态机、按键表、侧栏一行都不用动。
 *
 * 两处按设备能力分档（老盒子内存小）：缓冲窗口与目标字节都调小，
 * 否则 512MB 的设备会在起播时被自己的缓冲区顶穿。
 *
 * 画面之上**不放任何常驻控件**：选集与设置全在 MENU 侧栏里；画面视图由 [PlayerSurface] 自持。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ExoPlayerEngine(context: Context, tokens: Tokens) : PlaybackEngine {

    private val playerSurface = PlayerSurface(context)
    private val player: ExoPlayer
    private var listener: EngineListener? = null
    private var stream: MediaStream? = null
    private var tracksChecked = false

    /** 缓冲转圈总开关（无感切集时压 1.2 秒）；显隐最终由它和播放状态共同决定。 */
    private var bufferingAllowed = true

    init {
        val lowRam = tokens.tier == UiTier.LOW_RAM
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ if (lowRam) 8_000 else 15_000,
                /* maxBufferMs = */ if (lowRam) 16_000 else 30_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .setTargetBufferBytes((if (lowRam) 6 else 12) * 1024 * 1024)
            .build()
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        val enginePlayer = ExoPlayer.Builder(context, renderers).setLoadControl(loadControl).build()
        player = enginePlayer
        // 画面整页只建一次并直接绑到引擎：切集不换 Surface，旧帧才能留在画面上
        player.setVideoSurfaceView(playerSurface.surfaceView())
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true,
        )
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                updateBuffering()
                when (playbackState) {
                    Player.STATE_READY -> {
                        // "就绪但没有视频轨"是解码器不支持当集编码的强特征，早点报，别让用户对黑屏等
                        if (!tracksChecked) {
                            tracksChecked = true
                            if (!player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                listener?.onFailed(PlaybackFailure.Decode("no video track"))
                                return
                            }
                        }
                        listener?.onReady()
                    }

                    Player.STATE_BUFFERING, Player.STATE_IDLE -> listener?.onChanged()
                    Player.STATE_ENDED -> listener?.onEnded()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                listener?.onChanged()
            }

            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                listener?.onChanged()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                listener?.onChanged()
            }

            override fun onPlayerError(error: PlaybackException) {
                listener?.onFailed(translate(error))
            }

            override fun onRenderedFirstFrame() {
                playerSurface.onFirstFrame()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                // IDLE 时的旧尺寸不参与布局；宽/高为 0 视为尺寸未知
                if (videoSize == VideoSize.UNKNOWN || player.playbackState == Player.STATE_IDLE) return
                val aspect = if (videoSize.width == 0 || videoSize.height == 0) {
                    null
                } else {
                    videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
                playerSurface.setVideoAspectRatio(aspect)
            }
        })
    }

    /** 无感切集的缓冲指示兜底：超时把转圈恢复成常开。 */
    private val restoreBuffering = Runnable {
        setBufferingAllowed(true)
    }

    /** 画面视图。由页面负责挂到树上、以及 `keepScreenOn`。 */
    fun view(): View = playerSurface

    /** 取消无感计时并设置转圈开关，立即刷新转圈显隐。 */
    private fun resetBuffering(allowed: Boolean) {
        playerSurface.removeCallbacks(restoreBuffering)
        setBufferingAllowed(allowed)
    }

    private fun setBufferingAllowed(allowed: Boolean) {
        bufferingAllowed = allowed
        updateBuffering()
    }

    /** 转圈只在「允许显示且播放器处于缓冲中」时出现。 */
    private fun updateBuffering() {
        playerSurface.showBuffering(bufferingAllowed && player.playbackState == Player.STATE_BUFFERING)
    }

    override fun setListener(listener: EngineListener?) {
        this.listener = listener
    }

    override fun load(stream: MediaStream, positionMs: Long, playWhenReady: Boolean, seamless: Boolean) {
        this.stream?.close()
        this.stream = stream
        tracksChecked = false
        // 无感切集：上一集最后一帧留在画面上，同时把缓冲转圈压掉。
        // 只压 1.2 秒——预取的数据万一被换出、还得走网络，转圈该回来就回来，
        // 不能让用户对着一帧静止画面干等（旧实现同口径）。
        resetBuffering(!seamless)
        if (seamless) {
            playerSurface.postDelayed(restoreBuffering, SEAMLESS_BUFFERING_MS)
        }
        val source = ProgressiveMediaSource.Factory { StreamDataSource(stream) }
            .createMediaSource(
                MediaItem.Builder()
                    .setUri(EPISODE_URI)
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build(),
            )
        player.setMediaSource(source)
        player.seekTo(positionMs.coerceAtLeast(0))
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    override fun play() {
        player.play()
    }

    override fun pause() {
        player.pause()
    }

    override fun seekTo(positionMs: Long) {
        player.seekTo(positionMs.coerceAtLeast(0))
    }

    override fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    override fun setFrame(mode: FrameMode) {
        playerSurface.setFrame(mode)
    }

    override fun stop() {
        resetBuffering(true)
        player.stop()
        player.clearMediaItems()
        stream?.close()
        stream = null
        tracksChecked = false
    }

    override fun release() {
        playerSurface.removeCallbacks(restoreBuffering)
        player.stop()
        player.clearVideoSurfaceView(playerSurface.surfaceView())
        player.release()
        stream?.close()
        stream = null
    }

    override val positionMs: Long
        get() = player.currentPosition.coerceAtLeast(0)

    override val bufferedPositionMs: Long
        get() = player.bufferedPosition.coerceAtLeast(0)

    override val durationMs: Long
        get() = player.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0) }

    override val buffering: Boolean
        get() = player.playbackState == Player.STATE_BUFFERING

    override val ready: Boolean
        get() = player.playbackState == Player.STATE_READY

    override val ended: Boolean
        get() = player.playbackState == Player.STATE_ENDED

    /**
     * 失败分类：解码类错误码**不自动重试**——同一个文件再解三次还是解不了，
     * 换个清晰度才有用；其余（网络、IO、超时）都当成"过一会儿可能好"。
     */
    private fun translate(error: PlaybackException): PlaybackFailure {
        val code = error.errorCode
        return if (isDecodeFailure(code)) {
            PlaybackFailure.Decode(error.errorCodeName)
        } else {
            PlaybackFailure.Unavailable(error)
        }
    }

    private companion object {
        /** 播放地址永远不落盘、也不进 `MediaItem` 的 URL：它会被重签，而且带时效。 */
        const val EPISODE_URI = "hongguotv://episode"

        /** 无感切集最多压住缓冲转圈的时长（旧实现同值）。 */
        const val SEAMLESS_BUFFERING_MS = 1_200L
    }
}
