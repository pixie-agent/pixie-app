package com.p2pscreen.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.NoCopySpan
import android.text.Selection
import android.text.Spannable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.TextAttribute
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.p2pscreen.app.R
import com.p2pscreen.app.debug.DebugHooks
import com.p2pscreen.core.input.ImeEditTranslator

/**
 * 输入法的接入点：一个 1dp 大小、可以获取焦点的空视图，输入法把它当成一个多行编辑框。
 *
 * 真正的编辑发生在电脑上。视图里不放任何文字，所有输入法的调用交给 [RemoteInputConnection]，
 * 再由 core 模块的 [ImeEditTranslator] 决定给电脑发什么（规则和状态都在那里，可以单独测试）。
 */
class ImeBridgeView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /**
     * 当前会话的输入连接。没有会话时为 null，输入法不会弹出来。
     * 换成新的连接时，旧的连接不再收到翻译器的回调。
     */
    var connection: RemoteInputConnection? = null
        set(value) {
            field?.unbind()
            field = value
            value?.bind()
        }

    /**
     * 电脑上的焦点在密码框里（宿主 `focus` 消息的 secure，PROTOCOL.md 8.7）：输入法按密码框处理，
     * 不自动更正、不建议用词、不自动大写。
     */
    var secureInput: Boolean = false
        set(value) {
            // 每一份焦点报告都会设一次：类型没变时不要打断输入法（重新开始输入会清掉它正在组合的文字）。
            if (field == value) return
            field = value
            // 输入法按开始输入时读到的那一份 EditorInfo 工作：开着的时候换了输入类型，得让它重新读一遍。
            if (hasFocus() && isAttachedToWindow) {
                DebugHooks.trace { "ime input type -> ${if (value) "password" else "text"}; restarting input" }
                @Suppress("DEPRECATION")
                context.getSystemService(InputMethodManager::class.java).restartInput(this)
            }
        }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        hideFromAccessibility()
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val conn = connection ?: return null
        outAttrs.inputType = if (secureInput) {
            // 密码框：单行，不要多行标记（和密码框的写法冲突时输入法会按普通文字处理）。
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        } else {
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return conn
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // 回到前台了：把在后台时攒下的提示拿出来。
        if (visibility == VISIBLE) connection?.showPendingNotice()
    }
}

/**
 * 输入法与远程电脑之间的输入连接：一层薄的适配。
 *
 * - 输入法的每一个调用都交给 [translator]；这里只负责把翻译器的编辑框状态（文字、选区、组合区）抄到本地缓冲区，
 *   输入法靠这个缓冲区回答「光标前面是什么」。
 * - 翻译器通知「有文字没能发到电脑上」时提示用户，并把文字复制到手机剪贴板。
 * - 输入法用按键事件发来的按键走 [onKeyEvent]（与物理键盘同一条路径）；退格、向前删除、回车和左右方向键例外，
 *   见 [sendKeyEvent]。
 *
 * 不能沿用 `BaseInputConnection` 的默认实现，那几条都会造成重复输入：
 * - `commitText`、`setComposingRegion`、`finishComposingText` 的默认实现都会调 `sendCurrentText()`，它在这个连接上
 *   把本地缓冲区（填充和之前打过的全部文字）整段当成一个按键事件送出去，并且清空缓冲区；
 * - 默认的 `endBatchEdit` 也调它；
 * - 没有组合文本时收到 `deleteSurroundingText`，默认实现会补发一个退格键。
 */
class RemoteInputConnection(
    private val view: View,
    private val translator: ImeEditTranslator,
    /** 处理一个按键事件（按下和松开各一次）。 */
    private val onKeyEvent: (KeyEvent) -> Boolean,
) : BaseInputConnection(view, false) {

    /** 本地缓冲区：翻译器那个编辑框的镜像。 */
    private val buffer: Editable = Editable.Factory.getInstance().newEditable("")

    private var batchDepth = 0
    private var bound = false
    private val main = Handler(Looper.getMainLooper())

    /** 界面不在前台时先存着的提示。 */
    private var pendingNotice: String? = null
    private var lastToastAt = 0L

    init {
        syncFromModel()
    }

    internal fun bind() {
        bound = true
        translator.onNotice = { kind, text -> onNotice(kind, text) }
        translator.onRestartInput = { restartIme() }
        translator.trace = { line -> DebugHooks.imeTrace { line } }
        syncFromModel()
    }

    internal fun unbind() {
        bound = false
        translator.onNotice = { _, _ -> }
        translator.onRestartInput = {}
        translator.trace = null
    }

    /** 输入法被收起来了：还在组字里的文字发出去（用户以为已经上屏了）。 */
    internal fun onImeHidden() {
        translator.onImeHidden()
    }

    /**
     * 只给调试包里的测试脚本用（`DebugHooks` 的 `ime action=reset`）：把手机这边记的编辑框清成刚连接时的样子，
     * 好让回放的下一段脚本从干净的状态开始。不给电脑发任何东西。
     */
    internal fun debugReset() {
        translator.restart()
        syncFromModel()
    }

    /** 把翻译器的编辑框抄到本地缓冲区。每个输入法调用之后做一次。 */
    private fun syncFromModel() {
        val model = translator.editorText
        if (!TextUtils.equals(buffer, model)) buffer.replace(0, buffer.length, model)
        buffer.removeSpan(COMPOSING)
        val cs = translator.composingStart
        val ce = translator.composingEnd
        if (cs >= 0 && ce > cs) buffer.setSpan(COMPOSING, cs, ce, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        val length = buffer.length
        Selection.setSelection(
            buffer,
            translator.selectionStart.coerceIn(0, length),
            translator.selectionEnd.coerceIn(0, length),
        )
    }

    /**
     * 本地缓冲区就是输入法眼里的编辑框：输入法问「光标前后是什么」「选中的是什么」时，框架的默认实现从这里读
     * （和修复之前一样）。不交出去的话输入法看到的一直是空的编辑框，回头改写时算出来的位置就是错的。
     */
    override fun getEditable(): Editable = buffer

    // ------------------------------------------------------------------ 文本

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        translator.commitText(text, newCursorPosition)
        syncFromModel()
        return true
    }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        translator.setComposingText(text, newCursorPosition)
        syncFromModel()
        return true
    }

    override fun finishComposingText(): Boolean {
        translator.finishComposingText()
        syncFromModel()
        return true
    }

    /** 回头改写已经上屏的字：输入法先把那段设成组合区。 */
    override fun setComposingRegion(start: Int, end: Int): Boolean {
        translator.setComposingRegion(start, end)
        syncFromModel()
        return true
    }

    /** Android 13 起：不留组合区地换掉一段文字。带上的文字属性这里用不到。 */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun replaceText(
        start: Int,
        end: Int,
        text: CharSequence,
        newCursorPosition: Int,
        textAttributes: TextAttribute?,
    ): Boolean {
        translator.replaceText(start, end, text, newCursorPosition)
        syncFromModel()
        return true
    }

    override fun setSelection(a: Int, b: Int): Boolean {
        translator.setSelection(a, b)
        syncFromModel()
        return true
    }

    // ------------------------------------------------------------------ 删除

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        translator.deleteSurroundingText(beforeLength, afterLength)
        syncFromModel()
        return true
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        translator.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        syncFromModel()
        return true
    }

    // ------------------------------------------------------------------ 按键与动作

    /**
     * 有些输入法用按键事件发退格、向前删除、回车、方向键。前三种交给翻译器（退格要和
     * `deleteSurroundingText` 走同一条规则；回车之前要先把待发的组字文字发出去）。
     * 左右方向键照常转发给电脑，手机上的光标跟着移。其余的按键走 [onKeyEvent]。
     */
    override fun sendKeyEvent(event: KeyEvent): Boolean {
        DebugHooks.trace { "ime sendKeyEvent code=${event.keyCode} action=${event.action} meta=0x${Integer.toHexString(event.metaState)}" }
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> if (down) translator.pressBackspace()

            KeyEvent.KEYCODE_FORWARD_DEL -> if (down) translator.pressForwardDelete()

            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (down) translator.pressEnter()

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // 带着修饰键的方向键（Shift + 左：选字）不改手机上的光标。
                if (down && event.metaState == 0) {
                    translator.moveCaret(if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                }
                onKeyEvent(event)
            }

            else -> if (isWholeBufferEvent(event)) {
                // 见 isWholeBufferEvent：这不是输入法的输入，不发给电脑。
                DebugHooks.imeTrace { "dropped whole-buffer key event" }
                true
            } else {
                onKeyEvent(event)
            }
        }
        syncFromModel()
        return true
    }

    /**
     * 框架的默认实现在这个连接上会把本地缓冲区整段当成一个按键事件送出来（`BaseInputConnection.sendCurrentText`：
     * 一个 `KEYCODE_UNKNOWN` 的 `ACTION_MULTIPLE` 事件，字符就是缓冲区里的全部文字）。修复之前的包没拦住它，
     * 输入法每次回头改已上屏的字，电脑上就多出一串空格和之前打过的全部文字。这里的入口都重写了，按理走不到；
     * 万一走到了，一个事件正好带着缓冲区里的全部文字时丢掉它。
     */
    private fun isWholeBufferEvent(event: KeyEvent): Boolean {
        @Suppress("DEPRECATION")
        val characters = event.characters ?: return false
        return event.keyCode == KeyEvent.KEYCODE_UNKNOWN && characters.length == buffer.length && TextUtils.equals(characters, buffer)
    }

    /** 输入法的「完成 / 发送 / 搜索」等动作键：按回车处理。 */
    override fun performEditorAction(actionCode: Int): Boolean {
        DebugHooks.trace { "ime performEditorAction $actionCode" }
        translator.performEditorAction()
        syncFromModel()
        return true
    }

    /** 连接被系统关掉（切换输入法、界面退到后台）。和框架一样：先把组字文字定稿，也就是发出去。 */
    override fun closeConnection() {
        translator.trace?.invoke("close composing=${translator.composingStart >= 0}")
        translator.finishComposingText()
        syncFromModel()
    }

    override fun performContextMenuAction(id: Int): Boolean = false

    override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false

    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? = null

    /** 输入法提交图片、文件等内容：协议只支持纯文本。 */
    override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false

    override fun getHandler(): Handler? = null

    // ------------------------------------------------------------------ 批量编辑

    /**
     * 批量编辑只维护嵌套计数。父类的实现在最外层批量编辑结束时会把编辑框里的全部内容当作
     * 文本派发出去（`ACTION_MULTIPLE`），这里必须拦住。
     */
    override fun beginBatchEdit(): Boolean {
        batchDepth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batchDepth > 0) batchDepth--
        return batchDepth > 0
    }

    // ------------------------------------------------------------------ 翻译器的回调

    /** 让输入法重新读一遍编辑框：它的组字状态已经被翻译器改掉了。 */
    private fun restartIme() {
        main.post {
            if (bound && view.isAttachedToWindow) {
                DebugHooks.imeTrace { "restart input" }
                @Suppress("DEPRECATION")
                view.context.getSystemService(InputMethodManager::class.java).restartInput(view)
            }
        }
    }

    /** 有文字没能发到电脑上。可能在任何线程上被调用。 */
    private fun onNotice(kind: ImeEditTranslator.Notice, text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onNotice(kind, text) }
            return
        }
        if (!bound) return
        DebugHooks.imeTrace { "notice $kind len=${text.length}" }
        // 密码框里的文字不往剪贴板里放。
        // 没有文字可复制（输入法要删一段、可是删不了）时只提示。
        val copied = text.isNotEmpty() && (view as? ImeBridgeView)?.secureInput != true && copyToClipboard(text)
        val count = text.codePointCount(0, text.length)
        val message = view.context.getString(
            when (kind) {
                ImeEditTranslator.Notice.UNSENT -> if (copied) R.string.ime_notice_unsent else R.string.ime_notice_unsent_plain
                ImeEditTranslator.Notice.NOT_APPLIED ->
                    if (copied) R.string.ime_notice_not_applied else R.string.ime_notice_not_applied_plain
            },
            count,
        )
        val now = SystemClock.uptimeMillis()
        // 输入法连续改同一处时，剪贴板每次都更新成最新的，提示不用每次都弹。
        if (kind == ImeEditTranslator.Notice.NOT_APPLIED && now - lastToastAt < NOTICE_INTERVAL_MS) return
        lastToastAt = now
        if (view.isAttachedToWindow && view.windowVisibility == View.VISIBLE) {
            Toast.makeText(view.context, message, Toast.LENGTH_LONG).show()
        } else {
            pendingNotice = message
        }
    }

    internal fun showPendingNotice() {
        val message = pendingNotice ?: return
        pendingNotice = null
        Toast.makeText(view.context, message, Toast.LENGTH_LONG).show()
    }

    private fun copyToClipboard(text: String): Boolean {
        val clipboard = view.context.getSystemService(ClipboardManager::class.java) ?: return false
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("Pixie", text))
            true
        } catch (e: Exception) {
            // 有的系统上后台应用不能写剪贴板：提示里就不说「已复制」。
            false
        }
    }

    private companion object {
        /** 同一种「改动没发出去」的提示，至少隔这么久弹一次。 */
        const val NOTICE_INTERVAL_MS = 3_000L

        /** 组合区的标记。 */
        val COMPOSING = NoCopySpan.Concrete()
    }
}
