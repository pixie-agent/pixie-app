package com.p2pscreen.core.input

/** 一个物理按键事件应该变成什么。 */
sealed class HardwareAction {
    /** 按下或松开一个协议里的按键。[mods] 是这个事件自带的修饰键（来自 metaState 和按键本身）。 */
    data class KeyChange(val key: Key, val down: Boolean, val mods: Set<Modifier>) : HardwareAction()

    /** 按下或松开一个修饰键本身（Shift / Ctrl / Alt / Meta）。 */
    data class ModifierChange(val mod: Modifier, val down: Boolean) : HardwareAction()

    /** 输入法或系统直接给出的一段字符（例如 ACTION_MULTIPLE）。 */
    data class TypeText(val text: String) : HardwareAction()

    /** 不转发，交给系统处理（音量键、Home、返回键等）。 */
    object PassThrough : HardwareAction()
}

/**
 * 把 `android.view.KeyEvent` 的字段翻译成 [HardwareAction]，不依赖 Android 类。
 *
 * 规则：
 * - 修饰键本身 → [HardwareAction.ModifierChange]（宿主一直保持到松开）。
 * - 字母、数字、符号、功能键、方向键等 → [HardwareAction.KeyChange]，按下和松开都转发一次；
 *   宿主在按键按住期间自己处理自动重复，所以调用方应当忽略 repeat 事件。
 * - `ACTION_MULTIPLE` / `KEYCODE_UNKNOWN` 带字符 → [HardwareAction.TypeText]。
 * - 协议按键表里没有的键（音量、媒体键、Home、PrintScreen 等）→ [HardwareAction.PassThrough]。
 * - 可点击的视图在非触摸模式下会吞掉回车、空格的按下事件，所以调用方必须在把事件交给视图之前先调用这里。
 */
object HardwareKeyMapper {
    /**
     * `KeyEvent.metaState` 里的大小写锁定位。这个值是 Android 框架的隐藏常量（没有公开 API），
     * 数值取自 AOSP 源码 `android/view/KeyEvent.java`（META_CAPS_LOCK_ON = 0x00100000）。
     */
    private const val META_CAPS_LOCK_ON = 0x100000

    /** 协议按键表里能表达的按键 → 所需的隐式 Shift（小键盘的 * + 等）。 */
    private data class KeySpec(val key: Key, val shift: Boolean = false)

    private val keySpecs: Map<Int, KeySpec> = buildMap {
        fun put(code: Int, key: Key, shift: Boolean = false) {
            put(code, KeySpec(key, shift))
        }
        // 字母：键码 29..54 是 A..Z；数字：7..16 是 0..9。
        var code = AndroidKeycode.A
        for (key in listOf(Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L,
                Key.M, Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z)) {
            put(code++, key)
        }
        code = AndroidKeycode.DIGIT_0
        for (key in listOf(Key.D0, Key.D1, Key.D2, Key.D3, Key.D4, Key.D5, Key.D6, Key.D7, Key.D8, Key.D9)) {
            put(code++, key)
        }
        code = AndroidKeycode.F1
        for (key in listOf(Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12)) {
            put(code++, key)
        }
        put(AndroidKeycode.SPACE, Key.SPACE)
        put(AndroidKeycode.ENTER, Key.ENTER)
        put(AndroidKeycode.NUMPAD_ENTER, Key.ENTER)
        // 遥控器、电视盒子键盘的方向键中间的确认键。
        put(AndroidKeycode.DPAD_CENTER, Key.ENTER)
        put(AndroidKeycode.TAB, Key.TAB)
        put(AndroidKeycode.DEL, Key.BACKSPACE)
        put(AndroidKeycode.FORWARD_DEL, Key.DELETE)
        put(AndroidKeycode.ESCAPE, Key.ESCAPE)
        put(AndroidKeycode.CAPS_LOCK, Key.CAPS_LOCK)
        put(AndroidKeycode.INSERT, Key.INSERT)
        put(AndroidKeycode.DPAD_LEFT, Key.LEFT)
        put(AndroidKeycode.DPAD_UP, Key.UP)
        put(AndroidKeycode.DPAD_RIGHT, Key.RIGHT)
        put(AndroidKeycode.DPAD_DOWN, Key.DOWN)
        put(AndroidKeycode.MOVE_HOME, Key.HOME)
        put(AndroidKeycode.MOVE_END, Key.END)
        put(AndroidKeycode.PAGE_UP, Key.PAGE_UP)
        put(AndroidKeycode.PAGE_DOWN, Key.PAGE_DOWN)
        put(AndroidKeycode.GRAVE, Key.BACKQUOTE)
        put(AndroidKeycode.MINUS, Key.MINUS)
        put(AndroidKeycode.EQUALS, Key.EQUAL)
        put(AndroidKeycode.LEFT_BRACKET, Key.BRACKET_LEFT)
        put(AndroidKeycode.RIGHT_BRACKET, Key.BRACKET_RIGHT)
        put(AndroidKeycode.BACKSLASH, Key.BACKSLASH)
        put(AndroidKeycode.SEMICOLON, Key.SEMICOLON)
        put(AndroidKeycode.APOSTROPHE, Key.QUOTE)
        put(AndroidKeycode.COMMA, Key.COMMA)
        put(AndroidKeycode.PERIOD, Key.PERIOD)
        put(AndroidKeycode.SLASH, Key.SLASH)
        // 单独的 + 键，在美式主键盘上是 Shift+=。
        put(AndroidKeycode.PLUS, Key.EQUAL, shift = true)
        code = AndroidKeycode.NUMPAD_0
        for (key in listOf(Key.D0, Key.D1, Key.D2, Key.D3, Key.D4, Key.D5, Key.D6, Key.D7, Key.D8, Key.D9)) {
            put(code++, key)
        }
        put(AndroidKeycode.NUMPAD_DIVIDE, Key.SLASH)
        put(AndroidKeycode.NUMPAD_MULTIPLY, Key.D8, shift = true)
        put(AndroidKeycode.NUMPAD_SUBTRACT, Key.MINUS)
        put(AndroidKeycode.NUMPAD_ADD, Key.EQUAL, shift = true)
        put(AndroidKeycode.NUMPAD_DOT, Key.PERIOD)
        put(AndroidKeycode.NUMPAD_COMMA, Key.COMMA)
        put(AndroidKeycode.NUMPAD_EQUALS, Key.EQUAL)
    }

    /** 协议按键表里有的按键。 */
    fun keyFor(keyCode: Int): Key? = keySpecs[keyCode]?.key

    /** 从 `KeyEvent.metaState` 取出当前按着的修饰键。 */
    fun modifiersFromMeta(metaState: Int): Set<Modifier> {
        val result = LinkedHashSet<Modifier>(4)
        if (metaState and AndroidKeycode.META_SHIFT_ON != 0) result += Modifier.SHIFT
        if (metaState and AndroidKeycode.META_ALT_ON != 0) result += Modifier.ALT
        if (metaState and AndroidKeycode.META_CTRL_ON != 0) result += Modifier.CTRL
        if (metaState and AndroidKeycode.META_META_ON != 0) result += Modifier.META
        return result
    }

    /**
     * 翻译一个按键事件。
     *
     * @param characters `KeyEvent.getCharacters()`，仅 ACTION_MULTIPLE / KEYCODE_UNKNOWN 可能有
     */
    fun map(
        keyCode: Int,
        action: Int,
        metaState: Int = 0,
        characters: String? = null,
    ): HardwareAction {
        if (action == AndroidKeycode.ACTION_MULTIPLE) {
            return if (characters.isNullOrEmpty()) HardwareAction.PassThrough else HardwareAction.TypeText(characters)
        }
        if (action != AndroidKeycode.ACTION_DOWN && action != AndroidKeycode.ACTION_UP) {
            return HardwareAction.PassThrough
        }
        val down = action == AndroidKeycode.ACTION_DOWN
        if (keyCode == AndroidKeycode.UNKNOWN) {
            // 有些键盘布局用「未知键码 + 字符」上报没有独立键码的字符（重音字母、全角符号等）。
            val chars = characters
            return if (down && !chars.isNullOrEmpty()) HardwareAction.TypeText(chars) else HardwareAction.PassThrough
        }
        if (keyCode == AndroidKeycode.SHIFT_LEFT || keyCode == AndroidKeycode.SHIFT_RIGHT) {
            return HardwareAction.ModifierChange(Modifier.SHIFT, down)
        }
        if (keyCode == AndroidKeycode.CTRL_LEFT || keyCode == AndroidKeycode.CTRL_RIGHT) {
            return HardwareAction.ModifierChange(Modifier.CTRL, down)
        }
        if (keyCode == AndroidKeycode.ALT_LEFT || keyCode == AndroidKeycode.ALT_RIGHT) {
            return HardwareAction.ModifierChange(Modifier.ALT, down)
        }
        if (keyCode == AndroidKeycode.META_LEFT || keyCode == AndroidKeycode.META_RIGHT) {
            return HardwareAction.ModifierChange(Modifier.META, down)
        }
        val spec = keySpecs[keyCode] ?: return HardwareAction.PassThrough
        val mods = modifiersFromMeta(metaState)
        // 大写锁定会让字母键反相（与 Android 的 KeyEvent.getUnicodeChar 行为一致）。
        val capsToggled = metaState and META_CAPS_LOCK_ON != 0 && isLetter(spec.key)
        val shift = (Modifier.SHIFT in mods) xor capsToggled || spec.shift
        val result = LinkedHashSet<Modifier>(mods)
        if (shift) result += Modifier.SHIFT else result -= Modifier.SHIFT
        return HardwareAction.KeyChange(spec.key, down, result)
    }

    private fun isLetter(key: Key): Boolean = key.ordinal <= Key.Z.ordinal
}
