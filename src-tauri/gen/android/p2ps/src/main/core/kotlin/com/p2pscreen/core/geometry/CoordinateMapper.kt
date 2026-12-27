package com.p2pscreen.core.geometry

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * 手势逻辑需要的全部坐标换算。
 *
 * 实现必须保证：视频帧矩形（去掉黑边之后的显示区域）是 [frame]；触摸坐标用 [normalized] 换算成
 * 相对于「当前被采集显示器完整画面」的归一化坐标；[pointsPerPixelX] / [pointsPerPixelY] 是
 * 手机像素 → 电脑屏幕「点」的比例（PROTOCOL.md 第 10 节：`点位移 = 手机像素位移 × (display.width / rect.width)`）。
 */
interface CoordinateSpace {
    /** 视频尺寸已知（至少收到过一帧）。 */
    val isValid: Boolean

    /**
     * 视频显示矩形，单位手机像素：缩放和平移之后完整的画面，包括放大后露出容器之外的部分。
     * 下面所有的换算都以它为准，所以缩放、平移之后的点按自然落在正确的位置。
     */
    val frame: PixelRect

    /** 画面的缩放和平移状态。 */
    val viewport: Viewport

    /** [frame] 落在容器里的部分（屏幕上看得见的画面）。 */
    val visible: PixelRect

    val pointsPerPixelX: Float
    val pointsPerPixelY: Float

    /** 触摸点 (x, y) 是否落在视频上；允许超出边缘 [tolerancePx]（容忍手指点在边缘外一点）。 */
    fun hitsVideo(x: Float, y: Float, tolerancePx: Float): Boolean

    /** 手机像素 → 归一化坐标，截断到 [0, 1]。 */
    fun normalized(x: Float, y: Float): NormPoint

    /** 归一化坐标 → 手机像素。 */
    fun pixels(n: NormPoint): PixelPoint
}

/**
 * 一块画面（远程桌面视频）的坐标换算器。界面在容器尺寸、视频尺寸或宿主显示器信息变化时调用对应的 set 方法，
 * 然后读取 [frame] 和 [layoutFrame] 来摆放渲染控件。
 */
class CoordinateMapper : CoordinateSpace {
    /** 收到的视频尺寸；第一帧到来前是 [VideoSize.UNKNOWN]。 */
    var video: VideoSize = VideoSize.UNKNOWN
        set(value) {
            if (value != field) {
                field = value
                relayout()
            }
        }

    var fitMode: FitMode = FitMode.FIT
        set(value) {
            if (value != field) {
                field = value
                relayout()
            }
        }

    /** 宿主当前显示器的尺寸（点），来自 `paired.host.display`；0 表示未知。 */
    var hostDisplayWidth: Int = 0
    var hostDisplayHeight: Int = 0

    private var containerWidth = 0
    private var containerHeight = 0

    override val viewport: Viewport = Viewport()

    /** 「适应屏幕」时的画面矩形（倍数 1，没有平移）。 */
    val baseFrame: PixelRect get() = viewport.base

    override val frame: PixelRect get() = viewport.frame

    override val visible: PixelRect get() = viewport.visible

    /**
     * 渲染控件摆放到这个矩形上（容器坐标，可能比容器大、坐标可能为负），视频保持宽高比铺满它。
     * 它不随缩放和平移变化，缩放和平移只改控件的缩放和位移（见 [layoutScale]），不会重新分配视频缓冲。
     */
    var layoutFrame: PixelRect = PixelRect.EMPTY
        private set

    /**
     * [layoutFrame] 是「适应屏幕」那块画面的多少倍：放大之后画面仍然用视频原始的分辨率渲染，不超过视频分辨率，
     * 总像素不超过 1920 × 1080。控件现在的显示矩形 = [layoutFrame] 以容器中心为中心缩放
     * （画面显示矩形 ÷ [layoutFrame]）。
     */
    var layoutScale: Float = 1f
        private set

    override val isValid: Boolean get() = video.isKnown && !frame.isEmpty

    private val hostWidth: Float
        get() = if (hostDisplayWidth > 0) hostDisplayWidth.toFloat() else DEFAULT_HOST_WIDTH

    private val hostHeight: Float
        get() = if (hostDisplayHeight > 0) hostDisplayHeight.toFloat() else DEFAULT_HOST_HEIGHT

    override val pointsPerPixelX: Float
        get() = if (frame.width > 0f) hostWidth / frame.width else 0f

    override val pointsPerPixelY: Float
        get() = if (frame.height > 0f) hostHeight / frame.height else 0f

    fun setContainerSize(width: Int, height: Int) {
        if (width != containerWidth || height != containerHeight) {
            containerWidth = width
            containerHeight = height
            relayout()
        }
    }

    fun setHostDisplay(widthPoints: Int, heightPoints: Int) {
        hostDisplayWidth = widthPoints
        hostDisplayHeight = heightPoints
    }

    private fun relayout() {
        val w = containerWidth.toFloat()
        val h = containerHeight.toFloat()
        viewport.layout(VideoLayout.frame(w, h, video, fitMode), w, h)
        val fit = VideoLayout.frame(w, h, video, FitMode.FIT)
        if (!video.isKnown || fit.isEmpty) {
            layoutFrame = PixelRect.EMPTY
            layoutScale = 1f
            return
        }
        // 放大后的画面用得上多少分辨率：不超过视频自己的分辨率，总像素不超过 1920 × 1080。
        val scale = minOf(
            Viewport.MAX_ZOOM,
            video.displayWidth / fit.width,
            video.displayHeight / fit.height,
            sqrt(MAX_RENDER_PIXELS / (fit.width * fit.height)),
        ).coerceAtLeast(1f)
        layoutScale = scale
        // 取整到像素，免得视频边缘露出半条黑线。
        layoutFrame = PixelRect(
            floor(fit.centerX - fit.width * scale / 2f),
            floor(fit.centerY - fit.height * scale / 2f),
            ceil(fit.centerX + fit.width * scale / 2f),
            ceil(fit.centerY + fit.height * scale / 2f),
        )
    }

    override fun hitsVideo(x: Float, y: Float, tolerancePx: Float): Boolean =
        isValid && frame.inflated(tolerancePx).contains(x, y)

    override fun normalized(x: Float, y: Float): NormPoint {
        if (!isValid) return NormPoint.CENTER
        return NormPoint(
            ((x - frame.left) / frame.width).coerceIn(0f, 1f),
            ((y - frame.top) / frame.height).coerceIn(0f, 1f),
        )
    }

    override fun pixels(n: NormPoint): PixelPoint = PixelPoint(
        frame.left + n.x.coerceIn(0f, 1f) * frame.width,
        frame.top + n.y.coerceIn(0f, 1f) * frame.height,
    )

    companion object {
        /** 宿主显示器尺寸未知时的估计值。 */
        const val DEFAULT_HOST_WIDTH = 1920f
        const val DEFAULT_HOST_HEIGHT = 1080f

        /** 渲染控件总面积的上限（像素）。 */
        const val MAX_RENDER_PIXELS = 1920f * 1080f
    }
}
