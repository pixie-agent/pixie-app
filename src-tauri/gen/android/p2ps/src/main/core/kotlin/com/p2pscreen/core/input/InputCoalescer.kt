package com.p2pscreen.core.input

/**
 * 高频事件的合并缓冲：把一帧之内连续的 `move` / `move-rel` / `wheel` 合并成尽量少的事件，
 * 其余事件原样排队。PROTOCOL.md 第 13 节要求手机端每帧至多发一条移动 / 滚动消息。
 *
 * 顺序规则与宿主一致：只合并**连续的**同类事件，绝不跨过中间的 `button` / `key` 事件重排。
 * - 连续的 [InputEvent.Move]：只保留最新的一个；
 * - 连续的 [InputEvent.RelativeMove]：位移相加；
 * - 连续且阶段相同的 [InputEvent.Scroll]：位移相加。
 */
class InputCoalescer {
    private val slots = ArrayList<InputEvent>()

    val isEmpty: Boolean get() = slots.isEmpty()

    fun offer(event: InputEvent) {
        val last = slots.lastOrNull()
        val merged: InputEvent? = when {
            event is InputEvent.Move && last is InputEvent.Move -> event
            event is InputEvent.RelativeMove && last is InputEvent.RelativeMove ->
                InputEvent.RelativeMove(last.dx + event.dx, last.dy + event.dy)
            event is InputEvent.Scroll && last is InputEvent.Scroll && last.phase == event.phase ->
                InputEvent.Scroll(last.dx + event.dx, last.dy + event.dy, event.phase)
            else -> null
        }
        if (merged != null) {
            slots[slots.size - 1] = merged
        } else {
            slots += event
        }
    }

    /** 取出全部待发事件并清空。 */
    fun drain(): List<InputEvent> {
        if (slots.isEmpty()) return emptyList()
        val out = slots.toList()
        slots.clear()
        return out
    }

    fun clear() = slots.clear()
}

/** 事件是否属于可以合并的高频类型。 */
fun InputEvent.isCoalescible(): Boolean =
    this is InputEvent.Move || this is InputEvent.RelativeMove || this is InputEvent.Scroll
