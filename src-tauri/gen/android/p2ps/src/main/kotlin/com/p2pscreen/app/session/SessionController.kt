package com.p2pscreen.app.session

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.p2pscreen.app.BuildConfig
import com.p2pscreen.app.R
import com.p2pscreen.app.debug.DebugHooks
import com.p2pscreen.app.settings.AppSettings
import com.p2pscreen.core.geometry.CoordinateMapper
import com.p2pscreen.core.geometry.VideoSize
import com.p2pscreen.core.gesture.TouchGestureProcessor
import com.p2pscreen.core.input.InputPipeline
import com.p2pscreen.core.protocol.Cancellable
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.DisplayInfo
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.IceServer
import com.p2pscreen.core.protocol.InputEncoder
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairLockoutGate
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.PairingCode
import com.p2pscreen.core.protocol.PeerTransport
import com.p2pscreen.core.protocol.Proto
import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.protocol.SessionDriver
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.SignalLink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/**
 * 一次到宿主的会话：信令 → WebRTC → 配对 → 输入。
 *
 * 协议流程（什么时候建连接、什么时候配对、断线怎么重连）在 core 模块的 [SessionDriver] 里，那里有完整的单元测试；
 * 这个类只做 Android 侧的接线：
 * - 协议相关的一切都在会话线程上串行执行（[post]），对外数据用 Flow 发布；
 * - 输入事件来自主线程（触摸、按键），由 [InputPipeline] 的配对闸门把关：只有 [SessionState.inputEnabled]
 *   为 true（已配对且宿主接受控制）时才会有输入消息发出去；
 * - 管理宿主发来的视频轨（界面通过 [addVideoSink] 接到渲染器）。
 */
class SessionController(
    private val appContext: Context,
    val target: ConnectTarget,
    private val settings: AppSettings,
    private val clientTag: String,
    /**
     * 信令连接的工厂。默认是 WebSocket；调试用的本地回环测试会换成内存管道。
     * 「重新连接」发起新会话时要原样带上。
     */
    val linkFactory: ((SignalLink.Listener) -> SignalLink)? = null,
    initialPairingCode: String? = null,
    /**
     * 配对被宿主拒绝之后的冷却（PROTOCOL.md 第 6 节）。冷却按电脑记、要跨会话生效，所以由 [SessionManager]
     * 持有，这里只是在本会话结束时登记、在提交配对码之前核对。
     */
    private val lockoutGate: PairLockoutGate? = null,
) {
    /** 给用户看的一条提示。 */
    data class Notice(val text: String)

    private val thread = HandlerThread("p2p-session").apply { start() }
    private val handler = Handler(thread.looper)

    /** 坐标换算只在主线程读写（触摸事件、布局变化都在主线程）。 */
    val mapper = CoordinateMapper()

    /** 下一帧需要 flush 输入缓冲时调用（界面用 Choreographer 安排一帧）。 */
    @Volatile
    var flushListener: (() -> Unit)? = null

    /** 手势识别的界面回调，由控制界面设置。 */
    @Volatile
    var uiHooks: TouchGestureProcessor.Hooks = TouchGestureProcessor.Hooks.NONE

    /** 配对闸门当前是否打开：只在变化时才去动 [pipeline]。 */
    @Volatile
    private var gateOpen = false

    /** 见过几份焦点报告（`FocusInfo.reports`）。 */
    @Volatile
    private var seenFocusReports: Int? = null

    private val driverListener = object : SessionDriver.Listener {
        override fun onState(state: SessionState) {
            // 先记下冷却再发布状态：界面一看到会话结束就会去查还要等多久。
            val wasEnded = stateEmitter.value.phase == SessionPhase.ENDED
            if (!wasEnded && state.phase == SessionPhase.ENDED) {
                when (state.endCause) {
                    // 这一条连接上失败 5 次：两种方式都至少等 30 秒。
                    EndCause.PAIR_LOCKOUT -> lockoutGate?.lockout(target)

                    // 宿主暂停接受配对码：只有配对码要等（5 分钟起，重试后仍然收到就继续等）。
                    EndCause.PAIR_LOCKED -> lockoutGate?.lockCode(target)

                    else -> Unit
                }
            }
            stateEmitter.value = state
            // 配对闸门：只有已配对且宿主接受控制时才放行输入。关闸时输入管线自己会清掉本地状态。
            val open = state.inputEnabled
            if (open != gateOpen) {
                gateOpen = open
                if (open) pipeline.unlock() else pipeline.lock()
            }
            // 宿主又报了一次焦点（换了输入框或者输入位置）：输入法记下的电脑输入框末尾不能再用了。
            // 每一份报告都让 reports 加一，状态相同的报告也要算。
            val reports = state.focus?.reports
            if (gateOpen && reports != seenFocusReports) pipeline.onHostFocusChanged()
            seenFocusReports = reports
        }

        override fun onPairError(reason: String?) {
            pairErrorEmitter.value = reason
        }

        override fun onHostDisplay(display: DisplayInfo?) {
            displayEmitter.value = display
        }

        override fun onNotice(text: String) {
            noticeEmitter.tryEmit(Notice(text))
        }

        override fun onCodedNotice(code: String, args: List<String>) {
            // 本端自己发的提示，按 code 取本地语言（i18n）；认不出的 code 忽略。
            if (code != "proto-newer") return
            val who = appContext.getString(if (args.getOrNull(0) == "signal") R.string.who_signal else R.string.who_host)
            val proto = args.getOrNull(1)?.toIntOrNull() ?: return
            val mine = args.getOrNull(2)?.toIntOrNull() ?: Proto.VERSION
            noticeEmitter.tryEmit(Notice(appContext.getString(R.string.notice_proto_newer, who, proto, mine)))
        }

        override fun onHostErrorNotice(code: String) {
            // 电脑端的权限/采集状态（全部非致命：不断开、不重连、不挡操作），按 code 维护常驻提示集合；
            // `*-restored` 是清除信号，把对应的提示消掉。按 code 分支，message 字段不解析（宿主侧给人看的兜底）。
            // 未知 code 到不了这里（driver 层只打日志）。
            val current = hostNoticesEmitter.value
            val next = when (code) {
                "screen-restored" -> current - setOf("no-screen-permission", "screen-unavailable")
                "accessibility-restored" -> current - setOf("no-accessibility")
                "no-screen-permission", "screen-unavailable", "no-accessibility" -> current + setOf(code)
                else -> return
            }
            if (next != current) hostNoticesEmitter.value = next
        }

        override fun onClipboard(text: String) {
            clipboardEmitter.tryEmit(text)
        }

        override fun onPaired() {
            // 配对成功了：这一条连接上的失败次数在宿主那边已经不再重要。
            lockoutGate?.clearLockout(target)
            // 本地回环测试不是一台真实的电脑，不进「最近连接」。
            if (linkFactory == null) {
                settings.addRecentTarget(target.signalingAddress, target.room, target.displayName, target.guest)
            }
        }
    }

    private val environment = object : SessionDriver.Environment {
        override fun createSignal(listener: SignalLink.Listener): SignalLink =
            linkFactory?.invoke(listener) ?: WebSocketSignalLink(listener, ::post)

        override fun createPeer(iceServers: List<IceServer>, listener: PeerTransport.Listener): PeerTransport =
            WebRtcPeer(appContext, iceServers, ::post, listener, ::onVideoTrack)

        override fun now(): Long = SystemClock.elapsedRealtime()

        override fun after(delayMs: Long, action: () -> Unit): Cancellable {
            val runnable = Runnable(action)
            handler.postDelayed(runnable, delayMs)
            return Cancellable { handler.removeCallbacks(runnable) }
        }

        override fun log(message: String) {
            Log.i(TAG, message)
        }

        override fun warn(message: String) {
            Log.w(TAG, message)
        }
    }

    private val driver: SessionDriver = SessionDriver(
        target,
        SessionDriver.Profile(
            deviceName = settings.deviceName,
            clientTag = clientTag,
            qualityPreference = { settings.quality },
            holdingKeys = ::holdingKeys,
        ),
        environment,
        driverListener,
        initialPairingCode,
    )

    /**
     * 「点了电脑画面上的输入框就弹出输入法」（规则在 core 的 AutoImePolicy，PROTOCOL.md 8.7）。归会话所有：
     * 界面重建、退出控制界面再进来，谁弹的输入法、用户收起过这些都还记得。
     */
    val autoIme = AutoImeController(
        autoEnabled = { settings.autoImeKeyboard },
        // 延时任务要在主线程上跑：输入法的显示状态、会话状态都是到主线程才交给它的。
        later = ::laterOnMain,
        // release 构建里 DebugHooks.trace 是空实现，这条日志不会被拼出来。
        log = { message -> if (BuildConfig.DEBUG) DebugHooks.trace { message } },
    )

    val pipeline: InputPipeline = InputPipeline(
        mapper,
        // 发出去的点击要记一笔：宿主每次收到点击都会把点完的焦点再报告一次。
        transport = { text ->
            autoIme.noteSent(text)
            driver.sendInput(text)
        },
        encode = { InputEncoder.encode(it) },
        now = SystemClock::uptimeMillis,
        requestFlush = { flushListener?.invoke() },
        hooks = object : TouchGestureProcessor.Hooks {
            override fun onLongPress() = uiHooks.onLongPress()

            override fun onTwoFingerHold() = uiHooks.onTwoFingerHold()

            override fun onCursorMoved(x: Float, y: Float) = uiHooks.onCursorMoved(x, y)
        },
    )

    private val stateEmitter = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = stateEmitter

    private val videoTrackEmitter = MutableStateFlow<VideoTrack?>(null)

    /** 宿主发来的视频轨。会话结束时变成 null。界面通过 [addVideoSink] / [removeVideoSink] 连到渲染器。 */
    val videoTrack: StateFlow<VideoTrack?> = videoTrackEmitter

    private val pairErrorEmitter = MutableStateFlow<String?>(null)

    /** 最近一次配对失败的原因（`bad-code` / `bad-token` / `rate-limited` / `locked`），成功或重新提交后清空。 */
    val pairError: StateFlow<String?> = pairErrorEmitter

    private val displayEmitter = MutableStateFlow<DisplayInfo?>(null)

    /** 当前被采集的宿主显示器（点数），配对成功和切换显示器后更新。 */
    val hostDisplay: StateFlow<DisplayInfo?> = displayEmitter

    private val noticeEmitter = MutableSharedFlow<Notice>(extraBufferCapacity = 32)
    val notices: SharedFlow<Notice> = noticeEmitter

    /** 活着的电脑端权限/采集提示 code（no-screen-permission / screen-unavailable / no-accessibility）。 */
    private val hostNoticesEmitter = MutableStateFlow<Set<String>>(emptySet())

    /** 电脑端常驻提示的 code 集合；界面层用 [com.p2pscreen.app.ui.SessionTexts.hostNotice] 取本地语言文案。 */
    val hostNotices: StateFlow<Set<String>> = hostNoticesEmitter

    private val clipboardEmitter = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** 宿主同步过来的剪贴板文字（需要界面写入本机剪贴板）。 */
    val clipboardFromHost: SharedFlow<String> = clipboardEmitter

    /** 已经被替换、等界面摘掉渲染器后才能释放的视频轨。 */
    private val retiredTracks = ArrayList<VideoTrack>()
    private val sinks = ConcurrentHashMap<VideoSink, VideoTrack>()

    // ================================================================== 对外接口

    fun start() = post { driver.start() }

    /** 用户主动断开。 */
    fun disconnect() = post { driver.disconnect() }

    /** 会话已经结束、界面也关掉之后调用：释放传输和会话线程。 */
    fun dispose() = post {
        driver.dispose()
        thread.quitSafely()
    }

    /** 这次运行里配对成功过的配对码（只在内存里）。用户点「重新连接」时沿用。 */
    val verifiedPairingCode: String? get() = driver.verifiedPairingCode

    /** 没有令牌可用、需要用户输入配对码时为 true。 */
    val needsPairingCode: Boolean get() = driver.needsPairingCode

    /**
     * 上一次配对没有成功、连接还开着、手里还有凭据时为 true：不改任何东西就能再试一次
     * （例如宿主回 `pair-failed rate-limited`）。
     */
    val canRetryPairing: Boolean get() = driver.canRetryPairing

    /** 现在用 [method] 配对这台电脑是否被冷却挡住（PROTOCOL.md 第 6 节）；不受影响时为 null。 */
    fun pairingCooldown(method: PairMethod): PairCooldown? = lockoutGate?.cooldown(target, method)

    /**
     * 提交配对码。返回 false 表示现在不能配对：格式不对、现在不是在等配对，
     * 或者宿主暂停接受配对码的冷却还没结束（见 [pairingCooldown]，界面要先给出说明）。
     */
    fun pair(code: String): Boolean {
        val normalized = PairingCode.normalize(code) ?: return false
        if (pairingCooldown(PairMethod.CODE) != null) return false
        return onSessionThreadResult { driver.pair(normalized) }
    }

    /** 用手里已有的凭据再配对一次。返回 false 表示现在不能重试（见 [canRetryPairing]）。 */
    fun retryPairing(): Boolean = onSessionThreadResult { driver.retryPairing() }

    fun setQuality(level: QualityLevel) = post { driver.setQuality(level) }

    fun setDisplay(index: Int) = post { driver.setDisplay(index) }

    /** 把手机剪贴板里的文字发到电脑（用户主动操作）。 */
    fun sendClipboard(text: String) = post { driver.sendClipboard(text) }

    /** 设置变了：手势参数、画质偏好。 */
    fun applySettings() = post {
        val density = appContext.resources.displayMetrics.density
        pipeline.applyGestureConfig(settings.gestureConfig(density))
        driver.applyQualityPreference()
    }

    // ------------------------------------------------------------------ 视频渲染

    /**
     * 把界面上的渲染器接到一条视频轨上。返回 false 表示这条轨已经随旧连接一起释放了（正在重连），
     * 没有接上；新的视频轨到了界面会再调用一次。
     */
    fun addVideoSink(track: VideoTrack, sink: VideoSink): Boolean {
        return try {
            track.addSink(sink)
            sinks[sink] = track
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "video track is disposed, sink not attached")
            sinks.remove(sink)
            false
        }
    }

    fun removeVideoSink(track: VideoTrack, sink: VideoSink) {
        sinks.remove(sink)
        try {
            track.removeSink(sink)
        } catch (e: Exception) {
            Log.w(TAG, "removeSink failed", e)
        }
        post { releaseRetiredTracks() }
    }

    /**
     * 宿主发来了视频轨（会话线程）。同一条轨只报告一次。
     *
     * 重连时界面还挂着上一条连接的轨：旧连接一释放，那条轨就不能再碰（调用它的任何方法都会抛
     * `IllegalStateException`），所以这里一律先看 [trackId] 再用。
     */
    private fun onVideoTrack(track: VideoTrack) {
        val previous = videoTrackEmitter.value
        val previousId = trackId(previous)
        val newId = trackId(track)
        if (newId == null) {
            // 迟到的事件：这条轨属于一条已经丢弃的连接。
            Log.w(TAG, "ignoring video track of a released connection")
            return
        }
        if (previousId == newId) return
        Log.i(TAG, "video track received: $newId" + if (previous != null && previousId == null) " (previous track already released)" else "")
        if (previous != null) retiredTracks += previous
        videoTrackEmitter.value = track
        releaseRetiredTracks()
    }

    /** 轨的标识；轨不存在或已经随连接释放时为 null。 */
    private fun trackId(track: VideoTrack?): String? =
        if (track == null || track.isDisposed) null else try { track.id() } catch (_: IllegalStateException) { null }

    /** 释放已经不在使用、界面也摘掉了渲染器的旧视频轨。 */
    private fun releaseRetiredTracks() {
        val inUse = sinks.values.toSet()
        val free = retiredTracks.filter { it !in inUse }
        retiredTracks.removeAll(free)
        for (track in free) {
            try {
                if (!track.isDisposed) track.dispose()
            } catch (e: Exception) {
                Log.w(TAG, "track dispose failed", e)
            }
        }
    }

    /** 这台手机是否有按住未松开的键或鼠标键（保活频率随之提高，见 PROTOCOL.md 13）。 */
    private fun holdingKeys(): Boolean =
        !pipeline.keyboard.isIdle || pipeline.gestures.pressedButton != null || pipeline.isLeftButtonLocked

    // ------------------------------------------------------------------ 工具

    private fun post(action: () -> Unit) {
        handler.post(action)
    }

    /** 把一段代码交给会话线程执行并同步取回布尔结果（调用方不能在会话线程上）。 */
    private fun onSessionThreadResult(action: () -> Boolean): Boolean {
        if (Looper.myLooper() == thread.looper) return action()
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                result.set(action())
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        latch.await(2, TimeUnit.SECONDS)
        return result.get()
    }

    companion object {
        private const val TAG = "P2PScreen-Session"

        private val MAIN = Handler(Looper.getMainLooper())

        /** 延时后在主线程执行一段代码；返回取消的办法。 */
        private fun laterOnMain(delayMs: Long, action: () -> Unit): () -> Unit {
            val runnable = Runnable(action)
            MAIN.postDelayed(runnable, delayMs)
            return { MAIN.removeCallbacks(runnable) }
        }

        /** hello 里的实现标识，形如 `android/0.1.0`。 */
        val defaultClientTag: String get() = Proto.CLIENT_PREFIX + BuildConfig.VERSION_NAME
    }
}
