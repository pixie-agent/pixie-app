package com.p2pscreen.core.input

/**
 * 「组字回车」守卫的判定核心（故事 G）。
 *
 * 输入法组字时按回车，主流输入法自己在组字里把回车消费掉（上屏原始字母或确认候选），app 的回调收不到。
 * 但有的输入法会把回车转发出来（`InputConnection.sendKeyEvent(KEYCODE_ENTER)` 或 `performEditorAction`）。
 * 要拦的是两种「这条回车其实是组字确认」的情况：
 *
 * 1. **组字还在**：下划线（`SPAN_COMPOSING` span）还挂在输入框里，转发出来的回车/动作是输入法的组字确认。
 * 2. **组字刚结束**：有的输入法先把原始字母上屏（下划线消失），同一帧或紧接着才把确认回车转发出来——
 *    到 app 手里时组字已经没了，光看「组字还在」拦不住。和网页层守卫（`imeEnterGuard.ts`，PR #15）一样，
 *    留一个 150 毫秒的时间窗：下划线消失后短时间里输入法转发来的回车/动作，仍然算组字确认。
 *
 * 不是输入法来的回车（外接物理键盘）和界面上的按钮一律不拦——它们的语义就是「提交」。
 * 「组字结束的时刻」由界面层的 TextWatcher 记（`SPAN_COMPOSING` span 从有到无的那一次文本变化），
 * 这里只做判定，不碰 Android 类，普通 JVM 单元测试就能测（见 core 测试里的 `ImeEnterGuardTest`）。
 */
object ImeEnterGuard {
    /** 组字结束（下划线消失）后这么久以内，输入法转发来的回车/动作仍然算组字确认。与 PR #15 的网页层守卫一致。 */
    const val CONFIRM_WINDOW_MS = 150L

    /** [msSinceCompositionEnd] 的哨兵：这个输入框从没组过字（没有「结束时刻」可记）。 */
    const val NEVER_COMPOSED = -1L

    /**
     * 一条回车（或输入法动作键）要不要当组字确认拦下。
     *
     * @param composingNow          输入框此刻有没有组字（`SPAN_COMPOSING` span 还挂着）。
     * @param msSinceCompositionEnd 组字结束（下划线消失）距现在多少毫秒；从没组过字传 [NEVER_COMPOSED]。
     * @param fromIme               这条回车是不是输入法转发来的（`performEditorAction`、`InputConnection.sendKeyEvent`，
     *   或者带 `KeyEvent.FLAG_EDITOR_ACTION` / `KeyEvent.FLAG_SOFT_KEYBOARD`、设备号是
     *   `KeyCharacterMap.VIRTUAL_KEYBOARD` 的编辑框动作——三样认一样就算，因为有的输入法自己 new 事件
     *   再 `sendKeyEvent`、不打软键盘标记，但设备号仍是虚拟键盘）。物理键盘的回车传 false。
     * @return true = 拦下（不当提交处理）；false = 照常走原有逻辑。
     */
    fun shouldBlockImeEnter(
        composingNow: Boolean,
        msSinceCompositionEnd: Long,
        fromIme: Boolean,
    ): Boolean {
        // 物理键盘、界面按钮：不是组字确认，一律放行。
        if (!fromIme) return false
        // 组字还在：输入法转发出来的回车就是组字确认。
        if (composingNow) return true
        // 从没组过字：这条回车和组字无关。
        if (msSinceCompositionEnd < 0) return false
        // 时钟倒着走的异常值（负的间隔）不拦，宁可少拦不误拦正常回车。
        if (msSinceCompositionEnd >= Long.MAX_VALUE / 2) return false
        // 组字刚结束的时间窗内：输入法转发的还是确认回车（「先上屏、后确认」流程）。
        return msSinceCompositionEnd < CONFIRM_WINDOW_MS
    }
}
