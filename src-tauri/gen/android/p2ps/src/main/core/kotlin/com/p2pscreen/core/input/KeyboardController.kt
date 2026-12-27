package com.p2pscreen.core.input

/**
 * 键盘逻辑：控制面板按键、粘滞修饰键、物理键盘按键和输入法上屏文本在这里汇合，
 * 产生的 [InputEvent] 交给 [emit]。它不知道协议消息长什么样。
 *
 * 修饰键的约定（与 PROTOCOL.md 7.9 对应）：
 * - 控制面板上点一次 = LATCHED，只作用于下一个按键 / 点击，以 `mods` 随事件发出；
 *   快速点两次 = LOCKED，用 `modifier` 消息让宿主一直保持，再点一次取消。
 * - 物理键盘上的修饰键按下 / 松开原样变成 `modifier` 消息。
 * - 发送纯文本之前先结束界面上的粘滞修饰键。
 */
class KeyboardController(
    private val emit: (InputEvent) -> Unit,
    private val now: () -> Long,
) {
    val latches = ModifierLatches()

    /** 物理键盘上当前按着的修饰键（已经让宿主保持）。 */
    private val physicalModifiers = LinkedHashSet<Modifier>()

    /** 物理键盘上当前按着的普通键 → 按下时的修饰键。 */
    private val heldKeys = LinkedHashMap<Key, Set<Modifier>>()

    /** 当前生效的全部修饰键：界面上的粘滞修饰键 + 物理键盘按着的修饰键。 */
    val activeModifiers: Set<Modifier> get() = latches.active + physicalModifiers

    /** 没有任何键或修饰键处于按下状态。 */
    val isIdle: Boolean get() = physicalModifiers.isEmpty() && heldKeys.isEmpty() && latches.isEmpty

    // ---------------------------------------------------------------- 控制面板

    /** 用户在控制面板上点了一下修饰键。 */
    fun tapModifier(mod: Modifier) {
        when (latches.tap(mod, now())) {
            true -> emit(InputEvent.ModifierDown(mod))
            false -> emit(InputEvent.ModifierUp(mod))
            null -> Unit
        }
    }

    fun modifierMode(mod: Modifier): ModifierMode = latches.mode(mod)

    /** 只清掉 LATCHED（不动 LOCKED），不产生事件。 */
    fun clearLatches() = latches.consumeLatches()

    /**
     * 按一下键（按下并松开）。[extraMods] 用来组成预设快捷键，例如 ⌘C = tapKey(C, [META])。
     * 粘滞修饰键会一并带上并用掉。
     */
    fun tapKey(key: Key, extraMods: Set<Modifier> = emptySet()) {
        val mods = activeModifiers + extraMods
        emit(InputEvent.KeyPress(key, mods))
        latches.consumeLatches()
    }

    /** 按住所有 [mods] 点一下 [key]：例如 Alt+Tab 需要 Alt 一直按到 Tab 松开之后。 */
    fun tapKeyWithHeld(key: Key, mods: Set<Modifier>) = tapKey(key, mods)

    // ---------------------------------------------------------------- 物理键盘

    fun hardwareModifierDown(mod: Modifier) {
        if (physicalModifiers.add(mod)) emit(InputEvent.ModifierDown(mod))
    }

    fun hardwareModifierUp(mod: Modifier) {
        if (physicalModifiers.remove(mod)) emit(InputEvent.ModifierUp(mod))
    }

    fun hardwareKeyDown(key: Key, mods: Set<Modifier>) {
        if (heldKeys.containsKey(key)) return // 系统的重复事件不转发，宿主在按键按住期间自己重复
        val all = mods + latches.active + physicalModifiers
        heldKeys[key] = all
        emit(InputEvent.KeyDown(key, all))
        latches.consumeLatches()
    }

    fun hardwareKeyUp(key: Key, mods: Set<Modifier>) {
        // 没有对应按下的松开事件丢弃，保证 down / up 成对。
        if (heldKeys.remove(key) == null) return
        emit(InputEvent.KeyUp(key, mods + physicalModifiers))
    }

    /** 物理键盘上按着的键（用于界面提示和测试）。 */
    val heldKeysNow: Set<Key> get() = heldKeys.keys

    // ---------------------------------------------------------------- 文本

    /**
     * 输入一段已经上屏的文本（来自输入法或系统给出的字符）。
     *
     * 如果界面上有 Ctrl / Alt / Meta 处于 LATCHED，而文本恰好是「一个字符 + 可选的空白」，
     * 说明用户想打的是快捷键（例如点一下 Ctrl 再用输入法打出 "c "），这时改发组合键。
     * 其余情况按协议要求先结束粘滞修饰键，再原样发送文本。
     */
    fun onText(text: String) {
        if (text.isEmpty()) return
        val comboMods = (latches.latchedModifiers + physicalModifiers).filter { it != Modifier.SHIFT }
        if (latches.latchedModifiers.isNotEmpty() && comboMods.isNotEmpty() && looksLikeSingleKey(text)) {
            val stroke = Key.strokeFor(text[0])
            if (stroke != null && stroke.key != Key.SPACE) {
                val mods = activeModifiers + if (stroke.shift) setOf(Modifier.SHIFT) else emptySet()
                emit(InputEvent.KeyPress(stroke.key, mods))
                latches.consumeLatches()
                val rest = text.substring(1)
                if (rest.isNotEmpty()) {
                    endStickyModifiers()
                    emit(InputEvent.Text(rest))
                }
                return
            }
        }
        endStickyModifiers()
        emit(InputEvent.Text(text))
    }

    /**
     * 发一段已经定稿的文字（控制界面上输入框的「发送」，见 [ComposeBox]）。
     *
     * 和 [onText] 只差一处：不把「一个字符 + 界面上粘滞的 Ctrl / Alt / Meta」当成快捷键。输入框里写着什么，
     * 电脑上就打出来什么。粘滞的修饰键同样先结束。
     */
    fun typeText(text: String) {
        if (text.isEmpty()) return
        endStickyModifiers()
        emit(InputEvent.Text(text))
    }

    private fun looksLikeSingleKey(text: String): Boolean =
        text.length >= 1 && text.substring(1).all { it.isWhitespace() }

    /** 结束界面上的粘滞修饰键：LATCHED 直接丢弃，LOCKED 发消息松开。 */
    private fun endStickyModifiers() {
        latches.consumeLatches()
        // 先拷贝：clear() 会清空 latches 里同一个集合。
        val locked = latches.lockedModifiers.toList()
        if (locked.isNotEmpty()) {
            latches.clear()
            for (mod in locked) emit(InputEvent.ModifierUp(mod))
        }
    }

    // ---------------------------------------------------------------- 释放

    /**
     * 松开这台手机按住的一切：发一条 release，并清空本地状态。
     * 即使本地没有记录也照发，宁可多发也不能让电脑卡键。
     */
    fun releaseAll() {
        resetState()
        emit(InputEvent.ReleaseAll)
    }

    /** 连接已经断开等情况：只清空本地状态，不发任何消息。 */
    fun reset() = resetState()

    private fun resetState() {
        physicalModifiers.clear()
        heldKeys.clear()
        latches.clear()
    }
}
