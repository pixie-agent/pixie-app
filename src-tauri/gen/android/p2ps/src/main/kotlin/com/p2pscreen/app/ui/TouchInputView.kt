package com.p2pscreen.app.ui

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.p2pscreen.core.gesture.TouchGestureProcessor

/**
 * 控制界面的触摸层：铺在视频上面，把所有触摸事件原样交给 [TouchGestureProcessor]。
 *
 * 这个类只做事件翻译，不认识任何手势：单指点按、长按、拖动、双指滚动全部在 core 模块里识别。
 * 坐标直接用本视图里的像素坐标，换算成归一化坐标由 [com.p2pscreen.core.geometry.CoordinateMapper] 完成。
 *
 * 0.2.3 起它还能有焦点（布局里写的是 `focusableInTouchMode`）：输入框关掉之后焦点挪到这里（见 RemoteActivity.hideComposeBox）。
 * 这是画面、不是编辑框：焦点一到，系统就让输入法结束它接着的那个输入框，之后的按键输入法不再拦。焦点停在这里不影响触摸
 * （触摸事件不看焦点），也不会自己弹输入法。
 */
class TouchInputView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** 手势处理器。控制界面在连接会话后设置。 */
    var gestures: TouchGestureProcessor? = null

    /** 有触摸事件交给手势处理器之后调用（控制界面用它刷新修饰键按钮、安排下一帧）。 */
    var onInput: (() -> Unit)? = null

    /** 一根手指按下时调用，参数是本视图里的像素坐标（控制界面用它显示触摸反馈点）。 */
    var onPointerDown: ((x: Float, y: Float) -> Unit)? = null

    /**
     * 物理键盘的一个键（按下、松开各一次），有焦点时在交给输入法之前由控制界面发给电脑（和输入框开着时一样，见
     * [ComposeEditText.onHardwareKey]）。返回 true 表示这个键已经发走，输入法和系统都不要再处理。只在主线程上调用。
     */
    var onHardwareKey: ((KeyEvent) -> Boolean)? = null

    init {
        hideFromAccessibility()
        // 不要设成可点击：可点击的视图在非触摸模式下可以获取焦点，`View` 会把回车、空格当成点击处理，
        // 在视图层吞掉它们的按下事件（物理键盘的按键由控制界面统一处理）。
    }

    override fun hasOverlappingRendering(): Boolean = false

    /**
     * 有焦点时每个按键事件先到这里，然后才轮到输入法。物理键盘的键（事件上带着设备号）交给 [onHardwareKey]；
     * 别的（`adb shell input` 注入的按键、输入法自己的软键）照常交给输入法和系统，和没有焦点时走的是同一条路。
     */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        val handler = onHardwareKey
        if (handler != null && beforeImeHardwareKey(event, handler)) return true
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val g = gestures ?: return false
        val t = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 一旦开始触摸，父容器就不该再把事件抢走（例如外层的滑动）。
                parent?.requestDisallowInterceptTouchEvent(true)
                g.pointerDown(event.getPointerId(0), event.getX(0), event.getY(0), t)
                onPointerDown?.invoke(event.getX(0), event.getY(0))
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                g.pointerDown(event.getPointerId(i), event.getX(i), event.getY(i), t)
                onPointerDown?.invoke(event.getX(i), event.getY(i))
            }

            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) {
                g.pointerMove(event.getPointerId(i), event.getX(i), event.getY(i), t)
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                g.pointerUp(event.getPointerId(i), event.getX(i), event.getY(i), t)
            }

            MotionEvent.ACTION_UP -> g.pointerUp(event.getPointerId(0), event.getX(0), event.getY(0), t)

            MotionEvent.ACTION_CANCEL -> g.cancel()
        }
        g.batchEnd(t)
        onInput?.invoke()
        return true
    }

    /** 外接鼠标在触摸层上移动时让电脑上的指针跟着走（只在绝对定位模式下有效）。 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val g = gestures ?: return false
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            g.hoverTo(event.x, event.y)
            onInput?.invoke()
            return true
        }
        return false
    }
}
