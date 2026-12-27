package com.p2pscreen.core

import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.geometry.FitMode
import com.p2pscreen.core.geometry.NormPoint
import com.p2pscreen.core.geometry.PixelPoint
import com.p2pscreen.core.geometry.PixelRect
import com.p2pscreen.core.geometry.VideoSize
import com.p2pscreen.core.gesture.GestureConfig
import com.p2pscreen.core.gesture.TouchGestureProcessor
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.input.InputEvent
import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.input.ScrollPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * 画面缩放和平移相关的手势：捏合、放大后双指拖动、双指按住切换，以及它们和双指轻点、双指滚动之间的区分；
 * 缩放之后各个手势的落点；触控板模式。
 *
 * 屏幕是 1000x500 px，视频铺满，宿主显示器是 1000x500 点。没特别说明时：拖动阈值 10 px，捏合阈值 20 px，
 * 双指按住 300 ms。两根手指默认按在 (300, 250) 和 (700, 250)。
 */
class ZoomGestureTest {
    private val eps = 0.001f
    private val events = ArrayList<InputEvent>()
    private var holds = 0
    private val cursorMoves = ArrayList<NormPoint>()
    private lateinit var mapper: CoordinateMapper
    private lateinit var g: TouchGestureProcessor

    private var t = 1000L
    private var fa = 0f to 0f
    private var fb = 0f to 0f

    private val vp get() = mapper.viewport
    private val zoom get() = vp.zoom
    private val centroid get() = (fa.first + fb.first) / 2f to (fa.second + fb.second) / 2f
    private val spread get() = hypot(fb.first - fa.first, fb.second - fa.second)
    private val scrolls get() = events.filterIsInstance<InputEvent.Scroll>()
    private val clicks get() = events.filterIsInstance<InputEvent.Click>()

    @Before
    fun setUp() {
        mapper = CoordinateMapper().apply {
            setContainerSize(1000, 500)
            video = VideoSize(1000, 500)
            setHostDisplay(1000, 500)
        }
        newProcessor()
    }

    private fun newProcessor(
        mode: TouchMode = TouchMode.ABSOLUTE,
        pinchSlop: Float = 20f,
        configure: (GestureConfig) -> GestureConfig = { it },
    ) {
        g = TouchGestureProcessor(
            mapper,
            emit = { events += it },
            hooks = object : TouchGestureProcessor.Hooks {
                override fun onTwoFingerHold() {
                    holds++
                }

                override fun onCursorMoved(x: Float, y: Float) {
                    cursorMoves += NormPoint(x, y)
                }
            },
            initialConfig = configure(GestureConfig(mode = mode, pinchSlopPx = pinchSlop)),
        )
    }

    // ------------------------------------------------------------------ 工具

    private fun assertRect(left: Float, top: Float, right: Float, bottom: Float, actual: PixelRect) {
        assertEquals("left", left, actual.left, eps)
        assertEquals("top", top, actual.top, eps)
        assertEquals("right", right, actual.right, eps)
        assertEquals("bottom", bottom, actual.bottom, eps)
    }

    /** 画面盖住整个屏幕（放大之后不会被拖出可视范围）。 */
    private fun assertCoversScreen() {
        val f = vp.frame
        assertTrue("frame $f must cover the screen", f.left <= eps && f.top <= eps && f.right >= 1000f - eps && f.bottom >= 500f - eps)
    }

    private fun assertPoint(x: Float, y: Float, actual: PixelPoint) {
        assertEquals("x", x, actual.x, 0.01f)
        assertEquals("y", y, actual.y, 0.01f)
    }

    private fun fingers(a: Pair<Float, Float> = 300f to 250f, b: Pair<Float, Float> = 700f to 250f) {
        fa = a
        fb = b
        g.pointerDown(1, a.first, a.second, t)
        t += 10
        g.pointerDown(2, b.first, b.second, t)
        t += 10
    }

    /**
     * 两根手指匀速挪到新位置：每根每步不超过 [step] px，每步是一次触摸上报（两根手指先后送来，
     * 送完算一步），每步 8 ms。
     */
    private fun moveTo(a: Pair<Float, Float>, b: Pair<Float, Float>, step: Float = 8f) {
        val startA = fa
        val startB = fb
        val steps = maxOf(
            2,
            ceil(maxOf(hypot(a.first - startA.first, a.second - startA.second), hypot(b.first - startB.first, b.second - startB.second)) / step).toInt(),
        )
        for (i in 1..steps) {
            val k = i / steps.toFloat()
            fa = startA.first + (a.first - startA.first) * k to startA.second + (a.second - startA.second) * k
            fb = startB.first + (b.first - startB.first) * k to startB.second + (b.second - startB.second) * k
            t += 8
            report()
        }
    }

    /** 一次触摸上报：两根手指现在的位置先后送来，然后这次上报结束。 */
    private fun report() {
        g.pointerMove(1, fa.first, fa.second, t)
        g.pointerMove(2, fb.first, fb.second, t)
        g.batchEnd(t)
    }

    private fun lift() {
        g.pointerUp(1, fa.first, fa.second, t)
        t += 10
        g.pointerUp(2, fb.first, fb.second, t)
        t += 10
    }

    /**
     * 两指对称地一点点张开，直到捏合被认出来。返回认出来那一刻两指中点下面那个画面上的点，
     * 之后它应该一直留在中点下面。
     */
    private fun beginPinch(): NormPoint {
        var steps = 0
        while (!g.isTransforming) {
            fa = fa.first - 2f to fa.second
            fb = fb.first + 2f to fb.second
            t += 8
            report()
            assertFalse("pinch was not recognised", ++steps > 30)
        }
        return mapper.normalized(centroid.first, centroid.second)
    }

    /** 每帧 16 ms 推进到所有动画结束。 */
    private fun runFrames() {
        var frames = 0
        while (g.tick(t)) {
            t += 16
            assertFalse("animation did not finish", ++frames > 200)
        }
    }

    /** 双指按住，一直走到切换倍数的动画结束。 */
    private fun holdAndSettle() {
        t += 300
        g.tick(t)
        runFrames()
    }

    /** 不经过手势，直接放大到 2 倍（画面 2000x1000，居中）。 */
    private fun zoomedIn() = vp.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))

    private fun tap(id: Int, x: Float, y: Float) {
        g.pointerDown(id, x, y, t)
        t += 80
        g.pointerUp(id, x, y, t)
        t += 400 // 离下一次点按足够远，不会算成连击
    }

    private fun lastClickNorm() = clicks.last().let { NormPoint(it.x, it.y) }

    private fun scrollDx() = scrolls.filter { it.dx != 0f }.sumOf { it.dx.toDouble() }.toFloat()

    // ------------------------------------------------------------------ 捏合

    @Test
    fun `pinching out zooms in around the midpoint and sends nothing to the host`() {
        fingers()
        val anchor = beginPinch()
        val s0 = spread
        val z0 = zoom
        moveTo(200f to 250f, 800f to 250f) // 间距 600
        assertEquals(z0 * 600f / s0, zoom, eps)
        assertTrue("$zoom", zoom > 1.4f && zoom < 1.5f)
        assertCoversScreen()
        assertEquals(0.5f, anchor.x, 0.002f) // 两指对称张开：中点没动
        // 两指中点 (500, 250) 下面一直是画面正中
        assertPoint(500f, 250f, mapper.pixels(anchor))
        assertEquals(0.5f, mapper.normalized(500f, 250f).x, 0.002f)
        assertEquals(0.5f, mapper.normalized(500f, 250f).y, 0.002f)
        lift()
        assertTrue("no scroll, click or move expected: $events", events.isEmpty())
        assertFalse(vp.isAnimating)
    }

    @Test
    fun `pinching in zooms back out to fit`() {
        fingers()
        beginPinch()
        moveTo(200f to 250f, 800f to 250f)
        val zoomed = zoom
        moveTo(250f to 250f, 750f to 250f) // 收回一部分
        assertTrue("$zoom", zoom > 1f && zoom < zoomed)
        moveTo(490f to 250f, 510f to 250f) // 几乎合拢
        assertEquals(1f, zoom, eps)
        assertEquals(mapper.baseFrame, vp.frame)
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `zooming starts from where the fingers are, without a jump`() {
        fingers(450f to 250f, 550f to 250f) // 间距 100
        // 第一次上报：两指各挪 8，间距变 16，还不到阈值。
        g.pointerMove(1, 442f, 250f, t)
        g.pointerMove(2, 558f, 250f, t)
        g.batchEnd(t)
        assertEquals(1f, zoom, eps)
        // 第二次上报：各再挪 8，间距变 32，认出捏合。倍数不变，从这次上报结束时两指的位置（间距 132）起算。
        g.pointerMove(1, 434f, 250f, t)
        g.pointerMove(2, 566f, 250f, t)
        g.batchEnd(t)
        assertEquals(1f, zoom, eps)
        assertEquals(mapper.baseFrame, vp.frame)
        // 之后倍数 = 起算倍数 × 间距比例，连续变化
        g.pointerMove(1, 400f, 250f, t)
        g.pointerMove(2, 600f, 250f, t)
        g.batchEnd(t)
        assertEquals(200f / 132f, zoom, eps)
        // 认出捏合时两指中点 (500, 250) 下面那个画面上的点（正中）还在中点
        assertPoint(500f, 250f, mapper.pixels(NormPoint(0.5f, 0.5f)))
    }

    @Test
    fun `a report is applied once, after both fingers have been delivered`() {
        fingers()
        beginPinch()
        val base = zoom
        val before = vp.frame
        val baseSpread = spread
        // 一次上报里第一根手指先送到：另一根的位置还是上一次的，这时候间距和中点都是错的，不能拿来算。
        fa = fa.first - 20f to fa.second
        t += 8
        g.pointerMove(1, fa.first, fa.second, t)
        assertEquals(base, zoom, eps)
        assertEquals(before, vp.frame)
        // 第二根送到、这次上报结束：按两根手指现在的位置算一步。
        fb = fb.first + 20f to fb.second
        g.pointerMove(2, fb.first, fb.second, t)
        g.batchEnd(t)
        assertEquals(base * (baseSpread + 40f) / baseSpread, zoom, eps)
        assertPoint(500f, 250f, mapper.pixels(NormPoint(0.5f, 0.5f)))
        // 再来一次上报：倍数跟着间距走，中点下面还是同一个点。
        fa = fa.first - 30f to fa.second
        fb = fb.first + 30f to fa.second + 20f // 中点挪到 (500, 260)
        g.pointerMove(1, fa.first, fa.second, t)
        g.pointerMove(2, fb.first, fb.second, t)
        g.batchEnd(t)
        assertEquals(base * (baseSpread + 100f) / baseSpread, zoom, eps)
        assertPoint(500f, 260f, mapper.pixels(NormPoint(0.5f, 0.5f)))
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `the point under the midpoint stays there when pinching off centre`() {
        fingers(400f to 200f, 500f to 300f) // 中点 (450, 250)
        val anchor = beginPinch()
        assertEquals(0.45f, anchor.x, 0.01f)
        assertEquals(0.5f, anchor.y, 0.01f)
        moveTo(300f to 100f, 600f to 400f) // 间距 141 -> 424，中点没动
        assertTrue("$zoom", zoom > 2.4f && zoom < 2.9f)
        assertPoint(450f, 250f, mapper.pixels(anchor))
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `pinching stops at 6x`() {
        fingers(400f to 250f, 600f to 250f)
        beginPinch()
        moveTo(-1000f to 250f, 2000f to 250f)
        assertEquals(6f, zoom, eps)
        assertCoversScreen()
    }

    @Test
    fun `pinching in and moving at the same time zooms around the moving midpoint`() {
        fingers()
        val anchor = beginPinch()
        moveTo(100f to 150f, 700f to 350f) // 张开，同时中点挪到 (400, 250)
        val z = zoom
        assertPoint(400f, 250f, mapper.pixels(anchor))
        moveTo(400f to 250f, 1000f to 450f) // 两指的相对位置不变，一起挪 (+300, +100)
        assertEquals(z, zoom, eps)
        assertPoint(700f, 350f, mapper.pixels(anchor))
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `dragging both fingers to the edge while pinching stops at the edge`() {
        fingers()
        beginPinch()
        moveTo(2500f to 250f, 3000f to 250f) // 一路拖出屏幕
        assertCoversScreen()
        assertTrue("${vp.frame.left}", vp.frame.left >= -eps && vp.frame.left < 1f)
        assertEquals(PixelRect(0f, 0f, 1000f, 500f), mapper.visible)
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a long pinch is not a hold`() {
        fingers()
        beginPinch()
        moveTo(200f to 250f, 800f to 250f)
        t += 1000
        g.tick(t)
        assertEquals(0, holds)
    }

    @Test
    fun `pinching works in trackpad mode too`() {
        newProcessor(TouchMode.TRACKPAD)
        fingers()
        val anchor = beginPinch()
        moveTo(200f to 250f, 800f to 250f)
        assertPoint(500f, 250f, mapper.pixels(anchor))
        moveTo(300f to 250f, 900f to 250f) // 两指一起向右挪 100
        assertPoint(600f, 250f, mapper.pixels(anchor))
        lift()
        assertTrue("two fingers never move the trackpad pointer: $events", events.isEmpty())
    }

    // ------------------------------------------------------------------ 移动画面

    @Test
    fun `dragging with two fingers when zoomed moves the picture and sends nothing to the host`() {
        zoomedIn()
        fingers()
        moveTo(400f to 300f, 800f to 300f) // 两指一起挪 (+100, +50)
        assertEquals(2f, zoom, eps)
        assertRect(-400f, -200f, 1600f, 800f, vp.frame)
        lift()
        assertTrue("no scroll, click or move expected: $events", events.isEmpty())
        assertFalse(vp.isAnimating)
    }

    @Test
    fun `dragging past the edge moves the picture only part of the way and it springs back on release`() {
        zoomedIn()
        fingers()
        moveTo(1200f to 250f, 1600f to 250f) // 向右挪 900，能挪的只有 500
        assertEquals(2f, zoom, eps)
        assertTrue("dragged ${vp.frame.left}, expected part of the 400 px overshoot", vp.frame.left > 100f && vp.frame.left < 200f)
        assertTrue(events.isEmpty())
        lift()
        assertTrue("spring-back should be running", vp.isAnimating)
        assertTrue(g.needsTick)
        runFrames()
        assertFalse(vp.isAnimating)
        assertRect(0f, -250f, 2000f, 750f, vp.frame)
        assertCoversScreen()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `the picture does not move on an axis where it is shorter than the screen`() {
        mapper.setContainerSize(1000, 2000) // 竖屏：画面 1000x500 居中，上下黑边
        vp.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 1000f)) // 2000x1000
        fingers(300f to 1000f, 700f to 1000f)
        moveTo(400f to 1500f, 800f to 1500f) // 向右 100、向下 500
        assertRect(-400f, 500f, 1600f, 1500f, vp.frame)
        lift()
        assertFalse(vp.isAnimating)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `two-finger drag at 1x is still a scroll`() {
        fingers()
        moveTo(400f to 250f, 800f to 250f)
        assertEquals(1f, zoom, eps)
        assertEquals(mapper.baseFrame, vp.frame)
        lift()
        assertEquals(100f, scrollDx(), eps)
        assertTrue(scrolls.all { it.dy == 0f })
        assertEquals(ScrollPhase.BEGIN, scrolls.first().phase)
        assertEquals(ScrollPhase.END, scrolls.last().phase)
    }

    @Test
    fun `two-finger drag down at 1x is still a scroll`() {
        fingers(300f to 200f, 700f to 300f) // 两指斜着排
        moveTo(300f to 300f, 700f to 400f, step = 2f) // 一起往下 100
        assertEquals(1f, zoom, eps)
        lift()
        assertEquals(100f, scrolls.sumOf { it.dy.toDouble() }.toFloat(), eps)
        assertTrue(scrolls.all { it.dx == 0f })
    }

    @Test
    fun `with pan turned off a two-finger drag scrolls even when zoomed`() {
        newProcessor(configure = { it.copy(panWhenZoomed = false) })
        zoomedIn()
        fingers()
        moveTo(400f to 250f, 800f to 250f)
        assertEquals(2f, zoom, eps)
        assertRect(-500f, -250f, 1500f, 750f, vp.frame)
        lift()
        // 放大 2 倍后 2 px = 1 点：手指挪 100 px，内容跟着挪 100 px（50 点）
        assertEquals(50f, scrollDx(), eps)
    }

    @Test
    fun `a pan does not turn into a pinch`() {
        zoomedIn()
        fingers()
        moveTo(400f to 250f, 800f to 250f) // 移动画面
        val moved = vp.frame
        moveTo(300f to 250f, 900f to 250f) // 接着张开：还是移动画面，不缩放
        assertEquals(2f, zoom, eps)
        assertTrue(scrolls.isEmpty())
        assertRect(-400f, -250f, 1600f, 750f, vp.frame)
        assertEquals(moved, vp.frame)
        lift()
        assertTrue(clicks.isEmpty())
    }

    @Test
    fun `a scroll does not turn into a pinch`() {
        fingers()
        moveTo(400f to 250f, 800f to 250f) // 滚动
        moveTo(250f to 250f, 1050f to 250f) // 继续滑的同时张开
        assertEquals(1f, zoom, eps)
        assertEquals(150f, scrollDx(), eps)
    }

    @Test
    fun `lifting one finger ends the pan and the remaining finger does nothing more`() {
        zoomedIn()
        fingers(1200f to 250f, 1600f to 250f)
        moveTo(1900f to 250f, 2300f to 250f) // 向右拖过头
        assertTrue("${vp.panX}", vp.panX > 500f)
        g.pointerUp(2, fb.first, fb.second, t) // 抬起一指：开始回弹
        assertTrue(vp.isAnimating)
        moveTo(1900f to 450f, 2300f to 450f) // 剩下的那根手指继续动
        assertTrue("the remaining finger must not drag the picture", vp.frame.top < -240f)
        lift()
        runFrames()
        assertRect(0f, -250f, 2000f, 750f, vp.frame)
        assertTrue(events.isEmpty())
    }

    // ------------------------------------------------------------------ 双指按住

    @Test
    fun `holding two fingers still for 300ms zooms in around the midpoint`() {
        fingers() // 第二根手指 1010 按下
        assertTrue(g.needsTick)
        assertTrue(g.tick(1309)) // 299 ms：还没到
        assertEquals(1f, zoom, eps)
        assertEquals(0, holds)
        assertTrue(g.tick(1310))
        assertEquals(1, holds)
        assertTrue(vp.isAnimating)
        assertEquals(1f, zoom, eps)
        assertTrue(g.tick(1400)) // 动画走了一半
        assertTrue("$zoom", zoom > 1.5f && zoom < 2f)
        assertPoint(500f, 250f, mapper.pixels(NormPoint.CENTER))
        t = 1500
        assertFalse(g.tick(1500)) // 到 2 倍，不再需要每帧推进
        assertEquals(2f, zoom, eps)
        assertRect(-500f, -250f, 1500f, 750f, vp.frame)
        lift()
        assertTrue("a hold is not a tap: $events", events.isEmpty())
    }

    @Test
    fun `a slow pinch is not mistaken for a hold`() {
        fingers() // 第二根手指 1010 按下，双指按住的时限 300 ms
        // 慢慢张开：每 12 ms 两指各挪 0.25 px，间距要到 480 ms 之后才超过捏合阈值（20 px）。
        var reports = 0
        while (!g.isTransforming) {
            fa = fa.first - 0.25f to fa.second
            fb = fb.first + 0.25f to fb.second
            t += 12
            report()
            assertTrue("pinch was not recognised", ++reports <= 60)
        }
        assertTrue("recognised at $reports reports, before the hold time had passed", t - 1010 >= 300)
        assertEquals("finger movement restarts the hold timer", 0, holds)
        assertFalse(vp.isAnimating)
        assertEquals(1f, zoom, eps) // 从认出来那一刻的位置起算，不跳
    }

    @Test
    fun `jitter within a third of the drag threshold does not delay the hold`() {
        fingers()
        var clock = 1010L
        while (clock + 12 < 1300) {
            clock += 12
            val j = if (clock / 12 % 2 == 0L) 2f else 0f // 来回抖 2 px（阈值的三分之一是 3.33 px）
            g.pointerMove(1, 300f + j, 250f - j, clock)
            g.pointerMove(2, 700f - j, 250f + j, clock)
            g.batchEnd(clock)
            g.tick(clock)
        }
        assertEquals(0, holds)
        g.tick(1310)
        assertEquals(1, holds)
    }

    @Test
    fun `moving a little and then resting restarts the hold timer`() {
        fingers() // 1010 按下
        t = 1150
        fa = fa.first + 6f to fa.second // 两指一起挪 6 px：不够拖动，也没有捏合
        fb = fb.first + 6f to fb.second
        report()
        assertEquals(0, holds)
        g.tick(1449) // 挪完之后 299 ms：还没到
        assertEquals(0, holds)
        g.tick(1450)
        assertEquals(1, holds)
    }

    @Test
    fun `holding off centre zooms around the fingers`() {
        fingers(300f to 200f, 500f to 400f) // 中点 (400, 300)
        holdAndSettle()
        assertEquals(2f, zoom, eps)
        assertRect(-400f, -300f, 1600f, 700f, vp.frame)
        assertPoint(400f, 300f, mapper.pixels(NormPoint(0.4f, 0.6f)))
    }

    @Test
    fun `holding again goes back to fit, and holding once more returns to the last zoom`() {
        fingers()
        holdAndSettle()
        assertEquals(2f, zoom, eps) // 第一次用 2 倍
        lift()
        assertEquals(1, holds)

        fingers() // 再按住：回到适应屏幕
        holdAndSettle()
        assertEquals(2, holds)
        assertEquals(1f, zoom, eps)
        assertEquals(mapper.baseFrame, vp.frame)
        lift()
        assertTrue(events.isEmpty())

        fingers() // 捏合到 3 倍左右再松手
        val anchor = beginPinch()
        moveTo(-100f to 250f, 1100f to 250f) // 间距 400 -> 1200
        val pinched = zoom
        assertTrue("$pinched", pinched > 2.5f && pinched < 3.5f)
        lift()
        assertEquals(pinched, g.lastZoom, eps)

        vp.reset()
        fingers() // 按住：用上一次捏合到的倍数
        holdAndSettle()
        assertEquals(3, holds)
        assertEquals(pinched, zoom, eps)
        assertPoint(500f, 250f, mapper.pixels(NormPoint.CENTER)) // 以两指中点为中心
    }

    @Test
    fun `a quick two-finger tap is a middle click, not a hold`() {
        fingers()
        lift() // 20 ms 后抬起
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.MIDDLE, 0.3f, 0.5f, 1)), events)
        g.tick(t + 1000)
        assertEquals(0, holds)
        assertEquals(1f, zoom, eps)
    }

    @Test
    fun `a two-finger tap held for 290ms is still a middle click`() {
        fingers()
        g.pointerUp(1, fa.first, fa.second, 1290)
        g.pointerUp(2, fb.first, fb.second, 1300)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.MIDDLE, 0.3f, 0.5f, 1)), events)
        assertEquals(0, holds)
    }

    @Test
    fun `moving before 300ms is not a hold`() {
        fingers()
        moveTo(400f to 250f, 800f to 250f) // 滚动
        t += 1000
        g.tick(t)
        assertEquals(0, holds)
        assertEquals(1f, zoom, eps)
    }

    @Test
    fun `the hold is recognised on lift even if no frame ran in between`() {
        fingers()
        g.pointerUp(1, fa.first, fa.second, 1400)
        assertEquals(1, holds)
        assertTrue(vp.isAnimating)
        g.pointerUp(2, fb.first, fb.second, 1410)
        assertTrue(clicks.isEmpty())
        t = 1410
        runFrames()
        assertEquals(2f, zoom, eps)
    }

    @Test
    fun `after the hold the fingers can keep dragging, but never scroll or click`() {
        fingers()
        holdAndSettle() // 2 倍
        moveTo(400f to 250f, 800f to 250f) // 两指一起挪 100：移动画面
        assertEquals(2f, zoom, eps)
        assertRect(-400f, -250f, 1600f, 750f, vp.frame)
        lift()
        assertTrue("no scroll or click after a hold: $events", clicks.isEmpty() && scrolls.isEmpty())
        assertEquals(1, holds)
    }

    @Test
    fun `after the hold the fingers can keep pinching, but never scroll or click`() {
        fingers()
        holdAndSettle() // 2 倍
        moveTo(150f to 250f, 850f to 250f) // 张开 400 -> 700
        assertTrue("$zoom", zoom > 2.5f && zoom < 3.5f)
        lift()
        assertTrue("no scroll or click after a hold: $events", clicks.isEmpty() && scrolls.isEmpty())
        assertEquals(1, holds)
    }

    @Test
    fun `after the hold switches back to fit the fingers can still pinch`() {
        zoomedIn()
        fingers()
        holdAndSettle() // 切回适应屏幕
        assertEquals(1, holds)
        assertEquals(1f, zoom, eps)
        moveTo(250f to 250f, 750f to 250f)
        assertTrue("$zoom", zoom > 1.1f && zoom < 1.5f)
        lift()
        assertTrue(scrolls.isEmpty() && clicks.isEmpty())
    }

    @Test
    fun `after the hold switches back to fit the fingers do not scroll either`() {
        zoomedIn()
        fingers()
        holdAndSettle() // 切回适应屏幕
        moveTo(400f to 250f, 800f to 250f)
        lift()
        assertTrue("$events", events.isEmpty())
        assertEquals(1f, zoom, eps)
    }

    @Test
    fun `moving right after the hold still ends up at the toggled zoom`() {
        fingers()
        g.tick(1310) // 切到放大，动画刚开始
        moveTo(400f to 250f, 800f to 250f) // 动画没走完就拖
        assertEquals(2f, zoom, eps)
        assertRect(-400f, -250f, 1600f, 750f, vp.frame)
        assertFalse(vp.isAnimating)
    }

    @Test
    fun `a two-finger tap after zooming still middle-clicks and does not pan`() {
        zoomedIn()
        vp.panBy(100f, 50f) // 画面 (-400, -200, 1600, 800)
        fingers(600f to 300f, 700f to 300f)
        lift()
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.MIDDLE, 0.5f, 0.5f, 1)), events)
        assertRect(-400f, -200f, 1600f, 800f, vp.frame)
    }

    // ------------------------------------------------------------------ 两个条件同时满足时

    @Test
    fun `one finger starting slightly ahead does not turn a two-finger drag into a pinch`() {
        newProcessor(pinchSlop = 15f) // 默认阈值：拖动 10 px、捏合 15 px
        fingers()
        g.pointerMove(1, 312f, 250f, t) // 第一根手指先动 12 px：间距变 12、中点变 6，都还不够
        assertEquals(1f, zoom, eps)
        g.pointerMove(2, 712f, 250f, t) // 两根一起走了：滚动
        assertEquals(1f, zoom, eps)
        g.pointerMove(1, 340f, 250f, t)
        g.pointerMove(2, 740f, 250f, t)
        lift()
        assertEquals(40f, scrollDx(), eps)
        assertEquals(1f, zoom, eps)
    }

    @Test
    fun `one finger moving away from a resting finger is a pinch`() {
        newProcessor(pinchSlop = 15f)
        fingers()
        g.pointerMove(2, 725f, 250f, t) // 间距变 25、中点变 12.5
        g.batchEnd(t)
        assertEquals(1f, zoom, eps) // 另一根手指还可能马上跟上：先等一下
        t += 60 // 另一根没跟上来
        g.pointerMove(2, 726f, 250f, t)
        g.batchEnd(t)
        assertEquals(1f, zoom, eps) // 认出是捏合：倍数从现在的位置起算
        assertTrue(g.isTransforming)
        g.pointerMove(2, 800f, 250f, t)
        g.batchEnd(t)
        assertEquals(500f / 426f, zoom, eps)
        lift()
        assertTrue(scrolls.isEmpty() && clicks.isEmpty())
    }

    @Test
    fun `one finger moving far ahead of the other is a pinch with the default thresholds`() {
        newProcessor(pinchSlop = 15f)
        fingers()
        g.pointerMove(1, 250f, 250f, t) // 先挪 50，另一根没动：间距变 50、中点变 25
        g.batchEnd(t)
        assertEquals(1f, zoom, eps) // 另一根手指还可能马上跟上：先等一下
        assertFalse(g.isTransforming)
        t += 60
        g.pointerMove(1, 245f, 250f, t) // 另一根没跟上来：间距变得比中点多，是捏合
        g.batchEnd(t)
        assertEquals(1f, zoom, eps)
        assertTrue(g.isTransforming)
        g.pointerMove(1, 200f, 250f, t) // 间距 455 -> 500
        g.batchEnd(t)
        assertEquals(500f / 455f, zoom, 0.01f)
        lift()
        assertTrue(scrolls.isEmpty())
    }

    @Test
    fun `the first finger of a report alone does not make it a pinch when the second one follows`() {
        // 默认阈值：拖动 10 px、捏合 15 px。两指一起往右拖：每次上报第一根先送到，这时「间距变了、中点只变一半」，
        // 单看它像捏合；等第二根送到，间距其实没变。
        newProcessor(pinchSlop = 15f)
        fingers()
        for (i in 1..3) {
            t += 30
            fa = fa.first + 24f to fa.second
            g.pointerMove(1, fa.first, fa.second, t)
            assertFalse("report $i: decided before the second finger was delivered", g.isTransforming)
            assertEquals(1f, zoom, eps)
            fb = fb.first + 24f to fb.second
            g.pointerMove(2, fb.first, fb.second, t)
            g.batchEnd(t)
            assertEquals(1f, zoom, eps)
        }
        lift()
        assertEquals(72f, scrollDx(), eps)
    }

    // ------------------------------------------------------------------ 缩放之后各个手势的落点

    @Test
    fun `taps after zooming and panning land on the right host point`() {
        zoomedIn()
        vp.panBy(100f, 50f) // 画面 (-400, -200, 1600, 800)
        tap(1, 600f, 300f) // 屏幕上 (600, 300)：画面的 (0.5, 0.5)
        tap(2, 100f, 100f)
        tap(3, 900f, 450f)
        assertEquals(
            listOf<InputEvent>(
                InputEvent.Click(MouseButton.LEFT, 0.5f, 0.5f, 1),
                InputEvent.Click(MouseButton.LEFT, 0.25f, 0.3f, 1),
                InputEvent.Click(MouseButton.LEFT, 0.65f, 0.65f, 1),
            ),
            events,
        )
    }

    @Test
    fun `a drag after zooming follows the finger one to one`() {
        zoomedIn() // 2000 px 宽：2 px = 画面的 0.001
        g.pointerDown(1, 500f, 250f, t)
        g.pointerMove(1, 550f, 270f, t + 20)
        g.pointerMove(1, 600f, 250f, t + 40)
        g.pointerUp(1, 600f, 250f, t + 60)
        assertEquals(
            listOf<InputEvent>(
                InputEvent.ButtonDown(MouseButton.LEFT, 0.5f, 0.5f),
                InputEvent.Move(0.525f, 0.52f),
                InputEvent.Move(0.55f, 0.5f),
                InputEvent.ButtonUp(MouseButton.LEFT),
            ),
            events,
        )
    }

    @Test
    fun `a long press after zooming presses the right button on the right host point`() {
        zoomedIn()
        vp.panBy(100f, 50f) // 画面 (-400, -200, 1600, 800)
        g.pointerDown(1, 200f, 400f, t)
        g.tick(t + 450)
        assertEquals(listOf<InputEvent>(InputEvent.ButtonDown(MouseButton.RIGHT, 0.3f, 0.6f)), events)
        g.pointerUp(1, 200f, 400f, t + 500)
        assertEquals(InputEvent.ButtonUp(MouseButton.RIGHT), events.last())
    }

    @Test
    fun `a double tap after zooming is a double click on the same host point`() {
        zoomedIn() // 画面 (-500, -250, 1500, 750)
        g.pointerDown(1, 700f, 200f, t)
        g.pointerUp(1, 705f, 203f, t + 60)
        g.pointerDown(2, 708f, 206f, t + 150)
        g.pointerUp(2, 708f, 206f, t + 210)
        assertEquals(
            listOf(
                InputEvent.Click(MouseButton.LEFT, 0.6f, 0.45f, 1),
                InputEvent.Click(MouseButton.LEFT, 0.6f, 0.45f, 2),
            ),
            events,
        )
    }

    @Test
    fun `in portrait with black bars taps after zooming land on the right host point`() {
        mapper.setContainerSize(1000, 2000) // 画面 1000x500，上下各 750 px 黑边
        vp.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 1000f)) // 画面 (-500, 500, 1500, 1500)
        tap(1, 750f, 1250f)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.625f, 0.75f, 1)), events)
        events.clear()
        tap(2, 500f, 100f) // 黑边里：忽略
        assertTrue(events.isEmpty())
    }

    @Test
    fun `taps after zooming land on the right host point in crop and stretch modes`() {
        mapper.fitMode = FitMode.CROP // 画面和屏幕一样是 2:1：裁剪 = 铺满
        vp.zoomTo(2f, NormPoint.CENTER, PixelPoint(500f, 250f))
        vp.panBy(300f, 150f) // 画面 (-200, -100, 1800, 400)
        tap(1, 700f, 400f)
        assertEquals(NormPoint(0.45f, 0.5f), lastClickNorm())

        mapper.setContainerSize(1000, 2000)
        mapper.fitMode = FitMode.STRETCH // 基础矩形铺满 1000x2000
        vp.reset()
        vp.zoomTo(2f, NormPoint(0.25f, 0.75f), PixelPoint(300f, 400f))
        assertEquals(2000f, vp.frame.width, eps)
        assertEquals(4000f, vp.frame.height, eps)
        tap(2, 500f, 1000f) // 画面 (-200, -2000, 1800, 2000)：上下想再往上挪也不行，被挡在范围里
        assertEquals(NormPoint(0.35f, 0.75f), lastClickNorm())
    }

    @Test
    fun `rotating while pinching does not make the picture jump`() {
        fingers()
        beginPinch()
        moveTo(200f to 250f, 800f to 250f)
        val before = vp.frame
        mapper.setContainerSize(1000, 2000) // 转成竖屏
        g.onSpaceChanged()
        assertEquals(before.width, vp.frame.width, eps) // 倍数没变
        // 原来在屏幕正中的那个点还在正中
        assertEquals(0.5f, mapper.normalized(500f, 1000f).x, 0.002f)
        assertEquals(0.5f, mapper.normalized(500f, 1000f).y, 0.002f)
        val z = zoom
        val s = spread
        moveTo(fa.first - 100f to fa.second, fb.first + 100f to fb.second) // 手指接着张开
        assertTrue("$zoom", zoom > z && zoom < z * (s + 200f) / s)
        // 竖屏里上下还是比屏幕短（留黑边），左右盖住
        assertTrue("${vp.frame.left}", vp.frame.left <= eps && vp.frame.right >= 1000f - eps)
        assertTrue(vp.frame.top > 0f)
        lift()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `the window getting shorter while pinching does not make the picture jump`() {
        fingers()
        beginPinch()
        moveTo(200f to 250f, 800f to 250f)
        val before = vp.frame
        mapper.setContainerSize(1000, 350) // 下面少掉 150 px（分屏，或者 Android 10 及以下弹出输入法）
        g.onSpaceChanged()
        assertRect(before.left, before.top, before.right, before.bottom, vp.frame) // 屏幕上的位置和大小都没变
        val z = zoom
        moveTo(fa.first - 40f to fa.second, fb.first + 40f to fb.second) // 手指接着张开
        assertTrue("$zoom", zoom > z && zoom < z * 1.15f)
        lift()
        assertTrue(events.isEmpty())
    }

    // ------------------------------------------------------------------ 触控板模式

    @Test
    fun `trackpad pointer follows the finger one to one when zoomed`() {
        newProcessor(TouchMode.TRACKPAD)
        zoomedIn() // 画面 2000 px 对应 1000 点
        g.pointerDown(1, 500f, 250f, t)
        g.pointerMove(1, 600f, 300f, t + 16)
        g.pointerUp(1, 600f, 300f, t + 40)
        // 手指挪 100 px = 画面上 50 点：电脑上的鼠标挪 50 点，屏幕上的光标挪 100 px
        assertEquals(listOf<InputEvent>(InputEvent.RelativeMove(50f, 25f)), events)
        assertEquals(NormPoint(0.55f, 0.55f), g.cursor)
    }

    @Test
    fun `trackpad pointer stops where the picture is panned off screen`() {
        newProcessor(TouchMode.TRACKPAD)
        zoomedIn()
        g.setCursor(0.6f, 0.5f)
        vp.panBy(-500f, 0f) // 看画面右边那一半：归一化 x 只有 0.5 到 1 还看得见
        g.onSpaceChanged()
        assertEquals(NormPoint(0.6f, 0.5f), g.cursor) // 光标还看得见，不动
        g.pointerDown(1, 800f, 250f, t)
        g.pointerMove(1, -200f, 250f, t + 16) // 想往左挪 1000 px
        g.pointerUp(1, -200f, 250f, t + 40)
        // 光标停在画面看得见的边缘；被挡住的 800 px 不发给电脑
        assertEquals(1, events.size)
        val sent = events.single() as InputEvent.RelativeMove
        assertEquals(-100f, sent.dx, 0.001f)
        assertEquals(0f, sent.dy, eps)
        assertEquals(NormPoint(0.5f, 0.5f), g.cursor)
    }

    @Test
    fun `trackpad pointer is pulled into view when the picture is zoomed in elsewhere`() {
        newProcessor(TouchMode.TRACKPAD)
        g.setCursor(0.9f, 0.5f)
        // 放大到 4 倍，画面 x = 0.2 的点在屏幕正中：x 只有 0.075 到 0.325 还看得见
        vp.zoomTo(4f, NormPoint(0.2f, 0.5f), PixelPoint(500f, 250f))
        g.onSpaceChanged()
        assertEquals(NormPoint(0.325f, 0.5f), g.cursor)
        assertEquals(NormPoint(0.325f, 0.5f), cursorMoves.last())
    }

    @Test
    fun `trackpad pointer stays inside the picture while pinching in trackpad mode`() {
        newProcessor(TouchMode.TRACKPAD)
        g.setCursor(0.95f, 0.5f)
        fingers(200f to 250f, 300f to 250f) // 中点 (250, 250) 在画面偏左
        moveTo(50f to 250f, 450f to 250f) // 间距 100 -> 400，中点不动
        assertTrue("$zoom", zoom > 3f)
        // 光标还在屏幕上看得见的地方
        val onScreen = vp.frame.left + g.cursor.x * vp.frame.width
        assertTrue("$onScreen", onScreen >= 0f && onScreen <= 1000f)
        assertTrue("${g.cursor.x}", g.cursor.x < 0.6f)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `trackpad pointer is pulled to the edge while the picture is dragged away from under it`() {
        newProcessor(TouchMode.TRACKPAD)
        zoomedIn() // 画面 2000 px 对应 1000 点，x = 0.25 到 0.75 看得见
        g.setCursor(0.3f, 0.5f)
        fingers(300f to 200f, 300f to 300f)
        moveTo(100f to 200f, 100f to 300f) // 两指向左拖 200 px，没有拖过头：看得见的变成 x = 0.35 到 0.85
        // 拖动的过程中光标就被拉到看得见的左边缘（没有回弹动画，不能等松手之后的动画来拉）
        assertEquals(NormPoint(0.35f, 0.5f), g.cursor)
        assertEquals(NormPoint(0.35f, 0.5f), cursorMoves.last())
        assertTrue(events.isEmpty())
        lift()
        assertEquals(NormPoint(0.35f, 0.5f), g.cursor)
        // 再往回拖：光标留在原来的位置，跟着画面走
        fingers(300f to 200f, 300f to 300f)
        moveTo(500f to 200f, 500f to 300f) // 向右拖 200 px，回到原来的位置
        lift()
        assertEquals(NormPoint(0.35f, 0.5f), g.cursor)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `trackpad tap after zooming still clicks at the cursor`() {
        newProcessor(TouchMode.TRACKPAD)
        zoomedIn()
        g.setCursor(0.3f, 0.6f)
        g.pointerDown(1, 500f, 250f, t)
        g.pointerUp(1, 500f, 250f, t + 60)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.3f, 0.6f, 1)), events)
    }

    // ------------------------------------------------------------------ 连接断开、切到后台时的收尾

    @Test
    fun `reset while dragging the picture past the edge leaves it on the boundary without animating`() {
        zoomedIn() // 画面 2000x1000 居中，最多能挪 500
        fingers(300f to 250f, 700f to 250f)
        moveTo(-500f to 250f, -100f to 250f) // 中点挪了 -800，超出范围 300
        assertTrue("${vp.panX}", vp.panX < -500f)
        // 超出的 300 px 里只有一部分作用到画面上（打完折画面中心在 -115 左右，不打折是 -300）
        assertTrue("not damped: ${vp.frame.centerX}", vp.frame.centerX > -200f)
        g.reset()
        // 拖过头的部分立刻回到边界，倍数不变；不会等到下一次触摸才突然跳过去
        assertFalse(vp.isAnimating)
        assertEquals(2f, zoom, eps)
        assertRect(-1000f, -250f, 1000f, 750f, vp.frame)
        assertFalse(g.needsTick)
        assertTrue(events.toString(), events.isEmpty())
    }

    @Test
    fun `reset during the hold toggle animation jumps to the toggled zoom and keeps it`() {
        fingers(300f to 250f, 400f to 250f) // 中点 (350, 250)
        t += 300
        g.tick(t) // 双指按住：开始放大到 2 倍、中点下面那个点不动
        assertEquals(1, holds)
        assertTrue(vp.isAnimating)
        g.reset()
        assertFalse(vp.isAnimating)
        assertEquals(2f, zoom, eps)
        // 画面 x = 0.35 的点在屏幕 x = 350：画面左边缘在 350 - 700 = -350
        assertRect(-350f, -250f, 1650f, 750f, vp.frame)
        assertTrue(events.toString(), events.isEmpty())
        // 之后再次双指按住是切回适应屏幕
        fingers(300f to 250f, 400f to 250f)
        holdAndSettle()
        assertEquals(1f, zoom, eps)
    }
}
