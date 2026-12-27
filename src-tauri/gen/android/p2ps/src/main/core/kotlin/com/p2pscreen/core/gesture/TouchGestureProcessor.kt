package com.p2pscreen.core.gesture

import com.p2pscreen.core.geometry.CoordinateSpace
import com.p2pscreen.core.geometry.NormPoint
import com.p2pscreen.core.geometry.PixelPoint
import com.p2pscreen.core.geometry.Viewport
import com.p2pscreen.core.input.InputEvent
import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.input.ScrollPhase
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/** 触控模式。 */
enum class TouchMode {
    /** 手指位置就是鼠标位置（默认）。 */
    ABSOLUTE,

    /** 整个屏幕当触控板：手指的移动量变成鼠标的相对位移。 */
    TRACKPAD,
}

/**
 * 手势参数。带 Px 的量单位都是手机像素，由 app 按 density 换算；时间单位是毫秒。
 * 默认值取自 PROTOCOL.md 第 15 节的建议。
 */
data class GestureConfig(
    val mode: TouchMode = TouchMode.ABSOLUTE,
    /** 手指移动超过这个距离才算拖动（建议 10 dp）。 */
    val touchSlopPx: Float = 10f,
    /** 两次点按相距不超过这个距离才算连击（建议 40 dp）。 */
    val doubleTapSlopPx: Float = 40f,
    /** 按住超过这个时间算长按；在此之前抬起算点按。 */
    val tapMaxDurationMs: Long = 450,
    /** 上一次抬起到下一次按下不超过这个时间才算连击。 */
    val doubleTapIntervalMs: Long = 300,
    /** 内容是否跟随手指（手机习惯）。false 时按鼠标滚轮的方向。 */
    val naturalScroll: Boolean = true,
    /** 滚动速度倍率，1 表示手指移动多少、内容就移动多少。 */
    val scrollSpeed: Float = 1f,
    /** 抬手后是否继续惯性滚动。 */
    val inertia: Boolean = true,
    /** 触控板模式下手指位移 → 鼠标位移的倍率。 */
    val trackpadSpeed: Float = 1f,
    /**
     * 两指间距变化超过这个距离才算捏合。要比两倍的 [touchSlopPx] 小一些（建议 15 dp）：
     * 一根手指先挪 touchSlop 的两倍时，中点刚好超过拖动阈值、间距刚好超过这个值，这时算拖动不算捏合。
     */
    val pinchSlopPx: Float = 15f,
    /** 两指按下后不动超过这么久，在「适应屏幕」和「放大」之间切换。 */
    val twoFingerHoldMs: Long = 300,
    /** 放大之后双指同向拖动是移动画面；false 时（不管放没放大）仍然是滚动。 */
    val panWhenZoomed: Boolean = true,
)

/**
 * 触摸手势识别：输入是指针的按下、移动、抬起（手机像素坐标 + 毫秒时间戳），输出是 [InputEvent]。
 * 纯状态机，不依赖 Android，可以用脚本化的触摸序列做单元测试。
 *
 * 手势（与 PROTOCOL.md 第 15 节一致）：
 *
 * | 手势 | 输出 |
 * |---|---|
 * | 单指短按、无位移 | [InputEvent.Click]（左键，抬起时触发） |
 * | 快速连续点按 | 第二次 `count = 2`，第三次 `count = 3`，位置沿用第一次 |
 * | 长按（超过 [GestureConfig.tapMaxDurationMs]） | 右键按下；按住期间移动 = 右键拖动；抬起时右键松开 |
 * | 单指拖动（位移超过 [GestureConfig.touchSlopPx]） | 在按下的位置左键按下，然后移动，抬起时松开 |
 * | 双指捏合 / 张开（间距变化超过 [GestureConfig.pinchSlopPx]） | 缩放画面（[Viewport.zoomTo]），1 到 6 倍，两指中点下的点不动 |
 * | 放大后双指同向拖动 | 移动画面（[Viewport.panBy]），松手回弹到边界 |
 * | 双指按住不动（[GestureConfig.twoFingerHoldMs]） | 在「适应屏幕」和「放大」之间切换（[Hooks.onTwoFingerHold]） |
 * | 双指滑动（没放大，或设置里选了「滚动」） | [InputEvent.Scroll]（内容跟随手指），抬手后惯性滚动 |
 * | 双指轻点（没有移动） | 中键单击 |
 * | 触控板模式单指移动 | [InputEvent.RelativeMove] |
 * | 触控板模式：点一下、再按住移动 | 左键拖动 |
 *
 * 两指按下后先进入「待定」状态，先满足条件的那个手势独占这次触摸：间距变得够多就是捏合，中点挪得够远就是
 * 移动画面或滚动，按住不动够久就是切换倍数（手指一开始挪动，这个时限就重新算）。捏合和移动画面等两根手指
 * 都送来了才处理一步（[batchEnd]）。捏合过程中不再发滚轮事件，滚动过程中也不会变成捏合。
 * 双指按住切换之后剩下的手指只能继续捏合或移动画面，抬起时不算轻点。
 *
 * 坐标换算全部委托给 [CoordinateSpace]，所以留黑边、横竖屏切换、放大和平移都自动正确：点按的位置永远是
 * 「手指按下时对应的归一化坐标」。拖动时以手势开始时的位置为锚点，之后的位置 = 锚点 + 手指位移 / 画面矩形尺寸，
 * 手指滑出画面会被截断到屏幕边缘。手势进行中画面矩形变化时（旋转屏幕、键盘弹出改变布局），
 * 调用方要调用 [onSpaceChanged]：之后第一笔事件只用来重新对齐，不会让指针跳变或产生虚假的滚动。
 *
 * 时间相关的判定（长按、双指按住、惯性、回弹动画）需要在每帧调用 [tick]；是否还需要继续调用见 [needsTick]。
 */
class TouchGestureProcessor(
    private val space: CoordinateSpace,
    private val emit: (InputEvent) -> Unit,
    private val hooks: Hooks = Hooks.NONE,
    initialConfig: GestureConfig = GestureConfig(),
) {
    interface Hooks {
        /** 长按被识别出来的那一刻（用于震动反馈）。 */
        fun onLongPress() {}

        /** 双指按住切换了「适应屏幕 / 放大」（用于震动反馈）。 */
        fun onTwoFingerHold() {}

        /** 触控板模式下虚拟光标移动了（归一化坐标），界面据此画光标。 */
        fun onCursorMoved(x: Float, y: Float) {}

        companion object {
            val NONE: Hooks = object : Hooks {}
        }
    }

    var config: GestureConfig = initialConfig

    private enum class Phase {
        /** 没有手指。 */
        IDLE,

        /** 一根手指，还没分清是点按、拖动还是长按。 */
        SINGLE,

        /** 一根手指在拖动。[dragButton] 为 null 表示触控板模式下只是移动指针。 */
        DRAG,

        /** 长按后右键处于按下状态。 */
        RIGHT_HELD,

        /** 两指已按下，还没分清是轻点、按住、捏合、移动画面还是滚动。 */
        TWO_PENDING,

        /** 双指按住已经切换过倍数，手指还按着：之后只认捏合和移动画面，抬起时不算轻点。 */
        TWO_HELD,

        /** 捏合缩放中。两指同向移动时画面跟着中点走。 */
        TRANSFORM,

        /** 放大之后双指拖动画面。 */
        PAN,

        /** 两指滚动中。 */
        SCROLL,

        /** 滚动的两指中已抬起一指，等剩下的手指抬起。 */
        SCROLL_ENDING,

        /** 第一根手指落在画面之外（黑边里），这次触摸整体忽略。 */
        IGNORED,

        /** 多指手势结束后的剩余手指，全部抬起之前不再识别新手势。 */
        DRAINING,
    }

    private class Pointer(val id: Int, var downX: Float, var downY: Float, val downTime: Long) {
        var x = downX
        var y = downY

        /**
         * 坐标是否基于当前的坐标系。画面矩形变化（旋转屏幕）之后、这根手指再次上报之前，
         * 保存的还是旧坐标系里的位置。
         */
        var fresh = true
    }

    private var phase = Phase.IDLE
    private val pointers = ArrayList<Pointer>()
    private var primary: Pointer? = null

    /** 当前手势的锚点：手指按下时对应的归一化坐标，以及当时的手机像素坐标。 */
    private var anchorNorm = NormPoint.CENTER
    private var anchorX = 0f
    private var anchorY = 0f

    /** 触控板模式下，上一次计算相对位移时的位置。 */
    private var refX = 0f
    private var refY = 0f

    /** DRAG 期间按着的鼠标键；null 表示没有按键（触控板移动指针）。 */
    private var dragButton: MouseButton? = null

    private var scrollA: Pointer? = null
    private var scrollB: Pointer? = null

    /** 两指中点的基准位置：待定时是按下时的中点，之后是上一次处理过的中点。 */
    private var centroidX = 0f
    private var centroidY = 0f

    /** 待定时是中点从按下到现在挪了多远；滚动时是滚动的路径长度。 */
    private var scrollTravel = 0f
    private var scrollDownTime = 0L

    /**
     * 两指从什么时候起没再动：双指按住的时限从这里算（刚按下时是第二根手指按下的时间）。
     * 手指挪出抖动的范围就重新算，慢慢捏合、慢慢拖动的人不会在半路被切换倍数。
     */
    private var stillSince = 0L
    private var stillAX = 0f
    private var stillAY = 0f
    private var stillBX = 0f
    private var stillBY = 0f

    /** 自上一次触摸上报结束以来，两根手指各自有没有上报过移动（见 [batchEnd]）。 */
    private var reportedA = false
    private var reportedB = false
    private var scrollFirstUpTime = 0L
    private var scrollEmitted = false
    private var scrollTapNorm = NormPoint.CENTER
    private val velocity = VelocityTracker()

    /** 捏合的起算点：两指的间距和当时的倍数、中点下面那个画面上的点（归一化坐标）。 */
    private var baseSpread = 0f
    private var pinchBaseZoom = 1f
    private var pinchAnchor = NormPoint.CENTER

    /** 两指的坐标是否可以直接拿来比较（画面矩形变化后要等两指都重新上报）。 */
    private var scrollBaselineValid = true

    /** 两指刚按下（或上一次重新对齐）时各自的位置，用来看每根手指各挪了多少。 */
    private var pairAX = 0f
    private var pairAY = 0f
    private var pairBX = 0f
    private var pairBY = 0f

    /** 只有一根手指在动的情况从什么时候开始；-1 表示不是这种情况。 */
    private var soloSince = -1L

    /** 这次双指按住切换的是「回到适应屏幕」（动画期间画面不算放大）。 */
    private var holdToFitting = false

    private var lastTapTime = 0L
    private var lastTapNorm = NormPoint.CENTER
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var lastTapCount = 0

    /** 这次按下紧接着上一次点按，可能是连击或「点一下再拖动」。 */
    private var tapChainPossible = false

    /** 最近一次事件的时间戳，没有新时间戳可用的场合（取消）用它。 */
    private var lastTime = 0L

    /** 触控板模式的虚拟光标位置（归一化）。 */
    var cursor = NormPoint.CENTER
        private set

    /** 最近一次绝对指针位置（归一化），用于「锁定左键」等功能。 */
    var lastPointerNorm = NormPoint.CENTER
        private set

    /**
     * 双指按住切换到「放大」时用的倍数：上一次捏合到的倍数，没捏合过就是 [DEFAULT_HOLD_ZOOM]。
     * 每次捏合或按住切换结束时更新。
     */
    var lastZoom: Float = DEFAULT_HOLD_ZOOM
        set(value) {
            field = value.coerceIn(Viewport.MIN_ZOOM, Viewport.MAX_ZOOM)
        }

    private var fling: Fling? = null

    /**
     * 「锁定左键」打开时左键已经被按住，单指手势只移动指针，不再产生点击、长按和中键，
     * 否则一次点按里的松开会把锁定的左键放掉。由上层（[com.p2pscreen.core.input.InputPipeline]）维护。
     */
    var leftLocked: Boolean = false

    /** 是否按着一个鼠标键（左键拖动或长按右键）。 */
    val pressedButton: MouseButton? get() = when (phase) {
        Phase.DRAG, Phase.RIGHT_HELD -> dragButton
        else -> null
    }

    val isBusy: Boolean get() = phase != Phase.IDLE || fling != null

    /** 捏合已经被认出来（单元测试用）。 */
    internal val isTransforming: Boolean get() = phase == Phase.TRANSFORM

    /**
     * 为 true 时调用方需要在后续每一帧调用 [tick]（等待长按或双指按住的超时、惯性滚动、
     * 拖过头之后的回弹动画）。
     */
    val needsTick: Boolean
        get() = phase == Phase.SINGLE || phase == Phase.TWO_PENDING || fling != null || space.viewport.isAnimating

    // ------------------------------------------------------------------ 输入

    /** 一根新的手指按下。[id] 必须在一次按下到抬起之间保持唯一，不同次按下不能复用。 */
    fun pointerDown(id: Int, x: Float, y: Float, t: Long) {
        lastTime = t
        advance(t)
        fling = null // 新的触摸立即终止惯性
        val p = Pointer(id, x, y, t)
        pointers += p
        when (phase) {
            Phase.IDLE -> if (startAllowed(x, y)) beginSingle(p) else phase = Phase.IGNORED
            // 第二根手指：里面的 releaseDrag 负责松开拖动中的左键或长按的右键。
            Phase.SINGLE, Phase.DRAG, Phase.RIGHT_HELD -> startTwoFinger()
            else -> Unit
        }
    }

    fun pointerMove(id: Int, x: Float, y: Float, t: Long) {
        val p = pointers.firstOrNull { it.id == id } ?: return
        p.x = x
        p.y = y
        val wasStale = !p.fresh
        p.fresh = true
        lastTime = t
        advance(t)
        if (wasStale && realign(p)) return
        when (phase) {
            Phase.SINGLE -> if (hypot(x - p.downX, y - p.downY) > config.touchSlopPx) beginDrag(p)
            Phase.DRAG, Phase.RIGHT_HELD -> if (p === primary) dragTo(p)
            Phase.TWO_PENDING, Phase.TWO_HELD -> if (p === scrollA || p === scrollB) {
                markReported(p)
                decideTwoFinger(t)
            }
            Phase.TRANSFORM, Phase.PAN -> if (p === scrollA || p === scrollB) markReported(p)
            Phase.SCROLL -> if (p === scrollA || p === scrollB) scrollStep(t)
            else -> Unit
        }
    }

    fun pointerUp(id: Int, x: Float, y: Float, t: Long) {
        val index = pointers.indexOfFirst { it.id == id }
        if (index < 0) return
        val p = pointers[index]
        p.x = x
        p.y = y
        lastTime = t
        advance(t)
        if (!p.fresh) realign(p)
        // 抬起之前把还没算的移动算上（正常情况下这次触摸上报已经结束过了，这里什么都不做）。
        batchEnd(t)
        pointers.removeAt(index)
        when (phase) {
            Phase.SINGLE -> if (p === primary) finishTap(t)
            Phase.DRAG -> if (p === primary) {
                releaseDrag()
                toIdle()
            }
            Phase.RIGHT_HELD -> if (p === primary) {
                emit(InputEvent.ButtonUp(MouseButton.RIGHT))
                toIdle()
            }
            Phase.TWO_PENDING -> if (p === scrollA || p === scrollB) {
                scrollFirstUpTime = t
                phase = Phase.SCROLL_ENDING
                if (pointers.isEmpty()) finishScroll(t)
            }
            Phase.TWO_HELD -> if (p === scrollA || p === scrollB) {
                phase = Phase.DRAINING
                if (pointers.isEmpty()) toIdle()
            }
            Phase.TRANSFORM, Phase.PAN -> if (p === scrollA || p === scrollB) {
                if (phase == Phase.PAN) space.viewport.settle(t)
                rememberZoom()
                // 剩下的那根手指不再做任何事，免得抬起时变成一次点按。
                phase = Phase.DRAINING
                if (pointers.isEmpty()) toIdle()
            }
            Phase.SCROLL -> if (p === scrollA || p === scrollB) {
                scrollFirstUpTime = t
                if (scrollEmitted) emit(InputEvent.Scroll(0f, 0f, ScrollPhase.END))
                phase = Phase.SCROLL_ENDING
                if (pointers.isEmpty()) finishScroll(t)
            }
            Phase.SCROLL_ENDING -> if (pointers.isEmpty()) finishScroll(t)
            Phase.IGNORED, Phase.DRAINING -> if (pointers.isEmpty()) toIdle()
            else -> Unit
        }
    }

    /**
     * 一次触摸上报处理完了：View 把一个 MotionEvent 里的指针都送来之后调用。
     * 同一个上报里两根手指是先后送来的，第一根送来的时候另一根的还是上一次的位置，这时算出来的间距和
     * 中点都偏了半步。所以捏合（认出捏合时的锚点、之后的每一步）和移动画面都在这里走一步，
     * 待定时「是捏合」的判定也留到这里。不调用它，捏合和移动画面不会推进。
     */
    fun batchEnd(t: Long) {
        if (!reportedA && !reportedB) return
        // 这次上报结束了：两根手指现在记着的位置就是它们此刻的位置。
        reportedA = true
        reportedB = true
        try {
            when (phase) {
                Phase.TWO_PENDING, Phase.TWO_HELD -> decideTwoFinger(t)
                Phase.TRANSFORM -> transformStep()
                Phase.PAN -> panStep()
                else -> Unit
            }
        } finally {
            reportedA = false
            reportedB = false
        }
    }

    private fun markReported(p: Pointer) {
        if (p === scrollA) reportedA = true else reportedB = true
    }

    /** 系统取消了这次触摸序列（ACTION_CANCEL、窗口失焦等）：按着的键全部松开。 */
    fun cancel() {
        if (phase == Phase.DRAG) releaseDrag()
        if (phase == Phase.RIGHT_HELD) emit(InputEvent.ButtonUp(MouseButton.RIGHT))
        if (phase == Phase.PAN) space.viewport.settle(lastTime)
        pointers.clear()
        fling = null
        toIdle()
    }

    /**
     * 连接断开等：丢弃全部状态，不发任何事件。画面停在现在的倍数和位置；拖过头的那部分回到边界，
     * 进行中的切换倍数动画直接到头，免得下一次触摸时才突然跳过去。
     */
    fun reset() {
        pointers.clear()
        fling = null
        if (phase == Phase.PAN) space.viewport.settle(lastTime)
        space.viewport.finishAnimation()
        toIdle()
        lastTapCount = 0
        leftLocked = false
        velocity.reset()
    }

    /**
     * 画面矩形变了（旋转屏幕、视频尺寸变化、切换适配方式、键盘弹出改变布局）。调用方在新矩形生效之后调用。
     * 手指还按着时进行中的手势不会被打断：之后每根手指的第一笔事件只用来重新对齐。
     * 放大之后，触控板模式的虚拟光标如果落在刚被挤出屏幕的位置，挪回看得见的范围。
     */
    fun onSpaceChanged() {
        for (p in pointers) p.fresh = false
        scrollBaselineValid = false
        confineCursor()
    }

    /**
     * 画面矩形变化后，[p] 在新坐标系里的第一笔事件：把锚点挪到手指现在的位置。
     * 还没开始的点按以手指现在的位置为准；拖动以最近一次发给电脑的指针位置为准，指针不跳。
     *
     * @return true 表示这一笔事件已经消化掉，调用方不必再处理
     */
    private fun realign(p: Pointer): Boolean {
        when (phase) {
            Phase.SINGLE -> if (p === primary) {
                p.downX = p.x
                p.downY = p.y
                anchorX = p.x
                anchorY = p.y
                anchorNorm = space.normalized(p.x, p.y)
                refX = p.x
                refY = p.y
                return true
            }
            Phase.DRAG, Phase.RIGHT_HELD -> if (p === primary) {
                anchorX = p.x
                anchorY = p.y
                anchorNorm = lastPointerNorm
                refX = p.x
                refY = p.y
                return true
            }
            else -> Unit
        }
        return false
    }

    /** 每帧调用一次（[needsTick] 为 true 时）。返回是否还需要继续调用。 */
    fun tick(t: Long): Boolean {
        advance(t)
        val f = fling
        if (f != null) {
            val step = f.step(t)
            if (step != null) emit(step)
            if (f.isFinished) fling = null
        }
        if (space.viewport.step(t)) confineCursor()
        return needsTick
    }

    /**
     * 指针没有按下时的移动（外接鼠标的悬停）。只更新「最近一次指针位置」并触发一次绝对移动，
     * 让电脑上的鼠标跟着走；不改变任何手势状态。
     */
    fun hoverTo(x: Float, y: Float) {
        if (phase != Phase.IDLE && phase != Phase.DRAINING) return
        if (config.mode != TouchMode.ABSOLUTE || !space.isValid || !space.hitsVideo(x, y, 0f)) return
        val n = space.normalized(x, y)
        lastPointerNorm = n
        emit(InputEvent.Move(n.x, n.y))
    }

    /** 直接设置虚拟光标位置（触控板模式）。 */
    fun setCursor(x: Float, y: Float) {
        cursor = NormPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
        hooks.onCursorMoved(cursor.x, cursor.y)
    }

    // ------------------------------------------------------------------ 状态迁移

    private fun startAllowed(x: Float, y: Float): Boolean =
        space.isValid && (config.mode == TouchMode.TRACKPAD || space.hitsVideo(x, y, config.touchSlopPx))

    private fun beginSingle(p: Pointer) {
        primary = p
        anchorX = p.downX
        anchorY = p.downY
        anchorNorm = space.normalized(p.downX, p.downY)
        refX = p.downX
        refY = p.downY
        tapChainPossible = lastTapCount > 0 &&
            p.downTime - lastTapTime <= config.doubleTapIntervalMs &&
            hypot(p.downX - lastTapX, p.downY - lastTapY) <= config.doubleTapSlopPx
        phase = Phase.SINGLE
    }

    private fun beginDrag(p: Pointer) {
        if (config.mode == TouchMode.ABSOLUTE) {
            // 按下的位置就是鼠标按下的位置（左键已锁定时只是移动指针）。
            dragButton = if (leftLocked) null else MouseButton.LEFT
            phase = Phase.DRAG
            if (!leftLocked) emit(InputEvent.ButtonDown(MouseButton.LEFT, anchorNorm.x, anchorNorm.y))
        } else {
            // 触控板模式：紧接在一次点按之后的按住拖动 = 左键拖动；否则只是移动指针。
            dragButton = null
            if (tapChainPossible && !leftLocked) {
                dragButton = MouseButton.LEFT
                emit(InputEvent.ButtonDown(MouseButton.LEFT, cursor.x, cursor.y))
            }
            phase = Phase.DRAG
        }
        dragTo(p)
    }

    private fun dragTo(p: Pointer) {
        if (config.mode == TouchMode.ABSOLUTE) {
            // 锚点 + 手指位移换算成归一化坐标；不做截断的线性换算，滑出画面才截断到边缘。
            val n = NormPoint(
                (anchorNorm.x + (p.x - anchorX) / space.frame.width).coerceIn(0f, 1f),
                (anchorNorm.y + (p.y - anchorY) / space.frame.height).coerceIn(0f, 1f),
            )
            lastPointerNorm = n
            emit(InputEvent.Move(n.x, n.y))
        } else {
            relativeMove(p)
        }
    }

    private fun relativeMove(p: Pointer) {
        val dxPx = p.x - refX
        val dyPx = p.y - refY
        refX = p.x
        refY = p.y
        if (dxPx == 0f && dyPx == 0f) return
        val speed = config.trackpadSpeed
        val frame = space.frame
        val bounds = visibleBounds()
        // 手指在屏幕上挪多少，光标就在屏幕上挪多少（乘 trackpadSpeed）。
        val wantX = cursor.x + dxPx / frame.width * speed
        val wantY = cursor.y + dyPx / frame.height * speed
        val nextX = wantX.coerceIn(bounds[0], bounds[2])
        val nextY = wantY.coerceIn(bounds[1], bounds[3])
        // 光标被画面的可视边缘挡住的那部分位移不再发给电脑；电脑屏幕的边缘照旧（位移全部发出去）。
        val movedX = if (bounds[2] < 1f && wantX > bounds[2] || bounds[0] > 0f && wantX < bounds[0]) {
            (nextX - cursor.x) * frame.width / speed
        } else {
            dxPx
        }
        val movedY = if (bounds[3] < 1f && wantY > bounds[3] || bounds[1] > 0f && wantY < bounds[1]) {
            (nextY - cursor.y) * frame.height / speed
        } else {
            dyPx
        }
        cursor = NormPoint(nextX, nextY)
        hooks.onCursorMoved(cursor.x, cursor.y)
        emit(InputEvent.RelativeMove(movedX * space.pointsPerPixelX * speed, movedY * space.pointsPerPixelY * speed))
    }

    /**
     * 放大之后光标能到达的范围（归一化坐标 x0, y0, x1, y1）：画面被挪动后露出容器边缘的那些方向上，
     * 边缘就是界限，看不见的地方点不到。没有放大时是整块屏幕。
     */
    private fun visibleBounds(): FloatArray {
        val frame = space.frame
        val visible = space.visible
        if (frame.isEmpty || visible.isEmpty) return floatArrayOf(0f, 0f, 1f, 1f)
        return floatArrayOf(
            if (visible.left > frame.left) (visible.left - frame.left) / frame.width else 0f,
            if (visible.top > frame.top) (visible.top - frame.top) / frame.height else 0f,
            if (visible.right < frame.right) (visible.right - frame.left) / frame.width else 1f,
            if (visible.bottom < frame.bottom) (visible.bottom - frame.top) / frame.height else 1f,
        )
    }

    /** 把虚拟光标挪回看得见的范围（画面缩放、平移或布局变化之后）。 */
    private fun confineCursor() {
        val b = visibleBounds()
        if (cursor.x < b[0] || cursor.x > b[2] || cursor.y < b[1] || cursor.y > b[3]) {
            setCursor(cursor.x.coerceIn(b[0], b[2]), cursor.y.coerceIn(b[1], b[3]))
        }
    }

    private fun releaseDrag() {
        dragButton?.let { emit(InputEvent.ButtonUp(it)) }
        dragButton = null
    }

    private fun toIdle() {
        primary = null
        dragButton = null
        scrollA = null
        scrollB = null
        phase = Phase.IDLE
    }

    /** 手指按住超过点按时限：右键按下。 */
    private fun fireLongPress() {
        val x: Float
        val y: Float
        if (config.mode == TouchMode.ABSOLUTE) {
            x = anchorNorm.x
            y = anchorNorm.y
        } else {
            x = cursor.x
            y = cursor.y
        }
        dragButton = MouseButton.RIGHT
        phase = Phase.RIGHT_HELD
        hooks.onLongPress()
        emit(InputEvent.ButtonDown(MouseButton.RIGHT, x, y))
    }

    private fun finishTap(t: Long) {
        val p = primary ?: return
        if (leftLocked) {
            if (config.mode == TouchMode.ABSOLUTE) emit(InputEvent.Move(anchorNorm.x, anchorNorm.y))
            toIdle()
            return
        }
        val count = if (tapChainPossible) minOf(lastTapCount + 1, MAX_CLICK_COUNT) else 1
        val nx: Float
        val ny: Float
        if (config.mode == TouchMode.ABSOLUTE && count == 1) {
            nx = anchorNorm.x
            ny = anchorNorm.y
        } else if (config.mode == TouchMode.ABSOLUTE) {
            // 连击沿用第一次的位置，保证两次点在同一个点上。
            nx = lastTapNorm.x
            ny = lastTapNorm.y
        } else {
            nx = cursor.x
            ny = cursor.y
        }
        emit(InputEvent.Click(MouseButton.LEFT, nx, ny, count))
        if (count == 1) {
            lastTapNorm = NormPoint(nx, ny)
            lastTapX = p.downX
            lastTapY = p.downY
        }
        lastTapTime = t
        lastTapCount = count
        toIdle()
    }

    // ------------------------------------------------------------------ 两指手势

    /** 第二根手指按下：先待定，看之后是捏合、移动画面、滚动、轻点还是按住。 */
    private fun startTwoFinger() {
        releaseDrag()
        val a = primary ?: pointers.first()
        val b = pointers.last()
        scrollA = a
        scrollB = b
        centroidX = (a.x + b.x) / 2f
        centroidY = (a.y + b.y) / 2f
        baseSpread = hypot(a.x - b.x, a.y - b.y)
        pairAX = a.x
        pairAY = a.y
        pairBX = b.x
        pairBY = b.y
        soloSince = -1L
        scrollTravel = 0f
        scrollBaselineValid = true
        scrollDownTime = a.downTime
        stillSince = b.downTime
        stillAX = a.x
        stillAY = a.y
        stillBX = b.x
        stillBY = b.y
        reportedA = false
        reportedB = false
        scrollEmitted = false
        holdToFitting = false
        scrollTapNorm = if (config.mode == TouchMode.ABSOLUTE) space.normalized(a.downX, a.downY) else cursor
        velocity.reset()
        primary = null
        dragButton = null
        phase = Phase.TWO_PENDING
    }

    /** 待定时每次触摸上报之后：看哪个条件先满足。 */
    private fun decideTwoFinger(t: Long) {
        val a = scrollA ?: return
        val b = scrollB ?: return
        // 画面矩形变化后要等两根手指都在新坐标系里上报过，间距和中点才有意义。
        if (!a.fresh || !b.fresh) return
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        if (!scrollBaselineValid) {
            centroidX = cx
            centroidY = cy
            baseSpread = hypot(a.x - b.x, a.y - b.y)
            pairAX = a.x
            pairAY = a.y
            pairBX = b.x
            pairBY = b.y
            soloSince = -1L
            scrollBaselineValid = true
            return
        }
        // 慢慢张开、慢慢拖：还没到阈值，但手指在动，不算「按住不动」。
        restill(a, b, t)
        val spread = hypot(a.x - b.x, a.y - b.y)
        val spreadChange = abs(spread - baseSpread)
        val dx = cx - centroidX
        val dy = cy - centroidY
        val travel = hypot(dx, dy)
        scrollTravel = travel
        val pinching = spreadChange > config.pinchSlopPx
        val dragging = travel > config.touchSlopPx
        if (!pinching && !dragging) return
        // 只有一根手指在动、而且它的移动既像拖动又像捏合（间距也变了足够多）：可能只是它先动、另一根马上跟上来
        // （两指一起拖），也可能另一根按着不动（捏合）。这时分不清，先等一小会儿；另一根跟上来之后再按两根手指
        // 的位置判定。间距没怎么变的移动不像是捏合，不用等。
        val aMoving = hypot(a.x - pairAX, a.y - pairAY) > config.touchSlopPx / 2f
        val bMoving = hypot(b.x - pairBX, b.y - pairBY) > config.touchSlopPx / 2f
        if (aMoving != bMoving && pinching) {
            if (soloSince < 0L) soloSince = t
            if (t - soloSince < SOLO_GRACE_MS) return
        }
        // 两个条件都满足时看哪一个超得多，超得一样多算拖动：只有一根手指先动的时候，间距变多少、中点只变一半，
        // 分不清是想捏合还是想拖动两根手指一起走，这种情况按拖动算，免得双指滑动被当成捏合而滚不动。
        val pinchWins = pinching && (!dragging || spreadChange / config.pinchSlopPx > travel / config.touchSlopPx)
        // 双指按住刚切回「适应屏幕」：动画还在走，但已经不算放大，之后的手指移动不移动画面。
        val zoomed = !holdToFitting && space.viewport.targetZoom > Viewport.MIN_ZOOM
        when {
            // 先别定：这次上报里另一根手指还没送来，它跟上来之后可能其实是两指一起拖。上报结束时再判一次。
            pinchWins && !(reportedA && reportedB) -> Unit
            pinchWins -> beginTransform(spread, cx, cy)
            config.panWhenZoomed && zoomed -> {
                // 双指按住刚切换到放大、动画还没走完：直接停到目标倍数，从那里开始移动。
                space.viewport.finishAnimation()
                phase = Phase.PAN
                panStep()
            }
            // 按住切换之后剩下的手指：不滚动，等抬起。
            phase == Phase.TWO_HELD -> phase = Phase.DRAINING
            else -> {
                beginScroll(dx, dy, t)
                centroidX = cx
                centroidY = cy
            }
        }
    }

    private fun beginScroll(dxPx: Float, dyPx: Float, t: Long) {
        phase = Phase.SCROLL
        scrollEmitted = true
        // 内容跟随手指：手指往下滑，位移为正，内容向下移动。
        val sign = if (config.naturalScroll) 1f else -1f
        val dx = sign * dxPx * space.pointsPerPixelX * config.scrollSpeed
        val dy = sign * dyPx * space.pointsPerPixelY * config.scrollSpeed
        velocity.add(t, dx, dy)
        // 从两指按下到现在的那一段位移一起发出去，内容跟上手指。
        emit(InputEvent.Scroll(dx, dy, ScrollPhase.BEGIN))
    }

    private fun scrollStep(t: Long) {
        val a = scrollA ?: return
        val b = scrollB ?: return
        // 画面矩形变化后要等两根手指都在新坐标系里上报过，质心才有意义。
        if (!a.fresh || !b.fresh) return
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        if (!scrollBaselineValid) {
            centroidX = cx
            centroidY = cy
            scrollBaselineValid = true
            return
        }
        val dxPx = cx - centroidX
        val dyPx = cy - centroidY
        centroidX = cx
        centroidY = cy
        scrollTravel += hypot(dxPx, dyPx)
        // 内容跟随手指：手指往下滑，位移为正，内容向下移动。
        val sign = if (config.naturalScroll) 1f else -1f
        val dx = sign * dxPx * space.pointsPerPixelX * config.scrollSpeed
        val dy = sign * dyPx * space.pointsPerPixelY * config.scrollSpeed
        velocity.add(t, dx, dy)
        emit(InputEvent.Scroll(dx, dy, ScrollPhase.CHANGE))
    }

    private fun finishScroll(t: Long) {
        // 两指几乎同时抬起才算一次完整的滚动；先抬一指再抬另一指没有惯性。
        val together = t - scrollFirstUpTime <= SIMULTANEOUS_UP_MS
        val travel = scrollTravel
        val tapNorm = scrollTapNorm
        val downTime = scrollDownTime
        toIdle()
        if (!together) return
        if (!leftLocked && travel < config.touchSlopPx && t - downTime < config.tapMaxDurationMs) {
            // 双指轻点：中键。
            emit(InputEvent.Click(MouseButton.MIDDLE, tapNorm.x, tapNorm.y))
            return
        }
        if (!config.inertia) return
        val vx = velocity.velocityX(t)
        val vy = velocity.velocityY(t)
        val speed = hypot(vx, vy)
        if (speed < FLING_MIN_SPEED) return
        val capped = minOf(speed, FLING_MAX_SPEED)
        fling = Fling(vx * capped / speed, vy * capped / speed, t)
    }

    /** 任一根手指挪出了抖动的范围（拖动阈值的三分之一）：双指按住的时限从现在重新算。 */
    private fun restill(a: Pointer, b: Pointer, t: Long) {
        val jitter = config.touchSlopPx / 3f
        if (hypot(a.x - stillAX, a.y - stillAY) <= jitter && hypot(b.x - stillBX, b.y - stillBY) <= jitter) return
        stillSince = t
        stillAX = a.x
        stillAY = a.y
        stillBX = b.x
        stillBY = b.y
    }

    /** 开始捏合：以两指现在的间距和倍数起算，中点下面那个画面上的点作为不动的锚点。 */
    private fun beginTransform(spread: Float, cx: Float, cy: Float) {
        // 双指按住刚切换过倍数、动画还没走完：直接停到目标倍数，从那里起算。
        space.viewport.finishAnimation()
        rebaseTransform(spread, cx, cy)
        phase = Phase.TRANSFORM
    }

    /** 捏合改成从两指现在的位置起算：以现在的倍数为准，中点下面那个画面上的点作为不动的锚点。 */
    private fun rebaseTransform(spread: Float, cx: Float, cy: Float) {
        pinchBaseZoom = space.viewport.zoom
        pinchAnchor = space.normalized(cx, cy)
        baseSpread = spread
        scrollBaselineValid = true
    }

    private fun transformStep() {
        val a = scrollA ?: return
        val b = scrollB ?: return
        if (!a.fresh || !b.fresh) return
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        val spread = hypot(a.x - b.x, a.y - b.y)
        if (!scrollBaselineValid) {
            beginTransform(spread, cx, cy)
            return
        }
        if (baseSpread < config.touchSlopPx) {
            // 两指几乎叠在一起：等分开一点再起算，不然倍数会一下子跳很多。
            if (spread < config.touchSlopPx) return
            beginTransform(spread, cx, cy)
            return
        }
        // 倍数 = 起算时的倍数 × 间距的比例；两指中点下面那个点跟着中点走。
        space.viewport.zoomTo(pinchBaseZoom * spread / baseSpread, pinchAnchor, PixelPoint(cx, cy))
        confineCursor()
    }

    private fun panStep() {
        val a = scrollA ?: return
        val b = scrollB ?: return
        if (!a.fresh || !b.fresh) return
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        if (!scrollBaselineValid) {
            centroidX = cx
            centroidY = cy
            scrollBaselineValid = true
            return
        }
        space.viewport.panBy(cx - centroidX, cy - centroidY)
        centroidX = cx
        centroidY = cy
        // 画面从光标底下挪走时光标跟着被拉到看得见的边缘：拖动的过程中和松手之后，光标都不会停在屏幕外面。
        confineCursor()
    }

    /** 双指按住了 [GestureConfig.twoFingerHoldMs] 没有被认成别的手势：切换「适应屏幕 / 放大」。 */
    private fun fireTwoFingerHold(t: Long) {
        val a = scrollA ?: return
        val b = scrollB ?: return
        val cx = (a.x + b.x) / 2f
        val cy = (a.y + b.y) / 2f
        val vp = space.viewport
        holdToFitting = vp.isZoomed
        if (vp.isZoomed) {
            vp.animateToFit(t)
        } else {
            // 以两指中点为中心放大到上一次的倍数。
            vp.animateZoomTo(lastZoom, space.normalized(cx, cy), PixelPoint(cx, cy), t)
        }
        hooks.onTwoFingerHold()
        rebaseTransform(hypot(a.x - b.x, a.y - b.y), cx, cy)
        // 之后只认捏合和移动画面，抬起时不算轻点。
        phase = Phase.TWO_HELD
        confineCursor()
    }

    private fun rememberZoom() {
        val z = space.viewport.zoom
        if (z > Viewport.MIN_ZOOM) lastZoom = z
    }

    private fun advance(t: Long) {
        val p = primary
        if (phase == Phase.SINGLE && !leftLocked && p != null && t - p.downTime >= config.tapMaxDurationMs) {
            fireLongPress()
        }
        if (phase == Phase.TWO_PENDING && t - stillSince >= config.twoFingerHoldMs) {
            fireTwoFingerHold(t)
        }
    }

    // ------------------------------------------------------------------ 惯性与速度

    /** 用最近约 100 ms 的位移估算速度（点 / 毫秒）。 */
    private class VelocityTracker {
        private class Sample(val t: Long, val x: Float, val y: Float)

        private val samples = ArrayList<Sample>()
        private var cumX = 0f
        private var cumY = 0f

        fun reset() {
            samples.clear()
            cumX = 0f
            cumY = 0f
        }

        fun add(t: Long, dx: Float, dy: Float) {
            cumX += dx
            cumY += dy
            samples += Sample(t, cumX, cumY)
            if (samples.size > MAX_SAMPLES) samples.removeAt(0)
        }

        /** [t] 时刻的速度；最近一个窗口内没有移动则为 0。 */
        fun velocityX(t: Long): Float = velocity(t).first

        fun velocityY(t: Long): Float = velocity(t).second

        private fun velocity(t: Long): Pair<Float, Float> {
            if (samples.size < 2) return 0f to 0f
            val last = samples.last()
            val windowStart = t - WINDOW_MS
            if (last.t < windowStart) return 0f to 0f
            var i = samples.size - 1
            while (i > 0 && samples[i - 1].t >= windowStart) i--
            val anchor = samples[i]
            val dt = t - anchor.t
            if (dt <= 0) return 0f to 0f
            return (last.x - anchor.x) / dt to (last.y - anchor.y) / dt
        }

        companion object {
            const val WINDOW_MS = 100L
            const val MAX_SAMPLES = 64
        }
    }

    /** 惯性滚动：速度按指数衰减，每一帧产出一段位移。 */
    private class Fling(var vx: Float, var vy: Float, private var lastT: Long) {
        var isFinished = false
            private set

        fun step(t: Long): InputEvent.Scroll? {
            if (isFinished) return null
            val dt = (t - lastT).coerceIn(0L, MAX_STEP_MS).toFloat()
            lastT = t
            val dx = vx * dt
            val dy = vy * dt
            val decay = exp(-dt / TAU_MS)
            vx *= decay
            vy *= decay
            if (hypot(vx, vy) < STOP_SPEED) isFinished = true
            if (dx == 0f && dy == 0f) return null
            return InputEvent.Scroll(dx, dy, ScrollPhase.MOMENTUM)
        }
    }

    companion object {
        /** 协议里 count 的上限。 */
        const val MAX_CLICK_COUNT = 3

        /** 两指抬起相隔不超过这个时间算「同时抬起」，才触发惯性。 */
        const val SIMULTANEOUS_UP_MS = 80L

        /** 低于这个速度（点 / 毫秒）不产生惯性。 */
        const val FLING_MIN_SPEED = 0.15f

        /** 惯性的最大起始速度（点 / 毫秒）。 */
        const val FLING_MAX_SPEED = 6f

        /** 低于这个速度（点 / 毫秒）惯性结束。 */
        const val STOP_SPEED = 0.04f

        /** 速度衰减的时间常数：每过这么久速度降到 1/e。 */
        const val TAU_MS = 260f

        /** 单帧最长按 64 ms 计，避免卡顿后一次滚动太多。 */
        const val MAX_STEP_MS = 64L

        /** 没有捏合过的时候，双指按住切换到放大用的倍数。 */
        const val DEFAULT_HOLD_ZOOM = 2f

        /**
         * 两指按下后只有一根手指在动、分不清是捏合还是要两指一起拖时，先等这么久看另一根会不会跟上来。
         * 事件里两根手指总是先后上报的，不等的话两指一起拖动会被当成捏合。
         */
        const val SOLO_GRACE_MS = 50L
    }
}
