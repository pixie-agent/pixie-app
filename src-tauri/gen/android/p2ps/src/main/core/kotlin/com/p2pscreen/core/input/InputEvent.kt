package com.p2pscreen.core.input

/** 与设备无关的输入事件。手势识别和键盘逻辑只产生这些事件，由协议编码器翻译成 DataChannel 消息。 */

/** 鼠标键。 */
enum class MouseButton {
    LEFT, MIDDLE, RIGHT
}

/** 修饰键。META 在 macOS 上是 ⌘ Command，在 Windows 上对应 Win 键。 */
enum class Modifier {
    SHIFT, CTRL, ALT, META
}

/** 滚动阶段。宿主不依赖它，只用于日志和统计。 */
enum class ScrollPhase {
    /** 手势的第一条。 */
    BEGIN,

    /** 手指移动中。 */
    CHANGE,

    /** 手指抬起（手势的最后一条）。 */
    END,

    /** 手指抬起后的惯性滚动。 */
    MOMENTUM,
}

sealed class InputEvent {
    /** 绝对移动指针到归一化坐标 (x, y)。 */
    data class Move(val x: Float, val y: Float) : InputEvent()

    /** 相对移动指针，单位是电脑屏幕的「点」。 */
    data class RelativeMove(val dx: Float, val dy: Float) : InputEvent()

    /**
     * 按下鼠标键。带有坐标时，协议编码器会先发一条绝对移动再发按下，
     * 保证按下的位置就是 [x], [y]。[count] 是连击次数（1 单击，2 双击，3 三击）。
     */
    data class ButtonDown(
        val button: MouseButton,
        val x: Float? = null,
        val y: Float? = null,
        val count: Int = 1,
        val mods: Set<Modifier> = emptySet(),
    ) : InputEvent()

    /** 松开鼠标键。 */
    data class ButtonUp(val button: MouseButton) : InputEvent()

    /** 完整的一次点击（按下并松开），位置为归一化坐标。 */
    data class Click(
        val button: MouseButton,
        val x: Float,
        val y: Float,
        val count: Int = 1,
        val mods: Set<Modifier> = emptySet(),
    ) : InputEvent()

    /**
     * 滚动。[dx]、[dy] 是「内容」的位移，单位是电脑屏幕的点：手指上滑时内容向上移动，
     * 所以 dy < 0；手指下滑 dy > 0（与手机上的触摸滚动一致）。
     */
    data class Scroll(val dx: Float, val dy: Float, val phase: ScrollPhase = ScrollPhase.CHANGE) : InputEvent()

    /** 输入一段 Unicode 文本（已上屏的，包括中文）。 */
    data class Text(val text: String) : InputEvent()

    data class KeyDown(val key: Key, val mods: Set<Modifier>) : InputEvent()

    data class KeyUp(val key: Key, val mods: Set<Modifier>) : InputEvent()

    /** 按下并松开一个键（可以带修饰键，组成快捷键）。 */
    data class KeyPress(val key: Key, val mods: Set<Modifier>) : InputEvent()

    /** 持续保持一个修饰键，直到 [ModifierUp]。 */
    data class ModifierDown(val mod: Modifier) : InputEvent()

    data class ModifierUp(val mod: Modifier) : InputEvent()

    /** 松开这台手机按住的所有鼠标键、按键和修饰键。 */
    object ReleaseAll : InputEvent()
}
