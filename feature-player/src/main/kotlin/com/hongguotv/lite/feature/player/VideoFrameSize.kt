package com.hongguotv.lite.feature.player

import com.hongguotv.core.model.FrameMode
import kotlin.math.abs

/** 画面区域的测量尺寸。 */
internal data class FrameSize(val width: Int, val height: Int)

/**
 * 按画面模式算视频区域在容器里的尺寸。
 *
 * 规则对齐 media3-ui 的 `AspectRatioFrameLayout`（只保留本工程用到的 FIT / ZOOM / FILL）：
 * - 宽高未知（[videoAspectRatio] <= 0）或容器尺寸非法时铺满容器；
 * - 与容器比例相差 1% 以内也按铺满处理，避免像素取整引起的反复重排；
 * - FIT 完整显示（留黑边）；ZOOM 等比放大裁切；FILL 直接拉伸铺满。
 */
internal fun fitFrameSize(
    containerWidth: Int,
    containerHeight: Int,
    videoAspectRatio: Float,
    mode: FrameMode,
): FrameSize {
    val full = FrameSize(containerWidth, containerHeight)
    if (videoAspectRatio <= 0f || containerWidth <= 0 || containerHeight <= 0) return full
    val containerAspect = containerWidth.toFloat() / containerHeight
    val delta = videoAspectRatio / containerAspect - 1f
    if (abs(delta) <= ASPECT_TOLERANCE) return full
    return when (mode) {
        FrameMode.FILL -> full
        FrameMode.FIT -> if (delta > 0f) {
            FrameSize(containerWidth, (containerWidth / videoAspectRatio).toInt())
        } else {
            FrameSize((containerHeight * videoAspectRatio).toInt(), containerHeight)
        }
        FrameMode.ZOOM -> if (delta > 0f) {
            FrameSize((containerHeight * videoAspectRatio).toInt(), containerHeight)
        } else {
            FrameSize(containerWidth, (containerWidth / videoAspectRatio).toInt())
        }
    }
}

private const val ASPECT_TOLERANCE = 0.01f
