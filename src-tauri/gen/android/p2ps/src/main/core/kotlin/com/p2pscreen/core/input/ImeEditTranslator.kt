package com.p2pscreen.core.input

/**
 * 把输入法对 `InputConnection` 的调用翻译成发给电脑的「文本」和「按键」。不依赖 Android，可以单独测试。
 *
 * ## 做法
 * 输入法以为自己在编辑一个编辑框。这里在手机上维护这个编辑框（「模型」：文字、选区、组字区，规则照框架的
 * `BaseInputConnection`），同时记着自己所知道的电脑输入框末尾（「窗口」：电脑光标在哪、最近打出去的文字）。
 *
 * - **组字中的文字只留在手机上**，电脑上看不到中间状态。输入法提交、结束组字，或者别的事打断了输入
 *   （点了画面、收起输入法、断线）时才发出去。这是有意的取舍：组字期间电脑上看不到正在说的字。
 * - **换掉电脑上已经有的字**（提交一段盖住旧文字的组字、`setComposingRegion`、撤销自动纠错、补发过的组字又被改、
 *   `replaceText`、换掉选区）：旧文字在电脑光标旁边（光标前的用退格，光标后的用向后删除）就删掉再发新文字；
 *   删不了（光标离得远、不知道光标在哪、太久没用过、这段字不是手机发的或者手机已经不认了、超出跟踪上限）就
 *   **不发新文字**——发出去正是要修的重复——电脑上保持原来的文字，并告诉用户这处改动没有发出去。
 * - 输入法**明确要求删除**（`deleteSurroundingText`、退格键）：照框架的规矩——`deleteSurroundingText` 不碰组字区，
 *   删它前后的字；按键删的是光标旁边的一个字。要删的组字文字还没发到电脑上时不发按键，发过去了就按键。
 *   说不清要跨过哪段字时不按。
 * - **窗口里只有手机自己打出去的文字**（最多最近 [MAX_TRACKED_CHARS] 个）。点过画面、发过控制面板按键或方向键、
 *   电脑焦点变过、断过线之后窗口作废，直到手机下一次打字。退格只删窗口里的字。
 * - 电脑上一次退格删掉的是一个字（字素簇），不是一个码点：数按键按 [Graphemes] 算。
 *
 * ## 线程
 * 公开的方法可以在任何线程上调用（输入法在主线程，断线、焦点报告在会话线程）。
 * 回调（[onNotice]、[onRestartInput]）在调用方的线程上被调用。
 */
class ImeEditTranslator(
    private val onText: (String) -> Unit,
    private val onKey: (Key) -> Unit,
    /** 输入闸门关闭时为 false：这时什么都不发。 */
    private val canSend: () -> Boolean = { true },
    /** 单调的时钟（毫秒），用来判断窗口是不是太久没用过。 */
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** 没能发到电脑上的文字，界面要告诉用户。 */
    enum class Notice {
        /** 一段组字文字没发出去（断线、电脑暂停了控制）。 */
        UNSENT,

        /** 回头改写已上屏的文字，旧文字删不了：新文字没发，电脑上还是原来的文字。 */
        NOT_APPLIED,
    }

    var onNotice: (Notice, String) -> Unit = { _, _ -> }

    /** 组字状态被这里改掉了（补发、取消），输入法需要重新开始输入。 */
    var onRestartInput: () -> Unit = {}

    /** 诊断日志：只记类型、位置、长度，不记内容。 */
    var trace: ((String) -> Unit)? = null

    // ------------------------------------------------------------------ 给输入连接的方法

    @Synchronized
    fun commitText(source: CharSequence?, newCursorPosition: Int = 1): Boolean {
        enter()
        val value = source?.toString() ?: ""
        if (!canSend()) return true
        trace?.invoke("commit len=${value.length} cursor=$newCursorPosition composing=${composing()}")
        val forgotten = dropped
        dropped = null
        val hasComposing = composing()
        val a = if (hasComposing) compStart else selMin()
        val b = if (hasComposing) compEnd else selMax()
        val typed = if (hasComposing) slice(a, b) else ""
        if (forgotten != null && value == forgotten && !hasComposing && a == b) {
            // 刚才没能发出去、已经告诉过用户的那段文字，输入法又提交了一遍：不再发。
            return true
        }
        if (hasComposing && composingSettled && value == typed) {
            // 这段文字定稿过了（发出去了，或者发不了、已经告诉过用户），输入法现在只是把它提交：不再发什么，
            // 光标按这次提交的 newCursorPosition 落（输入法可能先用方向键挪过光标）。
            clearComposing()
            composingOnHost = false
            revertable = null
            val caret = caretAfter(a, b, value, newCursorPosition)
            setCaret(caret)
            settle(caret)
            return true
        }
        val caret = caretAfter(a, b, value, newCursorPosition)
        val applied = replace(a, b, value, caret, own = composingOnHost)
        clearComposing()
        composingOnHost = false
        // 上屏的词被输入法改写过：接下来它可能要撤销自动纠错。
        revertable = if (hasComposing && applied && typed.isNotEmpty() && typed != value) {
            Revertable(a, a + value.length, typed)
        } else {
            null
        }
        trim()
        return true
    }

    @Synchronized
    fun setComposingText(source: CharSequence?, newCursorPosition: Int = 1): Boolean {
        enter()
        val value = source?.toString() ?: ""
        if (!canSend()) return true
        trace?.invoke("compose len=${value.length} cursor=$newCursorPosition composing=${composing()}")
        dropped = null
        val hasComposing = composing()
        if (!hasComposing && revertAutocorrect(value, newCursorPosition)) return true
        val a = if (hasComposing) compStart else selMin()
        val b = if (hasComposing) compEnd else selMax()
        val caret = caretAfter(a, b, value, newCursorPosition)
        if (hasComposing && composingOnHost) {
            // 这段组字文字已经在电脑上（补发过）：改写要马上同步过去。
            composingOnHost = revise(a, b, value, own = true)
        } else {
            // 组字文字不在电脑上：只改手机上的。记下它替掉的是电脑上的什么字。
            carve(a, b)
            composeOver(a, b, value, hostContent(a, b), caret)
            return true
        }
        text.replace(a, b, value)
        if (value.isEmpty()) clearComposing()
        setComposing(a, value, a + value.length)
        revertable = null
        setCaret(caret)
        settle(selMin())
        return true
    }

    @Synchronized
    fun finishComposingText(): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("finish composing=${composing()}")
        dropped = null
        if (!composing()) return true
        if (composingOnHost) {
            // 文字已经在电脑上：只是不再组字。
            clearComposing()
            composingOnHost = false
            revertable = null
            settle(selMin())
            return true
        }
        val a = compStart
        val b = compEnd
        revise(a, b, slice(a, b))
        clearComposing()
        composingOnHost = false
        revertable = null
        settle(selMin())
        return true
    }

    @Synchronized
    fun setComposingRegion(start: Int, end: Int): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("region $start $end composing=${composing()}")
        dropped = null
        if (composing()) finishComposingText()
        revertable = null
        val a = start.coerceIn(PADDING.length, length())
        val b = end.coerceIn(PADDING.length, length())
        if (a == b) clearComposing() else {
            compStart = minOf(a, b)
            compEnd = maxOf(a, b)
            composingPending = false
            composingSettled = false
        }
        composingOnHost = false
        return true
    }

    @Synchronized
    fun setSelection(start: Int, end: Int): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("select $start $end")
        dropped = null
        // 越界就忽略（框架的规矩）。落在填充里的当作用户文字的开头。
        if (start < 0 || end < 0 || start > length() || end > length()) return true
        revertable = null
        selStart = start.coerceAtLeast(PADDING.length)
        selEnd = end.coerceAtLeast(PADDING.length)
        // 选区两端里，打字会落在 end 那一端。
        if (!goTo(end)) caretValid = false
        return true
    }

    @Synchronized
    fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        deleteAround(beforeLength, afterLength, codePoints = false, aroundComposing = true)

    @Synchronized
    fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        deleteAround(beforeLength, afterLength, codePoints = true, aroundComposing = true)

    /** Android 13 的 `InputConnection.replaceText`：不留下组字区地换掉一段文字。 */
    @Synchronized
    fun replaceText(start: Int, end: Int, source: CharSequence?, newCursorPosition: Int): Boolean {
        enter()
        if (!canSend()) return true
        require(start >= 0 && end >= 0) { "start and end must be non-negative" }
        val value = source?.toString() ?: ""
        trace?.invoke("replaceText $start $end len=${value.length}")
        dropped = null
        // 框架只是去掉组字区：这里组字文字还没发，先定稿。
        if (composing()) finishComposingText()
        revertable = null
        val a = minOf(start, end).coerceIn(PADDING.length, length())
        val b = maxOf(start, end).coerceIn(PADDING.length, length())
        replace(a, b, value, caretAfter(a, b, value, newCursorPosition))
        return true
    }

    /** 输入法发来的退格键。 */
    @Synchronized
    fun pressBackspace(): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("key backspace composing=${composing()}")
        if (insideComposing()) return deleteInsideComposing(1, 0)
        if (selStart != selEnd) return deleteSelection()
        return deleteAround(1, 0, codePoints = false, aroundComposing = false)
    }

    /** 编辑框里有选区时按退格 / 向前删除：删掉的是选区（框架的按键处理不看组字区）。 */
    private fun deleteSelection(): Boolean {
        trace?.invoke("delete selection")
        val a = selMin()
        replace(a, selMax(), "", a)
        return true
    }

    /** 输入法发来的向前删除（Delete）键。 */
    @Synchronized
    fun pressForwardDelete(): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("key forward delete composing=${composing()}")
        if (composing() && selStart == selEnd && selStart >= compStart && selStart < compEnd) {
            return deleteInsideComposing(0, 1)
        }
        if (selStart != selEnd) return deleteSelection()
        return deleteAround(0, 1, codePoints = false, aroundComposing = false)
    }

    /**
     * 输入法发来的回车键：先把待发的组字发出去，再发回车。模型里和多行编辑框一样插入一个换行。
     * 组字还在、或刚结束 150 毫秒内（故事 G，[ImeEnterGuard]）：这条回车是输入法的组字确认——
     * 组字文字照常定稿发出（走现有的文字通道），回车本身不转发（电脑上不换行、不提交）。
     */
    @Synchronized
    fun pressEnter(): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("key enter composing=${composing()}")
        if (wouldBlockImeEnter()) {
            trace?.invoke("key enter blocked by guard composing=${composing()} sinceEnd=${msSinceCompositionEnd()}")
            if (composing()) finishComposingText()
            return true
        }
        dropped = null
        if (composing()) finishComposingText()
        revertable = null
        if (selStart != selEnd) {
            // 有选区：和编辑框一样，选区换成一个换行。
            replace(selMin(), selMax(), "\n", selMin() + 1)
        } else {
            val at = selMin()
            typeInto(at, at, "\n")
            text.insert(at, "\n")
            setCaret(at + 1)
        }
        return true
    }

    /** 输入法的「完成 / 发送 / 搜索」等动作键：先把待发的组字发出去，再发回车。模型里不插入换行。
     *  组字还在、或刚结束 150 毫秒内（故事 G）：这是组字确认——组字文字照常定稿发出，回车键不发给电脑。 */
    @Synchronized
    fun performEditorAction(): Boolean {
        enter()
        if (!canSend()) return true
        trace?.invoke("editor action composing=${composing()}")
        if (wouldBlockImeEnter()) {
            trace?.invoke("editor action blocked by guard composing=${composing()} sinceEnd=${msSinceCompositionEnd()}")
            if (composing()) finishComposingText()
            return true
        }
        dropped = null
        if (composing()) finishComposingText()
        revertable = null
        press(Key.ENTER)
        forget()
        return true
    }

    /**
     * 输入法用方向键左右移动光标。模型里的光标等这个按键真的要发出去时（[onExternalEvent]）才挪：
     * 那时要先处理待发的组字文字，处理的时候光标还在原处。电脑上的按键由调用方照常转发。
     */
    @Synchronized
    fun moveCaret(delta: Int) {
        enter()
        if (!canSend()) return
        trace?.invoke("move caret $delta")
        dropped = null
        revertable = null
        // 电脑上的光标从它现在的位置挪一个字：有选区时它在选区的末尾那一头（[setSelection] 把它带过去的）。
        pendingMove = stepped(delta)
    }

    /** [moveCaret] 记下的、还没跟到电脑上的光标位置；-1 表示没有。 */
    private var pendingMove = -1


    /** 模型的光标从选区末尾那一头挪 [delta] 个字（-1、1）之后的位置。 */
    private fun stepped(delta: Int): Int {
        val at = selMax()
        return if (delta < 0) {
            Graphemes.floor(slice(0, at), at - 1).coerceAtLeast(PADDING.length)
        } else {
            at + Graphemes.ceil(slice(at, length()), 1)
        }
    }

    // ------------------------------------------------------------------ 不是输入法调用的

    /** 输入法被收起来了：待发的组字文字发出去，并让输入法重新开始。 */
    @Synchronized
    fun onImeHidden() {
        enter()
        if (!canSend() || !composing() || composingSettled) return
        trace?.invoke("ime hidden -> flush")
        flush()
        onRestartInput()
    }

    /**
     * 一个不是输入法的输入事件将要发出（控制面板按键、手势、物理键盘）。它可能挪动电脑上的光标或者换输入框：
     * 待发的组字文字先发出去，之后不再认为自己知道电脑输入框的末尾。
     */
    @Synchronized
    fun onExternalEvent(event: InputEvent) {
        val pending = pendingMove
        enter()
        if (forwarding || !canSend()) return
        when (event) {
            is InputEvent.Click, is InputEvent.ButtonDown -> interrupted()
            is InputEvent.KeyPress -> when (event.key) {
                // 不带修饰键的方向键落点是知道的，接着跟；带修饰键的是选字、跳词之类，落点说不清。
                Key.LEFT, Key.RIGHT -> if (event.mods.isEmpty()) arrow(event.key, pending, restart = true) else interrupted()
                Key.BACKSPACE -> {
                    flushAndRestart()
                    mirrorDelete(before = true)
                }

                Key.DELETE -> {
                    flushAndRestart()
                    mirrorDelete(before = false)
                }

                Key.ESCAPE -> if (composing()) cancelComposing() else revertable = null
                else -> interrupted()
            }

            // 输入法和物理键盘的按键走 `RemoteActivity`，是「按下」「松开」两个事件：按下时处理，松开不改文字
            // （它的按下已经处理过了）。输入法的方向键在接入层已经调过 [moveCaret]。
            is InputEvent.KeyDown -> if ((event.key == Key.LEFT || event.key == Key.RIGHT) && event.mods.isEmpty()) {
                // 不让输入法重新开始，见 [arrow]。
                arrow(event.key, pending, restart = false)
            } else {
                interrupted()
            }

            is InputEvent.KeyUp -> Unit

            is InputEvent.Text -> interrupted()

            // 移动、滚动、松开鼠标键、修饰键不改变文字。
            else -> Unit
        }
    }

    /**
     * 一个不带修饰键的方向键将要发出去（[Key.LEFT] 或 [Key.RIGHT]）：它一次挪一个字，电脑光标挪到了哪里是知道的，
     * 接着跟它（之后新文字照输入法的光标放）。可是旧文字还是不删，直到重新发过文字（[stale]）。
     * [pending] 是 [moveCaret] 记下的位置；控制面板的方向键和物理键盘没有那一步，按挪一个字算。
     *
     * [restart]：发完文字要不要让输入法重新开始。控制面板的方向键（按一下）要。输入法自己发来的方向键（按下、松开两个事件）
     * 不要：输入法这时往往还有调用在路上，让输入法重新开始会让旧的输入连接被系统停用，路上的调用（包括这个键的松开）
     * 被丢掉（模拟器上见过：`sendKeyEvent on inactive InputConnection`）。组字区在发完文字之后留着，输入法接着改、接着提交
     * 同一段文字都有对应的处理，不需要重新开始。
     */
    private fun arrow(key: Key, pending: Int, restart: Boolean) {
        val from = selMax()
        val move = if (pending >= 0) pending else stepped(if (key == Key.LEFT) -1 else 1)
        if (restart) flushAndRestart() else flush()
        stale = true
        revertable = null
        // 电脑上的按键由调用方照常转发，模型里的光标跟着它挪。按键之前电脑光标不在模型的位置上时，挪完就不认得了。
        val followed = caretValid && hostCaret == from
        setCaret(move)
        if (followed) hostCaret = move else caretValid = false
    }

    /** 电脑上报了焦点变化：换过输入框或者输入位置，之前记下的末尾不能再用了。 */
    @Synchronized
    fun onHostFocusChanged() {
        enter()
        if (!canSend()) return
        trace?.invoke("host focus changed -> forget")
        forget()
    }

    /** 连接断开、电脑暂停了控制、离开远程画面：能发的组字文字先发出去，发不出去的告诉界面，窗口作废。 */
    @Synchronized
    fun reset() {
        enter()
        trace?.invoke("reset composing=${composing()} sendable=${canSend()}")
        if (composing()) {
            if (canSend()) {
                flush()
            } else {
                val a = compStart
                val b = compEnd
                val value = slice(a, b)
                cut(a, b)
                if (selStart > a) selStart = minOf(selStart, a)
                if (selEnd > a) selEnd = minOf(selEnd, a)
                endComposing()
                dropped = value
                onNotice(Notice.UNSENT, value)
                // 让输入法从手机上现在的样子重新开始，免得它把这段文字再提交一遍。
                onRestartInput()
            }
        }
        forget()
    }

    /** 新的界面接上了输入法：从空的编辑框开始。 */
    @Synchronized
    fun restart() {
        enter()
        reset()
        text.setLength(0)
        text.append(PADDING)
        selStart = PADDING.length
        selEnd = PADDING.length
        endComposing()
        cells = emptyList()
        caretValid = false
        revertable = null
        dropped = null
        // 全新编辑框：连「组字刚结束」的记忆也清掉，守卫从「从没组过字」开始（故事 G）。
        lastCompositionEndAtMs = ImeEnterGuard.NEVER_COMPOSED
    }

    // ------------------------------------------------------------------ 给接入点读的状态（输入法靠它回答「光标前面是什么」）

    val editorText: String get() = text.toString()
    val selectionStart: Int get() = selStart
    val selectionEnd: Int get() = selEnd
    val composingStart: Int get() = compStart
    val composingEnd: Int get() = compEnd

    // ------------------------------------------------------------------ 模型：输入法眼里的编辑框

    private val text = StringBuilder(PADDING)
    private var selStart = PADDING.length
    private var selEnd = PADDING.length
    private var compStart = -1
    private var compEnd = -1

    /** 组字最近一次消失的时刻（[now] 时钟的毫秒）；[ImeEnterGuard.NEVER_COMPOSED] = 从没组过字。回车守卫用（故事 G）。 */
    private var lastCompositionEndAtMs = ImeEnterGuard.NEVER_COMPOSED

    /** 当前的组字文字已经在电脑上了（被补发过，输入法还在组合它）。 */
    private var composingOnHost = false

    /** 当前组字区盖住的是电脑上已有的字，并且组字文字和电脑上的不一样（改动还没发）。 */
    private var composingPending = false

    /** 这段组字文字已经定稿过了（发出去了，或者发不了、已经告诉过用户）：输入法再提交它时不再做什么。 */
    private var composingSettled = false

    private fun length() = text.length
    private fun slice(a: Int, b: Int) = text.substring(a, b)
    private fun selMin() = minOf(selStart, selEnd)
    private fun selMax() = maxOf(selStart, selEnd)
    private fun setCaret(p: Int) {
        selStart = p
        selEnd = p
    }

    private fun composing() = compStart >= 0 && compEnd > compStart

    /** 组字结束距现在多少毫秒；从没组过字时是 [ImeEnterGuard.NEVER_COMPOSED]（守卫的哨兵）。 */
    private fun msSinceCompositionEnd(): Long {
        val at = lastCompositionEndAtMs
        if (at < 0) return ImeEnterGuard.NEVER_COMPOSED
        return now() - at
    }

    /**
     * 这条输入法转发的回车/动作键要不要按组字确认拦下（故事 G）。判定与入口 1/5 用的是同一个
     * [ImeEnterGuard]：组字还在 → 拦；组字刚结束 150 毫秒内 → 拦；其余放行。
     * 直通路径上调用它的两个口（[pressEnter]、[performEditorAction]）只可能来自输入法
     * （`InputConnection` 只接输入法，物理键盘走 [onExternalEvent]），所以 `fromIme` 恒为 true。
     * internal 是给回放测试用的：剧本按它识别「守卫有意与系统规则不同」的那一步。
     *
     * 给以后要把这条通道接回界面的人：直通输入（app 模块 ImeBridge 那条路）自 0.2.3 起没有接到界面上，
     * 现在也没有——接回界面等于恢复一个被移除的输入方式，要主人批准；批准之后、发布以前，
     * 要补做设备上的验证：组字中的回车不得让电脑侧提交或换行（G4 的三条验收）。
     */
    internal fun wouldBlockImeEnter(): Boolean =
        ImeEnterGuard.shouldBlockImeEnter(composing(), msSinceCompositionEnd(), fromIme = true)

    private fun setComposing(start: Int, value: CharSequence?, end: Int) {
        compStart = start
        compEnd = if (value == null || value.isEmpty()) start else end
        composingPending = false
        composingSettled = false
    }

    private fun clearComposing() {
        // 组字从有到无的这一刻要记下（回车守卫的 150 毫秒窗从这儿起算）；本来就没组字时不动它。
        if (composing()) lastCompositionEndAtMs = now()
        compStart = -1
        compEnd = -1
        composingPending = false
        composingSettled = false
    }

    private fun endComposing() {
        clearComposing()
        composingOnHost = false
    }

    /**
     * 框架的规则（`BaseInputConnection.replaceText` 先把光标放到 `newCursorPosition` 指的地方，
     * `SpannableStringBuilder.replace` 再带着它走）：把 [a, b) 换成长 [len] 的文字之后，光标落在哪。
     */
    private fun caretAfter(a: Int, b: Int, value: String, n: Int): Int {
        val len = value.length
        // 框架算出来的位置可能落在一个字的中间（代理对、emoji 序列）。电脑上的光标只能落在字的边界上：
        // 往回指的退到这个字的开头，往后指的进到这个字的末尾。
        val raw = if (n > 0) b + n - 1 else a + n
        val all = text.toString()
        val pre = when {
            raw < a -> Graphemes.snapLeft(all, raw.coerceIn(PADDING.length, length()))
            raw > b -> Graphemes.snapRight(all, raw.coerceIn(0, length()))
            else -> raw
        }
        val caret = if (len > 0) {
            when {
                // 新文字前面没有字要跨过去时（newCursorPosition 是 1，或者它指到了开头），光标落在插入点上：
                // 插入之后框架把它挪到新文字的后面（BaseInputConnection 只在 0 时挪回前面）。
                a == b -> if (n == 0) a else if (pre >= a) a + len + (pre - a) else pre
                pre < a -> pre
                pre == a -> a
                pre < b -> a + Graphemes.floor(value, ((pre - a).toLong() * len / (b - a)).toInt())
                else -> a + len + (pre - b)
            }
        } else if (a == b) {
            pre
        } else {
            minOf(pre, a)
        }
        return caret.coerceIn(PADDING.length, length() - (b - a) + len)
    }

    private fun stepBack(from: Int, count: Int): Int {
        var i = from
        repeat(count) {
            if (i > 0) {
                i--
                if (i > 0 && text[i].isLowSurrogate()) i--
            }
        }
        return i
    }

    private fun stepForward(from: Int, count: Int): Int {
        var i = from
        repeat(count) {
            if (i < length()) {
                i++
                if (i < length() && text[i - 1].isHighSurrogate()) i++
            }
        }
        return i
    }

    // ------------------------------------------------------------------ 窗口：手机所知道的电脑输入框末尾

    /**
     * 模型里 [start, end) 这一段在电脑上的样子。
     * `host == null`：电脑上就是模型里的这段文字。`""`：电脑上没有字（没发出去的组字文字、宿主会丢掉的控制字符）。
     * 其他：电脑上这段位置是 `host` 里的文字，和模型里的不一样（被改写的旧文字）。
     */
    private class Cell(val start: Int, val end: Int, val host: String?)

    /** 从旧到新；零宽的一格（start == end）表示电脑上在它前面有一段模型里没有的文字。 */
    private var cells: List<Cell> = emptyList()

    /** 上一次有输入法调用或者输入事件的时间。太久没用过，窗口就不再拿来删字（见 [IDLE_MS]）。 */
    private var lastActive = now()

    /**
     * 窗口太久没用过：电脑前的用户可能自己动过光标、换过输入框（宿主只在焦点状态变化时才报告，手机不知道）。
     * 这之后不再用退格改旧文字，直到手机下一次打字。
     */
    private var stale = false

    /** 电脑光标在模型里的位置；[caretValid] 为 false 时不知道。 */
    private var hostCaret = 0
    private var caretValid = false

    private var touchedExplicit = false

    private fun size(c: Cell) = c.host?.length ?: (c.end - c.start)

    private fun normalize(list: List<Cell>): List<Cell> {
        val out = ArrayList<Cell>(list.size)
        for (c in list.sortedBy { it.start }) {
            if (c.start == c.end && c.host == null) continue
            val last = out.lastOrNull()
            if (last != null && last.host == null && c.host == null && last.end == c.start) {
                out[out.size - 1] = Cell(last.start, c.end, null)
            } else {
                out.add(c)
            }
        }
        return out
    }

    /** 跟踪的字超过上限：从最旧的开始不认。正在组合的那一段只要自己不超限就留着。 */
    private fun enforceCap() {
        var total = 0
        for (c in cells) total += size(c)
        if (total <= MAX_TRACKED_CHARS) return
        val kept = cells.filter { c -> c.start < compEnd && c.end > compStart && size(c) <= MAX_TRACKED_CHARS }
        var room = MAX_TRACKED_CHARS
        for (c in kept) room -= size(c)
        val out = ArrayList<Cell>(cells.size)
        // 从新的往旧的留。
        for (c in cells.asReversed()) {
            val s = size(c)
            when {
                kept.contains(c) || room <= 0 -> Unit

                s <= room -> {
                    out.add(c)
                    room -= s
                }

                // 一整段新打出去的文字自己就超了：只认它最后那一截。
                c.host == null -> {
                    out.add(Cell(c.end - room, c.end, null))
                    room = 0
                }

                else -> room = 0
            }
        }
        for (c in kept) out.add(c)
        cells = normalize(out)
    }

    /**
     * 模型里 [a, b) 换成了长 [length] 的新文字之后，窗口跟着变。[fresh] 是新文字在电脑上的格子。
     * 被换掉的范围外的文字电脑上没动，两头原来的格子留着。
     */
    /**
     * 把横跨 [a] 或者 [b] 的旧文字块在那一刀切开（电脑上的字按字数比例分给两段；长度相同时就是同样位置的那一段）。
     * 之后模型范围 [a, b) 两头都落在格子边上，[hostContent] 能说出这一段在电脑上是什么。
     */
    private fun carve(a: Int, b: Int) {
        val out = ArrayList<Cell>(cells.size + 2)
        for (c in cells) {
            val cuts = listOf(a, b).filter { it > c.start && it < c.end }.sorted()
            if (c.host.isNullOrEmpty() || cuts.isEmpty()) {
                out.add(c)
                continue
            }
            var start = c.start
            for (at in cuts) {
                out.add(Cell(start, at, partHost(c, start, at)))
                start = at
            }
            out.add(Cell(start, c.end, partHost(c, start, c.end)))
        }
        cells = out
    }

    /** 一块旧文字里对应模型范围 [a, b) 的那一段。 */
    private fun partHost(c: Cell, a: Int, b: Int): String {
        val host = c.host!!
        val n = maxOf(Graphemes.count(slice(c.start, c.end)), 1)
        val m = Graphemes.count(host)
        val from = if (a == c.start) 0 else ((Graphemes.count(slice(c.start, a)).toLong() * m + n - 1) / n).toInt()
        val to = if (b == c.end) m else (Graphemes.count(slice(c.start, b)).toLong() * m / n).toInt()
        return Graphemes.first(Graphemes.drop(host, from.coerceIn(0, m)), (to - from).coerceIn(0, m - from.coerceIn(0, m)))
    }

    /** 从模型里删掉 [a, b)：先把横跨两头的旧文字块切开（格子的位置还是删除之前的），再删文字、挪窗口、缩组字区。 */
    private fun cut(a: Int, b: Int) {
        carve(a, b)
        clipComposing(a, b, 0)
        text.delete(a, b)
        rebase(a, b, 0, emptyList())
    }

    private fun rebase(a: Int, b: Int, length: Int, fresh: List<Cell>, moveCaret: Boolean = true) {
        val delta = length - (b - a)
        carve(a, b)
        val out = ArrayList<Cell>(cells.size + fresh.size)
        for (c in cells) {
            if (c.start == c.end) {
                when {
                    c.start > a && c.start < b -> Unit
                    c.start >= b && a != b -> out.add(Cell(c.start + delta, c.end + delta, c.host))
                    else -> out.add(c)
                }
            } else if (c.end <= a) {
                out.add(c)
            } else if (c.start >= b) {
                out.add(Cell(c.start + delta, c.end + delta, c.host))
            } else {
                if (c.start < a) out.add(Cell(c.start, a, c.host))
                if (c.end > b) out.add(Cell(b + delta, c.end + delta, c.host))
            }
        }
        if (moveCaret && caretValid && hostCaret > b) {
            // 电脑光标在被换掉的那一段后面：模型里的位置跟着挪（电脑上它没动）。
            hostCaret += delta
        } else if (moveCaret && caretValid && a <= hostCaret) {
            val added = fresh.filter { it.start < b + delta && it.end > a }
            val notOnHost = added.isNotEmpty() && added.all { it.host != null && it.host.isEmpty() }
            if (notOnHost) {
                // 这一段在电脑上没有字（没发出去的组字文字，长短变了也是）：模型里从 a 到 b 的各个位置在电脑上都是
                // 同一个位置，电脑光标不动，记下的位置并到这一段的开头。
                if (hostCaret <= b) hostCaret = a
            } else {
                // 电脑上这一段换了（换成长度不同的旧文字块，或者被删掉）：光标在它后面就跟着到新的右边缘，在它前面就留在前面。
                hostCaret = if (hostCaret == b) b + delta else a
            }
        }
        out.addAll(fresh)
        cells = normalize(out)
        enforceCap()
    }

    /** 模型范围 [a, b) 对应的电脑上的文字。有任何一段不是手机此刻跟踪着的就返回 null。 */
    private fun hostContent(a: Int, b: Int): String? {
        if (a > b) return ""
        val out = StringBuilder()
        var at = a
        for (c in cells) {
            if (c.start == c.end) {
                if (c.start <= b && (if (a == b) c.start >= a else c.start > a)) out.append(c.host ?: "")
                continue
            }
            if (c.end <= a) continue
            if (c.start >= b) break
            if (c.start > at) return null
            when {
                c.host == null -> out.append(slice(maxOf(c.start, at), minOf(c.end, b)))
                // 电脑上没有字的格子（没发出去的组字文字）：只跨过它的一部分也没关系，电脑上这里本来就是空的。
                c.host.isEmpty() -> Unit
                else -> {
                    if (c.start < at || c.end > b) return null
                    out.append(c.host)
                }
            }
            at = maxOf(at, minOf(c.end, b))
        }
        return if (at >= b) out.toString() else null
    }

    /** 模型范围 [a, b) 是不是手机自己打出去、此刻还认着的字，原样在电脑上。 */
    private fun trackedAsIs(a: Int, b: Int): Boolean {
        var at = a
        for (c in cells) {
            if (c.end <= a) continue
            if (c.start >= b) break
            // 不是模型里的字：没发出去的、改写没发出去的旧文字、电脑上多出来的字。
            if (c.host != null) return false
            if (c.start > at) return false
            at = c.end
        }
        return at >= b
    }

    /**
     * 模型范围 [a, b) 里有手机没跟着的字（窗口作废之前打的）：把它当成电脑上已有的字记下来，
     * 之后要删它或者改它时才说得出电脑上原来是什么。
     */
    private fun adopt(a: Int, b: Int) {
        val added = ArrayList<Cell>(2)
        var at = a
        for (c in cells) {
            if (c.start >= b) break
            if (c.end > a) {
                if (c.start > at) added += Cell(at, c.start, slice(at, c.start))
                at = maxOf(at, c.end)
            }
        }
        if (at < b) added += Cell(at, b, slice(at, b))
        if (added.isNotEmpty()) cells = normalize(cells + added)
    }

    /** 模型位置 [p] 到 [q] 之间电脑上的文字。中间有手机不知道的字就返回 null。 */
    private fun contentBetween(p: Int, q: Int): String? {
        if (p >= q) return ""
        val out = StringBuilder()
        var at = p
        for (c in cells) {
            if (c.start == c.end) {
                if (c.start > p && c.start <= q) out.append(c.host ?: "")
                continue
            }
            if (c.end <= p) continue
            if (c.start >= q) break
            if (c.start > at) return null
            when {
                c.host == null -> out.append(slice(maxOf(c.start, at), minOf(c.end, q)))
                // 电脑上没有字的格子：只跨过它的一部分也没关系，电脑上这里本来就是空的。
                c.host.isEmpty() -> Unit
                else -> {
                    // 只跨过一部分改写过的旧文字：说不清电脑光标会落在哪。
                    if (c.start < at || c.end > q) return null
                    out.append(c.host)
                }
            }
            at = maxOf(at, minOf(c.end, q))
        }
        return if (at >= q) out.toString() else null
    }

    /** 电脑光标从现在的位置走到模型的 [target]：走过的文字必须都是手机知道的。走不到返回 false，光标不动。 */
    private fun goTo(target: Int): Boolean {
        if (!caretValid) return false
        var to = target
        for (c in cells) {
            if (c.host != null && c.host.isNotEmpty() && c.start < to && to < c.end) {
                // 位置在一块和电脑上不一样的旧文字中间：电脑上把它当成在这块文字后面（输入法把光标放进
                // 一段还没发出去的改写里时就这样，之后提交还是能改）。
                to = c.end
                break
            }
        }
        if (to == hostCaret) return true
        val between = contentBetween(minOf(hostCaret, to), maxOf(hostCaret, to)) ?: return false
        val key = if (to > hostCaret) Key.RIGHT else Key.LEFT
        val steps = Graphemes.count(between)
        repeat(steps) { press(key) }
        hostCaret = to
        return true
    }

    /** 窗口作废：只留下「电脑上没有字」的格子。 */
    private fun forget() {
        cells = cells.filter { it.host != null && it.host.isEmpty() }
        caretValid = false
        revertable = null
    }

    private fun enter() {
        pendingMove = -1
        val t = now()
        if (t - lastActive > IDLE_MS) stale = true
        lastActive = t
    }

    /** 光标在模型里不在一个字的中间之类说不清的位置上时，不再认它。 */
    private fun normalizeCaret() {
        if (!caretValid) return
        for (c in cells) {
            if (c.host != null && c.host.isNotEmpty() && c.start < hostCaret && hostCaret < c.end) {
                caretValid = false
                return
            }
        }
    }

    /** 模型的光标在 [caret]：电脑光标跟过去，跟不上就不认。 */
    private fun settle(caret: Int) {
        normalizeCaret()
        if (!caretValid) return
        if (!goTo(caret)) caretValid = false
    }

    // ------------------------------------------------------------------ 发给电脑

    private var forwarding = false

    private fun sendText(value: String) {
        if (!canSend() || value.isEmpty()) return
        forwarding = true
        try {
            onText(value)
        } finally {
            forwarding = false
        }
    }

    private fun press(key: Key) {
        if (!canSend()) return
        forwarding = true
        try {
            onKey(key)
        } finally {
            forwarding = false
        }
    }

    private fun backspace(count: Int) = repeat(count.coerceAtLeast(0)) { press(Key.BACKSPACE) }

    private fun forwardDelete(count: Int) = repeat(count.coerceAtLeast(0)) { press(Key.DELETE) }

    /**
     * 把模型里从 [at] 开始的 [value] 打到电脑上（电脑光标必须已经在那里）。回车、Tab 发按键，之后窗口作废
     * （单行输入框按回车会离开）；宿主会丢掉的控制字符不发。返回新文字在窗口里的格子，加到 [fresh] 里。
     */
    private fun type(at: Int, value: String, fresh: MutableList<Cell> = ArrayList()): MutableList<Cell> {
        var runStart = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val count = Character.charCount(cp)
            when {
                value[i] == '\r' || value[i] == '\n' -> {
                    if (i > runStart) typeRun(at + runStart, value.substring(runStart, i), fresh)
                    val pair = value[i] == '\r' && i + 1 < value.length && value[i + 1] == '\n'
                    val width = if (pair) 2 else 1
                    i += width
                    press(Key.ENTER)
                    // 单行输入框按回车会离开：之后不知道电脑光标在哪，之前的文字也不再认。
                    fresh.clear()
                    fresh.add(Cell(at + i - width, at + i, ""))
                    forget()
                    runStart = i
                }

                value[i] == '\t' -> {
                    if (i > runStart) typeRun(at + runStart, value.substring(runStart, i), fresh)
                    i += 1
                    press(Key.TAB)
                    fresh.clear()
                    fresh.add(Cell(at + i - 1, at + i, ""))
                    forget()
                    runStart = i
                }

                isDroppedByHost(cp) -> {
                    // 宿主会丢掉的控制字符：不发，电脑上这里没有字。
                    if (i > runStart) typeRun(at + runStart, value.substring(runStart, i), fresh)
                    i += count
                    fresh.add(Cell(at + i - count, at + i, ""))
                    runStart = i
                }

                else -> i += count
            }
        }
        if (i > runStart) typeRun(at + runStart, value.substring(runStart, i), fresh)
        return fresh
    }

    private fun typeRun(at: Int, run: String, fresh: MutableList<Cell>) {
        sendText(run)
        // 打完之后电脑光标就在这段文字后面，哪怕之前不知道光标在哪。
        hostCaret = at + run.length
        caretValid = true
        stale = false
        fresh.add(Cell(at, hostCaret, null))
    }

    /** 宿主注入文字时会丢掉的字符（Injector.swift 的 sanitizedText）。 */
    private fun isDroppedByHost(cp: Int): Boolean =
        (cp < 0x20 && cp != 0x09 && cp != 0x0A && cp != 0x0D) || cp == 0x7F || cp in 0x80..0x9F ||
            cp == 0x202D || cp == 0x202E

    // ------------------------------------------------------------------ 核心操作

    /**
     * 模型里 [a, b) 的文字换成 [value]，模型光标落在 [caret]（输入法提交、`replaceText`、换掉选区）。
     * 返回新文字是不是发到电脑上了。
     */
    private fun replace(a: Int, b: Int, value: String, caret: Int, own: Boolean = false): Boolean {
        val applied = if (a == b) {
            // 纯粹新增的文字：直接发。
            typeInto(a, a, value)
            true
        } else {
            revise(a, b, value, own)
        }
        text.replace(a, b, value)
        clipComposing(a, b, value.length)
        setCaret(caret)
        settle(caret)
        return applied
    }

    /** 模型里 [a, b) 被换成了长 [length] 的文字：组字区像框架的 `content.replace` 一样跟着缩（按键删掉选区时会用到）。 */
    private fun clipComposing(a: Int, b: Int, length: Int) {
        if (!composing()) return
        // 位置 p 前面的字被删掉了多少、多出来多少：换掉的范围里面挪到它的开头，后面的跟着挪。
        val delta = length - (b - a)
        fun moved(p: Int) = when {
            p <= a -> p
            p >= b -> p + delta
            else -> a
        }
        val start = moved(compStart)
        val end = moved(compEnd)
        // 换上来的文字算进组字区里。
        compStart = start
        compEnd = if (compEnd > a && compStart < b) maxOf(end, a + length) else end
        if (compEnd <= compStart) clearComposing()
    }

    /** 把 [value] 当成新文字打到电脑上并记进窗口。不改模型。 */
    private fun typeInto(from: Int, to: Int, value: String, fresh: MutableList<Cell> = ArrayList()) {
        if (value.isEmpty() && from == to) return
        // 不知道电脑光标在哪：打了再说，之后从这段文字重新开始跟踪。
        if (!goTo(from)) forget()
        rebase(from, to, value.length, type(from, value, fresh), moveCaret = false)
    }

    /**
     * 模型里 [a, b) 已经有字、现在要换成 [value]（输入法回头改写已上屏的字）。只发按键和文字、更新窗口；不改模型。
     * 返回 true：新文字发到电脑上了。false：没发（见类说明）。
     */
    private fun revise(a: Int, b: Int, value: String, own: Boolean = false): Boolean {
        carve(a, b)
        val onHost = hostContent(a, b)
        var h = hostCaret
        // [own]：换掉的是正在组合、已经在电脑上的那段文字（输入法还在改它）。这是打字本身，发过方向键之后也要照常同步；
        // 别的旧文字发过方向键之后不删（见 [stale]）。
        val pending = composing() && compStart == a && compEnd == b && composingPending
        if (!pending && value == slice(a, b) && (onHost == null || onHost == value)) {
            // 文字没变（只是去掉了组字标记，或者换上来的是同一段字）：什么都不用发。
            return true
        }
        val trusted = caretValid && (!stale || own)
        if (trusted && onHost != null && (h < a || h > b)) {
            // 旧文字不在电脑光标旁边（输入法回头改别处的字，光标在它后面或者前面）：光标走过去再改。
            // 中间有手机不知道的字就走不过去，那就不发。
            if (goTo(if (h > b) b else a)) h = hostCaret
        }
        val atCaret = trusted && onHost != null && h >= a && h <= b
        trace?.invoke(
            "revise $a-$b len=${value.length} host=${onHost?.length ?: -1} " +
                "caret=${if (caretValid) h else -1} onHost=${onHost != null} applied=$atCaret",
        )
        if (onHost != null && onHost.isEmpty()) {
            // 电脑上这里本来就没有字（没发出去的组字文字）：纯粹新增，直接发。
            typeInto(a, b, value)
            return true
        }
        if (!atCaret) {
            // 旧文字已经在电脑上，可是删不了（光标走不过去、不知道光标在哪、太久没用过、这段字不是手机跟踪着的）：
            // 不发（发了就是重复）。电脑上保持原来的文字，告诉用户。
            rebase(a, b, value.length, if (onHost == null) emptyList() else listOf(Cell(a, a + value.length, onHost)))
            if (caretValid) {
                when {
                    h >= b -> hostCaret = h + value.length - (b - a)
                    h <= a -> Unit
                    else -> caretValid = false
                }
            }
            notApplied += 1
            onNotice(Notice.NOT_APPLIED, value)
            return false
        }
        val fresh = ArrayList<Cell>()
        if (h == b) {
            // 旧文字紧挨在光标前面：和一段新文字一样的前缀留着，其余退格，再打新的后半截。
            val old = onHost!!
            val keep = Graphemes.commonPrefix(old, value)
            backspace(Graphemes.count(old) - keep)
            val kept = Graphemes.first(value, keep)
            hostCaret = a + kept.length
            fresh.add(Cell(a, hostCaret, null))
            type(hostCaret, Graphemes.drop(value, keep), fresh)
        } else {
            // 光标在旧文字前面或者里面：光标前的用退格，光标后的用向后删除。
            backspace(Graphemes.count(hostContent(a, h)!!))
            forwardDelete(Graphemes.count(hostContent(h, b)!!))
            hostCaret = a
            type(a, value, fresh)
        }
        revisions += 1
        if (a == b) cells = cells.filter { !(it.start == a && it.end == a && !it.host.isNullOrEmpty()) }
        rebase(a, b, value.length, fresh, moveCaret = false)
        return true
    }

    /** 没有组合区时输入法开始组字：模型里 [a, b) 换成组字文字，电脑上先不动。 */
    private fun composeOver(a: Int, b: Int, value: String, onHost: String?, caret: Int) {
        val fresh = when {
            onHost == null -> emptyList()
            value.isEmpty() && onHost.isEmpty() -> emptyList()
            else -> listOf(Cell(a, a + value.length, onHost))
        }
        // 要看的是电脑上的字会不会变：电脑上这里原来有字（就是模型里的字，或者一块改写没发出去的旧文字）才要紧。
        val was = when {
            onHost == null -> slice(a, b)
            onHost.isEmpty() -> null
            else -> onHost
        }
        val changesHost = was != null && value != was
        rebase(a, b, value.length, fresh)
        text.replace(a, b, value)
        setComposing(a, value, a + value.length)
        composingOnHost = false
        composingPending = changesHost
        revertable = null
        setCaret(caret)
        settle(selMin())
    }

    /**
     * 输入法刚上屏了一个被它改写过的词，紧接着又开始组合、内容正好是用户原来打的写法：
     * 这是在撤销自动纠错（Gboard 这样做，不一定先调 `setComposingRegion`）。把它当成组字区盖住了那个词。
     */
    private fun revertAutocorrect(value: String, cursor: Int): Boolean {
        val r = revertable ?: return false
        revertable = null
        if (value.isEmpty() || value != r.typed || r.end <= r.start) return false
        if (selMin() != r.end || selMax() != r.end) return false
        carve(r.start, r.end)
        val onHost = hostContent(r.start, r.end)
        if (onHost == null || onHost.isEmpty()) return false
        trace?.invoke("undo autocorrect ${r.start}-${r.end} -> len=${value.length}")
        composeOver(r.start, r.end, value, onHost, caretAfter(r.start, r.end, value, cursor))
        return true
    }

    /**
     * 组字文字定稿（不是输入法提交，而是被别的事打断）。文字发出去，组字区留着：
     * 输入法可能接着提交同一段文字，那时什么都不用做。
     */
    private fun flush() {
        if (!composing() || composingSettled) return
        val a = compStart
        val b = compEnd
        trace?.invoke("flush $a-$b onHost=$composingOnHost")
        composingOnHost = revise(a, b, slice(a, b))
        composingSettled = true
        revertable = null
        settle(selMin())
    }

    private fun flushAndRestart() {
        val toFlush = composing() && !composingSettled
        flush()
        if (toFlush) onRestartInput()
    }

    private fun interrupted() {
        flushAndRestart()
        forget()
    }

    /** 折叠的光标在组字区里面，或者就在组字区末尾：退格删到的是组字文字。 */
    private fun insideComposing() = composing() && selStart == selEnd && selStart > compStart && selStart <= compEnd

    /**
     * 输入法用按键删除，光标在组字区里面：删的是组字文字（退格删末尾的，向前删除删开头的），按字算、不多删。
     * 这段组字文字还没发到电脑上时什么都不发；已经在电脑上了（补发过，或者组字区是设在已上屏的文字上的）就按键。
     */
    private fun deleteInsideComposing(before: Int, after: Int): Boolean {
        val caret = selMin()
        val front = minOf(before, Graphemes.count(slice(compStart, caret)))
        val back = minOf(after, Graphemes.count(slice(caret, compEnd)))
        val from = caret - Graphemes.last(slice(compStart, caret), front).length
        val to = caret + Graphemes.first(slice(caret, compEnd), back).length
        val removed = to - from
        revertable = null
        dropped = null
        if (removed == 0) return true
        // 这段组字文字是不是原样在电脑上（补发过，或者组字区是设在手机自己打出去、还认着的字上）。
        val onHost = composingOnHost || trackedAsIs(from, to)
        trace?.invoke("delete inside composing $before $after onHost=$onHost")
        if (onHost) {
            if (!caretValid || hostCaret != caret) forget()
            backspace(front)
            forwardDelete(back)
            if (caretValid) hostCaret = from
            cut(from, to)
            if (!composing()) composingOnHost = false
        } else {
            // 组字文字不在电脑上，不发按键。它替掉的是电脑上的旧文字时，删掉的字在电脑上还有：
            // 那一段并到剩下的那块旧文字上（电脑上的字一个不少），定稿时一起删。
            adopt(from, to)
            val out = ArrayList<Cell>(cells.size)
            var overOld = false
            for (c in cells) {
                if (!c.host.isNullOrEmpty() && c.start < to && c.end > from) {
                    overOld = true
                    val start = c.start - (minOf(c.start, to) - minOf(c.start, from))
                    val end = c.end - (minOf(c.end, to) - minOf(c.end, from))
                    out.add(Cell(start, end, c.host))
                } else {
                    // 模型里的字，或者电脑上没有的字：跟着文字一起挪。
                    val start = c.start - (if (c.start > from) minOf(c.start, to) - from else 0)
                    val end = c.end - (minOf(c.end, to) - minOf(c.end, from))
                    if (start < end || c.host != null) out.add(Cell(start, end, c.host))
                }
            }
            cells = normalize(out)
            if (caretValid && hostCaret >= to) hostCaret -= removed
            text.delete(from, to)
            if (overOld) {
                composingPending = true
                compEnd -= removed
                if (compEnd <= compStart) {
                    // 全删掉了：它替掉的旧文字这时就从电脑上删掉（删不了就不发，电脑上留着）。
                    clearComposing()
                    composingOnHost = false
                    revise(from, from, "")
                }
            } else {
                compEnd -= removed
                if (compEnd <= compStart) endComposing()
            }
        }
        setCaret(from)
        return true
    }

    /** 控制面板的退格 / 向后删除已经发给了电脑：模型跟着删一个字，电脑光标要确实在模型的光标上。 */
    private fun mirrorDelete(before: Boolean) {
        if (!caretValid || selStart != selEnd) {
            forget()
            return
        }
        val at = selMin()
        touchedExplicit = false
        if (before) {
            // 用户文字的开头前面只有填充（电脑上本来就有的字）：模型里没什么可删的。
            if (at <= PADDING.length) return
            val from = Graphemes.floor(slice(0, at), at - 1)
            touchesExplicit(from, at)
            val removed = slice(from, at)
            cut(from, at)
            setCaret(from)
            hostCaret = from
            revertable = adjustRevertable(from, at, removed)
        } else {
            if (at >= length()) return
            val to = at + Graphemes.ceil(slice(at, length()), 1)
            touchesExplicit(at, to)
            cut(at, to)
            revertable = null
        }
        if (touchedExplicit) forget()
    }

    /** Esc：取消手机上的组字，不发文字。它替掉的旧文字写回模型（电脑上本来就是它）。 */
    private fun cancelComposing() {
        val a = compStart
        val b = compEnd
        carve(a, b)
        val onHost = hostContent(a, b)
        trace?.invoke("cancel composing $a-$b onHost=$composingOnHost host=${onHost?.length ?: -1}")
        if (composingOnHost || onHost == null) {
            // 已经在电脑上，或者不知道电脑上是什么：不动电脑，只是不再组字。
            clearComposing()
            composingOnHost = false
        } else {
            val back = if (onHost.isEmpty()) "" else onHost
            rebase(a, b, back.length, if (back.isEmpty()) emptyList() else listOf(Cell(a, a + back.length, null)))
            text.replace(a, b, back)
            if (selStart > a) selStart = minOf(selStart, a + back.length)
            if (selEnd > a) selEnd = minOf(selEnd, a + back.length)
            endComposing()
        }
        revertable = null
        onRestartInput()
    }

    private fun touchesExplicit(from: Int, to: Int) {
        for (c in cells) {
            if (!c.host.isNullOrEmpty() && c.start < to && c.end > from) touchedExplicit = true
        }
    }

    /**
     * 删掉光标前 [beforeLength] 个、后 [afterLength] 个字（[codePoints] 为 false 时是 UTF-16 单元）。
     * 框架的规则（`BaseInputConnection.deleteSurroundingText`）：选区和组字区都不动，删它们前后的字。
     * 按键传来的删除（[aroundComposing] 为 false）是编辑框自己的规矩：删光标旁边的字，不看组字区。
     * 按键作用在电脑光标上。
     */
    private fun deleteAround(beforeLength: Int, afterLength: Int, codePoints: Boolean, aroundComposing: Boolean): Boolean {
        enter()
        if (!canSend()) return true
        val before = beforeLength.coerceIn(0, MAX_DELETE)
        val after = afterLength.coerceIn(0, MAX_DELETE)
        trace?.invoke("delete $before $after cp=$codePoints composing=${composing()}")
        dropped = null
        var pa = selMin()
        var pb = selMax()
        if (aroundComposing && composing()) {
            pa = minOf(pa, compStart)
            pb = maxOf(pb, compEnd)
        }
        var d0 = if (codePoints) stepBack(pa, before) else maxOf(pa - before, 0)
        var d1 = if (codePoints) stepForward(pb, after) else minOf(pb + after, length())
        // 电脑上一次退格删掉的是一个字：范围扩到字的边界上，模型里也照样删整字。
        if (d0 < pa) d0 = Graphemes.floor(slice(0, pa), d0)
        d1 = pb + Graphemes.ceil(slice(pb, length()), d1 - pb)

        val caretHere = caretValid && hostCaret >= pa && hostCaret <= pb
        // 选区、组字区在电脑上有字的话，要从它一头走到另一头。
        val middle = if (pa < pb) contentBetween(pa, pb) else ""
        if (middle == null || (middle.isNotEmpty() && !caretHere)) {
            // 说不清要跨过去的那一段，或者走不过去：不按键，按键会删错。
            trace?.invoke("delete skipped (middle unknown or unreachable)")
            forget()
            return true
        }
        touchedExplicit = false
        var diverged = !caretHere
        trace?.invoke("delete range $d0-$pa $pb-$d1 middle=${middle?.length ?: -1} caretHere=$caretHere")
        if (middle.isNotEmpty() && !goTo(pa)) {
            forget()
            return true
        }
        // 模型开头的填充代表电脑上光标前面本来就有的字，每个算一个：要删多少就按多少次，哪怕模型里只有填充。
        // 填充自己不从模型里删：它的长度不变，用户文字始终从同一个位置开始。
        val inPadding = (PADDING.length - d0).coerceAtLeast(0)
        val x0 = d0 + inPadding
        val removedBefore = pa - x0
        touchesExplicit(x0, pa)
        val removed = if (selStart == selEnd) slice(x0, pa) else ""
        val pressesBefore = inPadding + presses(x0, pa)
        backspace(pressesBefore)
        if (x0 < pa) cut(x0, pa)
        pa = x0
        pb -= removedBefore
        if (caretHere) hostCaret = x0
        if (selStart >= x0 + removedBefore) selStart -= removedBefore
        if (selEnd >= x0 + removedBefore) selEnd -= removedBefore
        d1 -= removedBefore
        if (middle.isNotEmpty() && !goTo(pb)) {
            forget()
            return true
        }
        touchesExplicit(pb, d1)
        // 模型里光标后面没有字（手机只记自己打的字，电脑上光标后面可能有）：按输入法要的次数按。
        val pressesAfter = if (d1 == pb) after else presses(pb, d1)
        forwardDelete(pressesAfter)
        cut(pb, d1)
        if (touchedExplicit) diverged = true
        revertable = adjustRevertable(x0, pa + removedBefore, removed)
        if (diverged) forget()
        settle(selMin())
        return true
    }

    /**
     * 要删掉模型范围 [x0, x1) 在电脑上的字，得按多少次键。电脑上没有的字（没发出去的组字文字、控制字符）不按。
     * 电脑上的字和模型里不一样的格子（改写没发出去留下的）只能删它自己那些：要的比它有的多也不多删。
     */
    private fun presses(x0: Int, x1: Int): Int {
        if (x0 >= x1) return 0
        var total = 0
        var at = x0
        for (c in cells) {
            if (c.start >= x1) break
            if (c.end <= x0) continue
            if (c.start > at) total += Graphemes.count(slice(at, minOf(c.start, x1)))
            val from = maxOf(c.start, x0)
            val to = minOf(c.end, x1)
            val host = c.host
            if (host == null) {
                total += Graphemes.count(slice(from, to))
            } else if (host.isNotEmpty()) {
                total += minOf(Graphemes.count(slice(from, to)), Graphemes.count(host))
                touchedExplicit = true
            }
            at = maxOf(at, to)
        }
        if (at < x1) total += Graphemes.count(slice(at, x1))
        return total
    }

    /**
     * 刚上屏的词末尾被删掉了（[removed] 是删掉的那一段）：只有删的正好是词尾的分隔符（一个字）时
     * 还留着撤销自动纠错的机会。
     */
    private fun adjustRevertable(from: Int, to: Int, removed: String): Revertable? {
        val r = revertable ?: return null
        if (to != r.end || Graphemes.count(removed) != 1) return null
        if (removed.firstOrNull()?.let { it.isLetterOrDigit() } == true) return null
        r.end = from
        return if (r.end > r.start) r else null
    }

    /** 编辑框里用户文字太长时丢掉最旧的，只留填充和最近的文字。 */
    private fun trim() {
        if (length() <= MAX_BUFFER_CHARS || composing()) return
        val cut = length() - RECENT_CHARS
        val drop = cut - PADDING.length
        text.delete(PADDING.length, cut)
        val moved = ArrayList<Cell>()
        for (c in cells) {
            when {
                c.start >= cut -> moved.add(Cell(c.start - drop, c.end - drop, c.host))
                c.end > cut -> moved.add(Cell(PADDING.length, c.end - drop, c.host))
            }
        }
        cells = normalize(moved)
        if (caretValid && hostCaret >= cut) hostCaret -= drop else caretValid = false
        if (selStart >= PADDING.length && selStart < cut) selStart = PADDING.length
        if (selEnd >= PADDING.length && selEnd < cut) selEnd = PADDING.length
        revertable = null
    }

    // ------------------------------------------------------------------ 状态

    /** 刚上屏、输入法可能要撤销的那个词。 */
    private class Revertable(val start: Int, var end: Int, val typed: String)

    private var revertable: Revertable? = null

    /** 没能发出去、已经告诉过用户的那段组字文字。 */
    private var dropped: String? = null

    /** 诊断计数：回头改写已上屏的文字时，删掉旧文字发出去的次数、删不了没发的次数。 */
    var revisions: Int = 0
        private set
    var notApplied: Int = 0
        private set

    companion object {
        /** 一次 `deleteSurroundingText` 最多翻译成这么多个按键，防止异常参数造成刷屏。 */
        const val MAX_DELETE = 64

        /** 最多跟踪电脑上最近这么多个字（手机自己打出去的）。 */
        const val MAX_TRACKED_CHARS = 256

        /** 这么久没有任何输入之后，不再用退格去改电脑上已经有的字。 */
        const val IDLE_MS = 15_000L

        /**
         * 编辑框开头的填充：一个句号加一串空格，输入法认为光标前面有字、并且处于句首。每个字代表电脑上光标前面的一个字。
         * 长度始终不变，光标不放进填充里：用户自己的文字始终从 [PADDING.length] 开始（输入法按位置找它自己的字时不会错位）。
         */
        private const val PADDING_CHARS = 256
        private val PADDING = "." + " ".repeat(PADDING_CHARS)

        /** 编辑框里最多留这么多字；超出时只留填充和最近 [RECENT_CHARS] 个字。 */
        private const val MAX_BUFFER_CHARS = 1024
        private const val RECENT_CHARS = 256
    }
}
