package com.p2pscreen.core.input

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字素簇切分（[Graphemes]）对着样本核对。样本由 `src/test/tools/make-grapheme-fixture.js` 用 Node 自带的
 * `Intl.Segmenter`（Unicode 的扩展字素簇规则）生成，和这里的实现各算各的。
 */
class GraphemesTest {
    private class Sample(val id: String, val knownDifference: Boolean, val text: String, val starts: IntArray)

    private fun samples(): List<Sample> {
        val url = GraphemesTest::class.java.getResource("/graphemes/segments.txt")
            ?: error("graphemes/segments.txt is missing from the test resources")
        return url.readText().lines().filter { it.isNotEmpty() && !it.startsWith("unicode\t") }.map { line ->
            val columns = line.split('\t')
            val text = columns[2].trim().split(' ').filter { it.isNotEmpty() }
                .joinToString("") { String(Character.toChars(it.toInt(16))) }
            val starts = columns[3].trim().split(' ').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray()
            Sample(columns[0], columns[1] == "known-difference", text, starts)
        }
    }

    @Test
    fun `the fixture has the expected samples`() {
        val all = samples()
        assertEquals(32, all.size)
        assertEquals(listOf("devanagari", "devanagari-conjunct"), all.filter { it.knownDifference }.map { it.id })
        // 样本本身要有点分量：确实施加了各种组合规则。
        assertEquals(149, all.sumOf { it.starts.size })
    }

    @Test
    fun `cluster boundaries match the Unicode segmenter`() {
        val mismatches = ArrayList<String>()
        for (sample in samples()) {
            val actual = try {
                Graphemes.boundaries(sample.text)
            } catch (e: Exception) {
                mismatches += "${sample.id} (threw $e)"
                continue
            }
            if (!actual.contentEquals(sample.starts)) mismatches += sample.id
        }
        // 只有天城文的连写字（GB9c，Graphemes.kt 没有实现）对不上。
        assertEquals(listOf("devanagari", "devanagari-conjunct"), mismatches.sorted())
    }

    @Test
    fun `count floor ceil first drop last agree with the boundaries`() {
        for (sample in samples().filter { !it.knownDifference }) {
            val s = sample.text
            val starts = sample.starts
            assertEquals(sample.id, starts.size + if (s.isEmpty()) 0 else 1, Graphemes.count(s))
            for (index in 0..s.length) {
                val expectedFloor = starts.filter { it <= index }.lastOrNull() ?: 0
                // 开头自己就是一个字的起点。
                val expectedCeil = if (index == 0) 0 else starts.filter { it >= index }.firstOrNull() ?: s.length
                assertEquals("${sample.id} floor $index", expectedFloor, Graphemes.floor(s, index))
                assertEquals("${sample.id} ceil $index", expectedCeil, Graphemes.ceil(s, index))
            }
            val clusters = Graphemes.count(s)
            for (n in 0..clusters) {
                val firstEnd = if (n == 0) 0 else (starts.getOrNull(n - 1) ?: s.length)
                assertEquals("${sample.id} first $n", s.substring(0, firstEnd), Graphemes.first(s, n))
                assertEquals("${sample.id} drop $n", s.substring(firstEnd), Graphemes.drop(s, n))
                val lastStart = if (n == 0) s.length else (starts.getOrNull(starts.size - n) ?: 0)
                assertEquals("${sample.id} last $n", s.substring(lastStart), Graphemes.last(s, n))
            }
        }
    }

    @Test
    fun `helpers tolerate out-of-range arguments`() {
        assertEquals(0, Graphemes.count(""))
        assertEquals(0, Graphemes.first("abc", 0).length)
        assertEquals("abc", Graphemes.first("abc", 99))
        assertEquals("", Graphemes.drop("abc", 99))
        assertEquals("", Graphemes.last("abc", 0))
        assertEquals(0, Graphemes.boundaries("").size)
        assertEquals(0, Graphemes.floor("", 3))
    }

    @Test
    fun `common prefix counts whole clusters`() {
        assertEquals(1, Graphemes.commonPrefix("今天天气", "今明"))
        assertEquals(3, Graphemes.commonPrefix("hello", "helol"))
        assertEquals(4, Graphemes.commonPrefix("he'll", "he'l"))
        assertEquals(0, Graphemes.commonPrefix("👍🏽", "👍🏾"))
        assertEquals(0, Graphemes.commonPrefix("👍🏽", "👏🏽"))
        assertEquals(2, Graphemes.commonPrefix("ab", "abc"))
        assertEquals(2, Graphemes.commonPrefix("甲\r\n乙", "甲\r\n丙"))
    }

    @Test
    fun `positions snap to the nearest cluster edge`() {
        val s = "a\uD83D\uDE00👨\u200D👩\u200D👧b"
        // a 0，😀 1，一家人 3，b 11。
        val edges = listOf(0, 1, 3, 11, 12)
        val inside = listOf(2, 4, 5, 6, 7, 8, 9, 10)
        for (edge in edges) assertTrue("edge $edge", Graphemes.isBoundary(s, edge))
        for (at in inside) assertFalse("inside $at", Graphemes.isBoundary(s, at))
        // 落在一个字的中间：往回退到这个字的开头，往前进到这个字的末尾。
        assertEquals(1, Graphemes.snapLeft(s, 2))
        assertEquals(3, Graphemes.snapLeft(s, 10))
        assertEquals(11, Graphemes.snapRight(s, 4))
        assertEquals(11, Graphemes.snapRight(s, 10))
        // 本来就在边上就不动。
        for (edge in edges) {
            assertEquals(edge, Graphemes.snapLeft(s, edge))
            assertEquals(edge, Graphemes.snapRight(s, edge))
        }
        assertTrue(Graphemes.isBoundary("", 0))
        assertFalse(Graphemes.isBoundary("a\uD83D\uDE00b", 2))
    }
}
