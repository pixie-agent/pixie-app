package com.p2pscreen.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 面板一条里一行按键怎么按列数切开（0.2.5，[RemoteActivity.chunkRow]）：面板那条窄（竖屏 180 dp）一行最多两个键，
 * 宽（横屏最多 480 dp）照 0.2.4 一行最多六个。逻辑行的分组不变（修饰键一行这种），放不下就顺次切开。
 */
class PanelRowsTest {
    @Test
    fun `一行比列数短就整行放进去`() {
        assertEquals(listOf(listOf(1, 2, 3, 4)), RemoteActivity.chunkRow(listOf(1, 2, 3, 4), 6))
        assertEquals(listOf(listOf(1, 2)), RemoteActivity.chunkRow(listOf(1, 2), 2))
    }

    @Test
    fun `四个键一行按两列切成两行，顺序不动`() {
        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), RemoteActivity.chunkRow(listOf(1, 2, 3, 4), 2))
    }

    @Test
    fun `六个键一行按两列切成三行`() {
        assertEquals(
            listOf(listOf("F1", "F2"), listOf("F3", "F4"), listOf("F5", "F6")),
            RemoteActivity.chunkRow(listOf("F1", "F2", "F3", "F4", "F5", "F6"), 2),
        )
    }

    @Test
    fun `分不匀时最后一行短一些`() {
        assertEquals(listOf(listOf(1, 2), listOf(3)), RemoteActivity.chunkRow(listOf(1, 2, 3), 2))
    }

    @Test
    fun `空行什么也不产生`() {
        val empty: List<Int> = emptyList()
        assertEquals(emptyList<List<Int>>(), RemoteActivity.chunkRow(empty, 2))
    }
}
