package com.p2pscreen.app.debug

import org.webrtc.VideoFrame

/**
 * 测试图样里的时钟（只在调试构建里）：读宿主的测试图样带过来的时刻，量「电脑画出这一帧 → 手机上这一帧能读出来」的延迟。
 * 和仓库的 src/shared/pattern-clock.js 是同一套编码，两边的单元测试用同一组向量核对，读出来的必须是同一个数。
 *
 * 编码：20 位的计数器（每毫秒加一，约 17 分钟绕一圈）加 4 位校验，共 24 位，每个色块两位：
 * 0 黑、1 白、2 绿、3 品红。位置在测试图样（1280×720 坐标）中下部一条：12 块，每块 48×48，间隔 16，整条居中。
 */
internal object PatternClock {
    const val COUNTER_BITS = 20
    const val CRC_BITS = 4
    const val CRC_INIT = 0xe
    const val WINDOW_MS = 1L shl COUNTER_BITS // 计数器绕一圈的时长
    const val PATTERN_WIDTH = 1280
    const val PATTERN_HEIGHT = 720
    const val BLOCK = 48
    const val GAP = 16
    const val X0 = 264
    const val Y0 = 576
    const val BLOCKS = 12

    private val RGB = arrayOf(intArrayOf(0, 0, 0), intArrayOf(255, 255, 255), intArrayOf(0, 255, 0), intArrayOf(255, 0, 255))
    private val centers = Array(BLOCKS) { i ->
        floatArrayOf((X0 + i * (BLOCK + GAP) + BLOCK / 2f) / PATTERN_WIDTH, (Y0 + BLOCK / 2f) / PATTERN_HEIGHT)
    }

    /** 4 位 CRC（多项式 x⁴ + x + 1，初值 CRC_INIT，不反射）：对 value 的 count 位从高到低逐位算。 */
    fun crc4(value: Int, count: Int): Int {
        var crc = CRC_INIT
        for (bit in count - 1 downTo 0) {
            val feedback = ((crc shr (CRC_BITS - 1)) and 1) xor ((value shr bit) and 1)
            crc = ((crc shl 1) and 0xF) xor (if (feedback != 0) 0x3 else 0)
        }
        return crc
    }

    /** 一个时刻的 24 位编码。 */
    fun codeAt(ms: Long): Int {
        val ticks = (ms % WINDOW_MS).toInt()
        return (ticks shl CRC_BITS) or crc4(ticks, COUNTER_BITS)
    }

    /**
     * 把读到的编码还原成时刻。计数器 20 位，每 WINDOW_MS 毫秒绕一圈，同一个编码每圈出现一次：
     * 取离 nowMs 最近的那一个（延迟比半圈小得多）。读的一方的时钟和画的一方差几毫秒也没关系；
     * 延迟超过半圈（8.7 分钟）就读不准了，这里用不到。校验不过返回 null。
     */
    fun timeOf(code: Int, nowMs: Long): Long? {
        val ticks = code shr CRC_BITS
        if (crc4(ticks, COUNTER_BITS) != (code and 0xF)) return null
        return ticks + Math.floorDiv(nowMs - ticks + WINDOW_MS / 2, WINDOW_MS) * WINDOW_MS
    }

    /** 离哪种参考色最近（欧氏距离）。 */
    fun nearest(r: Int, g: Int, b: Int): Int {
        var best = 0
        var bestDistance = Long.MAX_VALUE
        for (i in RGB.indices) {
            val d = (r - RGB[i][0]).toLong() * (r - RGB[i][0]) + (g - RGB[i][1]).toLong() * (g - RGB[i][1]) + (b - RGB[i][2]).toLong() * (b - RGB[i][2])
            if (d < bestDistance) {
                best = i
                bestDistance = d
            }
        }
        return best
    }

    /**
     * 12 个色块的颜色 → 画出来的时刻；读不对（校验不过）返回 null。
     * [pick] 返回第 i 块中心一小块的平均颜色 [r, g, b]（各 0–255）。
     */
    fun read(pick: (Int) -> IntArray, nowMs: Long): Long? {
        var code = 0
        for (i in 0 until BLOCKS) {
            val c = pick(i)
            code = (code shl 2) or nearest(c[0], c[1], c[2])
        }
        return timeOf(code, nowMs)
    }

    /** 第 i 块中心在整幅画面里的位置（0–1）。 */
    fun center(i: Int): FloatArray = centers[i]

    /** 这条时钟在 width×height 的画面里占的像素矩形 [x, y, 宽, 高]（和 JavaScript 的 region() 同一个算法）。 */
    fun region(width: Int, height: Int): IntArray {
        val bandX = X0 - 16
        val bandY = Y0 - 16
        val bandW = BLOCKS * BLOCK + (BLOCKS - 1) * GAP + 32
        val bandH = BLOCK + 32
        val x = bandX * width / PATTERN_WIDTH
        val y = bandY * height / PATTERN_HEIGHT
        val w = maxOf(1, ((bandX + bandW).toLong() * width + PATTERN_WIDTH - 1) / PATTERN_WIDTH - x).toInt()
        val h = maxOf(1, ((bandY + bandH).toLong() * height + PATTERN_HEIGHT - 1) / PATTERN_HEIGHT - y).toInt()
        return intArrayOf(x, y, w, h)
    }

    /** 取平均时用的半径：画面宽的 1%，至少 2 个点（不碰色块的边）。 */
    fun radius(width: Int): Int = maxOf(2, Math.round(width * 0.01f))

    /**
     * 从解码出来的一帧里读出时刻；读不出返回 null。
     * 在解码线程上调用：只读这一帧的像素，不留着它。不是 I420 的（例如硬件解码器交出来的是纹理）先转成 I420，读完就放掉。
     */
    fun readFrame(frame: VideoFrame, nowMs: Long): Long? {
        val buffer = frame.buffer
        val i420 = buffer.toI420() ?: return null
        val converted = i420 !== buffer
        return try {
            val width = i420.width
            val height = i420.height
            val radius = radius(width)
            read({ i -> sampleYuv(i420, centers[i], radius) }, nowMs)
        } finally {
            if (converted) i420.release()
        }
    }

    /** I420 的一帧里某个位置（0–1）中心一小块的平均颜色，换成 RGB。彩色部分按四二零取样，取它左上角那一个色度点对应的。 */
    private fun sampleYuv(buffer: VideoFrame.I420Buffer, at: FloatArray, radius: Int): IntArray {
        val y = buffer.dataY
        val u = buffer.dataU
        val v = buffer.dataV
        val strideY = buffer.strideY
        val strideU = buffer.strideU
        val strideV = buffer.strideV
        val cx = Math.round(at[0] * buffer.width)
        val cy = Math.round(at[1] * buffer.height)
        val x1 = maxOf(0, cx - radius)
        val x2 = minOf(buffer.width, cx + radius)
        val y1 = maxOf(0, cy - radius)
        val y2 = minOf(buffer.height, cy + radius)
        var sumY = 0L
        var sumU = 0L
        var sumV = 0L
        var n = 0
        for (py in y1 until y2 step 2) {
            val row = py * strideY
            val rowU = (py shr 1) * strideU
            val rowV = (py shr 1) * strideV
            for (px in x1 until x2 step 2) {
                sumY += y.get(row + px).toLong() and 0xFF
                sumU += u.get(rowU + (px shr 1)).toLong() and 0xFF
                sumV += v.get(rowV + (px shr 1)).toLong() and 0xFF
                n++
            }
        }
        if (n == 0) return intArrayOf(0, 0, 0)
        return yuvToRgb((sumY / n).toDouble(), (sumU / n).toDouble(), (sumV / n).toDouble())
    }

    /** 位图（ARGB）里某个位置（0–1）中心一小块的平均颜色，位置按 [rect] 换算（位图只装了画面的 [rect] 这一块）。 */
    fun sampleBitmap(bitmap: android.graphics.Bitmap, rect: IntArray, viewWidth: Int, viewHeight: Int, i: Int, radius: Int): IntArray {
        val at = centers[i]
        val cx = Math.round(at[0] * viewWidth) - rect[0]
        val cy = Math.round(at[1] * viewHeight) - rect[1]
        val x1 = maxOf(0, cx - radius)
        val x2 = minOf(bitmap.width, cx + radius)
        val y1 = maxOf(0, cy - radius)
        val y2 = minOf(bitmap.height, cy + radius)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var n = 0
        for (py in y1 until y2) {
            for (px in x1 until x2) {
                val p = bitmap.getPixel(px, py)
                sumR += (p shr 16) and 0xFF
                sumG += (p shr 8) and 0xFF
                sumB += p and 0xFF
                n++
            }
        }
        return if (n == 0) intArrayOf(0, 0, 0) else intArrayOf((sumR / n).toInt(), (sumG / n).toInt(), (sumB / n).toInt())
    }

    /** YUV（BT.601，窄范围）→ RGB。 */
    internal fun yuvToRgb(y0: Double, u0: Double, v0: Double): IntArray {
        val y = 1.164 * (y0 - 16)
        val u = u0 - 128
        val v = v0 - 128
        fun clamp(v: Double) = Math.round(v).toInt().coerceIn(0, 255)
        return intArrayOf(clamp(y + 1.596 * v), clamp(y - 0.813 * v - 0.391 * u), clamp(y + 2.018 * u))
    }
}
