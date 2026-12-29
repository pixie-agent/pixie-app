package com.p2pscreen.core.input

import com.p2pscreen.core.input.ImeEditTranslator.Companion.IDLE_MS
import com.p2pscreen.core.input.ImeEditTranslator.Companion.MAX_DELETE
import com.p2pscreen.core.input.ImeEditTranslator.Notice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 输入法调用 → 发给电脑的文字和按键。电脑是一个假的输入框（[FakeHostField]），断言它的文字和翻译器发出的东西。
 * 回放脚本（手写的和随机的）在 [ImeSequencesTest] 里。
 */
class ImeEditTranslatorTest {
    private val rig = ImeRig()
    private val ime = rig.ime
    private val sent get() = rig.sent
    private val keys get() = rig.keys

    /** 一开始模型里用户文字的位置（前面是填充）。下面的测试都不会在开头补填充，所以它不变。 */
    private val start = ime.editorText.length

    // ------------------------------------------------------------------ 组字文字只留在手机上

    @Test
    fun `composing text stays on the phone until it is committed`() {
        ime.setComposingText("n")
        ime.setComposingText("ni")
        ime.setComposingText("你")
        assertTrue(sent.isEmpty())
        assertTrue(keys.isEmpty())
        ime.commitText("你好")
        assertEquals(listOf("你好"), sent)
        assertTrue(keys.isEmpty())
        assertEquals(-1, ime.composingStart)
        assertEquals("你好", rig.host.toString())
    }

    @Test
    fun `commit replaces the composing text instead of appending to it`() {
        ime.setComposingText("nihao")
        ime.commitText("你好")
        assertEquals(listOf("你好"), sent)
    }

    @Test
    fun `repeating or shrinking the composing text sends nothing until commit`() {
        ime.setComposingText("今天天气")
        ime.setComposingText("今天天气")
        ime.setComposingText("今天")
        ime.setComposingText("今天天气怎么样啊")
        assertTrue(sent.isEmpty())
        ime.commitText("今天天气怎么样")
        assertEquals(listOf("今天天气怎么样"), sent)
        assertTrue(keys.isEmpty())
    }

    @Test
    fun `finishComposingText commits the pending composing text`() {
        ime.setComposingText("hello")
        assertTrue(ime.finishComposingText())
        assertEquals(listOf("hello"), sent)
        assertTrue(ime.finishComposingText())
        assertEquals(1, sent.size)
    }

    @Test
    fun `the editor the ime sees mirrors the model`() {
        ime.setComposingText("你好")
        assertEquals("你好", ime.editorText.substring(start))
        assertEquals(start, ime.composingStart)
        assertEquals(start + 2, ime.composingEnd)
        assertEquals(start + 2, ime.selectionStart)
        assertEquals(start + 2, ime.selectionEnd)
        ime.finishComposingText()
        assertEquals(-1, ime.composingStart)
        assertEquals("你好", ime.editorText.substring(start))
    }

    // ------------------------------------------------------------------ 新增的文字

    @Test
    fun `newlines and tabs become key presses`() {
        ime.commitText("ab\r\ncd\nef\tg")
        assertEquals(listOf("ab", "cd", "ef", "g"), sent)
        assertEquals(listOf(Key.ENTER, Key.ENTER, Key.TAB), keys)
        assertEquals("ab\ncd\nef\tg", rig.host.toString())
    }

    @Test
    fun `characters the host would drop are not sent`() {
        ime.commitText("a\u0001b\u007Fc\u0000d")
        assertEquals(listOf("a", "b", "c", "d"), sent)
        assertEquals("abcd", rig.host.toString())
        // 手机上的编辑框照常有它们（输入法看到的就是它提交的文字）。
        assertTrue(ime.editorText.endsWith("a\u0001b\u007Fc\u0000d"))
    }

    @Test
    fun `commits one after another are appended once each`() {
        for (c in "abcdefgh") ime.commitText(c.toString())
        assertEquals("abcdefgh", rig.host.toString())
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g", "h"), sent)
        assertTrue(keys.isEmpty())
    }

    @Test
    fun `committing with the cursor before the new text moves the computer caret after it`() {
        ime.commitText("你好")
        ime.commitText("「」", 0)
        // 光标落在「」的前面：下一段文字要插在那里，打完再回到新文字后面。
        assertEquals(start + 2, ime.selectionStart)
        ime.setComposingText("abc")
        // 组字文字不在电脑上：电脑光标不用动。
        assertEquals(start + 5, ime.selectionStart)
        assertEquals(List(2) { Key.LEFT }, keys)
        ime.commitText("abc")
        assertEquals("你好abc「」", rig.host.toString())
        assertEquals(listOf("你好", "「」", "abc"), sent)
        // 电脑光标回到「」前面之后一直没再动：新文字就打在那里。
        assertEquals(List(2) { Key.LEFT }, keys)
    }

    // ------------------------------------------------------------------ 明确要求删除

    @Test
    fun `deleting without composing text is backspace and delete`() {
        ime.deleteSurroundingText(1, 0)
        ime.deleteSurroundingText(3, 0)
        ime.deleteSurroundingText(0, 2)
        assertEquals(List(4) { Key.BACKSPACE } + List(2) { Key.DELETE }, keys)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `huge delete counts are clamped`() {
        ime.deleteSurroundingText(Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(MAX_DELETE, keys.count { it == Key.BACKSPACE })
        assertEquals(MAX_DELETE, keys.count { it == Key.DELETE })
    }

    @Test
    fun `deleting goes to the computer even when the field looks empty`() {
        ime.pressBackspace()
        ime.pressBackspace()
        ime.deleteSurroundingText(1, 0)
        assertEquals(List(3) { Key.BACKSPACE }, keys)
        ime.pressForwardDelete()
        assertEquals(Key.DELETE, keys.last())
        ime.commitText("你好")
        assertEquals("你好", rig.host.toString())
    }

    @Test
    fun `deleting counts graphemes not code units`() {
        ime.commitText("\uD83D\uDE00\uD83D\uDE00👨\u200D👩\u200D👧\u200D👦")
        ime.deleteSurroundingText(1, 0)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("\uD83D\uDE00\uD83D\uDE00", rig.host.toString())
        // 按个数删：框架数的是 UTF-16 单元，一个 😀 占两个，正好是一个字。
        ime.deleteSurroundingText(2, 0)
        assertEquals(2, keys.size)
        assertEquals("\uD83D\uDE00", rig.host.toString())
    }

    @Test
    fun `deleting by code points counts graphemes not code points`() {
        ime.commitText("a\uD83D\uDE00👨\u200D👩\u200D👧\u200D👦")
        ime.deleteSurroundingTextInCodePoints(1, 0)
        // 一家人的 emoji 是 7 个码点、11 个单元，电脑上退格一次就删掉了。
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("a\uD83D\uDE00", rig.host.toString())
    }

    @Test
    fun `deleting around a selection crosses it with arrow keys`() {
        ime.commitText("今天天气怎么样")
        ime.setSelection(start + 4, start + 4)
        assertEquals(List(3) { Key.LEFT }, keys)
        ime.deleteSurroundingText(2, 3)
        assertEquals(List(3) { Key.LEFT } + List(2) { Key.BACKSPACE } + List(3) { Key.DELETE }, keys)
        assertEquals("今天", rig.host.toString())
        assertEquals(start + 2, ime.selectionStart)
        ime.commitText("很好")
        assertEquals("今天很好", rig.host.toString())
    }

    @Test
    fun `backspace with a selection deletes the selection`() {
        ime.commitText("今天天气")
        ime.setSelection(start + 1, start + 3)
        assertEquals(List(1) { Key.LEFT }, keys)
        ime.pressBackspace()
        // 有选区时按退格删掉的是选区（「天天」），不是选区前面的字。
        assertEquals(List(1) { Key.LEFT } + List(2) { Key.BACKSPACE }, keys)
        assertEquals("今气", rig.host.toString())
        assertEquals(start + 1, ime.selectionStart)
    }

    @Test
    fun `forward delete with a selection deletes the selection`() {
        ime.commitText("今天天气")
        ime.setSelection(start, start + 2)
        assertEquals(List(2) { Key.LEFT }, keys)
        ime.pressForwardDelete()
        assertEquals("天气", rig.host.toString())
        assertEquals(List(2) { Key.LEFT } + List(2) { Key.BACKSPACE }, keys)
    }

    @Test
    fun `deleting before the first tracked character still presses backspace`() {
        ime.commitText("今天天气")
        ime.setSelection(start, start)
        ime.deleteSurroundingText(4, 0)
        // 模型里光标前面只有填充：它代表电脑上光标前面本来就有的字，照样按 4 次退格。
        assertEquals(List(4) { Key.LEFT } + List(4) { Key.BACKSPACE }, keys)
        assertEquals("今天天气", rig.host.toString())
    }

    @Test
    fun `deleting around composing text leaves the composing text alone like the framework`() {
        ime.setComposingText("abcd")
        ime.deleteSurroundingText(2, 0)
        // 框架不管组字区：删的是组字区前面的 2 个字（模型里是填充，代表电脑上光标前面本来就有的字），组字文字不动。
        assertEquals(List(2) { Key.BACKSPACE }, keys)
        assertEquals("abcd", ime.editorText.substring(ime.composingStart))
        assertTrue(sent.isEmpty())
        ime.finishComposingText()
        assertEquals(listOf("abcd"), sent)
    }

    @Test
    fun `deleting around composing text deletes the text before it on the computer`() {
        ime.commitText("你好")
        ime.setComposingText("世界")
        ime.deleteSurroundingText(1, 0)
        // 电脑上「好」被删掉，组字文字还在手机上。
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("你", rig.host.toString())
        assertEquals(start + 1, ime.composingStart)
        ime.finishComposingText()
        assertEquals(listOf("你好", "世界"), sent)
        assertEquals("你世界", rig.host.toString())
    }

    @Test
    fun `backspace inside composing text sends nothing to the computer`() {
        ime.setComposingText("今天天气")
        ime.pressBackspace()
        assertEquals("今天天", ime.editorText.substring(ime.composingStart))
        assertTrue("the composing text is not on the computer yet: $keys", keys.isEmpty())
        // 光标在组字区末尾时向前删除：编辑框的规矩是删光标后面那个字（不看组字区），按键照常发给电脑。
        ime.pressForwardDelete()
        assertEquals(listOf(Key.DELETE), keys)
        assertEquals("今天天", ime.editorText.substring(ime.composingStart))
        ime.commitText("今天天晴")
        assertEquals(listOf("今天天晴"), sent)
        assertEquals(listOf(Key.DELETE), keys)
    }

    @Test
    fun `forward delete at the end of composing text deletes the next character`() {
        ime.commitText("手机怎么样")
        ime.setSelection(start + 2, start + 2)
        ime.setComposingRegion(start + 1, start + 2)
        ime.pressForwardDelete()
        // 组字区是「机」，光标在它后面：删的是「怎」。
        assertEquals("手机么样", rig.host.toString())
        assertEquals(List(3) { Key.LEFT } + List(1) { Key.DELETE }, keys)
        assertEquals("机", ime.editorText.substring(ime.composingStart, ime.composingEnd))
    }

    @Test
    fun `backspace in a composing region set over committed text deletes on the computer`() {
        ime.commitText("63")
        ime.setComposingRegion(start, start + 2)
        ime.pressBackspace()
        ime.pressBackspace()
        // 组字区盖的是已经发出去的字：退格要在电脑上删掉它。
        assertEquals(-1, ime.composingStart)
        assertEquals("", rig.host.toString())
        assertEquals(List(2) { Key.BACKSPACE }, keys)
        ime.replaceText(start, start, "下雨", 0)
        ime.setComposingText("不要")
        ime.commitText("不要")
        assertEquals(listOf("63", "下雨", "不要"), sent)
        assertEquals("不要下雨", rig.host.toString())
    }

    @Test
    fun `backspace after the composing text is gone goes to the computer`() {
        ime.setComposingText("你好")
        ime.pressBackspace()
        ime.pressBackspace()
        assertEquals(-1, ime.composingStart)
        ime.pressBackspace()
        assertEquals(listOf(Key.BACKSPACE), keys)
        ime.setComposingText("天气")
        ime.commitText("天气")
        assertEquals("天气", rig.host.toString())
    }

    @Test
    fun `deleting never eats into the padding`() {
        ime.commitText("ab")
        ime.deleteSurroundingText(3, 0)
        // 电脑上退 3 个字（ab 和它前面本来就有的一个字）。填充不从模型里删：用户文字还是从同一个位置开始。
        assertEquals(List(3) { Key.BACKSPACE }, keys)
        assertEquals("", rig.host.toString())
        assertEquals(start, ime.editorText.length)
        ime.setComposingText("今天")
        assertEquals(start, ime.composingStart)
        ime.commitText("今天")
        assertEquals("今天", rig.host.toString())
    }

    @Test
    fun `finishing a composing region that changed nothing moves nothing`() {
        ime.commitText("abcdef")
        ime.commitText("ghijk")
        assertEquals(0, keys.size)
        ime.setComposingRegion(start + 1, start + 4)
        ime.finishComposingText()
        // 组字区盖住的字和电脑上一样：什么都不发，也不挪光标。
        assertTrue("no key is needed: $keys", keys.isEmpty())
        assertEquals("abcdefghijk", rig.host.toString())
        ime.commitText("X")
        assertEquals("abcdefghijkX", rig.host.toString())
    }

    @Test
    fun `the computer caret keeps its place when pending composing text changes length`() {
        ime.commitText("迟到")
        ime.setComposingText("good")
        ime.setComposingText("goo")
        ime.setComposingText("天气！")
        ime.setComposingText("不要")
        assertTrue("nothing moves on the computer: $keys", keys.isEmpty())
        ime.finishComposingText()
        assertEquals(listOf("迟到", "不要"), sent)
        assertEquals("迟到不要", rig.host.toString())
        assertTrue(keys.isEmpty())
    }

    @Test
    fun `forward delete inside pending composing text stays on the phone`() {
        ime.commitText("ab")
        ime.setComposingText("hello")
        ime.setSelection(start + 6, start + 6)
        ime.pressForwardDelete()
        // 光标在「hell」和「o」之间：删掉的是「o」，还在手机上，电脑上不动。
        assertEquals("hell", ime.editorText.substring(ime.composingStart, ime.composingEnd))
        assertTrue("nothing reaches the computer: $keys", keys.isEmpty())
        ime.commitText("hell")
        assertEquals(listOf("ab", "hell"), sent)
        assertEquals("abhell", rig.host.toString())
    }

    @Test
    fun `a key delete in a selection that covers composing text clears the composing region`() {
        ime.commitText("ab")
        ime.setComposingText("hello")
        ime.setSelection(start + 2, start + 7)
        ime.pressBackspace()
        assertEquals(-1, ime.composingStart)
        assertEquals("ab", rig.host.toString())
        assertEquals(listOf("ab"), sent)
        assertTrue(keys.isEmpty())
        ime.commitText("x")
        assertEquals(listOf("ab", "x"), sent)
        assertEquals("abx", rig.host.toString())
    }

    @Test
    fun `deleting at a moved caret deletes there and typing follows`() {
        ime.commitText("abcd")
        ime.moveCaret(-1)
        rig.external(InputEvent.KeyPress(Key.LEFT, emptySet()))
        ime.deleteSurroundingText(1, 0)
        assertEquals("abd", rig.host.toString())
        ime.commitText("X")
        assertEquals("abXd", rig.host.toString())
    }

    // ------------------------------------------------------------------ 回头改写已上屏的字

    @Test
    fun `rewriting committed text next to the caret deletes and retypes once`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        assertTrue("the new composing text stays on the phone", sent.size == 1)
        ime.commitText("今天天气")
        assertEquals(listOf("今天天汽", "气"), sent)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("今天天气", rig.host.toString())
    }

    @Test
    fun `rewriting only the front of committed text with the cursor at its start uses forward delete`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 2)
        ime.setComposingText("今明", 0)
        assertEquals(start, ime.selectionStart)
        assertEquals(listOf(Key.LEFT, Key.LEFT, Key.LEFT, Key.LEFT), keys)
        ime.commitText("今明")
        // 光标在旧文字前面：向后删除「今天」，再打「今明」。
        assertEquals(listOf("今天天汽", "今明"), sent)
        assertEquals(List(4) { Key.LEFT } + List(2) { Key.DELETE }, keys)
        assertEquals("今明天汽", rig.host.toString())
        assertEquals(start + 2, ime.selectionStart)
    }

    @Test
    fun `rewriting with the computer caret inside the old text uses both keys`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setSelection(start + 2, start + 2)
        ime.commitText("今明天气晴")
        // 电脑光标在旧文字中间：光标前的 2 个字退格、光标后的 2 个字向前删除，再打新文字。
        assertEquals(listOf("今天天汽", "今明天气晴"), sent)
        assertEquals(List(2) { Key.LEFT } + List(2) { Key.BACKSPACE } + List(2) { Key.DELETE }, keys)
        assertEquals("今明天气晴", rig.host.toString())
        assertEquals(start + 5, ime.selectionStart)
    }

    @Test
    fun `putting the caret inside a revision does not stop the revision from being applied`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今明天气晴")
        ime.setSelection(start + 2, start + 2)
        ime.commitText("今明天气晴")
        // 新文字还没发出去，电脑上没有它：光标放进去时电脑光标留在旧文字后面，提交时照常改。
        assertEquals(listOf("今天天汽", "明天气晴"), sent)
        assertEquals(List(3) { Key.BACKSPACE }, keys)
        assertEquals("今明天气晴", rig.host.toString())
        assertEquals(start + 5, ime.selectionStart)
    }

    @Test
    fun `rewriting committed text before the caret is applied once the caret can reach it`() {
        ime.commitText("我们下午去了博物馆")
        ime.commitText("非常有意思")
        ime.setComposingRegion(start + 9, start + 14)
        ime.setComposingText("特别有意思")
        assertEquals(start + 14, ime.selectionStart)
        ime.commitText("特别有意思")
        assertEquals(listOf("我们下午去了博物馆", "非常有意思", "特别有意思"), sent)
        assertEquals(List(5) { Key.BACKSPACE }, keys)
        assertEquals("我们下午去了博物馆特别有意思", rig.host.toString())
    }

    @Test
    fun `replaceText rewrites committed text next to the caret`() {
        ime.commitText("今天天汽")
        ime.replaceText(start, start + 4, "今天天气", 1)
        assertEquals(listOf("今天天汽", "气"), sent)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("今天天气", rig.host.toString())
    }

    @Test
    fun `replaceText before the caret uses forward delete`() {
        ime.commitText("abcd")
        ime.setSelection(start, start)
        ime.replaceText(start, start + 2, "xy", 0)
        assertEquals("xycd", rig.host.toString())
        // 打完再回到新文字前面（光标位置是 0）。
        assertEquals(List(4) { Key.LEFT } + List(2) { Key.DELETE } + List(2) { Key.LEFT }, keys)
        assertEquals(start, ime.selectionStart)
    }

    @Test
    fun `replaceText with a negative position is rejected like the framework`() {
        try {
            ime.replaceText(-1, 0, "x", 1)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun `committing over a tracked selection replaces it`() {
        ime.commitText("你好世界")
        ime.setSelection(start, start + 2)
        ime.commitText("大家")
        assertEquals("大家世界", rig.host.toString())
        assertEquals(List(2) { Key.LEFT } + List(2) { Key.BACKSPACE }, keys)
    }

    // ------------------------------------------------------------------ 删不了：不发、告诉用户

    @Test
    fun `rewriting committed text after a click is not sent and the user is told`() {
        ime.commitText("今天天汽")
        rig.click()
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        ime.commitText("今天天气")
        assertEquals(listOf("今天天汽"), sent)
        assertTrue(keys.isEmpty())
        assertEquals("今天天汽", rig.host.toString())
        assertEquals(listOf("今天天气"), rig.noticesOf(Notice.NOT_APPLIED))
        // 手机上的编辑框照输入法的意思改了。
        assertTrue(ime.editorText.endsWith("今天天气"))
        assertEquals(1, ime.notApplied)
        assertEquals(0, ime.revisions)
    }

    @Test
    fun `committing over an untracked selection is not sent either`() {
        ime.commitText("你好世界")
        rig.click()
        ime.setSelection(start, start + 2)
        ime.commitText("大家")
        assertEquals(listOf("你好世界"), sent)
        assertEquals("你好世界", rig.host.toString())
        assertEquals(listOf("大家"), rig.noticesOf(Notice.NOT_APPLIED))
    }

    @Test
    fun `a host focus report invalidates the tracked tail`() {
        ime.commitText("今天天汽")
        ime.onHostFocusChanged()
        ime.setComposingRegion(start, start + 4)
        ime.commitText("今天天气")
        assertEquals(listOf("今天天汽"), sent)
        assertTrue(keys.isEmpty())
        assertEquals(listOf("今天天气"), rig.noticesOf(Notice.NOT_APPLIED))
    }

    @Test
    fun `other input events invalidate the tracked tail`() {
        ime.commitText("今天天汽")
        rig.external(InputEvent.KeyPress(Key.SPACE, emptySet()))
        ime.setComposingRegion(start, start + 4)
        ime.commitText("今天天气")
        assertEquals(listOf("今天天汽"), sent)
        assertTrue("stale text must not be deleted", keys.none { it == Key.BACKSPACE || it == Key.DELETE })
        assertEquals("今天天汽", rig.host.toString())
        assertEquals(1, rig.noticesOf(Notice.NOT_APPLIED).size)
    }

    @Test
    fun `typing re-establishes the tail after it was forgotten`() {
        ime.commitText("abc")
        rig.click()
        ime.commitText("xy")
        assertEquals("abcxy", rig.host.toString())
        assertTrue(rig.notices.isEmpty())
        ime.deleteSurroundingText(2, 0)
        assertEquals("abc", rig.host.toString())
    }

    @Test
    fun `after a long pause old text is not deleted any more but new text still is`() {
        val slow = ImeRig()
        slow.ime.commitText("今天天汽")
        slow.clock += IDLE_MS + 1
        slow.ime.setComposingRegion(slow.ime.editorText.length - 4, slow.ime.editorText.length)
        slow.ime.setComposingText("今天天气")
        slow.ime.commitText("今天天气")
        assertEquals(listOf("今天天汽"), slow.sent)
        assertTrue(slow.keys.isEmpty())
        assertEquals("今天天汽", slow.host.toString())
        assertEquals(listOf("今天天气"), slow.noticesOf(Notice.NOT_APPLIED))
        // 新增的文字照常发；从这以后又能删了。
        slow.ime.commitText("下一句")
        assertEquals("今天天汽下一句", slow.host.toString())
        slow.ime.deleteSurroundingText(2, 0)
        assertEquals("今天天汽下", slow.host.toString())
    }

    @Test
    fun `a pause before an autocorrect undo does not delete the wrong text`() {
        val slow = ImeRig()
        slow.ime.setComposingText("helo")
        slow.ime.commitText("hello ")
        slow.clock += IDLE_MS + 1
        slow.ime.deleteSurroundingText(1, 0)
        slow.ime.setComposingText("helo")
        slow.ime.commitText("helo ")
        // 「hello」后面的空格删掉了（用户按的退格）；要改写的词删不了，不发。
        assertEquals(listOf("hello "), slow.sent)
        assertEquals(listOf(Key.BACKSPACE), slow.keys)
        assertEquals("hello", slow.host.toString())
        assertEquals(listOf("helo "), slow.noticesOf(Notice.NOT_APPLIED))
    }

    @Test
    fun `text beyond the tracking limit cannot be deleted`() {
        val long = "a".repeat(300)
        ime.commitText(long)
        ime.setComposingRegion(start, start + 20)
        ime.setComposingText("X")
        ime.commitText("X")
        assertEquals(listOf(long), sent)
        assertTrue(keys.isEmpty())
        assertEquals(long, rig.host.toString())
        assertEquals(listOf("X"), rig.noticesOf(Notice.NOT_APPLIED))
    }

    @Test
    fun `a deletion that cannot reach its text is reported too`() {
        ime.commitText("abcd")
        rig.click()
        ime.setSelection(start, start + 2)
        ime.replaceText(start, start + 2, "", 1)
        assertEquals("abcd", rig.host.toString())
        assertTrue(keys.isEmpty())
        assertEquals(listOf(""), rig.noticesOf(Notice.NOT_APPLIED))
        // 手机上的编辑框照输入法的意思删了（模型和电脑从这里开始不一样）。
        assertTrue(ime.editorText.endsWith("cd"))
    }

    @Test
    fun `a rewrite that changes nothing sends nothing and says nothing`() {
        ime.commitText("今天天气")
        rig.click()
        ime.setComposingRegion(start, start + 4)
        ime.finishComposingText()
        assertEquals(listOf("今天天气"), sent)
        assertTrue(keys.isEmpty())
        assertTrue(rig.notices.isEmpty())
    }

    // ------------------------------------------------------------------ 撤销自动纠错

    @Test
    fun `undoing an autocorrected word rewrites the end of the computer text`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        assertEquals(listOf("hello "), sent)
        // Gboard：先删掉词尾的空格，再把用户原来打的写法放回组字文字，然后接着改。
        ime.deleteSurroundingText(1, 0)
        ime.setComposingText("helo")
        ime.setComposingText("hello")
        assertTrue("nothing is sent while the ime is still composing", sent.size == 1)
        ime.commitText("hello")
        // 电脑上：hello␠ → hello（用户按的退格）；改回去的词和电脑上一字不差，不用再发。
        assertEquals(listOf("hello "), sent)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("hello", rig.host.toString())
    }

    @Test
    fun `undoing keeps tracking the computer caret while the composing text changes length`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.setComposingText("helo")
        ime.setComposingText("helol")
        ime.commitText("helol ")
        // 电脑上：hello␠ → hel（3 个退格）→ helol␠
        assertEquals(listOf("hello ", "ol "), sent)
        assertEquals(List(3) { Key.BACKSPACE }, keys)
        assertEquals("helol ", rig.host.toString())
    }

    @Test
    fun `a word the ime did not change is not undone`() {
        ime.setComposingText("ha")
        ime.commitText("ha ")
        ime.setComposingText("ha")
        assertTrue(keys.isEmpty())
        ime.commitText("ha ")
        // 输入法把刚上屏的词原样重新组合了一遍：电脑上本来就是这段字，什么都不用发。
        assertEquals(listOf("ha "), sent)
        assertEquals("ha ", rig.host.toString())
    }

    @Test
    fun `a new composition is not mistaken for an undo`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.setComposingText("h")
        ime.setComposingText("hi")
        assertTrue(keys.isEmpty())
        ime.commitText("hi ")
        assertEquals(listOf("hello ", "hi "), sent)
    }

    @Test
    fun `a composition that starts from nothing is never an undo`() {
        ime.commitText("hello")
        ime.setComposingText("hello")
        assertTrue(keys.isEmpty())
        assertEquals("hello", rig.host.toString())
    }

    @Test
    fun `no undo after something else edited the computer text`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        rig.external(InputEvent.KeyPress(Key.ENTER, emptySet()))
        ime.setComposingText("helo")
        assertTrue(keys.none { it == Key.BACKSPACE })
        ime.commitText("helo ")
        assertEquals("hello \nhelo ", rig.host.toString())
    }

    @Test
    fun `commits with line breaks cannot be undone`() {
        ime.setComposingText("helo")
        ime.commitText("hello\n")
        ime.setComposingText("helo")
        assertTrue(keys.none { it == Key.BACKSPACE })
    }

    @Test
    fun `undo works without a separate separator deletion`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.setComposingText("helo")
        assertTrue("nothing is sent while the ime is composing", keys.isEmpty())
        ime.commitText("helo ")
        // 电脑上：hello␠ → hel（3 个退格）→ helo␠
        assertEquals(listOf("hello ", "o "), sent)
        assertEquals(List(3) { Key.BACKSPACE }, keys)
        assertEquals("helo ", rig.host.toString())
    }

    @Test
    fun `undoing a word picked from the suggestion strip`() {
        ime.setComposingText("helo")
        ime.commitText("hello")
        ime.setComposingText("helo")
        ime.commitText("helo")
        // 电脑上：hello → hel（2 个退格）→ helo
        assertEquals(listOf("hello", "o"), sent)
        assertEquals(List(2) { Key.BACKSPACE }, keys)
        assertEquals("helo", rig.host.toString())
    }

    @Test
    fun `backspace inside the restored word is applied when the word is finished`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.setComposingText("helo")
        repeat(3) { ime.pressBackspace() }
        assertEquals("h", ime.editorText.substring(ime.composingStart))
        assertTrue("nothing is sent while the ime is still editing its text", keys.isEmpty())
        ime.finishComposingText()
        // 电脑上：hello␠ → h（5 个退格）
        assertEquals(listOf("hello "), sent)
        assertEquals(List(5) { Key.BACKSPACE }, keys)
        assertEquals("h", rig.host.toString())
    }

    @Test
    fun `backspacing away the whole restored word removes the old word from the computer`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.setComposingText("helo")
        repeat(4) { ime.pressBackspace() }
        assertEquals(-1, ime.composingStart)
        assertEquals(List(6) { Key.BACKSPACE }, keys)
        assertEquals("", rig.host.toString())
        assertTrue(rig.notices.isEmpty())
    }

    @Test
    fun `backspace inside composing text deletes a whole character`() {
        ime.setComposingText("\uD83D\uDE00")
        ime.setComposingText("\uD83D\uDE00\uD83D\uDE01")
        ime.pressBackspace()
        assertTrue(keys.isEmpty())
        assertEquals("\uD83D\uDE00", ime.editorText.substring(ime.composingStart))
        ime.commitText("\uD83D\uDE00")
        assertEquals(listOf("\uD83D\uDE00"), sent)
    }

    // ------------------------------------------------------------------ 别的输入打断输入法

    @Test
    fun `external backspaces are tracked in the computer text tail`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        rig.external(InputEvent.KeyPress(Key.BACKSPACE, emptySet()))
        assertEquals("hello", rig.host.toString())
        ime.setComposingText("helo")
        ime.commitText("helo ")
        // 电脑上是 hello：2 个退格到 hel，再打 o␠。
        assertEquals(listOf("hello ", "o "), sent)
        assertEquals(List(2) { Key.BACKSPACE }, keys)
        assertEquals("helo ", rig.host.toString())
    }

    @Test
    fun `modifiers scrolling and button releases do not invalidate the tail`() {
        ime.setComposingText("helo")
        ime.commitText("hello ")
        rig.external(InputEvent.ModifierDown(Modifier.SHIFT))
        rig.external(InputEvent.Scroll(0f, 10f))
        rig.external(InputEvent.ButtonUp(MouseButton.LEFT))
        rig.external(InputEvent.ModifierUp(Modifier.SHIFT))
        ime.setComposingText("helo")
        ime.commitText("helo ")
        // 电脑上：hello␠ → hel（3 个退格）→ helo␠
        assertEquals("helo ", rig.host.toString())
        assertEquals(List(3) { Key.BACKSPACE }, keys)
    }

    @Test
    fun `a click flushes composing text and restarts the ime`() {
        ime.setComposingText("明天天气")
        rig.click()
        assertEquals(listOf("明天天气"), sent)
        assertEquals(1, rig.restarts)
        // 输入法随后把同一段文字提交一遍：电脑上不用再做什么。
        ime.commitText("明天天气")
        assertEquals(listOf("明天天气"), sent)
        assertEquals("明天天气", rig.host.toString())
    }

    @Test
    fun `a click in the middle of a revision finalizes the revision`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        rig.click()
        // 还没定稿的改写按定稿处理：点画面之前先改到电脑上（旧文字删得掉，所以改得了）。
        // 和「今天天汽」一样的前三个字留着，只退格一次再打「气」。
        assertEquals(listOf("今天天汽", "气"), sent)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("今天天气", rig.host.toString())
        assertTrue(rig.notices.isEmpty())
        assertEquals(1, rig.restarts)
    }

    @Test
    fun `a click after a long pause does not apply a revision and tells the user`() {
        val slow = ImeRig()
        slow.ime.commitText("今天天汽")
        slow.ime.setComposingRegion(start, start + 4)
        slow.ime.setComposingText("今天天气")
        slow.clock += IDLE_MS + 1
        slow.click()
        // 太久没用过，不敢删旧文字：改写不发，电脑上保持原来的文字。
        assertEquals(listOf("今天天汽"), slow.sent)
        assertTrue(slow.keys.isEmpty())
        assertEquals("今天天汽", slow.host.toString())
        assertEquals(listOf("今天天气"), slow.noticesOf(Notice.NOT_APPLIED))
        assertEquals(1, slow.restarts)
    }

    @Test
    fun `an arrow key finalizes a revision before it is sent`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        ime.moveCaret(-1)
        rig.external(InputEvent.KeyPress(Key.LEFT, emptySet()))
        // 别的输入要发给电脑之前，先把待发的改动发出去（和回车、动作键一样）。
        assertEquals(listOf("今天天汽", "气"), sent)
        assertEquals(listOf(Key.BACKSPACE), keys)
        assertEquals("今天天气", rig.host.toString())
        assertEquals(1, rig.restarts)
    }

    @Test
    fun `arrow keys from the ime come as a press and a release and the caret keeps being followed`() {
        // 接入层把输入法的方向键照物理键盘那条路转发：按下、松开各一个事件。
        ime.setComposingText("公园，")
        ime.moveCaret(-1)
        rig.external(InputEvent.KeyDown(Key.LEFT, emptySet()))
        assertEquals("文字在按下时就发出去", listOf("t:公园，", "k:LEFT"), rig.messages)
        rig.external(InputEvent.KeyUp(Key.LEFT, emptySet()))
        assertEquals(0, rig.restarts)
        // 定稿过的组字文字再提交：光标落到末尾，电脑上的光标跟过去。
        ime.commitText("公园，")
        assertEquals(listOf("t:公园，", "k:LEFT", "k:RIGHT"), rig.messages)
        ime.pressBackspace()
        assertEquals("公园", rig.host.toString())
        ime.commitText("我们")
        assertEquals("公园我们", rig.host.toString())
        assertEquals("公园我们", ime.editorText.substring(start))
    }

    @Test
    fun `arrow keys from the ime do not restart the ime`() {
        // 让输入法重新开始会让旧的输入连接被系统停用，输入法还在路上的调用被丢掉（模拟器上见过：松开的事件丢了，
        // 后面几步也没了）。发完文字之后组字区留着：输入法接着改、接着提交同一段文字都照常处理。
        ime.setComposingText("你好")
        ime.moveCaret(-1)
        rig.external(InputEvent.KeyDown(Key.LEFT, emptySet()))
        assertEquals(listOf("你好"), sent)
        assertEquals("你好", ime.editorText.substring(ime.composingStart, ime.composingEnd))
        rig.external(InputEvent.KeyUp(Key.LEFT, emptySet()))
        assertEquals(0, rig.restarts)
        // 接着改同一段组字文字：马上同步到电脑上。
        ime.setComposingText("你们")
        assertEquals("你们", rig.host.toString())
        ime.commitText("你们")
        assertEquals(listOf("你好", "你们"), sent)
        assertEquals("你们", rig.host.toString())
        assertEquals(0, rig.restarts)
        // 没有待发的组字文字时什么都不发。
        rig.external(InputEvent.KeyDown(Key.RIGHT, emptySet()))
        rig.external(InputEvent.KeyUp(Key.RIGHT, emptySet()))
        assertEquals(listOf("你好", "你们"), sent)
    }

    @Test
    fun `releasing a key changes nothing on its own`() {
        // 松开一个键不打出字：不补发组字文字，也不作废记下的末尾。
        ime.setComposingText("helo")
        rig.external(InputEvent.KeyUp(Key.LEFT, emptySet()))
        assertTrue(sent.isEmpty())
        assertEquals("helo", ime.editorText.substring(ime.composingStart, ime.composingEnd))
        rig.external(InputEvent.KeyUp(Key.A, emptySet()))
        ime.commitText("hello ")
        ime.setComposingText("helo")
        rig.external(InputEvent.KeyUp(Key.LEFT, emptySet()))
        ime.commitText("helo ")
        // 电脑上：hello␠ → hel（3 个退格）→ helo␠。
        assertEquals("helo ", rig.host.toString())
        assertEquals(List(3) { Key.BACKSPACE }, keys)
    }

    @Test
    fun `toolbar arrow keys move the model caret with the computer caret`() {
        // 工具栏的方向键是「按一下」，没有 moveCaret 那一步：也按挪一个字算，不然手机上的光标和电脑上的差一个字。
        ime.commitText("abcd")
        rig.external(InputEvent.KeyPress(Key.LEFT, emptySet()))
        assertEquals(start + 3, ime.selectionStart)
        ime.deleteSurroundingText(1, 0)
        assertEquals("abd", rig.host.toString())
        ime.commitText("X")
        assertEquals("abXd", rig.host.toString())
        assertEquals("abXd", ime.editorText.substring(start))
    }

    @Test
    fun `arrow keys with a modifier forget where the computer caret is`() {
        // Shift + 左是在电脑上选字，Ctrl / Alt / Meta + 左是跳词、切窗口之类：光标落在哪里说不清，之后只补发、不删旧文字。
        for (mod in listOf(Modifier.SHIFT, Modifier.CTRL, Modifier.ALT, Modifier.META)) {
            // 物理键盘的方向键是按下、松开两个事件；工具栏的是按一下。
            for (press in listOf(false, true)) {
                val other = ImeRig()
                val start = other.ime.editorText.length
                other.ime.commitText("今天天汽")
                if (press) {
                    other.external(InputEvent.KeyPress(Key.LEFT, setOf(mod)))
                } else {
                    other.external(InputEvent.KeyDown(Key.LEFT, setOf(mod)))
                    other.external(InputEvent.KeyUp(Key.LEFT, setOf(mod)))
                }
                assertEquals("$mod: model caret must stay", start + 4, other.ime.selectionStart)
                other.ime.setComposingRegion(start, start + 4)
                other.ime.commitText("今天天气")
                assertEquals("$mod: sent", listOf("今天天汽"), other.sent)
                assertTrue("$mod: stale text must not be deleted", other.keys.none { it == Key.BACKSPACE || it == Key.DELETE })
                assertEquals("$mod: host text", "今天天汽", other.host.toString())
                assertEquals("$mod: notices", 1, other.noticesOf(Notice.NOT_APPLIED).size)
            }
        }
    }

    @Test
    fun `toolbar backspace flushes the composing text first`() {
        ime.setComposingText("你好")
        rig.external(InputEvent.KeyPress(Key.BACKSPACE, emptySet()))
        assertEquals(listOf("你好"), sent)
        assertEquals("你", rig.host.toString())
        assertEquals(1, rig.restarts)
    }

    @Test
    fun `esc cancels pure composing text without sending it`() {
        ime.setComposingText("明天天气")
        rig.external(InputEvent.KeyPress(Key.ESCAPE, emptySet()))
        assertTrue(sent.isEmpty())
        assertEquals(-1, ime.composingStart)
        assertEquals(start, ime.selectionStart)
        assertEquals(1, rig.restarts)
    }

    @Test
    fun `esc puts back the text a revision had replaced on the phone`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        rig.external(InputEvent.KeyPress(Key.ESCAPE, emptySet()))
        assertEquals(listOf("今天天汽"), sent)
        assertTrue(keys.isEmpty())
        assertTrue(ime.editorText.endsWith("今天天汽"))
        assertEquals(-1, ime.composingStart)
    }

    // ------------------------------------------------------------------ 回车、动作键、收起输入法

    // 回车守卫（故事 G 入口 8，产品确认的格子）：输入法转发的回车是「组字确认」——组字还在、或组字提交后
    // 150 毫秒内都拦下（只把定稿文字发出去，回车不转发：电脑上不换行、不提交）；提交 300 毫秒后、或从来没
    // 组过字的，和守卫加入前完全一样地转发（对照组逐项比）。四格 × 两个回车进口各一条，名字对得上格子；
    // 150 毫秒两侧各一条。两个进口：sendKeyEvent 进来走 [ImeEditTranslator.pressEnter]（接入层
    // RemoteInputConnection.sendKeyEvent），performEditorAction 进来走 [ImeEditTranslator.performEditorAction]。
    // 物理键盘不走这两个口（onExternalEvent），单独一条，永远不拦。

    @Test
    fun `sendKeyEvent 组字中的回车拦下——定稿文字照发，回车不发`() {
        ime.setComposingText("你好")
        ime.pressEnter()
        assertEquals(listOf("t:你好"), rig.messages)
        assertEquals(-1, ime.composingStart)
        assertEquals("你好", rig.host.toString())
        ime.commitText("世界")
        assertEquals("你好世界", rig.host.toString())
    }

    @Test
    fun `editorAction 组字中的动作键拦下——定稿文字照发，回车不发`() {
        ime.setComposingText("今天天气")
        ime.performEditorAction()
        assertEquals(listOf("t:今天天气"), rig.messages)
        assertEquals(-1, ime.composingStart)
        assertEquals("今天天气", rig.host.toString())
        ime.commitText("再见")
        assertEquals("今天天气再见", rig.host.toString())
    }

    // ---- 格子一：提交后 0 毫秒——拦（只发定稿文字）

    @Test
    fun `sendKeyEvent 提交后 0 毫秒回车拦下（格子一）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        ime.pressEnter()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    @Test
    fun `editorAction 提交后 0 毫秒动作键拦下（格子一）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        ime.performEditorAction()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    // ---- 格子二：提交后 50 毫秒——拦（只发定稿文字）

    @Test
    fun `sendKeyEvent 提交后 50 毫秒回车拦下（格子二）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 50
        ime.pressEnter()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    @Test
    fun `editorAction 提交后 50 毫秒动作键拦下（格子二）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 50
        ime.performEditorAction()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    // ---- 150 毫秒边界两侧

    @Test
    fun `sendKeyEvent 提交后 149 毫秒回车仍拦（边界内侧）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 149
        ime.pressEnter()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    @Test
    fun `editorAction 提交后 149 毫秒动作键仍拦（边界内侧）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 149
        ime.performEditorAction()
        assertEquals(listOf("t:好"), rig.messages)
        assertEquals("好", rig.host.toString())
    }

    @Test
    fun `sendKeyEvent 提交后 150 毫秒回车不再拦（边界外侧）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 150
        ime.pressEnter()
        assertEquals(listOf("t:好", "k:ENTER"), rig.messages)
        assertEquals("好\n", rig.host.toString())
    }

    @Test
    fun `editorAction 提交后 150 毫秒动作键不再拦（边界外侧）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 150
        ime.performEditorAction()
        assertEquals(listOf("t:好", "k:ENTER"), rig.messages)
        assertEquals("好\n", rig.host.toString())
    }

    // ---- 格子三：提交后 300 毫秒——和守卫加入前完全一样地转发（对照组，逐项比）

    @Test
    fun `sendKeyEvent 提交后 300 毫秒回车照旧转发（格子三，对照组）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 300
        ime.pressEnter()
        assertEquals(listOf("t:好", "k:ENTER"), rig.messages)
        assertEquals(listOf("好"), sent)
        assertEquals(listOf(Key.ENTER), keys)
        assertEquals("好\n", rig.host.toString())
    }

    @Test
    fun `editorAction 提交后 300 毫秒动作键照旧转发（格子三，对照组）`() {
        ime.setComposingText("你")
        ime.commitText("好")
        rig.clock += 300
        ime.performEditorAction()
        assertEquals(listOf("t:好", "k:ENTER"), rig.messages)
        assertEquals(listOf("好"), sent)
        assertEquals(listOf(Key.ENTER), keys)
        assertEquals("好\n", rig.host.toString())
    }

    // ---- 格子四：不组字直接回车——和守卫加入前完全一样地转发（对照组，逐项比）

    @Test
    fun `sendKeyEvent 不组字直接回车照旧转发（格子四，对照组）`() {
        ime.commitText("字")
        ime.pressEnter()
        assertEquals(listOf("t:字", "k:ENTER"), rig.messages)
        assertEquals(listOf("字"), sent)
        assertEquals(listOf(Key.ENTER), keys)
        assertEquals("字\n", rig.host.toString())
    }

    @Test
    fun `editorAction 不组字直接动作键照旧转发（格子四，对照组）`() {
        ime.commitText("字")
        ime.performEditorAction()
        assertEquals(listOf("t:字", "k:ENTER"), rig.messages)
        assertEquals(listOf("字"), sent)
        assertEquals(listOf(Key.ENTER), keys)
        assertEquals("字\n", rig.host.toString())
    }

    // ---- 物理键盘：不走输入法的两个进口（onExternalEvent），守卫不管它

    @Test
    fun `物理键盘的回车永远不拦（不走输入法进口）`() {
        ime.setComposingText("e")
        ime.commitText("e")
        rig.external(InputEvent.KeyDown(Key.ENTER, emptySet()))
        assertEquals(listOf("t:e", "k:ENTER"), rig.messages)
        assertTrue(keys.isEmpty())
        assertEquals("e\n", rig.host.toString())
    }

    @Test
    fun `hiding the keyboard flushes composing text and restarts the ime`() {
        ime.setComposingText("明天天气")
        ime.onImeHidden()
        assertEquals(listOf("明天天气"), sent)
        assertEquals(1, rig.restarts)
        ime.onImeHidden()
        assertEquals(1, rig.restarts)
    }

    @Test
    fun `hiding the keyboard during a revision finalizes the revision`() {
        ime.commitText("今天天汽")
        ime.setComposingRegion(start, start + 4)
        ime.setComposingText("今天天气")
        ime.onImeHidden()
        assertEquals(listOf("今天天汽", "气"), sent)
        assertEquals("今天天气", rig.host.toString())
        assertTrue(rig.notices.isEmpty())
        assertEquals(1, rig.restarts)
    }

    // ------------------------------------------------------------------ 断线、闸门

    @Test
    fun `closed gate sends nothing and keeps no state`() {
        rig.sendable = false
        ime.setComposingText("helo")
        ime.commitText("hello ")
        ime.deleteSurroundingText(1, 0)
        ime.onImeHidden()
        assertTrue(sent.isEmpty())
        assertTrue(keys.isEmpty())
        assertEquals(0, rig.restarts)
        rig.sendable = true
        // 闸门关着的时候模型没动过：之后输入法从头开始。
        assertEquals(start, ime.editorText.length)
        ime.commitText("hello ")
        assertEquals(listOf("hello "), sent)
    }

    @Test
    fun `text that could not be sent is reported and not sent later`() {
        ime.setComposingText("明天天气")
        // 连着的时候开始组字，然后断线（或者电脑暂停了控制）。
        rig.pause()
        assertEquals(listOf("明天天气"), rig.noticesOf(Notice.UNSENT))
        assertEquals(1, rig.restarts)
        assertEquals(start, ime.editorText.length)
        rig.resume()
        // 输入法把同一段文字又提交了一遍：用户已经被告知它没发出去，不发（免得和用户重新打的重复）。
        ime.commitText("明天天气")
        assertTrue(sent.isEmpty())
        assertEquals("", rig.host.toString())
    }

    @Test
    fun `reset while connected sends the composing text`() {
        ime.setComposingText("明天天气")
        ime.reset()
        assertEquals(listOf("明天天气"), sent)
        assertTrue(rig.notices.isEmpty())
    }

    @Test
    fun `reset keeps committed text and restart starts over`() {
        ime.commitText("abc")
        ime.reset()
        assertTrue(ime.editorText.endsWith("abc"))
        ime.restart()
        assertEquals(start, ime.editorText.length)
        assertEquals(start, ime.selectionStart)
        assertTrue(rig.notices.isEmpty())
    }

    // ------------------------------------------------------------------ 诊断

    @Test
    fun `trace lines carry types positions and lengths but never the text`() {
        val lines = ArrayList<String>()
        ime.trace = { lines += it }
        ime.setComposingText("秘密文字")
        ime.commitText("另外的字")
        ime.setComposingRegion(start, start + 4)
        ime.commitText("改过的字")
        ime.deleteSurroundingText(1, 0)
        assertTrue(lines.size >= 6)
        for (line in lines) {
            for (word in listOf("秘密", "文字", "另外", "改过")) {
                assertTrue("trace line leaks text: $line", !line.contains(word))
            }
        }
        assertTrue(lines.any { it.startsWith("commit len=4") })
        assertTrue(lines.any { it.startsWith("compose len=4") })
        assertTrue(lines.any { it.startsWith("revise ") })
    }

    @Test
    fun `selections and regions out of range are ignored like the framework`() {
        ime.commitText("你好")
        ime.setSelection(-1, 5)
        assertEquals(start + 2, ime.selectionStart)
        ime.setSelection(start + 3, start + 3)
        assertEquals(start + 2, ime.selectionStart)
        ime.setComposingRegion(start + 3, start + 9)
        assertEquals(-1, ime.composingStart)
        assertEquals("你好", rig.host.toString())
    }
}
