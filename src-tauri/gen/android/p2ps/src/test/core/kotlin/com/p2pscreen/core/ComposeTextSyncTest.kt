package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入框的文字和草稿之间：用户（输入法）的改动记成草稿，代码改输入框时框架触发的文字监听不记。
 * 2026-12-24 模拟器上普通文字框和密码框的草稿串了：换输入类型时框架把文字重新设了一遍，这一遍被记成了另一种输入框的草稿
 * （密码框里一进去就有三个圆点，换回普通文字框时里面出现了密码的明文）。
 */
class ComposeTextSyncTest {
    private val out = ArrayList<String>()
    private val box = ComposeBox(canSend = { true }, sendText = { out += it }, sendKey = { out += it.name })
    private val sync = ComposeTextSync(box)

    /**
     * 假的编辑框，照框架的做法：每一次文字变了都调一次文字监听（Sync），不管是用户打的还是代码改的。
     * 换输入类型时框架会把文字原样重新设一遍（TextView.setInputType 最后调 setText），这里也跟着报一次。
     */
    private inner class FakeEditor {
        var text = ""
            set(value) {
                field = value
                sync.onTextChanged(value)
            }

        var password = false
            set(value) {
                field = value
                sync.onTextChanged(text)
            }
    }

    private val editor = FakeEditor()

    /** 电脑上的焦点进了普通文字框或者密码框，照 RemoteActivity.composeKind 的次序：先换种类，再换输入类型，最后把输入框换成这一种的草稿。 */
    private fun focus(secure: Boolean, guarded: Boolean = true) {
        val switched = box.setKind(if (secure) ComposeBox.Kind.PASSWORD else ComposeBox.Kind.TEXT)
        val change = { editor.password = secure }
        if (guarded) sync.codeChange(change) else change()
        if (switched) sync.codeChange { editor.text = box.draft() }
    }

    // ------------------------------------------------------------ 用户的改动记，代码的改动不记

    @Test
    fun `a change made by the user becomes the draft`() {
        for (text in listOf("你", "你好", "你好，", "你好")) editor.text = text
        assertEquals("你好", box.draft())
        assertTrue(out.isEmpty())
    }

    @Test
    fun `a change made by code inside codeChange is not recorded`() {
        editor.text = "abc"
        // 代码改输入框（比如打开时放进草稿）：文字监听也被触发，但不记
        sync.codeChange { editor.text = "代码改的" }
        assertEquals("代码改的", editor.text)
        assertEquals("abc", box.draft())
        // 代码改完之后用户的改动照记
        editor.text = "之后打的"
        assertEquals("之后打的", box.draft())
    }

    @Test
    fun `nested code changes keep ignoring the listener until the outer one is over`() {
        editor.text = "草稿"
        sync.codeChange {
            sync.codeChange { Unit }
            // 里层结束了、外层还在：这时报上来的改动仍然是代码改的
            assertFalse(sync.onTextChanged("外层还没完"))
        }
        assertEquals("草稿", box.draft())
        editor.text = "新的"
        assertEquals("新的", box.draft())
    }

    @Test
    fun `an exception inside the code change does not leave the listener switched off`() {
        editor.text = "草稿"
        try {
            sync.codeChange { throw IllegalStateException("改到一半出错") }
        } catch (e: IllegalStateException) {
            // 预期的
        }
        editor.text = "之后的"
        assertEquals("之后的", box.draft())
    }

    @Test
    fun `onTextChanged says whether the change was the user's`() {
        assertTrue(sync.onTextChanged("用户的"))
        sync.codeChange { assertFalse(sync.onTextChanged("代码的")) }
        assertTrue(sync.onTextChanged("用户的2"))
    }

    // ------------------------------------------------------------ 2026-12-24 串草稿的那两步

    @Test
    fun `focus moves from a plain field to a password field, the password draft starts empty`() {
        editor.text = "草稿甲"
        focus(secure = true)
        // 换输入类型时框架把「草稿甲」重新设了一遍：没有变成密码框的草稿；输入框里是密码框自己的草稿（空的）
        assertEquals("", box.draft())
        assertEquals("", editor.text)
        editor.text = "secret1"
        assertEquals("secret1", box.draft())
    }

    @Test
    fun `focus moves back to the plain field, the plain draft is still there and the password never shows in it`() {
        editor.text = "草稿甲"
        focus(secure = true)
        editor.text = "secret1"
        focus(secure = false)
        assertEquals("草稿甲", box.draft())
        assertEquals("草稿甲", editor.text)
        // 再回到密码框：密码的草稿还在
        focus(secure = true)
        assertEquals("secret1", box.draft())
        assertEquals("secret1", editor.text)
        // 这一路什么都没发给电脑
        assertTrue(out.isEmpty())
    }

    @Test
    fun `sending from the password field sends only what was typed there`() {
        editor.text = "草稿甲"
        focus(secure = true)
        editor.text = "secret1"
        assertEquals(ComposeBox.Result.SENT, box.send())
        assertEquals(listOf("secret1"), out)
        // 发送之后界面用代码把输入框清空：草稿已经是空的，这一遍不记也没有影响
        sync.codeChange { editor.text = box.draft() }
        assertEquals("", editor.text)
    }

    @Test
    fun `control - the same two steps without codeChange mix the two drafts`() {
        // 对照：界面不隔开的话（0.2.3 第一次做的时候就是这样），同样两步之后两种草稿都错了。这条说明上面几条测的是真东西。
        editor.text = "草稿甲"
        focus(secure = true, guarded = false)
        // 密码框里一进去就是三个圆点
        assertEquals("草稿甲", box.draft())
        editor.text = "草稿甲secret1"
        focus(secure = false, guarded = false)
        // 换回普通文字框时密码的明文跟着出来了
        assertEquals("草稿甲secret1", box.draft())
        assertEquals("草稿甲secret1", editor.text)
    }
}
