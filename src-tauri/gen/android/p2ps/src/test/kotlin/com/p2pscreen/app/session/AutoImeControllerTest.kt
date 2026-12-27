package com.p2pscreen.app.session

import com.p2pscreen.core.protocol.FocusInfo
import com.p2pscreen.core.protocol.HostFocus
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.SessionEvent
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionReducer
import com.p2pscreen.core.protocol.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「点了电脑画面上的输入框就弹出输入法和输入框」在会话这一侧的时序：哪份焦点报告对应哪次点击，
 * 系统报告的显示状态是自己的请求还是用户在别处开 / 关的，输入框什么时候跟着输入法开、什么时候关。
 */
class AutoImeControllerTest {
    private val text = FocusInfo(HostFocus.TEXT)
    private val secret = FocusInfo(HostFocus.TEXT, secure = true)
    private val other = FocusInfo(HostFocus.OTHER)
    private val unknown = FocusInfo(HostFocus.UNKNOWN)

    private class FakeHost : AutoImeController.Host {
        /** 按顺序记下弹、收；输入类型的设置另记。 */
        val calls = ArrayList<String>()
        var secure: Boolean? = null

        override fun showIme() {
            calls += "show"
        }

        override fun hideIme() {
            calls += "hide"
        }

        override fun dismissIme() {
            calls += "dismiss"
        }

        override fun boxGone() {
            calls += "box gone"
        }

        override fun secureInput(secure: Boolean) {
            this.secure = secure
        }
    }

    /** 假的延时任务：到时间由测试推进。 */
    private class Clock {
        private class Entry(val at: Long, val action: () -> Unit) {
            var cancelled = false
        }

        private var now = 0L
        private val entries = ArrayList<Entry>()

        fun later(delayMs: Long, action: () -> Unit): () -> Unit {
            val entry = Entry(now + delayMs, action)
            entries += entry
            return { entry.cancelled = true }
        }

        fun advance(ms: Long) {
            now += ms
            for (entry in entries.toList()) {
                if (!entry.cancelled && entry.at <= now) {
                    entry.cancelled = true
                    entry.action()
                }
            }
        }
    }

    private class Rig(auto: Boolean = true) {
        val host = FakeHost()
        val clock = Clock()
        val logs = ArrayList<String>()

        /** [report] 模拟宿主又报了一份（状态可能没变）。 */
        var reports = 0

        val controller = AutoImeController(
            autoEnabled = { auto },
            later = clock::later,
            log = { logs += it },
        )

        /** 已配对、宿主报过 [focus]（第一份打底的之后）。 */
        fun pairedWith(vararg focus: FocusInfo): SessionState {
            var s = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
            s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.TOKEN))
            s = SessionReducer.reduce(s, SessionEvent.PairConfirmSent)
            s = SessionReducer.reduce(s, SessionEvent.Paired(control = true, features = emptySet(), host = null))
            for (f in focus) s = report(s, f)
            return s
        }

        /** 在 [s] 之上再来一份报告。 */
        fun report(s: SessionState, focus: FocusInfo): SessionState = SessionReducer.reduce(s, SessionEvent.Focus(focus.state, focus.secure))

        /** 弹、收、返回键收的次序（打开输入框不算）。 */
        fun showHide() = host.calls.filter { it == "show" || it == "hide" || it == "dismiss" }
    }

    private val click = """{"type":"button","button":"left","down":true}"""
    private val release = """{"type":"button","button":"left","down":false}"""

    @Test
    fun `tapping into a text field shows the keyboard and leaving the field hides it`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        assertEquals(emptyList<String>(), r.showHide())

        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())
        r.controller.onImeVisible(true)

        s = r.report(s, other)
        r.controller.onState(s)
        assertEquals(listOf("show", "hide"), r.showHide())
        r.controller.onImeVisible(false)

        // 密码框：弹之前先把输入类型告诉输入法。
        s = r.report(s, secret)
        r.controller.onState(s)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
        assertEquals(true, r.host.secure)
    }

    @Test
    fun `the first report of a connection is only a baseline`() {
        val r = Rig()
        var s = r.pairedWith()
        r.controller.bind(r.host, s)

        // 电脑上的焦点本来就在输入框里：手机不会一连上就弹键盘。
        s = r.report(s, text)
        r.controller.onState(s)
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(emptyList<String>(), r.showHide())

        // 用户点了一下这个输入框：宿主把同样的状态又报了一次，这时才弹。
        r.controller.noteSent(click)
        r.controller.noteSent(release)
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())
    }

    @Test
    fun `coming back to the screen does not pop the keyboard either`() {
        val r = Rig()
        val s = r.pairedWith(other, text, text)
        // 界面重新接上会话时已经知道焦点在输入框里：只当打底。
        r.controller.bind(r.host, s)
        r.controller.onState(s)
        assertEquals(emptyList<String>(), r.showHide())

        r.controller.noteSent(click)
        r.controller.onState(r.report(s, text))
        assertEquals(listOf("show"), r.showHide())
    }

    @Test
    fun `a click waits for the next report and other messages are not clicks`() {
        val r = Rig()
        var s = r.pairedWith(text)
        r.controller.bind(r.host, s)
        // 状态里的其它变化（往返延迟）不是报告，点击留着等下一份。
        r.controller.noteSent(click)
        r.controller.onState(s.copy(roundTripMs = 12))
        assertEquals(emptyList<String>(), r.showHide())
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())

        // 移动、松开、按键都不算点击。
        val q = Rig()
        var t = q.pairedWith(text)
        q.controller.bind(q.host, t)
        // 输入框和输入法是用户用面板上的「键盘」弹出来的，又被返回键收了（输入框跟着没了）。
        q.controller.onKeyboardButton()
        q.controller.onImeVisible(true)
        q.controller.onDismissKey()
        q.controller.onImeVisible(false)
        for (message in listOf("""{"type":"move","x":0.5,"y":0.5}""", release, """{"type":"key","key":"tab","down":true}""", """{"type":"text","text":"a"}""")) {
            q.controller.noteSent(message)
        }
        t = q.report(t, text)
        q.controller.onState(t)
        assertEquals(listOf("show", "dismiss"), q.showHide())
        // 拖动（按下之后很久才松开）落在一个输入框上也会让它得到焦点：算点击。
        q.controller.noteSent(click)
        t = q.report(t, text)
        q.controller.onState(t)
        assertEquals(listOf("show", "dismiss", "show"), q.showHide())
    }

    @Test
    fun `after the back key the keyboard stays away until focus returns or the user taps again`() {
        val r = Rig()
        var s = r.pairedWith(text)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)

        // 返回键：收起。系统报告收起来了：输入框跟着没了（不用再去关输入框）。
        assertTrue(r.controller.onDismissKey())
        assertEquals(listOf("show", "dismiss"), r.showHide())
        r.controller.onImeVisible(false)
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })
        assertFalse(r.controller.boxOpen)
        assertFalse("输入法已经收起来了", r.controller.onDismissKey())

        // 焦点没变，宿主又报了一次同样的状态：不弹。
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show", "dismiss"), r.showHide())

        // 焦点离开：输入框已经跟着键盘没了，没有东西要收（不再多一次收输入法）。再回来：弹。
        s = r.report(s, other)
        r.controller.onState(s)
        assertEquals(listOf("show", "dismiss"), r.showHide())
        assertFalse(r.controller.boxOpen)
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show", "dismiss", "show"), r.showHide())
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `a keyboard the user dismissed some other way is treated the same`() {
        val r = Rig()
        var s = r.pairedWith(text)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)

        // 输入法自己的关闭按钮：界面只看到窗口有焦点时输入法被收起了，而且不是自己请求的。
        r.controller.onImeVisible(false)
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())
    }

    @Test
    fun `the keyboard opened from the panel is the user's`() {
        val r = Rig(auto = false)
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(true)

        // 焦点进出输入框：不碰。设置关着也一样不会自己弹。
        s = r.report(s, text)
        r.controller.onState(s)
        s = r.report(s, other)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())

        r.controller.onKeyboardButton()
        assertEquals(listOf("show", "hide"), r.showHide())
        r.controller.onImeVisible(false)
        assertFalse(r.controller.onDismissKey())
    }

    @Test
    fun `with the setting off focus reports never show the keyboard`() {
        val r = Rig(auto = false)
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        assertEquals(emptyList<String>(), r.showHide())
    }

    @Test
    fun `pausing control hides an auto keyboard and resuming does not bring it back`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)

        val paused = SessionReducer.reduce(s, SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null))
        assertEquals(SessionPhase.PAUSED, paused.phase)
        r.controller.onState(paused)
        assertEquals(listOf("show", "hide"), r.showHide())
        r.controller.onImeVisible(false)

        // 宿主恢复控制时会把此刻的焦点再报一次（还是那个输入框）：只当打底。
        val resumed = SessionReducer.reduce(r.report(paused, text), SessionEvent.HostState(control = true, reason = null, quality = null, display = null, displays = null))
        assertTrue(resumed.inputEnabled)
        r.controller.onState(resumed)
        assertEquals(listOf("show", "hide"), r.showHide())
    }

    @Test
    fun `after resuming the host sends control first and the focus report separately`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)
        val paused = SessionReducer.reduce(s, SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(paused)
        r.controller.onImeVisible(false)
        assertEquals(listOf("show", "hide"), r.showHide())

        // 真宿主恢复的顺序：先发 host-state（控制恢复），焦点报告晚几毫秒到。
        var back = SessionReducer.reduce(paused, SessionEvent.HostState(control = true, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(back)
        back = r.report(back, text)
        r.controller.onState(back)
        assertEquals("恢复之后的第一份报告只是打底", listOf("show", "hide"), r.showHide())
        // 焦点离开再回来：弹
        back = r.report(back, other)
        r.controller.onState(back)
        back = r.report(back, text)
        r.controller.onState(back)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
        r.controller.onImeVisible(true)
    }

    @Test
    fun `after resuming the state can arrive as one update with both the control and the report`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)
        val paused = SessionReducer.reduce(s, SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(paused)
        r.controller.onImeVisible(false)
        assertEquals(listOf("show", "hide"), r.showHide())

        // 界面读到的是合并之后的状态：控制恢复和那份焦点报告在同一次 onState 里。
        val merged = SessionReducer.reduce(r.report(paused, text), SessionEvent.HostState(control = true, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(merged)
        assertEquals(listOf("show", "hide"), r.showHide())
        var back = r.report(merged, other)
        r.controller.onState(back)
        back = r.report(back, text)
        r.controller.onState(back)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
    }

    @Test
    fun `after resuming a tap on the same field shows the keyboard before any other report`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)
        val paused = SessionReducer.reduce(s, SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(paused)
        r.controller.onImeVisible(false)
        var back = SessionReducer.reduce(paused, SessionEvent.HostState(control = true, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(back)

        // 恢复的报告还没到，用户就点了一下画面：宿主补报的那一份说的是点完之后的位置。
        r.controller.noteSent(click)
        r.controller.noteSent(release)
        back = r.report(back, text)
        r.controller.onState(back)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
    }

    @Test
    fun `a keyboard hidden while the window has no focus is not the user's doing`() {
        val r = Rig()
        var s = r.pairedWith(text)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)

        // 通知栏拉下来：系统把输入法收了。输入框跟着键盘走，规则那一路把它收掉（hide）。收回去之后系统又把输入法弹回来：
        // 还是规则自己的（不按用户手动收的算）。
        r.controller.windowFocused = false
        r.controller.onImeVisible(false)
        r.controller.windowFocused = true
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "hide"), r.showHide())

        // 没有焦点的时候焦点已经离开了输入框：输入框先关（输入法已经收起来了）；系统把它弹回来时规则说收。
        r.controller.windowFocused = false
        r.controller.onImeVisible(false)
        s = r.report(s, other)
        r.controller.onState(s)
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
        r.controller.windowFocused = true
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "hide", "hide"), r.showHide())
        assertFalse("输入框没有先开再关", r.controller.boxOpen)
        r.controller.onImeVisible(false)
    }

    @Test
    fun `a visibility change is recognised as the answer to our own request only for a second`() {
        val r = Rig()
        val s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onKeyboardButton()
        assertTrue(r.logs.last().contains("ime request SHOW"))
        // 输入法慢了：自己的请求还在等，这次的显示就是它的结果。
        r.clock.advance(999)
        r.controller.onImeVisible(true)
        assertTrue(r.logs.last(), r.logs.last().contains("pending=SHOW"))
        // 返回键收起：系统报告已经收起时，这次的请求还在。
        assertTrue(r.controller.onDismissKey())
        r.controller.onImeVisible(false)
        // 最后一行是「输入框跟着没了」，它前面那一行才是规则对这次报告的判断。
        val judged = r.logs.takeLast(2).joinToString(" / ")
        assertTrue(judged, judged.contains("MANUAL_HIDE"))
        assertTrue(judged, judged.contains("pending=HIDE_BY_USER"))

        // 系统一秒钟都没有理会的请求不再算数：之后的显示状态变化都不是它引起的。
        r.controller.onKeyboardButton()
        r.clock.advance(1_000)
        r.controller.onImeVisible(true)
        assertTrue(r.logs.last(), r.logs.last().contains("pending=null"))
        assertTrue(r.logs.last(), r.logs.last().contains("owner=USER"))
    }

    @Test
    fun `the keyboard the system brings back after the user dismissed it is hidden`() {
        val r = Rig()
        var s = r.pairedWith(secret)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, secret)
        r.controller.onState(s)
        r.controller.onImeVisible(true)
        r.controller.onDismissKey()
        r.controller.onImeVisible(false)
        // 窗口重新拿到焦点，系统自己把它弹了回来：用户收过，收起。
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "dismiss", "hide"), r.showHide())
        r.controller.onImeVisible(false)
        assertEquals("密码框的标记每份报告都交给界面", true, r.host.secure)
    }

    // ------------------------------------------------------------ 输入框（0.2.3）

    /** 弹着输入法的输入框，连同它此刻的会话状态（接着往下报焦点用）。 */
    private data class OpenBox(val r: Rig, var s: SessionState)

    /** 已配对，点了画面上的输入框：输入框和输入法自动弹着。 */
    private fun openAutoBox(): OpenBox {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        s = r.tap(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)
        assertEquals(listOf("show"), r.showHide())
        assertTrue(r.controller.boxOpen)
        return OpenBox(r, s)
    }

    /** 在电脑画面上点了一下，宿主把点完之后的焦点报了回来。 */
    private fun Rig.tap(s: SessionState, focus: FocusInfo): SessionState {
        controller.noteSent(click)
        controller.noteSent(release)
        controller.onPictureClick()
        return report(s, focus)
    }

    @Test
    fun `the box opens with the keyboard and closes with it`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        assertFalse(r.controller.boxOpen)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        assertTrue(r.controller.boxOpen)
        r.controller.onImeVisible(true)
        s = r.report(s, other)
        r.controller.onState(s)
        assertFalse("焦点离开输入框：输入框和输入法一起关", r.controller.boxOpen)
        r.controller.onImeVisible(false)
    }

    @Test
    fun `focus leaving before the keyboard is shown closes the box too`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        assertTrue(r.controller.boxOpen)
        // 系统还没报告输入法显示出来，电脑上的焦点就走了（输入法可能根本弹不出来）：输入框已经打开了，照样收。
        s = r.report(s, other)
        r.controller.onState(s)
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("show", "hide"), r.showHide())
        // 之后系统才说输入法显示出来了：规则说收（autoWanted 已经没了），输入框不再打开。
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "hide", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
        r.controller.onImeVisible(false)
        assertEquals(listOf("show", "hide", "hide"), r.showHide())
    }

    @Test
    fun `a keyboard shown with the box closed is hidden instead of being given a box`() {
        // 刚进控制界面：输入法跟着主屏留了一小会儿（在主屏上输完地址就点了「连接」）。输入框关着，没有人要它。
        val r = Rig()
        val s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onImeVisible(true)
        assertEquals(listOf("hide"), r.showHide())
        assertFalse("不打开输入框", r.controller.boxOpen)
        assertTrue(r.logs.any { it.contains("the ime is shown with the box closed (nobody asked for it) -> HIDE") })
        // 收起的请求还没被确认，输入法又报了一次「显示着」：不去收第二次。
        r.controller.onImeVisible(true)
        assertEquals(listOf("hide"), r.showHide())
        r.controller.onImeVisible(false)
        assertEquals(listOf("hide"), r.showHide())
        assertFalse(r.controller.boxOpen)

        // 收完之后规则照旧：点电脑画面上的输入框，输入框和输入法一起打开；开着的时候报「显示着」不会被收。
        r.controller.noteSent(click)
        r.controller.onState(r.report(s, text))
        assertTrue(r.controller.boxOpen)
        r.controller.onImeVisible(true)
        assertEquals(listOf("hide", "show"), r.showHide())
    }

    @Test
    fun `a keyboard still shown after an unconfirmed hide is hidden again`() {
        // 输入框收了，请求也发出去了，系统一直没有回音；之后输入法又报了一次「显示着」：再收一次。
        val (r, s0) = openAutoBox()
        r.controller.onState(r.report(s0, other))
        assertEquals(listOf("show", "hide"), r.showHide())
        r.clock.advance(AutoImeController.PENDING_TIMEOUT_MS)
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "hide", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `a report arriving after the keyboard was dismissed finds no box`() {
        // 返回键收起输入法：输入框跟着输入法一起没了（0.2.4）。之后电脑上的焦点自己离开输入框：没有什么可收的了。
        val (a, a0) = openAutoBox()
        a.controller.onDismissKey()
        a.controller.onImeVisible(false)
        assertFalse(a.controller.boxOpen)
        a.controller.onState(a.report(a0, other))
        assertEquals(listOf("show", "dismiss"), a.showHide())
        assertEquals(listOf("box gone"), a.host.calls.filter { it == "box gone" })

        // 用户自己用面板上的「键盘」开的：电脑上的焦点怎么变都不管，输入法收起来输入框才跟着没了。
        val u = Rig(auto = false)
        val us = u.pairedWith(unknown)
        u.controller.bind(u.host, us)
        u.controller.onKeyboardButton()
        u.controller.onImeVisible(true)
        assertTrue(u.controller.boxOpen)
        u.controller.onState(u.report(us, other))
        assertTrue(u.controller.boxOpen)
        u.controller.onImeVisible(false)
        assertFalse(u.controller.boxOpen)
        assertEquals(listOf("show"), u.showHide())
        assertEquals(listOf("box gone"), u.host.calls.filter { it == "box gone" })
    }

    @Test
    fun `the back key dismisses the keyboard and the box goes with it`() {
        val (r, _) = openAutoBox()
        assertTrue(r.controller.onDismissKey())
        assertEquals(listOf("show", "dismiss"), r.showHide())
        // 系统还没报告输入法收起来：输入框还在，跟着键盘一起下去。
        assertTrue(r.controller.boxOpen)
        assertTrue("这时候还没有去关输入框", r.host.calls.none { it == "box gone" })

        // 系统报告收起来了：输入框一起没了。输入法已经收了，不再去动它。
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("show", "dismiss"), r.showHide())
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })
        // 再来一份「收起来了」不重复做。
        r.controller.onImeVisible(false)
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })

        // 输入法和输入框都没开着：返回键不归这里管（界面去收面板，或者算退出）。
        assertFalse(r.controller.onDismissKey())
        assertEquals(listOf("show", "dismiss"), r.showHide())
    }

    @Test
    fun `the keyboard dismissed by its own button takes the box with it`() {
        // 输入法自己的收起键：这里没有发过请求，只收到系统「收起来了」的报告。
        val (r, _) = openAutoBox()
        assertTrue(r.controller.boxOpen)
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)
        assertEquals("没有再去请求收起（它已经收了）", listOf("show"), r.showHide())
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })
    }

    /** 已请求弹出输入法，系统还没有报告它看得见。面板上的「键盘」（[byButton]）或者规则（点了电脑画面上的输入框）。 */
    private fun keyboardComingUp(byButton: Boolean): Rig {
        val r = Rig(auto = !byButton)
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        if (byButton) r.controller.onKeyboardButton() else s = r.tap(s, text).also { r.controller.onState(it) }
        assertEquals(listOf("show"), r.showHide())
        assertTrue(r.controller.boxOpen)
        return r
    }

    @Test
    fun `a hidden report while the keyboard is still coming up does not take the box away`() {
        // 弹出输入法的过程中系统也会报「看不见」（输入框刚放回窗口时又分发了一次边衬，输入法还没出来）。这不是收起。
        // 2026-12-25 模拟器上：面板上的「键盘」打开输入框，0.4 秒后这样一份报告把输入框又关了，输入法弹出之后发现没人要它、又收起。
        for (byButton in listOf(false, true)) {
            val label = if (byButton) "面板上的「键盘」" else "规则弹出"
            val r = keyboardComingUp(byButton)
            r.controller.onImeVisible(false)
            assertTrue("$label：请求还挂着的时候报了「看不见」，输入框还在", r.controller.boxOpen)
            assertTrue(label, r.host.calls.none { it == "box gone" })
            // 请求等过了时限被清掉之后又来一份「看不见」（输入法出来得慢）：还是没有从看得见变成看不见，不算收起。
            r.clock.advance(AutoImeController.PENDING_TIMEOUT_MS)
            r.controller.onImeVisible(false)
            assertTrue("$label：请求过期之后又报了「看不见」，输入框还在", r.controller.boxOpen)
            assertTrue(label, r.host.calls.none { it == "box gone" })
            assertEquals("$label：没有去收输入法", listOf("show"), r.showHide())

            // 输入法出来了，之后收起来（键盘自己的收起键）：这时输入框才跟着没了。
            r.controller.onImeVisible(true)
            assertTrue(label, r.controller.boxOpen)
            r.controller.onImeVisible(false)
            assertFalse("$label：输入法收起来了，输入框跟着没了", r.controller.boxOpen)
            assertEquals(label, listOf("box gone"), r.host.calls.filter { it == "box gone" })
            // 之后再来的「看不见」不重复做。
            r.controller.onImeVisible(false)
            assertEquals(label, listOf("box gone"), r.host.calls.filter { it == "box gone" })
        }
    }

    @Test
    fun `the keyboard hidden because the window lost focus takes the box with it too`() {
        // 切到别的 App、拉下通知栏：窗口没了焦点，输入法被系统收起（不是用户收的）。
        val (r, _) = openAutoBox()
        r.controller.windowFocused = false
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("show"), r.showHide())
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })
    }

    @Test
    fun `opening the keyboard again after it was dismissed opens the box again`() {
        val (r, s0) = openAutoBox()
        r.controller.onDismissKey()
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)

        // 从面板点「键盘」：输入框和输入法一起打开，从此由用户控制；收起来输入框同样跟着没了。
        r.controller.onKeyboardButton()
        assertEquals(listOf("show", "dismiss", "show"), r.showHide())
        assertTrue(r.controller.boxOpen)
        r.controller.onImeVisible(true)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("show", "dismiss", "show", "hide"), r.showHide())

        // 再去点电脑画面上的输入框：输入框和输入法又打开（没发的文字由 ComposeBox 留着，这里不管）。
        r.controller.onState(r.tap(s0, text))
        assertEquals(listOf("show", "dismiss", "show", "hide", "show"), r.showHide())
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `tapping another text field with the box open keeps it`() {
        val (r, s0) = openAutoBox()
        // 宿主报告点完之后焦点还在输入框里（哪怕是另一个输入框，状态一样）：不关，等一会儿也不会关。
        r.controller.onState(r.tap(s0, text))
        assertTrue(r.controller.boxOpen)
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS)
        assertEquals(listOf("show"), r.showHide())
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `tapping elsewhere on the picture closes the box`() {
        val (r, s0) = openAutoBox()
        r.controller.onState(r.tap(s0, other))
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `a password report after a tap keeps the box`() {
        val (r, s0) = openAutoBox()
        r.controller.onState(r.tap(s0, secret))
        assertTrue(r.controller.boxOpen)
        assertEquals(true, r.host.secure)
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS)
        assertEquals(listOf("show"), r.showHide())
    }

    @Test
    fun `without a report an automatic box closes after the wait`() {
        val (r, _) = openAutoBox()
        r.controller.onPictureClick()
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS - 1)
        assertEquals(listOf("show"), r.showHide())
        r.clock.advance(1)
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `without a report a box opened from the panel stays`() {
        val (r, _) = openAutoBox()
        // 关掉，再用面板上的「键盘」打开：这一次是用户开的。
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(false)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(true)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
        r.controller.onPictureClick()
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS)
        assertEquals(listOf("show", "hide", "show"), r.showHide())
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `when the host cannot tell a user box stays and an automatic box closes`() {
        // 宿主报不出焦点在不在输入框里（网页里的输入框）：用户自己开的不动……
        val u = Rig(auto = false)
        val us = u.pairedWith(unknown)
        u.controller.bind(u.host, us)
        u.controller.onKeyboardButton()
        u.controller.onImeVisible(true)
        u.controller.onState(u.tap(us, unknown))
        assertEquals(listOf("show"), u.showHide())
        assertTrue(u.controller.boxOpen)

        // ……按规则弹出来的收（之后报不出「在输入框里」，就是离开了）。
        val (a, a0) = openAutoBox()
        a.controller.onState(a.tap(a0, unknown))
        assertEquals(listOf("show", "hide"), a.showHide())
    }

    @Test
    fun `a user box also closes when the picture is tapped outside a text field`() {
        val r = Rig(auto = false)
        val s = r.pairedWith(unknown)
        r.controller.bind(r.host, s)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(true)
        assertTrue(r.controller.boxOpen)
        r.controller.onState(r.tap(s, other))
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `only the latest tap is waited for`() {
        val (r, _) = openAutoBox()
        r.controller.onPictureClick()
        r.clock.advance(400)
        r.controller.onPictureClick()
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS - 1)
        assertTrue("第一次的时限到了，但已经被第二次顶掉", r.controller.boxOpen)
        assertEquals(listOf("show"), r.showHide())
        r.clock.advance(1)
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("show", "hide"), r.showHide())
    }

    @Test
    fun `a tap while the box is closed starts no wait`() {
        val r = Rig()
        val s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onState(r.tap(s, text))
        assertEquals(listOf("show"), r.showHide())
        r.clock.advance(AutoImeController.CLICK_REPORT_WAIT_MS)
        assertEquals("输入框关着的时候点的：那份报告就是普通的点击，不留给超时", listOf("show"), r.showHide())
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `tapping a text field after the keyboard was dismissed shows the keyboard and the box again`() {
        // 返回键收起输入法（输入框跟着没了），用户去点画面上的输入框：输入框和输入法重新打开。
        val (r, s0) = openAutoBox()
        r.controller.onDismissKey()
        r.controller.onImeVisible(false)
        assertFalse(r.controller.boxOpen)
        r.controller.onState(r.tap(s0, text))
        assertEquals(listOf("show", "dismiss", "show"), r.showHide())
        assertTrue(r.controller.boxOpen)
        r.controller.onImeVisible(true)
        assertTrue(r.controller.boxOpen)
    }

    @Test
    fun `tapping elsewhere after the keyboard was dismissed leaves the keyboard alone`() {
        // 输入框已经跟着输入法没了：之后再点画面上别的地方，没有什么可收的，也不去动输入法。
        val (r, s0) = openAutoBox()
        r.controller.onDismissKey()
        r.controller.onImeVisible(false)
        r.controller.onState(r.tap(s0, other))
        assertEquals(listOf("show", "dismiss"), r.showHide())
        assertFalse(r.controller.boxOpen)
        assertEquals(listOf("box gone"), r.host.calls.filter { it == "box gone" })
    }

    @Test
    fun `a tap on the picture while the keyboard is open still waits for the focus report`() {
        // 键盘开着（输入框在）的时候点画面：规则和 0.2.3 一样，等宿主把点完之后的焦点报来再决定输入框留不留。
        val (r, s0) = openAutoBox()
        r.controller.onState(r.tap(s0, other))
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `a keyboard hidden while no box is open leaves no box to close`() {
        // 输入框没开着的时候输入法收起来：什么都不做（没有「输入框跟着没了」这一步）。
        val r = Rig()
        val s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onImeVisible(false)
        assertEquals(emptyList<String>(), r.host.calls)
    }

    @Test
    fun `losing the ability to send input closes a box the user opened too`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(true)
        assertTrue(r.controller.boxOpen)

        val paused = SessionReducer.reduce(s, SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null))
        r.controller.onState(paused)
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
    }

    @Test
    fun `the keyboard button in the panel closes the box with the keyboard`() {
        val r = Rig()
        var s = r.pairedWith(other)
        r.controller.bind(r.host, s)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(true)
        assertTrue(r.controller.boxOpen)
        r.controller.onKeyboardButton()
        r.controller.onImeVisible(false)
        assertEquals(listOf("show", "hide"), r.showHide())
        assertFalse(r.controller.boxOpen)
        // 输入框在请求收起的时候就已经关了：系统报告收起来之后不重复做。
        assertTrue(r.host.calls.none { it == "box gone" })
    }

    @Test
    fun `closing the box is forgotten when the screen leaves`() {
        val (r, _) = openAutoBox()
        r.controller.unbind()
        assertFalse(r.controller.boxOpen)
        r.controller.closeBox()
        r.controller.onImeVisible(true)
        assertEquals("界面走了之后不去碰输入框", listOf("show"), r.showHide())
    }

    @Test
    fun `unbinding stops the controller from touching the keyboard`() {
        val r = Rig()
        var s = r.pairedWith(text)
        r.controller.bind(r.host, s)
        r.controller.noteSent(click)
        s = r.report(s, text)
        r.controller.onState(s)
        r.controller.onImeVisible(true)

        // 界面走了（切到设置页，会话还在）：之后焦点怎么变都不去碰输入法。
        r.controller.unbind()
        r.controller.onKeyboardButton()
        assertFalse(r.controller.onDismissKey())
        s = r.report(s, other)
        r.controller.onState(s)
        assertEquals(listOf("show"), r.showHide())

        // 回来的时候还连着：不弹。
        r.controller.bind(r.host, r.report(s, text))
        r.controller.onState(r.report(s, text))
        assertEquals(listOf("show"), r.showHide())
    }
}
