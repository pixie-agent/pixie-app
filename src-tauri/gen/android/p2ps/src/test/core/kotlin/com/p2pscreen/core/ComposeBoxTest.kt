package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 控制界面输入框的规则：只有点了「发送」「回车」才给电脑发东西；没发的文字留着；电脑暂停控制、断开、离开界面时交还给用户。
 */
class ComposeBoxTest {
    /** 发出去的东西，按次序。 */
    private val out = ArrayList<String>()
    private var canSend = true
    private val unsent = ArrayList<ComposeBox.Unsent>()

    private val box = ComposeBox(
        canSend = { canSend },
        sendText = { out += "text:$it" },
        sendKey = { out += "key:${it.name}" },
    ).apply { onUnsent = { unsent += it } }

    // ------------------------------------------------------------ 发送

    @Test
    fun `typing and editing never send anything`() {
        // 输入法在输入框里组字、上屏、回删、改写：界面每次都把整段文字交过来。这里什么都不发。
        for (text in listOf("n", "ni", "你好", "你好，", "你好，s", "你好，世", "你好，世界", "你好", "你好，世界！")) {
            box.edit(text)
        }
        assertTrue(out.isEmpty())
        assertEquals("你好，世界！", box.draft())
    }

    @Test
    fun `send sends the whole text once and empties the box`() {
        box.edit("你好，世界！ 😀\n第二行")
        assertEquals(ComposeBox.Result.SENT, box.send())
        assertEquals(listOf("text:你好，世界！ 😀\n第二行"), out)
        assertEquals("", box.draft())
    }

    @Test
    fun `send with no argument uses the text the box was last given`() {
        box.edit("abc")
        assertEquals(ComposeBox.Result.SENT, box.send())
        assertEquals(listOf("text:abc"), out)
    }

    @Test
    fun `sending an empty box does nothing`() {
        assertEquals(ComposeBox.Result.EMPTY, box.send())
        assertEquals(ComposeBox.Result.EMPTY, box.send(""))
        assertTrue(out.isEmpty())
    }

    @Test
    fun `the text is sent as written`() {
        // 不把「一个字符」当成快捷键、不改空白、不合并换行：输入框里是什么，发出去的就是什么。
        for (text in listOf("c", "C", "a  b", " x ", "\n", "line1\r\nline2", "e\u0301", "😀", "tab\there")) {
            box.edit(text)
            assertEquals(ComposeBox.Result.SENT, box.send())
        }
        assertEquals(
            listOf("text:c", "text:C", "text:a  b", "text: x ", "text:\n", "text:line1\r\nline2", "text:e\u0301", "text:😀", "text:tab\there"),
            out,
        )
    }

    @Test
    fun `enter sends the text first and then presses enter`() {
        box.edit("第一行")
        assertEquals(ComposeBox.Result.SENT, box.enter())
        assertEquals(listOf("text:第一行", "key:ENTER"), out)
        assertEquals("", box.draft())
    }

    @Test
    fun `enter on an empty box only presses enter`() {
        assertEquals(ComposeBox.Result.SENT, box.enter())
        assertEquals(listOf("key:ENTER"), out)
    }

    @Test
    fun `nothing is sent while the computer does not accept input`() {
        box.edit("没发出去的字")
        canSend = false
        assertEquals(ComposeBox.Result.BLOCKED, box.send())
        assertEquals(ComposeBox.Result.BLOCKED, box.enter())
        assertTrue(out.isEmpty())
        assertEquals("文字还在", "没发出去的字", box.draft())
    }

    // ------------------------------------------------------------ 草稿

    @Test
    fun `unsent text is still there next time`() {
        box.edit("写到一半")
        assertTrue(out.isEmpty())
        // 关掉输入框、再打开：输入框显示的还是这一段。
        assertEquals("写到一半", box.draft())
        assertEquals(ComposeBox.Result.SENT, box.send())
        assertEquals("", box.draft())
    }

    @Test
    fun `a password field and a text field keep separate drafts`() {
        box.edit("普通文字")
        assertTrue(box.setKind(ComposeBox.Kind.PASSWORD))
        assertEquals("密码框一开始是空的：普通文字不在密码框里露出来", "", box.draft())
        box.edit("secret")
        assertFalse("同一种再设一次不算换", box.setKind(ComposeBox.Kind.PASSWORD))

        assertTrue(box.setKind(ComposeBox.Kind.TEXT))
        assertEquals("普通文字", box.draft())
        // 发出去的是当前这一种输入框的草稿，另一种的不动。
        assertEquals(ComposeBox.Result.SENT, box.send())
        assertEquals(listOf("text:普通文字"), out)

        assertTrue(box.setKind(ComposeBox.Kind.PASSWORD))
        assertEquals("secret", box.draft())
        assertEquals(ComposeBox.Kind.PASSWORD, box.kind)
    }

    // ------------------------------------------------------------ 交还

    @Test
    fun `handing back reports the unsent text once`() {
        box.edit("没发的字")
        val handed = box.handoff(ComposeBox.Reason.GATE_CLOSED)
        assertEquals(1, handed.size)
        assertEquals("没发的字", handed[0].text)
        assertEquals(ComposeBox.Kind.TEXT, handed[0].kind)
        assertEquals(ComposeBox.Reason.GATE_CLOSED, handed[0].reason)
        assertEquals(listOf("没发的字"), unsent.map { it.text })
        assertEquals("", box.draft())

        // 交还过的不再交还。
        assertTrue(box.handoff(ComposeBox.Reason.GATE_CLOSED).isEmpty())
        assertEquals(1, unsent.size)
    }

    @Test
    fun `handing back an empty box reports nothing`() {
        assertTrue(box.handoff(ComposeBox.Reason.GATE_CLOSED).isEmpty())
        box.edit("")
        box.send("")
        assertTrue(box.handoff(ComposeBox.Reason.GATE_CLOSED).isEmpty())
        assertTrue(unsent.isEmpty())
    }

    @Test
    fun `handing back covers both kinds and says which is the password`() {
        box.edit("普通字")
        box.setKind(ComposeBox.Kind.PASSWORD)
        box.edit("密码字")
        val handed = box.handoff(ComposeBox.Reason.GATE_CLOSED)
        assertEquals(listOf(ComposeBox.Kind.TEXT, ComposeBox.Kind.PASSWORD), handed.map { it.kind })
        assertEquals(listOf("普通字", "密码字"), handed.map { it.text })
        assertTrue(handed.all { it.reason == ComposeBox.Reason.GATE_CLOSED })
        assertEquals("", box.draft())
        box.setKind(ComposeBox.Kind.TEXT)
        assertEquals("", box.draft())
    }

    @Test
    fun `text written after a handoff is handed back again`() {
        box.edit("第一次")
        box.handoff(ComposeBox.Reason.GATE_CLOSED)
        // 交还之后、输入框关掉之前又写了字：这是新写的，下次交还时算它。
        box.edit("第二次")
        assertEquals(listOf("第二次"), box.handoff(ComposeBox.Reason.GATE_CLOSED).map { it.text })
        assertEquals(listOf("第一次", "第二次"), unsent.map { it.text })
    }
}
