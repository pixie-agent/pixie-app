package com.p2pscreen.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * 触控板模式下的虚拟光标：一个小箭头加一圈半透明的触控区域提示，位置由控制界面设置。
 * 位置用的是归一化坐标，所以旋转屏幕、改变显示比例之后仍然指在同一处。
 */
class CursorOverlay(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 3f * density
        color = Color.argb(230, 20, 20, 20)
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(245, 255, 255, 255)
    }

    /** 箭头路径：以视图左上角 (0, 0) 为箭头尖端。 */
    private val arrow: Path = Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, 15f * density)
        lineTo(4.2f * density, 11.2f * density)
        lineTo(7.2f * density, 17.2f * density)
        lineTo(9.8f * density, 15.9f * density)
        lineTo(6.8f * density, 10.1f * density)
        lineTo(12f * density, 9.6f * density)
        close()
    }

    init {
        hideFromAccessibility()
    }

    override fun hasOverlappingRendering(): Boolean = false

    /** 把箭头尖端放到视图内的 (x, y) 像素处（父容器坐标）。 */
    fun place(x: Float, y: Float) {
        translationX = x - paddingLeft.toFloat()
        translationY = y - paddingTop.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val ox = paddingLeft.toFloat()
        val oy = paddingTop.toFloat()
        canvas.translate(ox, oy)
        canvas.drawPath(arrow, outline)
        canvas.drawPath(arrow, fill)
    }
}
