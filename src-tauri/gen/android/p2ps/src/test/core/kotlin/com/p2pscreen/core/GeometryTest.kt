package com.p2pscreen.core

import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.geometry.FitMode
import com.p2pscreen.core.geometry.NormPoint
import com.p2pscreen.core.geometry.PixelRect
import com.p2pscreen.core.geometry.VideoLayout
import com.p2pscreen.core.geometry.VideoSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    private val eps = 0.001f

    // ------------------------------------------------------------ VideoLayout

    @Test
    fun `16x9 video in a portrait phone is letterboxed top and bottom`() {
        val r = VideoLayout.frame(1080, 2400, VideoSize(1920, 1080))
        assertEquals(0f, r.left, eps)
        assertEquals(1080f, r.right, eps)
        assertEquals(607.5f, r.height, eps)
        assertEquals((2400 - 607.5f) / 2, r.top, eps)
        assertEquals((2400 + 607.5f) / 2, r.bottom, eps)
    }

    @Test
    fun `16x9 video in a landscape phone fills the height and is centered`() {
        val r = VideoLayout.frame(2400, 1080, VideoSize(1920, 1080))
        assertEquals(1920f, r.width, eps)
        assertEquals(1080f, r.height, eps)
        assertEquals(240f, r.left, eps)
        assertEquals(2160f, r.right, eps)
        assertEquals(0f, r.top, eps)
    }

    @Test
    fun `video exactly matching the container has no black bars`() {
        val r = VideoLayout.frame(1080, 1920, VideoSize(1080, 1920))
        assertEquals(PixelRect(0f, 0f, 1080f, 1920f), r)
    }

    @Test
    fun `rotated video uses the rotated dimensions`() {
        val r = VideoLayout.frame(1080, 1920, VideoSize(1920, 1080, rotationDegrees = 90))
        assertEquals(PixelRect(0f, 0f, 1080f, 1920f), r)
        val r180 = VideoLayout.frame(1080, 1920, VideoSize(1920, 1080, rotationDegrees = 180))
        assertEquals(1080f, r180.width, eps)
    }

    @Test
    fun `stretch fills the container`() {
        val r = VideoLayout.frame(1080, 2400, VideoSize(1920, 1080), FitMode.STRETCH)
        assertEquals(PixelRect(0f, 0f, 1080f, 2400f), r)
    }

    @Test
    fun `crop fills the container and overflows on one axis`() {
        val r = VideoLayout.frame(1080, 2400, VideoSize(1920, 1080), FitMode.CROP)
        assertEquals(2400f * 16 / 9, r.width, eps)
        assertEquals(2400f, r.height, eps)
        assertEquals(-r.width / 2 + 540, r.left, eps)
    }

    @Test
    fun `unknown video or empty container yields an empty rect`() {
        assertEquals(PixelRect.EMPTY, VideoLayout.frame(1080, 2400, VideoSize.UNKNOWN))
        assertEquals(PixelRect.EMPTY, VideoLayout.frame(0, 2400, VideoSize(1920, 1080)))
        assertEquals(PixelRect.EMPTY, VideoLayout.frame(1080, 0, VideoSize(1920, 1080)))
        assertTrue(VideoSize.UNKNOWN.aspectRatio == 0f)
    }

    // ------------------------------------------------------------ CoordinateMapper

    private fun fullScreenMapper(): CoordinateMapper = CoordinateMapper().apply {
        setContainerSize(1000, 500)
        video = VideoSize(2000, 1000)
    }

    @Test
    fun `mapper is invalid until a frame is known`() {
        val m = CoordinateMapper()
        m.setContainerSize(1000, 500)
        assertFalse(m.isValid)
        assertEquals(PixelRect.EMPTY, m.frame)
        m.video = VideoSize(2000, 1000)
        assertTrue(m.isValid)
        assertEquals(PixelRect(0f, 0f, 1000f, 500f), m.frame)
    }

    @Test
    fun `normalized coordinates cover the whole video from corner to corner`() {
        val m = fullScreenMapper()
        assertEquals(NormPoint(0f, 0f), m.normalized(0f, 0f))
        assertEquals(NormPoint(1f, 1f), m.normalized(1000f, 500f))
        assertEquals(NormPoint(0.25f, 0.75f), m.normalized(250f, 375f))
    }

    @Test
    fun `coordinates outside the video are clamped to the edge`() {
        val m = fullScreenMapper()
        assertEquals(NormPoint(0f, 0.5f), m.normalized(-500f, 250f))
        assertEquals(NormPoint(1f, 1f), m.normalized(5000f, 9000f))
    }

    @Test
    fun `touch inside black bars maps correctly after the frame moves`() {
        val m = CoordinateMapper().apply {
            setContainerSize(1000, 1000)
            video = VideoSize(2000, 1000)
        }
        // 1000x500 的画面在 1000x1000 的窗口里垂直居中：上下各 250 px 黑边。
        assertEquals(PixelRect(0f, 250f, 1000f, 750f), m.frame)
        assertEquals(NormPoint(0.5f, 0f), m.normalized(500f, 250f))
        assertEquals(NormPoint(0.5f, 1f), m.normalized(500f, 750f))
        // 黑边里的点被截断到边缘。
        assertEquals(NormPoint(0.5f, 0f), m.normalized(500f, 100f))
        // 旋转屏幕后：画面中心的归一化坐标不变，对应的像素位置变了。
        assertEquals(com.p2pscreen.core.geometry.PixelPoint(500f, 500f), m.pixels(NormPoint(0.5f, 0.5f)))
        m.setContainerSize(1000, 500)
        assertEquals(PixelRect(0f, 0f, 1000f, 500f), m.frame)
        assertEquals(com.p2pscreen.core.geometry.PixelPoint(500f, 250f), m.pixels(NormPoint(0.5f, 0.5f)))
        assertEquals(NormPoint(0.5f, 0.5f), m.normalized(500f, 250f))
    }

    @Test
    fun `hit test allows a tolerance outside the frame`() {
        val m = CoordinateMapper().apply {
            setContainerSize(1000, 1000)
            video = VideoSize(2000, 1000)
        }
        assertTrue(m.hitsVideo(500f, 250f, 0f))
        assertTrue(m.hitsVideo(500f, 240f, 12f))
        assertFalse(m.hitsVideo(500f, 200f, 12f))
        assertFalse(m.hitsVideo(-30f, 500f, 12f))
    }

    @Test
    fun `points per pixel uses the host display size from paired message`() {
        val m = CoordinateMapper().apply {
            setContainerSize(800, 450)
            video = VideoSize(1920, 1080)
        }
        // 未知显示器尺寸：按 1920x1080 估计。
        assertEquals(2.4f, m.pointsPerPixelX, eps)
        assertEquals(2.4f, m.pointsPerPixelY, eps)
        // Retina 笔记本：1440x900 点的画面铺满 800x450 px。
        m.setHostDisplay(1440, 900)
        assertEquals(1.8f, m.pointsPerPixelX, eps)
        assertEquals(2.0f, m.pointsPerPixelY, eps)
    }
}
