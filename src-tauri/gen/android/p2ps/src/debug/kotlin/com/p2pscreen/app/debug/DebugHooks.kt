package com.p2pscreen.app.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import com.p2pscreen.app.R
import com.p2pscreen.app.session.WebRtcEngine
import org.webrtc.PeerConnection
import com.p2pscreen.app.ui.RemoteActivity
import org.webrtc.Logging
import java.lang.ref.WeakReference

/**
 * debug 构建专用的测试钩子（release 构建里 [DebugHooks] 的两个方法是空实现）。
 *
 * `adb shell input` 只能注入单点触摸，没法验证双指滚动；这里让 adb 通过广播往控制界面注入
 * 多点触摸事件和输入法文字，在没有真机时验证整条链路（正式代码不依赖它）：
 *
 * ```
 * # 在画面中央点一下（x、y 是画面上的归一化坐标；加 --ez screen true 时是「屏幕上看得见的那块画面」里的比例，放大之后也能用）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd tap --ef x 0.25 --ef y 0.75
 * # 在同一个位置连点两下（验证双击）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd tap --ez screen true --ef x 0.5 --ef y 0.5 --ei count 2
 * # 单指从看得见的画面的 (x1, y1) 拖到 (x2, y2)（比例），700 毫秒：左键拖动
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd drag --ef x1 0.3 --ef y1 0.6 --ef x2 0.7 --ef y2 0.3 --ei duration 700
 * # 双指向上滑 300 像素（手指抬起后应出现惯性滚动）；画面放大之后同样的命令就是移动画面
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd scroll --ef dy -300 --ei duration 300
 * # 双指捏合 / 张开：两指中点在看得见的画面的 (cx, cy)（比例），间距从 2×spread 变成 2×spread×factor；factor 小于 1 是缩小
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd pinch --ef cx 0.5 --ef cy 0.5 --ef factor 2 --ei duration 300
 * # 双指按住不动 450 毫秒再抬起（在「适应屏幕」和「放大」之间切换）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd hold2 --ef cx 0.5 --ef cy 0.5
 * # scroll / pinch 加 --ez stay true 时手指挪完不抬起，之后用 lift 抬起（用来在手指还按着时读画面的位置）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd scroll --ef dy 600 --ez stay true
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd lift
 * # 把缩放和平移的状态写进日志（tag 为 P2PScreen-Debug）：倍数、偏移、画面矩形、看得见的部分的屏幕坐标
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd viewport
 * # 统计接下来 duration 毫秒里主线程每一帧的间隔、收到的视频帧数，以及画了的帧各阶段的耗时，写进日志（量捏合、拖动时的帧节奏）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd frames --ei duration 3000
 * # 回到适应屏幕（和顶部倍数提示上的「回到适应屏幕」按钮一样）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd fit
 * # 忘掉上一次放大到的倍数（双指按住切换回「第一次用 2 倍」）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd forget-zoom
 * # 模拟输入法上屏、组合、退格
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd ime --es action commit --es text 你好
 * # 打开 / 关掉输入法调用的诊断日志（只有类型、位置、长度，没有文字内容）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd ime --es action trace --ez on true
 * # 把界面上的输入框清空（0.2.3 起输入法的文字先进输入框，见 android/docs/compose-box.md；不给电脑发任何东西）。
 * # 0.2.2 及以前是把输入法接入点记着的编辑框清成刚连接时的样子；那时给电脑发的就是接入点里的文字，reset 也就清掉了它。
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd ime --es action reset
 * # 把界面上各个浮层此刻的状态写进日志（0.2.4：入口、控制面板、输入框、提示条的位置和开关；输入框里的文字只写长度）。
 * # 脚本靠它核对：入口不挡着要点的位置、输入框紧贴键盘上沿、面板和键盘不同时开。
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd ui
 * # 把入口（小把手）挪到窗口里的比例位置 (x, y)（0..1），和用户拖着挪走一样记进设置
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd handle --ef x 0 --ef y 0.5
 * # 在窗口的 (x, y)（像素，按 cmd ui 给的矩形）点一下：从根视图走真正的窗口派发，面板上的按钮、输入框、入口都点得到
 * # （tap 是直接交给触摸层，点不到按钮）。adb 的 input tap 做的也是这件事，但模拟器上按过返回键之后它注入的点按偶尔不进
 * # 系统派发，这是第二条路。--ei count 2 连点两下；加 --ef x2 --ef y2（拖多久 --ei duration）变成从 (x, y) 拖到 (x2, y2)
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd uitap --ef x 1000 --ef y 300
 * # 把一个按键事件送到按键派发的第一步（pre-IME）：输入框有焦点时物理键盘的键在这里就发给电脑（adb 的 input 注入的按键不带设备号，
 * # 模拟不出物理键盘）。device 是设备号（-1 虚拟键盘；别的，比如 5，算物理键盘），code 是键码，action 0 按下、1 松开
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd preime --ei code 29 --ei action 0 --ei device 5
 * # 写入 / 读出手机剪贴板（adb 没有访问剪贴板的命令，读剪贴板又要求应用在前台），用来验证剪贴板同步
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd clipboard --es text 你好
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd clipboard-read
 * # 让之后建立的连接收不到、也发不出 ICE 候选，模拟打洞永远不成功的网络（真实宿主会在 15 秒后发 bye ice-failed）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd ice --ez blackhole true
 * # 打开 WebRTC 原生库的日志（level：verbose / info / warning / off），排查建连问题时看候选和连通性检查；候选的收发另见 P2PScreen-Debug 的 trace
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd rtclog --es level info
 * # 模拟宿主崩溃 / 暂停远程控制 / 恢复 / 宿主离开房间 10 秒（不需要控制界面在前台）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action drop
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action pause
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action resume
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action leave --el away 10000
 * # 让回环宿主在配对时出问题，验证手机会拒绝一台不可信的「电脑」并发 bye auth-failed（之后连一次，fault 会一直生效到改回 none）。
 * # mode：impostor（冒充者，不知道配对码却硬凑一个证明）、bad-b、wrong-method、no-m2、silent、
 * #       rotated-token（宿主像重启过一样换了令牌，手机手里的旧令牌失效 → bad-token）、none（恢复正常）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action fault --es mode impostor
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action fault --es mode none
 * # 让回环宿主像真宿主一样报告电脑上的键盘焦点（PROTOCOL.md 8.7）：state 是 text / text-secure / other / unknown，
 * # 用来验证「点了输入框就弹输入法、离开输入框收起」。输入法是谁弹的、为什么弹 / 为什么收，看 logcat 里 P2PScreen-Debug 的 auto ime 日志
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action focus --es mode text
 * # 让回环宿主像真宿主一样报告自动画质的档位（PROTOCOL.md 8.3 的 video）：mode 是「宽x高x帧率」，
 * # 用来验证「更多」菜单的画质标题和状态条上的换档提示（见 VideoLevelUi）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action video --es mode 1280x720x15
 * # 量「电脑画出这一帧 → 手机上显示出来」的延迟（秒数，要不要读屏幕上的内容）；结果在 files/latency.json，见 LatencyProbe
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd latency --ei seconds 10 --ez display true
 * # 让全宿主的配对码失败计数先记上 19 次：再输错一次配对码，宿主就暂停接受配对码（bye pair-locked）
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd host --es action warmup-lock --ei count 19
 * ```
 */
private const val TAG = "P2PScreen-Debug"

object DebugHooks {
    @Volatile
    internal var remote: WeakReference<RemoteActivity>? = null

    /**
     * true：之后建立的连接丢弃两个方向的 ICE 候选，模拟「打洞永远不成功」的网络——和真实宿主联调时
     * 建连不会成功，宿主在 15 秒后发 bye（ice-failed）。两个方向都丢：只丢宿主发来的候选时，本机的候选
     * 仍会发出去，对方有可能主动连上来。对「本地回环测试」无效：两端在同一个进程里，应答里的默认地址
     * 就够连上。
     */
    @Volatile
    var blackholeIce = false

    fun attached(activity: RemoteActivity) {
        remote = WeakReference(activity)
    }

    /** 延迟探针（LatencyProbe）读接收统计用：记着最近建好的一条 PeerConnection（WebRtcPeer 建好后调用）。 */
    @Volatile
    internal var peer: WeakReference<PeerConnection>? = null

    fun watch(pc: PeerConnection) {
        peer = WeakReference(pc)
    }

    fun detached(activity: RemoteActivity) {
        if (remote?.get() === activity) remote = null
    }

    /** 把输入事件的处理过程写进日志（tag 为 P2PScreen-Debug），用来在模拟器上核对按键去了哪里。 */
    fun trace(message: () -> String) {
        Log.d(TAG, message())
    }

    /**
     * 默认关闭的诊断开关：打开时把输入法对输入连接的每一次调用写进日志（tag 为 P2PScreen-Debug）——
     * 只有类型、位置和长度，不写文字内容。正式包里没有这个开关。
     */
    @Volatile
    var imeTrace: Boolean = false

    /** 输入法调用的诊断日志（见 [imeTrace]）。调用方保证 [message] 里没有文字内容。 */
    fun imeTrace(message: () -> String) {
        if (imeTrace) Log.d(TAG, message())
    }
}

/** 两根调试用的手指还按着时（`stay`）各自的位置和按下的时刻。都只在主线程上读写。 */
private var heldA: PointF? = null
private var heldB: PointF? = null
private var heldDownTime = 0L

/** 接收 adb 发来的测试命令（只在 debug 构建的清单里注册）。 */
class DebugTouchReceiver : BroadcastReceiver() {
    private val fingers = arrayOf(
        MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        },
        MotionEvent.PointerProperties().apply {
            id = 1
            toolType = MotionEvent.TOOL_TYPE_FINGER
        },
    )

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")
        // 这两条命令针对的是连接和回环宿主本身，不需要控制界面在前台（在连接页上也能发）。
        if (cmd == "ice") {
            DebugHooks.blackholeIce = intent.getBooleanExtra("blackhole", true)
            Log.i(TAG, "blackhole ICE: ${DebugHooks.blackholeIce}")
            return
        }
        // 打开 WebRTC 原生库的日志（tag 为 org.webrtc.Logging），用来看候选的收集、解析和连通性检查。
        // 原生日志里有本机地址和连接凭据，只在模拟器上排查建连问题时打开，查完关掉（level off）。
        if (cmd == "rtclog") {
            val severity = when (intent.getStringExtra("level") ?: "info") {
                "verbose" -> Logging.Severity.LS_VERBOSE
                "info" -> Logging.Severity.LS_INFO
                "warning" -> Logging.Severity.LS_WARNING
                else -> Logging.Severity.LS_NONE
            }
            // 原生库要到第一次建连接时才加载；在连接之前打开日志，得先让它加载好。
            WebRtcEngine.factory(context.applicationContext)
            Logging.enableLogToDebugOutput(severity)
            Log.i(TAG, "native WebRTC log level: $severity")
            return
        }
        if (cmd == "host") {
            val action = intent.getStringExtra("action") ?: "leave"
            val ok = LoopbackHost.simulate(
                context,
                action,
                intent.getLongExtra("away", 0),
                intent.getStringExtra("mode"),
                intent.getIntExtra("count", 0),
            )
            Log.i(TAG, "host simulation '$action': ${if (ok) "ok" else "not done (unknown action, or no loopback session)"}")
            return
        }
        // 量延迟（见 LatencyProbe）：连接着的会话上挂一个探针，不需要控制界面在前台（读屏幕上的内容时才需要）。
        if (cmd == "latency") {
            LatencyProbe.command(context, intent.getStringExtra("action") ?: "start", intent.getIntExtra("seconds", 10), intent.getBooleanExtra("display", true))
            return
        }
        val activity = DebugHooks.remote?.get()
        if (activity == null) {
            Log.w(TAG, "no remote screen open")
            return
        }
        Log.i(TAG, "debug command: $cmd")
        activity.runOnUiThread {
            try {
                when (cmd) {
                    "tap" -> tap(activity, intent)
                    "drag" -> drag(activity, intent)
                    "scroll" -> scroll(activity, intent)
                    "pinch" -> pinch(activity, intent)
                    "hold2" -> hold2(activity, intent)
                    "lift" -> liftHeld(activity)
                    "viewport" -> Log.i(TAG, activity.debugViewport())
                    "ui" -> Log.i(TAG, activity.debugUi())
                    "handle" -> activity.debugHandle(intent.getFloatExtra("x", 1f), intent.getFloatExtra("y", 0.3f))
                    "uitap" -> uiTap(activity, intent)
                    "frames" -> frames(activity, intent)
                    "fit" -> activity.debugFit()
                    "forget-zoom" -> activity.debugForgetZoom()
                    "ime" -> ime(activity, intent)
                    "preime" -> preime(activity, intent)
                    "clipboard", "clipboard-read" -> clipboard(activity, if (cmd == "clipboard") intent.getStringExtra("text") else null)
                    else -> Log.w(TAG, "unknown command: $cmd")
                }
            } catch (e: Exception) {
                Log.w(TAG, "debug command failed", e)
            }
        }
    }

    /**
     * 单指点按：按住 [duration] 毫秒后抬起（短的 = 左键单击，长的 = 长按）。
     * `count` 大于 1 时在同一个位置连着点这么多次，两次之间隔 [gap] 毫秒（默认 120，用来验证双击）。
     */
    private fun tap(activity: RemoteActivity, intent: Intent) {
        val x = intent.getFloatExtra("x", 0.5f)
        val y = intent.getFloatExtra("y", 0.5f)
        val p = (if (intent.getBooleanExtra("screen", false)) activity.debugVisiblePoint(x, y) else activity.debugVideoPoint(x, y))
            ?: throw IllegalStateException("no video yet")
        val duration = intent.getIntExtra("duration", 80).toLong()
        val gap = intent.getIntExtra("gap", 120).toLong()
        val count = intent.getIntExtra("count", 1).coerceIn(1, 3)
        val downTime = SystemClock.uptimeMillis()
        val handler = Handler(Looper.getMainLooper())
        for (i in 0 until count) {
            val at = i * (duration + gap)
            handler.postDelayed({ activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, p.x to p.y)) }, at)
            handler.postDelayed({ activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, p.x to p.y)) }, at + duration)
        }
    }

    /**
     * 在窗口的 (x, y)（像素）点一下：从控制界面的根视图走真正的窗口派发（面板上的按钮、输入框、入口都点得到）。
     * [tap] 是直接交给触摸层的，点不到按钮；`adb shell input tap` 注入的点按偶尔不进系统派发（模拟器上按过返回键之后），
     * 这里是第二条路。按住 [duration] 毫秒（默认 40）再抬起；`count` 大于 1 时连着点这么多次，两次之间隔 `gap` 毫秒（默认 140）。
     * 给了 x2、y2 就是拖动：用 `duration` 毫秒（默认 600）匀速挪过去再抬起。
     */
    private fun uiTap(activity: RemoteActivity, intent: Intent) {
        val from = intent.getFloatExtra("x", 0f) to intent.getFloatExtra("y", 0f)
        val to = if (intent.hasExtra("x2") || intent.hasExtra("y2")) intent.getFloatExtra("x2", 0f) to intent.getFloatExtra("y2", 0f) else null
        val duration = intent.getIntExtra("duration", if (to == null) 40 else 600).toLong()
        val gap = intent.getIntExtra("gap", 140).toLong()
        val count = intent.getIntExtra("count", 1).coerceIn(1, 3)
        val handler = Handler(Looper.getMainLooper())
        fun post(delay: Long, emit: () -> Unit) = handler.postDelayed(emit, delay)
        for (i in 0 until count) {
            val at = i * (duration + gap)
            val downTime = SystemClock.uptimeMillis() + at
            post(at) { activity.debugUiTouch(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, from)) }
            if (to == null) {
                post(at + duration) { activity.debugUiTouch(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, from)) }
            } else {
                val steps = 10
                for (step in 1 until steps) {
                    val f = step.toFloat() / steps
                    val point = (from.first + (to.first - from.first) * f) to (from.second + (to.second - from.second) * f)
                    post(at + duration * step / steps) { activity.debugUiTouch(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, point)) }
                }
                post(at + duration) { activity.debugUiTouch(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, to)) }
            }
        }
    }

    /**
     * 单指拖动：在看得见的画面的 (x1, y1)（比例）按下，用 duration 毫秒匀速挪到 (x2, y2)，最后一笔正好在终点，然后抬起。
     * `adb shell input swipe` 在慢的模拟器上步子很大，最后一笔移动常常不在终点，所以量落点用这个。
     */
    private fun drag(activity: RemoteActivity, intent: Intent) {
        val from = activity.debugVisiblePoint(intent.getFloatExtra("x1", 0.3f), intent.getFloatExtra("y1", 0.5f))
            ?: throw IllegalStateException("no video yet")
        val to = activity.debugVisiblePoint(intent.getFloatExtra("x2", 0.7f), intent.getFloatExtra("y2", 0.5f))
            ?: throw IllegalStateException("no video yet")
        val duration = intent.getIntExtra("duration", 400).toLong()
        val downTime = SystemClock.uptimeMillis()
        val handler = Handler(Looper.getMainLooper())
        activity.debugTouchEvent(event(downTime, downTime, MotionEvent.ACTION_DOWN, from.x to from.y))
        val steps = maxOf(2, (duration / 16).toInt())
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            handler.postDelayed(
                {
                    activity.debugTouchEvent(
                        event(
                            downTime,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE,
                            (from.x + (to.x - from.x) * f) to (from.y + (to.y - from.y) * f),
                        ),
                    )
                },
                duration * i / steps,
            )
        }
        handler.postDelayed({ activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, to.x to to.y)) }, duration + 24)
    }

    /**
     * 双指滑动：两指同时按下，一起移动 (dx, dy) 像素，然后抬起。
     * `lift=apart` 时两指先后相隔 400 ms 抬起（不应触发惯性），否则几乎同时抬起（应触发惯性）。
     * 两指从屏幕上看得见的画面的正中开始（没放大时就是画面的正中）。`stay=true` 时挪完不抬起，
     * 之后用 `lift` 命令抬起。
     */
    private fun scroll(activity: RemoteActivity, intent: Intent) {
        val dx = intent.getFloatExtra("dx", 0f)
        val dy = intent.getFloatExtra("dy", -300f)
        val duration = intent.getIntExtra("duration", 300).toLong()
        val apart = intent.getStringExtra("lift") == "apart"
        val origin = activity.debugVisiblePoint(0.5f, 0.5f) ?: throw IllegalStateException("no video yet")
        val ax = origin.x - 60f
        val ay = origin.y
        val bx = origin.x + 60f
        val by = origin.y
        val downTime = SystemClock.uptimeMillis()
        heldA = PointF(ax, ay)
        heldB = PointF(bx, by)
        heldDownTime = downTime
        val handler = Handler(Looper.getMainLooper())
        fun post(delay: Long, emit: () -> Unit) = handler.postDelayed(emit, delay)
        post(0) { activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, ax to ay)) }
        post(16) {
            activity.debugTouchEvent(
                event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), ax to ay, bx to by),
            )
        }
        val steps = maxOf(2, (duration / 16).toInt())
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            post(32 + duration * i / steps) {
                activity.debugTouchEvent(
                    event(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_MOVE,
                        (ax + dx * f) to (ay + dy * f),
                        (bx + dx * f) to (by + dy * f),
                    ),
                )
            }
        }
        val end = 32 + duration
        val x1 = ax + dx
        val y1 = ay + dy
        val x2 = bx + dx
        val y2 = by + dy
        heldA = PointF(x1, y1)
        heldB = PointF(x2, y2)
        if (intent.getBooleanExtra("stay", false)) return
        post(end + 8) {
            activity.debugTouchEvent(
                event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x1 to y1, x2 to y2),
            )
        }
        post(end + if (apart) 408 else 24) {
            heldA = null
            heldB = null
            activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1 to y1))
        }
    }

    /**
     * 双指捏合 / 张开：两指按在屏幕上看得见的画面的 (cx, cy)（比例，默认正中），左右各离中点 spread 像素，
     * 在 duration 毫秒里匀速把间距变成 factor 倍，中点不动，然后同时抬起。`stay=true` 时挪完不抬起。
     */
    private fun pinch(activity: RemoteActivity, intent: Intent) {
        val centre = activity.debugVisiblePoint(intent.getFloatExtra("cx", 0.5f), intent.getFloatExtra("cy", 0.5f))
            ?: throw IllegalStateException("no video yet")
        val spread = intent.getFloatExtra("spread", 60f)
        val factor = intent.getFloatExtra("factor", 2f)
        val duration = intent.getIntExtra("duration", 300).toLong()
        val downTime = downPair(activity, PointF(centre.x - spread, centre.y), PointF(centre.x + spread, centre.y))
        movePair(
            activity,
            downTime,
            startDelay = 32,
            duration,
            toA = PointF(centre.x - spread * factor, centre.y),
            toB = PointF(centre.x + spread * factor, centre.y),
        )
        if (intent.getBooleanExtra("stay", false)) return
        liftPair(activity, downTime, 32 + duration + 8)
    }

    /** 双指按住：两指按下后不动，过了 hold 毫秒（默认 450）同时抬起。 */
    private fun hold2(activity: RemoteActivity, intent: Intent) {
        val centre = activity.debugVisiblePoint(intent.getFloatExtra("cx", 0.5f), intent.getFloatExtra("cy", 0.5f))
            ?: throw IllegalStateException("no video yet")
        val spread = intent.getFloatExtra("spread", 60f)
        val downTime = downPair(activity, PointF(centre.x - spread, centre.y), PointF(centre.x + spread, centre.y))
        liftPair(activity, downTime, intent.getIntExtra("hold", 450).toLong())
    }

    /** `stay` 留下的两根手指，几乎同时抬起。 */
    private fun liftHeld(activity: RemoteActivity) {
        val a = heldA ?: return
        val b = heldB ?: return
        liftPair(activity, heldDownTime, 0, a, b)
    }

    /** 两根手指按下（第一根立刻，第二根 16 ms 后），记下它们的位置供之后挪动和抬起。返回按下的时刻。 */
    private fun downPair(activity: RemoteActivity, a: PointF, b: PointF): Long {
        val downTime = SystemClock.uptimeMillis()
        heldA = PointF(a.x, a.y)
        heldB = PointF(b.x, b.y)
        heldDownTime = downTime
        val handler = Handler(Looper.getMainLooper())
        activity.debugTouchEvent(event(downTime, downTime, MotionEvent.ACTION_DOWN, a.x to a.y))
        handler.postDelayed(
            {
                activity.debugTouchEvent(
                    event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), a.x to a.y, b.x to b.y),
                )
            },
            16,
        )
        return downTime
    }

    /** 两根手指从现在的位置（[heldA]、[heldB]）在 startDelay 毫秒后开始，用 duration 毫秒匀速挪到 (toA, toB)。 */
    private fun movePair(activity: RemoteActivity, downTime: Long, startDelay: Long, duration: Long, toA: PointF, toB: PointF) {
        val fromA = heldA ?: return
        val fromB = heldB ?: return
        heldA = PointF(toA.x, toA.y)
        heldB = PointF(toB.x, toB.y)
        val handler = Handler(Looper.getMainLooper())
        val steps = maxOf(2, (duration / 16).toInt())
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            handler.postDelayed(
                {
                    activity.debugTouchEvent(
                        event(
                            downTime,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE,
                            (fromA.x + (toA.x - fromA.x) * f) to (fromA.y + (toA.y - fromA.y) * f),
                            (fromB.x + (toB.x - fromB.x) * f) to (fromB.y + (toB.y - fromB.y) * f),
                        ),
                    )
                },
                startDelay + duration * i / steps,
            )
        }
    }

    /** 两根手指抬起：delay 毫秒后抬第二根，再过 24 ms 抬第一根。没给位置时用 [heldA]、[heldB]。 */
    private fun liftPair(activity: RemoteActivity, downTime: Long, delay: Long, a: PointF? = heldA, b: PointF? = heldB) {
        val first = a ?: return
        val second = b ?: return
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed(
            {
                activity.debugTouchEvent(
                    event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first.x to first.y, second.x to second.y),
                )
            },
            delay,
        )
        handler.postDelayed(
            {
                heldA = null
                heldB = null
                activity.debugTouchEvent(event(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, first.x to first.y))
            },
            delay + 24,
        )
    }

    /**
     * 统计接下来 duration 毫秒里主线程的帧节奏，结束时写进日志（tag 为 P2PScreen-Debug）：帧数、平均和最长间隔、
     * 超过 20 / 33 / 50 毫秒的帧数、这段时间里收到的视频帧数；`all=true` 时把每个间隔都写出来。
     * 帧回调每一帧都会被调用（不管这一帧有没有重画），所以量的是界面线程跟不跟得上垂直同步。
     * 真正画了的帧另按阶段记耗时（等垂直同步、处理输入、回调和动画、布局、绘制、同步、提交命令、换缓冲），
     * 看出每一帧的时间花在哪一步。
     */
    private fun frames(activity: RemoteActivity, intent: Intent) {
        val duration = intent.getIntExtra("duration", 2000).toLong()
        val all = intent.getBooleanExtra("all", false)
        val end = SystemClock.uptimeMillis() + duration
        val videoStart = activity.debugVideoFrames
        val gaps = ArrayList<Long>()
        var last = -1L
        val phases = FramePhases()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ -> phases.add(metrics) }
        activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        val choreographer = Choreographer.getInstance()
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val now = frameTimeNanos / 1_000_000
                if (last >= 0) gaps += now - last
                last = now
                if (now < end) {
                    choreographer.postFrameCallback(this)
                    return
                }
                activity.window.removeOnFrameMetricsAvailableListener(listener)
                val over = { ms: Long -> gaps.count { it > ms } }
                val video = activity.debugVideoFrames - videoStart
                Log.i(
                    TAG,
                    "frames: ${gaps.size} 帧 / $duration ms，平均 ${"%.1f".format(gaps.average())} ms，最长 ${gaps.maxOrNull() ?: 0} ms，" +
                        ">17 ms ${over(17)} 帧，>20 ms ${over(20)} 帧，>33 ms ${over(33)} 帧，>50 ms ${over(50)} 帧；视频帧 $video" +
                        "；画了的帧 ${phases.summary()}" +
                        if (all) "；间隔 ${gaps.joinToString(",")}" else "",
                )
            }
        }
        choreographer.postFrameCallback(callback)
    }

    /** 真正画了的帧各阶段的耗时（毫秒），来自 [FrameMetrics]（minSdk 24 起才有）。 */
    private class FramePhases {
        private val names = listOf(
            "等垂直同步" to FrameMetrics.UNKNOWN_DELAY_DURATION,
            "处理输入" to FrameMetrics.INPUT_HANDLING_DURATION,
            "回调和动画" to FrameMetrics.ANIMATION_DURATION,
            "布局" to FrameMetrics.LAYOUT_MEASURE_DURATION,
            "绘制" to FrameMetrics.DRAW_DURATION,
            "同步" to FrameMetrics.SYNC_DURATION,
            "提交命令" to FrameMetrics.COMMAND_ISSUE_DURATION,
            "换缓冲" to FrameMetrics.SWAP_BUFFERS_DURATION,
            "整帧" to FrameMetrics.TOTAL_DURATION,
        )
        private val values = HashMap<Int, ArrayList<Float>>()

        fun add(metrics: FrameMetrics) {
            for ((_, key) in names) values.getOrPut(key) { ArrayList() }.add(metrics.getMetric(key) / 1_000_000f)
        }

        /** 帧数，以及每个阶段的中位数和最大值；一帧都没画时说清楚。 */
        fun summary(): String {
            val total = values[FrameMetrics.TOTAL_DURATION] ?: return "0 帧（这段时间里界面没有重画）"
            return "${total.size} 帧：" + names.joinToString("，") { (name, key) ->
                val v = values.getValue(key).sorted()
                "$name 中位 ${"%.1f".format(v[v.size / 2])} / 最大 ${"%.1f".format(v.last())}"
            }
        }
    }

    /** 模拟输入法对输入连接的调用：action 是 commit / compose / finish / backspace，trace（见 [DebugHooks.imeTrace]）或 reset（清空界面上的输入框）。 */
    private fun ime(activity: RemoteActivity, intent: Intent) {
        val action = intent.getStringExtra("action") ?: "commit"
        if (action == "trace") {
            DebugHooks.imeTrace = intent.getBooleanExtra("on", true)
            Log.i(TAG, "ime trace: ${DebugHooks.imeTrace}")
            return
        }
        if (action == "reset") {
            activity.debugComposeReset()
            Log.i(TAG, "ime reset")
            return
        }
        val text = intent.getStringExtra("text") ?: ""
        if (!activity.debugIme(action, text)) Log.w(TAG, "no input connection (输入框没开着)")
    }

    /**
     * 把一个按键事件送到按键派发的第一步（pre-IME），和系统派发物理键盘的键时一样：窗口的根视图交给焦点所在的视图，
     * 输入框有焦点时就是输入框的 `onKeyPreIme`——物理键盘的键在这里就发给电脑。
     *
     * adb 的 `input` 注入的按键不带设备号，模拟不出外接物理键盘的键，这里可以指定：`device` 是 -1（虚拟键盘，adb 注入的那种，
     * 不在这一步接下）或者一个物理键盘的设备号（比如 5，在这一步就发走）。`code` 是 KeyEvent 的键码，`action` 0 按下、1 松开，
     * `meta` 是修饰键的状态。
     */
    private fun preime(activity: RemoteActivity, intent: Intent) {
        val code = intent.getIntExtra("code", KeyEvent.KEYCODE_A)
        val action = intent.getIntExtra("action", KeyEvent.ACTION_DOWN)
        val device = intent.getIntExtra("device", 5)
        val meta = intent.getIntExtra("meta", 0)
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(now, now, action, code, 0, meta, device, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val handled = activity.debugPreIme(event)
        Log.i(TAG, "preime code=$code action=$action device=$device meta=$meta handled=$handled")
    }

    /** [text] 不为 null 时写入手机剪贴板，否则把剪贴板里的文字写进日志（tag 为 P2PScreen-Debug）。 */
    private fun clipboard(activity: RemoteActivity, text: String?) {
        val manager = activity.getSystemService(ClipboardManager::class.java)
        if (text != null) {
            manager.setPrimaryClip(ClipData.newPlainText("debug", text))
            Log.i(TAG, "clipboard set (${text.length} chars)")
            return
        }
        val clip = manager.primaryClip
        val current = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
        Log.i(TAG, "clipboard read: ${current?.replace("\n", "\\n")}")
    }

    private fun event(downTime: Long, eventTime: Long, action: Int, vararg points: Pair<Float, Float>): MotionEvent {
        val coords = points.map { (x, y) -> MotionEvent.PointerCoords().apply { this.x = x; this.y = y } }.toTypedArray()
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            points.size,
            fingers,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    }
}
