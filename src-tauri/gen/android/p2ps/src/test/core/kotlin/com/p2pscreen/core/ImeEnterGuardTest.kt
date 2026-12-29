package com.p2pscreen.core

import com.p2pscreen.core.input.ImeEnterGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「组字回车」守卫判定的单元测试（故事 G）。
 *
 * 判定是三输入纯函数：组字还在吗、组字结束至今几毫秒、这条回车是不是输入法来的。
 * 时间边界各取临界值前后各一例（149/150 毫秒）。
 */
class ImeEnterGuardTest {
    // ---------------------------------------------------------------- 物理键盘 / 按钮：一律不拦

    @Test
    fun `physical enter while composing is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = true, msSinceCompositionEnd = ImeEnterGuard.NEVER_COMPOSED, fromIme = false))
    }

    @Test
    fun `physical enter right after composition end is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 10, fromIme = false))
    }

    @Test
    fun `physical enter with no composition history is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = ImeEnterGuard.NEVER_COMPOSED, fromIme = false))
    }

    // ---------------------------------------------------------------- 组字还在：输入法来的拦

    @Test
    fun `ime enter while composing is blocked`() {
        assertTrue(ImeEnterGuard.shouldBlockImeEnter(composingNow = true, msSinceCompositionEnd = ImeEnterGuard.NEVER_COMPOSED, fromIme = true))
    }

    @Test
    fun `ime editor action while composing is blocked`() {
        // 动作键（performEditorAction）与回车同判：fromIme=true 即拦。
        assertTrue(ImeEnterGuard.shouldBlockImeEnter(composingNow = true, msSinceCompositionEnd = 0, fromIme = true))
    }

    // ---------------------------------------------------------------- 组字刚结束的时间窗

    @Test
    fun `ime enter same frame as composition end is blocked`() {
        assertTrue(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 0, fromIme = true))
    }

    @Test
    fun `ime enter 149ms after composition end is blocked`() {
        assertTrue(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 149, fromIme = true))
    }

    @Test
    fun `ime enter 150ms after composition end is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 150, fromIme = true))
    }

    @Test
    fun `ime enter 300ms after composition end is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 300, fromIme = true))
    }

    @Test
    fun `ime enter 1ms after composition end is blocked`() {
        assertTrue(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = 1, fromIme = true))
    }

    // ---------------------------------------------------------------- 没有组字历史 / 异常时钟

    @Test
    fun `ime enter with no composition history is not blocked`() {
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = ImeEnterGuard.NEVER_COMPOSED, fromIme = true))
    }

    @Test
    fun `inverted clock is not blocked`() {
        // 结束时刻晚于现在（时钟回拨之类的异常）：宁可放行不误拦。
        assertFalse(ImeEnterGuard.shouldBlockImeEnter(composingNow = false, msSinceCompositionEnd = -50, fromIme = true))
    }

    @Test
    fun `window constant matches the web-layer guard in PR 15`() {
        assertTrue(ImeEnterGuard.CONFIRM_WINDOW_MS == 150L)
    }
}
