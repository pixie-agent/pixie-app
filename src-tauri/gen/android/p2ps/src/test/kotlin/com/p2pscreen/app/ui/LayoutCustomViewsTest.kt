package com.p2pscreen.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 布局文件里用到的自己写的 View 都能从 XML 里 inflate 出来。
 *
 * LayoutInflater 只认 `(Context, AttributeSet)` 这一个构造函数（Kotlin 的类第二个参数带默认值也算）。
 * 只在代码里 new 出来的自定义 View 没有它：把它写进布局文件，编译和别的单元测试都过得去，一打开那一页就崩——
 * 2026-12-24 输入框旁边的「回车」「发送」用了工具栏按键的 [KeyButton]，`RemoteActivity` 一打开就崩
 * （`InflateException` → `NoSuchMethodException KeyButton.<init>(Context, AttributeSet)`），开了一次模拟器才发现。
 * 这里不真的 inflate（那要有一台设备），只把布局文件里每一个自己写的类找出来，核对它有这个构造函数、是 View。
 */
class LayoutCustomViewsTest {
    /** 模块目录（android/app）：单元测试的工作目录就是它；往上找是为了在工作目录不是它的时候也找得到。 */
    private val moduleDir: File
        get() {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
            while (dir != null && !File(dir, "src/main/res/layout").isDirectory) dir = dir.parentFile
            return requireNotNull(dir) { "找不到模块目录（里面要有 src/main/res/layout）：${System.getProperty("user.dir")}" }
        }

    private fun layouts(): List<File> = File(moduleDir, "src/main/res").listFiles { file -> file.isDirectory && file.name.startsWith("layout") }
        .orEmpty()
        .flatMap { dir -> dir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }.orEmpty().asIterable() }
        .sortedBy { it.path }

    /** 一个布局文件里所有自己写的类的全名（标签名以 com.p2pscreen 开头的）。 */
    private fun customTags(file: File): List<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val tags = ArrayList<String>()
        val nodes = doc.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val name = nodes.item(i).nodeName
            if (name.startsWith("com.p2pscreen.")) tags += name
        }
        return tags
    }

    @Test
    fun `布局文件读得出来，自己写的 View 都找得到`() {
        val files = layouts()
        assertTrue("src/main/res 下没有找到布局文件（工作目录 ${System.getProperty("user.dir")}）", files.isNotEmpty())
        assertTrue("没有找到控制界面的布局 p2ps_activity_remote.xml", files.any { it.name == "p2ps_activity_remote.xml" })
        val tags = files.flatMap { customTags(it) }.toSet()
        // 这几个是控制界面上自己写的 View：找出来过，说明上面的扫描是有效的（免得一个都没扫到也判通过）
        val known = listOf(
            "com.p2pscreen.app.ui.CursorOverlay",
            "com.p2pscreen.app.ui.TouchInputView",
            "com.p2pscreen.app.ui.TouchDotsView",
            "com.p2pscreen.app.ui.ComposeEditText",
            "com.p2pscreen.app.ui.KeyButton",
            "com.p2pscreen.app.ui.PanelHandle",
        )
        val missing = known.filter { it !in tags }
        assertTrue("布局里没找到这几个自己写的 View：$missing（改名了的话改这里）", missing.isEmpty())
    }

    @Test
    fun `布局里的每一个自己写的 View 都有 LayoutInflater 要的构造函数`() {
        val bad = ArrayList<String>()
        var checked = 0
        for (file in layouts()) {
            for (name in customTags(file)) {
                checked += 1
                try {
                    val clazz = Class.forName(name)
                    if (!View::class.java.isAssignableFrom(clazz)) {
                        bad += "${file.name}：$name 不是 View"
                    } else {
                        clazz.getConstructor(Context::class.java, AttributeSet::class.java)
                    }
                } catch (e: ReflectiveOperationException) {
                    bad += "${file.name}：$name 没有公开的 (Context, AttributeSet) 构造函数（${e.javaClass.simpleName}）"
                }
            }
        }
        assertTrue("一个 View 都没核对到（布局文件没读出来？）", checked > 0)
        assertTrue("这些自己写的 View 写在布局文件里，可是 LayoutInflater 实例化不了它们（打开那一页会崩）：\n${bad.joinToString("\n")}", bad.isEmpty())
    }
}
