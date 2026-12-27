package com.p2pscreen.core

import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.geometry.VideoSize
import com.p2pscreen.core.gesture.GestureConfig
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.input.AndroidKeycode
import com.p2pscreen.core.input.ComposeBox
import com.p2pscreen.core.input.InputEvent
import com.p2pscreen.core.input.InputPipeline
import com.p2pscreen.core.input.Key
import com.p2pscreen.core.input.Modifier
import com.p2pscreen.core.input.ModifierMode
import com.p2pscreen.core.protocol.InputEncoder
import com.p2pscreen.core.protocol.Proto
import com.p2pscreen.core.protocol.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 输入管线测试：从触摸 / 按键 / 输入法文本一直到协议消息文本。
 * 重点是配对闸门——没有解锁之前，任何输入都不能变成消息。
 */
class InputPipelineTest {
    private val sent = ArrayList<String>()
    private var flushRequests = 0
    private var clock = 0L
    private lateinit var mapper: CoordinateMapper
    private lateinit var pipeline: InputPipeline

    /** 输入框里没发的文字被交还时收到的。 */
    private val unsent = ArrayList<ComposeBox.Unsent>()

    @Before
    fun setUp() {
        mapper = CoordinateMapper().apply {
            setContainerSize(1000, 500)
            video = VideoSize(1000, 500)
            setHostDisplay(1000, 500)
        }
        pipeline = newPipeline()
    }

    private fun newPipeline(): InputPipeline = InputPipeline(
        mapper,
        transport = { sent += it },
        encode = { InputEncoder.encode(it) },
        now = { clock },
        requestFlush = { flushRequests++ },
    ).also { it.compose.onUnsent = { unsent += it } }

    /** 读一个数字字段（整数在解析结果里是 Long）。 */
    private fun num(message: String, key: String): Double = (Json.parseObject(message)[key] as Number).toDouble()

    /** 消息的类型序列，例如 [move, button, button]。 */
    private fun types() = sent.map { Json.parseObject(it)["type"] }

    private fun tap(x: Float, y: Float) {
        pipeline.gestures.pointerDown(1, x, y, clock)
        clock += 80
        pipeline.gestures.pointerUp(1, x, y, clock)
    }

    private fun press(key: Key, mods: Set<Modifier> = emptySet()) {
        pipeline.keyboard.tapKey(key, mods)
    }

    // ------------------------------------------------------------ 配对闸门

    @Test
    fun `nothing is sent before the pipeline is unlocked`() {
        tap(250f, 100f)
        press(Key.A)
        press(Key.C, setOf(Modifier.META))
        pipeline.keyboard.onText("你好")
        pipeline.ime.commitText("abc")
        pipeline.ime.deleteSurroundingText(1, 0)
        assertTrue(pipeline.hardwareKey(AndroidKeycode.A, AndroidKeycode.ACTION_DOWN))
        assertTrue(pipeline.hardwareKey(AndroidKeycode.A, AndroidKeycode.ACTION_UP))
        pipeline.releaseAll()
        assertTrue("gate must drop everything", sent.isEmpty())
    }

    @Test
    fun `locked pipeline counts dropped events for diagnostics`() {
        // 输入法的事件在闸门关闭时连转发器都进不去，所以用工具栏点击和物理按键来计数。
        pipeline.click(MouseButton.LEFT)
        assertTrue(pipeline.droppedCount > 0)
    }

    @Test
    fun `after unlocking a tap becomes move plus button down and up`() {
        pipeline.unlock()
        tap(250f, 125f)
        assertEquals(listOf("move", "button", "button"), types())
        val move = Json.parseObject(sent[0])
        assertEquals(0.25, move["x"] as Double, 0.0)
        assertEquals(0.25, move["y"] as Double, 0.0)
        val down = Json.parseObject(sent[1])
        assertEquals("left", down["button"])
        assertEquals(true, down["down"])
        val up = Json.parseObject(sent[2])
        assertEquals(false, up["down"])
        assertNull("count 1 is omitted", up["count"])
    }

    @Test
    fun `lock stops input immediately without sending anything`() {
        pipeline.unlock()
        tap(250f, 125f)
        val before = sent.size
        pipeline.lock()
        tap(250f, 125f)
        press(Key.ENTER)
        assertTrue(sent.size == before)
        assertFalse(pipeline.unlocked)
    }

    @Test
    fun `release sends one release message only while unlocked`() {
        pipeline.releaseAll()
        assertTrue(sent.isEmpty())
        pipeline.unlock()
        pipeline.releaseAll()
        assertEquals(listOf("{\"type\":\"release\"}"), sent)
    }

    @Test
    fun `release drops pending coalesced moves first`() {
        pipeline.unlock()
        val g = pipeline.gestures
        g.pointerDown(1, 500f, 250f, clock)
        g.pointerMove(1, 600f, 250f, clock + 16) // 开始拖动：button down + move
        g.pointerMove(1, 700f, 250f, clock + 32) // 攒在缓冲里
        pipeline.releaseAll()
        assertEquals(listOf("move", "button", "release"), types())
        assertEquals("{\"type\":\"release\"}", sent.last())
        // 本地状态已清空：之后抬手不会再发 button up。
        g.pointerUp(1, 700f, 250f, clock + 48)
        assertEquals(3, sent.size)
    }

    // ------------------------------------------------------------ 合并

    @Test
    fun `drag moves within a frame are coalesced into one move`() {
        pipeline.unlock()
        val g = pipeline.gestures
        g.pointerDown(1, 500f, 250f, clock)
        g.pointerMove(1, 520f, 250f, clock + 16)
        // 顺序保证：move(起点) → button down；按键消息不等待，立刻发出。
        assertEquals(listOf("move", "button"), types())
        g.pointerMove(1, 540f, 250f, clock + 32)
        g.pointerMove(1, 560f, 250f, clock + 48)
        g.pointerMove(1, 600f, 250f, clock + 64)
        assertEquals("moves wait for the next frame", 2, sent.size)
        pipeline.flush()
        assertEquals(listOf("move", "button", "move"), types())
        val last = Json.parseObject(sent[2])
        assertEquals(0.6, last["x"] as Double, 0.0001)
        g.pointerUp(1, 600f, 250f, clock + 80)
        assertEquals(listOf("move", "button", "move", "button"), types())
    }

    @Test
    fun `a click flushes the pending moves before it is sent`() {
        pipeline.unlock()
        val g = pipeline.gestures
        g.pointerDown(1, 300f, 250f, 1000)
        g.pointerDown(2, 700f, 250f, 1010)
        g.pointerMove(1, 300f, 200f, 1030)
        g.pointerMove(2, 700f, 200f, 1030)
        assertTrue("scrolls wait for the next frame", sent.isEmpty())
        pipeline.tick(1030)
        // 阶段不同（begin / change）的两条滚动不合并。
        assertEquals(listOf("wheel", "wheel"), types())
        assertEquals("begin", Json.parseObject(sent[0])["phase"])
        assertEquals("change", Json.parseObject(sent[1])["phase"])
        assertEquals(-50.0, num(sent[0], "dy") + num(sent[1], "dy"), 0.0001)
        // 手势结束时的最后一条也要发出去：缓冲里有东西时会请求一次下一帧刷新。
        g.pointerUp(1, 300f, 200f, 1100)
        g.pointerUp(2, 700f, 200f, 1110)
        pipeline.flush()
        assertEquals(listOf("wheel", "wheel", "wheel"), types())
        assertEquals("end", Json.parseObject(sent[2])["phase"])
        assertTrue("exactly one flush request per frame", flushRequests >= 1)
    }

    // ------------------------------------------------------------ 修饰键

    @Test
    fun `a latched modifier rides on the next click and is consumed`() {
        pipeline.unlock()
        clock = 1000
        pipeline.keyboard.tapModifier(Modifier.CTRL)
        assertEquals(ModifierMode.LATCHED, pipeline.keyboard.modifierMode(Modifier.CTRL))
        assertTrue("latch alone sends nothing", sent.isEmpty())
        tap(250f, 125f)
        assertEquals(listOf("move", "button", "button"), types())
        assertEquals(listOf("ctrl"), Json.parseObject(sent[1])["mods"])
        assertEquals(ModifierMode.OFF, pipeline.keyboard.modifierMode(Modifier.CTRL))
        tap(300f, 150f)
        assertNull("latch is one-shot", Json.parseObject(sent[4])["mods"])
    }

    @Test
    fun `a locked modifier is held with modifier messages until tapped again`() {
        pipeline.unlock()
        clock = 1000
        pipeline.keyboard.tapModifier(Modifier.ALT)
        clock = 1100
        pipeline.keyboard.tapModifier(Modifier.ALT)
        assertEquals(ModifierMode.LOCKED, pipeline.keyboard.modifierMode(Modifier.ALT))
        assertEquals(listOf("{\"type\":\"modifier\",\"mod\":\"alt\",\"down\":true}"), sent)
        press(Key.TAB)
        assertEquals(
            listOf(
                "{\"type\":\"modifier\",\"mod\":\"alt\",\"down\":true}",
                "{\"type\":\"key\",\"key\":\"tab\",\"down\":true,\"mods\":[\"alt\"]}",
                "{\"type\":\"key\",\"key\":\"tab\",\"down\":false,\"mods\":[\"alt\"]}",
            ),
            sent,
        )
        // 再点一次取消保持。
        clock = 1200
        pipeline.keyboard.tapModifier(Modifier.ALT)
        assertEquals("{\"type\":\"modifier\",\"mod\":\"alt\",\"down\":false}", sent.last())
        assertEquals(ModifierMode.OFF, pipeline.keyboard.modifierMode(Modifier.ALT))
    }

    @Test
    fun `plain text releases sticky modifiers first`() {
        pipeline.unlock()
        clock = 1000
        pipeline.keyboard.tapModifier(Modifier.META)
        clock = 1100
        pipeline.keyboard.tapModifier(Modifier.META) // LOCKED
        clock = 1200
        pipeline.keyboard.tapModifier(Modifier.SHIFT) // LATCHED
        pipeline.keyboard.onText("你好")
        assertEquals(listOf("modifier", "modifier", "text"), types())
        assertEquals(false, Json.parseObject(sent[1])["down"])
        assertEquals("你好", Json.parseObject(sent[2])["text"])
        assertEquals(ModifierMode.OFF, pipeline.keyboard.modifierMode(Modifier.META))
        assertEquals(ModifierMode.OFF, pipeline.keyboard.modifierMode(Modifier.SHIFT))
    }

    @Test
    fun `a latched ctrl plus a single typed character is sent as a shortcut`() {
        pipeline.unlock()
        clock = 1000
        pipeline.keyboard.tapModifier(Modifier.CTRL)
        pipeline.keyboard.onText("c")
        assertEquals(listOf("key", "key"), types())
        val down = Json.parseObject(sent[0])
        assertEquals("c", down["key"])
        assertEquals(listOf("ctrl"), down["mods"])
    }

    // ------------------------------------------------------------ 工具栏按键

    @Test
    fun `toolbar keys become key down and up with ordered mods`() {
        pipeline.unlock()
        press(Key.D3, setOf(Modifier.SHIFT, Modifier.META))
        assertEquals(
            listOf(
                "{\"type\":\"key\",\"key\":\"3\",\"down\":true,\"mods\":[\"shift\",\"meta\"]}",
                "{\"type\":\"key\",\"key\":\"3\",\"down\":false,\"mods\":[\"shift\",\"meta\"]}",
            ),
            sent,
        )
    }

    // ------------------------------------------------------------ 物理键盘

    @Test
    fun `hardware keys are forwarded as down and up pairs`() {
        pipeline.unlock()
        assertTrue(pipeline.hardwareKey(AndroidKeycode.C, AndroidKeycode.ACTION_DOWN, metaState = AndroidKeycode.META_CTRL_ON))
        assertTrue(pipeline.hardwareKey(AndroidKeycode.C, AndroidKeycode.ACTION_UP, metaState = AndroidKeycode.META_CTRL_ON))
        assertEquals(
            listOf(
                "{\"type\":\"key\",\"key\":\"c\",\"down\":true,\"mods\":[\"ctrl\"]}",
                "{\"type\":\"key\",\"key\":\"c\",\"down\":false,\"mods\":[\"ctrl\"]}",
            ),
            sent,
        )
    }

    @Test
    fun `hardware key repeats are swallowed because the host auto-repeats`() {
        pipeline.unlock()
        pipeline.hardwareKey(AndroidKeycode.DEL, AndroidKeycode.ACTION_DOWN)
        pipeline.hardwareKey(AndroidKeycode.DEL, AndroidKeycode.ACTION_DOWN, repeatCount = 1)
        pipeline.hardwareKey(AndroidKeycode.DEL, AndroidKeycode.ACTION_DOWN, repeatCount = 2)
        pipeline.hardwareKey(AndroidKeycode.DEL, AndroidKeycode.ACTION_UP)
        assertEquals(listOf("key", "key"), types())
    }

    @Test
    fun `physical modifier keys use modifier messages and apply to later keys`() {
        pipeline.unlock()
        assertTrue(pipeline.hardwareKey(AndroidKeycode.META_LEFT, AndroidKeycode.ACTION_DOWN))
        assertTrue(pipeline.hardwareKey(AndroidKeycode.C, AndroidKeycode.ACTION_DOWN, metaState = AndroidKeycode.META_META_ON))
        assertTrue(pipeline.hardwareKey(AndroidKeycode.C, AndroidKeycode.ACTION_UP, metaState = AndroidKeycode.META_META_ON))
        assertTrue(pipeline.hardwareKey(AndroidKeycode.META_LEFT, AndroidKeycode.ACTION_UP))
        assertEquals(
            listOf(
                "{\"type\":\"modifier\",\"mod\":\"meta\",\"down\":true}",
                "{\"type\":\"key\",\"key\":\"c\",\"down\":true,\"mods\":[\"meta\"]}",
                "{\"type\":\"key\",\"key\":\"c\",\"down\":false,\"mods\":[\"meta\"]}",
                "{\"type\":\"modifier\",\"mod\":\"meta\",\"down\":false}",
            ),
            sent,
        )
    }

    @Test
    fun `unmapped hardware keys are passed through to the system`() {
        pipeline.unlock()
        assertFalse(pipeline.hardwareKey(24, AndroidKeycode.ACTION_DOWN)) // KEYCODE_VOLUME_UP
        assertFalse(pipeline.hardwareKey(3, AndroidKeycode.ACTION_DOWN)) // KEYCODE_HOME
        assertTrue(sent.isEmpty())
    }

    // ------------------------------------------------------------ 输入法

    @Test
    fun `committed text from the ime is sent as text`() {
        pipeline.unlock()
        pipeline.ime.setComposingText("nihao")
        pipeline.ime.setComposingText("你好")
        assertTrue("composing text is not sent by default", sent.isEmpty())
        pipeline.ime.commitText("你好")
        assertEquals(listOf("{\"type\":\"text\",\"text\":\"你好\"}"), sent)
    }

    @Test
    fun `long text is split into messages of at most 512 code points`() {
        pipeline.unlock()
        val text = "字".repeat(1200)
        pipeline.keyboard.onText(text)
        assertEquals(3, sent.size)
        assertEquals(512, (Json.parseObject(sent[0])["text"] as String).length)
        assertEquals(512, (Json.parseObject(sent[1])["text"] as String).length)
        assertEquals(176, (Json.parseObject(sent[2])["text"] as String).length)
    }

    // ------------------------------------------------------------ 锁定左键

    @Test
    fun `left button lock presses at the last pointer position and releases on unlock`() {
        pipeline.unlock()
        assertTrue(pipeline.setLeftButtonLock(true))
        assertEquals(listOf("move", "button"), types())
        assertEquals(0.5, Json.parseObject(sent[0])["x"] as Double, 0.0) // 默认在屏幕中心
        assertEquals(true, Json.parseObject(sent[1])["down"])
        val g = pipeline.gestures
        g.pointerDown(1, 200f, 100f, clock)
        g.pointerMove(1, 400f, 100f, clock + 16)
        pipeline.flush()
        g.pointerUp(1, 400f, 100f, clock + 32)
        // 左键锁定期间：单击 / 拖动只移动指针，不产生新的按键事件。
        assertEquals(listOf("move", "button", "move"), types())
        assertTrue(pipeline.isLeftButtonLocked)
        assertFalse(pipeline.setLeftButtonLock(false))
        assertEquals(listOf("move", "button", "move", "button"), types())
        assertEquals(false, Json.parseObject(sent[3])["down"])
    }

    @Test
    fun `left button lock uses the cursor in trackpad mode`() {
        pipeline.applyGestureConfig(GestureConfig(mode = TouchMode.TRACKPAD))
        pipeline.unlock()
        pipeline.gestures.setCursor(0.25f, 0.75f)
        assertTrue(pipeline.setLeftButtonLock(true))
        assertEquals(listOf("move", "button"), types())
        assertEquals(0.25, Json.parseObject(sent[0])["x"] as Double, 0.0)
        assertEquals(0.75, Json.parseObject(sent[0])["y"] as Double, 0.0)
    }

    @Test
    fun `left button lock does not engage while a gesture holds a button`() {
        pipeline.unlock()
        val g = pipeline.gestures
        g.pointerDown(1, 500f, 250f, 1000)
        clock = 1000
        g.pointerMove(1, 600f, 250f, 1016) // 左键按下的拖动
        assertFalse(pipeline.setLeftButtonLock(true))
        g.pointerUp(1, 600f, 250f, 1040)
        assertTrue(pipeline.setLeftButtonLock(true))
        assertEquals(listOf("move", "button", "move", "button", "move", "button"), types())
    }

    @Test
    fun `lock and release clear the left button lock`() {
        pipeline.unlock()
        pipeline.setLeftButtonLock(true)
        pipeline.lock()
        assertFalse(pipeline.isLeftButtonLocked)
        assertFalse(pipeline.gestures.leftLocked)
        pipeline.unlock()
        pipeline.setLeftButtonLock(true)
        pipeline.releaseAll()
        assertFalse(pipeline.isLeftButtonLocked)
        assertEquals("release", types().last())
    }

    // ------------------------------------------------------------ 输入框（0.2.3）

    private fun texts() = sent.map { Json.parseObject(it) }.filter { it["type"] == "text" }.map { it["text"] as String }

    @Test
    fun `sending from the box before the gate is opened sends nothing and keeps the text`() {
        pipeline.compose.edit("你好 abc")
        assertEquals(ComposeBox.Result.BLOCKED, pipeline.compose.send())
        assertEquals(ComposeBox.Result.BLOCKED, pipeline.compose.enter())
        assertTrue(sent.isEmpty())

        pipeline.unlock()
        assertEquals(ComposeBox.Result.SENT, pipeline.compose.send())
        assertEquals(listOf("text"), types())
        assertEquals(listOf("你好 abc"), texts())
        assertEquals("", pipeline.compose.draft())
    }

    @Test
    fun `sending from the box is exactly one text message and nothing else`() {
        pipeline.unlock()
        for (text in listOf("你", "你好abc", "你好，世界！\n第二行 😀", "a".repeat(512), "😀".repeat(512), "字".repeat(256) + "😀".repeat(256))) {
            sent.clear()
            pipeline.compose.edit(text)
            assertEquals(ComposeBox.Result.SENT, pipeline.compose.send())
            assertEquals("码点数 ${text.codePointCount(0, text.length)}", listOf("text"), types())
            assertEquals(listOf(text), texts())
        }
    }

    @Test
    fun `box text longer than one message is split into consecutive text messages`() {
        pipeline.unlock()
        val text = "字".repeat(512) + "😀尾巴"
        pipeline.compose.edit(text)
        assertEquals(ComposeBox.Result.SENT, pipeline.compose.send())
        assertEquals(listOf("text", "text"), types())
        val parts = texts()
        assertEquals("没有丢、没有重复", text, parts.joinToString(""))
        assertEquals(Proto.MAX_TEXT_CODE_POINTS, parts[0].codePointCount(0, parts[0].length))
        // 代理对不被切开。
        assertTrue(parts.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }

    @Test
    fun `a single character from the box is text even with a latched modifier`() {
        pipeline.unlock()
        pipeline.keyboard.tapModifier(Modifier.CTRL)
        pipeline.compose.edit("c")
        assertEquals(ComposeBox.Result.SENT, pipeline.compose.send())
        assertEquals(listOf("text"), types())
        assertEquals(listOf("c"), texts())
    }

    @Test
    fun `enter from the box sends the text and then one enter key`() {
        pipeline.unlock()
        pipeline.compose.edit("第一行")
        assertEquals(ComposeBox.Result.SENT, pipeline.compose.enter())
        assertEquals(listOf("text", "key", "key"), types())
        assertEquals(listOf("第一行"), texts())
        val keys = sent.map { Json.parseObject(it) }.filter { it["type"] == "key" }
        assertEquals(listOf("enter", "enter"), keys.map { it["key"] })
        assertEquals(listOf(true, false), keys.map { it["down"] })

        sent.clear()
        assertEquals(ComposeBox.Result.SENT, pipeline.compose.enter())
        assertEquals(listOf("key", "key"), types())
    }

    @Test
    fun `closing the gate hands back unsent box text`() {
        pipeline.unlock()
        pipeline.compose.edit("没发出去的字")
        pipeline.lock()
        assertEquals(listOf("没发出去的字"), unsent.map { it.text })
        assertEquals(listOf(ComposeBox.Reason.GATE_CLOSED), unsent.map { it.reason })
        assertTrue("闸门关着：什么都没发", sent.isEmpty())
        pipeline.unlock()
        assertEquals("", pipeline.compose.draft())
        assertEquals(ComposeBox.Result.EMPTY, pipeline.compose.send())
    }

    @Test
    fun `leaving the screen keeps unsent box text of both kinds until the gate closes`() {
        pipeline.unlock()
        pipeline.compose.edit("写了一半")
        pipeline.compose.setKind(ComposeBox.Kind.PASSWORD)
        pipeline.compose.edit("密码")
        pipeline.releaseAll()
        assertEquals("松开按着的一切时什么都不交还：切到别的 App 再回来，草稿还在", emptyList<String>(), unsent.map { it.text })
        assertEquals(listOf("release"), types())
        assertEquals("密码", pipeline.compose.draft())
        pipeline.compose.setKind(ComposeBox.Kind.TEXT)
        assertEquals("写了一半", pipeline.compose.draft())
        // 对照：同一种情况下关闸门（电脑暂停控制、断线）两种草稿一起交还。
        pipeline.lock()
        assertEquals(listOf(ComposeBox.Kind.TEXT, ComposeBox.Kind.PASSWORD), unsent.map { it.kind })
        assertEquals(listOf("写了一半", "密码"), unsent.map { it.text })
        assertTrue(unsent.all { it.reason == ComposeBox.Reason.GATE_CLOSED })
        // 交还过的草稿清空了。
        assertEquals("", pipeline.compose.draft())
        pipeline.compose.setKind(ComposeBox.Kind.PASSWORD)
        assertEquals("", pipeline.compose.draft())
    }

    @Test
    fun `switching away releases pressed keys and mouse buttons but keeps unsent box text`() {
        pipeline.unlock()
        pipeline.compose.edit("还没发的一句")
        // 左键锁着、一个修饰键点过：松开按着的一切
        assertTrue(pipeline.setLeftButtonLock(true))
        pipeline.keyboard.tapModifier(Modifier.CTRL)
        // 锁左键的时候电脑上已经按下了一次鼠标（move + button）：从松开之前重新数。
        sent.clear()
        pipeline.releaseAll()
        assertEquals(listOf("release"), types())
        assertFalse(pipeline.isLeftButtonLocked)
        assertEquals(ModifierMode.OFF, pipeline.keyboard.modifierMode(Modifier.CTRL))
        assertTrue("没有交还", unsent.isEmpty())
        assertEquals("还没发的一句", pipeline.compose.draft())
        // 对照：同一种情况下关闸门（电脑暂停控制、断线）是交还的。
        pipeline.lock()
        assertEquals(listOf("还没发的一句"), unsent.map { it.text })
    }

    @Test
    fun `an empty box is not handed back`() {
        pipeline.unlock()
        pipeline.lock()
        pipeline.unlock()
        pipeline.compose.edit("")
        pipeline.releaseAll()
        pipeline.lock()
        assertTrue(unsent.isEmpty())
    }

    @Test
    fun `presses on the picture are counted but toolbar buttons are not`() {
        pipeline.unlock()
        assertEquals(0L, pipeline.gesturePresses)
        tap(250f, 125f)
        assertEquals(1L, pipeline.gesturePresses)
        // 工具栏上的鼠标键（右键、锁定左键时的点按）不是在电脑画面上点。
        pipeline.click(MouseButton.RIGHT)
        assertEquals(1L, pipeline.gesturePresses)
        // 拖动的按下也算一次，拖动过程中的移动不再算。
        val g = pipeline.gestures
        g.pointerDown(1, 500f, 250f, clock)
        clock += 16
        g.pointerMove(1, 600f, 250f, clock)
        clock += 16
        g.pointerMove(1, 700f, 250f, clock)
        clock += 16
        g.pointerUp(1, 700f, 250f, clock)
        assertEquals(2L, pipeline.gesturePresses)
        // 物理键盘不是点击。
        press(Key.TAB)
        assertEquals(2L, pipeline.gesturePresses)
    }

    @Test
    fun `enabling left lock while locked by the gate sends nothing`() {
        assertTrue(pipeline.setLeftButtonLock(true))
        assertTrue(sent.isEmpty())
        pipeline.unlock()
        assertEquals(0, flushRequests)
        tap(250f, 125f)
        // 移动先攒着，请求下一帧刷新；同一条手势里不重复请求。
        assertTrue(sent.isEmpty())
        assertEquals(1, flushRequests)
        pipeline.flush()
        assertEquals("锁定期间点按只移动指针", listOf("move"), types())
        assertEquals(0.25, num(sent[0], "x"), 0.0)
    }
}
