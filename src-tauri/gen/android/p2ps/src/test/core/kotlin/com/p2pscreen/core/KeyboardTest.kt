package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModifierLatchesTest {
    private val l = ModifierLatches()

    @Test
    fun `one tap latches for the next event`() {
        assertNull(l.tap(Modifier.CTRL, 0))
        assertEquals(ModifierMode.LATCHED, l.mode(Modifier.CTRL))
        assertEquals(setOf(Modifier.CTRL), l.active)
        assertFalse(l.isEmpty)
    }

    @Test
    fun `two quick taps lock the modifier`() {
        l.tap(Modifier.CTRL, 1000)
        assertEquals(true, l.tap(Modifier.CTRL, 1000 + ModifierLatches.DEFAULT_LOCK_DOUBLE_TAP_MS))
        assertEquals(ModifierMode.LOCKED, l.mode(Modifier.CTRL))
        assertEquals(setOf(Modifier.CTRL), l.lockedModifiers)
        assertTrue(l.latchedModifiers.isEmpty())
    }

    @Test
    fun `a slow second tap just turns the modifier off`() {
        l.tap(Modifier.CTRL, 1000)
        assertNull(l.tap(Modifier.CTRL, 1000 + ModifierLatches.DEFAULT_LOCK_DOUBLE_TAP_MS + 1))
        assertEquals(ModifierMode.OFF, l.mode(Modifier.CTRL))
        assertTrue(l.isEmpty)
    }

    @Test
    fun `tapping a locked modifier unlocks it`() {
        l.tap(Modifier.SHIFT, 0)
        assertEquals(true, l.tap(Modifier.SHIFT, 100))
        assertEquals(false, l.tap(Modifier.SHIFT, 10_000))
        assertEquals(ModifierMode.OFF, l.mode(Modifier.SHIFT))
    }

    @Test
    fun `modifiers are independent`() {
        l.tap(Modifier.CTRL, 0)
        l.tap(Modifier.ALT, 10)
        l.tap(Modifier.ALT, 20)
        assertEquals(ModifierMode.LATCHED, l.mode(Modifier.CTRL))
        assertEquals(ModifierMode.LOCKED, l.mode(Modifier.ALT))
        assertEquals(ModifierMode.OFF, l.mode(Modifier.SHIFT))
        assertEquals(setOf(Modifier.CTRL, Modifier.ALT), l.active)
    }

    @Test
    fun `consuming latches keeps locked modifiers`() {
        l.tap(Modifier.CTRL, 0)
        l.tap(Modifier.ALT, 0)
        l.tap(Modifier.ALT, 100)
        l.consumeLatches()
        assertEquals(ModifierMode.OFF, l.mode(Modifier.CTRL))
        assertEquals(ModifierMode.LOCKED, l.mode(Modifier.ALT))
    }

    @Test
    fun `a re-latched modifier does not lock from an old timestamp`() {
        l.tap(Modifier.CTRL, 0)
        l.consumeLatches() // 作用在一个按键上了
        assertNull(l.tap(Modifier.CTRL, 100))
        assertEquals(ModifierMode.LATCHED, l.mode(Modifier.CTRL))
    }

    @Test
    fun `clear removes everything`() {
        l.tap(Modifier.CTRL, 0)
        l.tap(Modifier.ALT, 0)
        l.tap(Modifier.ALT, 10)
        l.clear()
        assertTrue(l.isEmpty)
        assertTrue(l.active.isEmpty())
    }
}

class KeyboardControllerTest {
    private val events = ArrayList<InputEvent>()
    private var now = 0L
    private val k = KeyboardController({ events += it }, { now })

    @Test
    fun `tapping a modifier emits only when it starts or stops being held`() {
        k.tapModifier(Modifier.CTRL)
        assertTrue("a latch alone sends nothing", events.isEmpty())
        now = 100
        k.tapModifier(Modifier.CTRL)
        assertEquals(listOf(InputEvent.ModifierDown(Modifier.CTRL)), events)
        now = 200
        k.tapModifier(Modifier.CTRL)
        assertEquals(listOf(InputEvent.ModifierDown(Modifier.CTRL), InputEvent.ModifierUp(Modifier.CTRL)), events)
    }

    @Test
    fun `a tapped key carries latched modifiers and consumes them`() {
        k.tapModifier(Modifier.META)
        k.tapKey(Key.C)
        k.tapKey(Key.V)
        assertEquals(
            listOf(
                InputEvent.KeyPress(Key.C, setOf(Modifier.META)),
                InputEvent.KeyPress(Key.V, emptySet()),
            ),
            events,
        )
    }

    @Test
    fun `locked and latched modifiers and explicit mods are merged`() {
        now = 0
        k.tapModifier(Modifier.META)
        now = 50
        k.tapModifier(Modifier.META) // LOCKED
        now = 100
        k.tapModifier(Modifier.ALT) // LATCHED
        k.tapKey(Key.D3, setOf(Modifier.SHIFT))
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.META),
                InputEvent.KeyPress(Key.D3, setOf(Modifier.SHIFT, Modifier.ALT, Modifier.META)),
            ),
            events,
        )
        assertEquals(ModifierMode.LOCKED, k.modifierMode(Modifier.META))
        assertEquals(ModifierMode.OFF, k.modifierMode(Modifier.ALT))
    }

    @Test
    fun `physical keys are forwarded once and only with a matching up`() {
        k.hardwareKeyUp(Key.A, emptySet()) // 没有按下的松开：丢弃
        k.hardwareKeyDown(Key.A, setOf(Modifier.SHIFT))
        k.hardwareKeyDown(Key.A, setOf(Modifier.SHIFT)) // 系统的重复事件
        k.hardwareKeyUp(Key.A, emptySet())
        k.hardwareKeyUp(Key.A, emptySet())
        assertEquals(
            listOf(
                InputEvent.KeyDown(Key.A, setOf(Modifier.SHIFT)),
                InputEvent.KeyUp(Key.A, emptySet()),
            ),
            events,
        )
        assertTrue(k.isIdle)
    }

    @Test
    fun `physical modifiers are sent as modifier messages and added to key ups`() {
        k.hardwareModifierDown(Modifier.CTRL)
        k.hardwareModifierDown(Modifier.CTRL) // 重复
        k.hardwareKeyDown(Key.X, setOf(Modifier.CTRL))
        k.hardwareModifierUp(Modifier.CTRL) // 用户先松开了 Ctrl
        k.hardwareKeyUp(Key.X, emptySet())
        k.hardwareModifierUp(Modifier.CTRL) // 重复
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.CTRL),
                InputEvent.KeyDown(Key.X, setOf(Modifier.CTRL)),
                InputEvent.ModifierUp(Modifier.CTRL),
                InputEvent.KeyUp(Key.X, emptySet()),
            ),
            events,
        )
    }

    @Test
    fun `latched modifiers also apply to physical keys`() {
        k.tapModifier(Modifier.ALT)
        k.hardwareKeyDown(Key.TAB, emptySet())
        k.hardwareKeyUp(Key.TAB, emptySet())
        assertEquals(
            listOf(
                InputEvent.KeyDown(Key.TAB, setOf(Modifier.ALT)),
                InputEvent.KeyUp(Key.TAB, emptySet()),
            ),
            events,
        )
        assertEquals(ModifierMode.OFF, k.modifierMode(Modifier.ALT))
    }

    @Test
    fun `plain text is sent as text`() {
        k.onText("你好，world")
        assertEquals(listOf(InputEvent.Text("你好，world")), events)
        k.onText("")
        assertEquals(1, events.size)
    }

    @Test
    fun `latched ctrl plus one character becomes a shortcut`() {
        k.tapModifier(Modifier.CTRL)
        k.onText("c")
        assertEquals(listOf(InputEvent.KeyPress(Key.C, setOf(Modifier.CTRL))), events)
        assertEquals(ModifierMode.OFF, k.modifierMode(Modifier.CTRL))
    }

    @Test
    fun `an uppercase character adds shift to the shortcut`() {
        k.tapModifier(Modifier.META)
        k.onText("S")
        assertEquals(listOf(InputEvent.KeyPress(Key.S, setOf(Modifier.SHIFT, Modifier.META))), events)
    }

    @Test
    fun `a shortcut followed by whitespace sends the rest as text`() {
        k.tapModifier(Modifier.CTRL)
        k.onText("s ")
        assertEquals(
            listOf(InputEvent.KeyPress(Key.S, setOf(Modifier.CTRL)), InputEvent.Text(" ")),
            events,
        )
    }

    @Test
    fun `multi-character text is never turned into a shortcut`() {
        k.tapModifier(Modifier.CTRL)
        k.onText("ctrl")
        k.onText("你好")
        assertEquals(listOf(InputEvent.Text("ctrl"), InputEvent.Text("你好")), events)
    }

    @Test
    fun `a latched shift does not turn text into a key`() {
        k.tapModifier(Modifier.SHIFT)
        k.onText("A")
        assertEquals(listOf(InputEvent.Text("A")), events)
    }

    @Test
    fun `text releases locked modifiers first`() {
        k.tapModifier(Modifier.META)
        now = 100
        k.tapModifier(Modifier.META) // LOCKED
        k.tapModifier(Modifier.SHIFT) // LATCHED
        k.onText("abc")
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.META),
                InputEvent.ModifierUp(Modifier.META),
                InputEvent.Text("abc"),
            ),
            events,
        )
        assertTrue(k.latches.isEmpty)
        assertTrue(k.isIdle)
    }

    // ---------------------------------------------------------------- 输入框的「发送」（typeText）

    @Test
    fun `box text is sent as written even with a latched modifier`() {
        // 输入框里写着什么，电脑上就打出来什么：单个字符不当成快捷键（点一下 Ctrl 再发 "c" 是打出一个 c，不是 Ctrl+C）。
        k.tapModifier(Modifier.CTRL)
        k.typeText("c")
        k.typeText("S ")
        k.tapModifier(Modifier.META)
        k.typeText("ctrl")
        assertEquals(listOf(InputEvent.Text("c"), InputEvent.Text("S "), InputEvent.Text("ctrl")), events)
        assertTrue("粘滞的修饰键用掉了，不会留给下一个按键", k.latches.isEmpty)
    }

    @Test
    fun `box text releases locked modifiers first like other text`() {
        k.tapModifier(Modifier.META)
        now = 100
        k.tapModifier(Modifier.META) // LOCKED
        k.typeText("你好 abc")
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.META),
                InputEvent.ModifierUp(Modifier.META),
                InputEvent.Text("你好 abc"),
            ),
            events,
        )
    }

    @Test
    fun `empty box text sends nothing`() {
        k.typeText("")
        assertTrue(events.isEmpty())
    }

    @Test
    fun `box text is never turned into key presses`() {
        k.typeText("\n")
        k.typeText("\t")
        k.typeText("😀")
        assertEquals(listOf(InputEvent.Text("\n"), InputEvent.Text("\t"), InputEvent.Text("😀")), events)
    }

    @Test
    fun `box text typed while a physical modifier is held stays text`() {
        k.hardwareModifierDown(Modifier.CTRL)
        k.typeText("z")
        assertEquals(listOf(InputEvent.ModifierDown(Modifier.CTRL), InputEvent.Text("z")), events)
        assertEquals(setOf(Modifier.CTRL), k.activeModifiers)
    }

    @Test
    fun `text typed while a physical modifier is held stays text and keeps the modifier`() {
        // 物理键盘上的 Ctrl+Z 走的是按键事件，不会到这里；这里只会是软键盘打出的字符，按原文发送。
        k.hardwareModifierDown(Modifier.CTRL)
        k.onText("z")
        assertEquals(listOf(InputEvent.ModifierDown(Modifier.CTRL), InputEvent.Text("z")), events)
        assertEquals(setOf(Modifier.CTRL), k.activeModifiers)
    }

    @Test
    fun `releaseAll emits release and forgets everything`() {
        k.tapModifier(Modifier.META)
        k.hardwareModifierDown(Modifier.CTRL)
        k.hardwareKeyDown(Key.A, emptySet())
        k.releaseAll()
        k.releaseAll() // 宁可多发
        k.hardwareKeyUp(Key.A, emptySet())
        k.tapKey(Key.B) // 粘滞修饰键已经清空
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.CTRL),
                InputEvent.KeyDown(Key.A, setOf(Modifier.META, Modifier.CTRL)), // 粘滞的 META 和按着的 CTRL 都带上了
                InputEvent.ReleaseAll,
                InputEvent.ReleaseAll,
                InputEvent.KeyPress(Key.B, emptySet()),
            ),
            events,
        )
        assertTrue(k.isIdle)
    }

    @Test
    fun `reset drops state without emitting`() {
        k.tapModifier(Modifier.META)
        k.hardwareModifierDown(Modifier.CTRL)
        k.hardwareKeyDown(Key.A, emptySet())
        k.reset()
        // reset 之前的按键是正常发出的；之后不应再有残留。
        assertEquals(
            listOf(
                InputEvent.ModifierDown(Modifier.CTRL),
                InputEvent.KeyDown(Key.A, setOf(Modifier.CTRL, Modifier.META)),
            ),
            events,
        )
        events.clear()
        assertTrue(k.isIdle)
        k.hardwareKeyUp(Key.A, emptySet())
        k.tapKey(Key.B)
        assertEquals(listOf(InputEvent.KeyPress(Key.B, emptySet())), events)
    }
}
