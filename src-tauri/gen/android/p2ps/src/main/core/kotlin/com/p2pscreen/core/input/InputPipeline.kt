package com.p2pscreen.core.input

import com.p2pscreen.core.gesture.GestureConfig
import com.p2pscreen.core.gesture.TouchGestureProcessor
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.geometry.CoordinateMapper

/**
 * 输入管线的总入口：触摸手势、控制面板按键、物理键盘、输入法文本都从这里进来，
 * 经过「配对闸门 → 补上修饰键 → 按帧合并 → 编码」后交给 [transport] 发送。
 *
 * 配对闸门：[unlocked] 为 false（没有通过配对码 / 令牌校验、连接断开、宿主暂停了控制）时，
 * 所有输入在入口处直接丢弃，不会有任何消息发出去。
 *
 * 这个类不依赖 Android，也不依赖协议格式：[encode] 把一个 [InputEvent] 变成若干条消息文本。
 *
 * 每帧合并：高频的移动 / 滚动先攒在缓冲里。缓冲从空变为非空的那一刻调用一次 [requestFlush]，
 * 调用方应当在下一帧调用 [flush]（Android 侧用 Choreographer），保证手势结束时的最后一条也会发出。
 */
class InputPipeline(
    val mapper: CoordinateMapper,
    private val transport: (String) -> Unit,
    private val encode: (InputEvent) -> List<String>,
    private val now: () -> Long,
    private val requestFlush: () -> Unit = {},
    /** 手势识别的回调（长按震动、触控板光标移动）。 */
    hooks: TouchGestureProcessor.Hooks = TouchGestureProcessor.Hooks.NONE,
) {
    val gestures = TouchGestureProcessor(mapper, ::fromGesture, hooks)
    val keyboard = KeyboardController(::sink, now)

    /**
     * 触摸层发出去过多少次按下鼠标键（单击、拖动和长按的按下）。控制面板上的鼠标键不算。
     * 控制界面拿它认出「刚在电脑画面上点了一下」（AutoImeController.onPictureClick）。
     */
    @Volatile
    var gesturePresses: Long = 0
        private set

    private fun fromGesture(event: InputEvent) {
        if (event is InputEvent.Click || event is InputEvent.ButtonDown) gesturePresses++
        sink(event)
    }

    /**
     * 输入法调用的翻译：组字文字留在手机上，提交或者被打断时才发；
     * 回头改写已上屏的文字时，能删才删，删不了就不发（见 [ImeEditTranslator]）。
     */
    val ime = ImeEditTranslator(
        onText = keyboard::onText,
        onKey = { keyboard.tapKey(it) },
        canSend = { unlocked },
    )

    /**
     * 控制界面上输入框的逻辑（android/docs/compose-box.md）：点「发送」才把整段文字发出去，点「回车」再按一下回车。
     * 0.2.3 起输入法的文字都走这里；[ime] 那条逐字同步的路不再接到界面上，留着备查。
     *
     * 归会话所有：没发的文字（草稿）跟着会话走，界面重建也不丢。
     */
    val compose = ComposeBox(
        canSend = { unlocked },
        sendText = { keyboard.typeText(it) },
        sendKey = { keyboard.tapKey(it) },
    )

    @Volatile
    var unlocked: Boolean = false
        private set

    /** 被闸门丢弃的事件个数（诊断用）。 */
    var droppedCount: Long = 0
        private set

    private val coalescer = InputCoalescer()

    private var flushScheduled = false

    /** 当前按着的鼠标键（手势按下的 + 锁定左键）。 */
    private val pressedButtons = LinkedHashSet<MouseButton>()
    private var leftLockHeld = false

    val isLeftButtonLocked: Boolean get() = leftLockHeld

    /** 应用新的手势参数（设置页修改、屏幕密度变化时调用）。 */
    fun applyGestureConfig(config: GestureConfig) {
        gestures.config = config
    }

    /**
     * 控制面板上的鼠标键点击：在最近一次手指按下的位置（触控板模式下是虚拟光标的位置）点一下。
     * 用于屏幕上没有鼠标按键可按的场合，例如「右键」按钮。
     */
    fun click(button: MouseButton) {
        val g = gestures
        val atCursor = g.config.mode == TouchMode.TRACKPAD
        sink(InputEvent.Click(button, if (atCursor) g.cursor.x else g.lastPointerNorm.x, if (atCursor) g.cursor.y else g.lastPointerNorm.y))
    }

    // ------------------------------------------------------------------ 闸门

    /** 配对成功：开始发送输入。 */
    fun unlock() {
        unlocked = true
    }

    /**
     * 停止发送输入并丢弃一切本地状态（不发任何消息）。断线、宿主暂停控制时调用。
     * 输入框里没发的文字交还给用户（[ComposeBox.handoff]）。
     */
    fun lock() {
        unlocked = false
        coalescer.clear()
        flushScheduled = false
        resetLocalState()
        compose.handoff(ComposeBox.Reason.GATE_CLOSED)
    }

    /**
     * 松开这台手机按住的一切：先丢弃还没发出的移动，再发一条 release，然后清空本地状态。
     * 控制界面看不见了的任何时候都调用（切到别的 App、打开设置页、退出控制界面）。
     *
     * 输入框里没发的文字**不动**：0.2.4 起草稿这次连接里一直在内存里（键盘收起输入框就没了，切回来再打开键盘时填回去，
     * 见 android/docs/phone-ux.md），只有闸门关上（[lock]）才交还给用户。
     */
    fun releaseAll() {
        coalescer.clear()
        flushScheduled = false
        if (unlocked) transport(encode(InputEvent.ReleaseAll).single())
        resetLocalState()
    }

    /** 电脑上报了焦点变化（换了输入框或者输入位置）：输入法记下的电脑输入框末尾作废，之后只补发、不删除。 */
    fun onHostFocusChanged() {
        ime.onHostFocusChanged()
    }

    private fun resetLocalState() {
        gestures.reset()
        keyboard.reset()
        ime.reset()
        pressedButtons.clear()
        leftLockHeld = false
    }

    // ------------------------------------------------------------------ 事件汇合点

    private fun sink(event: InputEvent) {
        if (!unlocked) {
            droppedCount++
            return
        }
        // 不是输入法的输入改动了文字或者挪了光标：翻译器要先把待发的组字文字发出去，再作废它记下的末尾。
        ime.onExternalEvent(event)
        var out = event
        // 手势产生的点击 / 按下：带上界面上的粘滞修饰键（Ctrl+点击多选等），并把 LATCHED 用掉。
        val fromGesture = event is InputEvent.Click || event is InputEvent.ButtonDown
        if (fromGesture) {
            val mods = keyboard.activeModifiers
            out = when (event) {
                is InputEvent.Click -> event.copy(mods = mods)
                is InputEvent.ButtonDown -> event.copy(mods = mods)
                else -> event
            }
            keyboard.clearLatches()
        }
        when (out) {
            is InputEvent.ButtonDown -> pressedButtons += out.button
            is InputEvent.ButtonUp -> pressedButtons -= out.button
            else -> Unit
        }
        if (out.isCoalescible()) {
            coalescer.offer(out)
            if (!flushScheduled) {
                flushScheduled = true
                requestFlush()
            }
        } else {
            flush()
            sendNow(out)
        }
    }

    /** 把这一帧攒下的移动 / 滚动发出去。收到 [requestFlush] 后的下一帧调用，也可以每帧固定调用。 */
    fun flush() {
        flushScheduled = false
        if (coalescer.isEmpty) return
        for (event in coalescer.drain()) sendNow(event)
    }

    private fun sendNow(event: InputEvent) {
        for (message in encode(event)) transport(message)
    }

    // ------------------------------------------------------------------ 每帧

    /** 每帧调用（[gestures] 的 [TouchGestureProcessor.needsTick] 为 true 时）。返回是否还需要继续。 */
    fun tick(t: Long): Boolean {
        val more = gestures.tick(t)
        flush()
        return more
    }

    // ------------------------------------------------------------------ 锁定左键

    /**
     * 锁定 / 解锁左键：打开时在当前指针位置按下左键并一直保持，用于分两步拖动
     * （先移到起点锁定，再移到终点解锁）。触控板模式下配合单指移动即可拖动。
     *
     * @return 新的状态。手势正在按着鼠标键时不改变，返回当前状态。
     */
    fun setLeftButtonLock(on: Boolean): Boolean {
        if (on == leftLockHeld) return leftLockHeld
        if (on && gestures.pressedButton != null) return leftLockHeld
        leftLockHeld = on
        gestures.leftLocked = on
        if (on) {
            val x: Float
            val y: Float
            if (gestures.config.mode == TouchMode.ABSOLUTE) {
                x = gestures.lastPointerNorm.x
                y = gestures.lastPointerNorm.y
            } else {
                x = gestures.cursor.x
                y = gestures.cursor.y
            }
            if (unlocked) {
                val mods = keyboard.activeModifiers
                keyboard.clearLatches()
                val down = InputEvent.ButtonDown(MouseButton.LEFT, x, y, mods = mods)
                pressedButtons += MouseButton.LEFT
                sendNow(down)
            }
        } else if (unlocked) {
            sendNow(InputEvent.ButtonUp(MouseButton.LEFT))
            pressedButtons -= MouseButton.LEFT
        }
        return leftLockHeld
    }

    // ------------------------------------------------------------------ 物理键盘

    /**
     * 处理一个 `android.view.KeyEvent`。返回 true 表示这个键已经转发给电脑（或在未配对时吞掉），
     * 界面不要再处理；返回 false 表示协议不支持这个键，交给系统（音量、返回、Home 等）。
     */
    fun hardwareKey(
        keyCode: Int,
        action: Int,
        metaState: Int = 0,
        characters: String? = null,
        repeatCount: Int = 0,
    ): Boolean {
        val mapped = HardwareKeyMapper.map(keyCode, action, metaState, characters)
        if (mapped is HardwareAction.PassThrough) return false
        // 宿主在按键按住期间自己重复，系统发来的重复事件直接吞掉。
        if (action == AndroidKeycode.ACTION_DOWN && repeatCount > 0) return true
        if (!unlocked) {
            droppedCount++
            return true
        }
        when (mapped) {
            is HardwareAction.KeyChange ->
                if (mapped.down) keyboard.hardwareKeyDown(mapped.key, mapped.mods)
                else keyboard.hardwareKeyUp(mapped.key, mapped.mods)
            is HardwareAction.ModifierChange ->
                if (mapped.down) keyboard.hardwareModifierDown(mapped.mod)
                else keyboard.hardwareModifierUp(mapped.mod)
            is HardwareAction.TypeText -> if (action != AndroidKeycode.ACTION_UP) keyboard.onText(mapped.text)
            HardwareAction.PassThrough -> Unit
        }
        return true
    }
}
