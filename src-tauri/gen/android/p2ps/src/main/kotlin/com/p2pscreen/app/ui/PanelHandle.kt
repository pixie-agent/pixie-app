package com.p2pscreen.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat

/**
 * 控制面板的入口：画面上的一个小把手（android/docs/phone-ux.md）。点一下打开控制面板；按着拖动可以把它挪到画面上任何地方
 * （位置由控制界面记下来，转屏之后还在相对同一个地方）。它不会自己藏起来——要用面板，它一直都在那儿；
 * 只有键盘开着的时候藏起来（那时候输入框那一行的右边有一个按钮，同样打开面板）。
 *
 * 自己画：深色半透明的圆角小条加一圈白边，黑底和白底上都看得见。控件比画出来的小条大一圈（好点、好抓），
 * 挡住画面的就是控件这么大。拖动时把这块地方从系统的返回手势里要回来（贴着屏幕边沿拖，不会被系统抢走）。
 *
 * 能写在布局文件里：第二个构造函数要留着（LayoutInflater 只认 `(Context, AttributeSet)`，`LayoutCustomViewsTest` 守着这一点）。
 * 位置怎么记、怎么摆不在这里（core 的 HandlePlacement）：控件只报「点了一下」「拖到了哪儿」。
 */
class PanelHandle(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** 点了一下（没有拖动）。 */
    var onTap: (() -> Unit)? = null

    /** 拖动结束了：把手的中心到了父布局的 (cx, cy)。 */
    var onMoved: ((cx: Float, cy: Float) -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C101010.toInt() }
    private val fillPressed = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xC0303030.toInt() }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD9FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val pill = RectF()

    private var dragging = false

    /** 正被拖着（控制界面摆位置时看：拖动中不动位移，见 RemoteActivity.placeHandle）。 */
    val isDragging: Boolean get() = dragging
    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f

    init {
        // 可点击只是为了无障碍（读屏软件说得出这是个按钮，双击就是点一下）；触摸自己处理。
        isClickable = true
        isFocusable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 整块控件都不给系统的返回手势：贴着屏幕边沿拖它，系统不抢。
        ViewCompat.setSystemGestureExclusionRects(this, listOf(Rect(0, 0, w, h)))
    }

    /** 小条：8dp 宽、44dp 高（控件 22dp × 60dp，四周各留一圈，点得着、抓得住），居中。 */
    private fun pillWidth() = minOf(width - 2f * density, 8f * density)
    private fun pillHeight() = minOf(height - 2f * density, 44f * density)

    override fun onDraw(canvas: Canvas) {
        val w = pillWidth()
        val h = pillHeight()
        pill.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        canvas.drawRoundRect(pill, w / 2f, w / 2f, if (isPressed) fillPressed else fill)
        canvas.drawRoundRect(pill, w / 2f, w / 2f, stroke)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            parent?.requestDisallowInterceptTouchEvent(true)
            dragging = false
            downX = event.rawX
            downY = event.rawY
            startX = x
            startY = y
            isPressed = true
            true
        }

        MotionEvent.ACTION_MOVE -> {
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (!dragging && dx * dx + dy * dy > slop * slop) {
                dragging = true
                isPressed = false
            }
            if (dragging) {
                // 整个控件留在父布局（窗口）里。
                val p = parent as? View
                val maxX = ((p?.width ?: 0) - width).toFloat().coerceAtLeast(0f)
                val maxY = ((p?.height ?: 0) - height).toFloat().coerceAtLeast(0f)
                x = (startX + dx).coerceIn(0f, maxX)
                y = (startY + dy).coerceIn(0f, maxY)
                invalidate()
            }
            true
        }

        MotionEvent.ACTION_UP -> {
            isPressed = false
            if (dragging) {
                dragging = false
                invalidate()
                // 拖动中挪的是位移，先留着：控制界面按新位置改布局参数时会补一段位移，下一次排版之后才清掉
                // （见 RemoteActivity.placeHandle）。这里就清掉的话，新位置要到下一次排版才生效，会先闪回原来的地方。
                onMoved?.invoke(left + translationX + width / 2f, top + translationY + height / 2f)
            } else {
                performClick()
            }
            true
        }

        MotionEvent.ACTION_CANCEL -> {
            isPressed = false
            if (dragging) {
                // 没拖成（被系统抢走了）：回到拖之前的地方。
                dragging = false
                x = startX
                y = startY
                invalidate()
            }
            true
        }

        else -> super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap?.invoke()
        return true
    }
}
