package com.p2pscreen.app.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.SystemClock
import android.os.HandlerThread
import android.util.Log
import com.p2pscreen.app.App
import com.p2pscreen.app.session.SessionManager
import com.p2pscreen.core.protocol.SignalLink
import com.p2pscreen.app.session.WebRtcEngine
import com.p2pscreen.core.protocol.ConnectTargetParser
import com.p2pscreen.core.protocol.Crypto.base64UrlEncode
import com.p2pscreen.core.protocol.Crypto.sha256
import com.p2pscreen.core.protocol.DtlsFingerprint
import com.p2pscreen.core.protocol.Json
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.Proto
import com.p2pscreen.core.protocol.Srp
import com.p2pscreen.core.protocol.optDouble
import com.p2pscreen.core.protocol.optLong
import com.p2pscreen.core.protocol.optString
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * 调试用（只在 debug 构建里）：在手机进程内模拟「信令服务 + 宿主」。
 *
 * 不需要电脑就能验证整条链路：信令握手 → WebRTC 建连 → 配对 → 视频画面 → 输入消息。
 *
 * - 信令用内存管道实现 [SignalLink]，消息格式与 PROTOCOL.md 完全一致；
 * - WebRTC 是真的：本机建一条 PeerConnection，发送合成的视频帧（带网格和四个角的标记，用来检查
 *   坐标、留黑边和横竖屏），并把收到的输入画到画面上——指针位置、按下的鼠标键、滚轮位移、
 *   按键和文本各有一个标记，截图就能看出来输入有没有发对；
 * - 配对按协议第 6 节走 SRP（宿主一侧）：配对码是 `123456`，令牌是地址里带的那个。证明不对回 `pair-failed`，
 *   这条连接上错了 5 次回 `bye pair-lockout`，全宿主 5 分钟内配对码错了 20 次回 `bye pair-locked`
 *   （配对码的暂停按 5、10、20、40、60 分钟递增）；`paired` 里带宿主的证明 m2；
 * - 配对之前视频轨传的是占位画面（协议第 4 节），并且除了 hello / pair-start / pair-confirm / bye 之外的消息
 *   一律丢弃、不回 ping，与真实宿主的规则相同；
 * - 可以让「宿主」出问题来验证手机会不会拒绝一台不可信的电脑（冒充者、不合法的公开值、伪造的证明……），
 *   见 [LoopbackHost.simulate] 的 `fault`。
 *
 * 收到的每一条消息都写入 logcat（TAG `P2PScreen-Loopback`）；用 adb 可以模拟宿主离开、崩溃、暂停控制，
 * 见 [LoopbackHost.simulate]。
 */
object LoopbackHost {
    /** 调试构建专用。release 构建里同名对象返回 false，这段代码不会被编译进去。 */
    fun isAvailable(): Boolean = true

    /**
     * 发起到本地宿主的连接。[withToken] 为 false 时地址里不带令牌，走输入配对码的流程。
     *
     * @return null 表示已经开始连接；否则是没有连接的原因，和 [SessionManager.connect] 的返回值相同
     *   （已有会话在进行，或者配对的冷却还没结束）
     */
    fun connect(context: Context, withToken: Boolean): SessionManager.Refused? {
        val host = peer(context.applicationContext)
        val url = buildString {
            append("ws://127.0.0.1:1").append(Proto.SIGNAL_PATH).append("?r=").append(ROOM)
            if (withToken) append("&k=").append(TOKEN)
            append("&n=").append(URLEncoder.encode("回环测试", "UTF-8"))
        }
        val target = ConnectTargetParser.parse(url, deviceName = App.settings.deviceName)
        return SessionManager.connect(context, target, linkFactory = { listener -> host.open(listener) })
    }

    @Volatile
    private var instance: LoopbackPeer? = null

    private fun peer(context: Context): LoopbackPeer = instance ?: synchronized(this) {
        instance ?: LoopbackPeer(context).also { instance = it }
    }

    /**
     * 模拟宿主侧出状况，用来在没有电脑的情况下验证手机的重连、提示和配对时的身份校验
     * （adb 发 `--es cmd host`）。
     *
     * @param action
     *   `leave`：宿主离开房间（服务端给手机发 `left`），随后重新回来；`drop`：宿主进程崩溃或断网，
     *   连接直接断掉、没有任何通知；`pause` / `resume`：宿主暂停 / 恢复远程控制（`host-state`）；
     *   `fault`：之后的配对出问题（见 [mode]），看手机会不会拒绝这台「电脑」；
     *   `warmup-lock`：让全宿主的配对码失败计数先记上 [count] 次，下一两次输错就会触发 `pair-locked`；
     *   `focus`：像真宿主一样报告键盘焦点（PROTOCOL.md 8.7），验证「点了输入框就弹输入法」。
     *   宿主是配对之后才发，这里也一样；没配对的会话上什么也不发。用过一次之后，手机每点一下画面，
     *   这里也会像真宿主那样把此刻的焦点再发给它一次（状态没变也发）。
     * @param awayMs 只对 `leave` 有效：宿主离开房间多久（毫秒），这段时间里手机重连会被告知宿主不在房间
     * @param mode 只对 `fault` 有效：`impostor`（占着宿主位置、不知道配对码的一方：拿猜的秘密硬凑一个证明）、
     *   `bad-b`（公开值 B = 0）、`wrong-method`（`pair-srp` 的 method 和 `pair-start` 不一致）、
     *   `no-m2`（`paired` 里不带 m2）、`silent`（收到 `pair-confirm` 之后不回 `paired`）、
     *   `rotated-token`（宿主换过了令牌，手机手里的旧令牌对不上：回 `bad-token`）、`none`（恢复正常）；
     *   对 `focus` 是焦点状态：`text`（文字输入框）、`text-secure`（密码框）、`other`、`unknown`
     * @return false 表示 action 或 mode 不认识，或者需要会话但当前没有
     */
    fun simulate(context: Context, action: String, awayMs: Long = 0, mode: String? = null, count: Int = 0): Boolean {
        // fault 和 warmup-lock 针对的是之后的连接：进程刚起来、还没有回环会话时也要能设置。
        if (action == "fault" || action == "warmup-lock") peer(context.applicationContext)
        return instance?.simulate(action, awayMs, mode, count) ?: false
    }

    /**
     * 之后的连接里配对要出的问题（调试用，见 [simulate] 的 `fault`）。记在进程里而不是某个会话上：
     * 改了之后一直是这个状态，直到改回 `none`。
     */
    @Volatile
    internal var pairingFault: String = "none"
}

private const val TAG = "P2PScreen-Loopback"
private const val ROOM = "loopbackabcdefgh"
private const val TOKEN = "LoopbackToken012345678"
private const val PAIRING_CODE = "123456"
private const val MAX_ATTEMPTS = 5
private const val UNPAIRED_TIMEOUT_MS = 60_000L

/** 宿主收到 pair-confirm 之后等手机的时间（协议第 6 节）。 */
private const val PAIR_CONFIRM_TIMEOUT_MS = 10_000L

/** 两次 pair-start 之间的最小间隔；发得更快回 rate-limited（协议第 6 节）。 */
private const val MIN_PAIR_START_INTERVAL_MS = 500L

/** 手机点了画面之后，回环宿主隔多久把此刻的焦点再发一次（真宿主是 60–600 毫秒里看完再发）。 */
private const val FOCUS_AGAIN_DELAY_MS = 150L

/** 全宿主的配对码防猜测（协议第 6 节）：5 分钟内配对码被猜错这么多次就暂停接受配对码。 */
private const val CODE_LOCK_THRESHOLD = 20
private const val CODE_LOCK_WINDOW_MS = 5L * 60_000L

/** 每次暂停的时长：最短 5 分钟，1 小时内每再暂停一次就加倍，最长 60 分钟。 */
private val CODE_LOCK_STEPS_MS = listOf(5L, 10L, 20L, 40L, 60L).map { it * 60_000L }

/** 可以让配对出的问题，见 [LoopbackHost.simulate]。 */
private val FAULTS = setOf("none", "impostor", "bad-b", "wrong-method", "no-m2", "silent", "rotated-token")

/**
 * 宿主保存的两个秘密：各有一组盐和验证子（协议第 6 节）。真宿主每次启动时重新生成盐和秘密；
 * 回环宿主用固定的，配对码 `123456`、令牌就是配对地址里带的那个。
 */
private val CODE_SECRET = Srp.HostSecret(sha256("p2pscreen-loopback-code-salt").copyOf(Srp.SALT_BYTES), PAIRING_CODE)
private val TOKEN_SECRET = Srp.HostSecret(sha256("p2pscreen-loopback-token-salt").copyOf(Srp.SALT_BYTES), TOKEN)

/** FAULT rotated-token：宿主像重启过一样换掉了令牌（盐也换了），手里的旧令牌就对不上了。 */
private val ROTATED_TOKEN = "RotatedToken987654321"
private val ROTATED_TOKEN_SECRET = Srp.HostSecret(sha256("p2pscreen-loopback-rotated-salt").copyOf(Srp.SALT_BYTES), ROTATED_TOKEN)

private fun secretFor(method: PairMethod): Srp.HostSecret = if (method == PairMethod.CODE) CODE_SECRET else TOKEN_SECRET

/** `focus` 模拟里认识的焦点状态（PROTOCOL.md 8.7）。 */
private val FOCUS_STATES = setOf("text", "text-secure", "other", "unknown")

private fun otherMethod(method: PairMethod): PairMethod =
    if (method == PairMethod.CODE) PairMethod.TOKEN else PairMethod.CODE

/** 模拟的信令服务和宿主，所有逻辑在一条专用线程上串行执行。 */
class LoopbackPeer(private val context: Context) {
    private val thread = HandlerThread("loopback-host").apply { start() }
    private val handler = Handler(thread.looper)

    fun open(listener: SignalLink.Listener): SignalLink = LoopbackLink(this, listener)

    internal fun post(action: () -> Unit) {
        handler.post(action)
    }

    internal fun start(link: LoopbackLink) {
        val session = LoopbackSession(this, context, link, handler)
        link.session = session
        current = session
        session.start()
    }

    internal fun forward(link: LoopbackLink, text: String) {
        Log.i(TAG, "signal <- $text")
        link.session?.onPhoneMessage(text)
    }

    internal fun close(link: LoopbackLink) {
        val session = link.session
        link.session = null
        session?.close()
    }

    /** 会话关掉了（无论是哪一端先关的），之后就不能再对它做模拟。 */
    internal fun sessionClosed(session: LoopbackSession) {
        if (current === session) current = null
    }

    internal fun simulate(action: String, awayMs: Long, mode: String?, count: Int): Boolean {
        when (action) {
            // 这四个会碰到当前会话里的 PeerConnection、DataChannel 这些原生对象：必须回到宿主线程上做。
            // 广播是在主线程上收到的，在主线程上直接关会话，会和宿主线程同时碰同一个原生对象。
            "leave", "drop", "pause", "resume" -> {
                if (action != "leave" && current == null) return false
                if (action == "leave") {
                    // 先记下离开到什么时候：紧接着发起的新连接要被告知宿主不在房间里。
                    awayUntil = SystemClock.elapsedRealtime() + awayMs
                }
                handler.post {
                    when (action) {
                        // 没有会话（宿主已经不在房间里）的 leave 也算成功：之后 [awayMs] 内新来的手机会被告知宿主不在。
                        "leave" -> current?.simulateLeave()
                        "drop" -> current?.close()
                        "pause" -> current?.pauseControl(true)
                        "resume" -> current?.pauseControl(false)
                    }
                }
            }

            "fault" -> {
                val fault = FAULTS.firstOrNull { it == mode } ?: return false
                LoopbackHost.pairingFault = fault
                Log.i(TAG, "pairing fault is now: $fault")
            }

            // 键盘焦点的报告要经过当前会话的 DataChannel：和 pause / resume 一样回到宿主线程上做。
            "focus" -> {
                val focus = FOCUS_STATES.firstOrNull { it == mode } ?: return false
                handler.post { current?.reportFocus(focus.substringBefore('-'), focus == "text-secure") }
            }

            // 画质是自动档时宿主换了档位，告诉手机此刻发来的画面（PROTOCOL.md 8.3 的 video）：mode 写成「宽x高x帧率」。
            "video" -> {
                val numbers = mode?.split('x')?.map { it.toIntOrNull() } ?: return false
                if (numbers.size != 3 || numbers.any { it == null || it <= 0 }) return false
                handler.post { current?.reportVideo(numbers[0]!!, numbers[1]!!, numbers[2]!!) }
            }

            "warmup-lock" -> handler.post {
                val now = SystemClock.elapsedRealtime()
                repeat(count.coerceIn(0, CODE_LOCK_THRESHOLD)) { codeFailures.addLast(now) }
                Log.i(TAG, "host-wide pairing code failures warmed up to ${codeFailures.size} in the last 5 minutes")
            }

            else -> return false
        }
        return true
    }

    /**
     * 全宿主的配对码又被猜错一次。返回 true 表示因此暂停接受配对码方式的配对（协议第 6 节：
     * 5 分钟内 20 次；每次暂停最短 5 分钟，1 小时内每再暂停一次就加倍，最长 60 分钟）。在宿主线程上调用。
     */
    internal fun recordCodeFailure(): Boolean {
        val now = SystemClock.elapsedRealtime()
        codeFailures.addLast(now)
        codeFailures.removeAll { now - it > CODE_LOCK_WINDOW_MS }
        if (codeFailures.size < CODE_LOCK_THRESHOLD || now < codeLockedUntil) return false
        val repeat = now - codeLockedAt <= 60L * 60_000L
        codeLockStep = if (repeat) (codeLockStep + 1).coerceAtMost(CODE_LOCK_STEPS_MS.lastIndex) else 0
        codeLockedAt = now
        codeLockedUntil = now + CODE_LOCK_STEPS_MS[codeLockStep]
        Log.i(TAG, "accepting code pairing is paused for ${CODE_LOCK_STEPS_MS[codeLockStep] / 1000} s (step ${codeLockStep + 1})")
        return true
    }

    /** 最近 5 分钟里全宿主的配对码被猜错的时刻（协议第 6 节）。只在宿主线程上访问。 */
    private val codeFailures = ArrayDeque<Long>()

    /** 到这个时刻为止暂停接受配对码方式的配对；0 表示没有暂停。 */
    @Volatile
    internal var codeLockedUntil = 0L
        private set

    private var codeLockedAt = 0L
    private var codeLockStep = -1

    /** 配对用的随机数来源：宿主的临时私钥 b、冒充者的盐。 */
    internal val random = SecureRandom()

    /** 宿主离开房间期间新接入的手机：welcome 里没有宿主，要等它回来才有 joined。 */
    internal fun awayRemainingMs(): Long = (awayUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    @Volatile
    private var awayUntil = 0L

    /** 当前接入的那个会话（同一个进程里只会有一个）。 */
    @Volatile
    private var current: LoopbackSession? = null
}

/** 手机侧的信令连接：`connect` / `send` / `close` 都转到宿主线程处理。 */
internal class LoopbackLink(private val host: LoopbackPeer, val listener: SignalLink.Listener) : SignalLink {
    @Volatile
    var session: LoopbackSession? = null

    override fun connect(url: String) {
        host.post { host.start(this) }
    }

    override fun send(text: String): Boolean {
        host.post { host.forward(this, text) }
        return true
    }

    override fun close() {
        host.post { host.close(this) }
    }
}

/** 一台手机接入时宿主侧的状态：PeerConnection、DataChannel、视频源和配对状态。 */
internal class LoopbackSession(
    private val owner: LoopbackPeer,
    private val context: Context,
    private val link: LoopbackLink,
    private val handler: Handler,
) {
    private val painter = FramePainter()

    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var paired = false
    private var closed = false

    /** 进行中的那一次配对（协议第 6 节）；没有时为 null。 */
    private class Pairing(val method: PairMethod, val attempt: Srp.HostAttempt, val honest: Boolean)

    private var pairing: Pairing? = null

    /** 这条连接上手机的证明不对了几次。 */
    private var attempts = 0
    private var lastPairStartAt = 0L

    /** 两端的 DTLS 指纹（协议第 4 节）：宿主 offer 里的 fp_host、手机 answer 里的 fp_phone，会话密钥要混进去。 */
    private var fpHost: ByteArray? = null
    private var fpPhone: ByteArray? = null

    /** 模拟「宿主上暂停了远程控制」的开关（PROTOCOL.md 第 15 节）。 */
    private var controlPaused = false

    /** 连接建立 60 秒后还没配对就关闭连接（PROTOCOL.md 第 6 节，与真实宿主一致）。 */
    private val unpairedTimeout = Runnable {
        if (!paired && !closed) {
            Log.i(TAG, "closing: no pairing within ${UNPAIRED_TIMEOUT_MS / 1000} s")
            sendChannel(mapOf("type" to "bye", "reason" to "unpaired-timeout"))
            handler.postDelayed({ close() }, 100)
        }
    }

    private val factory: PeerConnectionFactory get() = WebRtcEngine.factory(context)

    fun start() {
        link.listener.onOpen()
        val awayMs = owner.awayRemainingMs()
        sendSignal(
            mapOf(
                "type" to "welcome",
                "id" to "ploop01",
                "room" to ROOM,
                "proto" to Proto.VERSION,
                "server" to "p2p-screen-loopback/2",
                "peers" to if (awayMs > 0) emptyList() else listOf(mapOf("id" to Proto.HOST_PEER_ID, "name" to "回环测试")),
            ),
        )
        if (awayMs > 0) Log.i(TAG, "host is away for another $awayMs ms")
        handler.postDelayed({ hostJoins() }, if (awayMs > 0) awayMs else 400)
    }

    /** 宿主已经在房间里：发 joined，紧接着 config，然后 offer（协议 3.5：config 一定在 offer 之前）。 */
    private fun hostJoins() {
        if (closed) return
        link.listener.onMessage(
            Json.write(mapOf("type" to "joined", "peer" to mapOf("id" to Proto.HOST_PEER_ID, "name" to "回环测试"))),
        )
        sendToPhone(
            mapOf(
                "type" to "config",
                "iceServers" to emptyList<Any>(),
                "video" to mapOf(
                    "maxWidth" to FramePainter.DISPLAYS[0].first,
                    "maxHeight" to FramePainter.DISPLAYS[0].second,
                    "maxFps" to FramePainter.FPS,
                    "codec" to "vp8",
                ),
            ),
        )
        createPeer()
        createOffer()
    }

    private fun createPeer() {
        val f = factory
        val created = f.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), pcObserver)
            ?: throw IllegalStateException("loopback: createPeerConnection failed")
        pc = created
        handler.postDelayed(unpairedTimeout, UNPAIRED_TIMEOUT_MS)
        // 协议第 5 节：宿主创建 DataChannel("input")，可靠有序。
        val dc = created.createDataChannel(Proto.DATA_CHANNEL_LABEL, DataChannel.Init().apply { ordered = true })
        channel = dc
        dc.registerObserver(channelObserver)
        val src = f.createVideoSource(true)
        source = src
        val t = f.createVideoTrack("loopbackVideo", src)
        track = t
        created.addTrack(t, listOf("loopbackStream"))
        painter.start(src.capturerObserver)
    }

    /**
     * 把一段要用到 PeerConnection、DataChannel 的处理放回宿主线程，并且只在会话还开着的时候执行。
     * WebRTC 的回调是异步的：手机可能在 offer 发出去之前就离开了（连按两次返回），这时会话已经关掉、
     * 原生对象已经释放，回调回来之后再碰它们就是释放后使用（原生崩溃）。所以回调里一律用这个，
     * 不直接调原生方法；原生对象只在宿主线程上访问，和 [close] 互斥。
     */
    private fun whenOpen(action: () -> Unit) {
        handler.post { if (!closed) action() }
    }

    private fun createOffer() {
        val p = pc ?: return
        p.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) {
                    whenOpen {
                        p.setLocalDescription(
                            object : SdpObserver {
                                override fun onSetSuccess() {
                                    whenOpen {
                                        val sdp = (p.localDescription ?: description).description
                                        fpHost = DtlsFingerprint.fromSdp(sdp)
                                        sendToPhone(mapOf("type" to "offer", "sdp" to sdp))
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    Log.w(TAG, "setLocalDescription failed: $error")
                                }

                                override fun onCreateSuccess(description: SessionDescription) = Unit

                                override fun onCreateFailure(error: String?) = Unit
                            },
                            description,
                        )
                    }
                }

                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createOffer failed: $error")
                }

                override fun onSetSuccess() = Unit

                override fun onSetFailure(error: String?) = Unit
            },
            MediaConstraints(),
        )
    }

    // ------------------------------------------------------------------ 手机发来的信令

    fun onPhoneMessage(text: String) {
        val obj = try {
            Json.parseObject(text)
        } catch (e: Exception) {
            return
        }
        when (obj.optString("type")) {
            "ping" -> link.listener.onMessage(Json.write(mapOf("type" to "pong")))
            "answer" -> {
                val sdp = obj.optString("sdp") ?: return
                fpPhone = DtlsFingerprint.fromSdp(sdp)
                pc?.setRemoteDescription(
                    object : SdpObserver {
                        override fun onSetFailure(error: String?) {
                            Log.w(TAG, "setRemoteDescription(answer) failed: $error")
                        }

                        override fun onCreateSuccess(description: SessionDescription) = Unit
                        override fun onSetSuccess() = Unit
                        override fun onCreateFailure(error: String?) = Unit
                    },
                    SessionDescription(SessionDescription.Type.ANSWER, sdp),
                )
            }

            "candidate" -> {
                val candidate = obj.optString("candidate") ?: return
                pc?.addIceCandidate(
                    IceCandidate(obj.optString("sdpMid"), (obj["sdpMLineIndex"] as? Number)?.toInt() ?: 0, candidate),
                )
            }

            "bye", "leave" -> {
                Log.i(TAG, "phone left: ${obj.optString("type")} ${obj.optString("reason") ?: ""}")
                close()
            }
        }
    }

    // ------------------------------------------------------------------ 模拟宿主侧的状况

    /** 宿主离开房间：服务端先给手机发 `left`，然后宿主把连接全部关掉。 */
    internal fun simulateLeave() {
        sendSignal(mapOf("type" to "left", "id" to Proto.HOST_PEER_ID))
        Log.i(TAG, "simulated: host left the room")
        close()
    }

    /** 调试命令设的「此刻的键盘焦点」；null 表示还没有报告过（相当于真宿主没有在跟踪焦点）。 */
    private var focus: Pair<String, Boolean>? = null

    /** 一共发出去过多少次焦点报告；手机点了一下之后据此判断这期间状态有没有变过。 */
    private var focusReports = 0

    /** 排着的那次补发（每次点击只留最后一次）。 */
    private var focusAgain: Runnable? = null

    /** 像真宿主一样报告电脑上的键盘焦点（PROTOCOL.md 8.7）：只在配对之后发。 */
    internal fun reportFocus(state: String, secure: Boolean) {
        if (!paired || closed) {
            Log.i(TAG, "focus report skipped: not paired")
            return
        }
        focus = state to secure
        sendFocus(state, secure)
    }

    /** 像真宿主一样报告自动画质的档位（PROTOCOL.md 8.3 的 video）：只在配对之后发。 */
    internal fun reportVideo(width: Int, height: Int, fps: Int) {
        if (!paired || closed) {
            Log.i(TAG, "video report skipped: not paired")
            return
        }
        sendChannel(mapOf("type" to "host-state", "video" to mapOf("width" to width, "height" to height, "fps" to fps)))
    }

    private fun sendFocus(state: String, secure: Boolean) {
        focusReports += 1
        sendChannel(mapOf("type" to "focus", "state" to state, "secure" to secure))
    }

    /** 手机点了一下画面、焦点没有换地方：真宿主看完之后会把此刻的状态再发给它一次（PROTOCOL.md 8.7）。 */
    private fun focusAgainAfterClick() {
        val expected = focusReports
        val again = Runnable {
            val f = focus
            // 期间状态变过并且发出去了：不用补发。没有在报告焦点（相当于宿主没在跟踪）也不发。
            if (closed || f == null || focusReports != expected) return@Runnable
            Log.i(TAG, "focus again after the phone's click")
            sendFocus(f.first, f.second)
        }
        focusAgain?.let(handler::removeCallbacks)
        focusAgain = again
        handler.postDelayed(again, FOCUS_AGAIN_DELAY_MS)
    }

    /** 宿主上的「暂停远程控制」开关：暂停期间所有输入消息被丢弃（PROTOCOL.md 第 15 节）。 */
    internal fun pauseControl(paused: Boolean) {
        if (!paired || closed) return
        controlPaused = paused
        sendChannel(
            if (paused) {
                mapOf("type" to "host-state", "control" to false, "reason" to "用户在电脑上暂停了远程控制")
            } else {
                mapOf("type" to "host-state", "control" to true)
            },
        )
        // 真宿主恢复控制时重新开始跟踪焦点，紧接着把此刻的焦点再发一次；这里也一样。
        if (!paused) focus?.let { (state, secure) -> sendFocus(state, secure) }
    }

    private val pcObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "peer connection state: $state")
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit

        override fun onIceCandidate(candidate: IceCandidate) {
            whenOpen {
                sendToPhone(
                    mapOf(
                        "type" to "candidate",
                        "candidate" to candidate.sdp,
                        "sdpMid" to candidate.sdpMid,
                        "sdpMLineIndex" to candidate.sdpMLineIndex,
                    ),
                )
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit

        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit

        override fun onDataChannel(dc: DataChannel) = Unit

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: org.webrtc.RtpReceiver, streams: Array<out org.webrtc.MediaStream>) = Unit
    }

    // ------------------------------------------------------------------ DataChannel：宿主 → 手机

    private val channelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(amount: Long) = Unit

        override fun onStateChange() {
            // 回调在 WebRTC 自己的线程上：state() 也要回到宿主线程上调，免得和 close() 同时碰这个通道。
            whenOpen { Log.i(TAG, "input channel state: ${channel?.state()}") }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val text = String(bytes, Charsets.UTF_8)
            whenOpen { onInput(text) }
        }
    }

    /** 把一条消息发给手机（DataChannel，JSON 文本）。 */
    private fun sendChannel(message: Map<String, Any?>) {
        val text = Json.write(message)
        val dc = channel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
        Log.i(TAG, "channel -> $text")
    }

    /** 把一条信令消息发给手机（模拟服务端的转发：宿主 → 服务端 → 手机）。 */
    private fun sendSignal(message: Map<String, Any?>) {
        val text = Json.write(message)
        Log.i(TAG, "signal -> $text")
        link.listener.onMessage(text)
    }

    /**
     * 宿主发给手机的点对点消息（config / offer / candidate / bye）。服务端转发时把 from 改写为发送者、
     * 删掉 to，其余原样转发（协议 3.2 转发规则），回环宿主照做，不然手机不会把它当成宿主的消息。
     */
    private fun sendToPhone(message: Map<String, Any?>) = sendSignal(message + ("from" to Proto.HOST_PEER_ID))

    // ------------------------------------------------------------------ DataChannel：手机 → 宿主

    private fun onInput(text: String) {
        val obj = try {
            Json.parseObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "input <- (malformed) $text")
            return
        }
        val type = obj.optString("type")
        if (!paired) {
            when (type) {
                "hello" -> {
                    Log.i(TAG, "input <- $text")
                    val proto = obj.optLong("proto")
                    if (proto != null && proto < Proto.VERSION) {
                        // 协议 7.1：手机的协议版本低于 2。
                        Log.w(TAG, "phone protocol $proto is too old; ending the session")
                        sendChannel(mapOf("type" to "error", "code" to "unsupported-version", "message" to "proto $proto"))
                        sendChannel(mapOf("type" to "bye", "reason" to "unsupported-version"))
                        handler.postDelayed({ close() }, 100)
                    }
                }

                "pair-start" -> onPairStart(obj)
                "pair-confirm" -> onPairConfirm(obj)

                "bye" -> onPhoneBye(obj.optString("reason"))

                // 协议第 5、6 节：配对完成之前只处理 hello、pair-start、pair-confirm、bye；不回 ping，其它一律丢弃。
                else -> Log.w(TAG, "DROPPED (not paired) <- $text")
            }
            return
        }
        if (type == "bye") {
            onPhoneBye(obj.optString("reason"))
            return
        }
        if (controlPaused) {
            Log.w(TAG, "DROPPED (control paused) <- $text")
            return
        }
        Log.i(TAG, "input <- $text")
        when (type) {
            "move" -> painter.pointer(obj.optDouble("x") ?: 0.5, obj.optDouble("y") ?: 0.5)

            "move-rel" -> painter.moveRelative(obj.optDouble("dx") ?: 0.0, obj.optDouble("dy") ?: 0.0)

            "button" -> {
                painter.button(obj.optString("button") ?: "left", obj["down"] == true)
                if (obj["down"] == true) focusAgainAfterClick()
            }

            "wheel" -> painter.scroll(obj.optDouble("dy") ?: 0.0, obj.optDouble("dx") ?: 0.0)

            "key" -> if (obj["down"] == true) painter.keyPressed(obj.optString("key") ?: "", obj["mods"] as? List<*>)

            "text" -> {
                val body = obj.optString("text") ?: ""
                painter.textTyped(body.codePointCount(0, body.length))
            }

            "modifier" -> painter.modifier(obj.optString("mod") ?: "", obj["down"] == true)

            "release" -> painter.release()

            "ping" -> sendChannel(mapOf("type" to "pong", "ts" to obj["ts"]))

            "clipboard" -> {
                val body = obj.optString("text") ?: ""
                handler.postDelayed({ if (!closed) sendChannel(mapOf("type" to "clipboard", "text" to "回显：$body")) }, 300)
            }

            "quality" -> sendChannel(mapOf("type" to "host-state", "quality" to obj["level"]))

            "set-display" -> {
                val index = (obj["index"] as? Number)?.toInt() ?: -1
                if (index in FramePainter.DISPLAYS.indices) {
                    painter.setDisplay(index)
                    sendChannel(mapOf("type" to "host-state", "display" to displayInfo(index)))
                } else {
                    sendChannel(mapOf("type" to "error", "code" to "bad-request"))
                }
            }

            else -> sendChannel(mapOf("type" to "error", "code" to "unsupported"))
        }
    }

    private fun badRequest(field: String) {
        Log.w(TAG, "bad pairing message: $field")
        sendChannel(mapOf("type" to "error", "code" to "bad-request", "message" to field))
    }

    /** 手机结束了会话。`auth-failed` 表示手机没能确认这台「电脑」的身份：这正是冒充者会得到的结果。 */
    private fun onPhoneBye(reason: String?) {
        if (reason == "auth-failed") {
            Log.w(TAG, "LOOPBACK RESULT: the phone rejected this host (bye auth-failed); it never received any input")
        } else {
            Log.i(TAG, "phone ended the session: ${reason ?: "(no reason)"}")
        }
        close()
    }

    /** `pair-start`（协议第 6 节）：检查字段，生成 B，回 `pair-srp`。 */
    private fun onPairStart(obj: Map<String, Any?>) {
        val method = PairMethod.fromWireName(obj.optString("method")) ?: return badRequest("pair-start.method")
        val phonePublic = obj.optString("a")?.let { Srp.decodePublic(it) } ?: return badRequest("pair-start.a")
        val now = SystemClock.elapsedRealtime()
        if (now - lastPairStartAt < MIN_PAIR_START_INTERVAL_MS) {
            Log.w(TAG, "pair-start too fast: rate-limited")
            sendChannel(mapOf("type" to "pair-failed", "reason" to "rate-limited"))
            return
        }
        lastPairStartAt = now
        if (method == PairMethod.CODE && now < owner.codeLockedUntil) {
            // 全宿主暂停接受配对码：不影响令牌方式的配对。
            Log.w(TAG, "code pairing is paused host-wide; refusing and closing")
            sendChannel(mapOf("type" to "pair-failed", "reason" to "locked"))
            sendChannel(mapOf("type" to "bye", "reason" to "pair-locked"))
            handler.postDelayed({ close() }, 100)
            return
        }
        val fault = LoopbackHost.pairingFault
        // 冒充者不知道真秘密：拿它猜的那一个（配对码 000000、随便一个令牌）和自己的盐来配。
        val secret = when {
            fault == "impostor" -> impostorSecret(method)
            fault == "rotated-token" && method == PairMethod.TOKEN -> ROTATED_TOKEN_SECRET
            else -> secretFor(method)
        }
        val attempt = Srp.hostBegin(secret, phonePublic, owner.random) ?: return badRequest("pair-start.a")
        val p = Pairing(method, attempt, honest = fault != "impostor")
        pairing = p
        Log.i(TAG, "pairing with $method" + if (fault != "none") " (FAULT: $fault)" else "")
        // 手机应当在 10 秒内发 pair-confirm，超时放弃这一次（不计入失败次数）。
        handler.postDelayed({ if (pairing === p) pairing = null }, PAIR_CONFIRM_TIMEOUT_MS)
        sendChannel(
            mapOf(
                "type" to "pair-srp",
                "method" to (if (fault == "wrong-method") otherMethod(method) else method).wireName,
                "salt" to base64UrlEncode(secret.salt),
                // FAULT bad-b：B = 0，不在 1 ≤ B < N 的范围里，手机必须拒绝。
                "b" to base64UrlEncode(if (fault == "bad-b") ByteArray(Srp.PAD_BYTES) else attempt.publicKey),
            ),
        )
    }

    private fun impostorSecret(method: PairMethod): Srp.HostSecret {
        val salt = ByteArray(Srp.SALT_BYTES).also(owner.random::nextBytes)
        return Srp.HostSecret(salt, if (method == PairMethod.CODE) "000000" else "NotTheRealToken0123456")
    }

    /** `pair-confirm`：核对手机的证明，回 `paired`（带宿主的证明 m2）或者 `pair-failed`。 */
    private fun onPairConfirm(obj: Map<String, Any?>) {
        val p = pairing ?: return badRequest("pair-confirm without a pair-start")
        pairing = null
        val m1 = obj.optString("m1")?.let { Srp.decodeHash(it) } ?: return badRequest("pair-confirm.m1")
        val hostFp = fpHost
        val phoneFp = fpPhone
        if (hostFp == null || phoneFp == null) return badRequest("dtls fingerprint")
        val fault = LoopbackHost.pairingFault
        val m2 = p.attempt.verify(m1, hostFp, phoneFp)
        if (m2 == null) {
            if (p.honest) {
                onWrongProof(p.method)
            } else {
                // FAULT impostor：核对不上是意料之中。它照样把手机的 M1 拼进去硬算一个「证明」发过去，
                // 想让手机相信它就是这台电脑。手机必须拒绝并发 bye auth-failed。
                Log.w(TAG, "FAULT impostor: the phone's proof does not match; sending a forged m2 anyway")
                sendChannel(pairedMessage(base64UrlEncode(p.attempt.hostProof(m1, hostFp, phoneFp))))
            }
            return
        }
        if (fault == "silent") {
            Log.w(TAG, "FAULT silent: not sending paired; the phone must give up by itself")
            return
        }
        handler.removeCallbacks(unpairedTimeout)
        paired = true
        Log.i(TAG, "host proof verified; paired")
        painter.setPaired()
        val message = pairedMessage(hostProof = base64UrlEncode(m2))
        // FAULT no-m2：没有宿主的证明，手机不能把它当成配对完成。
        if (fault == "no-m2") {
            Log.w(TAG, "FAULT no-m2: paired without the host's proof")
            message.remove("m2")
        }
        sendChannel(message)
    }

    /** 宿主的 `paired`（协议 8.1、第 6 节）：[hostProof] 是宿主的证明 m2。 */
    private fun pairedMessage(hostProof: String): MutableMap<String, Any?> = linkedMapOf(
        "type" to "paired",
        "proto" to Proto.VERSION,
        "m2" to hostProof,
        "session" to "loopback01",
        "control" to true,
        "features" to listOf("clipboard", "quality", "display"),
        "host" to hostInfo(),
    )

    /**
     * 手机的证明不对（协议第 6 节）：回 `pair-failed`，计入失败次数。
     * 这条连接上满 5 次，或者全宿主的配对码防猜测被触发：回 `locked`、`bye`，然后关闭连接。
     */
    private fun onWrongProof(method: PairMethod) {
        attempts++
        val reason = if (method == PairMethod.CODE) "bad-code" else "bad-token"
        val hostWide = method == PairMethod.CODE && owner.recordCodeFailure()
        val left = MAX_ATTEMPTS - attempts
        Log.i(TAG, "wrong proof ($reason): $attempts failures on this connection")
        sendChannel(mapOf("type" to "pair-failed", "reason" to reason, "attemptsLeft" to maxOf(left, 0)))
        if (left > 0 && !hostWide) return
        sendChannel(mapOf("type" to "pair-failed", "reason" to "locked"))
        val bye = if (hostWide) "pair-locked" else "pair-lockout"
        Log.w(TAG, "locked ($bye); closing the connection")
        sendChannel(mapOf("type" to "bye", "reason" to bye))
        handler.postDelayed({ close() }, 100)
    }

    private fun displayInfo(index: Int): Map<String, Any?> {
        val (w, h) = FramePainter.DISPLAYS[index]
        return mapOf(
            "index" to index,
            "name" to "回环显示器 ${index + 1}",
            "width" to w,
            "height" to h,
            "scale" to 1,
            "x" to 0,
            "y" to 0,
            "main" to (index == 0),
        )
    }

    private fun hostInfo(): Map<String, Any?> = mapOf(
        "name" to "回环测试",
        "os" to "macos",
        "osVersion" to "loopback",
        "app" to "p2p-screen-loopback/2",
        "display" to displayInfo(painter.displayIndex),
        "displays" to FramePainter.DISPLAYS.indices.map { displayInfo(it) },
    )

    fun close() {
        if (closed) return
        closed = true
        Log.i(TAG, "loopback session closed (paired=$paired)")
        handler.removeCallbacks(unpairedTimeout)
        focusAgain?.let(handler::removeCallbacks)
        val framesStopped = painter.stop()
        try {
            channel?.unregisterObserver()
        } catch (_: Exception) {
        }
        try {
            channel?.dispose()
        } catch (_: Exception) {
        }
        channel = null
        try {
            track?.dispose()
        } catch (_: Exception) {
        }
        track = null
        if (framesStopped) {
            try {
                source?.dispose()
            } catch (_: Exception) {
            }
        }
        source = null
        try {
            pc?.close()
            pc?.dispose()
        } catch (e: Exception) {
            Log.w(TAG, "peer connection dispose failed", e)
        }
        pc = null
        owner.sessionClosed(this)
    }
}

/** 合成画面的三个平面（I420）。 */
private class Planes(val width: Int, val height: Int, val y: ByteArray, val u: ByteArray, val v: ByteArray)

/**
 * 合成视频源。画面里的标记对应收到的输入，截图就能核对：
 * - 整幅画面随滚轮上下移动（回绕）；
 * - 鼠标指针是一个白色小方块，有鼠标键按下时外面多一圈方框；
 * - 顶部一条是按键计数，底部一条是文本字数，左侧四个方块是 Ctrl / Alt / Shift / ⌘ 的保持状态。
 */
private class FramePainter {
    private val running = AtomicBoolean(false)

    @Volatile
    private var thread: Thread? = null

    private val lock = Any()
    private var paired = false
    private var display = 0
    private var pointerX = 0.5f
    private var pointerY = 0.5f
    private var pressed = HashSet<String>()
    private var scrollPx = 0
    private var keys = 0
    private var texts = 0
    private var modifiers = HashSet<String>()
    private val patterns = HashMap<String, Planes>()

    val displayIndex: Int get() = synchronized(lock) { display }

    fun start(observer: CapturerObserver) {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({
            while (running.get()) {
                val begin = System.nanoTime()
                try {
                    emit(observer, begin)
                } catch (e: Exception) {
                    Log.w(TAG, "frame failed", e)
                }
                val rest = 1_000_000_000L / FPS - (System.nanoTime() - begin)
                if (rest > 0) {
                    try {
                        Thread.sleep(rest / 1_000_000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }, "loopback-frames")
        thread = t
        t.start()
    }

    /**
     * 停掉出帧线程并等它退出。退出之后才允许释放视频源：线程还在往视频源里送帧时释放，
     * native 那边会在一把已经销毁的锁上 abort（模拟器上实际崩过一次）。
     * 返回 false 表示线程在 2 秒内没有退出，这时调用方要留着视频源不释放（宁可漏一点内存）。
     */
    fun stop(): Boolean {
        running.set(false)
        val t = thread ?: return true
        thread = null
        t.interrupt()
        return try {
            t.join(STOP_TIMEOUT_MS)
            if (t.isAlive) {
                Log.w(TAG, "frame thread did not stop; keeping the video source alive")
                false
            } else {
                true
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun setPaired() = synchronized(lock) { paired = true }

    fun setDisplay(index: Int) = synchronized(lock) {
        scrollPx = 0
        display = index
    }

    fun pointer(nx: Double, ny: Double) = synchronized(lock) {
        pointerX = nx.toFloat().coerceIn(0f, 1f)
        pointerY = ny.toFloat().coerceIn(0f, 1f)
    }

    fun moveRelative(dx: Double, dy: Double) = synchronized(lock) {
        // 与宿主一致：相对位移的单位是屏幕点，这里的显示器 1 点 = 1 像素。
        pointerX = (pointerX + dx.toFloat() / DISPLAYS[display].first).coerceIn(0f, 1f)
        pointerY = (pointerY + dy.toFloat() / DISPLAYS[display].second).coerceIn(0f, 1f)
    }

    fun button(button: String, down: Boolean) = synchronized(lock) {
        if (down) pressed.add(button) else pressed.remove(button)
    }

    fun scroll(dy: Double, dx: Double) = synchronized(lock) {
        scrollPx = (scrollPx - dy.toInt()).coerceAtLeast(0)
    }

    fun keyPressed(key: String, mods: List<*>?) = synchronized(lock) {
        keys += 1
        Log.i(TAG, "paint: key $key mods=$mods count=$keys")
    }

    fun textTyped(codePoints: Int) = synchronized(lock) {
        texts = (texts + codePoints) % 100000
    }

    fun modifier(mod: String, down: Boolean) = synchronized(lock) {
        if (down) modifiers.add(mod) else modifiers.remove(mod)
    }

    fun release() = synchronized(lock) {
        pressed.clear()
        modifiers.clear()
    }

    // ------------------------------------------------------------------ 画帧

    private class State(
        val display: Int,
        val paired: Boolean,
        val pointerX: Float,
        val pointerY: Float,
        val pressed: Set<String>,
        val scrollPx: Int,
        val keys: Int,
        val texts: Int,
        val modifiers: Set<String>,
    )

    private fun snapshot() = synchronized(lock) {
        State(display, paired, pointerX, pointerY, pressed.toSet(), scrollPx, keys, texts, modifiers.toSet())
    }

    private fun emit(observer: CapturerObserver, timestampNs: Long) {
        val s = snapshot()
        val base = pattern(s.display, s.paired)
        val w = base.width
        val h = base.height
        val buffer = JavaI420Buffer.allocate(w, h)
        val y = buffer.dataY
        val stride = buffer.strideY
        val offset = ((s.scrollPx % h) + h) % h
        for (row in 0 until h) {
            y.position(row * stride)
            y.put(base.y, ((row + offset) % h) * w, w)
        }
        buffer.dataU.put(base.u)
        buffer.dataV.put(base.v)

        // 顶部：按键计数条（每 100 次走满一圈）。底部：文本字数条。
        if (s.paired) {
            bar(y, stride, w, h, top = true, fraction = (s.keys % 100) / 100f)
            bar(y, stride, w, h, top = false, fraction = (s.texts % 100) / 100f)
            val cx = (s.pointerX * (w - 1)).toInt()
            val cy = (s.pointerY * (h - 1)).toInt()
            if (s.pressed.isNotEmpty()) {
                // 有鼠标键按着：指针外面一圈黑白相间的方框。
                ring(y, stride, w, h, cx, cy, half = 54, thickness = 8, value = 16.toByte())
                ring(y, stride, w, h, cx, cy, half = 46, thickness = 4, value = 235.toByte())
            }
            rect(y, stride, w, h, cx, cy, half = 18, value = 16.toByte())
            rect(y, stride, w, h, cx, cy, half = 12, value = 235.toByte())
            val order = listOf("ctrl", "alt", "shift", "meta")
            for ((i, mod) in order.withIndex()) {
                val value = if (mod in s.modifiers) 235.toByte() else 40.toByte()
                for (r in 0 until 40) {
                    val row = 60 + i * 56 + r
                    if (row < h) {
                        y.position(row * stride + 12)
                        for (c in 0 until 40) y.put(value)
                    }
                }
            }
        }

        val frame = VideoFrame(buffer, 0, timestampNs)
        try {
            observer.onFrameCaptured(frame)
        } finally {
            frame.release()
        }
    }

    private fun bar(y: ByteBuffer, stride: Int, w: Int, h: Int, top: Boolean, fraction: Float) {
        val rows = if (top) 0 until 20 else (h - 20) until h
        val filled = (w * fraction).toInt()
        for (row in rows) {
            y.position(row * stride)
            repeat(w) { c -> y.put(if (c < filled) 235.toByte() else 60.toByte()) }
        }
    }

    private fun rect(y: ByteBuffer, stride: Int, w: Int, h: Int, cx: Int, cy: Int, half: Int, value: Byte) {
        for (row in maxOf(0, cy - half) until minOf(h, cy + half + 1)) {
            y.position(row * stride + maxOf(0, cx - half))
            repeat(minOf(w, cx + half + 1) - maxOf(0, cx - half)) { y.put(value) }
        }
    }

    /** 以 (cx, cy) 为中心、边长 2 × half + 1 的空心方框，边框宽 [thickness]。 */
    private fun ring(y: ByteBuffer, stride: Int, w: Int, h: Int, cx: Int, cy: Int, half: Int, thickness: Int, value: Byte) {
        val left = maxOf(0, cx - half)
        val right = minOf(w - 1, cx + half)
        val top = maxOf(0, cy - half)
        val bottom = minOf(h - 1, cy + half)
        for (row in listOf(top, bottom)) {
            repeat(thickness) { t ->
                val r = if (row == top) row + t else row - t
                if (r in top..bottom) {
                    y.position(r * stride + left)
                    repeat(right - left + 1) { y.put(value) }
                }
            }
        }
        for (col in listOf(left, right)) {
            repeat(thickness) { t ->
                val c = if (col == left) col + t else col - t
                if (c in left..right) {
                    for (r in top..bottom) {
                        y.position(r * stride + c)
                        y.put(value)
                    }
                }
            }
        }
    }

    private fun pattern(display: Int, paired: Boolean): Planes = synchronized(patterns) {
        patterns.getOrPut("$display-$paired") { render(display, paired) }
    }

    /** 用 Canvas 画一张静态图，再转成 I420。 */
    private fun render(display: Int, paired: Boolean): Planes {
        val (w, h) = DISPLAYS[display]
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (!paired) {
            canvas.drawColor(Color.rgb(8, 8, 8))
            paint.color = Color.rgb(200, 200, 200)
            paint.textSize = h / 12f
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText("等待配对", w / 2f, h / 2f - h / 40f, paint)
            paint.textSize = h / 30f
            canvas.drawText("Pair to see the screen", w / 2f, h / 2f + h / 16f, paint)
        } else {
            canvas.drawColor(if (display == 0) Color.rgb(27, 42, 65) else Color.rgb(22, 62, 44))
            paint.strokeWidth = 1f
            var x = 0
            while (x <= w) {
                paint.color = if (x % 400 == 0) Color.rgb(130, 170, 220) else Color.rgb(60, 82, 112)
                canvas.drawLine(x.toFloat(), 0f, x.toFloat(), h.toFloat(), paint)
                x += 80
            }
            var yy = 0
            while (yy <= h) {
                paint.color = if (yy % 400 == 0) Color.rgb(130, 170, 220) else Color.rgb(60, 82, 112)
                canvas.drawLine(0f, yy.toFloat(), w.toFloat(), yy.toFloat(), paint)
                yy += 80
            }
            paint.color = Color.WHITE
            paint.textSize = h / 12f
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText("回环测试画面 ${w}×${h}", w / 2f, h / 2f - h / 14f, paint)
            paint.textSize = h / 34f
            canvas.drawText("DISPLAY ${display + 1}  ·  这一行在画面正中央", w / 2f, h / 2f + h / 14f, paint)
            paint.textSize = h / 18f
            val margin = w / 40f
            paint.textAlign = Paint.Align.LEFT
            canvas.drawText("左上 TL", margin, margin + h / 16f, paint)
            canvas.drawText("左下 BL", margin, h - margin, paint)
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText("右上 TR", w - margin, margin + h / 16f, paint)
            canvas.drawText("右下 BR", w - margin, h - margin, paint)
        }
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        bitmap.recycle()
        return toI420(argb, w, h)
    }

    private fun toI420(argb: IntArray, w: Int, h: Int): Planes {
        val y = ByteArray(w * h)
        val halfW = w / 2
        val halfH = h / 2
        val u = ByteArray(halfW * halfH)
        val v = ByteArray(halfW * halfH)
        for (j in 0 until halfH) {
            for (i in 0 until halfW) {
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0..1) {
                    val row = (2 * j + dy) * w
                    for (dx in 0..1) {
                        val p = argb[row + 2 * i + dx]
                        r += (p shr 16) and 255
                        g += (p shr 8) and 255
                        b += p and 255
                    }
                }
                r /= 4
                g /= 4
                b /= 4
                u[j * halfW + i] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                v[j * halfW + i] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
        }
        for (k in argb.indices) {
            val p = argb[k]
            y[k] = ((((66 * ((p shr 16) and 255)) + (129 * ((p shr 8) and 255)) + (41 * (p and 255)) + 128) shr 8) + 16).toByte()
        }
        return Planes(w, h, y, u, v)
    }

    companion object {
        /** 两台「显示器」的像素尺寸（点 = 像素）。 */
        val DISPLAYS = listOf(1280 to 720, 960 to 600)
        const val FPS = 15
        private const val STOP_TIMEOUT_MS = 2_000L
    }
}
