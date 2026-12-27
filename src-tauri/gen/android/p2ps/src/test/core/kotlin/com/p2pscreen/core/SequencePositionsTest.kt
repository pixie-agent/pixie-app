package com.p2pscreen.core.input

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 顺序文件里带位置的步（`select`、`region`、`replace`）要写全两个位置。
 *
 * 单元测试里的参考编辑框和模拟器上的模拟输入法各有一套「位置没写」的规矩。2026-12-24 compose-sequences.txt 的 v14 写了
 * `select end`：参考编辑框把缺的第二个位置当成和第一个一样（光标落在末尾，接着上屏的字接在后面），模拟输入法把它当成
 * 末尾往前一个（选中了最后一个字，接着上屏的字把它换掉了）。同一份文件两边结果不一样，而单元测试只看参考编辑框。
 * 现在两边的规矩统一了（SimIme.exec），这里再要求顺序文件不靠缺省：每一步都把两个位置写出来。
 */
class SequencePositionsTest {
    private val positioned = setOf("select", "region", "replace")

    @Test
    fun `两份顺序文件里带位置的步都写了两个位置`() {
        var steps = 0
        for (name in listOf("sequences.txt", "compose-sequences.txt")) {
            for (s in SequenceFile.load(name)) {
                s.steps.forEachIndexed { index, line ->
                    val step = Step.parse(line)
                    if (step.op !in positioned) return@forEachIndexed
                    steps += 1
                    assertEquals("${name} 的 ${s.id} 第 ${index + 1} 步「${step.line}」要写两个位置", 2, step.words.size)
                }
            }
        }
        // 对照：两份文件里都有带位置的步，而且不少（2026-12-24 数出来 398 步），这个检查不是空跑。
        assertEquals(true, steps >= 300)
    }

    @Test
    fun `这个检查能查出少写一个位置的步`() {
        // 检查本身的做法：一个位置的那一步读出来只有一个位置参数。
        assertEquals(1, Step.parse("select end").words.size)
        assertEquals(2, Step.parse("select end end").words.size)
        assertEquals(2, Step.parse("replace 0 2 : 明天").words.size)
        assertEquals(2, Step.parse("region -4 end").words.size)
        // select 只写一个位置时，参考编辑框把光标放在那里（第二个和第一个一样）：接着上屏的字接在末尾，不会换掉最后一个字。
        val editor = RefEditor()
        editor.commitText("明天天气", 1)
        editor.apply(Step.parse("select end"))
        editor.commitText("!", 1)
        assertEquals("明天天气!", editor.string)
    }
}
