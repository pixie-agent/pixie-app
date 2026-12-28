package com.p2pscreen.core.protocol

import com.p2pscreen.core.input.InputEvent
import java.security.SecureRandom

/** 可以取消的延时任务。任务已经执行过之后再取消没有任何效果。 */
fun interface Cancellable {
    fun cancel()
}

/**
 * 信令连接（PROTOCOL.md 第 3 节）。正式环境是 WebSocket；调试用的本地回环用内存管道实现同一个接口。
 *
 * 回调可能来自任意线程，实现必须先切到会话线程再调用 [Listener]。
 */
interface SignalLink {
    interface Listener {
        fun onOpen()

        fun onMessage(text: String)

        /** 连接已经关闭。[code] 是 WebSocket close code（异常断开时为 0）。 */
        fun onClosed(code: Int, reason: String?)

        /** 连接失败或异常断开。 */
        fun onFailure(error: Throwable)

        /**
         * 信令服务在 WebSocket 握手阶段就拒绝了连接（PROTOCOL.md 附录 B.3）：参数不合法是 HTTP 400，
         * 服务没有配置好是 HTTP 503。这时连接没有建立，拿不到协议里的错误码，只有 HTTP 状态码。
         * 不关心这个区别的实现按普通的连接失败处理。
         */
        fun onHandshakeRejected(httpStatus: Int, error: Throwable) = onFailure(error)
    }

    fun connect(url: String)

    /** 发一条文本消息；连接已经不可用时返回 false。 */
    fun send(text: String): Boolean

    /** 主动关闭。 */
    fun close()
}

/** RTCPeerConnection 的整体状态（PeerConnectionState）里手机一侧关心的四种。 */
enum class PeerState {
    /** 媒体和 DataChannel 都通了。 */
    CONNECTED,

    /** 暂时不通：多半是切换 Wi-Fi / 蜂窝网络，可能自己恢复。 */
    DISCONNECTED,

    /** ICE 彻底失败（NAT 穿透不成功，或长时间不通）。 */
    FAILED,

    CLOSED,
}

/**
 * 手机一侧的 RTCPeerConnection 需要的能力：手机只做 answer 一方（PROTOCOL.md 3.5）。
 * 回调同样必须先切到会话线程。
 */
interface PeerTransport {
    interface Listener {
        /** 本机收集到一个 ICE candidate，需要经信令发给宿主。 */
        fun onLocalCandidate(candidate: PeerMessage.Candidate)

        /**
         * 这条 RTCPeerConnection 的整体状态变了。手机一侧的断开判定靠它（PROTOCOL.md 第 5 节）：
         * `failed` / `closed` 立即算断开，`disconnected` 先等几秒看能不能自己恢复。
         */
        fun onPeerState(state: PeerState)

        /**
         * label 为 `input` 的 DataChannel 出现了，或者它的状态变了。
         * [open] 表示通道刚打开；[closed] 表示已经关闭或正在关闭；两者都为 false 表示还在连接。
         */
        fun onChannelState(open: Boolean, closed: Boolean)

        fun onChannelMessage(text: String)
    }

    /** setRemoteDescription → createAnswer → setLocalDescription。结果（answer 的 SDP，失败为 null）在会话线程回给 [onAnswer]。 */
    fun acceptOffer(sdp: String, onAnswer: (String?) -> Unit)

    /** `candidate` 为 null 表示对方的候选收集已经结束，忽略即可。 */
    fun addCandidate(candidate: PeerMessage.Candidate): Boolean

    /** 发一条 JSON 文本；通道没打开或发送失败时返回 false。必须能在任意线程调用。 */
    fun send(text: String): Boolean

    fun close()
}

/**
 * 一次会话的流程控制：连接信令 → 接收 offer → answer → DataChannel → 配对 → 保活，以及断线重连。
 *
 * 状态本身由 [SessionReducer] 保管；这里负责时序、定时器，并把网络事件翻译成 [SessionEvent]。
 * 不依赖任何平台设施（传输、时钟、定时器都由 [Environment] 提供），所以整条流程可以在 JVM 上测试。
 *
 * 配对按 PROTOCOL.md 第 6 节走 SRP：手机先向宿主证明自己掌握配对码或令牌，宿主再用 `paired.m2` 证明自己是这台电脑。
 * **[SessionEvent.Paired] 只在 m2 校验通过之后才发出**，在此之前 [SessionState.inputEnabled] 一直是 false，
 * [sendInput] 也不发送任何东西。校验不过就断开，并且不自动重连。
 *
 * 线程约定：除 [sendInput]（触摸事件来自主线程）和标注了 `@Volatile` 的属性之外，
 * 所有方法都必须在同一个线程（会话线程）上调用，[Environment.after] 的任务也必须在这个线程上执行。
 */
class SessionDriver(
    private val target: ConnectTarget,
    private val profile: Profile,
    private val env: Environment,
    private val listener: Listener,
    initialPairingCode: String? = null,
) {
    /** 手机在 `hello` 里汇报的信息，以及几个需要临时询问界面的状态。 */
    class Profile(
        val deviceName: String,
        val clientTag: String,
        val features: List<String> = listOf(FEATURE_CLIPBOARD),
        /** 用户偏好的画质。AUTO 表示不干预。 */
        val qualityPreference: () -> QualityLevel = { QualityLevel.AUTO },
        /** 这台手机当前是否有按住未松开的键或鼠标键：有的话保活要更频繁（PROTOCOL.md 13）。 */
        val holdingKeys: () -> Boolean = { false },
    ) {
        companion object {
            /** 手机支持的可选扩展：接收宿主同步过来的剪贴板，也能把手机剪贴板发过去。 */
            const val FEATURE_CLIPBOARD = "clipboard"
        }
    }

    interface Environment {
        fun createSignal(listener: SignalLink.Listener): SignalLink

        fun createPeer(iceServers: List<IceServer>, listener: PeerTransport.Listener): PeerTransport

        /** 单调递增的毫秒数，用来算往返延迟和超时。 */
        fun now(): Long

        /** 延时后在会话线程上执行 [action]。 */
        fun after(delayMs: Long, action: () -> Unit): Cancellable

        fun log(message: String)

        fun warn(message: String)

        /** 配对用的随机数来源：每次配对的临时私钥 a。测试里换成固定种子的。 */
        fun random(): SecureRandom = SecureRandom()
    }

    interface Listener {
        fun onState(state: SessionState)

        /** 最近一次配对失败的原因（`bad-code` / `bad-token` / `rate-limited` / `locked`），成功或重新提交后为 null。 */
        fun onPairError(reason: String?)

        /** 宿主正在采集的显示器（点数）：配对成功、切换显示器之后。 */
        fun onHostDisplay(display: DisplayInfo?)

        /** 给用户看的一条提示。 */
        fun onNotice(text: String)

        /** 宿主发来的、按 code 认识的说明性 error（不断开会话）：界面层把 code 翻译成本地语言，不解析 message 字段。 */
        fun onHostErrorNotice(code: String) {}

        /** 本端自己发的、按 code 翻译的提示（i18n：文字在界面层取资源）。code 认不出时界面层忽略。 */
        fun onCodedNotice(code: String, args: List<String>) {}

        /** 宿主同步过来的剪贴板文字。 */
        fun onClipboard(text: String)

        /** 配对成功（宿主的证明已经校验通过）。 */
        fun onPaired() {}
    }

    /** 进行中的一次配对（协议第 6 节）。 */
    private class Pairing(val method: PairMethod, val attempt: Srp.PhoneAttempt) {
        /**
         * 收到合法的 pair-srp、算出并发送 pair-confirm 之后，期待宿主在 `paired.m2` 里给出的值。
         * 它出现之前（还在等 pair-srp）收到的 paired 一律不算数。
         */
        var expectedM2: ByteArray? = null
    }

    // ------------------------------------------------------------------ 状态

    @Volatile
    private var state: SessionState = SessionState()

    /** 当前会话状态。 */
    val current: SessionState get() = state

    private var started = false

    /** 会话已经结束，不会再重连。 */
    private var finished = false
    private var disposed = false

    /**
     * 连接代数。每丢弃一条连接就加一：旧连接上挂着的定时任务和迟到的回调都据此作废。
     */
    private var generation = 0
    private val timers = ArrayList<Cancellable>()
    private var welcomeTimer: Cancellable? = null
    private var hostWaitTimer: Cancellable? = null
    private var offerTimer: Cancellable? = null
    private var configTimer: Cancellable? = null
    private var channelTimer: Cancellable? = null
    private var disconnectTimer: Cancellable? = null
    private var pairTimer: Cancellable? = null

    private var signal: SignalLink? = null

    @Volatile
    private var peer: PeerTransport? = null

    private var iceServers: List<IceServer>? = null
    private var pendingOffer: String? = null
    private var hostSeenAt = -1L
    private var channelOpen = false

    /** 这条连接上的通道打开过：之后再断开，原因算「连接中断」而不是「穿透失败」。 */
    private var channelEverOpened = false

    /** 这条连接上已经收发过的 ICE candidate 数（协议 3.2：每个方向最多 64 条）。 */
    private var candidatesReceived = 0
    private var candidatesSent = 0

    // ------------------------------------------------------------------ 配对

    /** 宿主 offer 里的 DTLS 指纹（`fp_host`）和手机 answer 里的（`fp_phone`），会话密钥要把它们混进去。 */
    private var fpHost: ByteArray? = null
    private var fpPhone: ByteArray? = null

    private var pairing: Pairing? = null

    /** 上一次发 pair-start 的时刻：两次之间至少隔 500 毫秒（协议第 6 节）。 */
    private var lastPairStartAt = NEVER

    /** 这台电脑的 no-host 已经重试了几次。 */
    private var noHostRetries = 0

    /** 宿主判定二维码里的令牌已经失效（`pair-failed bad-token`）：不再自动拿它配对，等用户输入配对码或重新扫码。 */
    @Volatile
    private var tokenRejected = false

    /** 最近一次报告给界面的配对失败原因，用来去掉重复的通知。 */
    private var pairError: String? = null

    /** 这次运行里用过的配对码，只放在内存里，用于断线重连后自动重新配对。 */
    @Volatile
    private var lastPairingCode: String? = PairingCode.normalize(initialPairingCode ?: "")

    /** 最近一次配对成功所用的配对码，只放在内存里。 */
    @Volatile
    var verifiedPairingCode: String? = lastPairingCode
        private set

    private val policy = ReconnectPolicy()
    private val backlog = CandidateBacklog<PeerMessage.Candidate>()

    /** 信令跑在宿主自己进程里（地址是内网 IP）时，用它给宿主的 mDNS 候选补地址；见 [CandidateHints]。 */
    private val lanHost: String? = CandidateHints.lanHostAddress(target)

    /** 这个会话里已经补过的位置（宿主的 IPv4、IPv6 两个 mDNS 名字指向同一个端口，只补一条）。 */
    private val hintedEndpoints = HashSet<String>()

    /** 没有可用的令牌、需要用户输入配对码时为 true。 */
    val needsPairingCode: Boolean
        get() = state.phase == SessionPhase.AWAITING_PAIR && secretFor(PairMethod.TOKEN) == null

    /** 手里还有可以再试一次的凭据（配对码或令牌），连接也还开着。 */
    val canRetryPairing: Boolean
        get() = state.phase == SessionPhase.AWAITING_PAIR && preferredMethod() != null

    // ================================================================== 对外接口

    fun start() {
        if (started || disposed) return
        started = true
        connect()
    }

    /** 用户主动断开：通知宿主，结束会话。 */
    fun disconnect() {
        if (finished || disposed) return
        env.log("disconnecting by user")
        finished = true
        // 顺序见 PROTOCOL.md 16 ④：通道还开着时先松开这台手机按住的一切，
        // 再经信令告诉宿主，最后离开房间。
        send(PhoneMessage.Release)
        sendSignal(OutgoingSignal.Bye(Proto.HOST_PEER_ID, "user-disconnect"))
        sendSignal(OutgoingSignal.Leave)
        teardown()
        apply(SessionEvent.EndByUser)
    }

    /** 界面已经关掉，不再需要这个会话：释放传输，之后不再有任何回调。 */
    fun dispose() {
        if (disposed) return
        disposed = true
        finished = true
        teardown()
    }

    /** 用户输入了宿主屏幕上显示的配对码。返回 false 表示现在不能配对（不是在等配对，或格式不对）。 */
    fun pair(code: String): Boolean {
        val normalized = PairingCode.normalize(code) ?: return false
        if (finished || disposed || state.phase != SessionPhase.AWAITING_PAIR || peer == null) return false
        lastPairingCode = normalized
        return beginPairing(PairMethod.CODE)
    }

    /**
     * 上一次配对没有成功、连接还开着（例如 pair-failed rate-limited），用户要求再试一次。
     * 用手里已有的凭据；没有可用的凭据时返回 false。
     */
    fun retryPairing(): Boolean = preferredMethod()?.let { beginPairing(it) } ?: false

    /** 请求切换画质（需要宿主支持 `quality` 扩展）。 */
    fun setQuality(level: QualityLevel) = sendIfPossible(PhoneMessage.Quality(level))

    /** 请求切换显示器（需要宿主支持 `display` 扩展）。 */
    fun setDisplay(index: Int) = sendIfPossible(PhoneMessage.SetDisplay(index))

    /** 把手机剪贴板里的文字发到电脑（用户主动操作，需要 `clipboard` 扩展）。 */
    fun sendClipboard(text: String) {
        if (text.isNotEmpty()) sendIfPossible(PhoneMessage.Clipboard(text))
    }

    /** 画质偏好变了：宿主支持 `quality` 扩展且不是 AUTO 时发出去。 */
    fun applyQualityPreference() {
        val level = profile.qualityPreference()
        if (level != QualityLevel.AUTO) sendIfPossible(PhoneMessage.Quality(level))
    }

    /**
     * 发一条输入消息（InputPipeline 的出口）。通道没打开时返回 false。
     * 可以在任意线程调用；是否允许发送由 InputPipeline 的配对闸门决定，这里再拦一道：
     * 没有通过配对（宿主的证明没有校验成功）就绝不把输入发出去。
     */
    fun sendInput(text: String): Boolean = state.inputEnabled && peer?.send(text) == true

    private fun sendIfPossible(message: PhoneMessage) {
        if (finished || disposed) return
        when (message) {
            is PhoneMessage.Quality -> if (!state.supportsQuality) return
            is PhoneMessage.SetDisplay -> if (!state.supportsDisplaySwitch) return
            is PhoneMessage.Clipboard -> if (!state.inputEnabled || !state.supportsClipboard) return
            else -> Unit
        }
        send(message)
    }

    private fun send(message: PhoneMessage): Boolean {
        val p = peer ?: return false
        var ok = true
        for (text in InputEncoder.encode(message)) ok = p.send(text) && ok
        return ok
    }

    private fun sendSignal(message: OutgoingSignal) {
        signal?.send(SignalCodec.encode(message))
    }

    // ================================================================== 连接

    private fun connect() {
        teardown()
        apply(SessionEvent.Connecting)
        val link = try {
            env.createSignal(signalListener)
        } catch (e: Exception) {
            env.warn("cannot connect to signaling: $e")
            end(EndCause.SIGNAL_UNREACHABLE, "create")
            return
        }
        // 先登记、再连：信令实现可能在 connect() 里就回调（握手一完成 welcome 就到），回调里要认得出这条连接。
        // 登记晚了，welcome 会被当成「没有连接」丢掉，15 秒后就按超时处理。
        signal = link
        startSignalPing()
        welcomeTimer = after(WELCOME_TIMEOUT_MS) {
            env.warn("no welcome from signaling server")
            end(EndCause.SIGNAL_UNREACHABLE, "no-welcome")
        }
        env.log("connecting signaling: ${target.redactedWsUrl}")
        try {
            link.connect(target.wsUrl)
        } catch (e: Exception) {
            env.warn("cannot connect to signaling: $e")
            end(EndCause.SIGNAL_UNREACHABLE, "connect")
        }
    }

    private val signalListener = object : SignalLink.Listener {
        override fun onOpen() {
            if (signal != null && !finished) env.log("signaling connected: ${target.signalingAddress}")
        }

        override fun onMessage(text: String) {
            if (signal == null || finished) return
            onSignalText(text)
        }

        override fun onClosed(code: Int, reason: String?) = onSignalClosed(code, reason)

        override fun onFailure(error: Throwable) {
            env.warn("signaling failure: $error")
            onSignalClosed(0, error.toString())
        }

        override fun onHandshakeRejected(httpStatus: Int, error: Throwable) {
            if (signal == null || finished) return
            env.warn("signaling handshake rejected: HTTP $httpStatus ($error)")
            when (httpStatus) {
                // 参数不合法（协议附录 B.3）：地址或手动输入的内容有误，重试没有意义。
                400 -> end(EndCause.SIGNAL_REJECTED, "bad-request", retry = false)

                // 服务没有配置好（部署时漏了密钥）：提示不可用，不反复重试。
                503 -> end(EndCause.SIGNAL_REJECTED, "unavailable", retry = false)

                // 其它状态（路径不对、网关出错……）和连不上一样处理。
                else -> onSignalClosed(0, "http-$httpStatus")
            }
        }
    }

    private fun onSignalText(text: String) {
        val message = try {
            SignalCodec.decode(text)
        } catch (e: JsonException) {
            env.warn("ignoring malformed signaling message: ${text.take(200)}")
            return
        }
        when (message) {
            is SignalMessage.Welcome -> {
                checkProtoVersion(message.proto, "signal")
                val host = message.peers.any { it.id == Proto.HOST_PEER_ID }
                env.log("welcome: id=${message.id} proto=${message.proto} server=${message.server} hostPresent=$host")
                cancel(welcomeTimer)
                welcomeTimer = null
                if (host) {
                    hostArrived()
                } else {
                    // 进了房间却没看到宿主：在同一条连接上等它进房间。
                    hostWaitTimer = after(if (policy.attemptNumber == 0) HOST_WAIT_FIRST_MS else HOST_WAIT_RETRY_MS) {
                        env.warn("host is not in the room")
                        end(EndCause.HOST_GONE, "host-absent", retry = policy.attemptNumber > 0)
                    }
                }
            }

            is SignalMessage.Joined -> if (message.peer.id == Proto.HOST_PEER_ID) hostArrived()

            is SignalMessage.Left -> if (message.id == Proto.HOST_PEER_ID) {
                // 协议 3.5 第 4 点：宿主离开房间必须关闭 PeerConnection；重新连是一个全新的会话。
                env.warn("host left the room")
                end(EndCause.HOST_GONE, "host-left")
            }

            // 协议 3.5 第 6 点：只处理来自宿主的握手消息。房间里的其它连接也都是手机，它们发来的一律忽略。
            is SignalMessage.Forwarded -> if (message.from == Proto.HOST_PEER_ID) onHostSignalingMessage(message.message)

            SignalMessage.Pong -> Unit

            is SignalMessage.ServerError -> onServerError(message.code)

            is SignalMessage.Unknown -> Unit
        }
    }

    private fun onServerError(code: String) {
        when (code) {
            "unauthorized", "room-full" -> end(EndCause.SIGNAL_REJECTED, code, retry = false)

            // 房间里还没有宿主（协议 3.1）：房间只能由宿主创建，电脑端还没连上。随后连接会被以 4007 关闭。
            "no-host" -> end(EndCause.HOST_NOT_READY, DETAIL_NO_HOST, retry = false)

            // no-such-peer：宿主已经不在房间里，随后会有 left 来结束会话；rate-limited / too-big 只记日志。
            else -> env.warn("signaling error: $code")
        }
    }

    private fun onSignalClosed(code: Int, reason: String?) {
        if (signal == null || finished) return
        env.warn("signaling closed: code=$code reason=$reason")
        when (code) {
            // 4003 凭据不对、4002 房间已满：重试没有意义。4004 发得过快、4005 空闲超时等当作临时故障。
            4003 -> return end(EndCause.SIGNAL_REJECTED, "unauthorized", retry = false)
            4002 -> return end(EndCause.SIGNAL_REJECTED, "room-full", retry = false)

            // 4007：房间里还没有宿主。
            4007 -> return end(EndCause.HOST_NOT_READY, DETAIL_NO_HOST, retry = false)
        }
        val cause = if (hostSeenAt >= 0) EndCause.CONNECTION_LOST else EndCause.SIGNAL_UNREACHABLE
        end(cause, if (code != 0) "close-$code" else reason)
    }

    /** 信令心跳：固定文本，每 20–30 秒一次（PROTOCOL.md 3.1）。连接断开后链条自己结束。 */
    private fun startSignalPing() {
        after(SIGNAL_PING_MS) {
            val current = signal
            if (current != null && !finished) {
                current.send(SignalCodec.PING_TEXT)
                startSignalPing()
            }
        }
    }

    private fun checkProtoVersion(proto: Int?, who: String) {
        // 协议 14 第 3 点：对端版本更新时提示升级，并按 v2 尽力工作。
        // [who] 是机器码（"signal"/"host"），界面层翻成本地语言（i18n）。
        if (proto != null && proto > Proto.VERSION) {
            listener.onCodedNotice("proto-newer", listOf(who, proto.toString(), Proto.VERSION.toString()))
        }
    }

    // ------------------------------------------------------------------ 宿主进房间 → WebRTC

    private fun hostArrived() {
        hostSeenAt = env.now()
        noHostRetries = 0
        cancel(hostWaitTimer)
        hostWaitTimer = null
        apply(SessionEvent.SignalOpen)
        cancel(offerTimer)
        offerTimer = after(OFFER_TIMEOUT_MS) {
            env.warn("host did not send an offer")
            end(EndCause.HOST_GONE, "no-offer", retry = false)
        }
        ensurePeer()
    }

    private fun onHostSignalingMessage(message: PeerMessage) {
        when (message) {
            is PeerMessage.Config -> {
                if (iceServers == null) {
                    // 协议 3.3：必须用宿主下发的列表（TURN 的地址和凭据只在这里），列表是空的也照用，不自己补 STUN。
                    iceServers = message.iceServers
                    env.log("got config: ${message.iceServers.size} ICE servers, video=${message.video}")
                }
                ensurePeer()
            }

            is PeerMessage.Offer -> {
                // 配对要用宿主这边的 DTLS 指纹（协议第 4 节）。offer 里的指纹行缺失、或者各行不一致，
                // 就无法确认对面是这台电脑：不接这个 offer。
                val fingerprint = DtlsFingerprint.fromSdp(message.sdp)
                if (fingerprint == null) {
                    env.warn("offer has no single consistent sha-256 DTLS fingerprint; refusing the session")
                    refuseInsecure("offer")
                    return
                }
                fpHost = fingerprint
                pendingOffer = message.sdp
                cancel(offerTimer)
                offerTimer = null
                apply(SessionEvent.Negotiating)
                ensurePeer()
            }

            is PeerMessage.Candidate -> {
                // trickle：candidate 可能先于 offer 到达，先缓存，等 setRemoteDescription 之后再添加。
                val candidate = message.candidate ?: return
                // 协议 3.2：每个会话最多 64 条、单条不超过 1024 字节，超出的忽略。
                if (candidate.toByteArray(Charsets.UTF_8).size > Proto.MAX_CANDIDATE_CHARS) {
                    env.warn("ignoring oversized ICE candidate")
                    return
                }
                if (candidatesReceived >= Proto.MAX_CANDIDATES_PER_SESSION) {
                    env.warn("ignoring ICE candidate beyond the limit of ${Proto.MAX_CANDIDATES_PER_SESSION}")
                    return
                }
                candidatesReceived++
                backlog.add(message) { peer?.addCandidate(it) }
                addAddressHint(message)
            }

            is PeerMessage.Bye -> end(SessionReducer.causeForByeReason(message.reason), message.reason, retry = false)

            is PeerMessage.Answer, is PeerMessage.Unknown -> Unit
        }
    }

    /**
     * 宿主的这条候选只写了 mDNS 名字、而信令地址就是宿主的内网地址时，再交一条把名字换成这个地址的候选
     * （见 [CandidateHints]）。补出来的候选不占收到的 64 条名额，和原来的那条走同一个缓存。
     */
    private fun addAddressHint(candidate: PeerMessage.Candidate) {
        val address = lanHost ?: return
        val hint = CandidateHints.withAddress(candidate, address) ?: return
        if (!hintedEndpoints.add(CandidateHints.endpoint(hint) ?: hint.candidate.orEmpty())) return
        env.log("host candidate is an mDNS name; also trying the signaling address $address")
        backlog.add(hint) { peer?.addCandidate(it) }
    }

    /**
     * 按 config 里的 ICE 服务器创建连接；连接已经在了就把缓存的 offer 交出去。
     * config 一定先于 offer 到达，ICE 服务器（含 TURN）只用宿主下发的那一份；
     * 宿主进房间 1 秒后还没有 config 才按协议 3.3 用默认的三个 STUN 服务器。
     */
    private fun ensurePeer() {
        if (finished || disposed) return
        if (peer == null) {
            val servers = iceServers
            if (servers == null) {
                val remaining = CONFIG_GRACE_MS - (env.now() - hostSeenAt)
                if (remaining > 0) {
                    if (configTimer == null) {
                        configTimer = after(remaining) {
                            configTimer = null
                            ensurePeer()
                        }
                    }
                    return
                }
                iceServers = Proto.DEFAULT_ICE_SERVERS
                env.warn("no config within ${CONFIG_GRACE_MS}ms, using default STUN servers")
            }
            val gen = generation
            val created = try {
                env.createPeer(iceServers.orEmpty(), peerListenerFor(gen))
            } catch (e: Exception) {
                env.warn("cannot create PeerConnection: $e")
                end(EndCause.INTERNAL_ERROR, "peer-connection", retry = false)
                return
            }
            peer = created
            cancel(configTimer)
            configTimer = null
        }
        acceptPendingOffer()
    }

    private fun acceptPendingOffer() {
        val p = peer ?: return
        val offer = pendingOffer ?: return
        pendingOffer = null
        p.acceptOffer(offer) { answer ->
            if (peer !== p || finished || disposed) return@acceptOffer
            if (answer == null) {
                end(EndCause.INTERNAL_ERROR, "answer", retry = false)
                return@acceptOffer
            }
            // 手机这边的 DTLS 指纹：会话密钥也要混入它，宿主才算得出能通过校验的证明。
            val fingerprint = DtlsFingerprint.fromSdp(answer)
            if (fingerprint == null) {
                env.warn("own answer has no single consistent sha-256 DTLS fingerprint; refusing the session")
                refuseInsecure("answer")
                return@acceptOffer
            }
            fpPhone = fingerprint
            sendSignal(OutgoingSignal.Answer(Proto.HOST_PEER_ID, answer))
            // 远端描述已经设好：把提前到达的候选加进去，之后到达的直接应用。
            backlog.onRemoteDescriptionSet { p.addCandidate(it) }
            channelTimer = after(CHANNEL_TIMEOUT_MS) {
                env.warn("data channel did not open in ${CHANNEL_TIMEOUT_MS}ms")
                end(EndCause.ICE_FAILED, "channel-timeout", retry = false)
            }
        }
    }

    /** 每条连接一套监听器：连接被丢弃之后，它迟到的回调按代数过滤掉。 */
    private fun peerListenerFor(gen: Int) = object : PeerTransport.Listener {
        private fun live() = gen == generation && !finished && !disposed

        override fun onLocalCandidate(candidate: PeerMessage.Candidate) {
            if (!live()) return
            // 候选收集结束的标记（candidate 为 null）对方会忽略，不用发。
            val text = candidate.candidate ?: return
            if (text.toByteArray(Charsets.UTF_8).size > Proto.MAX_CANDIDATE_CHARS) return
            if (candidatesSent >= Proto.MAX_CANDIDATES_PER_SESSION) {
                env.warn("not sending ICE candidate beyond the limit of ${Proto.MAX_CANDIDATES_PER_SESSION}")
                return
            }
            candidatesSent++
            sendSignal(
                OutgoingSignal.Candidate(
                    Proto.HOST_PEER_ID,
                    text,
                    candidate.sdpMid,
                    candidate.sdpMLineIndex ?: 0,
                    candidate.usernameFragment,
                ),
            )
        }

        override fun onPeerState(state: PeerState) {
            if (!live()) return
            when (state) {
                PeerState.CONNECTED -> {
                    cancel(disconnectTimer)
                    disconnectTimer = null
                }

                PeerState.DISCONNECTED -> {
                    // 可能只是切换 Wi-Fi / 蜂窝网络：先等几秒，能自己恢复就不必重连（PROTOCOL.md 第 5 节）。
                    // 通道还没打开时不用管，建连超时自会处理。
                    if (!channelOpen || disconnectTimer != null) return
                    env.warn("peer connection disconnected; waiting ${DISCONNECT_GRACE_MS}ms before reconnecting")
                    disconnectTimer = after(DISCONNECT_GRACE_MS) {
                        disconnectTimer = null
                        end(EndCause.CONNECTION_LOST, "disconnected")
                    }
                }

                // 通道打开过之后断掉的是一条原本正常的连接（多半是网络切换），值得重连；
                // 从来没打开过就是 NAT 穿透失败。不等信令服务的 left：它可能晚几秒到几十秒才到。
                PeerState.FAILED, PeerState.CLOSED -> {
                    val detail = if (state == PeerState.FAILED) "ice-failed" else "peer-closed"
                    if (state == PeerState.CLOSED) env.warn("peer connection closed")
                    end(if (channelEverOpened) EndCause.CONNECTION_LOST else EndCause.ICE_FAILED, detail, retry = channelEverOpened)
                }
            }
        }

        override fun onChannelState(open: Boolean, closed: Boolean) {
            if (!live()) return
            if (open) {
                if (channelOpen) return
                env.log("input channel open")
                channelOpen = true
                channelEverOpened = true
                cancel(channelTimer)
                channelTimer = null
                apply(SessionEvent.ChannelOpen)
                startPairing()
            } else if (closed && channelOpen) {
                env.warn("input channel closed")
                end(EndCause.CONNECTION_LOST, "channel-closed")
            }
        }

        override fun onChannelMessage(text: String) {
            if (live()) onHostMessage(text)
        }
    }

    // ================================================================== 配对

    /** 哪一种凭据还能用：令牌优先（扫过码就不用输配对码），其次是用过的配对码。 */
    private fun preferredMethod(): PairMethod? = when {
        secretFor(PairMethod.TOKEN) != null -> PairMethod.TOKEN
        secretFor(PairMethod.CODE) != null -> PairMethod.CODE
        else -> null
    }

    private fun secretFor(method: PairMethod): String? = when (method) {
        PairMethod.TOKEN -> target.token?.takeIf { !tokenRejected }
        PairMethod.CODE -> lastPairingCode
    }

    /** DataChannel 打开之后：汇报设备信息，手里有凭据就开始配对；没有就等用户输入配对码。 */
    private fun startPairing() {
        send(PhoneMessage.Hello(profile.deviceName, profile.clientTag, profile.features))
        val method = preferredMethod() ?: return
        beginPairing(method)
    }

    /**
     * 发起一次配对（协议第 6 节）：发 pair-start，等宿主的 pair-srp。
     * 只能在没配对、也没有进行中的配对时发起；每次都由用户的操作（扫码、输入配对码、重试）或者断线重连触发，
     * 校验宿主失败之后不会自动再来一次。
     *
     * @return false 表示现在不能配对；true 表示已经发出，或者按 500 毫秒的最小间隔稍后发出
     */
    private fun beginPairing(method: PairMethod): Boolean {
        if (finished || disposed || state.phase != SessionPhase.AWAITING_PAIR || peer == null) return false
        if (secretFor(method) == null) return false
        val now = env.now()
        val wait = SessionReducer.MIN_PAIR_START_INTERVAL_MS - (now - lastPairStartAt)
        if (wait > 0) {
            // 发得太快宿主会回 rate-limited：等到间隔够了再发。
            after(wait) { beginPairing(method) }
            return true
        }
        val fpHostBytes = fpHost
        val fpPhoneBytes = fpPhone
        if (fpHostBytes == null || fpPhoneBytes == null) {
            env.warn("cannot pair without both DTLS fingerprints")
            refuseInsecure("pair")
            return false
        }
        cancel(pairTimer)
        val attempt = Srp.begin(env.random())
        pairing = Pairing(method, attempt)
        lastPairStartAt = now
        env.log("pairing with $method")
        send(PhoneMessage.PairStart(method, Crypto.base64UrlEncode(attempt.publicKey)))
        reportPairError(null)
        apply(SessionEvent.PairStarted(method))
        armPairTimer(EndCause.PAIR_TIMEOUT)
        return true
    }


    /** 宿主的 pair-srp（协议 8.6）：先检查字段，合法才算 M1 发回去。 */
    private fun onPairSrp(message: HostMessage.PairSrp) {
        val p = pairing
        if (p == null || state.phase != SessionPhase.PAIRING || state.pairing?.stage != PairStage.STARTED) {
            env.warn("ignoring pair-srp: no pair-start is waiting for it")
            return
        }
        // 协议第 6 节：method 必须与自己的 pair-start 相同，salt 16 字节，b 256 字节且 1 ≤ B < N。
        // 不满足就当作无法确认对面是这台电脑，发 bye（auth-failed）并断开，不要继续。
        if (message.method != p.method.wireName) return authFailed("pair-srp-method")
        val salt = message.salt?.let { Srp.decodeSalt(it) } ?: return authFailed("pair-srp-salt")
        val hostPublic = message.b?.let { Srp.decodePublic(it) } ?: return authFailed("pair-srp-b")
        if (!Srp.isValidPublicValue(hostPublic)) return authFailed("pair-srp-b-range")
        val secret = secretFor(p.method)
        val fpHostBytes = fpHost
        val fpPhoneBytes = fpPhone
        if (secret == null || fpHostBytes == null || fpPhoneBytes == null) {
            authFailed("cannot-verify")
            return
        }
        val proofs = p.attempt.confirm(secret, salt, hostPublic, fpHostBytes, fpPhoneBytes)
        p.expectedM2 = proofs.m2
        send(PhoneMessage.PairConfirm(Crypto.base64UrlEncode(proofs.m1)))
        apply(SessionEvent.PairConfirmSent)
        // 协议第 6 节：发出 pair-confirm 之后必须等到 paired 并校验 m2。宿主迟迟不证明自己，同样算没能确认。
        armPairTimer(EndCause.AUTH_FAILED)
    }

    /**
     * 等宿主的下一条配对消息，最多 10 秒（宿主给手机发 pair-confirm 的时限也是 10 秒）。
     * 超时说明宿主没有按协议回应：等 pair-srp 时是电脑端没有回应；发出 pair-confirm 之后是宿主没能证明自己。
     */
    private fun armPairTimer(cause: EndCause) {
        cancel(pairTimer)
        pairTimer = after(SessionReducer.PAIR_RESPONSE_TIMEOUT_MS) {
            pairTimer = null
            when (cause) {
                EndCause.AUTH_FAILED -> authFailed("paired-timeout")
                else -> abort(EndCause.PAIR_TIMEOUT, "pair-srp-timeout")
            }
        }
    }

    /** 宿主的 paired：只有手机发过 pair-confirm、并且 m2 和期待的一致，才算配对完成。 */
    private fun onPaired(message: HostMessage.Paired) {
        val p = pairing
        val expected = p?.expectedM2
        if (p == null || expected == null || state.phase != SessionPhase.PAIRING || state.pairing?.stage != PairStage.CONFIRMED) {
            env.warn("ignoring paired message: the phone is not waiting for the host's proof")
            return
        }
        val m2 = message.m2?.let { Srp.decodeHash(it) }
        if (m2 == null) {
            authFailed("m2-missing")
            return
        }
        if (!Crypto.constantTimeEquals(m2, expected)) {
            authFailed("m2-mismatch")
            return
        }
        val proto = message.proto
        if (proto != null && proto < Proto.VERSION) {
            // 协议 14 第 3 点：对端版本低于 2 时结束连接并提示升级。
            abort(EndCause.UNSUPPORTED_VERSION, "paired-proto-$proto")
            return
        }
        checkProtoVersion(proto, "host")
        env.log("host proof verified; paired: session=${message.session} control=${message.control} features=${message.features}")
        cancel(pairTimer)
        pairTimer = null
        pairing = null
        policy.reset()
        if (p.method == PairMethod.CODE) verifiedPairingCode = lastPairingCode
        reportPairError(null)
        apply(SessionEvent.Paired(message.control, message.features, message.host))
        message.host?.display?.let { listener.onHostDisplay(it) }
        // 协议 7.11：未配对时宿主不回 ping，保活从配对完成之后开始。
        startKeepAlive()
        applyQualityPreference()
        listener.onPaired()
    }

    /**
     * 无法确认对面是这台电脑：告诉宿主原因并断开，不自动重连（协议第 6 节）。
     * bye 走 DataChannel 和信令两条路：紧接着就要关闭连接，只走一条可能送不到，
     * 而宿主界面上显示「手机拒绝了这台电脑」对用户很重要。
     */
    private fun authFailed(detail: String) {
        env.warn("cannot confirm the host's identity ($detail); disconnecting")
        send(PhoneMessage.Bye("auth-failed"))
        sendSignal(OutgoingSignal.Bye(Proto.HOST_PEER_ID, "auth-failed"))
        abort(EndCause.AUTH_FAILED, detail)
    }

    /**
     * offer / answer 里取不到一致的 DTLS 指纹（协议第 4 节）：这条连接无法用来安全地配对，拒绝这条会话。
     * 数据通道还没有打开，bye 只走信令，随后离开房间；理由和 [authFailed] 一样是 auth-failed，
     * 宿主界面上才看得出是手机拒绝了这条连接。不自动重连。
     */
    private fun refuseInsecure(detail: String) {
        if (finished || disposed) return
        sendSignal(OutgoingSignal.Bye(Proto.HOST_PEER_ID, "auth-failed"))
        sendSignal(OutgoingSignal.Leave)
        abort(EndCause.NO_FINGERPRINT, detail)
    }

    private fun onPairFailed(message: HostMessage.PairFailed) {
        env.warn("pair failed: ${message.reason}, attempts left=${message.attemptsLeft}")
        cancel(pairTimer)
        pairTimer = null
        pairing = null
        when (message.reason) {
            // 输错的配对码不再留着自动重用。
            "bad-code" -> lastPairingCode = null

            // 二维码里的令牌已经失效（宿主重启过，或者配对码被重置过）：提示重新扫描电脑上当前的二维码。
            "bad-token" -> tokenRejected = true
        }
        reportPairError(message.reason)
        apply(SessionEvent.PairFailed(message.reason, message.attemptsLeft))
    }

    private fun onHostMessage(text: String) {
        val message = try {
            HostMessageDecoder.decode(text)
        } catch (e: JsonException) {
            env.warn("ignoring malformed host message: ${text.take(200)}")
            return
        }
        when (message) {
            is HostMessage.Paired -> onPaired(message)

            is HostMessage.PairSrp -> onPairSrp(message)

            is HostMessage.PairFailed -> onPairFailed(message)

            is HostMessage.HostState -> {
                apply(
                    SessionEvent.HostState(message.control, message.reason, message.quality, message.display, message.displays, message.video),
                )
                message.display?.let { listener.onHostDisplay(it) }
            }

            is HostMessage.Bye -> end(SessionReducer.causeForByeReason(message.reason), message.reason, retry = false)

            is HostMessage.Error -> when (message.code) {
                // 协议 7.1：宿主认为手机的协议版本太低。宿主随后会发 bye 并关闭连接，这里直接结束。
                "unsupported-version" -> abort(EndCause.UNSUPPORTED_VERSION, "error-unsupported-version")

                // 电脑端的权限/采集状态（配对完成时或变化时发，会话照常、画面可能一直不来或操作无效）：
                // 五个 code 全部交给界面层按 code 显示/清除本地语言的常驻提示，不断开、不重连；
                // `*-restored` 是清除信号，清除逻辑在界面层。未知 code 走下面只打日志。
                "no-screen-permission", "screen-unavailable", "screen-restored", "no-accessibility", "accessibility-restored" -> listener.onHostErrorNotice(message.code)

                else -> env.warn("host error: ${message.code} ${message.message}")
            }

            is HostMessage.Pong -> apply(SessionEvent.Pong((env.now() - message.ts).coerceAtLeast(0)))

            // 剪贴板是配对之后的扩展：没配对的连接发来的文字不能写进本机剪贴板。
            is HostMessage.Clipboard -> if (state.paired) listener.onClipboard(message.text)

            // 键盘焦点也一样：没配对的连接不能让手机弹出输入法（归约器会再拦一道）。
            is HostMessage.Focus -> apply(SessionEvent.Focus(message.state, message.secure))

            is HostMessage.Unknown -> Unit
        }
    }

    /**
     * 保活：已配对的手机每 2–5 秒发一次 ping；宿主对 10 秒没有任何消息的设备会松开它按住的键，
     * 所以按着键或鼠标键时每秒一次（PROTOCOL.md 13）。
     */
    private fun startKeepAlive() {
        after(if (profile.holdingKeys()) KEEPALIVE_HOLDING_MS else KEEPALIVE_IDLE_MS) {
            if (state.paired && channelOpen && !finished && !disposed) {
                send(PhoneMessage.Ping(env.now()))
                startKeepAlive()
            }
        }
    }

    // ================================================================== 结束与重连

    /**
     * 连接意外中断。[detail] 只用于日志和给用户看的说明。
     * [retry] 默认按原因判断：临时性问题（宿主离开、信令断开、连接中断）会自动重连，次数用完后按最后的原因结束。
     *
     * `no-host`（房间里还没有宿主）另有节奏：协议 3.1 要求隔 1–2 秒重试，重试几次之后才告诉用户电脑端没有准备好。
     */
    private fun end(requested: EndCause, detail: String?, retry: Boolean = SessionReducer.shouldAutoRetry(requested)) {
        if (finished || disposed) return
        var cause = requested
        var again = retry
        // pair-failed locked 之后宿主会关闭连接。随后的 bye 如果没有送到，按这条连接被锁定处理：
        // 不要自动重连去撞锁，至少等 30 秒。
        if (cause != EndCause.PAIR_LOCKOUT && cause != EndCause.PAIR_LOCKED && state.pairError == "locked" && !state.paired) {
            cause = EndCause.PAIR_LOCKOUT
            again = false
        }
        if (cause == EndCause.HOST_NOT_READY) {
            if (noHostRetries < SessionReducer.NO_HOST_RETRY_DELAYS_MS.size) {
                val delay = SessionReducer.NO_HOST_RETRY_DELAYS_MS[noHostRetries]
                noHostRetries++
                teardown()
                env.log("host is not in the room yet; retry $noHostRetries/${SessionReducer.NO_HOST_RETRY_DELAYS_MS.size} in $delay ms")
                apply(SessionEvent.Connecting)
                after(delay) { connect() }
                return
            }
            abort(cause, detail)
            return
        }
        teardown()
        if (again) {
            val delay = policy.nextDelayMs()
            if (delay != null) {
                env.log("lost ($cause: $detail); reconnect ${policy.attemptNumber}/${policy.maxAttempts} in $delay ms")
                apply(SessionEvent.Reconnecting(policy.attemptNumber))
                after(delay) { connect() }
                return
            }
            env.warn("giving up after ${policy.attemptNumber} reconnect attempts")
        }
        finished = true
        env.log("session ended: $cause ($detail)")
        apply(SessionEvent.Lost(cause, detail))
    }

    /** 手机这一侧不肯继续：结束会话，不重连。[detail] 只用于日志和给用户看的说明。 */
    private fun abort(cause: EndCause, detail: String?) {
        if (finished || disposed) return
        finished = true
        teardown()
        env.log("session aborted: $cause ($detail)")
        apply(SessionEvent.Aborted(cause, detail))
    }

    /** 关掉信令和 PeerConnection，作废定时任务，清掉这一轮的临时状态。不改变 [state]。 */
    private fun teardown() {
        generation++
        for (timer in timers.toList()) timer.cancel()
        timers.clear()
        welcomeTimer = null
        hostWaitTimer = null
        offerTimer = null
        configTimer = null
        channelTimer = null
        disconnectTimer = null
        pairTimer = null

        val p = peer
        peer = null
        channelOpen = false
        channelEverOpened = false
        p?.close()

        val link = signal
        signal = null
        link?.close()

        backlog.clear()
        hintedEndpoints.clear()
        pendingOffer = null
        iceServers = null
        hostSeenAt = -1
        candidatesReceived = 0
        candidatesSent = 0
        fpHost = null
        fpPhone = null
        // 这次配对没有做完：临时私钥和期待的证明都作废（重新连是一个全新的会话，要重新配对）。
        pairing = null
        reportPairError(null)
    }

    private fun reportPairError(reason: String?) {
        if (reason == pairError) return
        pairError = reason
        listener.onPairError(reason)
    }

    // ------------------------------------------------------------------ 工具

    private fun apply(event: SessionEvent) {
        val next = SessionReducer.reduce(state, event)
        if (next == state) return
        state = next
        listener.onState(next)
    }

    private fun cancel(timer: Cancellable?) {
        timer?.cancel()
    }

    /** 延时后在会话线程上执行。连接被丢弃时任务自动作废。 */
    private fun after(delayMs: Long, action: () -> Unit): Cancellable {
        val gen = generation
        lateinit var handle: Cancellable
        handle = env.after(delayMs) {
            timers.remove(handle)
            if (gen == generation && !disposed) action()
        }
        timers += handle
        return handle
    }

    companion object {
        private const val WELCOME_TIMEOUT_MS = 15_000L
        private const val SIGNAL_PING_MS = 25_000L

        /** 用户主动连接时宿主不在房间里：在同一条连接上等多久。 */
        private const val HOST_WAIT_FIRST_MS = 20_000L

        /** 自动重连时宿主不在房间里：等一小会儿就走下一次重连（宿主可能正在重启）。 */
        private const val HOST_WAIT_RETRY_MS = 3_000L
        private const val OFFER_TIMEOUT_MS = 15_000L
        private const val CONFIG_GRACE_MS = 1_000L

        /** 宿主在 offer 发出 15 秒内等 DataChannel；这里多留一点余量，让宿主的 bye（ice-failed）先到。 */
        private const val CHANNEL_TIMEOUT_MS = 20_000L

        /** 连接变成 disconnected 之后等这么久：期间没有恢复就按断开处理、重新连接。 */
        private const val DISCONNECT_GRACE_MS = 5_000L
        private const val KEEPALIVE_IDLE_MS = 3_000L
        private const val KEEPALIVE_HOLDING_MS = 1_000L

        /** 还没有发过 pair-start 时 [lastPairStartAt] 的值。 */
        private const val NEVER = Long.MIN_VALUE / 4

        /** 以 [EndCause.HOST_NOT_READY] 结束时 [SessionState.endDetail] 的值。 */
        const val DETAIL_NO_HOST = "no-host"
    }
}
