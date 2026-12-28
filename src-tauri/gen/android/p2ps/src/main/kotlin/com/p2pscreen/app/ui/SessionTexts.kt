package com.p2pscreen.app.ui

import android.content.Context
import com.p2pscreen.app.R
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.ConnectTargetException
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairCooldownKind
import com.p2pscreen.core.protocol.PairStage
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionReducer
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.VideoInfo
import com.p2pscreen.core.protocol.WireText

/**
 * 把会话状态翻译成给用户看的文案（i18n：全部走资源，zh 基底 + values-en/values-ja）。
 *
 * 取文案的最小接口是 [Strings]（生产环境用 [of] 包住 Context）；单元测试给桩（JVM 上没有 Android 资源）。
 * 每个 fun 都有一个 Context 重载（界面层用）和一个 [Strings] 核心（测试用）。
 */
object SessionTexts {
    /** 会话结束原因的附加说明里由信令握手失败带回来的 HTTP 状态码。 */
    private val HTTP_STATUS = Regex("^http-(\\d{3})$")

    /** 取文案的最小接口：生产环境用 [of] 包住 Context；单元测试给桩（JVM 上没有 Android 资源）。 */
    interface Strings {
        fun plain(id: Int): String
        fun fmt(id: Int, vararg args: Any?): String
    }

    /** 生产环境实现：直接走 Android 资源。 */
    fun of(context: Context): Strings = object : Strings {
        override fun plain(id: Int): String = context.getString(id)
        override fun fmt(id: Int, vararg args: Any?): String = context.getString(id, *args)
    }

    private fun r(context: Context): Strings = of(context)

    /** 用户需要输入配对码时状态条上的提示。 */
    fun needPairCode(context: Context): String = needPairCode(r(context))

    fun needPairCode(r: Strings): String = r.plain(R.string.session_need_pair_code)

    /** 上一次配对被拒但凭据还在（`pair-failed rate-limited`）时状态条上的提示：点一下就重试。 */
    fun retryPairing(context: Context): String = retryPairing(r(context))

    fun retryPairing(r: Strings): String = r.plain(R.string.session_retry_pairing)

    /** 电脑端暂停接受配对码期间不受影响的办法：扫电脑上当前的二维码（局域网的二维码带配对令牌）。 */
    fun qrBypassHint(context: Context): String = qrBypassHint(r(context))

    fun qrBypassHint(r: Strings): String = r.plain(R.string.session_qr_bypass_hint)

    /** 连接过程中各阶段的提示；空串表示不需要显示。 */
    fun progress(context: Context, state: SessionState): String = progress(r(context), state)

    fun progress(r: Strings, state: SessionState): String = when (state.phase) {
        SessionPhase.IDLE, SessionPhase.PAIRED, SessionPhase.ENDED -> ""
        SessionPhase.CONNECTING -> r.plain(R.string.session_progress_connecting)
        SessionPhase.NEGOTIATING -> r.plain(R.string.session_progress_negotiating)
        SessionPhase.AWAITING_PAIR -> when {
            // rate-limited 不算配对失败，手里的凭据也还能用：点状态条重试（见 SessionController.canRetryPairing）。
            state.pairError == "rate-limited" -> retryPairing(r)
            state.pairError == "bad-token" -> r.plain(R.string.session_progress_bad_token)
            state.pairFailures > 0 -> r.plain(R.string.session_progress_pair_wrong)
            else -> r.plain(R.string.session_progress_wait_pair)
        }

        SessionPhase.PAIRING ->
            // 两个阶段分开说：发完自己的证明之后，是在等电脑证明它是这台电脑。
            if (state.pairing?.stage == PairStage.CONFIRMED) r.plain(R.string.session_progress_confirming)
            else r.plain(R.string.session_progress_pairing)

        SessionPhase.PAUSED -> r.plain(R.string.remote_paused)
        SessionPhase.RECONNECTING -> r.fmt(R.string.session_progress_reconnecting, state.reconnectAttempt)
    }

    /**
     * 电脑端的权限/采集提示（控制界面状态条上的常驻文案，按 code 认；见 SessionController.hostNotices）。
     * 多条同时活着时优先说「看不到画面」的那条：状态条只有一行。
     */
    fun hostNotice(context: Context, codes: Set<String>): String = hostNotice(r(context), codes)

    fun hostNotice(r: Strings, codes: Set<String>): String = when {
        "no-screen-permission" in codes -> r.plain(R.string.host_notice_no_screen_permission)
        "screen-unavailable" in codes -> r.plain(R.string.host_notice_screen_unavailable)
        "no-accessibility" in codes -> r.plain(R.string.host_notice_no_accessibility)
        else -> ""
    }

    /**
     * 会话结束的原因。[fallback] 是没进入会话状态机之前的失败。
     * [EndCause.HOST_GONE] 配合 [SessionState.endDetail] 区分「等不到电脑」和「电脑中途离开」。
     * 自动重连之后仍然失败时，[SessionState.reconnectAttempt] 是已经试过的次数。
     */
    fun endReason(context: Context, state: SessionState, fallback: String? = null): String =
        endReason(r(context), state, fallback)

    fun endReason(r: Strings, state: SessionState, fallback: String? = null): String {
        val detail = state.endDetail
        val reason = when (state.endCause) {
            null -> fallback ?: r.plain(R.string.session_end_fallback)
            EndCause.USER -> r.plain(R.string.session_end_user)
            EndCause.HOST_SHUTDOWN -> r.plain(R.string.session_end_host_shutdown)
            EndCause.CONTROL_REVOKED -> r.plain(R.string.session_end_control_revoked)
            EndCause.TOO_MANY_DEVICES -> r.plain(R.string.session_end_too_many_devices)
            EndCause.PAIR_LOCKOUT -> r.plain(R.string.session_end_pair_lockout)
            EndCause.PAIR_LOCKED -> r.plain(R.string.session_end_pair_locked)
            EndCause.AUTH_FAILED -> r.plain(R.string.session_end_auth_failed)
            EndCause.UNSUPPORTED_VERSION -> r.plain(R.string.session_end_unsupported_version)
            EndCause.REPLACED -> r.plain(R.string.session_end_replaced)
            EndCause.HOST_NOT_READY -> r.plain(R.string.session_end_host_not_ready)
            EndCause.PAIR_TIMEOUT -> r.plain(R.string.session_end_pair_timeout)
            EndCause.NO_FINGERPRINT -> r.plain(R.string.session_end_no_fingerprint)
            EndCause.UNPAIRED_TIMEOUT -> r.plain(R.string.session_end_unpaired_timeout)
            EndCause.ICE_FAILED -> r.plain(R.string.session_end_ice_failed)
            EndCause.HOST_GONE -> when (detail) {
                "host-absent" -> r.plain(R.string.session_end_host_absent)
                "no-offer" -> r.plain(R.string.session_end_no_offer)
                else -> r.plain(R.string.session_end_host_gone)
            }

            EndCause.SIGNAL_REJECTED -> when (detail) {
                "unauthorized" -> r.plain(R.string.session_end_signal_unauthorized)
                "room-full" -> r.plain(R.string.session_end_signal_room_full)
                "bad-request" -> r.plain(R.string.session_end_signal_bad_request)
                "unavailable" -> r.plain(R.string.session_end_signal_unavailable)
                else -> r.fmt(
                    R.string.session_end_signal_rejected,
                    detail ?: r.plain(R.string.session_end_unknown_reason),
                )
            }

            // 握手阶段拿到的 HTTP 状态码（见 SessionDriver 的 onHandshakeRejected）：路径写错时能看出来。
            EndCause.SIGNAL_UNREACHABLE -> {
                val http = detail?.let { HTTP_STATUS.find(it) }?.groupValues?.get(1)
                if (http != null) r.fmt(R.string.session_end_signal_http, http)
                else r.plain(R.string.session_end_signal_unreachable)
            }
            EndCause.CONNECTION_LOST -> r.plain(R.string.session_end_connection_lost)
            EndCause.INTERNAL_ERROR -> r.plain(R.string.session_end_internal_error)
        }
        // 只有「值得自动重连」的原因才谈得上重连失败；用户自己断开、宿主主动结束的都不提。
        val retried = state.reconnectAttempt > 0 && SessionReducer.shouldAutoRetry(state.endCause)
        return if (retried) r.fmt(R.string.session_end_retried, state.reconnectAttempt, reason) else reason
    }

    /** 配对失败原因（宿主的 pair-failed.reason，协议 8.2）。 */
    fun pairError(context: Context, reason: String?, attemptsLeft: Int?): String =
        pairError(r(context), reason, attemptsLeft)

    fun pairError(r: Strings, reason: String?, attemptsLeft: Int?): String = when (reason) {
        "bad-token" -> r.plain(R.string.session_pair_error_bad_token)
        "rate-limited" -> r.plain(R.string.session_pair_error_rate_limited)
        "locked" -> r.plain(R.string.session_pair_error_locked)
        else -> if (attemptsLeft != null) r.fmt(R.string.session_pair_error_wrong_n, attemptsLeft)
        else r.plain(R.string.session_pair_error_wrong)
    }

    /** 还要等多久，给用户看：不满一分钟按秒向上取整，否则按分钟向上取整（59.999 秒算「1 分钟」，不写成「60 秒」）。 */
    fun waitText(context: Context, remainingMs: Long): String = waitText(r(context), remainingMs)

    fun waitText(r: Strings, remainingMs: Long): String {
        require(remainingMs > 0) { "remainingMs must be positive: $remainingMs" }
        val seconds = (remainingMs + 999) / 1_000
        return if (seconds < 60) r.fmt(R.string.session_wait_seconds, seconds)
        else r.fmt(R.string.session_wait_minutes, (seconds + 59) / 60)
    }

    /** 明文连接到主机名之前弹出的确认框的标题。 */
    fun cleartextHostnameTitle(context: Context): String = cleartextHostnameTitle(r(context))

    fun cleartextHostnameTitle(r: Strings): String = r.plain(R.string.session_cleartext_title)

    /**
     * 明文连接到主机名之前的确认（PROTOCOL.md 第 2 节：明文只用于局域网）。地址里是 IP 时能判断它在不在局域网里，
     * 是主机名时判断不了（局域网里也常用主机名，所以不直接拒绝），只能请用户自己确认。
     */
    fun cleartextHostnameWarning(context: Context, hostPort: String): String =
        cleartextHostnameWarning(r(context), hostPort)

    fun cleartextHostnameWarning(r: Strings, hostPort: String): String =
        r.fmt(R.string.session_cleartext_warning, WireText.clip(hostPort, 64))

    /**
     * 冷却期间不能连接、或者不能再用配对码时的说明（PROTOCOL.md 第 6 节）。
     * [target] 用来判断该不该提「扫码不受影响」：跨网络的二维码不带配对令牌，扫码一样只能用配对码。
     */
    fun cooldown(context: Context, cooldown: PairCooldown, target: ConnectTarget?): String =
        cooldown(r(context), cooldown, target)

    fun cooldown(r: Strings, cooldown: PairCooldown, target: ConnectTarget?): String =
        cooldownWithBypass(r, cooldown, if (target?.guest != null) null else qrBypassHint(r))

    /**
     * 同 [cooldown]，但由调用方说明电脑端暂停接受配对码期间还有什么办法不受影响（[bypassHint]，
     * 接在说明后面）；没有可提的办法时传 null。这个提示只在 `pair-locked` 的说明后面出现。
     */
    fun cooldownWithBypass(context: Context, cooldown: PairCooldown, bypassHint: String?): String =
        cooldownWithBypass(r(context), cooldown, bypassHint)

    fun cooldownWithBypass(r: Strings, cooldown: PairCooldown, bypassHint: String?): String {
        val wait = waitText(r, cooldown.remainingMs)
        return when (cooldown.kind) {
            PairCooldownKind.LOCKOUT -> r.fmt(R.string.session_cooldown_lockout, wait)
            PairCooldownKind.CODE_LOCKED ->
                r.fmt(R.string.session_cooldown_code_locked, wait) + (bypassHint ?: "")
        }
    }

    /** 电脑端画面的档位标签：16:9 写成「1080p 30 帧」，别的比例把分辨率写全（文案原来在 core 的 VideoInfo.label）。 */
    fun videoLevelLabel(context: Context, video: VideoInfo): String = videoLevelLabel(r(context), video)

    fun videoLevelLabel(r: Strings, video: VideoInfo): String =
        if (video.width * 9 == video.height * 16) r.fmt(R.string.video_level_label_p, video.height, video.fps)
        else r.fmt(R.string.video_level_label, video.width, video.height, video.fps)

    /** 地址解析错误按 code 取本地语言文案；认不出的 code 退回 core 带来的 zh 兜底（再不行退通用「格式不对」）。 */
    fun connectTargetError(context: Context, e: ConnectTargetException): String {
        val a = e.args
        return when (e.code) {
            "empty-address" -> context.getString(R.string.ct_empty_address)
            "bad-scheme" -> context.getString(R.string.ct_bad_scheme, a.getOrNull(0) ?: "")
            "missing-host" -> context.getString(R.string.ct_missing_host)
            "bad-host-port" -> context.getString(R.string.ct_bad_host_port, a.getOrNull(0) ?: "")
            "port-out-of-range" -> context.getString(R.string.ct_port_range, a.getOrNull(0) ?: "")
            "missing-room" -> context.getString(R.string.ct_missing_room)
            "bad-room" -> context.getString(R.string.ct_bad_room)
            "bad-token-format" -> context.getString(R.string.ct_bad_token)
            "legacy-pair-url" -> context.getString(R.string.ct_old_pair_url)
            "bad-guest" -> context.getString(R.string.ct_bad_guest)
            "bad-escape" -> context.getString(R.string.ct_bad_escape, a.getOrNull(0) ?: "")
            else -> e.message ?: context.getString(R.string.main_error_bad_address)
        }
    }
}
