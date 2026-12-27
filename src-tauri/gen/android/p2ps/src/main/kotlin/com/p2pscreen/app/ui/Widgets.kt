package com.p2pscreen.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import com.p2pscreen.app.dp

fun Context.dpInt(value: Float): Int = (resources.displayMetrics.density * value + 0.5f).toInt()

fun roundedRect(color: Int, radiusDp: Float, context: Context): GradientDrawable = GradientDrawable().apply {
    cornerRadius = context.dpInt(radiusDp).toFloat()
    setColor(color)
}

/**
 * 控制面板上的一个按键。半透明深色底、白字，浮在画面上。
 *
 * 也能写在布局文件里（输入框右边的「回车」「发送」）：第二个参数要留着，LayoutInflater 只认 `(Context, AttributeSet)` 这一个构造函数
 * （2026-12-24 少了它，控制界面一打开就崩；`LayoutCustomViewsTest` 守着这一点）。
 *
 * 状态：[checked]（选中，浅色底）用于「单击一次、只作用于下一个按键」的修饰键和打开的开关；
 * [locked]（必须同时 [checked]）用亮色底，表示修饰键正在被电脑一直按着。
 * 文字全部写在代码里（键名很短，不翻译）。
 */
class KeyButton(context: Context, attrs: AttributeSet? = null) : AppCompatTextView(context, attrs) {
    var checked: Boolean = false
        set(value) {
            field = value
            isSelected = value
            isActivated = value && locked
        }

    var locked: Boolean = false
        set(value) {
            field = value
            isActivated = value && checked
        }

    init {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        val horizontal = context.dpInt(10f)
        setPadding(horizontal, 0, horizontal, 0)
        minWidth = context.dpInt(44f)
        minHeight = context.dpInt(36f)
        isClickable = true
        isFocusable = false
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val states = StateListDrawable()
        states.addState(
            intArrayOf(android.R.attr.state_selected, android.R.attr.state_activated),
            roundedRect(0xE6379FFF.toInt(), 8f, context),
        )
        states.addState(intArrayOf(android.R.attr.state_selected), roundedRect(0x99E8F0FF.toInt(), 8f, context))
        states.addState(intArrayOf(), roundedRect(0x99202020.toInt(), 8f, context))
        background = RippleDrawable(
            ColorStateList.valueOf(0x40FFFFFF),
            states,
            roundedRect(Color.WHITE, 8f, context),
        )
    }
}

/** 控制面板一行里的LayoutParams。 */
fun rowParams(marginDp: Float = 3f, context: Context): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        marginStart = context.dpInt(marginDp)
        marginEnd = context.dpInt(marginDp)
    }

/** 给一个普通的 [TextView] 加上圆角半透明背景（状态条用）。 */
fun TextView.roundedBackground(color: Int, radiusDp: Float = 10f, paddingDp: Float = 8f) {
    background = roundedRect(color, radiusDp, context)
    val p = context.dpInt(paddingDp)
    setPadding(p, p / 2, p, p / 2)
}

/**
 * 把宽度定成刚好放下 [sample]（按现在的字号和内边距量），之后改文字只重画这一个控件。宽度跟着内容走的话，
 * 每改一次文字都要从根视图重新排版一遍；文字变得很勤的地方（捏合时的倍数）不值得。
 */
fun TextView.fixWidthToText(sample: String) {
    layoutParams = layoutParams.apply { width = (paint.measureText(sample) + paddingLeft + paddingRight + 0.5f).toInt() }
}

/** 隐藏一个 View 的无障碍语义（触摸层、光标层都是纯装饰）。 */
fun View.hideFromAccessibility() {
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}
