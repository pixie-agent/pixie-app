package com.p2pscreen.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 控制界面的布局文件里，输入框这一套靠 XML 属性做着的几件事（android/docs/compose-box.md）。不 inflate，只读 XML
 * （和 [LayoutCustomViewsTest] 一样：这里没有设备）。
 *
 * - **焦点的去处**：输入框关掉之后焦点挪到触摸层（RemoteActivity.hideComposeBox），输入法才松手。触摸层要在触摸模式下也能
 *   有焦点；又不能可点击——可点击的视图在非触摸模式下会拿焦点，`View` 把回车、空格当成点击，在视图层吞掉它们的按下事件。
 * - **输入框里的字可能是密码**：不交给自动填充、内容捕获，不进界面状态；输入法不拿它学习用词（flagNoPersonalizedLearning）。
 */
class ComposeLayoutTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"

    /** 模块目录（android/app）：单元测试的工作目录就是它；往上找是为了在工作目录不是它的时候也找得到。 */
    private fun layoutFile(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val relative = "src/main/res/layout/p2ps_activity_remote.xml"
        while (dir != null && !File(dir, relative).isFile) dir = dir.parentFile
        return requireNotNull(dir?.resolve(relative)) { "找不到 $relative（工作目录 ${System.getProperty("user.dir")}）" }
    }

    /** 按命名空间读属性（`android:focusable` 这些）要让解析器认命名空间。 */
    private fun doc(): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(layoutFile())

    /** 布局里 id 是 [name] 的那个元素（`@+id/` 和 `@id/` 都算）。 */
    private fun element(doc: Document, name: String): Element {
        val nodes = doc.getElementsByTagName("*")
        val wanted = setOf("@+id/$name", "@id/$name")
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            if (e.getAttributeNS(androidNs, "id") in wanted) return e
        }
        throw AssertionError("p2ps_activity_remote.xml 里没有 id 是 $name 的元素")
    }

    /** 元素上 `android:[name]` 的值；没写这个属性是 null。 */
    private fun attr(e: Element, name: String): String? = e.getAttributeNS(androidNs, name).ifEmpty { null }

    @Test
    fun `触摸层在触摸模式下也能有焦点，但不可点击`() {
        val touch = element(doc(), "touch_layer")
        assertEquals("com.p2pscreen.app.ui.TouchInputView", touch.tagName)
        assertEquals("true", attr(touch, "focusable"))
        assertEquals("true", attr(touch, "focusableInTouchMode"))
        // 上面两条说明写了的属性读得到；没写的属性读到的是 null。触摸层不能可点击（见类的说明）。
        assertNull("触摸层不能设成可点击", attr(touch, "clickable"))
    }

    /**
     * 0.2.4：画面上不常驻任何条。布局里根视图的直接子视图之中，一直看得见的只有画面、光标、触摸层、触摸反馈和入口（把手）；
     * 其余的（提示条、倍数提示、输入框、控制面板）都在 XML 里写成 gone，用的时候才由代码显示。
     */
    @Test
    fun `画面上不常驻任何条：入口之外的浮层在布局里都是藏着的`() {
        val root = doc().documentElement
        val always = setOf("video_container", "cursor", "touch_layer", "touch_dots", "panel_handle")
        val bad = ArrayList<String>()
        val seen = ArrayList<String>()
        var children = root.firstChild
        while (children != null) {
            val e = children as? Element
            children = children.nextSibling
            if (e == null) continue
            val id = attr(e, "id") ?: throw AssertionError("根视图下有一个没有 id 的子视图：${e.tagName}")
            seen += id
            if (id !in always.map { "@+id/$it" } && attr(e, "visibility") != "gone") bad += id
        }
        // 这几个该在布局里：少了一个说明上面的扫描没扫到什么，不能算通过。
        for (id in always + listOf("status_chip", "zoom_bar", "compose_bar", "panel_root")) {
            assertTrue("p2ps_activity_remote.xml 里没有 id 是 $id 的子视图（改名了的话改这里）", "@+id/$id" in seen)
        }
        assertTrue("这些浮层在布局里一直是显示着的（画面上不该常驻任何条）：$bad", bad.isEmpty())
        // 入口自己也是：位置摆好之前藏着。
        assertEquals("gone", attr(element(doc(), "panel_handle"), "visibility"))
        // 触摸反馈只画不收：手指按下去的触摸要落到下面的触摸层。
        assertNull("触摸反馈不能设成可点击", attr(element(doc(), "touch_dots"), "clickable"))
    }

    /** 0.2.4：输入框是单行的（紧贴键盘上沿的一条），输入法发来的回车是「发送」。 */
    @Test
    fun `输入框是单行的，动作键是发送`() {
        val edit = element(doc(), "compose_edit")
        val inputType = attr(edit, "inputType").orEmpty().split('|')
        assertTrue("输入框的输入类型里还有 textMultiLine：$inputType", "textMultiLine" !in inputType)
        assertTrue("输入框的输入类型不是文字：$inputType", "text" in inputType || inputType.any { it.startsWith("textCap") })
        assertEquals("输入框要写成单行", "1", attr(edit, "maxLines"))
        assertNull("输入框不能写 singleLine=false", attr(edit, "singleLine"))
        assertNull("输入框不能写 minLines（会比一行高）", attr(edit, "minLines"))
        assertTrue("imeOptions 里没有 actionSend", "actionSend" in attr(edit, "imeOptions").orEmpty().split('|'))
        // 输入框右边有打开控制面板的按钮：键盘开着的时候入口（把手）是藏着的，靠它打开面板。
        assertEquals("@string/remote_panel", attr(element(doc(), "compose_panel"), "contentDescription"))
        // 面板的 scrim 收一下就收起面板，这一下不给电脑。
        assertEquals("@string/remote_panel_close", attr(element(doc(), "panel_scrim"), "contentDescription"))
    }

    @Test
    fun `输入框里的字不交给自动填充、内容捕获和界面状态，输入法不拿它学习`() {
        val edit = element(doc(), "compose_edit")
        assertEquals("com.p2pscreen.app.ui.ComposeEditText", edit.tagName)
        assertEquals("no", attr(edit, "importantForAutofill"))
        assertEquals("no", attr(edit, "importantForContentCapture"))
        assertEquals("false", attr(edit, "saveEnabled"))
        // 自动填充的提示不写：写了就是告诉自动填充服务这个框里填的是什么
        assertNull("输入框不能给自动填充服务提示它是什么", attr(edit, "autofillHints"))
        val imeOptions = attr(edit, "imeOptions").orEmpty().split('|')
        assertTrue("imeOptions 里没有 flagNoPersonalizedLearning：$imeOptions", "flagNoPersonalizedLearning" in imeOptions)
        // 检查用的动作键是「发送」（输入法的动作键 = 发送）
        assertTrue("imeOptions 里没有 actionSend：$imeOptions", "actionSend" in imeOptions)
    }
}
