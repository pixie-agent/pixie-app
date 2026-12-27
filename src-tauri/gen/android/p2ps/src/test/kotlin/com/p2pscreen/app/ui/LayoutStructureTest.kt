package com.p2pscreen.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 布局文件的结构规则。不 inflate，只读 XML（这里没有设备）；写的是 inflate 时系统会直接抛异常的那几条。
 *
 * 0.2.4 的第一次上模拟器，控制面板两页直接放在 ScrollView 下面，RemoteActivity 一打开就崩
 * （`ScrollView can host only one direct child`），单元测试一条都没拦住——之前的测试只找得到写了的 id。
 */
class LayoutStructureTest {
    /** 模块目录（android/app）：单元测试的工作目录就是它；往上找是为了在工作目录不是它的时候也找得到。 */
    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val relative = "src/main/res/layout"
        while (dir != null && !File(dir, relative).isDirectory) dir = dir.parentFile
        return requireNotNull(dir) { "找不到 $relative（工作目录 ${System.getProperty("user.dir")}）" }
    }

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun children(e: Element): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun walk(e: Element, visit: (Element) -> Unit) {
        visit(e)
        children(e).forEach { walk(it, visit) }
    }

    private val androidNs = "http://schemas.android.com/apk/res/android"

    @Test
    fun `每个布局文件都读得出来`() {
        val files = moduleDir().resolve("src/main/res/layout").listFiles { f -> f.isFile && f.name.endsWith(".xml") }.orEmpty()
        assertTrue("src/main/res/layout 里没有布局文件", files.isNotEmpty())
        files.forEach { parse(it) }
    }

    @Test
    fun `能滚动的容器（ScrollView 这些）的直接子视图只有一个`() {
        val bad = ArrayList<String>()
        moduleDir().resolve("src/main/res/layout").listFiles { f -> f.isFile && f.name.endsWith(".xml") }.orEmpty()
            .sortedBy { it.name }.forEach { file ->
                walk(parse(file).documentElement) { e ->
                    if (e.tagName.endsWith("ScrollView") && children(e).size != 1) {
                        bad += "${file.name}：${e.tagName}（id ${e.getAttributeNS(androidNs, "id")}）下面有 ${children(e).size} 个直接子视图"
                    }
                }
            }
        assertTrue("ScrollView 只能有一个直接子视图，多了 inflate 的时候崩：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun `include 的布局都存在`() {
        val dir = moduleDir().resolve("src/main/res/layout")
        val bad = ArrayList<String>()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }.orEmpty().sortedBy { it.name }.forEach { file ->
            walk(parse(file).documentElement) { e ->
                val ref = e.getAttributeNS(androidNs, "layout")
                if (e.tagName == "include" || ref.startsWith("@layout/")) {
                    val name = ref.removePrefix("@layout/")
                    if (name.isEmpty() || !File(dir, "$name.xml").isFile) bad += "${file.name}：引用了不存在的布局 $ref"
                }
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
