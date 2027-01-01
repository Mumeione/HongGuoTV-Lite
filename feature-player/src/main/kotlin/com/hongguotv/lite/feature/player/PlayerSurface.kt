package com.hongguotv.lite.feature.player

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import com.hongguotv.core.model.FrameMode

/**
 * 播放画面：黑底、视频 Surface、首帧前的黑遮罩与缓冲转圈。
 *
 * 替代 media3-ui 的 `PlayerView`——本工程只用到它的四条窄行为：黑底、转圈、
 * FIT / ZOOM / FILL 比例、切集保留末帧。这里不 import media3：视频宽高比与缓冲
 * 显隐由 [ExoPlayerEngine] 传入，`setVideoSurfaceView` 的绑定也留在引擎里。
 *
 * 末帧保留靠两点：SurfaceView 整页只建一次（切集不换 Surface），黑遮罩只在首帧
 * 渲染后揭开、之后不再盖上（与 `keepContentOnPlayerReset = true` 同口径）。
 */
internal class PlayerSurface(context: Context) : FrameLayout(context) {

    private val frame = AspectFrame(context)
    private val surface = SurfaceView(context)
    private val shutter = View(context)
    private val buffering = ProgressBar(context)

    init {
        setBackgroundColor(Color.BLACK)
        // 画面不是焦点项：遥控器方向键留给按键表，不交给视图树
        isFocusable = false
        isClickable = false

        // 画面容器居中：FIT 时留黑边，ZOOM 时放大溢出、由本层裁剪（与 PlayerView 同结构）
        frame.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        surface.isFocusable = false
        surface.isClickable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            surface.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        }
        frame.addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 新 Surface 内容出现前用黑遮罩盖住；首帧渲染后揭开
        shutter.setBackgroundColor(Color.BLACK)
        frame.addView(shutter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        buffering.isIndeterminate = true
        buffering.visibility = View.GONE
        frame.addView(
            buffering,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        addView(frame)
    }

    /** 交给引擎绑定 `Player.setVideoSurfaceView`；整页生命周期只创建这一次。 */
    fun surfaceView(): SurfaceView = surface

    fun setFrame(mode: FrameMode) {
        frame.mode = mode
    }

    /** [aspectRatio] = 宽 × 像素宽高比 ÷ 高；0 表示尺寸未知，按容器铺满。 */
    fun setVideoAspectRatio(aspectRatio: Float) {
        frame.videoAspectRatio = aspectRatio
    }

    /** 首帧渲染后揭开黑遮罩；之后切集不再盖上——旧帧要留到新帧出来。 */
    fun onFirstFrame() {
        shutter.visibility = View.INVISIBLE
    }

    fun showBuffering(show: Boolean) {
        val visibility = if (show) View.VISIBLE else View.GONE
        if (buffering.visibility != visibility) buffering.visibility = visibility
    }

    /** 按视频比例摆放画面区域；只实现本工程用到的三档比例模式。 */
    private class AspectFrame(context: Context) : FrameLayout(context) {
        var videoAspectRatio: Float = 0f
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }

        var mode: FrameMode = FrameMode.FIT
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val size = fitFrameSize(measuredWidth, measuredHeight, videoAspectRatio, mode)
            if (size.width != measuredWidth || size.height != measuredHeight) {
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(size.width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(size.height, MeasureSpec.EXACTLY),
                )
            }
        }
    }
}
