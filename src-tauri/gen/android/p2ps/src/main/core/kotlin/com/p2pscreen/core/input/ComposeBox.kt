package com.p2pscreen.core.input

/**
 * 控制界面上那个输入框的逻辑（android/docs/compose-box.md）。纯逻辑，不碰 Android：输入框里的文字怎么摆、
 * 输入法怎么接都在界面（RemoteActivity），这里只管「什么时候给电脑发什么」。
 *
 * 输入法的组字、上屏、回删、改写都只改输入框自己，不经过这里。给电脑发的只有两种事，都由用户点了才做：
 * - 「发送」：把输入框里的整段文字原样发出去，然后清空；
 * - 「回车」：先发文字（输入框不空的话），再按一下回车。
 *
 * 没发的文字叫草稿，关掉输入框（返回键、点了画面上别的地方）之后还留着，下次打开还在。电脑上的输入框
 * 是普通文字框还是密码框，草稿各存各的：两种输入框的文字不会串，密码也从不在普通文字框里露出来。
 *
 * 归会话所有，输入管线的闸门会来问它：电脑暂停了控制、连接断开（[handoff]）时还有没发的文字就要交还给用户
 * （提示并复制到手机剪贴板，密码除外）。输入法收起来、切到别的 App、从控制界面退出去都不交还：草稿这次连接里一直在
 * 内存里，再打开键盘时填回去（0.2.4，android/docs/phone-ux.md）。
 *
 * 可能在两个线程上被调用：界面在主线程改文字，输入管线在会话线程上关闸门。每个方法整体上是互斥的。
 */
class ComposeBox(
    /** 现在能不能给电脑发输入（配对闸门开着）。 */
    private val canSend: () -> Boolean,

    /** 发一段文字。短文字正好是一条 `text` 消息（协议单条上限 512 个码点，见 [com.p2pscreen.core.protocol.Proto.MAX_TEXT_CODE_POINTS]）。 */
    private val sendText: (String) -> Unit,

    /** 按一下一个键。 */
    private val sendKey: (Key) -> Unit,
) {
    /** 这段文字要发到电脑上的哪一种输入框。 */
    enum class Kind {
        TEXT,
        PASSWORD,
    }

    /** 「发送」「回车」的结果。 */
    enum class Result {
        /** 发出去了。 */
        SENT,

        /** 输入框是空的，「发送」什么都不做。 */
        EMPTY,

        /** 现在不能给电脑发（电脑暂停了控制、连接断了）：什么都没发，文字还在草稿里。 */
        BLOCKED,
    }

    /** 为什么要把没发的文字交还给用户。 */
    enum class Reason {
        /** 电脑暂停了控制，或者连接断开：这段文字发不出去了。 */
        GATE_CLOSED,
    }

    /** 一段没发的文字。 */
    class Unsent(val text: String, val kind: Kind, val reason: Reason)

    /** 有没发的文字要交还给用户。界面在这里提示，并把不是密码的复制到剪贴板。 */
    var onUnsent: (Unsent) -> Unit = { }

    private var current: Kind = Kind.TEXT
    private val drafts = HashMap<Kind, String>()

    /** 电脑上的输入框此刻是哪一种。 */
    val kind: Kind
        get() = synchronized(this) { current }

    /**
     * 电脑上的焦点换了一种输入框（普通文字框 ↔ 密码框）。返回有没有变。
     * 草稿不动：换过去看到的是那一种的草稿，换回来时原来那种还在。
     */
    fun setKind(kind: Kind): Boolean = synchronized(this) {
        if (kind == current) return false
        current = kind
        true
    }

    /** 输入框里此刻应该显示的文字（这一种输入框的草稿）。 */
    fun draft(): String = synchronized(this) { drafts[current].orEmpty() }

    /** 输入框里的文字变了：界面每一次改动之后把整段文字交过来。关着的时候也记着，下次打开还在。 */
    fun edit(text: String) {
        synchronized(this) { drafts[current] = text }
    }

    /** 「发送」。[text] 是输入框里的整段文字（不给就用上一次交来的）；空的不发。 */
    fun send(text: String = draft()): Result = submit(text, enter = false)

    /** 「回车」：文字不空就先原样发出去，再按一下回车；文字是空的就只按回车。 */
    fun enter(text: String = draft()): Result = submit(text, enter = true)

    private fun submit(text: String, enter: Boolean): Result = synchronized(this) {
        drafts[current] = text
        if (text.isEmpty() && !enter) return Result.EMPTY
        // 关着闸门的时候什么都不能发（回车也不发）：文字留在草稿里，由关闸门时的 handoff 交还。
        if (!canSend()) return Result.BLOCKED
        if (text.isNotEmpty()) {
            sendText(text)
            drafts[current] = ""
        }
        if (enter) sendKey(Key.ENTER)
        Result.SENT
    }

    /**
     * 有没发的文字要交还给用户（[reason] 说明是哪一种情况）。返回交还了哪些，并且逐个告诉 [onUnsent]：
     * 密码框里的也在里面，只是带着 [Kind.PASSWORD]，由界面决定不往剪贴板里放。
     *
     * 交还过的草稿清空：之后草稿里再有文字，是交还之后新写的，下次再交还一遍也不算重复。
     * [onUnsent] 在锁外面调用（它可能去碰界面）。
     */
    fun handoff(reason: Reason): List<Unsent> {
        val unsent: List<Unsent> = synchronized(this) {
            Kind.entries.mapNotNull { kind -> drafts.remove(kind)?.takeIf { it.isNotEmpty() }?.let { Unsent(it, kind, reason) } }
        }
        for (u in unsent) onUnsent(u)
        return unsent
    }
}

/**
 * 输入框里的文字和草稿之间的那一层（纯逻辑；界面拿它接编辑框的文字监听）。
 *
 * - 用户（输入法）改了输入框：每一次改动之后界面调 [onTextChanged]，整段文字记成这一种输入框的草稿；
 * - 代码改输入框：在 [codeChange] 里做。这期间文字监听照样会被触发（框架换输入类型时会把文字重新设一遍），但那不是用户写的，不记。
 *
 * 不隔开的话两种输入框的草稿会串。普通文字框里写着「草稿甲」时电脑上的焦点进了密码框：界面先换了输入框的种类，再把输入框
 * 换成密码类型，框架跟着把「草稿甲」重新设了一遍；这一遍要是记成草稿，它就成了密码框的草稿。换回普通文字框时反过来，
 * 密码框里的字（记在草稿里的是明文）又被记成普通文字框的草稿（2026-12-24 模拟器上就是这样：密码框里一进去就有三个圆点，
 * 换回普通文字框时里面出现了密码的明文）。
 *
 * 只在主线程上用。
 */
class ComposeTextSync(private val box: ComposeBox) {
    /** 此刻有几层代码改动在进行（可以嵌套）。 */
    private var codeChanges = 0

    /** 输入框的文字变了。是用户的改动就记成草稿并返回 true；是代码改的（在 [codeChange] 里）不记，返回 false。 */
    fun onTextChanged(text: String): Boolean {
        if (codeChanges > 0) return false
        box.edit(text)
        return true
    }

    /** 代码要改输入框：这里面的文字变化不写回草稿。中间抛了异常也照常恢复。 */
    fun codeChange(change: () -> Unit) {
        codeChanges++
        try {
            change()
        } finally {
            codeChanges--
        }
    }
}
