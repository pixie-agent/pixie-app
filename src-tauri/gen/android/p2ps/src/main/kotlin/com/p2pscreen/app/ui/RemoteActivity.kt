package com.p2pscreen.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Choreographer
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.p2pscreen.app.App
import com.p2pscreen.app.BuildConfig
import com.p2pscreen.app.R
import com.p2pscreen.app.databinding.P2psActivityRemoteBinding
import com.p2pscreen.app.debug.DebugHooks
import com.p2pscreen.app.session.SessionController
import com.p2pscreen.app.session.SessionManager
import com.p2pscreen.app.session.WebRtcEngine
import com.p2pscreen.app.settings.AppSettings
import com.p2pscreen.app.settings.OrientationMode
import com.p2pscreen.core.geometry.FitMode
import com.p2pscreen.core.geometry.PixelRect
import com.p2pscreen.core.geometry.VideoSize
import com.p2pscreen.core.gesture.TouchGestureProcessor
import com.p2pscreen.core.gesture.TouchMode
import com.p2pscreen.core.input.ComposeBox
import com.p2pscreen.core.input.BottomBars
import com.p2pscreen.core.input.ComposeTextSync
import com.p2pscreen.core.input.Key
import com.p2pscreen.core.input.Modifier
import com.p2pscreen.core.input.ModifierMode
import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.PairingCode
import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.ui.BackOrder
import com.p2pscreen.core.ui.HandlePlacement
import com.p2pscreen.core.ui.PanelSheet
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/**
 * 控制界面：全屏显示电脑画面，把触摸、物理键盘和控制面板的输入发给电脑；输入法的文字先进界面上的输入框，
 * 点「发送」才发（见文件后半「输入框」那一段和 android/docs/compose-box.md）。
 * 画面上不常驻任何条：只有一个很小的入口，点开是控制面板（android/docs/phone-ux.md）。
 *
 * 会话不属于这个 Activity（见 [SessionManager]）：旋转、切后台导致界面重建时连接不断。
 * 这里只做三件事：
 * 1. 把视频轨接到渲染器，并把画面实际显示的矩形告诉坐标换算器。双指捏合、双指拖动只改渲染器自己的缩放和位移
 *    （见 [applyTransform]），画面怎么缩放、怎么挪在 core 模块的 [com.p2pscreen.core.geometry.Viewport] 里算；
 * 2. 把输入交给 [com.p2pscreen.core.input.InputPipeline]（是否发送由它的配对闸门决定）；
 * 3. 根据会话状态显示进度、配对码输入框和断开原因。
 */
class RemoteActivity : AppCompatActivity() {
    private lateinit var binding: P2psActivityRemoteBinding

    private val settings: AppSettings get() = App.settings
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private var controller: SessionController? = null
    private var observers: Job? = null

    /** 当前接在渲染器上的视频轨，以及它属于哪个会话。 */
    private var attachedTrack: VideoTrack? = null

    private var state: SessionState = SessionState()
    private var resumed = false
    private var panelOpen = false

    /** 面板翻在第几页：0「按键」，1「快捷键」。 */
    private var panelPage = 0
    private var imeVisible = false
    private var chipShownAt = -1L

    /** 「电脑上已暂停远程控制」的提示这一次是什么时候出现的（见 pausedText）；没在显示是 -1。 */
    private var pausedShownAt = -1L

    /** 弹 / 收输入法和让位（给会话的 autoIme 当界面，见 AutoImeUi）。 */
    private var autoImeUi: AutoImeUi? = null

    /**
     * 输入框的文字和草稿之间（core 的 [ComposeTextSync]）：用户（输入法）的改动记成草稿；代码改输入框（放进草稿、发送后清空、
     * 换输入类型）时框架触发的文字监听不记，不然两种输入框的草稿会串。接上会话时建。
     */
    private var composeSync: ComposeTextSync? = null

    /** 输入框此刻按哪一种输入框显示：true 密码框，false 普通文字框，null 还没设过。 */
    private var composePassword: Boolean? = null

    /** 输入框原来的字体（按密码框显示时系统会把它换成等宽的，换回来时用）。 */
    private var composeTypeface: Typeface? = null

    /** 输入框这一条在窗口里的位置参数：关掉输入框时这一条从窗口里拿下来（见 hideComposeBox），下次打开按它放回去。 */
    private var composeBarParams: FrameLayout.LayoutParams? = null

    /** 见过触摸层发出去的按下鼠标键的个数；和现在不一样就是刚在电脑画面上点了一下。 */
    private var seenPresses = -1L

    /** 自动画质换档时的提示（见 VideoLevelUi）。字符串和 binding 都在用到的时候才取。 */
    private val videoLevel = VideoLevelUi(
        down = { getString(R.string.video_level_down, it) },
        up = { getString(R.string.video_level_up, it) },
        now = SystemClock::uptimeMillis,
        refresh = { updateChip() },
        schedule = { delayMs, run -> binding.root.postDelayed(run, delayMs) },
        label = { SessionTexts.videoLevelLabel(this, it) },
    )

    private var frameScheduled = false

    /** 渲染器当前的缩放方式；与要设置的相同时不重复设置。 */
    private var appliedScaling: RendererCommon.ScalingType? = null

    /** 顶部正中的倍数提示（当前倍数 + 回到适应屏幕）现在是否显示着。 */
    private var zoomBarShown = false

    /**
     * 渲染器最近一次报告的画面尺寸。点「重新连接」会换一个会话对象，它带一个新的坐标换算器，但渲染器还是同一个：
     * 画面尺寸没变的话渲染器不会再报告一次，所以挂接新会话时要拿它初始化换算器。不然换算器一直不知道画面多大，
     * 画面铺满整个窗口，触摸也没法换算。
     */
    private var videoSize: VideoSize = VideoSize.UNKNOWN

    private var pairingDeclined = false
    private var pairingDialog: AlertDialog? = null
    private var pairingLayout: TextInputLayout? = null
    private var pairingInput: EditText? = null

    /** 组字观察者：记「组字还在吗、组字什么时候结束」，回车守卫用（故事 G，见 [ImeEnterGuard]）。 */
    private val composeImeTracker = ImeCompositionTracker()
    private var pairingBusy = false
    private var endDialog: AlertDialog? = null

    /** 结束对话框上的冷却倒计时，见 [startCooldownCountdown]。 */
    private var cooldownTicker: Runnable? = null
    private var lastBackPressAt = -1L
    private var lastReceivedClipboard: String? = null
    private var leavingForSettings = false

    private val modifierButtons = LinkedHashMap<Modifier, KeyButton>()
    private lateinit var lockLeftButton: KeyButton
    private lateinit var keyboardButton: KeyButton

    /** 面板里所有给电脑发输入的按键：不能发的时候（还没配对、电脑暂停了控制、连接断了）一起变灰。 */
    private val panelKeys = ArrayList<KeyButton>()

    /**
     * 两页按键的逻辑行（按键怎么分组是固定的：修饰键一行这种）。真的摆进面板是 [layoutPanelKeys] 的事：
     * 面板那条窄（竖屏）一行最多摆两个，宽（横屏）照 0.2.4 那样一行最多六个，转屏了重新摆。
     */
    private val panelRowsKeys = ArrayList<List<KeyButton>>()
    private val panelRowsShortcuts = ArrayList<List<KeyButton>>()

    /** 两页按键现在按几列一行摆的：列数没变就不重摆。 */
    private var appliedColumns = 0

    /** 入口（把手）第一次按位置摆好之前是藏着的。 */
    private var handlePlaced = false

    /** 状态栏、刘海在窗口的顶部和左右占的地方（像素）。导航栏和输入法的高度由 AutoImeUi 记着。 */
    private var topInset = 0
    private var cutoutLeft = 0
    private var cutoutRight = 0

    /** 面板里的按键此刻的最小高度（像素），-1 表示还没设过。 */
    private var appliedKeyHeight = -1

    /** 调试钩子用：送到渲染器的视频帧数（在渲染线程上累加），用来量帧节奏。 */
    @Volatile
    internal var debugVideoFrames = 0

    private val frameSink = VideoSink { frame ->
        debugVideoFrames++
        binding.renderer.onFrame(frame)
    }

    private val rendererEvents = object : RendererCommon.RendererEvents {
        override fun onFirstFrameRendered() = Unit

        override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
            // 回调在渲染线程上；坐标换算器只在主线程读写。宽高已经是旋转之后的。
            DebugHooks.trace { "video resolution ${videoWidth}x${videoHeight} rotation=$rotation" }
            runOnUiThread {
                videoSize = VideoSize(videoWidth, videoHeight, rotation)
                if (controller != null) {
                    controller?.mapper?.video = videoSize
                    applyFrame()
                }
            }
        }
    }

    private val uiHooks = object : TouchGestureProcessor.Hooks {
        override fun onLongPress() {
            if (settings.haptics) binding.touchLayer.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }

        override fun onTwoFingerHold() {
            // 双指按住切换了「适应屏幕 / 放大」：轻震一下，和长按（右键）的那种震动区分开。
            if (settings.haptics) binding.touchLayer.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        }

        override fun onCursorMoved(x: Float, y: Float) = placeCursor()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            val c = controller ?: return
            // 长按超时、单击等待双击、惯性滚动、回弹和切换倍数的动画都在这里推进；攒下的移动和滚动一并发出。
            val more = c.pipeline.tick(SystemClock.uptimeMillis())
            applyTransform()
            updateZoomBar()
            if (more) scheduleFrame()
        }
    }

    // ================================================================== 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 自己处理系统栏和输入法的边衬，画面铺到屏幕边缘。
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        binding = P2psActivityRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (BuildConfig.ALLOW_SCREENSHOTS) {
            // 只有带着测试开关的调试包（./gradlew -PallowScreenshots=true）走到这里：不设 FLAG_SECURE，联调时才能截屏核对。
            // 这种包界面上一直有「测试包」标记，发布脚本也不收（scripts/publish-apk.js）。别的包都走下面那一条。
            binding.testBadge.visibility = View.VISIBLE
            // 左上角，让开状态栏和刘海：贴着它们。
            ViewCompat.setOnApplyWindowInsetsListener(binding.testBadge) { _, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
                binding.testBadge.updateLayoutParams<FrameLayout.LayoutParams> {
                    topMargin = dpInt(8f) + safe.top
                    marginStart = dpInt(8f) + safe.left
                }
                insets
            }
        } else {
            // 远程画面上是电脑屏幕的内容：不让最近任务的缩略图、系统截屏和录屏留下副本。
            // 代价是用户自己也截不了、录不了这一屏（android/README.md「已知限制」）。
            // release 和不带开关的调试包都在这里。
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        DebugHooks.attached(this)

        binding.statusChip.roundedBackground(0xB3202020.toInt())
        binding.renderer.init(WebRtcEngine.eglBase.eglBaseContext, rendererEvents)
        binding.renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        buildPanel()
        autoImeUi = AutoImeUi(this, binding)
        setupComposeBox()
        binding.touchLayer.onInput = { afterInput() }
        binding.touchLayer.onPointerDown = { x, y -> onFingerDown(x, y) }
        binding.zoomLabel.roundedBackground(0xCC202020.toInt())
        // 捏合的时候倍数几十毫秒就变一次。宽度按最宽的内容（两位数）一次定好，改文字不再触发整个界面的重新排版。
        binding.zoomLabel.fixWidthToText("88.8×")
        binding.zoomFitButton.setOnClickListener { fitToScreen() }
        // 倍数提示让开状态栏和刘海（在提示条下面一行）。它自己听边衬，不经过根视图上的那段处理。
        ViewCompat.setOnApplyWindowInsetsListener(binding.zoomBar) { _, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()).top
            binding.zoomBar.updateLayoutParams<FrameLayout.LayoutParams> { topMargin = dpInt(ZOOM_BAR_TOP_DP) + top }
            insets
        }
        // 入口（把手）：点一下打开控制面板；拖着换位置（记进设置，见 saveHandlePosition）。
        binding.panelHandle.onTap = { setPanel(true) }
        binding.panelHandle.onMoved = { cx, cy -> saveHandlePosition(cx, cy) }
        // 入口换位置时先补一段位移，下一次排版之后把它清掉（见 placeHandle）。正在拖的时候不动位移：拖动挪的就是它。
        binding.panelHandle.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            if (!(view as PanelHandle).isDragging) {
                view.translationX = 0f
                view.translationY = 0f
            }
        }
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // 窗口大小、方向、边衬变了：入口和控制面板按新的窗口再摆一次（位置没变就什么都不做）。
            placeHandle()
            layoutPanel()
        }
        binding.statusChip.setOnClickListener { onChipClicked() }
        binding.videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFrame() }
        onBackPressedDispatcher.addCallback(this) { handleBack() }
        setupInsets()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionManager.current.collect { c -> if (c !== controller) attach(c) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        leavingForSettings = false
        applyImmersive()
        applyOrientation()
        // 用户可能在设置页里改过触控、画质、画面比例等选项。
        controller?.applySettings()
        controller?.mapper?.let {
            it.fitMode = settings.fitMode
            applyFrame()
        }
        render(state)
        scheduleFrame()
    }

    override fun onPause() {
        resumed = false
        cancelFrame()
        // 键盘和输入框关掉（先把手头组字里的文字定稿，它才算在草稿里）：回到界面时两样都是关着的，
        // 要用再点电脑画面上的输入框或者面板上的「键盘」。没发的字留在草稿里，再打开键盘时填回去。
        controller?.autoIme?.closeBox()
        // 协议 7.10：离开界面之前松开这台手机按住的一切，防止电脑卡键。输入框里没发的文字不走这里：留在草稿里，
        // 只有电脑关上配对闸门的时候才交还（提示并复制到剪贴板，见 ComposeBox.handoff）。
        controller?.pipeline?.releaseAll()
        // 面板收起：回到界面时是整块画面的触摸区。
        setPanel(false)
        // 上一次放大到的倍数留给下次的「双指按住」用；屏幕上看不见的触摸反馈点不必再淡出。
        saveLastZoom()
        binding.touchDots.clear()
        dismissPairingDialog()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (leavingForSettings) {
            leavingForSettings = false
            return
        }
        val c = controller
        if (!settings.keepInBackground && !isFinishing && c != null && c.state.value.phase != SessionPhase.ENDED) {
            // 设置为「离开界面就断开」：直接回到连接页，不留一个已结束的会话在这里。
            SessionManager.disconnect()
            finish()
        }
    }

    override fun onDestroy() {
        DebugHooks.detached(this)
        detach()
        binding.renderer.release()
        val c = controller
        if (c != null && c.state.value.phase == SessionPhase.ENDED) SessionManager.clearFinished()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 输入法关闭、对话框关闭之后系统栏可能又出现，重新隐藏。
        if (hasFocus && resumed) applyImmersive()
        // 没有焦点时输入法被收起不算用户收的（通知栏拉下来、别的窗口挡在前面）。
        controller?.autoIme?.windowFocused = hasFocus
    }

    // ------------------------------------------------------------------ 会话的挂接

    private fun attach(c: SessionController?) {
        if (c == null) {
            // 进程被系统回收后界面被恢复，但会话已经没有了。
            if (!isFinishing) finish()
            return
        }
        detach()
        controller = c
        composeSync = ComposeTextSync(c.pipeline.compose)
        state = c.state.value
        chipShownAt = -1L
        pairingDeclined = false
        dismissEndDialog()

        c.mapper.fitMode = settings.fitMode
        c.mapper.video = videoSize
        c.flushListener = { scheduleFrame() }
        c.uiHooks = uiHooks
        binding.touchLayer.gestures = c.pipeline.gestures
        // 上次用过的倍数（双指按住切换到「放大」时用）跟着会话走；旋转屏幕重建界面时先存后取，不会丢。
        c.pipeline.gestures.lastZoom = settings.lastZoom
        seenPresses = c.pipeline.gesturePresses
        // 没发的文字交还给用户时要做的是界面上的事（提示、写剪贴板、改输入框），可能从会话线程上过来。
        c.pipeline.compose.onUnsent = { unsent -> runOnUiThread { composeUnsent(unsent) } }
        c.autoIme.bind(checkNotNull(autoImeUi), c.state.value)

        applyHostDisplay(c.hostDisplay.value)
        onTrack(c.videoTrack.value)
        applyFrame()

        observers = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { c.state.collect { render(it) } }
                launch { c.videoTrack.collect { onTrack(it) } }
                launch { c.hostDisplay.collect { applyHostDisplay(it) } }
                launch { c.pairError.collect { error -> if (error == null) pairingLayout?.error = null } }
                launch { c.hostNotices.collect { updateChip() } }
                launch { c.notices.collect { toast(it.text) } }
                launch { c.clipboardFromHost.collect { onClipboardFromHost(it) } }
            }
        }
        render(c.state.value)
    }

    private fun detach() {
        observers?.cancel()
        observers = null
        val c = controller
        if (c != null) {
            c.flushListener = null
            c.uiHooks = TouchGestureProcessor.Hooks.NONE
            saveLastZoom()
            c.autoIme.unbind()
            c.pipeline.compose.onUnsent = ::unsentWithoutScreen
            attachedTrack?.let { c.removeVideoSink(it, frameSink) }
        }
        attachedTrack = null
        controller = null
        composeSync = null
        binding.touchLayer.gestures = null
    }

    private fun onTrack(track: VideoTrack?) {
        val c = controller ?: return
        if (attachedTrack === track) return
        attachedTrack?.let { c.removeVideoSink(it, frameSink) }
        attachedTrack = track
        if (track != null) c.addVideoSink(track, frameSink)
    }

    private fun applyHostDisplay(display: com.p2pscreen.core.protocol.DisplayInfo?) {
        val c = controller ?: return
        // 宿主显示器的点数：触控板模式和滚动要把手机像素换算成电脑上的点。
        c.mapper.setHostDisplay(display?.width ?: 0, display?.height ?: 0)
    }

    // ------------------------------------------------------------------ 画面布局

    /**
     * 把渲染器摆好，并让手势处理器知道坐标换算变了。容器尺寸、视频尺寸、适配方式变化时调用。
     *
     * 渲染器摆在 [CoordinateMapper.layoutFrame] 上：保持比例铺满，比「适应屏幕」的那块画面大（放大之后用得上
     * 这些分辨率，见 [CoordinateMapper.layoutScale]）。留黑边、裁剪、拉伸、缩放和平移都由控件自己的缩放和位移完成
     * （[applyTransform]），所以这里只在真正的布局变化时才重新摆放控件，捏合和拖动不会走到重新布局这一步。
     */
    private fun applyFrame() {
        val c = controller ?: return
        val mapper = c.mapper
        val container = binding.videoContainer
        if (container.width == 0 || container.height == 0) return
        mapper.setContainerSize(container.width, container.height)
        val layout = mapper.layoutFrame
        val lp = binding.renderer.layoutParams as FrameLayout.LayoutParams
        val oldLeft = lp.leftMargin
        val oldTop = lp.topMargin
        val oldWidth = lp.width
        val oldHeight = lp.height
        if (layout.isEmpty) {
            // 还没有画面：控件先铺满，等第一帧报告了视频尺寸再摆。
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.setMargins(0, 0, 0, 0)
        } else {
            setRect(lp, layout)
        }
        // 只在位置或大小真的变了时才重新布局：这里也是布局变化的回调，每次都赋值会让界面一帧一帧地不停重排。
        if (oldLeft != lp.leftMargin || oldTop != lp.topMargin || oldWidth != lp.width || oldHeight != lp.height) {
            binding.renderer.layoutParams = lp
        }
        // 视频在控件里始终保持比例、完整显示；控件摆在哪儿、拉多大是 applyTransform 的事。
        if (appliedScaling != RendererCommon.ScalingType.SCALE_ASPECT_FIT) {
            appliedScaling = RendererCommon.ScalingType.SCALE_ASPECT_FIT
            binding.renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        }
        applyTransform()
        c.pipeline.gestures.onSpaceChanged()
        placeCursor()
    }

    /** 把渲染器的位置和大小设成 [rect]（容器坐标；可以比容器大，坐标可以是负的）。 */
    private fun setRect(lp: FrameLayout.LayoutParams, rect: com.p2pscreen.core.geometry.PixelRect) {
        lp.width = (rect.right - rect.left).toInt()
        lp.height = (rect.bottom - rect.top).toInt()
        lp.setMargins(rect.left.toInt(), rect.top.toInt(), 0, 0)
    }

    /**
     * 按画面的缩放和平移状态摆放渲染器：把铺在 [CoordinateMapper.layoutFrame] 上的控件放大、挪到
     * [CoordinateMapper.frame] 的位置（以控件中心为基准缩放，所以只是缩放加位移）。
     *
     * 捏合和双指拖动的每个触摸事件之后、回弹动画的每一帧都会调用：只写控件的四个变换属性，不触发布局，
     * 不改控件（视频缓冲）的大小，也就不会重新配解码器或重新协商。
     */
    private fun applyTransform() {
        val mapper = controller?.mapper ?: return
        val layout = mapper.layoutFrame
        val frame = mapper.frame
        if (layout.isEmpty || frame.isEmpty || layout.width <= 0f || layout.height <= 0f) return
        val renderer = binding.renderer
        val scaleX = frame.width / layout.width
        val scaleY = frame.height / layout.height
        val x = frame.centerX - layout.centerX
        val y = frame.centerY - layout.centerY
        if (renderer.scaleX != scaleX) renderer.scaleX = scaleX
        if (renderer.scaleY != scaleY) renderer.scaleY = scaleY
        if (renderer.translationX != x) renderer.translationX = x
        if (renderer.translationY != y) renderer.translationY = y
    }

    /** 放大之后在顶部正中显示倍数和「回到适应屏幕」，几秒没有操作自己收起；回到 1 倍立刻收起。 */
    private fun updateZoomBar() {
        val viewport = controller?.mapper?.viewport ?: return
        if (!viewport.isZoomed) {
            if (zoomBarShown) {
                zoomBarShown = false
                binding.root.removeCallbacks(hideZoomBar)
                binding.zoomBar.visibility = View.GONE
            }
            return
        }
        val text = getString(R.string.remote_zoom_format, viewport.zoom)
        if (binding.zoomLabel.text != text) binding.zoomLabel.text = text
        if (!zoomBarShown) {
            zoomBarShown = true
            binding.zoomBar.visibility = View.VISIBLE
        }
        // 几秒没有操作就自动隐藏：有触摸、或者画面还在动（回弹、切换倍数的动画）就重新计时。
        binding.root.removeCallbacks(hideZoomBar)
        binding.root.postDelayed(hideZoomBar, ZOOM_BAR_LINGER_MS)
    }

    private val hideZoomBar = Runnable {
        zoomBarShown = false
        binding.zoomBar.visibility = View.GONE
    }

    /** 倍数指示条上的「回到适应屏幕」：带一小段动画。 */
    private fun fitToScreen() {
        controller?.mapper?.viewport?.animateToFit(SystemClock.uptimeMillis()) ?: return
        scheduleFrame()
    }

    /**
     * 一根手指落到了电脑画面上（触摸层收到了按下）：在本机立刻显示一个触摸反馈点（设置里可以关）。
     * 面板开着而手指落到了画面上（点过修饰键之后 scrim 让路，见「控制面板」那一段）：面板收起，这一下照常给电脑。
     */
    private fun onFingerDown(x: Float, y: Float) {
        if (panelOpen) setPanel(false)
        val c = controller ?: return
        // 电脑暂停了控制：碰了画面没反应像是死机，再提示几秒。
        if (state.phase == SessionPhase.PAUSED) {
            pausedShownAt = -1L
            updateChip()
        }
        if (!settings.touchFeedback || !state.inputEnabled) return
        // 绝对定位模式下按在画面外面的触摸不会发给电脑，也不显示反馈点。
        if (settings.touchMode == TouchMode.ABSOLUTE && !c.mapper.hitsVideo(x, y, 10f * resources.displayMetrics.density)) return
        binding.touchDots.show(x, y)
    }

    /** 把这次用过的放大倍数存下来（双指按住切换到「放大」时用上一次的倍数）。 */
    private fun saveLastZoom() {
        controller?.pipeline?.gestures?.let { settings.lastZoom = it.lastZoom }
    }

    private fun placeCursor() {
        val c = controller ?: return
        val visible = settings.touchMode == TouchMode.TRACKPAD && c.state.value.inputEnabled
        binding.cursor.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            val p = c.mapper.pixels(c.pipeline.gestures.cursor)
            binding.cursor.place(p.x, p.y)
        }
    }

    // ================================================================== 输入

    /** 触摸层每处理完一个事件：画面跟着手指走（捏合、双指拖动），安排下一帧（长按计时、惯性、回弹），刷新修饰键按钮。 */
    private fun afterInput() {
        applyTransform()
        updateZoomBar()
        if (controller?.pipeline?.gestures?.needsTick == true) scheduleFrame()
        // 这次触摸里在电脑画面上按下过鼠标键（单击、拖动、长按）：输入框开着的话，等宿主报告点完之后的焦点再决定收不收。
        val c = controller
        if (c != null) {
            val presses = c.pipeline.gesturePresses
            if (presses != seenPresses) {
                seenPresses = presses
                c.autoIme.onPictureClick()
            }
        }
        refreshModifierButtons()
    }

    private fun scheduleFrame() {
        if (frameScheduled || !resumed) return
        frameScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun cancelFrame() {
        choreographer.removeFrameCallback(frameCallback)
        frameScheduled = false
    }

    private fun handleKeyEvent(event: KeyEvent): Boolean {
        val c = controller ?: return false
        // ACTION_MULTIPLE / 未知键码时系统只给出字符，其他时候为 null。
        @Suppress("DEPRECATION")
        val characters = event.characters
        val handled = c.pipeline.hardwareKey(
            event.keyCode,
            event.action,
            event.metaState,
            characters,
            event.repeatCount,
        )
        DebugHooks.trace {
            "key code=${event.keyCode} action=${event.action} meta=0x${java.lang.Integer.toHexString(event.metaState)} " +
                "repeat=${event.repeatCount} characters=$characters remote=$handled"
        }
        return handled
    }

    /**
     * 物理键盘的按键先交给 [handleKeyEvent]，远程输入不接管的才交给视图。
     *
     * AppCompat 默认先派发给视图：可点击的视图在非触摸模式下持有焦点时，`View` 对回车、空格、方向确认键
     * 有「按下即点击」的默认处理，会把按下事件吞掉，电脑只收到松开。所以这里先自己处理。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val result = handleKeyEvent(event) || super.dispatchKeyEvent(event)
        if (result) refreshModifierButtons()
        return result
    }

    // ------------------------------------------------------------------ 返回键

    private fun handleBack() {
        when (BackOrder.decide(imeVisible, binding.composeBar.visibility == View.VISIBLE, panelOpen)) {
            // 输入法开着：收起。系统报告输入法收起来了之后输入框跟着没了。这是用户手动收的，焦点还在电脑上那个输入框里时
            // 不再自动弹出来。有的输入法自己就把返回键接过去了，走不到这里：那种时候同样只靠那份「收起来了」的报告。
            BackOrder.Action.DISMISS_KEYBOARD -> {
                if (controller?.autoIme?.onDismissKey() == true) return
                autoImeUi?.dismissIme()
            }

            // 输入框开着、输入法已经收起来了（刚请求弹出键盘、系统还没报出来的时候按了返回键，见 BackOrder）：只把输入框收掉。
            // 没发的字留在草稿里。
            BackOrder.Action.CLOSE_BOX -> controller?.autoIme?.closeBox()

            // 控制面板开着：收起，整块画面又是触摸区。
            BackOrder.Action.CLOSE_PANEL -> setPanel(false)

            // 两样都没开：「再按一次退出」。
            BackOrder.Action.EXIT -> {
                val now = SystemClock.uptimeMillis()
                if (lastBackPressAt >= 0 && now - lastBackPressAt < DOUBLE_BACK_MS) {
                    leave()
                } else {
                    lastBackPressAt = now
                    toast(getString(R.string.remote_back_again))
                    binding.root.postDelayed({ if (SystemClock.uptimeMillis() - lastBackPressAt >= DOUBLE_BACK_MS) lastBackPressAt = -1L }, DOUBLE_BACK_MS + 50)
                }
            }
        }
    }

    /**
     * 用户主动离开控制界面。还没配对成功的会话没有留在后台的意义，直接断开；
     * 已经配对的会话按「切到后台时保持连接」的设置处理（见 [onStop]）。
     */
    private fun leave() {
        val c = controller
        if (c != null) {
            if (c.state.value.phase == SessionPhase.ENDED) {
                SessionManager.clearFinished()
            } else if (!c.state.value.paired || !settings.keepInBackground) {
                SessionManager.disconnect()
                finish()
                return
            }
        }
        finish()
    }

    // ================================================================== 状态显示

    private fun render(next: SessionState) {
        val previous = state
        state = next
        val c = controller ?: return

        if (next.phase == SessionPhase.PAIRED && previous.phase != SessionPhase.PAIRED) {
            chipShownAt = SystemClock.uptimeMillis()
            // 「已连接」只显示一小会儿，之后自动隐藏状态条。
            binding.root.postDelayed({ if (state.phase == SessionPhase.PAIRED) updateChip() }, CHIP_LINGER_MS + 50)
        }
        if (next.phase != SessionPhase.PAIRED) chipShownAt = -1L
        // 刚暂停、或者暂停结束了：「已暂停」的提示从头计时（见 pausedText）。
        if (next.phase != SessionPhase.PAUSED || previous.phase != SessionPhase.PAUSED) pausedShownAt = -1L

        updateChip()
        setKeysEnabled(next.inputEnabled)
        updatePanelStatus()
        placeCursor()
        // 点了电脑画面上的输入框就弹输入法（规则在会话的 autoIme 里，它只看焦点报告和能不能输入）。
        c.autoIme.onState(next)
        // 自动画质换了档位时状态条上的提示在 updateChip() 里问（VideoLevelUi.notice 会先看这一次的状态）。

        // 配对码：需要的时候弹输入框（用户选「稍后」之后改由状态条提示）。
        // 配对失败的原因和剩余次数是分两次通知到这里来的（原因走 pairError，次数在状态里）。以状态为准：
        // 每次状态变化都按「最新的原因 + 最新的次数」重画一遍错误提示，两次通知谁先谁后都不影响结果。
        if (next !== previous && next.phase == SessionPhase.AWAITING_PAIR) refreshPairError()
        val needCode = next.phase == SessionPhase.AWAITING_PAIR && c.needsPairingCode
        // 另有一种「没配对但不用输入」的情况：凭据还在，只是上一次被拒（rate-limited）。
        // 那时不弹输入框，状态条变成「点这里重试」（见 [canRetryPairing]）。
        if (next.phase == SessionPhase.PAIRING) {
            setPairingBusy(true)
        } else if (needCode) {
            setPairingBusy(false)
            if (pairingDialog == null && !pairingDeclined && resumed) showPairingDialog()
        } else {
            dismissPairingDialog()
        }

        // 会话结束：说明原因，提供重新连接。
        if (next.phase == SessionPhase.ENDED) {
            if (endDialog == null && resumed && !isFinishing) showEndDialog(next)
        } else {
            dismissEndDialog()
        }
    }

    /**
     * 提示条（顶部正中）。配对、连接中照旧显示进度；配对完成之后它不常驻，只在有话要说的时候出现几秒：「已连接」、
     * 画质换了档（VideoLevelUi）、电脑暂停了控制。延迟和分辨率（设置里的「显示连接信息」）在控制面板顶上。
     * 只有真有事要做的时候才收触摸（等配对码：点了弹输入框，或者重试）；其余时候点在提示条上照常落到电脑画面。
     */
    private fun updateChip() {
        val s = state
        val c = controller ?: return
        var text = SessionTexts.progress(this, s)
        if (s.phase == SessionPhase.PAIRED) {
            // 电脑端的权限/采集提示是常驻的：只要活着就顶掉「已连接」和它的消失逻辑，
            // 电脑端发 *-restored 清掉之后自然回到原来的样子（见 SessionController.hostNotices）。
            val hostNotice = SessionTexts.hostNotice(this, c.hostNotices.value)
            text = when {
                hostNotice.isNotEmpty() -> hostNotice
                chipShownAt >= 0 && SystemClock.uptimeMillis() - chipShownAt < CHIP_LINGER_MS -> getString(R.string.remote_chip_connected)
                else -> ""
            }
        } else if (s.phase == SessionPhase.PAUSED) {
            text = pausedText()
        } else if (s.phase == SessionPhase.AWAITING_PAIR && c.needsPairingCode) {
            text = SessionTexts.needPairCode(this)
        }
        // 自动画质刚换过档：提示条先说这件事，两三秒后再显示原来的（见 VideoLevelUi）。
        // 必须在这里问：notice() 先看这一次的状态再回答，换档之后这一次画的就是提示。
        videoLevel.notice(s, s.quality ?: settings.quality)?.let { text = it }
        // 调试构建里把提示条每次换文字记进日志（release 里什么都不做），用来在模拟器上核对
        if (text != binding.statusChip.text?.toString()) DebugHooks.trace { "状态条：${if (text.isEmpty()) "（隐藏）" else text}" }
        binding.statusChip.text = text
        binding.statusChip.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        binding.statusChip.isClickable = s.phase == SessionPhase.AWAITING_PAIR
    }

    /**
     * 电脑暂停了控制：提示显示 [PAUSED_LINGER_MS] 这么久，之后自己消失（画面上不常驻任何条）。
     * 用户不知道为什么点不动会更糟，所以碰一下画面再说一遍（见 onFingerDown）。
     */
    private fun pausedText(): String {
        val now = SystemClock.uptimeMillis()
        if (pausedShownAt < 0) pausedShownAt = now
        val left = PAUSED_LINGER_MS - (now - pausedShownAt)
        if (left <= 0) return ""
        binding.root.removeCallbacks(chipLinger)
        binding.root.postDelayed(chipLinger, left + 50)
        return getString(R.string.remote_paused)
    }

    /** 提示到了显示的时间：重画一遍（该消失的消失）。 */
    private val chipLinger = Runnable { updateChip() }

    private fun statsText(): String {
        val video = controller?.mapper?.video
        val size = if (video != null && video.isKnown) "${video.displayWidth}×${video.displayHeight}" else "—"
        val rtt = state.roundTripMs?.let { "$it ms" } ?: "—"
        return getString(R.string.remote_chip_latency, rtt, size)
    }

    private fun onChipClicked() {
        val c = controller ?: return
        if (state.phase == SessionPhase.AWAITING_PAIR && c.needsPairingCode) {
            pairingDeclined = false
            if (pairingDialog == null) showPairingDialog()
        } else if (canRetryPairing()) {
            // 用手里已有的凭据（令牌或刚输入的配对码）再配对一次；间隔由会话流程保证。
            c.retryPairing()
        }
    }

    /** 没配对、手里的凭据也还能用（上一次配对被拒但连接还开着）：点状态条就能重试，不用重新输入。 */
    private fun canRetryPairing(): Boolean {
        val c = controller ?: return false
        return state.phase == SessionPhase.AWAITING_PAIR && !c.needsPairingCode && c.canRetryPairing
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ 控制面板
    //
    // 画面上不常驻任何条。入口是一个小把手（PanelHandle，位置可以拖着换），点一下弹出这一层：两页按键（「按键」「快捷键」）
    // 加一个「更多」（原来「更多」菜单里的东西：触控模式、画面比例、画质、显示器、把手机剪贴板发到电脑、锁定横屏、设置、
    // 断开连接，一项不少）。面板开着时 scrim 盖着画面：点 scrim 收起面板，这一下不给电脑。点过修饰键（或者锁着左键）之后
    // 要到电脑画面上点：那时 scrim 不收触摸，手指落在画面上面板收起、这一下照常发给电脑（见 onFingerDown）。
    // 面板和键盘不同时开：键盘开着时入口藏起来，输入框那一行右边有一个按钮，点它先收键盘和输入框（没发的字留着）再开面板；
    // 面板里的「键盘」收起面板、打开键盘和输入框。

    private fun buildPanel() {
        fun keyboard() = controller?.pipeline?.keyboard

        /** 面板里的一个按键：加进 [panelKeys]（不能给电脑发输入时一起变灰），点下去做 [action]。 */
        fun key(label: String, description: String = label, action: () -> Unit): KeyButton = KeyButton(this).apply {
            text = label
            contentDescription = description
            minHeight = dpInt(PANEL_KEY_DP)
            setOnClickListener {
                action()
                refreshModifierButtons()
            }
        }.also { panelKeys += it }

        /** 往一页里记一行按键（逻辑行，[buttons] 按这个顺序摆）；真的摆进面板是 [layoutPanelKeys] 的事。 */
        fun row(page: MutableList<List<KeyButton>>, buttons: List<KeyButton>) {
            page += buttons
        }

        fun tap(key: Key, modifiers: Set<Modifier> = emptySet()) {
            keyboard()?.tapKey(key, modifiers)
        }

        val labels = mapOf(Modifier.CTRL to "Ctrl", Modifier.ALT to "Alt", Modifier.SHIFT to "Shift", Modifier.META to "⌘")
        val modifierRow = listOf(Modifier.CTRL, Modifier.ALT, Modifier.SHIFT, Modifier.META).map { mod ->
            key(labels.getValue(mod), if (mod == Modifier.META) "Command / Win" else labels.getValue(mod)) {
                keyboard()?.tapModifier(mod)
            }.also { modifierButtons[mod] = it }
        }
        lockLeftButton = key(getString(R.string.remote_lock_left)) {
            val pipeline = controller?.pipeline ?: return@key
            lockLeftButton.checked = pipeline.setLeftButtonLock(!pipeline.isLeftButtonLocked)
        }
        // 「键盘」不在 panelKeys 里：它不看此刻能不能给电脑发输入（toggleIme 自己看）。
        keyboardButton = KeyButton(this).apply {
            text = getString(R.string.remote_keyboard)
            contentDescription = getString(R.string.remote_keyboard)
            minHeight = dpInt(PANEL_KEY_DP)
            setOnClickListener {
                setPanel(false)
                toggleIme()
            }
        }

        // 第一页「按键」：修饰键、鼠标键、键盘；编辑和方向键；翻页键。
        row(panelRowsKeys, modifierRow)
        row(
            panelRowsKeys,
            listOf(
                lockLeftButton,
                key(getString(R.string.remote_right_click)) { controller?.pipeline?.click(MouseButton.RIGHT) },
                key(getString(R.string.remote_middle_click)) { controller?.pipeline?.click(MouseButton.MIDDLE) },
                keyboardButton,
            ),
        )
        row(panelRowsKeys, listOf("Esc" to Key.ESCAPE, "Tab" to Key.TAB, "⌫" to Key.BACKSPACE, "Del" to Key.DELETE).map { (label, k) -> key(label) { tap(k) } })
        row(panelRowsKeys, listOf("←" to Key.LEFT, "↑" to Key.UP, "↓" to Key.DOWN, "→" to Key.RIGHT).map { (label, k) -> key(label) { tap(k) } })
        row(panelRowsKeys, listOf("Home" to Key.HOME, "End" to Key.END, "PgUp" to Key.PAGE_UP, "PgDn" to Key.PAGE_DOWN).map { (label, k) -> key(label) { tap(k) } })

        // 第二页「快捷键」：F1–F12 和常用快捷键。⌘ 是 macOS 的 Command；在 Windows 宿主上 meta 就是 Win 键。
        val functionKeys = (1..12).mapNotNull { n -> Key.fromWireName("f$n")?.let { "F$n" to it } }
        row(panelRowsShortcuts, functionKeys.subList(0, 6).map { (label, k) -> key(label) { tap(k) } })
        row(panelRowsShortcuts, functionKeys.subList(6, 12).map { (label, k) -> key(label) { tap(k) } })
        val meta = setOf(Modifier.META)
        fun combo(label: String, k: Key, modifiers: Set<Modifier> = meta) = key(label) { tap(k, modifiers) }
        row(panelRowsShortcuts, listOf(Key.C, Key.V, Key.X, Key.Z).map { combo("⌘${it.wireName.uppercase()}", it) })
        row(panelRowsShortcuts, listOf(Key.A, Key.S, Key.W, Key.T).map { combo("⌘${it.wireName.uppercase()}", it) })
        row(panelRowsShortcuts, listOf(combo("⌘F", Key.F), combo("⌘N", Key.N), combo("⌘Space", Key.SPACE), combo("⌘Tab", Key.TAB)))
        row(panelRowsShortcuts, listOf(combo("Alt+Tab", Key.TAB, setOf(Modifier.ALT)), combo("Ctrl+C", Key.C, setOf(Modifier.CTRL)), combo("Ctrl+V", Key.V, setOf(Modifier.CTRL))))

        binding.panelTabKeys.setOnClickListener { setPanelPage(0) }
        binding.panelTabShortcuts.setOnClickListener { setPanelPage(1) }
        binding.panelMore.setOnClickListener { showMoreMenu(binding.panelMore) }
        binding.panelScrim.setOnClickListener { setPanel(false) }
        setPanelPage(0)
    }

    /**
     * 把两页按键按 [columns] 个一行的上限摆进面板（[panelRowsKeys] / [panelRowsShortcuts] 里的逻辑行，一行放不下就顺次切开）。
     * 列数变了（转屏、分屏改变了面板那条的宽度）才重摆：键是原来那些键（checked 这些状态在键自己身上，挪个地方不丢）。
     */
    private fun layoutPanelKeys(columns: Int) {
        if (columns == appliedColumns) return
        appliedColumns = columns
        relayoutPanelPage(binding.panelPageKeys, panelRowsKeys, columns)
        relayoutPanelPage(binding.panelPageShortcuts, panelRowsShortcuts, columns)
    }

    private fun relayoutPanelPage(page: LinearLayout, rows: List<List<KeyButton>>, columns: Int) {
        page.removeAllViews()
        for (logical in rows) {
            for (chunk in chunkRow(logical, columns)) addPanelRow(page, chunk)
        }
    }

    /** 往 [page] 里加一行，[buttons] 平分这一行的宽度。 */
    private fun addPanelRow(page: LinearLayout, buttons: List<KeyButton>) {
        val half = dpInt(PANEL_KEY_GAP_DP) / 2
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = half
                bottomMargin = half
            }
        }
        for (button in buttons) {
            // 键是反复使用的（列数变了就重新分行）：它们此刻可能还挂在上一轮的行容器上（那行已经从页面里拿掉了，但自己还攥着键）。
            // 不先拿下来，addView 就会抛「child already has a parent」——转屏时第一次换列数必踩（0.2.5 联调发现的）。
            (button.parent as? ViewGroup)?.removeView(button)
            line.addView(
                button,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = half
                    marginEnd = half
                },
            )
        }
        page.addView(line)
    }

    /** 面板翻到第 [page] 页（0 按键，1 快捷键）。 */
    private fun setPanelPage(page: Int) {
        panelPage = page.coerceIn(0, 1)
        binding.panelPageKeys.visibility = if (panelPage == 0) View.VISIBLE else View.GONE
        binding.panelPageShortcuts.visibility = if (panelPage == 1) View.VISIBLE else View.GONE
        binding.panelTabKeys.checked = panelPage == 0
        binding.panelTabShortcuts.checked = panelPage == 1
        // 两页的行数不一样：按键的高度按这一页算。
        layoutPanel()
    }

    /**
     * 打开 / 收起控制面板。0.2.5 起面板在右沿自己占一条、画面缩到它左边完整显示（占哪几块 [layoutPanel] 摆）；
     * 收起之后画面回到整个窗口。入口（把手）被面板那条压着，开着的时候藏起来，收起再出现。
     */
    private fun setPanel(open: Boolean) {
        if (panelOpen == open) return
        panelOpen = open
        binding.panelRoot.visibility = if (open) View.VISIBLE else View.GONE
        updateHandleVisibility()
        // 两边都要摆：打开把面板和让出来的画面摆好；收起把画面放回整个窗口（宽度没变时里面什么都不做）。
        layoutPanel()
        if (open) {
            refreshModifierButtons()
            updatePanelStatus()
        }
        DebugHooks.trace { "panel: ${if (open) "open (page=${if (panelPage == 0) "keys" else "shortcuts"})" else "closed"}" }
    }

    /**
     * 修饰键和「锁定左键」按钮的样子（点了一下、被电脑一直按着），每次输入之后刷新。
     * 顺带决定面板的 scrim 收不收触摸：点过修饰键、或者锁着左键，用户接下来要到电脑画面上点，scrim 让路
     * （面板开着的这一层其余部分照旧收，见「控制面板」那一段）。
     */
    private fun refreshModifierButtons() {
        val pipeline = controller?.pipeline ?: return
        val keyboard = pipeline.keyboard
        for ((mod, button) in modifierButtons) {
            when (keyboard.modifierMode(mod)) {
                ModifierMode.OFF -> {
                    button.checked = false
                    button.locked = false
                }

                ModifierMode.LATCHED -> {
                    button.checked = true
                    button.locked = false
                }

                ModifierMode.LOCKED -> {
                    button.checked = true
                    button.locked = true
                }
            }
        }
        val lockedLeft = pipeline.isLeftButtonLocked
        lockLeftButton.checked = lockedLeft
        val armed = lockedLeft || modifierButtons.keys.any { keyboard.modifierMode(it) != ModifierMode.OFF }
        binding.panelScrim.isClickable = !armed
    }

    /** 能不能给电脑发输入变了（配对完成、电脑暂停了控制、连接断开）：面板里的按键跟着变灰 / 恢复。 */
    private fun setKeysEnabled(enabled: Boolean) {
        for (button in panelKeys) {
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.4f
        }
        if (!enabled) {
            // 连接断开后本地状态已经清空，按钮也要回到抬起的样子。
            for (button in modifierButtons.values) {
                button.checked = false
                button.locked = false
            }
            lockLeftButton.checked = false
        } else {
            refreshModifierButtons()
        }
        if (!enabled) binding.panelScrim.isClickable = true
        updateHandleVisibility()
    }

    /** 面板顶上那一行：电脑暂停了控制时一直写着；设置里开了「显示连接信息」就显示延迟和分辨率；没有要说的是不显示。 */
    private fun updatePanelStatus() {
        if (!panelOpen) return
        val text = when {
            state.phase == SessionPhase.PAUSED -> getString(R.string.remote_paused)
            settings.showStats && state.phase == SessionPhase.PAIRED -> statsText()
            else -> ""
        }
        if (binding.panelStatus.text != text) binding.panelStatus.text = text
        binding.panelStatus.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * 「更多」：原来「更多」菜单里的东西，一项不少（面板顶上右边的按钮点开）。菜单收起来的时候面板也收起
     * （选了一项、或者点了菜单外面都是）。菜单里的子菜单（画面比例、画质、显示器）和以前一样。
     */
    private fun showMoreMenu(anchor: View) {
        val c = controller ?: return
        val s = c.state.value
        val popup = PopupMenu(this, anchor)
        val menu = popup.menu
        popup.setForceShowIcon(false)

        menu.add(
            0, MENU_TOUCH_MODE, 0,
            if (settings.touchMode == TouchMode.TRACKPAD) getString(R.string.remote_menu_touch_trackpad)
            else getString(R.string.remote_menu_touch_absolute),
        )
        val fit = menu.addSubMenu(0, MENU_FIT_GROUP, 1, getString(R.string.pref_fit_mode))
        for ((mode, title) in listOf(
                FitMode.FIT to getString(R.string.pref_fit_fit),
                FitMode.STRETCH to getString(R.string.remote_menu_fit_stretch),
                FitMode.CROP to getString(R.string.pref_fit_crop),
            )) {
            fit.add(MENU_FIT_GROUP, MENU_FIT_FIRST + mode.ordinal, 0, title).apply {
                isCheckable = true
                isChecked = settings.fitMode == mode
            }
        }
        fit.setGroupCheckable(MENU_FIT_GROUP, true, true)

        if (s.supportsQuality) {
            // 勾选和标题显示宿主当前实际使用的档位（电脑那边也能改），宿主还没报告过时才显示本机的偏好。
            val current = s.quality ?: settings.quality
            val quality = menu.addSubMenu(0, MENU_QUALITY_GROUP, 2, videoLevel.menuTitle(getString(R.string.remote_menu_quality_prefix, qualityLabel(current)), s, current))
            for (level in QualityLevel.entries) {
                quality.add(MENU_QUALITY_GROUP, MENU_QUALITY_FIRST + level.ordinal, 0, qualityLabel(level)).apply {
                    isCheckable = true
                    isChecked = current == level
                }
            }
            quality.setGroupCheckable(MENU_QUALITY_GROUP, true, true)
        }
        var order = 3
        if (s.supportsDisplaySwitch) {
            val displays = s.host?.displays.orEmpty()
            val display = menu.addSubMenu(0, MENU_DISPLAY_GROUP, order++, getString(R.string.remote_menu_display))
            for (d in displays) {
                display.add(MENU_DISPLAY_GROUP, MENU_DISPLAY_FIRST + d.index, 0, displayLabel(d.name, d.index, d.width, d.height)).apply {
                    isCheckable = true
                    isChecked = c.hostDisplay.value?.index == d.index
                }
            }
            display.setGroupCheckable(MENU_DISPLAY_GROUP, true, true)
        }
        if (s.supportsClipboard) {
            menu.add(0, MENU_SEND_CLIPBOARD, order++, getString(R.string.remote_menu_send_clipboard))
        }
        menu.add(0, MENU_LOCK_LANDSCAPE, order++, getString(R.string.remote_menu_lock_landscape)).apply {
            isCheckable = true
            isChecked = settings.orientation == OrientationMode.LANDSCAPE
        }
        menu.add(0, MENU_SETTINGS, order++, getString(R.string.settings_title))
        menu.add(0, MENU_DISCONNECT, order++, getString(R.string.remote_menu_disconnect))

        popup.setOnMenuItemClickListener { item ->
            val id = item.itemId
            when {
                id == MENU_TOUCH_MODE -> {
                    settings.touchMode = if (settings.touchMode == TouchMode.TRACKPAD) TouchMode.ABSOLUTE else TouchMode.TRACKPAD
                    controller?.applySettings()
                    placeCursor()
                }

                // 子菜单项和主菜单项共用一个 id 空间，按区间判断，不依赖分支顺序。
                id in MENU_FIT_FIRST until MENU_FIT_FIRST + FitMode.entries.size -> {
                    settings.fitMode = FitMode.entries[id - MENU_FIT_FIRST]
                    controller?.mapper?.fitMode = settings.fitMode
                    applyFrame()
                }

                id in MENU_QUALITY_FIRST until MENU_QUALITY_FIRST + QualityLevel.entries.size -> {
                    settings.quality = QualityLevel.entries[id - MENU_QUALITY_FIRST]
                    controller?.setQuality(settings.quality)
                }

                id >= MENU_DISPLAY_FIRST -> controller?.setDisplay(id - MENU_DISPLAY_FIRST)

                id == MENU_SEND_CLIPBOARD -> sendClipboard()

                id == MENU_LOCK_LANDSCAPE -> {
                    settings.orientation = if (settings.orientation == OrientationMode.LANDSCAPE) OrientationMode.SYSTEM else OrientationMode.LANDSCAPE
                    applyOrientation()
                }

                id == MENU_SETTINGS -> {
                    leavingForSettings = true
                    startActivity(Intent(this, SettingsActivity::class.java))
                }

                id == MENU_DISCONNECT -> confirmDisconnect()
            }
            true
        }
        // 菜单收起来（选了一项、点了外面、按了返回键）面板跟着收起：回到整块画面的触摸区。
        popup.setOnDismissListener { setPanel(false) }
        popup.show()
    }

    private fun qualityLabel(level: QualityLevel): String = getString(
        when (level) {
            QualityLevel.AUTO -> R.string.pref_quality_auto
            QualityLevel.HIGH -> R.string.pref_quality_high
            QualityLevel.MEDIUM -> R.string.pref_quality_medium
            QualityLevel.LOW -> R.string.pref_quality_low
        },
    )

    private fun displayLabel(name: String?, index: Int, width: Int, height: Int): String =
        getString(R.string.remote_display_entry, name?.takeIf { it.isNotBlank() } ?: getString(R.string.remote_display_unnamed), width, height)
            .let { if (index > 0) "[$index] $it" else it }

    private fun confirmDisconnect() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.remote_disconnect_confirm)
            .setPositiveButton(R.string.remote_disconnect_ok) { _, _ -> SessionManager.disconnect() }
            .setNegativeButton(R.string.common_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ 输入框的位置

    /**
     * 摆入口（把手）：按记下来的位置（设置的 handleX / handleY，0..1 的比例）放在窗口里。窗口大小、方向、刘海的边衬变了调用。
     * 位置怎么算在 core 的 [HandlePlacement]：整个把手都在窗口里（刘海那几条不算）。
     */
    private fun placeHandle() {
        val root = binding.root
        val handle = binding.panelHandle
        if (root.width == 0 || root.height == 0 || handle.layoutParams.width <= 0) return
        val spot = HandlePlacement.place(settings.handleX, settings.handleY, handleArea(), handleHalfWidth(), handleHalfHeight())
        val left = (spot.x - handleHalfWidth()).toInt()
        val top = (spot.y - handleHalfHeight()).toInt()
        // 拖动的时候 PanelHandle 挪的是 translation（left / top 还是原来的），所以新的位置按 left / top 和它此刻的位移算。
        // 只有位置真的变了才改布局参数：这里也是根视图每次排版之后都会走的路，每次都改就是一帧一帧地不停重排。
        val lp = handle.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin != left || lp.topMargin != top) {
            // 新的布局参数到下一次排版才生效：先按差值补一段位移，画出来的位置就是新的那处，不会先闪回原来的地方；
            // 排版之后把补的位移清掉（onCreate 里给把手挂的布局监听）。正在拖的时候不动位移。
            if (!handle.isDragging) {
                handle.translationX += lp.leftMargin - left
                handle.translationY += lp.topMargin - top
            }
            lp.leftMargin = left
            lp.topMargin = top
            handle.layoutParams = lp
        }
        handlePlaced = true
        updateHandleVisibility()
    }

    /** 把手能放的范围：窗口去掉刘海占的那几条，和贴着底边的导航栏。 */
    private fun handleArea(): PixelRect {
        val root = binding.root
        val bottom = autoImeUi?.navigationBottom ?: 0
        return PixelRect(cutoutLeft.toFloat(), topInset.toFloat(), (root.width - cutoutRight).toFloat(), (root.height - bottom).toFloat())
    }

    private fun handleHalfWidth() = binding.panelHandle.layoutParams.width / 2f
    private fun handleHalfHeight() = binding.panelHandle.layoutParams.height / 2f

    /** 用户把入口拖到了 (cx, cy)（窗口里的像素，把手的中心）：记下来，转屏、重开 App 之后还在这个地方。 */
    private fun saveHandlePosition(cx: Float, cy: Float) {
        val n = HandlePlacement.normalize(cx, cy, handleArea(), handleHalfWidth(), handleHalfHeight())
        if (n.x != settings.handleX || n.y != settings.handleY) {
            settings.handleX = n.x
            settings.handleY = n.y
            DebugHooks.trace { String.format(java.util.Locale.US, "handle: moved to %.3f,%.3f", n.x, n.y) }
        }
        placeHandle()
    }

    /** 入口只在摆好位置之后、输入框和面板都没开着的时候显示（键盘开着时输入框那一行的右边有按钮，同样打开面板；面板开着时那一条压着它）。 */
    private fun updateHandleVisibility() {
        val visible = handlePlaced && binding.composeBar.visibility != View.VISIBLE && !panelOpen
        if (binding.panelHandle.visibility != if (visible) View.VISIBLE else View.GONE) {
            binding.panelHandle.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    /**
     * 按现在的窗口大小、方向和系统边衬摆控制面板和画面（0.2.5：面板开着不盖画面）。占哪几块由 core 的 [PanelSheet] 算：
     * 面板是贴着右沿的一条（竖屏窄些——宽度刚好放得下两列按键，横屏宽些），画面容器缩到它左边、
     * 保持比例完整显示（缩放摆放是 [applyFrame] 的事）；收起时画面回到整个窗口。
     * 画面的左沿、上沿不动（坐标换算按容器坐标算，容器不挪，点哪儿就是哪儿）。
     * 键盘弹出、收起的时候输入法的高度每一帧都在变，这里也跟着调用：面板（开着的话）让开输入法。
     * 面板没开着的时候只是把位置记在布局参数里，打开时就是对的。
     */
    private fun layoutPanel() {
        val root = binding.root
        if (root.width == 0 || root.height == 0) return
        val ui = autoImeUi
        val bottom = if (ui != null) BottomBars.boxMargin(ui.imeBottom, ui.navigationBottom) else 0
        val maxWidthDp = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) PANEL_MAX_WIDTH_DP else PANEL_STRIP_WIDTH_DP
        val rect = PanelSheet.split(
            root.width - cutoutLeft - cutoutRight,
            root.height,
            topInset,
            bottom,
            dpInt(maxWidthDp),
            dpInt(PANEL_MIN_VISIBLE_DP),
        )
        // 面板那一条：贴着右沿（横屏时让开右边的刘海），从顶上让开的边衬往下，高度用满。
        val anchorLeft = cutoutLeft + rect.panel.left.toInt()
        val anchorTop = rect.panel.top.toInt()
        val stripWidth = rect.panel.width.toInt()
        val stripHeight = rect.panel.height.toInt()
        val anchor = binding.panelAnchor.layoutParams as FrameLayout.LayoutParams
        if (anchor.leftMargin != anchorLeft || anchor.topMargin != anchorTop || anchor.width != stripWidth || anchor.height != stripHeight) {
            anchor.setMargins(anchorLeft, anchorTop, 0, 0)
            anchor.width = stripWidth
            anchor.height = stripHeight
            binding.panelAnchor.layoutParams = anchor
        }
        // 「纱」（scrim）只盖画面待的那一块：点画面收起面板、这一下不给电脑（点过修饰键之后它让路，手指落到画面上）。
        // 面板自己那一条不盖（点上去不收起面板）。
        val videoWidth = cutoutLeft + rect.video.right.toInt()
        val scrim = binding.panelScrim.layoutParams as FrameLayout.LayoutParams
        if (scrim.width != videoWidth) {
            scrim.width = videoWidth
            binding.panelScrim.layoutParams = scrim
        }
        // 画面容器让出面板那一条（收起时回到整个窗口）。宽度变了触发它自己的布局监听（applyFrame）：
        // 画面按新的空间重新摆好，手势的坐标换算跟着更新——点哪就是哪。
        val video = binding.videoContainer.layoutParams as FrameLayout.LayoutParams
        val targetWidth = if (panelOpen) videoWidth else ViewGroup.LayoutParams.MATCH_PARENT
        if (video.width != targetWidth) {
            video.width = targetWidth
            binding.videoContainer.layoutParams = video
        }
        // 窄条摆不下横屏那么宽的按键行：竖屏（和特别窄的横屏窗口）一行最多两个键，宽条照 0.2.4 最多六个。
        layoutPanelKeys(if (stripWidth >= dpInt(PANEL_COLUMNS_WIDE_MIN_DP)) PANEL_COLUMNS_WIDE else PANEL_COLUMNS_STRIP)
        // 面板能占的高度不够放下整页时把按键压矮一点，够的时候回到 PANEL_KEY_DP。行数按这一页此刻的行数算。
        val rows = maxOf((if (panelPage == 0) binding.panelPageKeys else binding.panelPageShortcuts).childCount, 1)
        val keyHeight = ((rect.panel.height / resources.displayMetrics.density - PANEL_FIXED_DP - PANEL_KEY_GAP_DP * rows) / rows)
            .coerceIn(PANEL_KEY_MIN_DP, PANEL_KEY_DP)
        val keyPx = dpInt(keyHeight)
        if (keyPx != appliedKeyHeight) {
            appliedKeyHeight = keyPx
            for (button in panelKeys) button.minHeight = keyPx
            if (::keyboardButton.isInitialized) keyboardButton.minHeight = keyPx
        }
    }

    // ------------------------------------------------------------------ 输入法

    private fun toggleIme() {
        val c = controller ?: return
        if (!c.state.value.inputEnabled) return
        // 面板上的「键盘」是用户自己开的：弹出之后由用户控制，不按电脑上的焦点收起。
        // 0.2.3 起弹的是输入框和输入法（见下面「输入框」那一段）。
        c.autoIme.onKeyboardButton()
    }

    // ================================================================== 输入框
    //
    // 输入法的文字先进输入框，点「发送」才发到电脑（android/docs/compose-box.md）。什么时候给电脑发在 core 的
    // [ComposeBox] 里；输入框什么时候开、什么时候关在会话的 autoIme 里，它通过 AutoImeUi 来调这里的 showComposeBox /
    // hideComposeBox。这里只做界面上的事。
    //
    // 0.2.4 起输入框跟着键盘走：它是紧贴键盘上沿的单行一条（像聊天软件），键盘一收起它就同时没了——不管是键盘自己的收起键、
    // 返回键，还是切到别的 App 再回来（见 AutoImeController 的 boxGone 和这里的 onPause）。没发的文字留在草稿里（这次连接里
    // 一直在内存里），再打开键盘时填回去。键盘开着的时候这一条上面不摞别的条：要按键就点右边的按钮打开控制面板
    // （键盘和输入框先收起，见 openPanelFromKeyboard）。

    private fun setupComposeBox() {
        val edit = binding.composeEdit
        composeTypeface = edit.typeface
        binding.composeSend.setOnClickListener { sendFromCompose(enter = false) }
        binding.composeEnter.setOnClickListener { sendFromCompose(enter = true) }
        binding.composeSend.contentDescription = getString(R.string.compose_send)
        binding.composeEnter.contentDescription = getString(R.string.compose_enter)
        // 「发送」是这一条上最常点的键，用亮一点的颜色。
        binding.composeSend.background = RippleDrawable(
            ColorStateList.valueOf(0x40FFFFFF),
            roundedRect(0xFF3D6DE3.toInt(), 8f, this),
            roundedRect(Color.WHITE, 8f, this),
        )
        // 「回车」用得少：比「发送」小一号（字小一点、矮一点），紧挨着它。
        binding.composeEnter.setTextSize(TypedValue.COMPLEX_UNIT_SP, COMPOSE_ENTER_SP)
        binding.composeEnter.minHeight = dpInt(COMPOSE_ENTER_DP)
        binding.composePanel.setOnClickListener { openPanelFromKeyboard() }
        edit.onImeKey = ::onComposeImeKey
        // 物理键盘的键在交给输入法之前就发给电脑（输入框有焦点时按键本来先进输入法），和没有输入框时一样。
        // 输入框关掉之后焦点在画面上（见 hideComposeBox），那一路也是同一种处理。
        edit.onHardwareKey = ::hardwareKeyBeforeIme
        binding.touchLayer.onHardwareKey = ::hardwareKeyBeforeIme
        edit.setOnEditorActionListener { _, actionId, event -> onComposeEditorAction(actionId, event) }
        // 输入法改了输入框里的文字：记成草稿（关着的时候也记）。代码改的不记，见 ComposeTextSync。
        edit.doAfterTextChanged { text -> composeSync?.onTextChanged(text?.toString().orEmpty()) }
        // 同一次变化也喂给组字观察者：span 的消失时刻守卫要用（故事 G）。这里要 Editable（带 span），不能 toString。
        edit.doAfterTextChanged { composeImeTracker.afterTextChanged(edit.text) }
        // 输入法弹出、收起的动画过程中，每一帧把输入法此刻的位置告诉输入框（见 AutoImeUi.onInsetsProgress）。
        ViewCompat.setWindowInsetsAnimationCallback(
            binding.root,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onProgress(insets: WindowInsetsCompat, runningAnimations: MutableList<WindowInsetsAnimationCompat>): WindowInsetsCompat {
                    autoImeUi?.onInsetsProgress(insets)
                    return insets
                }
            },
        )
    }

    /**
     * 键盘开着时输入框右边那个按钮：先收键盘和输入框（没发的字留在草稿里），再打开控制面板——面板和键盘不同时开
     * （键盘开着时面板没地方放，也不该在输入框上面再摞一层）。
     */
    private fun openPanelFromKeyboard() {
        controller?.autoIme?.closeBox()
        setPanel(true)
    }

    /** 弹输入法之前先把输入框打开。里面的文字是这一种输入框的草稿（上次没发的）。 */
    internal fun showComposeBox() {
        val bar = binding.composeBar
        // 上一次关掉的时候这一条从窗口里拿下来了（见 hideComposeBox）：放回原来的位置，还在最上面一层。
        if (bar.parent == null) binding.root.addView(bar, composeBarParams ?: bar.layoutParams)
        bar.visibility = View.VISIBLE
        // 面板开着的时候键盘自己弹出来了（电脑上焦点进了输入框）：面板和键盘不同时开，面板让给键盘（不然它下半截压在输入框上，
        // 又被键盘盖住）。
        setPanel(false)
        // 输入框和面板按现在知道的输入法、导航栏的高度摆（输入法的高度是它关着的这段时间里的，动画一开始就换成分帧的）。
        autoImeUi?.place()
        // 键盘开着的时候入口（把手）藏着：这一行的右边有同样打开面板的按钮。
        updateHandleVisibility()
        syncComposeText()
    }

    /**
     * 关输入框（键盘收起来了，输入框跟着没了）。先把手头组字里的文字定稿——它才算在草稿里。没发的文字留着，下次打开还在。
     *
     * 关掉的时候做两件事，都是为了让输入法真的松手。输入法只认「有焦点的编辑框」，输入框关掉之后焦点得有地方去：
     * 焦点没有着落（没有有焦点的视图，或者只剩一个已经藏起来的输入框）时，系统只在手机这一边把输入连接收掉，不告诉输入法。
     * 输入法还以为自己接着一个输入框：它已经收起来了，之后的按键照旧先进输入法，接到的键它自己吞掉，过一会儿还会自己弹出来
     * （2026-12-24 模拟器上 Gboard 就是这样：关掉输入框之后 Ctrl+A、打字都到不了电脑）。
     *
     * - 焦点挪到画面（触摸层）。它是普通视图、不是编辑框：和焦点从输入框挪到界面上别处一样，系统让输入法结束这个输入框，
     *   按「现在没有输入框」重新开始，输入法不再接键。
     * - 输入框这一条从窗口里拿下来（下次打开再放回去），输入法不会再找到它。
     */
    internal fun hideComposeBox() {
        val bar = binding.composeBar
        binding.composeEdit.finishComposing()
        // 画面拿不到焦点（不该发生）：那也只把输入框的焦点收掉，下面照旧。
        if (!binding.touchLayer.requestFocus()) binding.composeEdit.clearFocus()
        bar.visibility = View.GONE
        (bar.parent as? ViewGroup)?.let { parent ->
            composeBarParams = bar.layoutParams as FrameLayout.LayoutParams
            parent.removeView(bar)
        }
        // 键盘收起来了：入口（把手）回来。
        updateHandleVisibility()
    }

    /** 输入法被收起来了（返回键、输入法自己的关闭按钮）：组字里的文字定稿，它才算在草稿里。输入框跟着键盘一起关（AutoImeUi.boxGone）。 */
    internal fun composeImeHidden() {
        binding.composeEdit.finishComposing()
    }

    /**
     * 电脑上的输入框是密码框还是普通文字框（宿主 `focus` 消息的 secure，PROTOCOL.md 8.7）。
     * 密码框：输入框按密码框显示（打出来的是圆点），输入类型是密码，输入法不学习、不建议用词；草稿和普通文字框各存各的。
     */
    internal fun composeKind(secure: Boolean) {
        val compose = controller?.pipeline?.compose ?: return
        val switched = compose.setKind(if (secure) ComposeBox.Kind.PASSWORD else ComposeBox.Kind.TEXT)
        if (composePassword != secure) {
            composePassword = secure
            val edit = binding.composeEdit
            // 换输入类型时系统会把输入框里的文字原样重新设一遍（TextView.setInputType 最后调 setText），文字监听因此也被触发。
            // 这一遍不能记成草稿：种类已经换了，记下的是上一种输入框里的文字，它会变成这一种的草稿（见 ComposeTextSync 的说明）。
            composeCodeChange {
                edit.inputType = if (secure) COMPOSE_PASSWORD_INPUT_TYPE else COMPOSE_TEXT_INPUT_TYPE
                // 按密码框显示时系统把字体换成等宽的；换回普通文字框时换回来。
                if (!secure) edit.typeface = composeTypeface
            }
            // 输入法按开始输入时读到的那一份 EditorInfo 工作：开着的时候换了输入类型，得让它重新读一遍。
            if (edit.hasFocus() && edit.isAttachedToWindow) restartComposeInput()
        }
        // 开着的时候换成那一种输入框的草稿。
        if (switched && binding.composeBar.visibility == View.VISIBLE) {
            binding.composeEdit.finishComposing()
            syncComposeText()
        }
    }

    /** 把输入框里的文字换成草稿（[ComposeBox.draft]）。 */
    private fun syncComposeText() = setComposeText(controller?.pipeline?.compose?.draft().orEmpty())

    /**
     * 代码改输入框里的文字：这次改动不写回草稿。
     *
     * 改的是输入框里现有的那一份文字（整段换掉），不走 `setText`。`setText` 会另建一份文字，系统接着作废输入法手上的这一轮输入
     * （API 34 起：`TextView.setText` 最后调 `InputMethodManager.invalidateInput`，连接上换一个会话号）。从作废到输入法收到新的编辑
     * 上下文之间，输入法发来的每一步都被系统悄悄取消（日志 `RemoteInputConnectionImpl: Session id mismatch`），发送之后紧接着的
     * 上屏就这样丢了：2026-12-24 模拟器（API 36）上回放 v10，按了动作键之后 1 毫秒上屏的两个字没进输入框——取消记在动作键之后
     * 不到 1 毫秒，输入法 14 毫秒之后才重新接上。显式调 `restartInput()` 是一样的结果（更早的一版试过）。
     * 在现有的那一份上改，这一轮不作废，紧接着的输入照常进输入框（见 [sendFromCompose]）。
     */
    private fun setComposeText(text: String) {
        val edit = binding.composeEdit
        val editable = edit.text
        if (editable == null) {
            composeCodeChange { edit.setText(text) }
            return
        }
        if (editable.toString() == text) return
        composeCodeChange { editable.replace(0, editable.length, text) }
    }

    /** 代码改输入框（文字、输入类型）：这期间框架触发的文字监听不写回草稿。没接上会话时没有草稿可记，照常改。 */
    private fun composeCodeChange(change: () -> Unit) {
        val sync = composeSync
        if (sync != null) sync.codeChange(change) else change()
    }

    /**
     * 「发送」（[enter] 为 false）或者「回车」：把输入框里的整段文字原样发到电脑上此刻有焦点的输入框，然后清空。
     * 输入框是空的：「发送」什么都不做，「回车」只按一下回车。规则在 [ComposeBox.send] / [ComposeBox.enter]。
     */
    private fun sendFromCompose(enter: Boolean) {
        val compose = controller?.pipeline?.compose ?: return
        val edit = binding.composeEdit
        // 还在组字里的文字也算（输入法手里没上屏的那一段）：用户看着输入框里有的，发过去的就是这些。
        edit.finishComposing()
        val text = edit.text?.toString().orEmpty()
        val result = if (enter) compose.enter(text) else compose.send(text)
        val count = text.codePointCount(0, text.length)
        DebugHooks.trace { "compose ${if (enter) "enter" else "send"}: $count code points (${if (compose.kind == ComposeBox.Kind.PASSWORD) "password" else "text"}) -> $result" }
        when (result) {
            ComposeBox.Result.SENT -> {
                // 这里不调 restartInput()，也不走 setText：两个都会让系统停掉输入法手里那一轮输入，紧接着到的那一步输入就丢了
                // （2026-12-24 模拟器上回放 v10：按了动作键之后马上又上屏的两个字没有进输入框）。输入法从光标和组字区的变化
                // （上面 finishComposing 已经把组字定稿，这里文字清空）知道这段文字结束了，下一次输入从头开始。
                // 清空的做法见 setComposeText。
                setComposeText("")
                // 设置里开了「发送后收起键盘」才收（默认关着：键盘一直开着，接着输入下一句）。收的时候输入框跟着没了。
                if (settings.sendHidesIme) controller?.autoIme?.closeBox()
            }

            ComposeBox.Result.EMPTY -> Unit
            ComposeBox.Result.BLOCKED -> toast(getString(R.string.compose_notice_blocked))
        }
    }

    /**
     * 输入法的动作键（清单里写的是「发送」）：和「发送」按钮一样。[event] 为 null、带着「这是动作」的标记，或者动作号
     * 不是「没有动作」，都算动作键。带着普通按键事件的回车不在这里处理：外接键盘的键在交给输入法之前已经发给电脑了，
     * 输入法用按键事件发的回车走 [onComposeImeKey]。
     */
    private fun onComposeEditorAction(actionId: Int, event: KeyEvent?): Boolean {
        DebugHooks.trace { "compose: editor action id=$actionId key=${event?.keyCode ?: -1}" }
        val isAction = event == null || actionId != EditorInfo.IME_NULL || (event.flags and KeyEvent.FLAG_EDITOR_ACTION) != 0
        if (!isAction) return false
        // 组字确认不算「发送」（故事 G）：组字还在、或刚结束 150 毫秒内输入法转发来的动作都拦。物理键（event 非空、不带
        // 动作标记、设备号也不是虚拟键盘）到不了这里，照旧。「是不是输入法来的」认一样就行：有的输入法自己 new 事件
        // 再 sendKeyEvent，不带 FLAG_SOFT_KEYBOARD，但设备号仍是虚拟键盘（见 ImeEnterGuard 的说明）。
        val fromIme = event == null ||
            (event.flags and (KeyEvent.FLAG_EDITOR_ACTION or KeyEvent.FLAG_SOFT_KEYBOARD)) != 0 ||
            event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
        if (fromIme && composeImeTracker.shouldBlockImeEnter()) {
            DebugHooks.trace { "compose: editor action during/near composition -> blocked" }
            return true
        }
        sendFromCompose(enter = false)
        return true
    }

    /**
     * 输入法用按键事件发来的键（有的输入法这样发退格、方向键、回车）。不交给 [dispatchKeyEvent]——那条路把按键发给电脑
     * ——直接交给输入框自己：退格、方向键、Home / End 改的都是输入框里的文字和光标。
     *
     * 例外是外接键盘的键。按说不会有：输入框有焦点时物理键盘的键在交给输入法之前就已经发给电脑了
     * （[ComposeEditText.onKeyPreIme]）。留着这一条是防别的路径：事件上带着物理键盘的设备号就不是输入法自己的软键
     * （软键都按「虚拟键盘」[KeyCharacterMap.VIRTUAL_KEYBOARD] 建），照旧发给电脑，不留在输入框里。
     *
     * 回车键：输入框是单行的，输入法发来的回车就是「发送」（带着「这是动作」标记的、不带的都是）。要在电脑上按一下回车，
     * 用这一行右边那个小一号的「回车」键。
     */
    private fun onComposeImeKey(event: KeyEvent) {
        if (event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) {
            DebugHooks.trace { "compose: key code=${event.keyCode} handed over from a hardware keyboard -> the computer" }
            handleKeyEvent(event)
            return
        }
        if (event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) {
            binding.composeEdit.dispatchImeKey(event)
            return
        }
        if (event.action != KeyEvent.ACTION_DOWN) return
        // 输入法发来的回车先过组字守卫（故事 G）：到这里的都是虚拟键盘（软输入法）来源，见上面的 deviceId 分流。
        if (composeImeTracker.shouldBlockImeEnter()) {
            DebugHooks.trace { "compose: ime enter during/near composition -> blocked" }
            return
        }
        DebugHooks.trace { "compose: enter key from the ime -> send" }
        sendFromCompose(enter = false)
    }

    /**
     * 没发的文字交还给用户（电脑关上了配对闸门：暂停了控制、连接断开，见 [ComposeBox.handoff]；0.2.4 起离开界面不再交还，
     * 草稿留在内存里）：提示，
     * 并且把不是密码的复制到手机剪贴板。密码不进剪贴板，只提示。
     */
    private fun composeUnsent(unsent: ComposeBox.Unsent) {
        // 交还过的草稿清空了，输入框跟着换成草稿现在的样子。
        if (controller != null) syncComposeText()
        val secret = unsent.kind == ComposeBox.Kind.PASSWORD
        val copied = !secret && copyToClipboard(unsent.text)
        val count = unsent.text.codePointCount(0, unsent.text.length)
        DebugHooks.trace { "compose: ${count} code points not sent (${unsent.reason}, ${unsent.kind}, copied=$copied)" }
        toast(getString(if (copied) R.string.ime_notice_unsent else R.string.ime_notice_unsent_plain, count))
    }

    private fun copyToClipboard(text: String): Boolean {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("Pixie", text))
            true
        } catch (e: Exception) {
            // 有的系统上后台应用不能写剪贴板：提示里就不说「已复制」。
            false
        }
    }

    private fun restartComposeInput() {
        val edit = binding.composeEdit
        if (!edit.hasFocus() || !edit.isAttachedToWindow) return
        getSystemService(InputMethodManager::class.java)?.restartInput(edit)
    }

    /**
     * 输入框贴着底边：输入法弹出、收起的动画过程中每一帧按输入法此刻盖住的高度（[ime]）把它抬到输入法上面、紧挨着键盘。
     * 输入法收着的时候输入框也不压在导航栏那一条上（[navigation] 是系统报给窗口的导航栏边衬的高度，见 core 的 BottomBars）：
     * 按系统的摆法，可操作的内容不压在导航栏上。
     * 它是画面容器的兄弟，不是它的子布局：挪它不会让画面重新布局。控制面板（开着的话）也让开同样这么多。
     */
    internal fun placeBottomBars(ime: Int, navigation: Int) {
        val bottom = BottomBars.boxMargin(ime, navigation)
        val bar = binding.composeBar.layoutParams as FrameLayout.LayoutParams
        if (bar.bottomMargin != bottom) {
            bar.bottomMargin = bottom
            binding.composeBar.layoutParams = bar
        }
        layoutPanel()
    }

    /**
     * 有焦点的视图（输入框，或者输入框关掉之后的画面）在按键交给输入法之前先处理外接物理键盘的键，见 [beforeImeHardwareKey]。
     * 返回 true 表示这个键已经发给电脑。
     */
    private fun hardwareKeyBeforeIme(event: KeyEvent): Boolean =
        handleKeyEvent(event).also { sent -> if (sent) refreshModifierButtons() }

    // ================================================================== debug 构建的测试钩子
    //
    // adb 只能注入单点触摸。debug 构建的 DebugHooks 通过下面几个入口注入双指手势和输入法文字，
    // 用来验证 adb shell input 做不到的手势（见 debug 包）。都只能在主线程调用。

    /** 把一个触摸事件直接交给触摸层，坐标是触摸层里的像素。 */
    internal fun debugTouchEvent(event: MotionEvent) {
        event.offsetLocation(binding.touchLayer.left.toFloat() - binding.videoContainer.left, binding.touchLayer.top.toFloat() - binding.videoContainer.top)
        binding.touchLayer.dispatchTouchEvent(event)
    }

    /** 画面上归一化坐标 (0..1) 对应的触摸层坐标；画面还没出来时为 null。放大之后点不到画面之外的位置。 */
    internal fun debugVideoPoint(nx: Float, ny: Float): PointF? {
        val frame = controller?.mapper?.frame ?: return null
        if (frame.isEmpty) return null
        return PointF(
            binding.videoContainer.left + frame.left + nx * frame.width,
            binding.videoContainer.top + frame.top + ny * frame.height,
        )
    }

    /**
     * 画面看得见的那部分（[CoordinateMapper.visible]）对应的屏幕坐标：cx、cy 是这块区域里的比例 (0..1)。
     * 调试钩子用它把触摸落在屏幕上看得见的位置，放大之后也能用。画面还没出来时为 null。
     */
    internal fun debugVisiblePoint(cx: Float, cy: Float): PointF? {
        val visible = controller?.mapper?.visible ?: return null
        if (visible.isEmpty) return null
        return PointF(
            binding.videoContainer.left + visible.left + cx * visible.width,
            binding.videoContainer.top + visible.top + cy * visible.height,
        )
    }

    /**
     * 画面缩放和平移的状态，一行文字（调试钩子写进日志，联调脚本从 logcat 里读）。矩形写成
     * `[左,上,右,下]`，单位像素：base / frame / visible / layout 是容器坐标，screen 是看得见的那块画面的屏幕坐标。
     */
    internal fun debugViewport(): String {
        val c = controller ?: return "viewport none"
        val mapper = c.mapper
        val vp = mapper.viewport
        val gestures = c.pipeline.gestures
        fun n(v: Float) = String.format(java.util.Locale.US, "%.1f", v)
        fun rect(r: com.p2pscreen.core.geometry.PixelRect) = "[${n(r.left)},${n(r.top)},${n(r.right)},${n(r.bottom)}]"
        val visible = mapper.visible
        val screen = com.p2pscreen.core.geometry.PixelRect(
            binding.videoContainer.left + visible.left,
            binding.videoContainer.top + visible.top,
            binding.videoContainer.left + visible.right,
            binding.videoContainer.top + visible.bottom,
        )
        val cursor = mapper.pixels(gestures.cursor)
        return "viewport zoom=${String.format(java.util.Locale.US, "%.3f", vp.zoom)} pan=${n(vp.panX)},${n(vp.panY)} " +
            "targetZoom=${n(vp.targetZoom)} animating=${vp.isAnimating} lastZoom=${n(gestures.lastZoom)} " +
            "base=${rect(vp.base)} frame=${rect(mapper.frame)} visible=${rect(visible)} screen=${rect(screen)} " +
            "layout=${rect(mapper.layoutFrame)} layoutScale=${n(mapper.layoutScale)} " +
            "container=${binding.videoContainer.width}x${binding.videoContainer.height} " +
            "renderer=${binding.renderer.width}x${binding.renderer.height} " +
            "scale=${String.format(java.util.Locale.US, "%.4f", binding.renderer.scaleX)}," +
            "${String.format(java.util.Locale.US, "%.4f", binding.renderer.scaleY)} " +
            "at=${binding.renderer.left},${binding.renderer.top} " +
            "cursor=${n(cursor.x)},${n(cursor.y)} " +
            "cursorNorm=${String.format(java.util.Locale.US, "%.3f", gestures.cursor.x)}," +
            "${String.format(java.util.Locale.US, "%.3f", gestures.cursor.y)} " +
            "fitMode=${mapper.fitMode} video=${mapper.video.displayWidth}x${mapper.video.displayHeight}"
    }

    /** 回到适应屏幕，和倍数指示条上的按钮一样（调试钩子用）。 */
    internal fun debugFit() = fitToScreen()

    /** 忘掉上一次放大到的倍数，回到「第一次用 2 倍」（调试钩子用）。 */
    internal fun debugForgetZoom() {
        settings.lastZoom = AppSettings.DEFAULT_ZOOM
        controller?.pipeline?.gestures?.lastZoom = settings.lastZoom
    }

    /**
     * 模拟输入法对输入连接的调用：[action] 是 commit / compose / finish / backspace。
     * 作用在输入框此刻接着的那个输入连接上（输入框开着、输入法弹着的时候才有），和真的输入法走同一条路。
     */
    internal fun debugIme(action: String, text: String): Boolean {
        val connection = binding.composeEdit.activeConnection ?: return false
        when (action) {
            "commit" -> connection.commitText(text, 1)
            "compose" -> connection.setComposingText(text, 1)
            "finish" -> connection.finishComposingText()
            "backspace" -> connection.deleteSurroundingText(1, 0)
            else -> return false
        }
        return true
    }

    /**
     * 把一个按键事件送到按键派发的第一步（pre-IME）：窗口的根视图交给焦点所在的视图，输入框有焦点时就是输入框的
     * `onKeyPreIme`——物理键盘的键在这里就发给电脑（见 setupComposeBox）。调试钩子 `cmd preime` 用。返回这个键有没有被接下。
     */
    internal fun debugPreIme(event: KeyEvent): Boolean = window.decorView.dispatchKeyEventPreIme(event)

    /** 把输入框清空，不给电脑发任何东西（调试钩子 `ime action=reset`：回放一段一段的脚本时用）。输入框开着才做。 */
    internal fun debugComposeReset() {
        controller?.pipeline?.compose?.edit("")
        setComposeText("")
        // 和发送之后一样，让输入法从头开始。
        restartComposeInput()
    }

    /**
     * 控制界面上各个浮层此刻的状态，一行文字（调试钩子 `cmd ui` 写进日志，联调脚本从 logcat 里读）。输入框里的文字不写，
     * 只写长度。矩形写成 `[左,上,右,下]`，是窗口里的像素；藏着的是 hidden。一个量只写一次（脚本按键名解析）。
     */
    internal fun debugUi(): String {
        // left / top 是相对上一层的：一路加到根视图，写的是根视图（窗口）里的像素。面板里的视图隔着两层，只写自己的 left / top
        // 量出来的位置是错的（0.2.4 第一次在模拟器上核对时面板写着在画面中间，其实在底部）。
        fun rect(view: View): String {
            var left = view.left
            var top = view.top
            var parent = view.parent
            while (parent is View && parent !== binding.root) {
                left += parent.left - parent.scrollX
                top += parent.top - parent.scrollY
                parent = parent.parent
            }
            return "[$left,$top,${left + view.width},${top + view.height}]"
        }
        fun shown(view: View) = view.visibility == View.VISIBLE && view.isAttachedToWindow
        val box = binding.composeBar
        fun rectOr(view: View, name: String) = if (shown(view)) "$name=${rect(view)}" else "$name=hidden"
        return "ui root=${binding.root.width}x${binding.root.height} " +
            "orientation=${if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"} " +
            "phase=${state.phase} input=${state.inputEnabled} ime=$imeVisible " +
            "${rectOr(box, "box")} boxText=${binding.composeEdit.text?.length ?: 0} boxFocused=${binding.composeEdit.hasFocus()} " +
            "panel=${if (panelOpen) "open" else "closed"} page=${if (panelPage == 0) "keys" else "shortcuts"} " +
            "columns=$appliedColumns scrimClickable=${binding.panelScrim.isClickable} panelAnchor=${rect(binding.panelAnchor)} panelSheet=${rect(binding.panelSheet)} " +
            "${rectOr(binding.panelScrim, "scrim")} " +
            "${rectOr(binding.videoContainer, "video")} " +
            "${rectOr(binding.panelHandle, "handle")} " +
            String.format(java.util.Locale.US, "handlePos=%.3f,%.3f", settings.handleX, settings.handleY) + " " +
            "chip=${if (shown(binding.statusChip)) "shown" else "hidden"} " +
            "zoom=${if (shown(binding.zoomBar)) "shown" else "hidden"}"
    }

    /** 把一个触摸事件从根视图的派发开始走一遍（真正走窗口的派发：按钮、输入框、入口都点得到）。调试钩子 `cmd uitap` 用。 */
    internal fun debugUiTouch(event: MotionEvent) {
        binding.root.dispatchTouchEvent(event)
    }

    /** 把入口挪到窗口里的比例位置 (nx, ny)（调试钩子 `cmd handle` 用）：和用户拖着挪走是同一条路（记进设置）。 */
    internal fun debugHandle(nx: Float, ny: Float) {
        settings.handleX = nx.coerceIn(0f, 1f)
        settings.handleY = ny.coerceIn(0f, 1f)
        placeHandle()
    }

    // ================================================================== 配对

    private fun showPairingDialog() {
        val context = this
        val padding = dpInt(24f)
        val box = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
        }
        val message = android.widget.TextView(context).apply {
            // 二维码里的令牌已经失效时，说明为什么要改输配对码（协议第 6 节：bad-token 要提示重新扫码）。
            text = getString(
                if (controller?.state?.value?.tokenStale == true) {
                    R.string.remote_pair_code_message_stale
                } else {
                    R.string.remote_pair_code_message
                },
            )
        }
        val layout = TextInputLayout(context).apply {
            hint = context.getString(R.string.remote_pair_code_hint)
            setPadding(0, dpInt(12f), 0, 0)
        }
        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitPairingCode()
                    true
                } else {
                    false
                }
            }
            doAfterTextChanged { editable ->
                // 改过输入之后，上一轮的错误提示就不一定还成立：凑够合法的 6 位就先清掉。
                if (PairingCode.normalize(editable?.toString()?.trim().orEmpty()) != null && pairingLayout?.error != null) {
                    pairingLayout?.error = null
                }
            }
        }
        layout.addView(input)
        box.addView(message)
        box.addView(layout)
        val scroll = ScrollView(context).apply {
            addView(box)
            isFillViewport = false
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.remote_pair_code_title)
            .setView(scroll)
            .setPositiveButton(R.string.remote_pair_submit, null)
            .setNegativeButton(R.string.remote_pair_later, null)
            .setOnCancelListener { pairingDeclined = true }
            .create()
        pairingLayout = layout
        pairingInput = input
        pairingDialog = dialog
        dialog.setOnDismissListener {
            if (pairingDialog === dialog) {
                pairingDialog = null
                pairingLayout = null
                pairingInput = null
            }
        }
        // 对话框里的输入框会抢走输入框的焦点；关闭后焦点回来时输入法可能自己弹出来，先交出去。
        if (binding.composeEdit.hasFocus()) binding.composeEdit.clearFocus()
        dialog.show()
        // 自己接管按钮，配对码不对时对话框不关闭。
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submitPairingCode() }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            pairingDeclined = true
            dialog.dismiss()
        }
        // 之前在这条连接上失败过（用户选过「稍后」又回来）：把上一次的结果和剩余次数接着显示出来。
        refreshPairError()
        input.requestFocus()
        input.setSelection(input.text?.length ?: 0)
    }

    private fun submitPairingCode() {
        val c = controller ?: return
        val raw = pairingInput?.text?.toString()?.trim().orEmpty()
        val code = PairingCode.normalize(raw)
        if (code == null) {
            pairingLayout?.error = getString(R.string.remote_pair_code_empty)
            return
        }
        // 宿主暂停接受配对码期间（协议第 6 节）不把配对码发出去：先告诉用户还要等多久。
        // 重新扫描带令牌的二维码不受影响，所以这里也提一句。
        c.pairingCooldown(PairMethod.CODE)?.let {
            pairingLayout?.error = SessionTexts.cooldown(this, it, c.target)
            return
        }
        pairingLayout?.error = null
        c.pair(code)
    }

    /**
     * 按「宿主最近一次报告的原因 + 状态里的剩余次数」写配对码输入框下面的错误提示；没有失败过就清掉。
     * 输入框开着的时候改了输入，[doAfterTextChanged] 会先清掉提示，所以这里在每次状态变化时按最新的状态重画。
     */
    private fun refreshPairError() {
        val layout = pairingLayout ?: return
        val reason = controller?.pairError?.value
        layout.error = if (state.pairError != null) SessionTexts.pairError(this, reason, state.attemptsLeft) else null
    }

    /** [busy] 为 true：已经发出配对请求，等宿主回应，期间不允许重复提交。 */
    private fun setPairingBusy(busy: Boolean) {
        if (pairingBusy == busy) return
        pairingBusy = busy
        val dialog = pairingDialog ?: return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !busy
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !busy
        pairingInput?.isEnabled = !busy
        pairingLayout?.helperText = if (busy) getString(R.string.remote_pairing) else null
    }

    private fun dismissPairingDialog() {
        pairingBusy = false
        pairingDialog?.dismiss()
        pairingDialog = null
        pairingLayout = null
        pairingInput = null
    }

    // ------------------------------------------------------------------ 结束

    private fun showEndDialog(s: SessionState) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.remote_disconnected_title)
            .setMessage(SessionTexts.endReason(this, s))
            .setPositiveButton(R.string.remote_reconnect) { _, _ -> reconnect() }
            .setNegativeButton(R.string.remote_close) { _, _ -> closeAfterEnd() }
            .setOnCancelListener { closeAfterEnd() }
            .create()
        endDialog = dialog
        dialog.setOnDismissListener {
            stopCooldownCountdown(dialog)
            if (endDialog === dialog) endDialog = null
        }
        dialog.show()
        startCooldownCountdown(dialog)
    }

    /**
     * 协议第 6 节：配对被宿主拒绝之后要等一段时间才能再连——这一条连接上失败 5 次至少等 30 秒，
     * 宿主暂停接受配对码（pair-locked）至少 5 分钟。这段时间里「重新连接」不可点，按钮上显示还要等多久
     * （按实际经过的时间算，界面转屏重建也不会从头再数）。pair-locked 只挡配对码：带令牌的地址不受影响。
     * 现在不在冷却里时什么都不做。
     */
    private fun startCooldownCountdown(dialog: AlertDialog) {
        val target = controller?.target ?: return
        val method = SessionManager.pairingMethodOf(target)
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val view = dialog.window?.decorView ?: return
        val ticker = object : Runnable {
            override fun run() {
                if (endDialog !== dialog) return
                val cooldown = SessionManager.pairingCooldown(target, method)
                if (cooldown == null) {
                    cooldownTicker = null
                    button.isEnabled = true
                    button.setText(R.string.remote_reconnect)
                    return
                }
                button.isEnabled = false
                button.text = getString(R.string.remote_reconnect_cooldown, SessionTexts.waitText(this@RemoteActivity, cooldown.remainingMs))
                // 剩余不到一分钟时按秒显示，要勤刷新；按分钟显示时不用。
                view.postDelayed(this, if (cooldown.remainingMs < 60_000L) 250L else 5_000L)
            }
        }
        cooldownTicker = ticker
        ticker.run()
    }

    private fun stopCooldownCountdown(dialog: AlertDialog) {
        val ticker = cooldownTicker ?: return
        cooldownTicker = null
        dialog.window?.decorView?.removeCallbacks(ticker)
    }

    private fun dismissEndDialog() {
        endDialog?.dismiss()
        endDialog = null
    }

    private fun reconnect() {
        val c = controller ?: return
        val code = c.verifiedPairingCode
        // 用户可能刚在电脑上重置了配对码：连接页输入框里没有，所以只沿用这次运行里验证过的。
        when (val refused = SessionManager.connect(this, c.target, code, c.linkFactory)) {
            null -> Unit
            SessionManager.Refused.Busy -> toast(getString(R.string.remote_refused_busy))
            is SessionManager.Refused.CoolingDown -> toast(SessionTexts.cooldown(this, refused.cooldown, c.target))
        }
    }

    private fun closeAfterEnd() {
        SessionManager.clearFinished()
        finish()
    }

    // ================================================================== 剪贴板

    private fun sendClipboard() {
        val c = controller ?: return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            ?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) return toast(getString(R.string.remote_clipboard_empty))
        if (text == lastReceivedClipboard) return toast(getString(R.string.remote_clipboard_echo))
        c.sendClipboard(text)
        toast(getString(R.string.remote_clipboard_sent, text.length))
    }

    private fun onClipboardFromHost(text: String) {
        // 协议 9.1：收到后写入本机剪贴板，并记住它，避免再原样发回去。
        lastReceivedClipboard = text
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Pixie", text))
    }

    // ================================================================== 窗口

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            // 顶部：状态栏（滑出来的时候）和刘海；左右：横屏时刘海占的那几条。入口、提示条、面板都让开它们。
            val safe = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            topInset = safe.top
            cutoutLeft = safe.left
            cutoutRight = safe.right
            binding.statusChip.updateLayoutParams<FrameLayout.LayoutParams> { topMargin = dpInt(12f) + topInset }
            // 输入法弹出时画面不动，输入框抬到输入法上面（见 AutoImeUi；Android 11 及以上）。
            // 放大之后看着的位置不动（键盘只是盖住画面的下部），倍数也不变；收起键盘同样什么都不动。
            // 先把边衬交给 AutoImeUi（它记下导航栏、输入法的高度），入口和面板按这些数摆。
            val ui = autoImeUi
            if (ui != null) {
                imeVisible = ui.onInsets(insets)
                controller?.autoIme?.onImeVisible(imeVisible)
            }
            placeHandle()
            layoutPanel()
            insets
        }
    }

    private fun applyImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.getInsetsController(window, binding.root).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    private fun applyOrientation() {
        requestedOrientation = if (settings.orientation == OrientationMode.LANDSCAPE) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 横竖屏切换：画面矩形、入口和控制面板的位置由根视图的布局监听器重新算（applyFrame、placeHandle、layoutPanel）；
        // 手势参数与密度无关，不需要改。
        binding.root.post { applyFrame() }
    }

    companion object {
        private const val DOUBLE_BACK_MS = 2000L
        private const val CHIP_LINGER_MS = 2500L

        /** 电脑暂停了控制之后，提示显示这么久（碰一下画面再说一遍）。 */
        private const val PAUSED_LINGER_MS = 3000L

        /** 放大之后，倍数提示在最后一次操作之后显示这么久。 */
        private const val ZOOM_BAR_LINGER_MS = 3000L

        /** 倍数提示离顶部的距离（顶部正中、提示条的下面一行，状态栏的高度另算）。 */
        private const val ZOOM_BAR_TOP_DP = 56f

        /** 控制面板里一个按键的高度。面板能占的高度不够放下整页时压矮，但不矮过 PANEL_KEY_MIN_DP。 */
        private const val PANEL_KEY_DP = 44f
        private const val PANEL_KEY_MIN_DP = 30f

        /** 面板里行与行、键与键之间的空隙。 */
        private const val PANEL_KEY_GAP_DP = 4f

        /** 面板里按键之外的部分（顶上一行、可能有的状态一行、内边距）大约占的高度：算按键能有多高时扣掉。 */
        private const val PANEL_FIXED_DP = 84f

        /**
         * 0.2.5 面板的宽度（[PanelSheet.split] 的 maxWidth，竖屏横屏都是贴着右沿的一条）：
         * 竖屏是刚好放得下两列按键的窄条（「锁定左键」四个字一行放下，不省略），横屏沿 0.2.4 最多这么宽；
         * 不管哪种，画面至少还留 [PANEL_MIN_VISIBLE_DP]。
         */
        private const val PANEL_STRIP_WIDTH_DP = 180f
        private const val PANEL_MAX_WIDTH_DP = 480f
        private const val PANEL_MIN_VISIBLE_DP = 160f

        /** 面板一条里一行最多摆几个键，以及按多宽算「宽条」（竖屏窄条两列，横屏宽条照 0.2.4 最多六列）。 */
        private const val PANEL_COLUMNS_STRIP = 2
        private const val PANEL_COLUMNS_WIDE = 6
        private const val PANEL_COLUMNS_WIDE_MIN_DP = 380f

        /**
         * 一行按键按一行最多 [columns] 个顺次切开（顺序不动；行比 [columns] 短就整行放进去）。
         * 纯函数：摆面板用（[layoutPanelKeys]），单元测试直接测它。
         */
        internal fun <T> chunkRow(row: List<T>, columns: Int): List<List<T>> {
            require(columns >= 1) { "columns 必须 ≥ 1" }
            if (row.isEmpty()) return emptyList()
            if (row.size <= columns) return listOf(row)
            val out = ArrayList<List<T>>((row.size + columns - 1) / columns)
            for (i in row.indices step columns) out += row.subList(i, minOf(i + columns, row.size))
            return out
        }

        /** 输入框那一行里「回车」键的高度和字号：比「发送」小一号。 */
        private const val COMPOSE_ENTER_DP = 30f
        private const val COMPOSE_ENTER_SP = 12f

        /** 输入框的输入类型：单行文字、句首自动大写。单行：输入法发来的回车就是「发送」。 */
        private val COMPOSE_TEXT_INPUT_TYPE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES

        /** 电脑上是密码框时输入框的输入类型：单行、密码、不要建议用词（和 0.2.2 的输入法接入点一样）。 */
        private val COMPOSE_PASSWORD_INPUT_TYPE =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

        /**
         * 菜单项的 id。主菜单和各个子菜单的项共用一个 id 空间（点击回调里只拿得到 item），
         * 所以每个项都要有独一无二的 id：主菜单用 1–19，子菜单每组 20 个，从 100 起分组。
         */
        private const val MENU_TOUCH_MODE = 1
        private const val MENU_SEND_CLIPBOARD = 2
        private const val MENU_LOCK_LANDSCAPE = 3
        private const val MENU_SETTINGS = 4
        private const val MENU_DISCONNECT = 5
        private const val MENU_FIT_GROUP = 10
        private const val MENU_QUALITY_GROUP = 11
        private const val MENU_DISPLAY_GROUP = 12
        private const val MENU_FIT_FIRST = 100
        private const val MENU_QUALITY_FIRST = 120
        private const val MENU_DISPLAY_FIRST = 140
    }
}

/**
 * 没有控制界面的时候没发的文字交还了（界面走了之后会话才结束：电脑那头断开、超时）：没有地方显示提示，
 * 把不是密码的复制到手机剪贴板并提示一声，别悄悄丢了（可能从会话线程上过来）。
 */
private fun unsentWithoutScreen(unsent: ComposeBox.Unsent) {
    if (unsent.kind == ComposeBox.Kind.PASSWORD) return
    Handler(Looper.getMainLooper()).post {
        val app = App.instance
        val count = unsent.text.codePointCount(0, unsent.text.length)
        val copied = try {
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Pixie", unsent.text))
            true
        } catch (e: Exception) {
            // 有的系统上后台应用不能写剪贴板：提示里就不说「已复制」。
            false
        }
        Toast.makeText(app, app.getString(if (copied) R.string.ime_notice_unsent else R.string.ime_notice_unsent_plain, count), Toast.LENGTH_SHORT).show()
    }
}
