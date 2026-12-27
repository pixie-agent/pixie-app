package com.p2pscreen.app.session

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.p2pscreen.app.App
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairLockoutGate
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SignalLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 当前会话的持有者。会话不属于任何一个 Activity：控制界面因为旋转、切后台被销毁重建时连接不断，
 * 前台服务（[RemoteSessionService]）负责让进程在后台存活。
 */
object SessionManager {
    private const val TAG = "P2PScreen-Session"

    /** [connect] 没有开始连接时的原因。 */
    sealed interface Refused {
        /** 已经有一个进行中的会话。 */
        data object Busy : Refused

        /** 配对的冷却还没结束（PROTOCOL.md 第 6 节），见 [pairingCooldown]。 */
        data class CoolingDown(val cooldown: PairCooldown) : Refused
    }

    private val currentEmitter = MutableStateFlow<SessionController?>(null)

    /**
     * 配对被宿主拒绝之后的冷却（PROTOCOL.md 第 6 节）。按电脑记，跨会话、跨进程有效：
     * `bye pair-lockout` 之后至少等 30 秒，`bye pair-locked` 之后配对码至少 5 分钟。
     * 冷却存进设置里，App 被系统回收或者重开之后剩下的时间接着算。
     */
    private val lockoutGate: PairLockoutGate = PairLockoutGate(
        now = SystemClock::elapsedRealtime,
        wallNow = System::currentTimeMillis,
        onChanged = { App.settings.savePairCooldowns(lockoutGate.snapshot()) },
    )

    init {
        lockoutGate.restore(App.settings.pairCooldowns())
    }

    /**
     * 现在用 [method] 配对 [target] 会不会被冷却挡住；不受影响时为 null。
     * 冷却只挡对应的配对方式：宿主暂停接受配对码（pair-locked）期间，带令牌的二维码仍然可以连。
     */
    fun pairingCooldown(target: ConnectTarget, method: PairMethod): PairCooldown? {
        lockoutGate.prune()
        return lockoutGate.cooldown(target, method)
    }

    /** 这条连接会用哪种方式配对：地址里有令牌就用令牌，否则要用户输入配对码。 */
    fun pairingMethodOf(target: ConnectTarget): PairMethod =
        if (target.token != null) PairMethod.TOKEN else PairMethod.CODE

    /** 当前（或刚刚结束、等待界面展示原因的）会话。 */
    val current: StateFlow<SessionController?> = currentEmitter

    /**
     * 发起一次新的连接。[pairingCode] 是用户在连接页预先填好的配对码（可以不填，之后再输入）。
     *
     * @return null 表示已经开始连接；否则是没有连接的原因（已有会话在进行，或者配对的冷却还没结束）
     */
    fun connect(
        context: Context,
        target: ConnectTarget,
        pairingCode: String? = null,
        linkFactory: ((SignalLink.Listener) -> SignalLink)? = null,
    ): Refused? {
        val existing = currentEmitter.value
        if (existing != null && existing.state.value.phase != SessionPhase.ENDED) {
            Log.w(TAG, "a session is already running")
            return Refused.Busy
        }
        // 协议第 6 节：被宿主拒绝配对之后要等一段时间再试。用户等不及也不连，界面显示还要等多久。
        pairingCooldown(target, pairingMethodOf(target))?.let { cooldown ->
            Log.i(TAG, "pairing cooldown (${cooldown.kind}): ${cooldown.remainingMs} ms left, not connecting")
            return Refused.CoolingDown(cooldown)
        }
        existing?.dispose()
        val controller = SessionController(
            context.applicationContext,
            target,
            App.settings,
            SessionController.defaultClientTag,
            linkFactory,
            pairingCode,
            lockoutGate = lockoutGate,
        )
        currentEmitter.value = controller
        controller.start()
        try {
            ContextCompat.startForegroundService(context, Intent(context, RemoteSessionService::class.java))
        } catch (e: Exception) {
            // Android 12+ 不允许应用在后台时启动前台服务。连接本身不依赖它，只是切后台后更容易被回收。
            Log.w(TAG, "cannot start the foreground service", e)
        }
        return null
    }

    /** 用户主动断开。 */
    fun disconnect() {
        currentEmitter.value?.disconnect()
    }

    /** 界面已经展示完结束原因，丢掉这个会话。 */
    fun clearFinished() {
        val controller = currentEmitter.value ?: return
        if (controller.state.value.phase == SessionPhase.ENDED) {
            controller.dispose()
            currentEmitter.value = null
        }
    }

    /** 会话还在进行（连接中、已配对或正在重连）。 */
    fun isActive(): Boolean {
        val phase = currentEmitter.value?.state?.value?.phase ?: return false
        return phase != SessionPhase.ENDED && phase != SessionPhase.IDLE
    }
}
