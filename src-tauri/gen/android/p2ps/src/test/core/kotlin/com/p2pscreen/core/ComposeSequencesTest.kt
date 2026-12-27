package com.p2pscreen.core.input

import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.protocol.InputEncoder
import com.p2pscreen.core.protocol.Json
import com.p2pscreen.core.protocol.Proto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回放 `android/imesim/compose-sequences.txt`：给 0.2.3 起的输入框写的顺序，都是语音输入的样子
 * （边说边出字、上屏、退格重说、挪光标回头改，android/docs/compose-box.md）。模拟器上端到端验证回放的是同一份文件
 * （`replay.js run --target compose`）。
 *
 * 输入框是系统自己的多行编辑框：输入法的调用按参考编辑框（[RefEditor]）的规则改里面的文字，一路上不给电脑发任何东西。
 * 输入法的动作键就是「发送」（[ComposeBox.send]）：那一步之前输入框里的文字这时发走，之后的输入接着留在输入框里。
 * 一段走完补一个 finish 再「发送」（和模拟器上一样）：发走的是输入框里的整段文字，只有 text 消息，
 * 每条不超过 512 个码点、代理对不被切开，发完输入框是空的。
 */
class ComposeSequencesTest {
    /** 一段的回放结果：[sends] 是每次「发送」时输入框里的文字，[messages] 是走完这一段、最后一次「发送」之后线路上的全部消息。 */
    private class Run(val sends: List<String>, val beforeLast: List<String>, val messages: List<String>, val reference: String)

    private val all: List<Sequence> by lazy { SequenceFile.load("compose-sequences.txt") }

    private val byId: Map<String, Sequence> by lazy { all.associateBy { it.id } }

    private val runs = LinkedHashMap<String, Run>()

    private fun run(s: Sequence): Run {
        runs[s.id]?.let { return it }
        val messages = ArrayList<String>()
        val pipeline = InputPipeline(CoordinateMapper(), transport = { messages += it }, encode = { InputEncoder.encode(it) }, now = { 0L })
        pipeline.unlock()
        var box = RefEditor()
        val reference = RefEditor()
        val sends = ArrayList<String>()
        fun send() {
            // 界面把输入框里的整段文字交给 ComposeBox.send；发出去之后输入框清空（算作一个新的编辑框）。
            val text = box.string
            assertEquals("${s.id} 发送 ${Step.escape(text).ifEmpty { "(空)" }}", if (text.isEmpty()) ComposeBox.Result.EMPTY else ComposeBox.Result.SENT, pipeline.compose.send(text))
            pipeline.compose.edit("")
            assertEquals("${s.id} 发送之后草稿是空的", "", pipeline.compose.draft())
            if (text.isNotEmpty()) sends += text
            box = RefEditor()
        }
        for (line in s.steps) {
            val step = Step.parse(line)
            if (step.op == "action") send() else if (step.op != "debug") {
                box.apply(step)
                reference.apply(step)
            }
        }
        if (s.after != "hide") for (editor in listOf(box, reference)) editor.apply(Step.parse("finish"))
        val beforeLast = messages.toList()
        send()
        return Run(sends, beforeLast, messages.toList(), reference.string).also { runs[s.id] = it }
    }

    private fun texts(messages: List<String>) = messages.map { Json.parseObject(it)["text"] as String }

    private fun types(messages: List<String>) = messages.map { Json.parseObject(it)["type"] }

    private fun codePoints(text: String) = text.codePointCount(0, text.length)

    private val withAction get() = all.filter { s -> s.steps.any { Step.parse(it).op == "action" } }

    @Test
    fun `the file has the compose sequences`() {
        assertEquals((1..19).map { "v$it" }, all.map { it.id })
        assertTrue(all.all { it.group == "v" && it.name.isNotEmpty() && it.expect != null && it.steps.isNotEmpty() })
        // 动作键在中间的那一段（v10）才写 expect-action、expect-ref：别的段写了也没人看，容易和实际不符。
        assertEquals(listOf("v10"), withAction.map { it.id })
        assertEquals(listOf("v10"), all.filter { it.expectAction != null }.map { it.id })
        assertEquals(listOf("v10"), all.filter { it.expectRef != null }.map { it.id })
    }

    @Test
    fun `the reference editor ends with the text written in the file`() {
        for (s in all) assertEquals("${s.id} ${s.name}", s.wantedRef(), run(s).reference)
    }

    @Test
    fun `typing editing and deleting never send anything`() {
        for (s in all) {
            // 动作键之前的所有步骤走完，线路上什么都没有。
            if (s.expectAction == null) assertEquals("${s.id} 最后点「发送」之前发出了", emptyList<String>(), run(s).beforeLast)
        }
        // 整段里只有最后那一下「发送」（输入框空着的时候这一下什么都不发，v12 就是）；v10 多一下动作键，那一下发走的是 expect-action。
        for (s in all) {
            val wanted = listOfNotNull(s.expectAction?.takeIf { it.isNotEmpty() }, s.expect?.takeIf { it.isNotEmpty() })
            assertEquals(s.id, wanted, run(s).sends)
        }
        assertEquals(listOf("你好"), texts(run(byId.getValue("v10")).beforeLast))
    }

    @Test
    fun `send sends exactly what the box shows`() {
        for (s in all) {
            // 最后一次「发送」时输入框里的文字就是文件里写的 expect（v12 是空的：这一下什么都不发）。
            assertEquals("${s.id} ${s.name}", s.expect, run(s).sends.lastOrNull() ?: "")
        }
        assertEquals(listOf("你好", "再见"), run(byId.getValue("v10")).sends)
    }

    @Test
    fun `everything typed reaches the computer exactly once as text messages`() {
        for (s in all) {
            val r = run(s)
            // 发走的只有 text 消息（没有按键、没有鼠标）。
            assertEquals("${s.id} 消息的类型", r.messages.map { "text" }, types(r.messages))
            // 每一次「发送」的文字各分成几条，连起来正好是输入框里的那一段：这一段输入的全部文字一个不多、一个不少地到了电脑上。
            assertEquals("${s.id} 线路上的消息", r.sends.flatMap { InputEncoder.textChunks(it) }, texts(r.messages))
            assertEquals("${s.id} 到电脑上的文字", r.reference, texts(r.messages).joinToString(""))
        }
    }

    @Test
    fun `long text is split into messages of at most 512 code points without splitting an emoji`() {
        for (s in all) {
            val chunks = texts(run(s).messages)
            for ((n, chunk) in chunks.withIndex()) {
                assertTrue("${s.id} 第 ${n + 1} 条消息有 ${codePoints(chunk)} 个码点", codePoints(chunk) in 1..Proto.MAX_TEXT_CODE_POINTS)
                assertTrue("${s.id} 第 ${n + 1} 条消息的开头不是代理对的后一半", !chunk.first().isLowSurrogate())
                assertTrue("${s.id} 第 ${n + 1} 条消息的末尾不是代理对的前一半", !chunk.last().isHighSurrogate())
            }
        }
        // v2：527 个码点，分成 512 + 15；v13：第二条正好从一个表情开始；v12：全删光了，一条都不发。
        assertEquals(listOf(512, 15), texts(run(byId.getValue("v2")).messages).map { codePoints(it) })
        val emoji = texts(run(byId.getValue("v13")).messages)
        assertEquals(2, emoji.size)
        assertTrue(emoji[1].startsWith("😀"))
        assertEquals(emptyList<String>(), run(byId.getValue("v12")).messages)
    }

    @Test
    fun `nothing is sent while the computer has paused control and the text stays as a draft`() {
        val s = byId.getValue("v1")
        val messages = ArrayList<String>()
        val pipeline = InputPipeline(CoordinateMapper(), transport = { messages += it }, encode = { InputEncoder.encode(it) }, now = { 0L })
        val box = RefEditor()
        for (line in s.steps) box.apply(Step.parse(line))
        val unsent = ArrayList<ComposeBox.Unsent>()
        pipeline.compose.onUnsent = { unsent += it }
        pipeline.compose.edit(box.string)
        assertEquals(ComposeBox.Result.BLOCKED, pipeline.compose.send(box.string))
        assertEquals(emptyList<String>(), messages)
        assertEquals(s.expect, pipeline.compose.draft())
        pipeline.lock()
        assertEquals(listOf(ComposeBox.Reason.GATE_CLOSED), unsent.map { it.reason })
        assertEquals(listOf(s.expect), unsent.map { it.text })
        assertEquals("", pipeline.compose.draft())
    }
}
