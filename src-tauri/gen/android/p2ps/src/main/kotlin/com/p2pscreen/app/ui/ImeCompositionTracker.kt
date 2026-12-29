package com.p2pscreen.app.ui

import android.os.SystemClock
import android.text.Editable
import android.text.Spanned
import com.p2pscreen.core.input.ImeEnterGuard

/**
 * 记一个输入框「组字还在不在、组字什么时候结束」的观察者（故事 G）。
 *
 * 输入法的组字文字带着 `SPAN_COMPOSING` span（下划线）写在输入框里。每次文本变化之后看一眼：
 * span 挂着就是「组字还在」；span 从有到无的那一次，把当下时刻记成「组字结束时刻」。
 * 输入法「先把原始字母上屏、再转发确认回车」的流程里，回车到达时下划线已经没了，
 * 靠这个结束时刻 + [ImeEnterGuard] 的 150 毫秒时间窗才能把它认出来。
 *
 * 只在主线程上用（TextWatcher 回调和按键处理都在主线程）。判定本身在 [ImeEnterGuard]，这里只负责测量。
 * 不用 JVM 单元测试测（依赖 android.text），它的判定部分在 core 测试里测过；设备上的行为在模拟器窗口里验证。
 */
class ImeCompositionTracker {
    /** 输入框此刻有没有组字。 */
    var composingNow: Boolean = false
        private set

    /** 组字结束（下划线消失）距现在多少毫秒；从没组过字（或此刻还在组字）是 [ImeEnterGuard.NEVER_COMPOSED]。 */
    fun msSinceCompositionEnd(nowUptimeMs: Long): Long {
        if (!endedAtKnown) return ImeEnterGuard.NEVER_COMPOSED
        return nowUptimeMs - endedAtUptimeMs
    }

    /** 上一次组字消失的时刻；[endedAtKnown] 为 false 时没意义。 */
    private var endedAtUptimeMs: Long = 0

    private var endedAtKnown: Boolean = false

    /** 每次文本变化之后调（`doAfterTextChanged`）。[text] 传变化后的输入框内容。 */
    fun afterTextChanged(text: Editable?) {
        val hasComposing = text != null &&
            text.getSpans(0, text.length, Any::class.java).any { (text.getSpanFlags(it) and Spanned.SPAN_COMPOSING) != 0 }
        when {
            // 组字挂着：记「还在」，结束时刻作废（下一次结束从这次重新算）。
            hasComposing -> {
                composingNow = true
                endedAtKnown = false
            }
            // 组字刚消失：记下此刻。之前也没有组字的普通变化不动它。
            composingNow -> {
                composingNow = false
                endedAtUptimeMs = SystemClock.uptimeMillis()
                endedAtKnown = true
            }
            // 一直没组过字：维持「没有结束时刻」。
            else -> {}
        }
    }

    /** 守卫判定：输入法来的回车/动作该不该拦。物理键盘和按钮不走这里（fromIme=false 在守卫里放行）。 */
    fun shouldBlockImeEnter(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
        ImeEnterGuard.shouldBlockImeEnter(composingNow, msSinceCompositionEnd(nowUptimeMs), fromIme = true)
}
