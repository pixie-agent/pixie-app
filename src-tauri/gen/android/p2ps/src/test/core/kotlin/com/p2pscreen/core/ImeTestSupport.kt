package com.p2pscreen.core.input

import com.p2pscreen.core.input.ImeEditTranslator.Notice
import java.io.File

/**
 * 输入法翻译的测试工具（只在测试里用）：
 * - [FakeHostField]：假的电脑输入框；
 * - [ImeRig]：翻译器 + 假电脑输入框，像接入层和输入管线那样把输入法的调用和别的输入事件交给翻译器；
 * - [RefEditor]：参考编辑框，照框架的规则回应输入法的调用，不管电脑；
 * - [Sequence]：`android/imesim/sequences.txt` 里的一段回放脚本，和模拟器上回放的是同一份。
 */

// ------------------------------------------------------------------ 假的电脑输入框

/**
 * 假的电脑输入框：只懂「打一段文字、退格、向前删除、左右移、回车、Tab」，和宿主试运行模式下
 * `replay/hostfield.js` 按输入账本算出来的文字是同一套规则。一次退格删掉光标前的一个字（字素簇）。
 *
 * 这里判断「一个字」用的是自己的一套简化规则（基字符加后面的组合符号、变体选择符、肤色、ZWJ 序列、成对的国旗），
 * 不借用翻译器用的 [Graphemes]：两边各算各的，对不上就说明有一边错了。
 */
internal class FakeHostField {
    val text = StringBuilder()
    var caret = 0

    fun type(value: String) {
        // 宿主注入文字时会丢掉一些控制字符（Injector.swift 的 sanitizedText）。
        val clean = StringBuilder()
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val dropped = (cp < 0x20 && cp != 0x09 && cp != 0x0A && cp != 0x0D) || cp == 0x7F ||
                cp in 0x80..0x9F || cp == 0x202D || cp == 0x202E
            if (!dropped) clean.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        text.insert(caret, clean.toString())
        caret += clean.length
    }

    fun key(key: Key) {
        val all = text.toString()
        when (key) {
            Key.BACKSPACE -> if (caret > 0) {
                val from = clusterStart(all, caret)
                text.delete(from, caret)
                caret = from
            }

            Key.DELETE -> if (caret < text.length) text.delete(caret, clusterEnd(all, caret))

            Key.LEFT -> if (caret > 0) caret = clusterStart(all, caret)

            Key.RIGHT -> if (caret < text.length) caret = clusterEnd(all, caret)

            Key.ENTER -> type("\n")

            Key.TAB -> type("\t")

            else -> Unit
        }
    }

    override fun toString(): String = text.toString()

    private fun clusterStart(all: String, upTo: Int): Int {
        var start = 0
        while (true) {
            val end = clusterEnd(all, start)
            if (end >= upTo) return start
            start = end
        }
    }

    /** [from] 所在的那个字的末尾。 */
    private fun clusterEnd(all: String, from: Int): Int {
        val base = all.codePointAt(from)
        var i = from + Character.charCount(base)
        if (base == '\r'.code && i < all.length && all[i] == '\n') return i + 1
        if (base in FLAGS) return if (i < all.length && all.codePointAt(i) in FLAGS) i + 2 else i
        while (i < all.length) {
            val cp = all.codePointAt(i)
            val kind = Character.getType(cp)
            val glue = kind == Character.NON_SPACING_MARK.toInt() || kind == Character.ENCLOSING_MARK.toInt() ||
                kind == Character.COMBINING_SPACING_MARK.toInt() || cp == 0x200D ||
                cp in 0xFE00..0xFE0F || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F
            // ZWJ 后面接的那一个也算进来（🚴‍♂️、👨‍👩‍👧‍👦 这样的序列是一个字）。
            val joined = i > from + Character.charCount(base) && all.codePointBefore(i) == 0x200D
            if (!glue && !joined) break
            i += Character.charCount(cp)
        }
        return i
    }

    private companion object {
        val FLAGS = 0x1F1E6..0x1F1FF
    }
}

// ------------------------------------------------------------------ 回放脚本

/** 一段回放脚本。字段来自脚本里的 `# 名字: 值` 说明行。 */
internal class Sequence(val id: String) {
    var group = ""
    var name = ""
    var expect: String? = null
    var expectRef: String? = null

    /** compose-sequences.txt：带动作键的段里，动作键那一步之前的文字（动作键就是「发送」）。 */
    var expectAction: String? = null
    var delay = 0
    var after = ""
    var notice = ""
    val steps = ArrayList<String>()

    /** 产品行为和参考编辑框有意不同时写的参考结果；没写就和 [expect] 相同。 */
    fun wantedRef(): String? = expectRef ?: expect
}

/** 脚本里的一步，和模拟输入法 `SimIme.parseLine` 的规矩一致。 */
internal class Step private constructor(val op: String, val args: List<String>, val text: String, val line: String) {
    /** 不带 `=` 的参数（位置、键名）。 */
    val words: List<String> = args.filter { !it.contains('=') }

    fun option(name: String): Int? {
        val value = args.firstOrNull { it.startsWith("$name=") }?.substringAfter('=') ?: return null
        return if (value.startsWith("0x")) value.substring(2).toIntOrNull(16) else value.toIntOrNull()
    }

    val cursor: Int get() = option("cursor") ?: 1

    companion object {
        private val TEXT_OPS = setOf("compose", "commit", "replace")

        fun parse(raw: String): Step {
            val line = raw.trim()
            val colon = line.indexOf(':')
            val head = (if (colon >= 0) line.substring(0, colon) else line.substringBefore('#')).trim()
            val tokens = head.split(Regex("\\s+"))
            val op = tokens[0]
            val args = tokens.drop(1)
            if (op in TEXT_OPS) return Step(op, args, unescape(line.substring(colon + 1).removePrefix(" ")), line)
            return Step(op, args, "", line)
        }

        fun unescape(raw: String): String {
            if (!raw.contains('\\')) return raw
            val b = StringBuilder()
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '\\' && i + 1 < raw.length) {
                    when (raw[i + 1]) {
                        'n' -> b.append('\n')
                        'r' -> b.append('\r')
                        't' -> b.append('\t')
                        's' -> b.append(' ')
                        else -> b.append(raw[i + 1])
                    }
                    i += 2
                } else {
                    b.append(raw[i])
                    i++
                }
            }
            return b.toString()
        }

        fun escape(text: String): String {
            val b = StringBuilder()
            for (c in text) {
                when (c) {
                    '\n' -> b.append("\\n")
                    '\r' -> b.append("\\r")
                    '\t' -> b.append("\\t")
                    '\\' -> b.append("\\\\")
                    else -> b.append(c)
                }
            }
            return b.toString()
        }
    }
}

internal object SequenceFile {
    private val HEADER = Regex("^#\\s+(group|name|expect|expect-ref|expect-action|delay|after|notice)\\s*:\\s*(.*)$")

    /** 读 `android/imesim/sequences.txt`：模拟器上回放和这里的单元测试共用这一份。 */
    fun load(): List<Sequence> = load("sequences.txt")

    /** 读 imesim 目录下的一份顺序文件（sequences.txt，或者给输入框写的 compose-sequences.txt）。 */
    fun load(name: String): List<Sequence> {
        val file = locate(name)
            ?: error("$name not found (looked under ${System.getProperty("user.dir")})")
        val out = ArrayList<Sequence>()
        var current: Sequence? = null
        for (raw in file.readLines()) {
            val line = raw.trim()
            if (line.startsWith("## ")) {
                current = Sequence(line.removePrefix("## ").trim())
                out += current
            } else if (line.isEmpty()) {
                Unit
            } else if (line.startsWith("#")) {
                // 说明行（`# 名字: 值`）一般写在步骤后面，这一段里哪里出现都算；别的注释不理。
                val hit = HEADER.matchEntire(line) ?: continue
                val s = current ?: continue
                when (hit.groupValues[1]) {
                    "group" -> s.group = hit.groupValues[2]
                    "name" -> s.name = hit.groupValues[2]
                    "expect" -> s.expect = Step.unescape(hit.groupValues[2])
                    "expect-ref" -> s.expectRef = Step.unescape(hit.groupValues[2])
                    "expect-action" -> s.expectAction = Step.unescape(hit.groupValues[2])
                    "delay" -> s.delay = hit.groupValues[2].toInt()
                    "after" -> s.after = hit.groupValues[2]
                    "notice" -> s.notice = hit.groupValues[2]
                }
            } else {
                (current ?: error("step before the first '## id'")).steps += line
            }
        }
        return out
    }

    /** Gradle 跑测试时的工作目录是 android/core；从那里往上找 imesim/<文件名>。 */
    private fun locate(name: String): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(5) {
            val candidate = File(dir, "imesim/$name")
            if (candidate.isFile) return candidate
            dir = dir?.parentFile
        }
        return null
    }
}

// ------------------------------------------------------------------ 翻译器 + 假电脑输入框

/** 一步执行前后翻译器对外做了什么。 */
/** 一步执行前后翻译器对外做了什么，以及此时组字区里的文字（没有组字区时为 null）。 */
/** [composing] 是这一刻的组字文字（还没发出去的，或者已经在电脑上的）。 */
internal class Snapshot(val keys: Int, val typed: Int, val notApplied: Int, val host: String, val composing: String?)

/** 翻译器 + 假电脑输入框。接入层和输入管线做的事这里照着做一遍。 */
internal class ImeRig() {
    /** 假时钟（毫秒）。 */
    var clock = 0L

    val sent = ArrayList<String>()
    val keys = ArrayList<Key>()

    /** 发给电脑的消息，按先后次序：`t:<文字>` 或 `k:<键>`（模拟器上核对 App 实际发出去的消息时用）。 */
    val messages = ArrayList<String>()
    val notices = ArrayList<Pair<Notice, String>>()
    var restarts = 0
    var sendable = true
    val host = FakeHostField()

    val ime = ImeEditTranslator(
        onText = { value ->
            sent += value
            messages += "t:$value"
            host.type(value)
        },
        onKey = { key ->
            keys += key
            messages += "k:$key"
            host.key(key)
        },
        canSend = { sendable },
        now = { clock },
    )

    init {
        ime.onNotice = { kind, text -> notices += kind to text }
        ime.onRestartInput = { restarts += 1 }
    }

    /**
     * 不是输入法的输入事件（工具栏按键、手势、物理键盘）：像 `InputPipeline.sink` 那样，先告诉翻译器，再发给电脑。
     * 按下的键在电脑上起作用；松开（`KeyUp`）只是配套的，不打出字。
     */
    fun external(event: InputEvent) {
        ime.onExternalEvent(event)
        when (event) {
            is InputEvent.KeyPress -> {
                messages += "k:${event.key}"
                host.key(event.key)
            }

            is InputEvent.KeyDown -> {
                messages += "k:${event.key}"
                host.key(event.key)
            }

            is InputEvent.Text -> {
                messages += "t:${event.text}"
                host.type(event.text)
            }

            else -> Unit
        }
    }

    fun click() {
        // 点在空的输入框上：电脑上的光标不动。
        ime.onExternalEvent(InputEvent.Click(MouseButton.LEFT, 0.5f, 0.5f))
    }

    fun pause() {
        sendable = false
        ime.reset()
    }


    fun resume() {
        sendable = true
    }

    fun snapshot() = Snapshot(
        keys.size,
        sent.sumOf { it.length },
        notices.count { it.first == Notice.NOT_APPLIED },
        host.toString(),
        ime.composingStart.takeIf { it >= 0 }?.let { ime.editorText.substring(it, ime.composingEnd) },
    )

    fun noticesOf(kind: Notice): List<String> = notices.filter { it.first == kind }.map { it.second }

    /**
     * 回放一段脚本。[onStep] 在每一步之前调用一次（参数是那一步）；`after` 也做完之后再调用一次（参数是 null）。
     * 时钟每一步走过脚本的 [Sequence.delay]。
     */
    fun play(sequence: Sequence, onStep: (Step?) -> Unit = {}) {
        val origin = ime.editorText.length
        for (line in sequence.steps) {
            val s = Step.parse(line)
            onStep(s)
            clock += sequence.delay
            // 位置：不小于 0 从这段自己的文字的开头数，小于 0 从编辑框末尾往前数，end 是末尾。
            fun at(word: String?): Int {
                if (word == null || word == "end") return ime.editorText.length
                val v = word.toInt()
                return if (v >= 0) origin + v else maxOf(ime.editorText.length + v, 0)
            }
            when (s.op) {
                "compose" -> ime.setComposingText(s.text, s.cursor)
                "commit" -> ime.commitText(s.text, s.cursor)
                "finish" -> ime.finishComposingText()
                "region" -> ime.setComposingRegion(at(s.words.getOrNull(0) ?: "0"), at(s.words.getOrNull(1) ?: "0"))
                "select" -> {
                    val a = s.words.getOrNull(0) ?: "-1"
                    ime.setSelection(at(a), at(s.words.getOrNull(1) ?: a))
                }

                "delete" -> ime.deleteSurroundingText(s.words.getOrNull(0)?.toInt() ?: 1, s.words.getOrNull(1)?.toInt() ?: 0)
                "deletecp" -> ime.deleteSurroundingTextInCodePoints(s.words.getOrNull(0)?.toInt() ?: 1, s.words.getOrNull(1)?.toInt() ?: 0)
                "replace" -> ime.replaceText(at(s.words.getOrNull(0) ?: "0"), at(s.words.getOrNull(1) ?: "0"), s.text, s.cursor)
                "action" -> ime.performEditorAction()
                "key" -> key(s)
                "debug" -> debug(s)
                // 批量编辑只计数；询问和等待不改状态。
                "begin", "end", "query", "wait" -> Unit
                else -> error("unknown op '${s.op}' in ${sequence.id}")
            }
        }
        if (sequence.after == "hide") ime.onImeHidden()
        onStep(null)
    }

    /**
     * 输入法用按键事件发来的键：接入层 `RemoteInputConnection.sendKeyEvent` 的做法。退格、向前删除、回车接入层自己处理，
     * 按下和松开都不转发；左右方向键记下光标之后照物理键盘那条路转发给 `RemoteActivity`，按下、松开各一个事件。
     */
    private fun key(s: Step) {
        when (val name = s.words.firstOrNull()) {
            "DEL" -> ime.pressBackspace()
            "FORWARD_DEL" -> ime.pressForwardDelete()
            "ENTER", "NUMPAD_ENTER" -> ime.pressEnter()
            "DPAD_LEFT" -> {
                ime.moveCaret(-1)
                external(InputEvent.KeyDown(Key.LEFT, emptySet()))
                external(InputEvent.KeyUp(Key.LEFT, emptySet()))
            }

            "DPAD_RIGHT" -> {
                ime.moveCaret(1)
                external(InputEvent.KeyDown(Key.RIGHT, emptySet()))
                external(InputEvent.KeyUp(Key.RIGHT, emptySet()))
            }

            else -> external(InputEvent.KeyPress(Key.valueOf(checkNotNull(name)), emptySet()))
        }
    }

    /** App 那边一件不是输入法做的事（模拟输入法发调试广播）。 */
    private fun debug(s: Step) {
        val first = s.args.firstOrNull()
        when {
            first == "tap" -> click()
            first == "focus" -> ime.onHostFocusChanged()
            "action=pause" in s.args -> pause()
            "action=resume" in s.args -> resume()
            else -> error("unknown debug step '${s.op} ${s.args.joinToString(" ")}'")
        }
    }
}

// ------------------------------------------------------------------ 参考编辑框

/**
 * 参考编辑框：照框架的规则（`BaseInputConnection`、`BaseKeyListener`、`SpannableStringBuilder`）回应输入法的调用，
 * 只管文字，不管电脑。期望结果用它算，不用翻译器自己的状态。
 */
internal class RefEditor() {
    private val text = StringBuilder()
    private var selStart = 0
    private var selEnd = 0
    private var compStart = -1
    private var compEnd = -1

    val string: String get() = text.toString()

    private fun lo() = minOf(selStart, selEnd)
    private fun hi() = maxOf(selStart, selEnd)
    private fun composing() = compStart >= 0

    private fun place(caret: Int) {
        selStart = caret
        selEnd = caret
    }

    fun commitText(value: String, n: Int = 1) {
        // 有组字区时换掉的是组字区，不是选区（BaseInputConnection.replaceText）。
        val has = composing()
        val a = if (has) compStart else lo()
        val b = if (has) compEnd else hi()
        compStart = -1
        replace(a, b, value, n)
    }

    fun setComposingText(value: String, n: Int = 1) {
        // 有组字区换掉组字区，没有就换掉选区（选区是折叠的时候就是在光标处插入）。
        val a = if (composing()) compStart else lo()
        val b = if (composing()) compEnd else hi()
        replace(a, b, value, n)
        compStart = a
        compEnd = a + value.length
    }

    fun finishComposingText() {
        compStart = -1
    }

    fun setComposingRegion(a: Int, b: Int) {
        val length = text.length
        var s = a.coerceIn(0, length)
        var e = b.coerceIn(0, length)
        if (e < s) {
            val t = s
            s = e
            e = t
        }
        compStart = if (e == s) -1 else s
        compEnd = e
    }

    fun setSelection(a: Int, b: Int) {
        val length = text.length
        if (a < 0 || b < 0 || a > length || b > length) return
        selStart = a
        selEnd = b
    }

    fun replaceText(a: Int, b: Int, value: String, n: Int) {
        require(a >= 0 && b >= 0) { "start and end must be non-negative" }
        compStart = -1
        // 超出末尾的位置夹到末尾（框架的做法）。
        replace(minOf(a, b).coerceAtMost(text.length), maxOf(a, b).coerceAtMost(text.length), value, n)
    }

    fun deleteSurroundingText(before: Int, after: Int, byCodePoint: Boolean = false) {
        // 框架不管组字区（BaseInputConnection.deleteSurroundingText）：组字区不动，删它前后的字。
        var pa = lo()
        var pb = hi()
        if (composing()) {
            pa = minOf(pa, compStart)
            pb = maxOf(pb, compEnd)
        }
        val d0 = if (byCodePoint) back(pa, before) else maxOf(pa - before, 0)
        val removedBefore = pa - d0
        text.delete(d0, pa)
        pb -= removedBefore
        val d1 = if (byCodePoint) forward(pb, after) else minOf(pb + after, text.length)
        text.delete(pb, d1)
        selStart = (selStart - removedBefore).coerceIn(0, text.length)
        selEnd = (selEnd - removedBefore).coerceIn(0, text.length)
        if (composing()) {
            compStart -= removedBefore
            compEnd -= removedBefore
        }
    }

    fun key(name: String) {
        val all = all
        when (name) {
            // 有选区时删掉的是选区（按键交给了编辑框自己处理）。
            "DEL" -> if (lo() < hi()) {
                text.delete(lo(), hi())
                clipComposing(lo(), hi())
                place(lo())
            } else if (lo() > 0) {
                val caret = lo()
                val from = Graphemes.floor(all, caret - 1)
                text.delete(from, caret)
                place(from)
                clipComposing(from, caret)
            }

            "FORWARD_DEL" -> if (lo() < hi()) {
                text.delete(lo(), hi())
                clipComposing(lo(), hi())
                place(lo())
            } else if (lo() < text.length) {
                val caret = lo()
                val to = Graphemes.ceil(all, caret + 1)
                text.delete(caret, to)
                clipComposing(caret, to)
            }

            "ENTER", "NUMPAD_ENTER" -> replace(lo(), hi(), "\n", 1)

            "DPAD_LEFT" -> if (lo() > 0) place(Graphemes.floor(all, lo() - 1))

            "DPAD_RIGHT" -> if (lo() < text.length) place(Graphemes.ceil(all, lo() + 1))

            // 别的键不动文字。
            else -> Unit
        }
    }

    private val all: String get() = text.toString()

    /** [from, to) 被删掉了：组字区跟着缩。 */
    private fun clipComposing(from: Int, to: Int) {
        if (!composing()) return
        // 位置 p 前面被删掉的字数。
        fun moved(p: Int) = p - (minOf(p, to) - minOf(p, from))
        compStart = moved(compStart)
        compEnd = moved(compEnd)
        if (compEnd <= compStart) compStart = -1
    }

    private fun back(from: Int, count: Int): Int {
        var i = from
        repeat(count.coerceAtLeast(0)) {
            if (i > 0) {
                i--
                if (i > 0 && text[i].isLowSurrogate()) i--
            }
        }
        return i
    }

    private fun forward(from: Int, count: Int): Int {
        var i = from
        repeat(count.coerceAtLeast(0)) {
            if (i < text.length) {
                i++
                if (i < text.length && text[i - 1].isHighSurrogate()) i++
            }
        }
        return i
    }

    private fun replace(a: Int, b: Int, value: String, n: Int) {
        val old = text.length
        val len = value.length
        // BaseInputConnection.replaceText 先把光标放到 newCursorPosition 指的地方，replace 再带着它走。
        // 位置落在一个字的中间时（和产品一样，电脑上的光标只能在字的边界上）：往回指的退到字的开头，往后指的进到字的末尾。
        val raw = if (n > 0) b + n - 1 else a + n
        val pre = when {
            raw < a -> Graphemes.snapLeft(all, raw.coerceIn(0, old))
            raw > b -> Graphemes.snapRight(all, raw.coerceIn(0, old))
            else -> raw
        }
        text.replace(a, b, value)
        val caret = if (len > 0) {
            when {
                // 插在光标处：newCursorPosition 是 1 时光标落在插入点上，插入之后被挪到新文字后面；
                // 小于 0 时它指到新文字前面的字里，插入不影响它（SpannableStringBuilder.replace、BaseInputConnection.replaceTextInternal）。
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
        place(caret.coerceIn(0, text.length))
    }

    /** 走一步脚本。位置都是整数：参考编辑框里没有填充，开头就是 0。 */
    fun apply(step: Step) {
        // 位置：不小于 0 从这段自己的文字的开头数，小于 0 从编辑框末尾往前数，end 是末尾。
        fun at(word: String?): Int {
            val v = if (word == null || word == "end") text.length else word.toInt()
            return if (v >= 0) v else maxOf(text.length + v, 0)
        }
        when (step.op) {
            "compose" -> setComposingText(step.text, step.cursor)
            "commit" -> commitText(step.text, step.cursor)
            "finish" -> finishComposingText()
            "region" -> setComposingRegion(at(step.words.getOrNull(0) ?: "0"), at(step.words.getOrNull(1) ?: "0"))
            "select" -> {
                val a = step.words.getOrNull(0) ?: "-1"
                setSelection(at(a), at(step.words.getOrNull(1) ?: a))
            }

            "delete" -> deleteSurroundingText(step.words.getOrNull(0)?.toInt() ?: 1, step.words.getOrNull(1)?.toInt() ?: 0)
            "deletecp" -> deleteSurroundingText(step.words.getOrNull(0)?.toInt() ?: 1, step.words.getOrNull(1)?.toInt() ?: 0, byCodePoint = true)
            "replace" -> replaceText(at(step.words.getOrNull(0) ?: "0"), at(step.words.getOrNull(1) ?: "0"), step.text, step.cursor)
            "key" -> key(checkNotNull(step.words.firstOrNull()))
            // 动作键不改文字；批量编辑只计数；询问、等待，以及 App 那边不是输入法做的事，参考编辑框不管。
            else -> Unit
        }
    }

    /** 回放一段脚本。 */
    fun play(sequence: Sequence) {
        for (line in sequence.steps) apply(Step.parse(line))
        if (sequence.after == "hide") finishComposingText()
    }
}
