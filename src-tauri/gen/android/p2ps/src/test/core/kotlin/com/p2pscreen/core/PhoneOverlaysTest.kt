package com.p2pscreen.core.ui

import com.p2pscreen.core.geometry.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.2.4 控制界面上的几块东西怎么摆、返回键先收谁（android/docs/phone-ux.md）。
 * 下面的像素数是 2026-12-25 按 AVD Medium_Phone_API_36.0 算的（1080 × 2400，420 dpi：竖屏 411 × 914 dp，
 * 横屏 2400 × 1080）：把手 10 × 44 dp，是 26.25 × 115.5 像素；竖屏看 16:9 的电脑画面（适应屏幕）时画面占 y 896–1504。
 */
class PhoneOverlaysTest {
    private val portraitW = 1080
    private val portraitH = 2400
    private val landscapeW = 2400
    private val landscapeH = 1080
    private val halfW = 26.25f / 2
    private val halfH = 115.5f / 2

    /** 竖屏时电脑画面（16:9，适应屏幕）的上沿和下沿：把手默认不压在画面上。 */
    private val pictureTop = 896f
    private val pictureBottom = 1504f

    private val portrait = PixelRect(0f, 0f, portraitW.toFloat(), portraitH.toFloat())
    private val landscape = PixelRect(0f, 0f, landscapeW.toFloat(), landscapeH.toFloat())

    private fun near(expected: Float, actual: Float, tolerance: Float = 0.01f) =
        assertEquals("差 ${actual - expected}", expected, actual, tolerance)

    private fun handle(area: PixelRect, nx: Float = HandlePlacement.DEFAULT_X, ny: Float = HandlePlacement.DEFAULT_Y): PixelRect {
        val c = HandlePlacement.place(nx, ny, area, halfW, halfH)
        return PixelRect(c.x - halfW, c.y - halfH, c.x + halfW, c.y + halfH)
    }

    // ------------------------------------------------------------------ 把手

    @Test
    fun `默认位置是贴着右沿、离顶边 30%，整个把手在屏幕里`() {
        val p = handle(portrait)
        near(portraitW.toFloat(), p.right)
        // 中心离顶边 30%：先去掉把手自己的上下各半个，再按比例算。
        val expectedY = halfH + 0.30f * (portraitH - 2 * halfH)
        near(expectedY, p.centerY)
        assertTrue(p.left >= 0f && p.top >= 0f && p.bottom <= portraitH)
    }

    @Test
    fun `竖屏看横屏的电脑画面时默认的把手不压在画面上`() {
        val p = handle(portrait)
        assertTrue("把手的下沿 ${p.bottom} 应该在画面的上沿 $pictureTop 上面", p.bottom < pictureTop)
        // 对照：同一个位置横过来（把手在屏幕下半部）就压在画面上了，说明上面那一条不是空过的。
        val low = handle(portrait, ny = 0.6f)
        assertTrue(low.top > pictureTop && low.top < pictureBottom)
    }

    @Test
    fun `默认位置避开四个角和底边正中`() {
        for (area in listOf(portrait, landscape)) {
            val p = handle(area)
            val w = area.width
            val h = area.height
            // 离顶边、底边都超过 20% 的高度：不在上面两个角，也不在下面两个角
            assertTrue(p.top > h * 0.2f && p.bottom < h * 0.8f)
            // 不在底边正中，也不在屏幕中线附近：把手的横向范围离屏幕中线超过屏幕宽度的四分之一
            assertTrue(p.left > w / 2 + w / 4 || p.right < w / 2 - w / 4)
            // 对照：底边正中那一点不满足这一个条件（说明条件不是空过的）
            val bottomCentre = PixelRect(w / 2 - halfW, h - 2 * halfH, w / 2 + halfW, h)
            assertFalse(bottomCentre.left > w / 2 + w / 4 || bottomCentre.right < w / 2 - w / 4)
        }
    }

    @Test
    fun `转屏之后还在相对同一个地方`() {
        val p = handle(portrait)
        val l = handle(landscape)
        near(portraitW.toFloat(), p.right)
        near(landscapeW.toFloat(), l.right)
        // 不是一分不差：把手自己的半高（57.75 像素）在 1080 里占的比例比在 2400 里大，算出来差 0.012。
        near(p.centerY / portraitH, l.centerY / landscapeH, 0.015f)
        // 对照：不按比例记、按像素记的话转屏之后差得远（30% 的位置横屏比竖屏高 396 像素）。
        assertTrue(Math.abs(p.centerY - l.centerY) > halfH * 4)
    }

    @Test
    fun `拖到哪里就记成哪个比例，记下的比例放回去是同一个位置`() {
        val area = portrait
        for ((nx, ny) in listOf(0f to 0f, 1f to 1f, 0.25f to 0.5f, 0.7f to 0.33f, 0.5f to 0.9f)) {
            val c = HandlePlacement.place(nx, ny, area, halfW, halfH)
            val back = HandlePlacement.normalize(c.x, c.y, area, halfW, halfH)
            near(nx, back.x)
            near(ny, back.y)
        }
    }

    @Test
    fun `拖出屏幕和读出来超范围的数都按最近的边算`() {
        val area = portrait
        val left = HandlePlacement.place(-3f, 7f, area, halfW, halfH)
        val right = HandlePlacement.place(9f, -2f, area, halfW, halfH)
        near(halfW, left.x)
        near(portraitH - halfH, left.y)
        near(portraitW - halfW, right.x)
        near(halfH, right.y)
        // 拖到了屏幕外面：记下的比例停在 0..1
        val out = HandlePlacement.normalize(-500f, 99999f, area, halfW, halfH)
        near(0f, out.x)
        near(1f, out.y)
    }

    @Test
    fun `能放的范围比把手还小时居中`() {
        val tiny = PixelRect(10f, 20f, 12f, 23f)
        val c = HandlePlacement.place(1f, 0f, tiny, halfW, halfH)
        near(11f, c.x)
        near(21.5f, c.y)
        near(0.5f, HandlePlacement.normalize(11f, 21.5f, tiny, halfW, halfH).x)
    }

    // ------------------------------------------------------------------ 控制面板（0.2.5：面板在右沿一条，画面缩到左边，不盖住）

    /** 竖屏时键盘盖住 898 像素（这台模拟器上量到的输入法），输入框一条 104 像素。 */
    private val keyboard = 898
    private val box = 104
    /** 画面至少留 160 dp（420 像素）；竖屏面板一条 180 dp（472 像素），横屏最多 480 dp（1260 像素）。 */
    private val minVisible = 420
    private val strip = 472
    private val wide = 1260

    @Test
    fun `竖屏时面板贴着右沿一条，画面缩到左边、完整在窗口里，两块不重叠`() {
        val layout = PanelSheet.split(portraitW, portraitH, top = 0, bottom = 0, strip, minVisible)
        val p = layout.panel
        val v = layout.video
        near((portraitW - strip).toFloat(), p.left)
        near(portraitW.toFloat(), p.right)
        near(0f, p.top)
        near(portraitH.toFloat(), p.bottom)
        // 画面容器：左边剩下的那一条，高度铺满整个窗口（画面保持比例显示，多出来的是黑边）。
        near((portraitW - strip).toFloat(), v.right)
        near(0f, v.left)
        near(0f, v.top)
        near(portraitH.toFloat(), v.bottom)
        // 不重叠：画面容器的右沿就是面板的左沿；画面完整在窗口里。
        near(p.left, v.right)
        assertTrue(v.left >= 0 && v.top >= 0 && v.right <= portraitW && v.bottom <= portraitH)
    }

    @Test
    fun `竖屏加键盘时面板在输入法上面，画面的那一条不变`() {
        val bottom = keyboard + box
        val layout = PanelSheet.split(portraitW, portraitH, top = 0, bottom = bottom, strip, minVisible)
        near((portraitH - bottom).toFloat(), layout.panel.bottom)
        assertEquals(strip.toFloat(), layout.panel.width, 0.01f)
        // 画面不因为输入法挪动：还是整个窗口高度、宽度照旧让出面板那一条。
        val without = PanelSheet.split(portraitW, portraitH, top = 0, bottom = 0, strip, minVisible)
        assertEquals(without.video, layout.video)
        near((portraitH - bottom).toFloat(), layout.panel.height)
    }

    @Test
    fun `横屏时面板也是贴右一条，最多 480dp，画面完整在左边`() {
        val layout = PanelSheet.split(landscapeW, landscapeH, top = 0, bottom = 0, wide, minVisible)
        near((landscapeW - wide).toFloat(), layout.panel.left)
        near(landscapeW.toFloat(), layout.panel.right)
        near(landscapeH.toFloat(), layout.panel.bottom)
        near((landscapeW - wide).toFloat(), layout.video.right)
        // 这台模拟器上：面板在 x 1140–2400，画面是左边 1140 像素（47%）。
        near(1140f, layout.panel.left, 0.5f)
        // 窄一点的横屏窗口：左边留足 420，剩下的都给面板。
        val narrow = PanelSheet.split(1500, landscapeH, top = 0, bottom = 0, wide, minVisible)
        near(420f, narrow.video.right, 0.5f)
        near(1080f, narrow.panel.width, 0.5f)
    }

    @Test
    fun `窗口比留给画面的最小宽度还窄时面板就没有宽度`() {
        val layout = PanelSheet.split(300, 1080, top = 0, bottom = 0, wide, minVisible)
        near(0f, layout.panel.width)
        // 面板宽是 0（等于没开）：画面就还是整个窗口宽。
        near(300f, layout.video.right)
        assertEquals(layout.video.right, layout.panel.left)
    }

    @Test
    fun `边衬比窗口还高时不出现负数`() {
        val layout = PanelSheet.split(landscapeW, landscapeH, top = 200, bottom = landscapeH, wide, minVisible)
        near(0f, layout.panel.height)
        near(200f, layout.panel.top)
        near((landscapeW - wide).toFloat(), layout.video.right)
    }

    @Test
    fun `面板不压状态栏和键盘，画面那条和面板永远不重叠、都在窗口里`() {
        for (w in listOf(1080, 1600, 2400)) {
            for (h in listOf(1080, 1800, 2400)) {
                for (top in listOf(0, 80, 200)) {
                    for (bottom in listOf(0, 100, 600, 1000)) {
                        for (maxWidth in listOf(strip, wide)) {
                            val layout = PanelSheet.split(w, h, top, bottom, maxWidth, minVisible)
                            val p = layout.panel
                            val v = layout.video
                            val name = "${w}x${h} top=$top bottom=$bottom maxWidth=$maxWidth -> panel=$p video=$v"
                            assertTrue(name, p.left >= 0 && p.right <= w && p.width >= 0)
                            assertTrue(name, p.top >= top && p.height >= 0)
                            // 能用的高度是 0 时面板缩成 top 下面高度 0 的一条（bottom = top，比键盘的上沿还高），不算压着。
                            if (p.height > 0) assertTrue(name, p.bottom <= h - bottom)
                            assertTrue(name, v.left >= 0 && v.top >= 0 && v.right <= w && v.bottom <= h)
                            assertEquals(name, v.right, p.left, 0.01f)
                            if (p.width > 0) assertTrue(name, v.width >= minVisible)
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 返回键

    @Test
    fun `返回键的顺序是键盘和输入框、面板、退出`() {
        // 键盘开着（输入框跟着它）：先收键盘和输入框，哪怕面板也开着。
        assertEquals(BackOrder.Action.DISMISS_KEYBOARD, BackOrder.decide(keyboardShown = true, boxShown = true, panelOpen = true))
        assertEquals(BackOrder.Action.DISMISS_KEYBOARD, BackOrder.decide(keyboardShown = true, boxShown = true, panelOpen = false))
        // 键盘没开、输入框还开着（刚请求弹出键盘、系统还没报显示出来）：只收输入框。
        assertEquals(BackOrder.Action.CLOSE_BOX, BackOrder.decide(keyboardShown = false, boxShown = true, panelOpen = false))
        assertEquals(BackOrder.Action.CLOSE_BOX, BackOrder.decide(keyboardShown = false, boxShown = true, panelOpen = true))
        // 面板开着：收面板。
        assertEquals(BackOrder.Action.CLOSE_PANEL, BackOrder.decide(keyboardShown = false, boxShown = false, panelOpen = true))
        // 两样都没开：轮到退出。
        assertEquals(BackOrder.Action.EXIT, BackOrder.decide(keyboardShown = false, boxShown = false, panelOpen = false))
    }
}
