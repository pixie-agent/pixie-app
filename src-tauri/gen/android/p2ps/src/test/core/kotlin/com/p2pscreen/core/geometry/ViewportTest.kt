package com.p2pscreen.core.geometry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画面缩放和平移的测试（[Viewport]），以及缩放之后 [CoordinateMapper] 的坐标换算。
 * 没有特别说明时：屏幕 1000x500 px，视频铺满，归一化坐标 = (x / 1000, y / 500)。
 */
class ViewportTest {
    private val eps = 0.01f

    private fun mapper(
        width: Int,
        height: Int,
        videoWidth: Int,
        videoHeight: Int,
        mode: FitMode = FitMode.FIT,
    ): CoordinateMapper = CoordinateMapper().apply {
        fitMode = mode
        setContainerSize(width, height)
        video = VideoSize(videoWidth, videoHeight)
    }

    private fun assertRect(left: Float, top: Float, right: Float, bottom: Float, actual: PixelRect, tol: Float = eps) {
        assertEquals("left", left, actual.left, tol)
        assertEquals("top", top, actual.top, tol)
        assertEquals("right", right, actual.right, tol)
        assertEquals("bottom", bottom, actual.bottom, tol)
    }

    private fun assertPoint(x: Float, y: Float, actual: PixelPoint, tol: Float = eps) {
        assertEquals("x", x, actual.x, tol)
        assertEquals("y", y, actual.y, tol)
    }

    // ------------------------------------------------------------ 捏合

    @Test
    fun `zooming keeps the point under the two fingers where it is`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.zoomTo(2f, NormPoint(0.4f, 0.6f), PixelPoint(300f, 300f))
        assertEquals(2f, m.viewport.zoom, eps)
        assertTrue(m.viewport.isZoomed)
        // 画面 2000x1000，(0.4, 0.6) 这个点在 (300, 300)：左上角在 (-500, -300)
        assertRect(-500f, -300f, 1500f, 700f, m.frame)
        assertPoint(300f, 300f, m.pixels(NormPoint(0.4f, 0.6f)))
        assertEquals(NormPoint(0.4f, 0.6f), m.normalized(300f, 300f))
    }

    @Test
    fun `zoom stays between 1 and 6`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.zoomTo(0.5f, NormPoint(0.2f, 0.2f), PixelPoint(100f, 100f))
        assertEquals(1f, m.viewport.zoom, eps)
        assertFalse(m.viewport.isZoomed)
        assertRect(0f, 0f, 1000f, 500f, m.frame)
        m.viewport.zoomTo(50f, NormPoint.CENTER, PixelPoint(500f, 250f))
        assertEquals(Viewport.MAX_ZOOM, m.viewport.zoom, eps)
        assertRect(-2500f, -1250f, 3500f, 1750f, m.frame)
    }

    @Test
    fun `zooming in near a corner stops at the edge instead of showing black`() {
        val m = mapper(1000, 500, 1000, 500)
        // 想让 (0.05, 0.05) 落在 (150, 100)，但画面的左上角最多贴到容器的左上角。
        m.viewport.zoomTo(2f, NormPoint(0.05f, 0.05f), PixelPoint(150f, 100f))
        assertRect(0f, 0f, 2000f, 1000f, m.frame)
        assertEquals(PixelRect(0f, 0f, 1000f, 500f), m.visible)
        assertEquals(NormPoint(0.075f, 0.1f), m.normalized(150f, 100f))
    }

    @Test
    fun `within the range the picture follows the fingers exactly`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))
        assertEquals(500f, m.viewport.maxPanX(), eps)
        assertEquals(250f, m.viewport.maxPanY(), eps)
        m.viewport.panBy(300f, -200f)
        assertRect(-200f, -450f, 1800f, 550f, m.frame)
        assertEquals(300f, m.viewport.panX, eps)
    }

    @Test
    fun `dragging past the edge moves the picture only part of the way and it springs back on release`() {
        val m = mapper(1000, 500, 1000, 500)
        val vp = m.viewport
        vp.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))
        vp.panBy(700f, 0f) // 超出 200：画面只跟出去 83
        assertRect(83.333f, -250f, 2083.333f, 750f, m.frame)
        assertFalse(vp.isAnimating)
        vp.settle(1000)
        assertTrue(vp.isAnimating)
        assertTrue(vp.step(1000))
        assertRect(83.333f, -250f, 2083.333f, 750f, m.frame)
        assertTrue(vp.step(1110)) // 过了一半：先快后慢，已经回到 10
        assertRect(10.417f, -250f, 2010.417f, 750f, m.frame)
        assertTrue(vp.step(1220)) // 结束：贴到边界
        assertFalse(vp.isAnimating)
        assertRect(0f, -250f, 2000f, 750f, m.frame)
        assertEquals(500f, vp.panX, eps)
        assertFalse(vp.step(1300))
    }

    @Test
    fun `releasing without over-drag starts no animation`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))
        m.viewport.panBy(100f, 0f)
        m.viewport.settle(1000)
        assertFalse(m.viewport.isAnimating)
        assertRect(-400f, -250f, 1600f, 750f, m.frame)
    }

    @Test
    fun `back to fit animates to the base rectangle`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.zoomTo(4f, NormPoint(0.1f, 0.1f), PixelPoint(200f, 150f))
        m.viewport.animateToFit(1000)
        assertTrue(m.viewport.isAnimating)
        assertTrue(m.viewport.step(1100))
        assertTrue(m.viewport.zoom > 1f && m.viewport.zoom < 4f)
        assertTrue(m.viewport.step(1200))
        assertEquals(1f, m.viewport.zoom, eps)
        assertFalse(m.viewport.isAnimating)
        assertRect(0f, 0f, 1000f, 500f, m.frame)
    }

    @Test
    fun `animated zoom keeps the anchor under the fingers the whole way`() {
        val m = mapper(1000, 500, 1000, 500)
        val at = PixelPoint(300f, 300f)
        val anchor = m.normalized(at.x, at.y) // 手指下面那个点
        assertEquals(NormPoint(0.3f, 0.6f), anchor)
        m.viewport.animateZoomTo(2f, anchor, at, 1000)
        assertTrue(m.viewport.isAnimating)
        for (t in longArrayOf(1000, 1030, 1060, 1090, 1120, 1180, 1400)) {
            m.viewport.step(t)
            assertPoint(at.x, at.y, m.pixels(anchor))
        }
        assertEquals(2f, m.viewport.zoom, eps)
        assertFalse(m.viewport.isAnimating)
    }

    @Test
    fun `a new gesture takes over from a running animation`() {
        val m = mapper(1000, 500, 1000, 500)
        m.viewport.animateZoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f), 1000)
        m.viewport.step(1090)
        val half = m.viewport.zoom
        assertTrue(half > 1f && half < 2f)
        m.viewport.finishAnimation() // 手指开始移动：直接停到目标倍数
        assertEquals(2f, m.viewport.zoom, eps)
        assertFalse(m.viewport.isAnimating)
        assertRect(-500f, -250f, 1500f, 750f, m.frame)
    }

    // ------------------------------------------------- 留黑边、横竖屏、窗口变矮
    //
    // 窗口变矮：左上角不变、下面少了一截。分屏，或者 Android 10 及以下弹出输入法时系统缩小窗口。
    // Android 11 及以上键盘不改变容器（控制界面只把工具栏挪到键盘上方），这些用例在那上面用不到。

    @Test
    fun `on an axis where the picture is shorter than the screen it stays centred`() {
        // 竖屏看横屏画面：上下各 750 px 黑边。
        val m = mapper(1000, 2000, 1000, 500)
        assertRect(0f, 750f, 1000f, 1250f, m.frame)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 1000f))
        // 放大 2 倍后 2000x1000：左右可以移动，上下还是比屏幕短。
        assertEquals(500f, m.viewport.maxPanX(), eps)
        assertEquals(0f, m.viewport.maxPanY(), eps)
        m.viewport.panBy(200f, 500f)
        assertRect(-300f, 500f, 1700f, 1500f, m.frame)
        assertEquals(PixelRect(0f, 500f, 1000f, 1500f), m.visible)
    }

    @Test
    fun `rotating keeps the zoom and what is in the middle of the screen`() {
        val m = mapper(2000, 1000, 2000, 1000)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(1000f, 500f))
        m.viewport.panBy(1000f, 500f) // 看画面左上角那四分之一
        assertRect(0f, 0f, 4000f, 2000f, m.frame)
        assertEquals(NormPoint(0.25f, 0.25f), m.normalized(1000f, 500f))
        m.setContainerSize(1000, 2000) // 转成竖屏
        assertEquals(2f, m.viewport.zoom, eps)
        // 竖屏里画面 2000x1000：左右正好和屏幕一样宽，上下比屏幕短。屏幕正中还是画面上原来那一列（x = 0.25），
        // 上下挪不了，所以是画面的上下正中。
        assertRect(0f, 500f, 2000f, 1500f, m.frame)
        assertEquals(NormPoint(0.25f, 0.5f), m.normalized(500f, 1000f))
        m.setContainerSize(2000, 1000) // 转回横屏：还是看着左边这一半，上下是正中的那一部分
        assertEquals(2f, m.viewport.zoom, eps)
        assertRect(0f, -500f, 4000f, 1500f, m.frame)
        assertEquals(NormPoint(0.25f, 0.5f), m.normalized(1000f, 500f))
    }

    @Test
    fun `a window that gets shorter leaves the picture where it is on screen`() {
        val m = mapper(2000, 1000, 2000, 1000)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(1000f, 500f))
        m.viewport.panBy(600f, 0f)
        assertRect(-400f, -500f, 3600f, 1500f, m.frame)
        m.setContainerSize(2000, 600) // 下面少掉 400 px，容器左上角不变
        // 屏幕上的位置和大小都没变。「适应屏幕」的那块从 2000x1000 变成 1200x600，倍数按比例折算。
        assertRect(-400f, -500f, 3600f, 1500f, m.frame)
        assertEquals(2f * 2000f / 1200f, m.viewport.zoom, 0.001f)
        assertEquals(NormPoint(0.25f, 0.375f), m.normalized(600f, 250f))
        m.setContainerSize(2000, 1000) // 窗口回到原来的大小
        assertEquals(2f, m.viewport.zoom, eps)
        assertRect(-400f, -500f, 3600f, 1500f, m.frame)
    }

    @Test
    fun `on an axis where the picture is shorter than the shortened window it is centred there`() {
        val m = mapper(1000, 2000, 1000, 500) // 竖屏：适应屏幕 1000x500，上下留黑边
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 1000f))
        assertRect(-500f, 500f, 1500f, 1500f, m.frame)
        m.setContainerSize(1000, 1200) // 下面少掉 800 px
        // 画面 2000x1000 比变矮之后的窗口（1000x1200）还矮 200 px：上下没法原样保留，在这一轴上居中。
        // 左右照旧贴住窗口两边，倍数不变（适应屏幕的那块还是 1000x500）。
        assertEquals(2f, m.viewport.zoom, eps)
        assertRect(-500f, 100f, 1500f, 1100f, m.frame)
        assertEquals(NormPoint(0.5f, 0f), m.normalized(500f, 100f)) // 画面的上边缘挪到了 y = 100
    }

    @Test
    fun `in a shorter window the zoomed picture still cannot leave the visible area`() {
        val m = mapper(2000, 1000, 2000, 1000)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(1000f, 500f))
        m.setContainerSize(2000, 600)
        assertEquals(1000f, m.viewport.maxPanX(), eps)
        assertEquals(700f, m.viewport.maxPanY(), eps)
        m.viewport.panBy(5000f, 5000f)
        m.viewport.settle(1000)
        m.viewport.step(1300)
        // 画面 4000x2000 的右下角贴住容器的右下角
        assertRect(0f, 0f, 4000f, 2000f, m.frame)
        assertEquals(PixelRect(0f, 0f, 2000f, 600f), m.visible)
    }

    @Test
    fun `at 1x a shorter window just makes the picture fit the smaller area`() {
        val m = mapper(2000, 1000, 2000, 1000)
        m.setContainerSize(2000, 600)
        assertEquals(1f, m.viewport.zoom, eps)
        assertRect(400f, 0f, 1600f, 600f, m.frame)
        m.setContainerSize(2000, 1000)
        assertRect(0f, 0f, 2000f, 1000f, m.frame)
    }

    @Test
    fun `a change of video resolution leaves the view alone`() {
        val m = mapper(2000, 1000, 1920, 1080)
        m.viewport.zoomTo(3f, NormPoint(0.3f, 0.4f), PixelPoint(700f, 400f))
        val before = m.frame
        val zoom = m.viewport.zoom
        m.video = VideoSize(1280, 720) // 画质变化：宽高比不变
        assertRect(before.left, before.top, before.right, before.bottom, m.frame)
        assertEquals(zoom, m.viewport.zoom)
    }

    @Test
    fun `a change of aspect keeps the zoom and recentres`() {
        val m = mapper(2000, 1000, 2000, 1000)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(1000f, 500f))
        m.viewport.panBy(1000f, 0f) // 看左半边，屏幕正中是画面的 (0.25, 0.5)
        assertRect(0f, -500f, 4000f, 1500f, m.frame)
        m.video = VideoSize(1000, 1000) // 换成正方形的画面：基础矩形变成中间 1000x1000
        assertEquals(2f, m.viewport.zoom, eps)
        // 画面 2000x2000 正好和屏幕一样宽，左右挪不了，上下还是原来的位置
        assertRect(0f, -500f, 2000f, 1500f, m.frame)
        assertEquals(NormPoint(0.5f, 0.5f), m.normalized(1000f, 500f))
    }

    @Test
    fun `switching the fit mode keeps the zoom relative to the new layout`() {
        val m = mapper(1000, 2000, 1000, 500)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 1000f))
        assertRect(-500f, 500f, 1500f, 1500f, m.frame)
        m.fitMode = FitMode.STRETCH
        assertEquals(2f, m.viewport.zoom, eps)
        assertRect(-500f, -1000f, 1500f, 3000f, m.frame)
        m.fitMode = FitMode.CROP
        assertEquals(2f, m.viewport.zoom, eps)
        // 裁剪：基础矩形是 4000x2000，放大 2 倍是 8000x4000，屏幕正中还是画面的正中
        assertRect(-3500f, -1000f, 4500f, 3000f, m.frame)
    }

    // ------------------------------------------------------------ 缩放之后的坐标换算

    @Test
    fun `touch coordinates after zooming account for black bars and panning`() {
        val m = mapper(1000, 2000, 2000, 1000) // 画面 1000x500，上下各 750 px 黑边
        m.viewport.zoomTo(3f, NormPoint.CENTER, PixelPoint(500f, 1000f)) // 3000x1500
        m.viewport.panBy(1000f, 0f) // 挪到左边缘
        assertRect(0f, 250f, 3000f, 1750f, m.frame)
        assertEquals(NormPoint(500f / 3000f, 0.5f), m.normalized(500f, 1000f))
        assertEquals(NormPoint(1f / 6f, 1f / 3f), m.normalized(500f, 750f))
        // 上下黑边里的点被截到画面边缘
        assertEquals(NormPoint(0.2f, 0f), m.normalized(600f, 100f))
        assertEquals(NormPoint(0.2f, 1f), m.normalized(600f, 1900f))
        assertPoint(900f, 1000f, m.pixels(NormPoint(0.3f, 0.5f)))
        assertTrue(m.hitsVideo(500f, 1000f, 0f))
        assertFalse(m.hitsVideo(500f, 100f, 0f))
        // 放大之后每像素对应的点数变小：滚动和相对移动按它换算，内容还是跟着手指走
        assertEquals(1920f / 3000f, m.pointsPerPixelX, eps)
        assertEquals(1080f / 1500f, m.pointsPerPixelY, eps)
    }

    @Test
    fun `points per pixel shrink with the zoom so a drag moves the host pointer one to one`() {
        val m = mapper(800, 450, 1920, 1080)
        m.setHostDisplay(1440, 900)
        m.viewport.zoomTo(2.5f, NormPoint.CENTER, PixelPoint(400f, 225f))
        assertEquals(1440f / 2000f, m.pointsPerPixelX, eps)
        assertEquals(900f / 1125f, m.pointsPerPixelY, eps)
    }

    // ------------------------------------------------------------ 渲染控件的摆放

    @Test
    fun `the renderer keeps source resolution when zoomed and does not move with the fingers`() {
        val m = mapper(1080, 2400, 1920, 1080)
        // 竖屏：画面 1080x607.5。渲染控件按视频原始分辨率摆放（1920x1080），超出屏幕两边各 420 px。
        assertEquals(1920f / 1080f, m.layoutScale, eps)
        assertRect(-420f, 660f, 1500f, 1740f, m.layoutFrame, 1f)
        val layout = m.layoutFrame
        m.viewport.zoomTo(6f, NormPoint(0.2f, 0.3f), PixelPoint(300f, 1200f))
        assertEquals(layout, m.layoutFrame)
        m.viewport.panBy(-1000f, 1000f)
        assertEquals(layout, m.layoutFrame)
        m.fitMode = FitMode.CROP
        assertEquals(layout, m.layoutFrame)
        m.fitMode = FitMode.STRETCH
        assertEquals(layout, m.layoutFrame)
    }

    @Test
    fun `the renderer is not enlarged past the video resolution or past 1920x1080`() {
        // 视频分辨率比「适应屏幕」还低：不放大
        val small = mapper(1080, 2400, 800, 450)
        assertEquals(1f, small.layoutScale, eps)
        assertRect(0f, 896f, 1080f, 1504f, small.layoutFrame, 1f)
        // 4K 视频：总像素不超过 1920x1080
        val big = mapper(2400, 1080, 3840, 2160)
        assertEquals(1f, big.layoutScale, eps)
        assertRect(240f, 0f, 2160f, 1080f, big.layoutFrame, 1f)
        // 很小的窗口放 4K 视频：最多放大 6 倍
        val tiny = mapper(240, 135, 3840, 2160)
        assertEquals(Viewport.MAX_ZOOM, tiny.layoutScale, eps)
        assertRect(-600f, -337f, 840f, 473f, tiny.layoutFrame, 1f)
    }

    @Test
    fun `without a video there is nothing to lay out`() {
        val m = CoordinateMapper()
        m.setContainerSize(1000, 500)
        assertEquals(PixelRect.EMPTY, m.frame)
        assertEquals(PixelRect.EMPTY, m.layoutFrame)
        assertEquals(PixelRect.EMPTY, m.visible)
        m.viewport.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))
        assertEquals(1f, m.viewport.zoom, eps)
        m.viewport.animateToFit(1000)
        assertFalse(m.viewport.isAnimating)
    }
}
