package com.p2pscreen.core.input

import com.p2pscreen.core.protocol.FocusInfo
import com.p2pscreen.core.protocol.HostFocus

/**
 * 「点了电脑画面上的输入框就弹出输入法」的规则（PROTOCOL.md 8.7）。纯逻辑，不碰 Android：界面把发生的事
 * 告诉它，它回答接下来该对输入法做什么。
 *
 * 谁弹的输入法归谁管：
 * - 焦点进了文字输入框（别的 → text），或者这台手机刚点了一下、点完焦点在文字输入框里：自动弹出。
 *   设置关着、或者输入法已经开着时不弹；
 * - 焦点离开文字输入框（text → 别的，包括判不了）：自动弹出来的收起，用户自己用控制面板「键盘」弹出来的不动；
 * - 用户手动收起之后，焦点还在这个输入框里时不再自动弹——宿主不重发状态，什么都不会发生；焦点离开再回来
 *   （别的 → text）才重新弹。用户又点了一下输入框也算重新开始（点输入框就是要打字）；
 * - 刚连上时宿主先报告的「此刻焦点在哪」只打底：电脑上的焦点本来就落在输入框里的话，手机不会一连上就弹键盘。
 */
class AutoImePolicy {
    /** 输入法是谁弹出来的。 */
    enum class Owner { NONE, AUTO, USER }

    /** 接下来要对输入法做的事。 */
    enum class Action { NONE, SHOW, HIDE }

    /** 输入法的显示状态为什么变了（界面按自己发过的请求和窗口焦点判断）。 */
    enum class Cause {
        /** 自己按规则收起的。 */
        AUTO_HIDE,

        /** 用户手动收起的（返回键、控制面板）。 */
        MANUAL_HIDE,

        /** 别处发生的：用户用输入法自己的办法收起、系统收起或重新弹出。 */
        OTHER,
    }

    var owner: Owner = Owner.NONE
        private set

    /** 按所知输入法此刻是否开着（系统的显示状态）。 */
    var shown: Boolean = false
        private set

    /** 宿主报告的焦点此刻在文字输入框里。 */
    var inText: Boolean = false
        private set

    /** 焦点在密码框里：输入法要按密码框处理。 */
    var secure: Boolean = false
        private set

    /**
     * 这段焦点里自动弹出来的输入法还要不要。用户手动收起之后是 false：系统之后自己把它弹回来也要收起。
     */
    private var autoWanted = false

    /**
     * 宿主报告了焦点。
     *
     * @param auto 设置「点击输入框时自动弹出键盘」是否开着
     * @param clicked 这台手机在上一份报告之后发出去过点击：宿主每收到一次点击都会把点完之后的焦点再报告一次，
     *   状态没变也报告。焦点还在输入框里的话，这就是用户又点了一下输入框
     * @param baseline 这份报告只打底（这次连接上的第一份，或者界面刚接上会话时的现状），不因此弹出
     */
    fun onHostFocus(focus: FocusInfo?, auto: Boolean, clicked: Boolean = false, baseline: Boolean = false): Action {
        secure = focus?.state == HostFocus.TEXT && focus.secure
        if (focus == null || focus.state != HostFocus.TEXT) {
            inText = false
            autoWanted = false
            // 隐藏着的时候 owner 留着不动：系统如果把自己弹的那个又弹回来，还得认得出是该收起的。
            return if (shown && owner == Owner.AUTO) hide() else Action.NONE
        }
        val fresh = clicked || (!inText && !baseline)
        inText = true
        if (!fresh || !auto || shown) return Action.NONE
        owner = Owner.AUTO
        autoWanted = true
        return Action.SHOW
    }

    /**
     * 不能给电脑发输入了（电脑暂停了控制、连接断开）：输入法一律收起，用户自己用控制面板弹出来的也一样。
     * 这时候输入框里的字发不出去，输入框跟着一起关（没发的文字另由 [ComposeBox] 交还给用户）。
     */
    fun onInputDisabled(): Action = if (shown) hide() else Action.NONE

    /** 用户点了控制面板上的「键盘」：开着就收起（算手动收起），没开就弹出（从此由用户控制）。 */
    fun onKeyboardButton(): Action {
        if (shown) return if (onDismissKey()) Action.HIDE else Action.NONE
        owner = Owner.USER
        autoWanted = false
        return Action.SHOW
    }

    /** 返回键。输入法开着就收起并返回 true；没开着时什么都不做，返回 false。 */
    fun onDismissKey(): Boolean {
        if (!shown) return false
        dismiss()
        return true
    }

    /** 界面要离开了：输入法随之消失。它之后会不会被系统弹回来还不知道，所以只改显示状态。 */
    fun onGone() {
        shown = false
    }

    /**
     * 系统报告输入法的显示状态变了。输入法自己回来（窗口重新拿到焦点之后）时，是自动弹的那个就还按规则管，
     * 不是的话算用户控制的。
     */
    fun onImeVisibility(visible: Boolean, cause: Cause): Action {
        if (visible == shown) return Action.NONE
        shown = visible
        if (visible) {
            if (owner == Owner.AUTO) return if (autoWanted) Action.NONE else hide()
            owner = Owner.USER
            return Action.NONE
        }
        when (cause) {
            // 请求收起的时候已经处理过了
            Cause.AUTO_HIDE -> Unit
            Cause.MANUAL_HIDE -> dismiss()
            // 系统收起的（窗口没了焦点、界面离开）：用户没有表态，回来时还按原来的规则
            Cause.OTHER -> Unit
        }
        return Action.NONE
    }

    /**
     * 输入法开着，却没有可以输字的地方（控制界面上的输入框关着）。要输入法的两条路——按规则弹、用户点控制面板上的「键盘」——
     * 都是先开输入框再弹输入法，所以这是没有人要的：收起，不管它记在谁的名下。不然它白白挡着画面，输进去的字也没有地方去。
     */
    fun onImeWithoutBox(): Action = if (shown) hide() else Action.NONE

    private fun hide(): Action {
        owner = Owner.NONE
        autoWanted = false
        return Action.HIDE
    }

    /** 用户自己收起的：这段焦点里不再自动弹，系统之后把它弹回来也要收起。用户用控制面板弹的那个则不再管。 */
    private fun dismiss() {
        autoWanted = false
        if (owner != Owner.AUTO) owner = Owner.NONE
    }
}
