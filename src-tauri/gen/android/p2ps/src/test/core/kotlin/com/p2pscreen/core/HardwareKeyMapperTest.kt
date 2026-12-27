package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 物理按键（`android.view.KeyEvent` 的字段）→ 协议按键 的映射。 */
class HardwareKeyMapperTest {
    private val DOWN = AndroidKeycode.ACTION_DOWN
    private val UP = AndroidKeycode.ACTION_UP

    private fun key(keyCode: Int, metaState: Int = 0): HardwareAction.KeyChange =
        HardwareKeyMapper.map(keyCode, DOWN, metaState = metaState) as HardwareAction.KeyChange

    @Test
    fun `letters and digits map to their key names`() {
        var code = AndroidKeycode.A
        for (name in 'a'..'z') {
            val change = key(code++)
            assertEquals(name.toString(), change.key.wireName)
            assertTrue(change.down)
        }
        assertEquals(AndroidKeycode.Z + 1, code)
        for (d in 0..9) {
            assertEquals(d.toString(), key(AndroidKeycode.DIGIT_0 + d).key.wireName)
        }
    }

    @Test
    fun `function editing and navigation keys are mapped`() {
        val expected = mapOf(
            AndroidKeycode.F1 to "f1", AndroidKeycode.F5 to "f5", AndroidKeycode.F12 to "f12",
            AndroidKeycode.SPACE to "space", AndroidKeycode.ENTER to "enter", AndroidKeycode.NUMPAD_ENTER to "enter",
            AndroidKeycode.DPAD_CENTER to "enter",
            AndroidKeycode.TAB to "tab", AndroidKeycode.DEL to "backspace", AndroidKeycode.FORWARD_DEL to "delete",
            AndroidKeycode.ESCAPE to "escape", AndroidKeycode.CAPS_LOCK to "capslock", AndroidKeycode.INSERT to "insert",
            AndroidKeycode.DPAD_LEFT to "left", AndroidKeycode.DPAD_UP to "up",
            AndroidKeycode.DPAD_RIGHT to "right", AndroidKeycode.DPAD_DOWN to "down",
            AndroidKeycode.MOVE_HOME to "home", AndroidKeycode.MOVE_END to "end",
            AndroidKeycode.PAGE_UP to "pageup", AndroidKeycode.PAGE_DOWN to "pagedown",
        )
        for ((keyCode, name) in expected) {
            assertEquals("keycode $keyCode", name, key(keyCode).key.wireName)
        }
    }

    @Test
    fun `symbol keys are named after their position on a US layout`() {
        val expected = mapOf(
            AndroidKeycode.GRAVE to "backquote", AndroidKeycode.MINUS to "minus", AndroidKeycode.EQUALS to "equal",
            AndroidKeycode.LEFT_BRACKET to "bracketleft", AndroidKeycode.RIGHT_BRACKET to "bracketright",
            AndroidKeycode.BACKSLASH to "backslash", AndroidKeycode.SEMICOLON to "semicolon",
            AndroidKeycode.APOSTROPHE to "quote", AndroidKeycode.COMMA to "comma",
            AndroidKeycode.PERIOD to "period", AndroidKeycode.SLASH to "slash",
        )
        for ((keyCode, name) in expected) {
            assertEquals("keycode $keyCode", name, key(keyCode).key.wireName)
        }
    }

    @Test
    fun `numpad keys map to the same characters`() {
        assertEquals(Key.D5, key(AndroidKeycode.NUMPAD_0 + 5).key)
        assertEquals(Key.D9, key(AndroidKeycode.NUMPAD_9).key)
        assertEquals(Key.D0, key(AndroidKeycode.NUMPAD_0).key)
        assertEquals(Key.SLASH, key(AndroidKeycode.NUMPAD_DIVIDE).key)
        assertEquals(Key.PERIOD, key(AndroidKeycode.NUMPAD_DOT).key)
        // 小键盘的 * 和 + 在美式主键盘上是 Shift+8 和 Shift+=。
        assertEquals(HardwareAction.KeyChange(Key.D8, true, setOf(Modifier.SHIFT)), key(AndroidKeycode.NUMPAD_MULTIPLY))
        assertEquals(HardwareAction.KeyChange(Key.EQUAL, true, setOf(Modifier.SHIFT)), key(AndroidKeycode.NUMPAD_ADD))
        assertEquals(HardwareAction.KeyChange(Key.MINUS, true, emptySet()), key(AndroidKeycode.NUMPAD_SUBTRACT))
        assertEquals(HardwareAction.KeyChange(Key.EQUAL, true, setOf(Modifier.SHIFT)), key(AndroidKeycode.PLUS))
    }

    @Test
    fun `up events are mapped with down false`() {
        val change = HardwareKeyMapper.map(AndroidKeycode.ENTER, UP) as HardwareAction.KeyChange
        assertEquals(Key.ENTER, change.key)
        assertEquals(false, change.down)
    }

    @Test
    fun `modifier keys become modifier changes for both sides`() {
        val expected = mapOf(
            AndroidKeycode.SHIFT_LEFT to Modifier.SHIFT, AndroidKeycode.SHIFT_RIGHT to Modifier.SHIFT,
            AndroidKeycode.CTRL_LEFT to Modifier.CTRL, AndroidKeycode.CTRL_RIGHT to Modifier.CTRL,
            AndroidKeycode.ALT_LEFT to Modifier.ALT, AndroidKeycode.ALT_RIGHT to Modifier.ALT,
            AndroidKeycode.META_LEFT to Modifier.META, AndroidKeycode.META_RIGHT to Modifier.META,
        )
        for ((keyCode, mod) in expected) {
            assertEquals("keycode $keyCode", HardwareAction.ModifierChange(mod, true), HardwareKeyMapper.map(keyCode, DOWN))
            assertEquals("keycode $keyCode", HardwareAction.ModifierChange(mod, false), HardwareKeyMapper.map(keyCode, UP))
        }
    }

    @Test
    fun `alt keys are modifiers and slash is its own key`() {
        // KEYCODE_ALT_LEFT=57、KEYCODE_ALT_RIGHT=58、KEYCODE_SLASH=76 是三个不同的键码，
        // 不需要扫描码就能区分（数值由 app 模块的 AndroidKeycodeConsistencyTest 核对）。
        assertEquals(HardwareAction.ModifierChange(Modifier.ALT, true), HardwareKeyMapper.map(AndroidKeycode.ALT_LEFT, DOWN))
        assertEquals(HardwareAction.ModifierChange(Modifier.ALT, true), HardwareKeyMapper.map(AndroidKeycode.ALT_RIGHT, DOWN))
        assertEquals(HardwareAction.ModifierChange(Modifier.ALT, false), HardwareKeyMapper.map(AndroidKeycode.ALT_LEFT, UP))
        assertEquals(HardwareAction.KeyChange(Key.SLASH, true, emptySet()), HardwareKeyMapper.map(AndroidKeycode.SLASH, DOWN))
        assertEquals(HardwareAction.KeyChange(Key.SLASH, false, emptySet()), HardwareKeyMapper.map(AndroidKeycode.SLASH, UP))
        assertEquals(Key.SLASH, key(AndroidKeycode.SLASH, AndroidKeycode.META_SHIFT_ON).key)
        assertEquals(setOf(Modifier.SHIFT), key(AndroidKeycode.SLASH, AndroidKeycode.META_SHIFT_ON).mods)
    }

    @Test
    fun `meta state is translated into mods in protocol order`() {
        val meta = AndroidKeycode.META_SHIFT_ON or AndroidKeycode.META_ALT_ON or
            AndroidKeycode.META_CTRL_ON or AndroidKeycode.META_META_ON
        assertEquals(
            listOf("shift", "ctrl", "alt", "meta"),
            Proto_orderForTest(key(AndroidKeycode.C, meta).mods),
        )
        assertEquals(setOf(Modifier.CTRL), key(AndroidKeycode.C, AndroidKeycode.META_CTRL_ON).mods)
        assertEquals(emptySet<Modifier>(), key(AndroidKeycode.C).mods)
    }

    private fun Proto_orderForTest(mods: Set<Modifier>): List<String> =
        Modifier.entries.filter { it in mods }.map { it.name.lowercase() }

    @Test
    fun `caps lock flips shift for letters only`() {
        val caps = 0x100000 // META_CAPS_LOCK_ON（AOSP 隐藏常量）
        assertEquals(setOf(Modifier.SHIFT), key(AndroidKeycode.A, caps).mods)
        assertEquals(emptySet<Modifier>(), key(AndroidKeycode.A, caps or AndroidKeycode.META_SHIFT_ON).mods)
        assertEquals(setOf(Modifier.SHIFT), key(AndroidKeycode.A, AndroidKeycode.META_SHIFT_ON).mods)
        assertEquals(emptySet<Modifier>(), key(AndroidKeycode.DIGIT_1, caps).mods)
    }

    @Test
    fun `characters delivered without a key code are typed as text`() {
        assertEquals(HardwareAction.TypeText("é"), HardwareKeyMapper.map(AndroidKeycode.UNKNOWN, DOWN, characters = "é"))
        assertEquals(HardwareAction.TypeText("中"), HardwareKeyMapper.map(AndroidKeycode.UNKNOWN, DOWN, characters = "中"))
        assertEquals(HardwareAction.PassThrough, HardwareKeyMapper.map(AndroidKeycode.UNKNOWN, UP, characters = "é"))
        assertEquals(HardwareAction.PassThrough, HardwareKeyMapper.map(AndroidKeycode.UNKNOWN, DOWN))
        assertEquals(
            HardwareAction.TypeText("ab"),
            HardwareKeyMapper.map(AndroidKeycode.A, AndroidKeycode.ACTION_MULTIPLE, characters = "ab"),
        )
        assertEquals(HardwareAction.PassThrough, HardwareKeyMapper.map(AndroidKeycode.A, AndroidKeycode.ACTION_MULTIPLE))
    }

    @Test
    fun `keys outside the protocol table are passed through`() {
        val unmapped = listOf(24, 25, 3, 4, 82, 85, 85 + 1, 164, 220, 277) // 音量、Home、返回、菜单、媒体键、相机、通知
        for (keyCode in unmapped) {
            assertEquals("keycode $keyCode", HardwareAction.PassThrough, HardwareKeyMapper.map(keyCode, DOWN))
        }
        assertEquals(HardwareAction.PassThrough, HardwareKeyMapper.map(AndroidKeycode.A, 3)) // 未知 action
        assertNull(HardwareKeyMapper.keyFor(24))
    }

    @Test
    fun `every key name is one of the protocol table`() {
        // PROTOCOL.md 第 11 节的全部取值。
        val names = (listOf(
            "space", "enter", "tab", "backspace", "delete", "escape", "capslock", "insert",
            "left", "up", "right", "down", "home", "end", "pageup", "pagedown",
            "backquote", "minus", "equal", "bracketleft", "bracketright", "backslash",
            "semicolon", "quote", "comma", "period", "slash",
        ) + ('a'..'z').map { it.toString() } + (0..9).map { it.toString() } + (1..12).map { "f$it" }).toSet()
        assertEquals(names, Key.entries.map { it.wireName }.toSet())
        assertEquals(names.size, Key.entries.size)
        assertTrue(Key.entries.all { it.wireName == it.wireName.lowercase() })
        for (key in Key.entries) assertEquals(key, Key.fromWireName(key.wireName))
        assertNull(Key.fromWireName("return"))
        assertNull(Key.fromWireName("A"))
    }

    @Test
    fun `characters are looked up as key strokes on a US layout`() {
        assertEquals(KeyStroke(Key.A, false), Key.strokeFor('a'))
        assertEquals(KeyStroke(Key.A, true), Key.strokeFor('A'))
        assertEquals(KeyStroke(Key.SLASH, true), Key.strokeFor('?'))
        assertEquals(KeyStroke(Key.BACKQUOTE, true), Key.strokeFor('~'))
        assertEquals(KeyStroke(Key.D8, true), Key.strokeFor('*'))
        assertEquals(KeyStroke(Key.D1, false), Key.strokeFor('1'))
        assertEquals(KeyStroke(Key.ENTER, false), Key.strokeFor('\n'))
        assertEquals(KeyStroke(Key.ENTER, false), Key.strokeFor('\r'))
        assertEquals(KeyStroke(Key.TAB, false), Key.strokeFor('\t'))
        assertEquals(KeyStroke(Key.BACKSPACE, false), Key.strokeFor('\b'))
        assertEquals(KeyStroke(Key.DELETE, false), Key.strokeFor('\u007F'))
        assertNull("中文等字符不能当成按键", Key.strokeFor('中'))
    }
}
