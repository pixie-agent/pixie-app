package com.p2pscreen.core.input

/**
 * 字素簇的近似切分：用户眼里的「一个字」。电脑上按一次退格删掉的是一个字素簇，不是一个码点，
 * 所以数退格次数、数方向键次数都按它算（emoji、带音调的字母、组合序列是一个字）。
 *
 * 照 UAX #29 扩展字素簇的主要规则写（附加符号、变体选择符、肤色、国旗、ZWJ 序列、谚文、CRLF、控制字符
 * 两头都断开），不查完整的 Unicode 属性表：用 JDK 自带的一般类别加几张小表。天城文等的连写字（GB9c）
 * 没有实现。
 *
 * 只用 `java.lang.Character`，不依赖 Android。
 */
internal object Graphemes {
    /** [s] 里每个字素簇的起点（第一个不算）。 */
    fun boundaries(s: String): IntArray {
        val n = s.length
        if (n == 0) return IntArray(0)
        var out = IntArray(n)
        var count = 0
        var i = 0
        var last = -1
        // 当前簇末尾连着的国旗指示符个数
        var flags = 0
        // 当前簇以图形字符开头、后面都是附加符号
        var pictorial = false
        // 当前簇是「图形字符 附加符号* ZWJ」
        var joined = false
        while (i < n) {
            val cp = s.codePointAt(i)
            if (i > 0) {
                val together = when {
                    cp == 0x0A && last == 0x0D -> true
                    isControl(cp) || isControl(last) -> false
                    isExtend(cp) || cp == 0x200D -> true
                    isPrepend(last) -> true
                    hangsTogether(last, cp) -> true
                    isSpacingMark(cp) -> true
                    cp in FLAG_RANGE && last in FLAG_RANGE && flags % 2 == 1 -> true
                    joined && isPictographic(cp) -> true
                    else -> false
                }
                if (!together) {
                    out[count++] = i
                    flags = 0
                    pictorial = false
                }
            }
            flags = if (cp in FLAG_RANGE) flags + 1 else 0
            when {
                isPictographic(cp) -> pictorial = true
                !isExtend(cp) && cp != 0x200D -> pictorial = false
            }
            joined = pictorial && cp == 0x200D
            last = cp
            i += Character.charCount(cp)
        }
        return out.copyOf(count)
    }

    fun count(s: String): Int = if (s.isEmpty()) 0 else boundaries(s).size + 1

    /** 不超过 [index] 的最靠右的字素簇起点。 */
    fun floor(s: String, index: Int): Int {
        val starts = boundaries(s)
        var at = 0
        for (start in starts) {
            if (start > index) break
            at = start
        }
        return at
    }

    /** 不小于 [index] 的最靠左的字素簇起点。 */
    fun ceil(s: String, index: Int): Int {
        if (index <= 0) return 0
        for (start in boundaries(s)) {
            if (start >= index) return start
        }
        return s.length
    }

    /** [index] 是不是一个字素簇的起点（开头和末尾都算）。 */
    fun isBoundary(s: String, index: Int): Boolean =
        index == 0 || index == s.length || boundaries(s).let { starts -> starts.binarySearch(index) >= 0 }

    /** 光标位置 [index] 不在字的边界上时退到它所在的字的开头；在边界上就不动。 */
    fun snapLeft(s: String, index: Int): Int = if (isBoundary(s, index)) index else floor(s, index)

    /** 光标位置 [index] 不在字的边界上时进到它所在的字的末尾；在边界上就不动。 */
    fun snapRight(s: String, index: Int): Int = if (isBoundary(s, index)) index else ceil(s, index)

    /** 开头 [clusters] 个字素簇。 */
    fun first(s: String, clusters: Int): String {
        if (clusters <= 0) return ""
        val starts = boundaries(s)
        return if (clusters >= starts.size + 1) s else s.substring(0, starts[clusters - 1])
    }

    /** 去掉开头 [clusters] 个字素簇。 */
    fun drop(s: String, clusters: Int): String {
        if (clusters <= 0) return s
        val starts = boundaries(s)
        return if (clusters >= starts.size + 1) "" else s.substring(starts[clusters - 1])
    }

    /** 结尾 [clusters] 个字素簇。 */
    fun last(s: String, clusters: Int): String {
        if (clusters <= 0) return ""
        val starts = boundaries(s)
        return if (clusters >= starts.size + 1) s else s.substring(starts[starts.size - clusters])
    }

    /** [a] 和 [b] 开头相同的字素簇个数。 */
    fun commonPrefix(a: String, b: String): Int {
        var n = 0
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = clusterAt(a, i)
            val cb = clusterAt(b, j)
            if (ca != cb) break
            i += ca.length
            j += cb.length
            n++
        }
        return n
    }

    /** [s] 里从 [from] 开始的一个字素簇。 */
    private fun clusterAt(s: String, from: Int): String {
        for (start in boundaries(s)) {
            if (start > from) return s.substring(from, start)
        }
        return s.substring(from)
    }

    // ------------------------------------------------------------------ 类别

    private val FLAG_RANGE = 0x1F1E6..0x1F1FF

    /** Extended_Pictographic 的主要范围（emoji-data.txt，相邻的并在一起）。 */
    private val PICTOGRAPHIC = arrayOf(
        0x00A9..0x00AE, 0x203C..0x2049, 0x2122..0x2139, 0x2194..0x21AA, 0x231A..0x231B,
        0x2328..0x2328, 0x2388..0x2388, 0x23CF..0x23CF, 0x23E9..0x23FA, 0x24C2..0x24C2,
        0x25AA..0x25FE, 0x2600..0x27BF, 0x2934..0x2935, 0x2B05..0x2B07, 0x2B1B..0x2B1C,
        0x2B50..0x2B50, 0x2B55..0x2B55, 0x3030..0x3030, 0x303D..0x303D, 0x3297..0x3297,
        0x3299..0x3299, 0x1F000..0x1FAFF, 0x1FC00..0x1FFFD,
    )

    /** 一般类别不是 Mn/Me、在字素簇规则里却算附加符号的。 */
    private val EXTRA_EXTEND = arrayOf(
        0x200C..0x200C, 0xFF9E..0xFF9F, 0x1D165..0x1D166, 0x1D16D..0x1D172,
        0x1F3FB..0x1F3FF, 0xE0020..0xE007F,
    )

    private val PREPEND = arrayOf(
        0x0600..0x0605, 0x06DD..0x06DD, 0x070F..0x070F, 0x0890..0x0891, 0x08E2..0x08E2,
        0x110BD..0x110BD, 0x110CD..0x110CD,
    )

    /** 是间隔标记（Mc），但字素簇规则不算 SpacingMark 的。 */
    private val NOT_SPACING_MARK = arrayOf(
        0x102B..0x102C, 0x1038..0x1038, 0x1062..0x1064, 0x1067..0x106D, 0x1083..0x1083,
        0x1087..0x108C, 0x108F..0x108F, 0x109A..0x109C, 0x1A61..0x1A61, 0x1A63..0x1A64,
        0xAA7B..0xAA7B, 0xAA7D..0xAA7D, 0x11720..0x11721,
    )

    private fun inRanges(cp: Int, ranges: Array<IntRange>): Boolean {
        for (range in ranges) {
            if (cp < range.first) return false
            if (cp <= range.last) return true
        }
        return false
    }

    fun isPictographic(cp: Int): Boolean = inRanges(cp, PICTOGRAPHIC)

    private fun isExtend(cp: Int): Boolean {
        val kind = Character.getType(cp)
        return kind == Character.NON_SPACING_MARK.toInt() || kind == Character.ENCLOSING_MARK.toInt() || inRanges(cp, EXTRA_EXTEND)
    }

    private fun isSpacingMark(cp: Int): Boolean =
        Character.getType(cp) == Character.COMBINING_SPACING_MARK.toInt() && !inRanges(cp, NOT_SPACING_MARK)

    private fun isPrepend(cp: Int): Boolean = inRanges(cp, PREPEND)

    /** 控制字符、隔离字符、格式字符（除了规则里另算的那些）：前后都断开。 */
    private fun isControl(cp: Int): Boolean {
        val kind = Character.getType(cp)
        if (kind == Character.CONTROL.toInt() || kind == Character.LINE_SEPARATOR.toInt() || kind == Character.PARAGRAPH_SEPARATOR.toInt() ||
            kind == Character.SURROGATE.toInt()
        ) {
            return true
        }
        return kind == Character.FORMAT.toInt() && cp != 0x200C && cp != 0x200D && !inRanges(cp, EXTRA_EXTEND) &&
            !inRanges(cp, PREPEND)
    }

    private const val HANGUL_NONE = 0
    private const val HANGUL_L = 1
    private const val HANGUL_V = 2
    private const val HANGUL_T = 3
    private const val HANGUL_LV = 4
    private const val HANGUL_LVT = 5

    private fun hangulKind(cp: Int): Int = when {
        cp in 0x1100..0x115F || cp in 0xA960..0xA97C -> HANGUL_L
        cp in 0x1160..0x11A7 || cp in 0xD7B0..0xD7C6 -> HANGUL_V
        cp in 0x11A8..0x11FF || cp in 0xD7CB..0xD7FB -> HANGUL_T
        cp in 0xAC00..0xD7A3 -> if ((cp - 0xAC00) % 28 == 0) HANGUL_LV else HANGUL_LVT
        else -> HANGUL_NONE
    }

    private fun hangsTogether(prev: Int, cp: Int): Boolean {
        val p = hangulKind(prev)
        val c = hangulKind(cp)
        return when (p) {
            HANGUL_L -> c == HANGUL_L || c == HANGUL_V || c == HANGUL_LV || c == HANGUL_LVT
            HANGUL_LV, HANGUL_V -> c == HANGUL_V || c == HANGUL_T
            HANGUL_LVT, HANGUL_T -> c == HANGUL_T
            else -> false
        }
    }
}
