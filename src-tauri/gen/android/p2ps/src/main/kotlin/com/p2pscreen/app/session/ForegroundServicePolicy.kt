package com.p2pscreen.app.session

import com.p2pscreen.core.protocol.SessionPhase

/**
 * 前台服务在各个时机该做什么。纯逻辑，不依赖 Android，方便测试。
 *
 * 规则只有一条：用 `startForegroundService()` 发起的启动，服务必须先调用 `startForeground()`，之后才能做别的。
 * 还没调用就被停掉（`stopSelf()`）的话，系统会让整个应用崩溃
 * （`ForegroundServiceDidNotStartInTimeException`，不是等到超时，是停的那一刻就崩）。
 *
 * 会话有可能在服务进入前台之前就已经结束：比如信令服务一连上就拒绝，从点「连接」到会话结束不到 100 毫秒。
 * 这时两件事的先后是反的：会话状态先到（看到「已结束」时服务还没进入前台），启动命令后到。
 * 所以收到「已结束」而自己还没进入前台时不能停服务，等启动命令到了、进入前台之后再收尾。
 */
internal object ForegroundServicePolicy {
    /** 要做的事。 */
    enum class Step {
        /** 什么都不用做。 */
        NONE,

        /** 调用 `startForeground()`。 */
        PROMOTE,

        /** 先调用 `startForeground()`，然后马上撤掉常驻通知、停掉自己。 */
        PROMOTE_THEN_STOP,

        /** 撤掉常驻通知、停掉自己。 */
        STOP,

        /** 更新通知上的状态文字。 */
        UPDATE,
    }

    /** 会话是不是还在进行。已经结束、或者根本没有会话（[SessionPhase.IDLE]）时通知已经没有意义。 */
    fun sessionAlive(phase: SessionPhase): Boolean = phase != SessionPhase.ENDED && phase != SessionPhase.IDLE

    /**
     * 收到一条普通启动，也就是 [SessionManager.connect] 用 `startForegroundService()` 发起的那种。
     * [phase] 是此时会话的阶段，[isForeground] 是服务是否已经在前台。
     */
    fun onStart(isForeground: Boolean, phase: SessionPhase): Step = when {
        isForeground -> Step.NONE
        sessionAlive(phase) -> Step.PROMOTE
        else -> Step.PROMOTE_THEN_STOP
    }

    /** 会话状态变成了 [phase]。 */
    fun onState(isForeground: Boolean, phase: SessionPhase): Step = when {
        !sessionAlive(phase) -> if (isForeground) Step.STOP else Step.NONE
        isForeground -> Step.UPDATE
        else -> Step.NONE
    }
}
