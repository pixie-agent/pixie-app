package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入框这一条离窗口底边多远。
 * 0.2.4 起输入框跟着键盘走（输入法收起来了输入框就不在了，见 android/docs/phone-ux.md），这个下边距只在输入法弹出、收起的
 * 动画里用得上：动画的每一帧输入框都贴着键盘上沿，收起的动画走到最后输入法盖住的高度是 0，这时它抬着导航栏那一条：
 * 系统报给窗口的导航栏边衬，手势导航 24dp、三键导航 48dp。下面的数是 2026-12-24 在模拟器上量到的（1080 × 2400，420 dpi，Android 16）：
 * 手势导航下这一条是 63 像素，三键导航下是 126 像素；输入框的高度和正中的横坐标是 0.2.3 的多行输入框在界面上读到的。
 * 0.2.3 里工具栏的下边距（toolbarMargin）和它的两条测试随工具栏一起去掉了（工具栏换成了控制面板，见 PhoneOverlaysTest）。
 *
 * 这一条是按系统的摆法摆的，不是修哪个量到的毛病：同一台模拟器上贴着底边的输入框 24 个点都点得到（第 12 台）。
 */
class BottomBarsTest {
    private val screenWidth = 1080
    private val screenBottom = 2400
    private val gestureNavigation = 63
    private val buttonNavigation = 126
    private val boxHeight = 104
    private val boxCentreX = 413

    /** 输入框在屏幕上竖着的范围：下沿 [bottom]、上沿 [top]（上沿更小）。横着它盖住整行，导航栏那一条的左右都在它下面。 */
    private class Place(val bottom: Int, val top: Int)

    private fun place(margin: Int) = Place(screenBottom - margin, screenBottom - margin - boxHeight)

    /** 输入框的哪一部分压在导航栏那一条里：竖着的下沿到那一条的上沿之间。没压着是 0。 */
    private fun overlap(place: Place, navigation: Int) = (place.bottom - maxOf(place.top, screenBottom - navigation)).coerceAtLeast(0)

    private fun inNavigationStrip(x: Int, y: Int, navigation: Int) = y >= screenBottom - navigation && y < screenBottom && x in 0..screenWidth

    @Test
    fun `输入法收着时输入框抬到导航栏上面`() {
        // 手势导航 63 像素、三键导航 126 像素（模拟器上量到的两个数）
        assertEquals(gestureNavigation, BottomBars.boxMargin(0, gestureNavigation))
        assertEquals(buttonNavigation, BottomBars.boxMargin(0, buttonNavigation))
        // 输入框的下沿和那一条的上沿之间不留缝
        assertEquals(screenBottom - gestureNavigation, place(BottomBars.boxMargin(0, gestureNavigation)).bottom)
    }

    @Test
    fun `输入法开着时按输入法盖住的高度算`() {
        assertEquals(900, BottomBars.boxMargin(900, gestureNavigation))
        // 输入法的动画刚起步：盖住的高度还没超过导航栏，按导航栏算。
        assertEquals(gestureNavigation, BottomBars.boxMargin(40, gestureNavigation))
    }

    @Test
    fun `没拿到过边衬时贴着底边`() {
        assertEquals(0, BottomBars.boxMargin(-1, 0))
        assertEquals(0, BottomBars.boxMargin(0, 0))
        assertEquals(gestureNavigation, BottomBars.boxMargin(-1, gestureNavigation))
    }

    @Test
    fun `对照_贴着底边时输入框的下半截在导航栏那一条里`() {
        // 贴着底边（下边距 0）：手势导航下输入框有 63 像素、三键导航下整条都在那一条里。
        val flush = place(0)
        assertEquals(gestureNavigation, overlap(flush, gestureNavigation))
        assertEquals(boxHeight, overlap(flush, buttonNavigation))
        assertTrue(inNavigationStrip(boxCentreX, flush.bottom - 1, gestureNavigation))
        assertFalse(inNavigationStrip(boxCentreX, flush.top + 1, gestureNavigation))
        // 对照：那一条只算下沿上面的那些像素，不含更上面的
        assertFalse(inNavigationStrip(boxCentreX, screenBottom - gestureNavigation - 1, gestureNavigation))
    }

    @Test
    fun `抬到导航栏上面之后整条输入框都在导航栏那一条上面`() {
        val lifted = place(BottomBars.boxMargin(0, gestureNavigation))
        assertEquals(0, overlap(lifted, gestureNavigation))
        // 输入框的下沿和那一条的上沿齐平（输入框占的是下沿上面的那些像素，不含下沿这一行）。
        assertEquals(screenBottom - gestureNavigation, lifted.bottom)
        // 对照：紧接着输入框下沿的那一行已经在那一条里。
        assertTrue(inNavigationStrip(boxCentreX, lifted.bottom, gestureNavigation))
        // 输入框里从最下面一行到最上面一行、从屏幕最左边到最右边，没有一个点在那一条里：横着每 20 像素取一个点，再加两个边。
        for (navigation in listOf(gestureNavigation, buttonNavigation)) {
            val box = place(BottomBars.boxMargin(0, navigation))
            assertEquals(0, overlap(box, navigation))
            for (y in listOf(box.bottom - 1, (box.top + box.bottom) / 2, box.top)) {
                var x = 0
                while (x <= screenWidth) {
                    assertFalse("($x, $y) 在导航栏那一条里（$navigation 像素）", inNavigationStrip(x, y, navigation))
                    x += 20
                }
                assertFalse(inNavigationStrip(screenWidth, y, navigation))
            }
        }
        // 输入法收着的时候输入法盖住的高度是 0，负数也按 0 算：同一种摆法。
        assertEquals(lifted.bottom, place(BottomBars.boxMargin(-1, gestureNavigation)).bottom)
    }
}
