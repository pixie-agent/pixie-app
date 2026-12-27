package com.p2pscreen.core.protocol

/** 会话阶段。 */
enum class SessionPhase {
    /** 没有会话。 */
    IDLE,

    /** 正在连接信令服务。 */
    CONNECTING,

    /** 信令已连上，正在协商 WebRTC（等 config / offer、ICE）。 */
    NEGOTIATING,

    /**
     * DataChannel 已打开，但还没有配对：没有可用的配对凭据（等用户输入配对码），
     * 或者上一次配对没有成功（[SessionState.pairError]）。这时候不能发送任何输入。
     */
    AWAITING_PAIR,

    /** 配对进行中（pair-start → pair-srp → pair-confirm → paired），走到哪一步见 [SessionState.pairing]。 */
    PAIRING,

    /** 已配对，可以控制。 */
    PAIRED,

    /** 已配对，但宿主暂停了远程控制。 */
    PAUSED,

    /** 断线，正在重连。 */
    RECONNECTING,

    /** 会话结束。原因见 [SessionState.endCause]。 */
    ENDED,
}

/** 配对进行中（[SessionPhase.PAIRING]）走到了哪一步。 */
enum class PairStage {
    /** 已发 pair-start，等宿主的 pair-srp。 */
    STARTED,

    /** 已发 pair-confirm（手机的证明），等宿主的 paired 并校验 m2。 */
    CONFIRMED,
}

/** 一次进行中的配对：用的是哪个秘密、走到了哪一步。 */
data class Pairing(val method: PairMethod, val stage: PairStage)

/**
 * 宿主最近一次报告的键盘焦点（PROTOCOL.md 8.7）。宿主不支持、或者还没报告过时 [SessionState.focus] 为 null。
 *
 * @property reports 这次连接上一共收到了几份报告。手机点过输入框之后，宿主会把点完的焦点再报告一次，状态可能没变：
 *   每份报告都让这个数加一，界面才看得出「又来了一份」（状态相同的值不会通知到观察者）。
 */
data class FocusInfo(val state: HostFocus, val secure: Boolean = false, val reports: Int = 1) {
    /** 是不是同一份焦点状态（不管第几次报告）。 */
    fun sameStateAs(other: FocusInfo?): Boolean = other != null && state == other.state && secure == other.secure
}

/** 会话结束的原因。 */
enum class EndCause {
    /** 用户主动断开。 */
    USER,

    /** 宿主退出 / 重启。 */
    HOST_SHUTDOWN,

    /** 宿主界面上断开了这台设备。宿主同时更换了配对码和令牌：要重新扫描电脑上当前的二维码。 */
    CONTROL_REVOKED,

    /** 宿主接入的设备已满。 */
    TOO_MANY_DEVICES,

    /** 这一条连接上配对失败了 5 次，宿主用 `bye pair-lockout` 断开。至少等 30 秒再重试。 */
    PAIR_LOCKOUT,

    /**
     * 宿主暂停接受配对码方式的配对（`bye pair-locked`：5 分钟内配对码被猜错 20 次）。
     * 只影响配对码，令牌方式的配对不受影响；至少等 5 分钟。
     */
    PAIR_LOCKED,

    /** 手机无法确认对面是这台电脑（宿主的证明不对或缺失），主动断开。 */
    AUTH_FAILED,

    /** 两端的协议版本不匹配。 */
    UNSUPPORTED_VERSION,

    /** 还没配对的无票连接太多，宿主用 `bye replaced` 结束了这一条。 */
    REPLACED,

    /** 房间里一直没有宿主（`no-host`），隔几秒重试几次后放弃。 */
    HOST_NOT_READY,

    /** 等宿主的配对回应超时。 */
    PAIR_TIMEOUT,

    /** SDP 里的 DTLS 指纹行缺失或者各行不一致，无法确认对面是这台电脑，这条连接不能用来配对。 */
    NO_FINGERPRINT,

    /** 连接建立 60 秒内没有完成配对。 */
    UNPAIRED_TIMEOUT,

    /** NAT 穿透失败。 */
    ICE_FAILED,

    /** 信令断开或宿主离开房间。 */
    HOST_GONE,

    /** 信令服务拒绝了连接（凭据不对、房间已满等）。 */
    SIGNAL_REJECTED,

    /** 连不上信令服务。 */
    SIGNAL_UNREACHABLE,

    /** 已建立的连接意外中断。 */
    CONNECTION_LOST,

    /** 手机自己出错（创建 PeerConnection 失败等）。 */
    INTERNAL_ERROR,
}

/** 会话状态。所有字段只通过 [SessionReducer] 修改。 */
data class SessionState(
    val phase: SessionPhase = SessionPhase.IDLE,
    /** 宿主当前是否接受远程输入。 */
    val control: Boolean = false,
    /** 宿主支持的可选扩展名。 */
    val features: Set<String> = emptySet(),
    val host: HostInfo? = null,
    val quality: QualityLevel? = null,
    /** 自动画质下宿主此刻发来的画面（第 8.3 节的 video）。宿主只在自动档换档时报告，所以是 null 不代表是最高一档。 */
    val video: VideoInfo? = null,
    val endCause: EndCause? = null,
    /** 结束原因的细节：宿主给的 reason、信令给的 error code 等。 */
    val endDetail: String? = null,
    /** 这条连接剩余的配对尝试次数。 */
    val attemptsLeft: Int? = null,
    /** 这条连接上配对已经失败的次数。 */
    val pairFailures: Int = 0,
    /** 最近一次 `pair-failed` 的 reason（`bad-code`、`bad-token`、`rate-limited`、`locked`），只在还没配对时有意义。 */
    val pairError: String? = null,
    /** 进行中的配对；不在配对途中时为 null。 */
    val pairing: Pairing? = null,
    /**
     * 这一轮已经发起过几次自动重连（从 1 起），0 表示没有在重连。
     * 重新连上（配对成功）就清零；自动重连全部失败而结束时保留次数，给用户看「试了几次」。
     */
    val reconnectAttempt: Int = 0,
    /** 最近一次 ping 的往返延迟（毫秒）。 */
    val roundTripMs: Long? = null,
    /**
     * 宿主报告的键盘焦点（PROTOCOL.md 8.7）。只在已配对时有意义：重新连接、会话结束时清空，
     * 这样新的一次连接收到的第一个 `focus` 一定是从 null 开始的。
     */
    val focus: FocusInfo? = null,
) {
    /** 是否已经通过配对。 */
    val paired: Boolean get() = phase == SessionPhase.PAIRED || phase == SessionPhase.PAUSED

    /**
     * 是否允许发送输入事件：只有已配对、宿主接受控制、并且不是重连中途才成立。
     * InputPipeline 的闸门只在它为 true 时打开。
     */
    val inputEnabled: Boolean get() = phase == SessionPhase.PAIRED

    val supportsClipboard: Boolean get() = "clipboard" in features
    val supportsQuality: Boolean get() = "quality" in features
    val supportsDisplaySwitch: Boolean get() = "display" in features && (host?.displays?.size ?: 0) > 1

    /** 令牌已经失效（`pair-failed bad-token`）：手里的二维码是旧的，要重新扫描电脑上当前显示的二维码。 */
    val tokenStale: Boolean get() = !paired && pairError == "bad-token"
}

/** 驱动会话状态机的事件。 */
sealed class SessionEvent {
    /** 开始连接信令。 */
    object Connecting : SessionEvent()

    /** 信令已连上。 */
    object SignalOpen : SessionEvent()

    /** 收到宿主的 offer（或等待超时，按默认配置建连）。 */
    object Negotiating : SessionEvent()

    /** DataChannel 打开。 */
    object ChannelOpen : SessionEvent()

    /** 已发出 pair-start。 */
    data class PairStarted(val method: PairMethod) : SessionEvent()

    /** 已发出 pair-confirm：接下来必须等到 paired 并校验 m2。 */
    object PairConfirmSent : SessionEvent()

    /** 宿主的证明 m2 已经校验通过：从这里起才算配对完成。 */
    data class Paired(val control: Boolean, val features: Set<String>, val host: HostInfo?) : SessionEvent()

    data class PairFailed(val reason: String?, val attemptsLeft: Int?) : SessionEvent()

    data class HostState(
        val control: Boolean?,
        val reason: String?,
        val quality: QualityLevel?,
        val display: DisplayInfo?,
        /** 宿主的显示器列表变了；没带这个字段时为 null。 */
        val displays: List<DisplayInfo>?,
        /** 自动画质的档位换了（宿主此刻发来的画面）；没带这个字段时为 null。 */
        val video: VideoInfo? = null,
    ) : SessionEvent()

    data class Pong(val roundTripMs: Long) : SessionEvent()

    /** 宿主报告了键盘焦点（PROTOCOL.md 8.7）。没配对的连接发来的不算数。 */
    data class Focus(val state: HostFocus, val secure: Boolean) : SessionEvent()

    /** 宿主明确结束会话（bye）。 */
    data class HostEnded(val reason: String?) : SessionEvent()

    /** 信令服务拒绝（error 消息后连接被关闭）。 */
    data class SignalRejected(val code: String) : SessionEvent()

    /** 连接意外断开。[cause] 由调用方根据断开的位置判断。 */
    data class Lost(val cause: EndCause, val detail: String? = null) : SessionEvent()

    /**
     * 手机这一侧主动结束（校验宿主失败、配对超时、协议版本不匹配、房间里一直没有宿主）。
     * 和 [Lost] 一样把会话置为结束；单独立一种事件是为了读日志时能分清「断了」和「我们不肯继续」。
     */
    data class Aborted(val cause: EndCause, val detail: String? = null) : SessionEvent()

    data class Reconnecting(val attempt: Int) : SessionEvent()

    object EndByUser : SessionEvent()
}

/**
 * 会话状态机的纯函数归约器：`(state, event) -> state`。Android 侧的会话控制在单线程上依次应用事件，
 * 界面观察 [SessionState] 来显示状态；[SessionState.inputEnabled] 决定输入闸门是否打开。
 */
object SessionReducer {
    fun reduce(state: SessionState, event: SessionEvent): SessionState = when (event) {
        is SessionEvent.Connecting -> state.copy(
            phase = SessionPhase.CONNECTING,
            control = false,
            features = emptySet(),
            host = null,
            quality = null,
            video = null,
            endCause = null,
            endDetail = null,
            attemptsLeft = null,
            pairFailures = 0,
            pairError = null,
            pairing = null,
            roundTripMs = null,
            focus = null,
        )

        is SessionEvent.SignalOpen -> state.copy(phase = SessionPhase.NEGOTIATING, pairFailures = 0)

        is SessionEvent.Negotiating -> if (state.phase == SessionPhase.CONNECTING) {
            state.copy(phase = SessionPhase.NEGOTIATING)
        } else {
            state
        }

        is SessionEvent.ChannelOpen -> state.copy(
            phase = SessionPhase.AWAITING_PAIR,
            control = false,
            pairError = null,
            pairing = null,
        )

        // 一次只进行一个配对；已经配对了的连接不会再发起。
        is SessionEvent.PairStarted -> if (state.phase == SessionPhase.AWAITING_PAIR) {
            state.copy(phase = SessionPhase.PAIRING, pairError = null, pairing = Pairing(event.method, PairStage.STARTED))
        } else {
            state
        }

        is SessionEvent.PairConfirmSent -> if (state.phase == SessionPhase.PAIRING && state.pairing?.stage == PairStage.STARTED) {
            state.copy(pairing = state.pairing.copy(stage = PairStage.CONFIRMED))
        } else {
            state
        }

        // 只有手机发过 pair-confirm 之后才接受 paired：没发起配对就收到的 paired 不算数。
        // 驱动只在 m2 校验通过之后才发出这个事件。
        is SessionEvent.Paired -> if (state.phase == SessionPhase.PAIRING && state.pairing?.stage == PairStage.CONFIRMED) {
            state.copy(
                phase = if (event.control) SessionPhase.PAIRED else SessionPhase.PAUSED,
                control = event.control,
                features = event.features,
                host = event.host,
                endCause = null,
                endDetail = null,
                attemptsLeft = null,
                pairFailures = 0,
                pairError = null,
                pairing = null,
                // 连上了：这一轮的重连到此为止，之后再断开重新计数。
                reconnectAttempt = 0,
                focus = null,
            )
        } else {
            state
        }

        // 配对没有成功：连接还在，回到未配对。输入闸门仍然是关着的。
        is SessionEvent.PairFailed -> if (state.phase == SessionPhase.PAIRING || state.phase == SessionPhase.AWAITING_PAIR) {
            state.copy(
                phase = SessionPhase.AWAITING_PAIR,
                attemptsLeft = event.attemptsLeft,
                // 发得太快（rate-limited）不算配对失败，和宿主的计法一致。
                pairFailures = if (event.reason == "rate-limited") state.pairFailures else state.pairFailures + 1,
                pairError = event.reason,
                pairing = null,
                control = false,
            )
        } else {
            state
        }

        is SessionEvent.HostState -> if (!state.paired) {
            state
        } else {
            val control = event.control ?: state.control
            state.copy(
                phase = if (control) SessionPhase.PAIRED else SessionPhase.PAUSED,
                control = control,
                quality = event.quality ?: state.quality,
                // 画质设置换了（宿主或在手机上换的）：之前的档位报告作废，宿主在自动档上会重新报告
                video = if (event.quality != null) event.video else event.video ?: state.video,
                host = state.host.withHostState(event.display, event.displays),
            )
        }

        is SessionEvent.Pong -> if (state.paired) state.copy(roundTripMs = event.roundTripMs) else state

        // 焦点报告只在已配对的连接上有意义：没配对的连接发来的 focus 不能让手机弹出输入法。
        is SessionEvent.Focus -> if (state.paired) {
            state.copy(focus = FocusInfo(event.state, event.secure, (state.focus?.reports ?: 0) + 1))
        } else {
            state
        }

        is SessionEvent.HostEnded -> ended(state, causeForByeReason(event.reason), event.reason)

        is SessionEvent.SignalRejected -> ended(state, EndCause.SIGNAL_REJECTED, event.code)

        is SessionEvent.Lost -> ended(state, event.cause, event.detail)

        is SessionEvent.Aborted -> ended(state, event.cause, event.detail)

        is SessionEvent.Reconnecting -> state.copy(
            phase = SessionPhase.RECONNECTING,
            control = false,
            endCause = null,
            endDetail = null,
            attemptsLeft = null,
            pairFailures = 0,
            pairError = null,
            pairing = null,
            roundTripMs = null,
            reconnectAttempt = event.attempt,
            focus = null,
        )

        // 用户自己断开的，就算之前重连过几次也不是「重连失败」。
        is SessionEvent.EndByUser -> ended(state.copy(reconnectAttempt = 0), EndCause.USER, null)
    }

    private fun ended(state: SessionState, cause: EndCause, detail: String?): SessionState = state.copy(
        phase = SessionPhase.ENDED,
        control = false,
        endCause = cause,
        endDetail = detail,
        pairing = null,
        focus = null,
    )

    /**
     * 把宿主状态消息里的显示器信息并入宿主信息。
     * - `displays` 出现：列表整个以宿主给的为准（接入、移除、切换显示器之后 index 可能跟着变）；
     *   当前显示器按 index 对到新列表上。
     * - `display` 出现：它是当前被采集的显示器；列表里 index 相同的那一项换成它，没有就加上。
     */
    private fun HostInfo?.withHostState(display: DisplayInfo?, displays: List<DisplayInfo>?): HostInfo? {
        if (display == null && displays == null) return this
        val empty = HostInfo(null, null, null, null, null, emptyList())
        if (displays != null) {
            val current = display ?: this?.display
            val list = when {
                current == null -> displays
                displays.any { it.index == current.index } ->
                    displays.map { if (it.index == current.index) current else it }
                // 新列表里没有它（显示器被拔掉了）：宿主会另行告知现在采集的是哪一块，列表照它给的。
                else -> displays
            }
            return (this ?: empty).copy(display = current, displays = list)
        }
        val current = display!!
        val list = when {
            this == null -> listOf(current)
            this.displays.isEmpty() -> listOf(current)
            else -> this.displays.map { if (it.index == current.index) current else it }
        }
        return (this ?: empty).copy(display = current, displays = list)
    }

    /** 宿主 `bye` 的 reason（PROTOCOL.md 8.4）→ 结束原因。 */
    fun causeForByeReason(reason: String?): EndCause = when (reason) {
        "host-shutdown" -> EndCause.HOST_SHUTDOWN
        "control-revoked" -> EndCause.CONTROL_REVOKED
        "too-many-devices" -> EndCause.TOO_MANY_DEVICES
        "pair-lockout" -> EndCause.PAIR_LOCKOUT
        "pair-locked" -> EndCause.PAIR_LOCKED
        "unpaired-timeout" -> EndCause.UNPAIRED_TIMEOUT
        "ice-failed" -> EndCause.ICE_FAILED
        "unsupported-version" -> EndCause.UNSUPPORTED_VERSION
        "replaced" -> EndCause.REPLACED
        // auth-failed 只有手机会发；真收到的话说明这条连接已经不可信。
        "auth-failed" -> EndCause.AUTH_FAILED
        else -> EndCause.HOST_GONE
    }

    /**
     * 这个原因结束之后，再次连接时要挡住哪些配对方式（冷却，见 [PairLockoutGate]）：
     * `pair-lockout` 两种都挡，`pair-locked` 只挡配对码。
     */
    fun blockedMethods(cause: EndCause?): Set<PairMethod> = when (cause) {
        EndCause.PAIR_LOCKOUT -> PairMethod.entries.toSet()
        EndCause.PAIR_LOCKED -> setOf(PairMethod.CODE)
        else -> emptySet()
    }

    /**
     * 这个原因是否值得自动重连：宿主离开房间、信令断开、连接中断都可能是暂时的
     * （宿主重启、网络切换）。重连次数用完时仍按最后这次的原因结束，[SessionState.reconnectAttempt] 记着试了几次。
     */
    fun shouldAutoRetry(cause: EndCause?): Boolean = when (cause) {
        EndCause.HOST_GONE, EndCause.CONNECTION_LOST, EndCause.SIGNAL_UNREACHABLE -> true
        else -> false
    }

    /** 协议规定 pair-lockout 之后至少等 30 秒再重试。 */
    const val PAIR_LOCKOUT_COOLDOWN_MS = 30_000L

    /**
     * 宿主暂停接受配对码（pair-locked）时每次暂停的时长：最短 5 分钟，1 小时内每再暂停一次就加倍，
     * 最长 60 分钟。宿主没有告诉手机还要等多久，所以手机按同样的节奏等。
     */
    val PAIR_LOCKED_COOLDOWN_STEPS_MS: List<Long> = listOf(5L, 10L, 20L, 40L, 60L).map { it * 60_000L }

    /** 两次 pair-start 之间的最小间隔：发得更快宿主回 pair-failed rate-limited。 */
    const val MIN_PAIR_START_INTERVAL_MS = 500L

    /** 宿主给手机留的时间：收到 pair-srp 后 10 秒内要发 pair-confirm。手机等宿主的回应也用这个时限。 */
    const val PAIR_RESPONSE_TIMEOUT_MS = 10_000L

    /** 没有完成配对的连接 60 秒后被宿主关闭。 */
    const val UNPAIRED_TIMEOUT_MS = 60_000L

    /** 房间里还没有宿主（`no-host`）时：协议要求隔 1–2 秒重试；重试这么多次之后提示「电脑端还没有准备好」。 */
    val NO_HOST_RETRY_DELAYS_MS: List<Long> = listOf(1_500L, 1_500L, 1_500L, 1_500L, 1_500L)
}
