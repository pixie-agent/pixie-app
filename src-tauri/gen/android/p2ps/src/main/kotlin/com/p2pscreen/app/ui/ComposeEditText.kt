package com.p2pscreen.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * 控制界面上打字用的输入框（android/docs/compose-box.md）：一个普通的单行编辑框（0.2.4 起；紧贴键盘上沿的一行，
 * 像聊天软件那样，输入法发来的回车就是「发送」）。输入法通过系统默认的输入连接
 * （编辑框自己建的那个 `EditableInputConnection`）改里面的文字，组字、上屏、回删、改写都只发生在这里。
 *
 * 和普通的编辑框只差三处，都是为了让「输入框里的按键」和「发给电脑的按键」不混在一起：
 *
 * - **物理键盘的键在交给输入法之前就发走**（[onKeyPreIme] → [onHardwareKey]）。输入框有焦点的时候系统让按键先进输入法
 *   （输入法处理不了的才交回界面），输入法接着物理键盘打出的字上屏、吞掉一部分组合键，其余的再交回来：同一块键盘上打出来的字
 *   会一半进输入框、一半到电脑。所以在那之前就把物理键盘的键交给控制界面发给电脑，和没有输入框时一样。
 * - **输入法用按键事件发来的键不交给界面的按键派发。** 控制界面的 `dispatchKeyEvent` 把按键事件发给电脑（外接物理键盘走
 *   这条路，行为不变）；系统默认的做法是把输入法的按键事件也投进同一条派发，输入法发来的退格、方向键、回车就会发到电脑上。
 *   所以 [onCreateInputConnection] 在默认的连接外面套一层，拦下 `sendKeyEvent` 交给 [onImeKey]，要在这个编辑框里处理的键
 *   由控制界面用 [dispatchImeKey] 交回来。
 * - **按键事件不在这个编辑框里处理**（[dispatchKeyEvent]）：回车、退格、方向键不改输入框里的文字和光标。输入法的文字都是
 *   通过输入连接提交的，不经这条路。
 */
class ComposeEditText(context: Context, attrs: AttributeSet? = null) : AppCompatEditText(context, attrs) {
    /** 输入法用按键事件发来的一个键（按下、松开各一次），由控制界面处理。只在主线程上调用。 */
    var onImeKey: ((KeyEvent) -> Unit)? = null

    /**
     * 物理键盘的一个键（按下、松开各一次），在交给输入法之前由控制界面发给电脑。返回 true 表示这个键已经发走（输入法和
     * 输入框都不要再处理），false 表示协议不支持这个键（返回、音量），照常交给输入法和系统。只在主线程上调用。
     */
    var onHardwareKey: ((KeyEvent) -> Boolean)? = null

    /** 输入法此刻接在上面的那个连接；输入法收起来（系统把它关了）之后是 null。只在主线程上读写。 */
    var activeConnection: InputConnection? = null
        private set

    /** 按键事件不在这个编辑框里处理（见类的说明）。控制界面已经把这个键发给电脑了，这里说「没处理」。 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = false

    /**
     * 输入框有焦点时每个按键事件先到这里，然后才轮到输入法。只拦外接物理键盘的键，交给 [onHardwareKey]（见
     * [beforeImeHardwareKey]）。
     */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        val handler = onHardwareKey
        if (handler != null && beforeImeHardwareKey(event, handler)) return true
        return super.onKeyPreIme(keyCode, event)
    }

    /** 输入法用按键事件发来的键在编辑框里处理（退格、方向键：删字、移光标）。只在主线程上调用。 */
    fun dispatchImeKey(event: KeyEvent): Boolean = super.dispatchKeyEvent(event)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return LocalKeys(base).also { activeConnection = it }
    }

    /**
     * 还在组字里的文字定稿。组字文字本来就写在输入框里，这里只是去掉「组字中」的标记，之后它就是输入框里普通的文字：
     * 发送之前、输入法收起来的时候各做一次，输入法手里还没上屏的那一段不会丢。
     */
    fun finishComposing() {
        val connection = activeConnection
        if (connection != null) {
            connection.finishComposingText()
        } else {
            // 输入法已经不接在上面了（它收起来了，或者界面没了焦点）：框架不会再替它定稿，直接改输入框里的文字。
            BaseInputConnection.removeComposingSpans(editableText)
        }
    }

    private inner class LocalKeys(base: InputConnection) : InputConnectionWrapper(base, true) {
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            onImeKey?.invoke(event)
            return true
        }

        override fun closeConnection() {
            if (activeConnection === this) activeConnection = null
            super.closeConnection()
        }
    }
}
