package com.p2pscreen.core.geometry

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 画面缩放和平移的状态与计算。纯计算，不依赖 Android。
 *
 * 「适应屏幕」时画面在容器里的矩形是 [base]（见 [VideoLayout]），倍数 [zoom] 是相对于它：1 = 适应屏幕，
 * 最大 [MAX_ZOOM]。放大后完整的画面矩形 [frame] 是 [base] 放大 [zoom] 倍、中心挪到容器中心加 ([panX], [panY])
 * 的地方。
 *
 * 每个轴上画面比容器大才允许移动，范围是 ±(画面 − 容器) / 2，所以放大后画面始终盖住容器，不会被拖出可视范围；
 * 画面比容器小的轴上（竖屏看横屏画面时的上下）画面居中，不能移动。拖动超出范围时显示的位置加阻尼（见 [panBy]），
 * 松手后回到边界（[settle]）。
 *
 * 坐标单位都是手机像素，原点在容器左上角；时间单位是毫秒。
 */
class Viewport {
    /** 当前倍数，相对于「适应屏幕」。 */
    var zoom: Float = MIN_ZOOM
        private set

    /**
     * 画面中心相对容器中心的偏移，是「想要」的位置。拖动超出范围时它可以落在范围之外，
     * 显示的位置由它加阻尼得到；回弹动画进行中它已经是目标位置。
     */
    var panX: Float = 0f
        private set

    var panY: Float = 0f
        private set

    /** 「适应屏幕」（倍数 1、没有偏移）时画面的矩形。容器、视频尺寸或适配方式变化时由 [layout] 更新。 */
    var base: PixelRect = PixelRect.EMPTY
        private set

    var containerWidth: Float = 0f
        private set

    var containerHeight: Float = 0f
        private set

    /** 现在显示出来的完整画面矩形：缩放、平移、拖过头的阻尼和回弹动画都算在里面。空表示还没有画面。 */
    var frame: PixelRect = PixelRect.EMPTY
        private set

    private var anim: Animation? = null

    val isZoomed: Boolean get() = zoom > MIN_ZOOM

    /** 回弹或回到适应屏幕的动画进行中：需要每帧调用 [step]。 */
    val isAnimating: Boolean get() = anim != null

    /** 动画要到的倍数；没有动画时就是 [zoom]。 */
    val targetZoom: Float get() = anim?.toZoom ?: zoom

    /** 画面落在容器里的部分（看得见的区域）。 */
    val visible: PixelRect
        get() = if (frame.isEmpty || containerWidth <= 0f || containerHeight <= 0f) {
            PixelRect.EMPTY
        } else {
            PixelRect(
                max(frame.left, 0f),
                max(frame.top, 0f),
                min(frame.right, containerWidth),
                min(frame.bottom, containerHeight),
            )
        }

    /** X 方向最多能把画面中心挪多远；0 表示这个方向不能移动。 */
    fun maxPanX(): Float = max(0f, (base.width * zoom - containerWidth) / 2f)

    fun maxPanY(): Float = max(0f, (base.height * zoom - containerHeight) / 2f)

    // ------------------------------------------------------------------ 布局变化

    /**
     * 基础矩形或容器变了（横竖屏切换、视频尺寸变化、切换适配方式；窗口本身变矮变窄，比如分屏，或者
     * Android 10 及以下弹出输入法时系统缩小窗口）。尽量保持用户正在看的位置，画面不跳：
     *
     * - 容器的左上角没动、只是右边或下边伸缩：画面在屏幕上的位置和大小都不变，倍数按新的基础矩形折算。
     *   画面比变矮之后的容器还矮的轴上没法原样保留，画面在那一轴上居中。
     *   Android 11 及以上键盘不改变容器（控制界面只把输入框抬到键盘上方），不走这一条。
     * - 其它情况（横竖屏切换、画面宽高比变了、换了适配方式）：保持倍数，原来在容器正中的那个画面上的点
     *   还在正中，超出范围的挪回范围内。
     *
     * 倍数是 1 时没什么要保持的，画面重新适应屏幕。基础矩形和容器都没变时什么都不做，不会打断进行中的动画。
     */
    fun layout(newBase: PixelRect, newContainerWidth: Float, newContainerHeight: Float) {
        if (newBase == base && newContainerWidth == containerWidth && newContainerHeight == containerHeight) return
        val oldBase = base
        val oldFrame = frame
        val oldWidth = containerWidth
        val oldHeight = containerHeight
        base = newBase
        containerWidth = newContainerWidth
        containerHeight = newContainerHeight
        anim = null
        if (newBase.isEmpty || newContainerWidth <= 0f || newContainerHeight <= 0f) {
            frame = PixelRect.EMPTY
            fit()
            return
        }
        val containerChanged = oldWidth != newContainerWidth || oldHeight != newContainerHeight
        if (zoom <= MIN_ZOOM || oldBase.isEmpty || oldFrame.isEmpty) {
            fit()
        } else if (containerChanged && isTopLeftAnchored(oldWidth, oldHeight, newContainerWidth, newContainerHeight)) {
            val rescaled = zoom * oldBase.width / newBase.width
            if (rescaled < MIN_ZOOM) {
                fit()
            } else {
                zoom = rescaled
                panX = oldFrame.centerX - newContainerWidth / 2f
                panY = oldFrame.centerY - newContainerHeight / 2f
                clampPan()
                refreshFrame()
            }
        } else {
            // 原来在容器正中的那个画面上的点（归一化坐标）。
            val cx = ((oldWidth / 2f - oldFrame.left) / oldFrame.width).coerceIn(0f, 1f)
            val cy = ((oldHeight / 2f - oldFrame.top) / oldFrame.height).coerceIn(0f, 1f)
            panX = (0.5f - cx) * base.width * zoom
            panY = (0.5f - cy) * base.height * zoom
            clampPan()
            refreshFrame()
        }
    }

    /** 容器的左上角没动，新的容器是原来的子集或超集（只是右边、下边伸缩）。 */
    private fun isTopLeftAnchored(oldWidth: Float, oldHeight: Float, newWidth: Float, newHeight: Float): Boolean =
        oldWidth > 0f && oldHeight > 0f &&
            ((newWidth <= oldWidth && newHeight <= oldHeight) || (newWidth >= oldWidth && newHeight >= oldHeight))

    // ------------------------------------------------------------------ 手势

    /**
     * 缩放到 [requested] 倍，并且让画面上 [anchor] 这个点（归一化坐标）落在容器的 [at] 处：两指中点下面那个点
     * 缩放前后都留在两指中点。倍数限制在 1 到 [MAX_ZOOM] 之间（输入法弹出后折算出来的倍数可能超过 6，
     * 这时只能缩小、不能再放大）。位置直接限制在范围内，不显示拖过头的部分。
     */
    fun zoomTo(requested: Float, anchor: NormPoint, at: PixelPoint) {
        if (base.isEmpty) return
        anim = null
        val z = requested.coerceIn(MIN_ZOOM, maxOf(MAX_ZOOM, zoom))
        if (z <= MIN_ZOOM) {
            fit()
            return
        }
        zoom = z
        val w = base.width * z
        val h = base.height * z
        panX = at.x + (0.5f - anchor.x) * w - containerWidth / 2f
        panY = at.y + (0.5f - anchor.y) * h - containerHeight / 2f
        clampPan()
        refreshFrame()
    }

    /**
     * 和 [zoomTo] 一样的目标，用一小段动画过去（双指按住切换倍数时用）。动画过程中 [anchor] 那个点
     * 一直在 [at]。
     */
    fun animateZoomTo(requested: Float, anchor: NormPoint, at: PixelPoint, t: Long) {
        if (base.isEmpty) return
        val z = requested.coerceIn(MIN_ZOOM, maxOf(MAX_ZOOM, zoom))
        if (z <= MIN_ZOOM) {
            animateToFit(t)
            return
        }
        val maxX = max(0f, (base.width * z - containerWidth) / 2f)
        val maxY = max(0f, (base.height * z - containerHeight) / 2f)
        val toX = (at.x + (0.5f - anchor.x) * base.width * z - containerWidth / 2f).coerceIn(-maxX, maxX)
        val toY = (at.y + (0.5f - anchor.y) * base.height * z - containerHeight / 2f).coerceIn(-maxY, maxY)
        animateTo(z, toX, toY, t, ZOOM_MS)
    }

    /**
     * 移动画面：中心挪动 (dx, dy)。超出范围的部分不会完全照搬，显示的位置打折扣；
     * 之后要调用 [settle] 让它回到边界。倍数是 1 或这个方向不能移动时，这个方向的位移不起作用。
     */
    fun panBy(dx: Float, dy: Float) {
        if (zoom <= MIN_ZOOM) return
        anim = null
        panX = if (maxPanX() > 0f) panX + dx else 0f
        panY = if (maxPanY() > 0f) panY + dy else 0f
        refreshFrame()
    }

    /** 手指抬起：拖过头的部分回到边界（带一小段动画）。没有拖过头时什么都不做。 */
    fun settle(t: Long) {
        if (zoom <= MIN_ZOOM) return
        animateTo(zoom, panX.coerceIn(-maxPanX(), maxPanX()), panY.coerceIn(-maxPanY(), maxPanY()), t, SETTLE_MS)
    }

    /** 回到适应屏幕（带一小段动画）。 */
    fun animateToFit(t: Long) = animateTo(MIN_ZOOM, 0f, 0f, t, FIT_MS)

    /** 立刻回到适应屏幕，没有动画。 */
    fun reset() = fit()

    /** 推进动画，[isAnimating] 为 true 时每帧调用一次。返回 true 表示动画还在进行或刚刚结束。 */
    fun step(t: Long): Boolean {
        val a = anim ?: return false
        if (applyAnimation(a, t)) return true
        finishAnimation()
        return true
    }

    /** 进行中的动画立刻结束，画面直接停到目标位置（新的手势接手时用）。 */
    fun finishAnimation() {
        val a = anim ?: return
        anim = null
        if (a.toZoom <= MIN_ZOOM) {
            fit()
        } else {
            zoom = a.toZoom
            frame = computeFrame(a.toX, a.toY)
        }
    }

    private fun animateTo(toZoom: Float, toX: Float, toY: Float, t: Long, duration: Float) {
        if (base.isEmpty) return
        step(t) // 进行中的动画先推进到此刻，起点取画面现在的位置
        val fromZoom = zoom
        val fromX = frame.centerX - containerWidth / 2f
        val fromY = frame.centerY - containerHeight / 2f
        if (toZoom == fromZoom && toX == fromX && toY == fromY) return
        panX = toX
        panY = toY
        anim = Animation(fromZoom, fromX, fromY, toZoom, toX, toY, t, duration)
    }

    private fun fit() {
        zoom = MIN_ZOOM
        panX = 0f
        panY = 0f
        anim = null
        frame = base
    }

    private fun clampPan() {
        panX = panX.coerceIn(-maxPanX(), maxPanX())
        panY = panY.coerceIn(-maxPanY(), maxPanY())
    }

    /** 把动画在 [t] 时刻的倍数和偏移写进 [zoom] 和 [frame]。返回动画是否还没结束。 */
    private fun applyAnimation(a: Animation, t: Long): Boolean {
        val u = ((t - a.start) / a.duration).coerceIn(0f, 1f)
        if (u >= 1f) return false
        val e = 1f - (1f - u) * (1f - u) * (1f - u)
        zoom = a.fromZoom + (a.toZoom - a.fromZoom) * e
        frame = computeFrame(a.fromX + (a.toX - a.fromX) * e, a.fromY + (a.toY - a.fromY) * e)
        return true
    }

    private class Animation(
        val fromZoom: Float,
        val fromX: Float,
        val fromY: Float,
        val toZoom: Float,
        val toX: Float,
        val toY: Float,
        val start: Long,
        val duration: Float,
    )

    /** 没有动画时，按想要的偏移算出显示的矩形。 */
    private fun refreshFrame() {
        frame = computeFrame(
            dampen(panX, maxPanX(), containerWidth),
            dampen(panY, maxPanY(), containerHeight),
        )
    }

    private fun computeFrame(offsetX: Float, offsetY: Float): PixelRect {
        val w = base.width * zoom
        val h = base.height * zoom
        val cx = containerWidth / 2f + offsetX
        val cy = containerHeight / 2f + offsetY
        return PixelRect(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    }

    /**
     * 把超出范围的部分打折：刚超出范围时位移的一半作用到画面上，拖得越远跟得越少，
     * 最多只能再拖出 [reach] 的一半（[reach] 取容器在这个方向上的尺寸）。
     */
    private fun dampen(value: Float, limit: Float, reach: Float): Float {
        if (limit <= 0f) return 0f
        val over = abs(value) - limit
        if (over <= 0f) return value
        val damped = limit + RUBBER_GAIN * over / (1f + over / reach)
        return if (value < 0f) -damped else damped
    }

    companion object {
        const val MIN_ZOOM = 1f

        /** 最大倍数。 */
        const val MAX_ZOOM = 6f

        /** 拖过头时，超出范围的位移有多大比例作用到画面上（刚超出范围时）。 */
        const val RUBBER_GAIN = 0.5f

        /** 拖过头之后松手，回到边界用的时长。 */
        const val SETTLE_MS = 220f

        /** 回到适应屏幕用的时长。 */
        const val FIT_MS = 200f

        /** 双指按住切换到放大用的时长。 */
        const val ZOOM_MS = 180f
    }
}
