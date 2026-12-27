package com.p2pscreen.app.session

import android.content.Context
import android.util.Log
import com.p2pscreen.app.debug.DebugHooks
import com.p2pscreen.core.protocol.IceServer
import com.p2pscreen.core.protocol.PeerMessage
import com.p2pscreen.core.protocol.PeerState
import com.p2pscreen.core.protocol.PeerTransport
import com.p2pscreen.core.protocol.Proto
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** 全进程共享的 WebRTC 工厂和 EGL 上下文（解码器和渲染器要共用同一个上下文）。 */
object WebRtcEngine {
    private const val TAG = "P2PScreen-WebRTC"

    val eglBase: EglBase by lazy { EglBase.create() }

    @Volatile
    private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions(),
        )
        val created = PeerConnectionFactory.builder()
            // 手机端只收视频。编码器工厂是给调试用的本地回环测试准备的。
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            // 硬件解码优先（H.264 / VP8 / VP9 / AV1），没有硬解时自动回退到软件解码。
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
        factory = created
        return created
    }
}

/**
 * 一条到宿主的 RTCPeerConnection：手机是 answer 一方（PROTOCOL.md 第 3.5 节）。
 * 实现 core 模块的 [PeerTransport] 接口；视频轨是 Android 侧才关心的事，单独通过 [onVideoTrack] 报告。
 *
 * 所有回调都通过 [post] 转到会话线程；除了 [send]，公开方法只在会话线程调用。
 * [send] 从主线程来（触摸事件），连接却在会话线程上关闭，所以 [send] 和 [close] 用对象锁互斥。
 */
class WebRtcPeer(
    context: Context,
    iceServers: List<IceServer>,
    private val post: (() -> Unit) -> Unit,
    private val listener: PeerTransport.Listener,
    private val onVideoTrack: (VideoTrack) -> Unit,
) : PeerTransport {
    private val pcObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        // 连不上时用户反馈的日志里要能看到建连停在哪一步，所以这两个状态照常写进日志（不含地址）。
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ice connection state: $state")
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            post {
                if (disposed.get()) return@post
                Log.i(TAG, "peer connection state: $state")
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> listener.onPeerState(PeerState.CONNECTED)
                    PeerConnection.PeerConnectionState.DISCONNECTED -> listener.onPeerState(PeerState.DISCONNECTED)
                    PeerConnection.PeerConnectionState.FAILED -> listener.onPeerState(PeerState.FAILED)
                    PeerConnection.PeerConnectionState.CLOSED -> listener.onPeerState(PeerState.CLOSED)
                    PeerConnection.PeerConnectionState.NEW, PeerConnection.PeerConnectionState.CONNECTING -> Unit
                }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            Log.i(TAG, "ice gathering state: $state")
        }

        override fun onIceCandidate(iceCandidate: IceCandidate) {
            val sdp = iceCandidate.sdp ?: ""
            DebugHooks.trace { "local candidate: ${candidateSummary(sdp)}" }
            // debug 构建的测试钩子：模拟打洞永远不成功的网络（release 里恒为 false）。
            if (blackholeIce) {
                DebugHooks.trace { "blackhole: dropped local candidate ${iceCandidate.sdp}" }
                return
            }
            val candidate = PeerMessage.Candidate(iceCandidate.sdp, iceCandidate.sdpMid, iceCandidate.sdpMLineIndex)
            post { if (!disposed.get()) listener.onLocalCandidate(candidate) }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onDataChannel(dc: DataChannel) {
            // 协议约定只有一条通道，label 固定为 input；其它的忽略。
            if (dc.label() != Proto.DATA_CHANNEL_LABEL) return
            post {
                if (disposed.get()) {
                    // 这条连接在通道送到之前就已经丢弃：通道随它作废，只释放、不再注册观察者。
                    disposeQuietly(dc)
                } else {
                    onInputChannel(dc)
                }
            }
        }

        override fun onRenegotiationNeeded() = Unit

        // Unified Plan：远端轨道在 setRemoteDescription 时通过 onTrack 报告；onAddTrack 是旧接口，两种都处理。
        override fun onTrack(transceiver: RtpTransceiver) {
            onRemoteTrack(transceiver.receiver)
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            onRemoteTrack(receiver)
        }

        private fun onRemoteTrack(receiver: RtpReceiver) {
            val track = receiver.track() as? VideoTrack ?: return
            // 连接已经丢弃时迟到的事件不报：那条轨跟着旧连接一起作废了。
            post { if (!disposed.get()) onVideoTrack(track) }
        }
    }

    val peerConnection: PeerConnection

    /** 连接关闭时置空。主线程的 [send] 会读它，所以要 volatile。 */
    @Volatile
    private var channel: DataChannel? = null

    private val disposed = AtomicBoolean(false)

    /** 见 [DebugHooks.blackholeIce]：连接创建时的值，之后不再变。 */
    private val blackholeIce = DebugHooks.blackholeIce

    init {
        val rtcConfig = PeerConnection.RTCConfiguration(
            iceServers.map { server ->
                PeerConnection.IceServer.builder(server.urls)
                    .setUsername(server.username ?: "")
                    .setPassword(server.credential ?: "")
                    .createIceServer()
            },
        )
        // 不限制候选地址范围：局域网直连需要主机候选，跨网络时靠 STUN / TURN。
        val pc = WebRtcEngine.factory(context).createPeerConnection(rtcConfig, pcObserver)
            ?: throw IllegalStateException("createPeerConnection failed")
        peerConnection = pc
        DebugHooks.watch(pc) // 调试构建的延迟探针读接收统计用；release 里什么都不做
        DebugHooks.trace { "peer created with ${iceServers.size} ICE servers, blackholeIce=$blackholeIce" }
    }

    /**
     * 接受宿主的 offer：setRemoteDescription → createAnswer → setLocalDescription。
     * 结果（answer 的 SDP，失败为 null）在会话线程上回给 [onAnswer]。
     */
    override fun acceptOffer(offerSdp: String, onAnswer: (answerSdp: String?) -> Unit) {
        peerConnection.setRemoteDescription(
            object : SdpObserverAdapter() {
                override fun onSetSuccess() {
                    post { createAnswer(onAnswer) }
                }

                override fun onSetFailure(error: String?) {
                    Log.w(TAG, "setRemoteDescription failed: $error")
                    post { onAnswer(null) }
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, offerSdp),
        )
    }

    private fun createAnswer(onAnswer: (answerSdp: String?) -> Unit) {
        if (disposed.get()) return
        peerConnection.createAnswer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(description: SessionDescription) {
                    post {
                        if (disposed.get()) return@post
                        peerConnection.setLocalDescription(
                            object : SdpObserverAdapter() {
                                override fun onSetSuccess() {
                                    post {
                                        if (!disposed.get()) onAnswer(peerConnection.localDescription?.description ?: description.description)
                                    }
                                }

                                override fun onSetFailure(error: String?) {
                                    Log.w(TAG, "setLocalDescription failed: $error")
                                    post { onDoneFailure(onAnswer) }
                                }
                            },
                            description,
                        )
                    }
                }

                override fun onCreateFailure(error: String?) {
                    Log.w(TAG, "createAnswer failed: $error")
                    post { onDoneFailure(onAnswer) }
                }
            },
            MediaConstraints(),
        )
    }

    /** 连接已经被丢弃之后就不再回调：会话流程那边拿不到这条连接的结果，也不需要。 */
    private fun onDoneFailure(onAnswer: (String?) -> Unit) {
        if (!disposed.get()) onAnswer(null)
    }

    override fun addCandidate(candidate: PeerMessage.Candidate): Boolean {
        val sdp = candidate.candidate ?: return false // null 表示对方的候选收集结束
        DebugHooks.trace { "remote candidate: ${candidateSummary(sdp)}" }
        // debug 构建的测试钩子：模拟打洞永远不成功的网络（release 里恒为 false）。
        if (blackholeIce) {
            DebugHooks.trace { "blackhole: dropped remote candidate $sdp" }
            return false
        }
        if (disposed.get()) return false
        return peerConnection.addIceCandidate(IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex ?: 0, sdp))
    }

    /**
     * 发一条 JSON 文本。移动 / 滚动这类高频消息在发送缓冲已经堆积时直接丢弃，
     * 避免网络拥塞时把过期的指针位置排队补发出去。
     */
    @Synchronized
    override fun send(text: String): Boolean {
        // 必须和 close() 互斥：连接在会话线程上关掉之后再调用已经释放的通道会抛异常。
        // 触摸事件来自主线程，惯性滚动会在断线的那一瞬间还在发滚轮消息。
        val dc = channel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (isHighFrequency(text) && dc.bufferedAmount() > DROP_MOVE_BUFFER_BYTES) return false
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    @Synchronized
    override fun close() {
        if (!disposed.compareAndSet(false, true)) return
        disposeQuietly(channel)
        channel = null
        try {
            peerConnection.close()
            peerConnection.dispose()
        } catch (e: Exception) {
            Log.w(TAG, "peerConnection dispose failed", e)
        }
    }

    private fun disposeQuietly(dc: DataChannel?) {
        if (dc == null) return
        try {
            dc.unregisterObserver()
        } catch (_: Exception) {
        }
        try {
            dc.dispose()
        } catch (_: Exception) {
        }
    }

    /** 调试日志用的候选摘要：地址、端口、传输协议、类型（`host` / `srflx` / `relay` …）。 */
    private fun candidateSummary(sdp: String): String {
        // 格式：candidate:<foundation> <component> <transport> <priority> <address> <port> typ <type> …
        val parts = sdp.trim().substringAfter("candidate:", sdp.trim()).split(' ').filter { it.isNotEmpty() }
        val type = parts.indexOf("typ").let { if (it >= 0) parts.getOrNull(it + 1) else null }
        return "${parts.getOrNull(4) ?: "?"}:${parts.getOrNull(5) ?: "?"} ${parts.getOrNull(2) ?: "?"} typ ${type ?: "?"}"
    }

    /** 只在会话线程上调用；和主线程的 [send] 互斥。 */
    @Synchronized
    private fun onInputChannel(dc: DataChannel) {
        if (disposed.get()) {
            disposeQuietly(dc)
            return
        }
        channel = dc
        dc.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(amount: Long) = Unit

                override fun onStateChange() = reportChannelState()

                override fun onMessage(buffer: DataChannel.Buffer) {
                    // 二进制消息不在协议里；文本在这里就地解码（很便宜），状态处理交给会话线程。
                    if (buffer.binary) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val text = String(bytes, Charsets.UTF_8)
                    post { if (!disposed.get()) listener.onChannelMessage(text) }
                }
            },
        )
        reportChannelState()
    }

    /** 把通道当前的状态翻译成「打开了 / 关闭了 / 还在连接」，在会话线程上报告。 */
    private fun reportChannelState() {
        post {
            if (disposed.get()) return@post
            when (channel?.state() ?: DataChannel.State.CLOSED) {
                DataChannel.State.OPEN -> listener.onChannelState(open = true, closed = false)
                DataChannel.State.CLOSED, DataChannel.State.CLOSING -> listener.onChannelState(open = false, closed = true)
                DataChannel.State.CONNECTING -> listener.onChannelState(open = false, closed = false)
            }
        }
    }

    private companion object {
        private const val TAG = "P2PScreen-WebRTC"
        private const val DROP_MOVE_BUFFER_BYTES = 256L * 1024

        fun isHighFrequency(text: String): Boolean = text.startsWith("{\"type\":\"move") || text.startsWith("{\"type\":\"wheel")
    }
}

/** SDP 观察者的空实现：只覆盖用得到的那一个回调。 */
abstract class SdpObserverAdapter : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit

    override fun onSetSuccess() = Unit

    override fun onCreateFailure(error: String?) = Unit

    override fun onSetFailure(error: String?) = Unit
}
