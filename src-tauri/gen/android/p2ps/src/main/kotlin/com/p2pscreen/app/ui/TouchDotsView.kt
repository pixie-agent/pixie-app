package com.p2pscreen.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/**
 * 触摸反馈：每根手指按下的地方出现一个半透明的小圆点，约 [FADE_MS] 毫秒淡出。
 *
 * 只是本机的视觉提示，让人一眼看到手指落在哪里；它不参与手势识别、不接收触摸（触摸照常交给下面的
 * [TouchInputView]），也不发给电脑。电脑那边的指针要等画面传回来才动，这个圆点在手指按下的那一帧就画出来。
 */
class TouchDotsView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private class Dot(val x: Float, val y: Float, val born: Long)

    private val density = resources.displayMetrics.density

    private val dots = ArrayList<Dot>()

    /** 深色描边 + 浅色圆心，深色和浅色的画面上都看得见。 */
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.argb(170, 20, 20, 20)
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(190, 255, 255, 255)
    }

    private var fadeScheduled = false

    private val fade = object : Runnable {
        override fun run() {
            fadeScheduled = false
            prune()
            invalidate()
            scheduleFade()
        }
    }

    init {
        hideFromAccessibility()
    }

    override fun hasOverlappingRendering(): Boolean = false

    /** 一根手指在本视图的 (x, y) 处按下。 */
    fun show(x: Float, y: Float) {
        prune()
        dots += Dot(x, y, SystemClock.uptimeMillis())
        invalidate()
        scheduleFade()
    }

    /** 立刻去掉所有圆点（离开控制界面、连接断开时）。 */
    fun clear() {
        removeCallbacks(fade)
        fadeScheduled = false
        if (dots.isEmpty()) return
        dots.clear()
        invalidate()
    }

    private fun prune() {
        val now = SystemClock.uptimeMillis()
        dots.removeAll { now - it.born >= FADE_MS }
    }

    private fun scheduleFade() {
        if (dots.isEmpty() || fadeScheduled) return
        fadeScheduled = true
        postOnAnimation(fade)
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val radius = RADIUS_DP * density
        for (dot in dots) {
            val left = 1f - (now - dot.born) / FADE_MS
            if (left <= 0f) continue
            fill.alpha = (190 * left).toInt()
            outline.alpha = (170 * left).toInt()
            canvas.drawCircle(dot.x, dot.y, radius, fill)
            canvas.drawCircle(dot.x, dot.y, radius, outline)
        }
    }

    private companion object {
        const val FADE_MS = 300f
        const val RADIUS_DP = 11f
    }
}
