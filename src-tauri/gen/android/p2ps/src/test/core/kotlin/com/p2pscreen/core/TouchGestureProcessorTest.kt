package com.p2pscreen.core

import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.geometry.NormPoint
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

/**
 * 手势识别测试。屏幕是 1000x500 px，视频铺满，宿主显示器是 1000x500 点，
 * 所以 归一化坐标 = (x / 1000, y / 500)，1 px = 1 点。触摸阈值 10 px，点按时限 450 ms。
 */
class TouchGestureProcessorTest {
    private val events = ArrayList<InputEvent>()
    private var longPresses = 0
    private val cursorMoves = ArrayList<NormPoint>()
    private lateinit var mapper: CoordinateMapper
    private lateinit var g: TouchGestureProcessor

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
        configure: (GestureConfig) -> GestureConfig = { it },
    ) {
        g = TouchGestureProcessor(
            mapper,
            emit = { events += it },
            hooks = object : TouchGestureProcessor.Hooks {
                override fun onLongPress() {
                    longPresses++
                }

                override fun onCursorMoved(x: Float, y: Float) {
                    cursorMoves += NormPoint(x, y)
                }
            },
            initialConfig = configure(GestureConfig(mode = mode)),
        )
    }

    private fun tap(id: Int, x: Float, y: Float, downAt: Long, upAt: Long = downAt + 80) {
        g.pointerDown(id, x, y, downAt)
        g.pointerUp(id, x, y, upAt)
    }

    private fun scroll(fingers: Pair<Int, Int>, ax: Float, ay: Float, bx: Float, by: Float, t: Long) {
        g.pointerMove(fingers.first, ax, ay, t)
        g.pointerMove(fingers.second, bx, by, t)
    }

    private fun eps(a: Float, b: Float, tol: Float = 0.0001f) = kotlin.math.abs(a - b) <= tol

    private fun assertMove(e: InputEvent, x: Float, y: Float) {
        assertTrue("expected Move but was $e", e is InputEvent.Move)
        assertTrue("x of $e", eps((e as InputEvent.Move).x, x))
        assertTrue("y of $e", eps(e.y, y))
    }

    // ------------------------------------------------------------------ 点按

    @Test
    fun `a short tap is a left click sent when the finger lifts`() {
        g.pointerDown(1, 250f, 125f, 1000)
        assertTrue("no event before the finger lifts", events.isEmpty())
        g.pointerUp(1, 250f, 125f, 1100)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.25f, 0.25f, 1)), events)
    }

    @Test
    fun `a tap with tiny jitter still clicks at the position where the finger went down`() {
        g.pointerDown(1, 250f, 125f, 1000)
        g.pointerMove(1, 255f, 122f, 1030)
        g.pointerUp(1, 256f, 121f, 1100)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.25f, 0.25f, 1)), events)
    }

    @Test
    fun `two quick taps are a double click at the first position`() {
        tap(1, 200f, 100f, 1000, 1080)
        tap(2, 230f, 120f, 1200, 1280)
        assertEquals(
            listOf<InputEvent>(
                InputEvent.Click(MouseButton.LEFT, 0.2f, 0.2f, 1),
                InputEvent.Click(MouseButton.LEFT, 0.2f, 0.2f, 2),
            ),
            events,
        )
    }

    @Test
    fun `three quick taps count up to three`() {
        tap(1, 200f, 100f, 1000, 1080)
        tap(2, 205f, 100f, 1200, 1280)
        tap(3, 195f, 104f, 1400, 1480)
        assertEquals(listOf(1, 2, 3), events.map { (it as InputEvent.Click).count })
    }

    @Test
    fun `a slow second tap is a new single click`() {
        tap(1, 200f, 100f, 1000, 1080)
        tap(2, 205f, 100f, 1500, 1580)
        assertEquals(listOf(1, 1), events.map { (it as InputEvent.Click).count })
    }

    @Test
    fun `a far second tap is a new single click`() {
        tap(1, 200f, 100f, 1000, 1080)
        tap(2, 600f, 100f, 1200, 1280)
        assertEquals(listOf(InputEvent.Click(MouseButton.LEFT, 0.2f, 0.2f, 1), InputEvent.Click(MouseButton.LEFT, 0.6f, 0.2f, 1)), events)
    }

    // ------------------------------------------------------------------ 长按

    @Test
    fun `holding a finger presses the right button at the timeout and releases it on lift`() {
        g.pointerDown(1, 700f, 300f, 1000)
        assertTrue(g.needsTick)
        g.tick(1449)
        assertTrue(events.isEmpty())
        assertFalse(g.needsTick.not())
        g.tick(1450)
        assertEquals(listOf<InputEvent>(InputEvent.ButtonDown(MouseButton.RIGHT, 0.7f, 0.6f)), events)
        assertEquals(1, longPresses)
        assertFalse(g.needsTick)
        g.pointerUp(1, 700f, 300f, 1600)
        assertEquals(InputEvent.ButtonUp(MouseButton.RIGHT), events[1])
        assertEquals("no click after a long press", 2, events.size)
    }

    @Test
    fun `moving after a long press drags with the right button`() {
        g.pointerDown(1, 700f, 300f, 1000)
        g.tick(1450)
        g.pointerMove(1, 500f, 250f, 1500)
        g.pointerUp(1, 500f, 250f, 1550)
        assertEquals(3, events.size)
        assertEquals(InputEvent.ButtonDown(MouseButton.RIGHT, 0.7f, 0.6f), events[0])
        assertMove(events[1], 0.5f, 0.5f)
        assertEquals(InputEvent.ButtonUp(MouseButton.RIGHT), events[2])
    }

    @Test
    fun `a finger held for 300ms that then moves is a drag, not a long press`() {
        g.pointerDown(1, 200f, 100f, 1000)
        g.pointerMove(1, 260f, 100f, 1300)
        assertEquals(InputEvent.ButtonDown(MouseButton.LEFT, 0.2f, 0.2f), events[0])
        assertEquals(0, longPresses)
    }

    @Test
    fun `a long press works even if ticks are late - the timeout is checked on lift too`() {
        g.pointerDown(1, 700f, 300f, 1000)
        // 没有任何 tick，700ms 后才抬起：仍然按长按处理。
        g.pointerUp(1, 700f, 300f, 1700)
        assertEquals(listOf<InputEvent>(
            InputEvent.ButtonDown(MouseButton.RIGHT, 0.7f, 0.6f),
            InputEvent.ButtonUp(MouseButton.RIGHT),
        ), events)
    }

    // ------------------------------------------------------------------ 拖动

    @Test
    fun `dragging presses the left button at the start position and follows the finger`() {
        g.pointerDown(1, 200f, 100f, 1000)
        g.pointerMove(1, 205f, 104f, 1010) // 6.4 px：还在阈值内
        assertTrue(events.isEmpty())
        g.pointerMove(1, 215f, 105f, 1020) // 15.8 px：开始拖动
        assertEquals(InputEvent.ButtonDown(MouseButton.LEFT, 0.2f, 0.2f), events[0])
        assertMove(events[1], 0.215f, 0.21f)
        g.pointerMove(1, 300f, 200f, 1030)
        assertMove(events[2], 0.3f, 0.4f)
        g.pointerUp(1, 310f, 200f, 1040)
        assertEquals(4, events.size)
        assertEquals(InputEvent.ButtonUp(MouseButton.LEFT), events[3])
    }

    @Test
    fun `dragging outside the video clamps the pointer to the screen edge`() {
        g.pointerDown(1, 900f, 450f, 1000)
        g.pointerMove(1, 920f, 480f, 1010)
        g.pointerMove(1, 1400f, 700f, 1020)
        assertMove(events.last(), 1f, 1f)
        g.pointerUp(1, 1400f, 700f, 1030)
        assertEquals(InputEvent.ButtonUp(MouseButton.LEFT), events.last())
    }

    @Test
    fun `a cancel releases the button being dragged`() {
        g.pointerDown(1, 200f, 100f, 1000)
        g.pointerMove(1, 300f, 100f, 1010)
        g.cancel()
        assertEquals(InputEvent.ButtonUp(MouseButton.LEFT), events.last())
        // 取消之后剩下的抬起事件不产生任何输出。
        events.clear()
        g.pointerUp(1, 300f, 100f, 1020)
        assertTrue(events.isEmpty())
    }

    // ------------------------------------------------------------------ 留黑边与旋转

    @Test
    fun `a touch starting in the black bars is ignored`() {
        mapper.setContainerSize(1000, 1000) // 画面变成 1000x500，上下各 250 px 黑边
        g.pointerDown(1, 500f, 100f, 1000)
        g.pointerMove(1, 500f, 500f, 1020)
        g.pointerUp(1, 500f, 500f, 1050)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a tap just outside the video edge still clicks on the edge`() {
        mapper.setContainerSize(1000, 1000)
        g.pointerDown(1, 500f, 760f, 1000) // 画面底边是 750，只差 10 px
        g.pointerUp(1, 500f, 760f, 1050)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.5f, 1f, 1)), events)
    }

    @Test
    fun `rotating the phone mid-drag keeps the pointer where it was`() {
        g.pointerDown(1, 200f, 100f, 1000)
        g.pointerMove(1, 215f, 105f, 1010) // 指针在 (0.215, 0.21)
        // 旋转：窗口变成 500x1000，画面变成 (0, 375) - (500, 625)。
        // 手指没动，但它在新坐标系里的位置是 (105, 785)。
        mapper.setContainerSize(500, 1000)
        g.onSpaceChanged()
        g.pointerMove(1, 105f, 785f, 1020)
        assertMove(events.last(), 0.215f, 0.21f)
        // 之后手指在新画面里向右移动 42.5 px：指针右移 42.5 / 500。
        g.pointerMove(1, 147.5f, 785f, 1030)
        assertMove(events.last(), 0.3f, 0.21f)
        // 滑出画面：截断到边缘。
        g.pointerMove(1, 900f, 785f, 1040)
        assertMove(events.last(), 1f, 0.21f)
        assertEquals(4, events.size)
    }

    @Test
    fun `a tap interrupted by rotation clicks where the finger is after rotation`() {
        mapper.setContainerSize(1000, 1000) // 画面 1000x500，垂直居中
        g.pointerDown(1, 500f, 500f, 1000) // 画面中心
        mapper.setContainerSize(2000, 1000) // 画面变成 2000x1000
        g.onSpaceChanged()
        g.pointerUp(1, 1000f, 500f, 1050) // 手指还在画面中心
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.LEFT, 0.5f, 0.5f, 1)), events)
    }

    @Test
    fun `rotating during a two-finger scroll does not produce a phantom scroll`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 200f, 700f, 200f, 1030)
        assertEquals(2, events.size)
        mapper.setContainerSize(500, 1000)
        g.onSpaceChanged()
        // 新坐标系里的第一笔：只有一根手指上报了新坐标，不能拿来算质心位移。
        g.pointerMove(1, 200f, 700f, 1040)
        g.pointerMove(2, 200f, 300f, 1050)
        assertEquals(2, events.size)
        // 之后两指各右移 25 px：质心右移 25 px。竖屏时画面缩到 500×250，1 px = 2 个宿主点。
        scroll(1 to 2, 225f, 700f, 225f, 300f, 1060)
        val recent = events.takeLast(2).filterIsInstance<InputEvent.Scroll>()
        assertEquals(50f, recent.sumOf { it.dx.toDouble() }.toFloat(), 0.0001f)
    }

    // ------------------------------------------------------------------ 双指滚动

    @Test
    fun `two-finger scroll follows the fingers and ends with an end event`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010) // 第二根手指取消了第一根手指的点按
        scroll(1 to 2, 300f, 230f, 700f, 230f, 1030) // 上移 20 px
        scroll(1 to 2, 300f, 200f, 700f, 200f, 1050) // 再上移 30 px
        g.pointerUp(1, 300f, 200f, 1300)
        g.pointerUp(2, 700f, 200f, 1310)
        val scrolls = events.filterIsInstance<InputEvent.Scroll>()
        // 手指上滑：内容向上移动，dy < 0；总位移等于质心的位移 50 px。
        assertEquals(-50f, scrolls.sumOf { it.dy.toDouble() }.toFloat(), 0.0001f)
        assertTrue(scrolls.all { it.dy <= 0f && it.dx == 0f })
        // 第一条是 begin，带着超过阈值之前的累计位移；最后一条是 end。
        assertEquals(listOf(ScrollPhase.BEGIN, ScrollPhase.CHANGE, ScrollPhase.CHANGE, ScrollPhase.END), scrolls.map { it.phase })
        assertTrue("no clicks from a scroll", events.none { it is InputEvent.Click })
    }

    @Test
    fun `two-finger scroll reports begin and change phases`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 230f, 700f, 230f, 1030)
        scroll(1 to 2, 300f, 200f, 700f, 200f, 1050)
        g.pointerUp(1, 300f, 200f, 1300)
        g.pointerUp(2, 700f, 200f, 1310)
        val scrolls = events.filterIsInstance<InputEvent.Scroll>()
        assertEquals(listOf(ScrollPhase.BEGIN, ScrollPhase.CHANGE, ScrollPhase.CHANGE, ScrollPhase.END), scrolls.map { it.phase })
        assertEquals(listOf(-20f, -15f, -15f), scrolls.take(3).map { it.dy })
    }

    @Test
    fun `horizontal two-finger swipe scrolls horizontally`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 350f, 250f, 750f, 250f, 1030) // 右移 50 px
        g.pointerUp(1, 350f, 250f, 1300)
        g.pointerUp(2, 750f, 250f, 1310)
        val scrolls = events.filterIsInstance<InputEvent.Scroll>().filter { it.dx != 0f }
        assertEquals(50f, scrolls.sumOf { it.dx.toDouble() }.toFloat(), 0.0001f)
        assertTrue(scrolls.all { it.dy == 0f })
    }

    @Test
    fun `scroll direction is inverted when natural scrolling is off`() {
        newProcessor(configure = { it.copy(naturalScroll = false) })
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 150f, 700f, 150f, 1030)
        g.pointerUp(1, 300f, 150f, 1300)
        g.pointerUp(2, 700f, 150f, 1310)
        assertEquals(100f, events.filterIsInstance<InputEvent.Scroll>().sumOf { it.dy.toDouble() }.toFloat(), 0.001f)
    }

    @Test
    fun `scroll distance is converted to host points and scaled by the speed setting`() {
        // 宿主显示器 1920x1080 点，铺在 1000x500 px 上：1 px = 1.92 点。
        mapper.setHostDisplay(1920, 1080)
        newProcessor(configure = { it.copy(scrollSpeed = 2f) })
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 200f, 700f, 200f, 1030)
        g.pointerUp(1, 300f, 200f, 1300)
        g.pointerUp(2, 700f, 200f, 1310)
        val total = events.filterIsInstance<InputEvent.Scroll>().sumOf { it.dy.toDouble() }
        assertEquals(-50 * (1080.0 / 500) * 2, total, 0.01)
    }

    @Test
    fun `lifting fingers slowly after a scroll does not fling`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 150f, 700f, 150f, 1030)
        g.pointerUp(1, 300f, 150f, 1040)
        g.pointerUp(2, 700f, 150f, 1200)
        assertFalse(g.needsTick)
        assertFalse(events.any { it is InputEvent.Scroll && it.phase == ScrollPhase.MOMENTUM })
    }

    @Test
    fun `a fast two-finger swipe keeps scrolling with momentum and then stops`() {
        var t = 1000L
        g.pointerDown(1, 300f, 300f, t)
        g.pointerDown(2, 700f, 300f, t)
        repeat(6) {
            t += 16
            scroll(1 to 2, 300f, 300f - 20 * (it + 1), 700f, 300f - 20 * (it + 1), t)
        }
        t += 8
        g.pointerUp(1, 300f, 180f, t)
        t += 4
        g.pointerUp(2, 700f, 180f, t)
        val fingerScroll = events.filterIsInstance<InputEvent.Scroll>().filter { it.phase == ScrollPhase.CHANGE || it.phase == ScrollPhase.BEGIN }.sumOf { it.dy.toDouble() }
        assertEquals(-120.0, fingerScroll, 0.001)
        assertTrue("momentum expected", g.needsTick)
        val before = events.size
        var frames = 0
        while (g.tick(t + 16 * (frames + 1))) frames++
        val momentum = events.subList(before, events.size).filterIsInstance<InputEvent.Scroll>()
        assertTrue(momentum.isNotEmpty())
        assertTrue(momentum.all { it.phase == ScrollPhase.MOMENTUM })
        val total = momentum.sumOf { it.dy.toDouble() }
        // 速度约 1.25 点/ms，按 260 ms 的时间常数衰减：总距离大约 325 点。
        assertTrue("momentum distance $total", total < -250 && total > -400)
        assertTrue("momentum should be a sequence of decaying steps", momentum.first().dy < momentum.last().dy * 5)
        assertTrue("finishes within a few seconds", frames < 200)
    }

    @Test
    fun `a new touch stops the momentum immediately`() {
        var t = 1000L
        g.pointerDown(1, 300f, 300f, t)
        g.pointerDown(2, 700f, 300f, t)
        repeat(6) {
            t += 16
            scroll(1 to 2, 300f, 300f - 20 * (it + 1), 700f, 300f - 20 * (it + 1), t)
        }
        g.pointerUp(1, 300f, 180f, t + 8)
        g.pointerUp(2, 700f, 180f, t + 12)
        assertTrue(g.tick(t + 30))
        val momentumCount = events.count { it is InputEvent.Scroll && it.phase == ScrollPhase.MOMENTUM }
        assertTrue(momentumCount > 0)
        g.pointerDown(9, 500f, 250f, t + 40)
        g.pointerUp(9, 500f, 250f, t + 50)
        val count = events.size
        assertFalse(g.tick(t + 60))
        assertEquals(count, events.size)
    }

    @Test
    fun `inertia can be turned off`() {
        newProcessor(configure = { it.copy(inertia = false) })
        var t = 1000L
        g.pointerDown(1, 300f, 300f, t)
        g.pointerDown(2, 700f, 300f, t)
        repeat(6) {
            t += 16
            scroll(1 to 2, 300f, 300f - 20 * (it + 1), 700f, 300f - 20 * (it + 1), t)
        }
        g.pointerUp(1, 300f, 180f, t + 8)
        g.pointerUp(2, 700f, 180f, t + 12)
        assertFalse(g.needsTick)
    }

    @Test
    fun `a two-finger tap is a middle click`() {
        g.pointerDown(1, 400f, 200f, 1000)
        g.pointerDown(2, 600f, 300f, 1010)
        g.pointerUp(1, 400f, 202f, 1060)
        g.pointerUp(2, 600f, 300f, 1070)
        assertEquals(listOf<InputEvent>(InputEvent.Click(MouseButton.MIDDLE, 0.4f, 0.4f, 1)), events)
    }

    @Test
    fun `a second finger during a left drag releases the button and starts scrolling`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerMove(1, 400f, 250f, 1010) // 拖动中，左键按着
        g.pointerDown(2, 600f, 250f, 1020)
        assertEquals(InputEvent.ButtonUp(MouseButton.LEFT), events.last())
        scroll(1 to 2, 300f, 200f, 600f, 200f, 1040)
        assertTrue(events.last() is InputEvent.Scroll)
        g.pointerUp(1, 300f, 200f, 1300)
        g.pointerUp(2, 600f, 200f, 1310)
        assertFalse("left button must not be pressed again", events.count { it is InputEvent.ButtonDown } > 1)
    }

    @Test
    fun `the remaining finger after a scroll does not click or drag`() {
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        scroll(1 to 2, 300f, 200f, 700f, 200f, 1030)
        g.pointerUp(2, 700f, 200f, 1040)
        events.clear()
        g.pointerMove(1, 300f, 100f, 1060) // 第一根手指还在，继续移动
        g.pointerUp(1, 300f, 100f, 1080)
        assertTrue(events.isEmpty())
    }

    // ------------------------------------------------------------------ 锁定左键

    @Test
    fun `with the left button locked a tap only moves the pointer`() {
        g.leftLocked = true
        g.pointerDown(1, 250f, 125f, 1000)
        g.pointerUp(1, 250f, 125f, 1100)
        assertEquals(1, events.size)
        assertMove(events[0], 0.25f, 0.25f)
        // 长按也不触发右键
        events.clear()
        g.pointerDown(2, 250f, 125f, 1200)
        g.tick(1700)
        g.pointerUp(2, 250f, 125f, 1750)
        assertTrue(events.none { it is InputEvent.ButtonDown })
    }

    // ------------------------------------------------------------------ 触控板模式

    @Test
    fun `trackpad mode turns finger movement into relative pointer movement`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        g.pointerDown(1, 500f, 250f, 1000)
        g.pointerMove(1, 505f, 253f, 1010) // 阈值内
        assertTrue(events.isEmpty())
        g.pointerMove(1, 520f, 260f, 1020) // 超过阈值：把全部位移一次发出
        val m1 = events[0] as InputEvent.RelativeMove
        assertEquals(20f, m1.dx, 0.0001f)
        assertEquals(10f, m1.dy, 0.0001f)
        g.pointerMove(1, 540f, 260f, 1030)
        val m2 = events[1] as InputEvent.RelativeMove
        assertEquals(20f, m2.dx, 0.0001f)
        g.pointerUp(1, 540f, 260f, 1040)
        assertEquals(2, events.size)
        // 光标从中心移动了 (40/1000, 10/500)
        assertEquals(0.54f, g.cursor.x, 0.0001f)
        assertEquals(0.52f, g.cursor.y, 0.0001f)
        assertEquals(g.cursor, cursorMoves.last())
    }

    @Test
    fun `trackpad mode tap clicks at the cursor position`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        g.pointerDown(1, 100f, 50f, 1000)
        g.pointerMove(1, 200f, 50f, 1010)
        g.pointerUp(1, 200f, 50f, 1020)
        assertEquals(1, events.size)
        g.pointerDown(2, 100f, 50f, 1200)
        g.pointerUp(2, 100f, 50f, 1260)
        assertEquals(InputEvent.Click(MouseButton.LEFT, 0.6f, 0.5f, 1), events[1])
    }

    @Test
    fun `trackpad mode tap then touch and move drags with the left button`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        tap(1, 100f, 50f, 1000, 1060)
        g.pointerDown(2, 100f, 50f, 1150) // 紧接着上一次点按
        g.pointerMove(2, 150f, 50f, 1160)
        assertEquals(InputEvent.ButtonDown(MouseButton.LEFT, 0.5f, 0.5f), events[1])
        assertEquals(50f, (events[2] as InputEvent.RelativeMove).dx, 0.0001f)
        g.pointerUp(2, 150f, 50f, 1170)
        assertEquals(InputEvent.ButtonUp(MouseButton.LEFT), events[3])
    }

    @Test
    fun `trackpad mode touch long after a tap only moves the pointer`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        tap(1, 100f, 50f, 1000, 1060)
        g.pointerDown(2, 100f, 50f, 1500)
        g.pointerMove(2, 150f, 50f, 1510)
        g.pointerUp(2, 150f, 50f, 1520)
        assertTrue(events.none { it is InputEvent.ButtonDown })
    }

    @Test
    fun `trackpad cursor is clamped to the screen`() {
        newProcessor(mode = TouchMode.TRACKPAD, configure = { it.copy(trackpadSpeed = 3f) })
        g.pointerDown(1, 500f, 250f, 1000)
        g.pointerMove(1, 900f, 250f, 1010)
        g.pointerUp(1, 900f, 250f, 1020)
        assertEquals(1f, g.cursor.x, 0.0001f)
        assertEquals(0.5f, g.cursor.y, 0.0001f)
        assertEquals(1200f, (events[0] as InputEvent.RelativeMove).dx, 0.01f)
    }

    @Test
    fun `trackpad long press presses the right button at the cursor`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        g.pointerDown(1, 100f, 50f, 1000)
        g.tick(1450)
        assertEquals(InputEvent.ButtonDown(MouseButton.RIGHT, 0.5f, 0.5f), events[0])
        g.pointerUp(1, 100f, 50f, 1500)
        assertEquals(InputEvent.ButtonUp(MouseButton.RIGHT), events[1])
    }

    @Test
    fun `trackpad mode accepts touches in the black bars`() {
        newProcessor(mode = TouchMode.TRACKPAD)
        mapper.setContainerSize(1000, 1000)
        g.pointerDown(1, 500f, 100f, 1000) // 黑边里
        g.pointerMove(1, 600f, 100f, 1010)
        g.pointerUp(1, 600f, 100f, 1020)
        assertTrue(events[0] is InputEvent.RelativeMove)
    }
}
