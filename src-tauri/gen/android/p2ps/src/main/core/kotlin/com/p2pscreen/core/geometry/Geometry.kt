package com.p2pscreen.core.geometry

/** 视图里的一个点，单位是手机像素。 */
data class PixelPoint(val x: Float, val y: Float)

/** 电脑屏幕上的归一化坐标：左上角 (0, 0)，右下角 (1, 1)。 */
data class NormPoint(val x: Float, val y: Float) {
    companion object {
        val CENTER = NormPoint(0.5f, 0.5f)
    }
}

/** 轴对齐矩形，单位是手机像素。 */
data class PixelRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val isEmpty: Boolean get() = width <= 0f || height <= 0f

    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom

    /** 四边各向外扩 [amount]。 */
    fun inflated(amount: Float): PixelRect =
        PixelRect(left - amount, top - amount, right + amount, bottom + amount)

    override fun toString(): String = "PixelRect(l=$left, t=$top, r=$right, b=$bottom)"

    companion object {
        val EMPTY = PixelRect(0f, 0f, 0f, 0f)
    }
}

/** 收到的视频帧尺寸（编码时的宽高，可能带旋转）。 */
data class VideoSize(val width: Int, val height: Int, val rotationDegrees: Int = 0) {
    init {
        require(rotationDegrees % 90 == 0) { "rotation must be a multiple of 90: $rotationDegrees" }
    }

    /** 旋转之后、真正显示出来的宽高。 */
    val displayWidth: Int get() = if (rotationDegrees % 180 == 0) width else height
    val displayHeight: Int get() = if (rotationDegrees % 180 == 0) height else width
    val isKnown: Boolean get() = width > 0 && height > 0
    val aspectRatio: Float get() = if (displayHeight == 0) 0f else displayWidth.toFloat() / displayHeight

    companion object {
        val UNKNOWN = VideoSize(0, 0)

        /** 视频尺寸未知时（第一帧到来之前）的占位，按 16:9 横屏估计。 */
        val ASSUMED = VideoSize(1600, 900)
    }
}

/** 画面在窗口里的适配方式。 */
enum class FitMode {
    /** 保持宽高比，完整显示，两侧或上下留黑边。 */
    FIT,

    /** 拉伸到整个窗口，不保持宽高比。 */
    STRETCH,

    /** 保持宽高比并填满窗口，超出窗口的部分被裁掉。 */
    CROP,
}

/**
 * 纯函数：计算视频在窗口中的显示矩形。手机端换算触摸坐标时必须用这个矩形（去掉黑边之后），
 * 横屏、竖屏、旋转都只改变矩形，不改变换算公式。
 */
object VideoLayout {
    /** 返回视频实际绘制的矩形；窗口或视频尺寸无效时返回 [PixelRect.EMPTY]。 */
    fun frame(containerWidth: Float, containerHeight: Float, video: VideoSize, mode: FitMode = FitMode.FIT): PixelRect {
        if (containerWidth <= 0f || containerHeight <= 0f || !video.isKnown) return PixelRect.EMPTY
        val vw = video.displayWidth.toFloat()
        val vh = video.displayHeight.toFloat()
        return when (mode) {
            FitMode.STRETCH -> PixelRect(0f, 0f, containerWidth, containerHeight)
            FitMode.FIT -> {
                val scale = minOf(containerWidth / vw, containerHeight / vh)
                centered(containerWidth, containerHeight, vw * scale, vh * scale)
            }
            FitMode.CROP -> {
                val scale = maxOf(containerWidth / vw, containerHeight / vh)
                centered(containerWidth, containerHeight, vw * scale, vh * scale)
            }
        }
    }

    fun frame(containerWidth: Int, containerHeight: Int, video: VideoSize, mode: FitMode = FitMode.FIT): PixelRect =
        frame(containerWidth.toFloat(), containerHeight.toFloat(), video, mode)

    private fun centered(cw: Float, ch: Float, w: Float, h: Float): PixelRect {
        val left = (cw - w) / 2f
        val top = (ch - h) / 2f
        return PixelRect(left, top, left + w, top + h)
    }
}
