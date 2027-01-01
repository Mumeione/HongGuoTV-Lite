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
 * 局部不变量：SurfaceView 整页只建一次（切集不换 Surface），黑遮罩只在首帧渲染后
 * 揭开且不再盖上——这是切集保留末帧的机制；视频宽高比与缓冲显隐由 [ExoPlayerEngine] 传入。
 */
internal class PlayerSurface(context: Context) : FrameLayout(context) {

    private val frame = AspectFrame(context)
    private val surface = SurfaceView(context)
    private val shutter = View(context)
    private val buffering = ProgressBar(context)

    init {
        setBackgroundColor(SHUTTER_COLOR)
        // 画面不是焦点项：遥控器方向键留给按键表，不交给视图树
        passive()

        // 画面容器居中：FIT 时留黑边，ZOOM 时放大溢出、由本层裁剪
        frame.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        surface.passive()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ 与 PlayerView 对齐：Surface 随窗口挂摘创建/销毁，不因上层覆盖层重建
            surface.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        }
        frame.addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 新 Surface 内容出现前用黑遮罩盖住；首帧渲染后揭开
        shutter.setBackgroundColor(SHUTTER_COLOR)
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

    /** [aspectRatio] = 宽 × 像素宽高比 ÷ 高；null 表示尺寸未知，按容器铺满。 */
    fun setVideoAspectRatio(aspectRatio: Float?) {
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
        var videoAspectRatio: Float? = null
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
            val size = frameSizeFor(measuredWidth, measuredHeight, videoAspectRatio, mode)
            if (size.width != measuredWidth || size.height != measuredHeight) {
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(size.width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(size.height, MeasureSpec.EXACTLY),
                )
            }
        }
    }

    private companion object {
        /** 画面遮罩必须是纯黑，不是设计背景色。 */
        val SHUTTER_COLOR = Color.BLACK
    }
}

private fun View.passive() {
    isFocusable = false
    isClickable = false
}
