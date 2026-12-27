package com.p2pscreen.core.input

import com.p2pscreen.core.protocol.FocusInfo
import com.p2pscreen.core.protocol.HostFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「点了电脑画面上的输入框就弹出输入法」的规则（PROTOCOL.md 8.7）：自动弹的自动收，用户开的不碰，
 * 用户收起之后不自己再弹出来。
 */
class AutoImePolicyTest {
    private val text = FocusInfo(HostFocus.TEXT)
    private val secret = FocusInfo(HostFocus.TEXT, secure = true)
    private val other = FocusInfo(HostFocus.OTHER)
    private val unknown = FocusInfo(HostFocus.UNKNOWN)

    private val show = AutoImePolicy.Action.SHOW
    private val hide = AutoImePolicy.Action.HIDE
    private val none = AutoImePolicy.Action.NONE

    /** 走到「焦点进了文字输入框，输入法自动弹出来，系统也显示出来了」。 */
    private fun autoShown(): AutoImePolicy {
        val p = AutoImePolicy()
        p.onHostFocus(other, auto = true)
        assertEquals(show, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        return p
    }

    /** 用户手动收起（返回键）：规则说收，系统随后报告已经收起。 */
    private fun dismissByUser(p: AutoImePolicy) {
        assertTrue(p.onDismissKey())
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.MANUAL_HIDE))
    }

    @Test
    fun `focus entering a text field shows the keyboard and leaving it hides it`() {
        val p = AutoImePolicy()
        assertEquals(show, p.onHostFocus(text, auto = true))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)

        assertEquals(hide, p.onHostFocus(other, auto = true))
        assertEquals(AutoImePolicy.Owner.NONE, p.owner)
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))

        // 判不了（unknown）也算离开输入框：宿主暂停控制、失去辅助功能权限时就是这样报告的。
        assertEquals(show, p.onHostFocus(secret, auto = true))
        assertTrue(p.secure)
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(hide, p.onHostFocus(unknown, auto = true))
        assertFalse(p.secure)
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))

        // 会话结束（报告没了）同样收起。
        assertEquals(show, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(hide, p.onHostFocus(null, auto = true))
    }

    @Test
    fun `the same state reported again does nothing while the keyboard is already up`() {
        val p = autoShown()
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onHostFocus(text, auto = true, clicked = true))
        assertEquals(none, p.onHostFocus(secret, auto = true))
        assertTrue(p.secure)
    }

    @Test
    fun `with the setting off nothing is shown automatically and a keyboard shown earlier is still hidden`() {
        val p = AutoImePolicy()
        assertEquals(none, p.onHostFocus(text, auto = false))
        assertEquals(none, p.onHostFocus(text, auto = false, clicked = true))
        assertTrue(p.inText)

        // 设置是开着的时候弹出来的，之后才关掉：离开输入框时还是要收起。
        assertEquals(none, p.onHostFocus(other, auto = true))
        assertEquals(show, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(hide, p.onHostFocus(other, auto = false))
    }

    @Test
    fun `a keyboard opened from the toolbar belongs to the user and is left alone`() {
        val p = AutoImePolicy()
        assertEquals(show, p.onKeyboardButton())
        assertEquals(AutoImePolicy.Owner.USER, p.owner)
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        // 焦点进了输入框又离开：都不是它弹的，不碰。
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onHostFocus(other, auto = true))
        assertEquals(none, p.onHostFocus(null, auto = true))
        // 再点一次「键盘」是用户自己收。
        assertEquals(hide, p.onKeyboardButton())
        assertEquals(AutoImePolicy.Owner.NONE, p.owner)
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.MANUAL_HIDE))
    }

    @Test
    fun `after the user dismisses it the keyboard does not come back until focus leaves or the user taps the field`() {
        val p = autoShown()
        dismissByUser(p)

        // 焦点还在这个输入框里，宿主把同样的状态又报了一次：不弹。
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertFalse(p.shown)
        // 焦点离开再回来：重新弹。
        assertEquals(none, p.onHostFocus(other, auto = true))
        assertEquals(show, p.onHostFocus(text, auto = true))

        // 用户又点了一下输入框（宿主在每次点击之后都会再报告一次，状态没变也报）：这是要打字，弹。
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        dismissByUser(p)
        assertEquals(show, p.onHostFocus(text, auto = true, clicked = true))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
    }

    @Test
    fun `a tap before the first report still shows the keyboard`() {
        // 刚连上、打底的那份报告还没到，用户已经点了一下输入框：宿主报告的是点完之后的状态，要弹。
        val p = AutoImePolicy()
        assertEquals(show, p.onHostFocus(text, auto = true, clicked = true, baseline = true))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
    }

    @Test
    fun `the first report of a connection only records where the focus is`() {
        val p = AutoImePolicy()
        // 刚连上，电脑上的焦点本来就在输入框里：不能一连上就弹键盘。
        assertEquals(none, p.onHostFocus(text, auto = true, baseline = true))
        assertTrue(p.inText)
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onHostFocus(other, auto = true))
        assertEquals(show, p.onHostFocus(text, auto = true))

        // 打底的那份是别的状态，之后进输入框照常弹。
        val q = AutoImePolicy()
        assertEquals(none, q.onHostFocus(other, auto = true, baseline = true))
        assertEquals(show, q.onHostFocus(text, auto = true))
    }

    @Test
    fun `a keyboard the system brings back after the user dismissed it is hidden again`() {
        val p = autoShown()
        dismissByUser(p)
        // 窗口重新拿到焦点之后系统自己把它弹了回来：用户已经收过，收起。
        assertEquals(hide, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.NONE, p.owner)
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))
    }

    @Test
    fun `a keyboard the system hid while the window had no focus keeps its owner`() {
        // 通知栏拉下来、别的窗口挡在前面：不是用户的意思。
        val p = autoShown()
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
        // 回来之后还是自己弹的那个，焦点还在输入框里：不用动。
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
        assertEquals(hide, p.onHostFocus(other, auto = true))

        // 窗口没有焦点的时候焦点已经离开了输入框：之后被系统弹回来也要收起。
        val q = autoShown()
        q.onImeVisibility(false, AutoImePolicy.Cause.OTHER)
        assertEquals(none, q.onHostFocus(other, auto = true))
        assertEquals(hide, q.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
    }

    @Test
    fun `a keyboard that appears without a request is the user's`() {
        val p = AutoImePolicy()
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.USER, p.owner)
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertEquals(none, p.onHostFocus(other, auto = true))
    }

    @Test
    fun `the user dismissing by other means is the same as the back key`() {
        // 输入法自己的关闭按钮、下拉：界面看到的只是「窗口有焦点时输入法被收起了」。
        val p = autoShown()
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.MANUAL_HIDE))
        assertEquals(none, p.onHostFocus(text, auto = true))
        assertEquals(hide, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
    }

    @Test
    fun `a keyboard that is up with no box to type into is hidden`() {
        // 刚进控制界面时输入法跟着主屏留了一小会儿（在主屏上输完地址就点了「连接」），或者系统自己把它弹了出来：
        // 输入框关着，没有人要它。
        val p = AutoImePolicy()
        assertEquals("输入法没开着就不用收", none, p.onImeWithoutBox())
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(hide, p.onImeWithoutBox())
        assertEquals(AutoImePolicy.Owner.NONE, p.owner)
        assertEquals(none, p.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))
        assertEquals("收起来了就不再收", none, p.onImeWithoutBox())
        // 收完之后规则照旧：点了电脑画面上的输入框就弹。
        assertEquals(show, p.onHostFocus(text, auto = true))
    }

    @Test
    fun `leaving the screen only forgets that the keyboard is up`() {
        val p = autoShown()
        p.onGone()
        assertFalse(p.shown)
        assertTrue(p.inText)
        // 回来之后系统又把它显示出来：还是自己弹的那个。
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.AUTO, p.owner)
    }

    @Test
    fun `the back key does nothing when the keyboard is not up`() {
        val p = AutoImePolicy()
        assertFalse(p.onDismissKey())
        p.onHostFocus(text, auto = false)
        assertFalse("设置关着、没有自动弹出", p.onDismissKey())
        // 输入法被别处打开了（系统自己弹的）：不是自动弹的，但返回键照样能收。
        assertEquals(none, p.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.USER, p.owner)
        assertTrue(p.onDismissKey())
    }

    @Test
    fun `losing the ability to send input hides the keyboard whoever opened it`() {
        // 电脑暂停了控制、连接断开：输入框里的字发不出去，输入框跟着输入法一起收，用户自己开的也一样。
        val auto = autoShown()
        assertEquals(hide, auto.onInputDisabled())
        assertEquals(AutoImePolicy.Owner.NONE, auto.owner)
        assertEquals(none, auto.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))
        assertEquals("已经收起来了就不再收", none, auto.onInputDisabled())

        val user = AutoImePolicy()
        user.onKeyboardButton()
        assertEquals(none, user.onImeVisibility(true, AutoImePolicy.Cause.OTHER))
        assertEquals(AutoImePolicy.Owner.USER, user.owner)
        assertEquals(hide, user.onInputDisabled())
        assertEquals(none, user.onImeVisibility(false, AutoImePolicy.Cause.AUTO_HIDE))
        assertEquals(none, user.onInputDisabled())
    }

    @Test
    fun `the password flag is only set for a password field`() {
        val p = AutoImePolicy()
        assertFalse(p.secure)
        p.onHostFocus(secret, auto = false)
        assertTrue(p.secure)
        p.onHostFocus(text, auto = false)
        assertFalse(p.secure)
        p.onHostFocus(FocusInfo(HostFocus.OTHER, secure = true), auto = false)
        assertFalse(p.secure)
    }
}
