package com.p2pscreen.core.input

import com.p2pscreen.core.input.ImeEditTranslator.Notice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 回放 `android/imesim/sequences.txt` 里的全部顺序：手写的 79 段（a–i 组）和随机生成的 300 段。
 * 模拟器上端到端验证回放的是同一份文件。
 *
 * 每走一步都对着「参考编辑框」（照框架的规则回应输入法的调用，不管电脑）核对：
 * - 电脑上的文字和参考编辑框走到同一步的文字一样，也就是系统编辑框里会出现的结果。只要这段里还没有改动被拒过，
 *   这一条每一步都成立；
 * - 改动被拒的那一步（翻译器报 NOT_APPLIED）：被拒的那一处不发（发了就是重复），电脑上留着原来的文字。同一步里别的照常：
 *   定稿待发的组字文字（结果要和参考编辑框一致），电脑的光标跟着输入法的光标挪。
 *
 * 环境变量 `P2PSCREEN_IME_EXPORT=<文件>`（或同名系统属性 `p2pscreen.ime.export`）设了，就把每一段的结果写出去
 * （编号、类别、电脑上的文字、提示、参考编辑框的文字、发给电脑的消息），模拟器那边逐段比对用。
 */
class ImeSequencesTest {
    /** 一步开始之前的情形；下一步开始（或者这段结束）时拿它核对这个步之后的结果。 */
    private class Before(val snapshot: Snapshot, val keys: Int, val sent: Int, val notices: Int, val messages: Int, val played: List<Step>)

    private class Replay(
        val sequence: Sequence,
        val rig: ImeRig,
        val kind: String,
        /** 电脑上的文字和参考编辑框不一样的那些步（被拒之前发生的才算）。 */
        val mismatches: List<String>,
        /** 参考编辑框按系统的规则（不照产品）走完这段之后的文字。 */
        val reference: String,
    )

    private val all: List<Sequence> by lazy { SequenceFile.load() }
    private val handwritten: List<Sequence> by lazy { all.filter { !it.id.startsWith("r") } }
    private val random: List<Sequence> by lazy { all.filter { it.id.startsWith("r") } }

    private val replays = LinkedHashMap<String, Replay>()

    private fun runAll(): Map<String, Replay> {
        if (replays.isNotEmpty()) return replays
        for (s in all) replays[s.id] = replay(s)
        return replays
    }

    private fun randomOf(kind: String) = random.filter { replays.getValue(it.id).kind == kind }

    /** 回放一段。 */
    private fun replay(s: Sequence): Replay {
        val rig = ImeRig()
        val ref = RefEditor()
        val mismatches = ArrayList<String>()
        val compare = stepByStep(s)
        // 环境变量 `P2PSCREEN_IME_TRACE=<编号>[,编号…]`：把这一段每一步前后的情形和翻译器的诊断日志打出来（查不一致用）。
        val trace = traceId.split(',').contains(s.id)
        if (trace) {
            println("== ${s.id}")
            rig.ime.trace = { println("        $it") }
        }
        var refused = false
        // 故事 G：组字中/刚结束时输入法转发的回车，守卫有意拦下——产品的电脑上少一个换行，和参考编辑框（系统规则）不同。
        // 出现这种步之后（像被拒之后一样）不再对着参考框比这一段。
        var diverged = false
        var previous: Pair<Step, Before>? = null
        val played = ArrayList<Step>()
        fun check() {
            val (step, state) = previous ?: return
            val before = state.snapshot
            val keysBefore = state.keys
            val sentBefore = state.sent
            previous = null
            val after = rig.snapshot()
            if (trace) {
                println("    '${step.line}'  composing=${before.composing}  host ${before.host} -> ${after.host}  ref=${ref.string.escapeForTrace()}  messages=${rig.messages.drop(state.messages)}  notices=${rig.notices.drop(state.notices)}")
            }
            if (after.notApplied > before.notApplied) {
                // 这一步里有改动没发出去：被拒的那一处不发（发了就是重复），电脑上留着原来的文字。同一步里别的照常。
                val pressed = rig.keys.drop(keysBefore)
                assertTrue("${s.id} '${step.line}' was refused but pressed ${pressed.joinToString()}", pressed.all { it == Key.LEFT || it == Key.RIGHT })
                if (before.composing == null) {
                    // 没有待发的组字文字：不发文字，除了挪光标的左右方向键之外不按键。
                    assertTrue("${s.id} '${step.line}' was refused but typed text", after.typed == before.typed)
                    assertTrue("${s.id} '${step.line}' was refused but the computer text changed", after.host == before.host)
                } else if (compare && !refused) {
                    // 有待发的组字文字：先定稿它。定稿的结果要等于参考编辑框走完之前的调用、再结束组字；之后被拒的那处不再动电脑。
                    val afterFlush = RefEditor().apply {
                        state.played.forEach(::apply)
                        finishComposingText()
                    }
                    // 这一步里的结果只有两种：什么都没发（电脑保持原样），或者先定稿成功、之后那处被拒（等于参考编辑框定稿后的样子）。
                    assertTrue(
                        "${s.id} '${step.line}': a change was refused but the computer text changed",
                        after.host == before.host || after.host == afterFlush.string,
                    )
                    // 提示里说的是没发出去的那段文字：待发的组字文字，或者这一步要换上去的文字。
                    val told = rig.notices.drop(state.notices).filter { it.first == Notice.NOT_APPLIED }.map { it.second }
                    assertTrue(
                        "${s.id} '${step.line}': neither '${before.composing}' nor '${step.text}' is in the notices $told",
                        told.contains(before.composing) || (step.text.isNotEmpty() && told.contains(step.text)),
                    )
                }
                // 再往后两边有意不同：电脑上留着旧文字。
                refused = true
                return
            }
            // 组字进行中，还没发出去的组字文字电脑上看不到（有意的）：等这一段组字结束（提交、结束组字）再比。
            // 守卫拦过回车之后（diverged）产品有意和系统规则不同，也不再比。
            if (!compare || refused || diverged || after.composing != null) return
            val host = after.host
            if (host != ref.string) {
                mismatches += "${s.id} after '${step.line}': computer=${escape(host)} reference=${escape(ref.string)}"
            }
        }
        try {
            rig.play(s) { step ->
                check()
                if (step != null) {
                    // 守卫判定要在这一步执行前看（onStep 在执行前调用；此时钟还没走这一步的 delay——
                    // 带 delay 的两段都没有回车步，不受影响）。
                    if (isGuardedEnter(step) && rig.ime.wouldBlockImeEnter()) diverged = true
                    previous = step to Before(rig.snapshot(), rig.keys.size, rig.sent.size, rig.notices.size, rig.messages.size, played.toList())
                    ref.apply(step)
                    played += step
                } else if (s.after == "hide") {
                    ref.finishComposingText()
                    check()
                }
            }
        } catch (e: RuntimeException) {
            // 哪一段、哪一步：单独看堆栈找不出来。
            throw AssertionError("${s.id} at '${previous?.first?.line ?: s.id}' threw $e", e)
        }
        // 这一段走完之后输入法不再组字（模拟器上每一段结束、下一份脚本开始前也是这样）：待发的组字文字发出去，再比最后的文字。
        rig.ime.finishComposingText()
        val last = rig.host.toString()
        if (trace) println("    (finish composing)  host -> $last")
        if (compare && !refused && !diverged && last != ref.string) {
            mismatches += "${s.id} at the end: computer=${escape(last)} reference=${escape(ref.string)}"
        }
        val kind = when {
            rig.ime.notApplied > 0 -> REFUSED
            rig.ime.revisions > 0 -> REWRITTEN
            else -> ADDED
        }
        val plain = RefEditor().apply { play(s) }
        return Replay(s, rig, kind, mismatches, plain.string)
    }

    /** 有 debug 步（点了画面、焦点变了、断线）或者写了 expect-ref 的段：产品行为和系统编辑框有意不同，不逐步比。 */
    private fun stepByStep(s: Sequence) = s.expectRef == null && s.steps.none { Step.parse(it).op == "debug" }

    /** 这一步是不是「输入法转发的回车/动作键」——守卫（故事 G）可能有意拦下的那两种。 */
    private fun isGuardedEnter(step: Step) =
        step.op == "action" ||
            (step.op == "key" && (step.words.firstOrNull() == "ENTER" || step.words.firstOrNull() == "NUMPAD_ENTER"))

    private fun escape(text: String) = Step.escape(text).ifEmpty { "(empty)" }

    private fun String.escapeForTrace() = Step.escape(this).ifEmpty { "(empty)" }

    // ------------------------------------------------------------------ 文件本身

    @Test
    fun `the file has the handwritten and the random sequences`() {
        assertEquals(79, handwritten.size)
        assertEquals(300, random.size)
        assertEquals(all.size, all.map { it.id }.toSet().size)
        assertEquals((1..300).map { "r%04d".format(it) }, random.map { it.id })
        for (s in handwritten) {
            assertTrue("${s.id} has no group", s.group.isNotEmpty())
            assertTrue("${s.id} has no name", s.name.isNotEmpty())
            assertTrue("${s.id} has no expect", s.expect != null)
            assertTrue("${s.id} has no steps", s.steps.isNotEmpty())
        }
        // 随机的段没有手写的期望：期望由参考编辑框算出来。
        assertTrue(random.all { it.expect == null && it.expectRef == null && it.notice.isEmpty() })
        for (group in listOf("a", "b", "c", "d", "e", "f", "g", "h", "i")) {
            assertTrue("no sequence in group $group", handwritten.any { it.group == group })
        }
    }

    // ------------------------------------------------------------------ 手写的段

    @Test
    fun `handwritten sequences end with the expected text`() {
        val bad = ArrayList<String>()
        for (s in handwritten) {
            val host = runAll().getValue(s.id).rig.host.toString()
            if (host != s.expect) bad += "${s.id}: expected ${escape(s.expect!!)} but was ${escape(host)}"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun `handwritten sequences show the promised notices`() {
        val bad = ArrayList<String>()
        for (s in handwritten) {
            val notices = runAll().getValue(s.id).rig.notices
            val kinds = notices.map { it.first }.toSet()
            val ok = when (s.notice) {
                "" -> notices.isEmpty()
                "not-applied" -> notices.isNotEmpty() && kinds == setOf(Notice.NOT_APPLIED)
                "unsent" -> notices.isNotEmpty() && kinds == setOf(Notice.UNSENT)
                else -> false
            }
            if (!ok) bad += "${s.id}: notice '${s.notice}' but got ${notices.map { it.first }}"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun `the reference editor agrees with the expectations written in the file`() {
        // 模拟器里系统自己的 EditText 给出的结果要和这里算出来的一样。
        val bad = ArrayList<String>()
        for (s in handwritten) {
            val ref = runAll().getValue(s.id).reference
            if (ref != s.wantedRef()) bad += "${s.id}: reference ${escape(ref)} but the file says ${escape(s.wantedRef()!!)}"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun `handwritten sequences track the reference editor step by step`() {
        val bad = ArrayList<String>()
        for (s in handwritten) bad += runAll().getValue(s.id).mismatches
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    // ------------------------------------------------------------------ 随机的段

    @Test
    fun `random sequences track the reference editor until a change is refused`() {
        // 被拒之前（含被拒那一步）电脑上的文字每一步都和参考编辑框一样；被拒的步什么都不发，上面已经断言过。
        val bad = ArrayList<String>()
        for (s in random) bad += runAll().getValue(s.id).mismatches
        assertTrue(bad.take(40).joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun `random sequences fall into the three expected groups`() {
        runAll()
        // 数字是第一次运行时数出来再写进来的（报告里分开写了每一类的行为），不是推出来的：
        // 改写了旧文字并且删掉了的、改写但删不了所以没发的、只有新增文字的。改了生成器或产品的行为之后要重新数。
        assertEquals(REFUSED_COUNT, randomOf(REFUSED).size)
        assertEquals(REWRITTEN_COUNT, randomOf(REWRITTEN).size)
        assertEquals(ADDED_COUNT, randomOf(ADDED).size)
        assertEquals(300, REFUSED_COUNT + REWRITTEN_COUNT + ADDED_COUNT)
    }

    @Test
    fun `results can be exported for the emulator run`() {
        runAll()
        println(
            "ime sequences: handwritten ${handwritten.size}, random ${random.size} " +
                "(rewritten ${randomOf(REWRITTEN).size}, refused ${randomOf(REFUSED).size}, added ${randomOf(ADDED).size})",
        )
        val target = System.getenv("P2PSCREEN_IME_EXPORT") ?: System.getProperty("p2pscreen.ime.export") ?: return
        val out = StringBuilder("id\tkind\ttext\tnotices\tref\tmsgs\n")
        for ((id, r) in replays) {
            val notices = r.rig.notices.joinToString(",") { it.first.name }
            val messages = r.rig.messages.joinToString(",", "[", "]") { "\"" + Step.escape(it) + "\"" }
            out.append(id).append('\t').append(r.kind).append('\t').append(Step.escape(r.rig.host.toString()))
                .append('\t').append(notices).append('\t').append(Step.escape(r.reference)).append('\t').append(messages).append('\n')
        }
        File(target).writeText(out.toString())
    }

    private companion object {
        val traceId = System.getenv("P2PSCREEN_IME_TRACE") ?: System.getProperty("p2pscreen.ime.trace") ?: ""

        const val ADDED = "added"
        const val REWRITTEN = "rewritten"
        const val REFUSED = "refused"
        const val ADDED_COUNT = 202
        const val REWRITTEN_COUNT = 96
        const val REFUSED_COUNT = 2
    }
}
