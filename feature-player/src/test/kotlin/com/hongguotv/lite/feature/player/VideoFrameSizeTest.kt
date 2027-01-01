package com.hongguotv.lite.feature.player

import com.hongguotv.core.model.FrameMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 画面区域尺寸的纯算术：三档模式在宽/窄两种视频下的取值，
 * 以及未知尺寸、非法容器与 1% 容差三条兜底。
 */
class VideoFrameSizeTest {

    private val wide = 16f / 9f
    private val narrow = 4f / 3f

    @Test
    fun fitShowsTheWholeWideVideoWithBarsTopAndBottom() {
        // 4:3 容器放 16:9 视频：宽度占满，上下留黑
        assertEquals(FrameSize(960, 540), fitFrameSize(960, 720, wide, FrameMode.FIT))
    }

    @Test
    fun fitShowsTheWholeNarrowVideoWithBarsLeftAndRight() {
        // 16:9 容器放 4:3 视频：高度占满，左右留黑
        assertEquals(FrameSize(960, 720), fitFrameSize(1280, 720, narrow, FrameMode.FIT))
    }

    @Test
    fun zoomFillsTheContainerAndCropsTheOverflow() {
        // 4:3 容器放 16:9：高度占满，宽度溢出被裁剪
        assertEquals(FrameSize(1280, 720), fitFrameSize(960, 720, wide, FrameMode.ZOOM))
        // 16:9 容器放 4:3：宽度占满，高度溢出被裁剪
        assertEquals(FrameSize(1280, 960), fitFrameSize(1280, 720, narrow, FrameMode.ZOOM))
    }

    @Test
    fun fillAlwaysUsesTheWholeContainer() {
        assertEquals(FrameSize(960, 720), fitFrameSize(960, 720, wide, FrameMode.FILL))
        assertEquals(FrameSize(1280, 720), fitFrameSize(1280, 720, narrow, FrameMode.FILL))
    }

    @Test
    fun matchingAspectKeepsTheContainerInEveryMode() {
        for (mode in FrameMode.entries) {
            assertEquals(FrameSize(1280, 720), fitFrameSize(1280, 720, wide, mode))
            assertEquals(FrameSize(960, 720), fitFrameSize(960, 720, narrow, mode))
        }
    }

    @Test
    fun aspectWithinOnePercentIsTreatedAsMatching() {
        // 1280x720 容器（1.77778）配 1.79 的视频：差 0.9%，不重排
        for (mode in FrameMode.entries) {
            assertEquals(FrameSize(1280, 720), fitFrameSize(1280, 720, 1.79f, mode))
        }
    }

    @Test
    fun unknownVideoAspectFallsBackToTheContainer() {
        for (mode in FrameMode.entries) {
            assertEquals(FrameSize(1280, 720), fitFrameSize(1280, 720, 0f, mode))
        }
    }

    @Test
    fun invalidContainerFallsBackToItself() {
        assertEquals(FrameSize(0, 720), fitFrameSize(0, 720, wide, FrameMode.FIT))
        assertEquals(FrameSize(1280, 0), fitFrameSize(1280, 0, wide, FrameMode.ZOOM))
    }
}
