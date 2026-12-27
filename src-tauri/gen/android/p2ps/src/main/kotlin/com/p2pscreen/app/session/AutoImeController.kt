package com.p2pscreen.app.session

import com.p2pscreen.core.input.AutoImePolicy
import com.p2pscreen.core.protocol.FocusInfo
import com.p2pscreen.core.protocol.HostFocus
import com.p2pscreen.core.protocol.SessionState
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把「点了电脑画面上的输入框就弹出输入法」接到会话上：规则在 [AutoImePolicy]，这里负责两件事的时序。
 * 归会话所有（在 [SessionController] 上），界面重建、退出控制界面再进来，规则都不变。
 *
 * - 宿主的焦点报告在会话状态里（[SessionState.focus]），界面每次状态变化时交给 [onState]；
 * - 这台手机每发出去一次点击，宿主都会把点完之后的焦点再报告一次（PROTOCOL.md 8.7）。发出去的点击记在
 *   [noteSent]，下一份报告到的时候拿出来：中间有过点击，这份报告说的就是「点完之后焦点在哪」；
 * - 弹出、收起是界面去做的（[Host]），系统真正把输入法显示出来 / 收起来要晚一些。这段时间里界面收到
 *   的显示状态变化要分得清是自己刚请求的，还是用户在别处开 / 关的，所以自己发过的请求记一小会儿。
 *
 * 输入框（控制界面上打字用的那个，见 core 的 [com.p2pscreen.core.input.ComposeBox]）跟着输入法走（0.2.4）：
 * - 弹输入法就是打开输入框；**输入法收起来了输入框就一起关**，不管是谁收的——返回键、输入法自己的收起键、
 *   切到别的 App、按规则收（焦点离开输入框、不能输入了）、用户点了面板上的「键盘」。没发的文字留在草稿里
 *   （[ComposeBox] 归会话所有，这里不动它），再打开键盘时填回去。返回键的次序：键盘和输入框（一次）→ 控制面板 → 退出；
 * - 输入框开着的时候在电脑画面上点了一下：等宿主把点完之后的焦点报来，焦点还在文字输入框里就不动，
 *   不在就收（见 [onPictureClick]）；
 * - 输入法看得见、输入框却关着：没有人要它，收起（见 [onImeVisible]）。
 *
 * 除 [noteSent]（输入管线所在的线程）之外都只在主线程调用。
 */
class AutoImeController(
    /** 设置「点击输入框时自动弹出键盘」此刻是否开着。 */
    private val autoEnabled: () -> Boolean,
    /** 延时后在主线程执行一段代码，返回取消的办法。 */
    private val later: (delayMs: Long, action: () -> Unit) -> () -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** 控制界面：真正去弹、收输入法。 */
    interface Host {
        fun showIme()

        /** 收起输入法，输入框也一起关掉（按规则收的，或者用户点了面板上的「键盘」）。 */
        fun hideIme()

        /**
         * 只请求收起输入法（返回键）。输入框跟着输入法走：系统报告输入法收起来了之后这里会再调 [boxGone]。
         * 没有自己的实现时和 [hideIme] 一样。
         */
        fun dismissIme() = hideIme()

        /**
         * 输入法已经收起来了（别人收的，或者这里请求收起之后系统报了收起）：输入框跟着它一起关。
         * 输入法不用再去动。没有自己的实现时和 [hideIme] 一样。
         */
        fun boxGone() = hideIme()

        /** 电脑上的焦点是不是密码框：输入法开着的时候换成密码框的输入类型（输入框也按密码框处理）。 */
        fun secureInput(secure: Boolean)
    }

    private val policy = AutoImePolicy()

    /** 这台手机一共发出去过多少次按下鼠标键（点击、拖动）。 */
    private val clicks = AtomicInteger()

    /** 输入框开着：弹输入法的时候打开；输入法收起来（系统报告收起了，或者这里去收）的时候就关。 */
    var boxOpen: Boolean = false
        private set

    /**
     * 输入框是谁开的：用户（面板上的「键盘」），还是规则（点了电脑画面上的输入框）。
     * 电脑上的焦点自己走了的时候，用户开的不动，规则开的收（见 [onState]）。
     */
    private var boxByUser = false

    /**
     * 输入框开着的时候在电脑画面上点了一下，正在等宿主把点完之后的焦点报来（[onPictureClick]）：
     * [clickWaitCancel] 不为 null 就是在等。报告到了由 [onState] 处理；迟迟不报，过 [CLICK_REPORT_WAIT_MS]
     * 按「宿主报不了」处理（[afterClick]）。
     */
    private var clickWaitCancel: (() -> Unit)? = null

    /** 每等一次加一：超时的那个任务只认自己那一次，被后来的一次顶掉、或者等的报告已经到了，就不再起作用。 */
    private var clickWaitGeneration = 0

    /** 上一份焦点报告到的时候的点击数；和 [clicks] 不一样就是中间点过。 */
    private var seenClicks = 0

    /** 界面见过的最后一份报告。 */
    private var lastFocus: FocusInfo? = null

    private var inputWasEnabled = false

    /** 暂停 / 断开之后刚恢复：宿主接下来的第一份报告只是打底，不因此弹出（恢复时它一定把此刻的焦点再报一次）。 */
    private var resumed = false

    private var host: Host? = null

    /** 窗口此刻有没有焦点：没有焦点时输入法被收起不算用户收的（通知栏、别的窗口挡在前面）。 */
    var windowFocused = true

    /**
     * 系统最近一次报告的输入法状态是不是「看得见」。输入法收起来了输入框跟着关，认的是从看得见变成看不见的那一下：
     * 弹出输入法的过程中系统也会报一两次「看不见」（输入框刚放回窗口、面板刚收起，都会再分发一次边衬，那时输入法还没出来），
     * 那不是收起。0.2.4 第一次在模拟器上核对时就是被这样的报告把刚打开的输入框又关掉的：面板上的「键盘」永远打不开键盘。
     */
    private var imeReported = false

    /** 自己发出去、系统还没有确认的请求；确认（或超时）之后清掉。 */
    private var pending: Request? = null
    private var pendingToken = 0
    private var cancelExpiry: (() -> Unit)? = null

    private enum class Request(val done: AutoImePolicy.Cause) {
        SHOW(AutoImePolicy.Cause.OTHER),
        HIDE_BY_RULE(AutoImePolicy.Cause.AUTO_HIDE),
        HIDE_BY_USER(AutoImePolicy.Cause.MANUAL_HIDE),
    }

    /** 这台手机发给电脑的一条消息：记下其中的鼠标键按下。 */
    fun noteSent(text: String) {
        if (text.startsWith(BUTTON_PREFIX) && text.contains(DOWN)) clicks.incrementAndGet()
    }

    /** 界面接上了（或换了一个会话）。会话此刻已经知道的焦点只当打底，不因此弹出。 */
    fun bind(host: Host, state: SessionState) {
        this.host = host
        lastFocus = state.focus
        seenClicks = clicks.get()
        inputWasEnabled = state.inputEnabled
        resumed = false
        imeReported = false
        policy.onHostFocus(if (state.inputEnabled) state.focus else null, autoEnabled(), baseline = state.focus != null)
        host.secureInput(policy.secure)
    }

    /** 界面离开了：之后不再碰输入法。输入法随界面消失。 */
    fun unbind() {
        host = null
        cancelPending()
        cancelClickWait()
        boxOpen = false
        imeReported = false
        policy.onGone()
    }

    /** 会话状态变了。只有焦点报告和「还能不能输入」和这里有关系，其余的（往返延迟之类）不影响。 */
    fun onState(state: SessionState) {
        val focus = state.focus
        if (focus == lastFocus) {
            // 没有新的报告。暂停控制、断开连接时输入法要收起（用户自己弹出来的也一样，输入框跟着关）；
            // 恢复的时候不重放旧的状态，免得自己又弹出来。
            if (state.inputEnabled != inputWasEnabled) {
                inputWasEnabled = state.inputEnabled
                if (!state.inputEnabled) inputDisabled() else resumed = true
            }
            return
        }
        val clicked = clicks.get() != seenClicks
        seenClicks = clicks.get()
        // 这次连接上的第一份报告，或者暂停 / 恢复之后的第一份：只是打底。恢复和那份报告可能在同一次状态变化里
        // 到达（状态是合并之后才交给界面的），所以「上一次还不能输入、现在能了」也算。
        val baseline = lastFocus == null || resumed || (!inputWasEnabled && state.inputEnabled)
        lastFocus = focus
        inputWasEnabled = state.inputEnabled
        resumed = false
        val known = if (state.inputEnabled) focus else null
        var action = policy.onHostFocus(known, autoEnabled(), clicked, baseline)
        if (!state.inputEnabled) {
            inputDisabled()
            return
        }
        // 焦点不在文字输入框里了，输入框还留不留（输入框没开着就留给规则决定输入法）：
        // - 刚在画面上点了一下、正等着这份报告（[onPictureClick]）：[keepsBox]。用户自己用面板弹出来的也收：
        //   他点了别的地方就是不想接着写了。
        // - 不是点出来的（电脑上焦点自己走了）：规则开的收，哪怕输入法还没显示出来、或者被返回键收过；
        //   用户自己开的不管（和 0.2.2 用户开的输入法一样）。
        val tapped = clicked && clickWaitCancel != null
        val keep = when {
            !boxOpen -> true
            tapped -> keepsBox(known)
            else -> known?.state == HostFocus.TEXT || boxByUser
        }
        if (tapped) {
            cancelClickWait()
            log("auto ime: tapped the picture, focus ${known?.state ?: "none"} -> ${if (keep) "box stays" else "box closes"}")
        } else if (boxOpen && known?.state != HostFocus.TEXT) {
            log("auto ime: focus ${known?.state ?: "none"} left the text field by itself -> ${if (keep) "box stays" else "box closes"}")
        }
        if (!keep) action = AutoImePolicy.Action.HIDE
        log("auto ime: report ${known?.state ?: "none"} secure=${known?.secure} clicked=$clicked baseline=$baseline auto=${autoEnabled()} -> $action $status")
        act(action)
        host?.secureInput(policy.secure)
    }

    /**
     * 输入框开着的时候，这台手机在电脑画面上点了一下（触摸层的单击、拖动或长按的按下；面板上的鼠标键不算）。
     *
     * 宿主每收到一次点击都会把点完之后的焦点再报告一次。点的是输入框（哪怕是同一个）：焦点还在输入框里，输入框不动，
     * 省得先关再开地闪一下。点的是别的地方：报告到了就收（[onState]）。宿主报不了（没有辅助功能权限的宿主）：过一会儿
     * 按 [afterClick] 处理。
     */
    fun onPictureClick() {
        if (!boxOpen || host == null) return
        cancelClickWait()
        val generation = ++clickWaitGeneration
        clickWaitCancel = later(CLICK_REPORT_WAIT_MS) { afterClick(generation) }
    }

    private fun cancelClickWait() {
        clickWaitCancel?.invoke()
        clickWaitCancel = null
    }

    /** 等到时限宿主也没有报告（它报不了）。用户自己用面板弹出来的输入框不动：这种宿主本来就看不出焦点在不在输入框里。 */
    private fun afterClick(generation: Int) {
        if (generation != clickWaitGeneration) return
        clickWaitCancel = null
        val keep = !boxOpen || boxByUser
        log("auto ime: tapped the picture, no report within $CLICK_REPORT_WAIT_MS ms -> ${if (keep) "box stays" else "box closes"}")
        if (!keep) closeBox(Request.HIDE_BY_RULE)
    }

    /** 点完之后的焦点是 [focus]：输入框还留不留。 */
    private fun keepsBox(focus: FocusInfo?): Boolean {
        if (focus != null && focus.state == HostFocus.TEXT) return true
        // 宿主判不了焦点在不在输入框里（网页里的输入框、没有辅助功能权限）：用户自己弹出来的输入框不动，按规则弹出来的收
        // （后一种本来就是看到文字输入框的报告才弹的，之后报不出「在输入框里」就是离开了）。
        val blind = focus == null || focus.state == HostFocus.UNKNOWN
        return blind && boxByUser
    }

    /** 用户点了面板上的「键盘」。 */
    fun onKeyboardButton() {
        val action = policy.onKeyboardButton()
        log("auto ime: keyboard button -> $action $status")
        when (action) {
            AutoImePolicy.Action.SHOW -> host?.let {
                boxOpen = true
                boxByUser = true
                request(Request.SHOW) { it.showIme() }
            }
            AutoImePolicy.Action.HIDE -> closeBox(Request.HIDE_BY_USER)
            AutoImePolicy.Action.NONE -> Unit
        }
    }

    /**
     * 返回键：输入法开着就请求收起，返回 true；没开着返回 false，返回键另作他用。
     * 输入框不用另外去关：系统报告输入法收起来了的时候 [onImeVisible] 会把它一起收掉
     * （输入框跟着键盘一起下去，见 [boxGone]）。有的输入法自己就把返回键接过去了（模拟器上的 Gboard 是这样），
     * 这里的请求根本发不出去，那种时候同样只靠那份「收起来了」的报告。
     */
    fun onDismissKey(): Boolean {
        if (!policy.onDismissKey()) return false
        log("auto ime: dismissed by the back key (the box goes with the keyboard) $status")
        host?.let { request(Request.HIDE_BY_USER) { it.dismissIme() } }
        return true
    }

    /** 系统报告输入法的显示状态变了（界面的边衬监听）。 */
    fun onImeVisible(visible: Boolean) {
        val request = pending
        val wasShown = imeReported
        if (visible) imeReported = true
        val cause = when {
            request == Request.SHOW && visible -> AutoImePolicy.Cause.OTHER
            request != null && !visible -> request.done
            // 不是自己请求的：窗口有焦点时是用户自己收的（输入法上的关闭、下拉），没有焦点时是系统收的。
            !visible && windowFocused -> AutoImePolicy.Cause.MANUAL_HIDE
            else -> AutoImePolicy.Cause.OTHER
        }
        if (request != null && ((visible && request == Request.SHOW) || (!visible))) cancelPending()
        val action = policy.onImeVisibility(visible, cause)
        log("auto ime: ime ${if (visible) "shown" else "hidden"} ($cause, pending=$request) -> $action $status")
        act(action)
        // 输入法看得见、输入框却关着、也没有正在收它的请求：没有人要它——要输入法的两条路（规则、面板上的「键盘」）都是
        // 先开输入框再弹输入法，没有输入框它输进去的字也没有地方去。收起来（不然它一直挡着画面）。
        // 会碰到的两种情况：刚进这个界面时它跟着主屏留一小会儿（在主屏上输完地址就点了「连接」，系统要等这个界面报了焦点
        // 才收；2026-12-24 模拟器上它报了「显示着」，不收的话输入框和键盘就一直开着）；输入框关掉之后系统又把它弹回来。
        if (visible && !boxOpen && action == AutoImePolicy.Action.NONE && pending == null && host != null) {
            val unwanted = policy.onImeWithoutBox()
            log("auto ime: the ime is shown with the box closed (nobody asked for it) -> $unwanted $status")
            act(unwanted)
        }
        // 输入框跟着键盘走：输入法收起来了（不管是谁收的），输入框一起关。上面按规则收的那一次已经把 boxOpen 记成 false 了，
        // 这里只处理「别人收的」和「这里只请求了收起输入法」（返回键）这两种。
        // 只认从「看得见」变成「看不见」的那一下（[imeReported]）：弹出输入法的过程中系统报的「看不见」不是收起（见那里的说明）。
        if (!visible && wasShown) {
            imeReported = false
            boxGone()
        }
    }

    /** 输入法已经收起来了：输入框跟着关。不动输入法（它已经收了），没发的文字留在草稿里。 */
    private fun boxGone() {
        if (!boxOpen) return
        boxOpen = false
        boxByUser = false
        cancelClickWait()
        log("auto ime: the keyboard is gone, so is the box $status")
        host?.boxGone()
    }

    /** 规则此刻的状态，给日志用（box：输入框关着，还是谁开的）。 */
    private val status: String
        get() = "(owner=${policy.owner} shown=${policy.shown} inText=${policy.inText} box=${if (!boxOpen) "closed" else if (boxByUser) "user" else "auto"})"

    /** 把规则给出的动作交给界面，并记下自己的请求。 */
    private fun act(action: AutoImePolicy.Action) {
        val h = host ?: return
        when (action) {
            AutoImePolicy.Action.SHOW -> {
                h.secureInput(policy.secure)
                boxOpen = true
                boxByUser = false
                request(Request.SHOW) { h.showIme() }
            }

            AutoImePolicy.Action.HIDE -> closeBox(Request.HIDE_BY_RULE)

            AutoImePolicy.Action.NONE -> Unit
        }
    }

    /**
     * 不能给电脑发输入了（电脑暂停了控制、连接断开）：输入法和输入框一律收，用户自己开的也一样——
     * 这时候输入框里的字发不出去（没发的文字由 ComposeBox 另外交还给用户）。输入法已经收起来了就只关输入框。
     */
    private fun inputDisabled() {
        act(policy.onInputDisabled())
        if (boxOpen) closeBox(Request.HIDE_BY_RULE)
    }

    /** 关输入框。输入法开着就一起收（[kind] 说明是谁收的）；输入法已经收起来了（返回键收的）就直接关，不去动输入法。 */
    private fun closeBox(kind: Request) {
        val h = host ?: return
        boxOpen = false
        cancelClickWait()
        if (policy.shown) request(kind) { h.hideIme() } else h.hideIme()
    }

    /**
     * 关输入框，输入法开着的话一起收（控制界面看不见了：切到别的 App、打开设置页）。没发的文字留在草稿里，
     * 回到界面、再打开键盘时填回去。没接在界面上的时候什么都不做。
     */
    fun closeBox() {
        val h = host ?: return
        if (boxOpen) closeBox(Request.HIDE_BY_USER) else h.hideIme()
    }

    private fun request(kind: Request, run: () -> Unit) {
        cancelPending()
        pending = kind
        val token = ++pendingToken
        // 系统可能不理这个请求（没有输入法、窗口没了焦点）：等一会儿还没动静，就不再把它当成自己发出去的。
        cancelExpiry = later(PENDING_TIMEOUT_MS) {
            if (pendingToken == token) cancelPending()
        }
        log("ime request $kind")
        run()
    }

    private fun cancelPending() {
        cancelExpiry?.invoke()
        cancelExpiry = null
        pending = null
    }

    companion object {
        private const val BUTTON_PREFIX = "{\"type\":\"button\""
        private const val DOWN = "\"down\":true"
        /** 自己发出去的请求最多等这么久；过了还没有显示状态的变化，就不再把它当成自己发出去的。 */
        const val PENDING_TIMEOUT_MS = 1_000L

        /** 在画面上点了一下之后，等宿主报告点完之后的焦点最多这么久。 */
        const val CLICK_REPORT_WAIT_MS = 800L
    }
}
