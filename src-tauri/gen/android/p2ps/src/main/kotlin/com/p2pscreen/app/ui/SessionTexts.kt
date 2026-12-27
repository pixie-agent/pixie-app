package com.p2pscreen.app.ui

import android.content.Context
import com.p2pscreen.app.R
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairCooldownKind
import com.p2pscreen.core.protocol.PairStage
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionReducer
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.WireText

/** 把会话状态翻译成给用户看的中文。 */
object SessionTexts {
    /** 用户需要输入配对码时状态条上的提示。 */
    const val NEED_PAIR_CODE = "需要配对码，点这里输入"

    /** 上一次配对被拒但凭据还在（`pair-failed rate-limited`）时状态条上的提示：点一下就重试。 */
    const val RETRY_PAIRING = "配对请求发得太快，点这里重试"

    /** 会话结束原因的附加说明里由信令握手失败带回来的 HTTP 状态码。 */
    private val HTTP_STATUS = Regex("^http-(\\d{3})$")

    /** 连接过程中各阶段的提示；空串表示不需要显示。 */
    fun progress(state: SessionState): String = when (state.phase) {
        SessionPhase.IDLE, SessionPhase.PAIRED, SessionPhase.ENDED -> ""
        SessionPhase.CONNECTING -> "正在连接…"
        SessionPhase.NEGOTIATING -> "正在与电脑建立连接…"
        SessionPhase.AWAITING_PAIR -> when {
            // rate-limited 不算配对失败，手里的凭据也还能用：点状态条重试（见 SessionController.canRetryPairing）。
            state.pairError == "rate-limited" -> RETRY_PAIRING
            state.pairError == "bad-token" -> "二维码已失效，点这里输入配对码"
            state.pairFailures > 0 -> "配对码不对，点这里重新输入"
            else -> "已连接，等待配对"
        }

        SessionPhase.PAIRING ->
            // 两个阶段分开说：发完自己的证明之后，是在等电脑证明它是这台电脑。
            if (state.pairing?.stage == PairStage.CONFIRMED) "正在确认对面是这台电脑…" else "正在配对…"

        SessionPhase.PAUSED -> "电脑上已暂停远程控制"
        SessionPhase.RECONNECTING -> "连接断开，正在重连（${state.reconnectAttempt}）…"
    }

    /**
     * 电脑端的权限/采集提示（控制界面状态条上的常驻文案，按 code 认；见 SessionController.hostNotices）。
     * 多条同时活着时优先说「看不到画面」的那条：状态条只有一行。
     */
    fun hostNotice(context: Context, codes: Set<String>): String = when {
        "no-screen-permission" in codes -> context.getString(R.string.host_notice_no_screen_permission)
        "screen-unavailable" in codes -> context.getString(R.string.host_notice_screen_unavailable)
        "no-accessibility" in codes -> context.getString(R.string.host_notice_no_accessibility)
        else -> ""
    }

    /**
     * 会话结束的原因。[fallback] 是没进入会话状态机之前的失败。
     * [EndCause.HOST_GONE] 配合 [SessionState.endDetail] 区分「等不到电脑」和「电脑中途离开」。
     * 自动重连之后仍然失败时，[SessionState.reconnectAttempt] 是已经试过的次数。
     */
    fun endReason(state: SessionState, fallback: String? = null): String {
        val detail = state.endDetail
        val reason = when (state.endCause) {
            null -> fallback ?: "连接已结束。"
            EndCause.USER -> "已断开连接。"
            EndCause.HOST_SHUTDOWN -> "电脑端已退出或重启。"
            EndCause.CONTROL_REVOKED ->
                "电脑端断开了这台手机，并更换了配对码和配对令牌。要再连接，请重新扫描电脑上当前显示的二维码。"

            EndCause.TOO_MANY_DEVICES -> "电脑端接入的设备已满（最多 4 台），请先在电脑上断开一台设备。"
            EndCause.PAIR_LOCKOUT -> "这条连接上配对连续失败 5 次，电脑端关闭了连接。请核对电脑屏幕上的配对码，至少等 30 秒后再试。"
            EndCause.PAIR_LOCKED ->
                "失败的配对尝试太多，电脑端暂时不接受用配对码配对（至少 5 分钟，最长 60 分钟）。" +
                    "如果电脑上的二维码带配对令牌（局域网默认带），扫码连接不受影响；否则请至少等 5 分钟后再试。"

            EndCause.AUTH_FAILED ->
                "无法确认对面是这台电脑，已断开连接。请确认连接的是自己的电脑，并把电脑端更新到最新版本后再试。"

            EndCause.UNSUPPORTED_VERSION -> "手机和电脑两端的协议版本不匹配。请把电脑端和这个 App 都更新到最新版本后再连接。"
            EndCause.REPLACED -> "还没配对的连接太多，电脑端断开了这一条。请重新连接，并及时完成配对。"
            EndCause.HOST_NOT_READY -> "电脑端还没有准备好。请先在电脑上启动宿主程序，等它显示出二维码后再连接。"
            EndCause.PAIR_TIMEOUT -> "电脑端没有回应配对请求。请确认电脑端是最新版本并且正常运行，然后重新连接。"
            EndCause.NO_FINGERPRINT ->
                "无法建立受保护的连接：连接信息里的 DTLS 指纹缺失或者前后不一致，无法确认对面是自己的电脑。" +
                    "请把电脑端更新到最新版本后重试；仍然这样时，检查手机和电脑之间的网络（路由器、代理）。"
            EndCause.UNPAIRED_TIMEOUT -> "60 秒内没有完成配对，电脑端关闭了连接。请重新连接并及时输入配对码。"
            EndCause.ICE_FAILED -> "无法直连：NAT 穿透失败。请确认两端在同一局域网，或为宿主配置 TURN 中继后重试。"
            EndCause.HOST_GONE -> when (detail) {
                "host-absent" -> "房间里没有电脑端。请先在电脑上启动宿主程序，再点「连接」。"
                "no-offer" -> "电脑端没有应答，可能正在启动或已退出。请确认电脑端正常运行后重试。"
                else -> "电脑端离开了房间（可能已退出或重启）。"
            }

            EndCause.SIGNAL_REJECTED -> when (detail) {
                "unauthorized" ->
                    "信令服务拒绝了连接：访客凭据不对。二维码可能已经过期，或者电脑重启后房间换了，" +
                        "请重新扫描电脑上当前显示的二维码。"

                "room-full" -> "信令服务拒绝了连接：房间已满。请稍后重试；手动输入配对码的连接可以改用扫码。"
                "bad-request" -> "信令服务拒绝了连接：连接参数不合法。请确认信令地址、房间 ID 和访客凭据完整无误。"
                "unavailable" -> "信令服务不可用（没有配置好）。请稍后再试，或联系部署信令服务的人。"
                else -> "信令服务拒绝了连接（${detail ?: "未知原因"}）。"
            }

            // 握手阶段拿到的 HTTP 状态码（见 SessionDriver 的 onHandshakeRejected）：路径写错时能看出来。
            EndCause.SIGNAL_UNREACHABLE -> {
                val http = detail?.let { HTTP_STATUS.find(it) }?.groupValues?.get(1)
                if (http != null) "连不上信令服务（HTTP $http）。请检查地址是否正确、手机是否联网。" else "连不上信令服务。请检查地址是否正确、手机是否联网。"
            }
            EndCause.CONNECTION_LOST -> "连接已断开。"
            EndCause.INTERNAL_ERROR -> "手机端发生内部错误，请重新连接。"
        }
        // 只有「值得自动重连」的原因才谈得上重连失败；用户自己断开、宿主主动结束的都不提。
        val retried = state.reconnectAttempt > 0 && SessionReducer.shouldAutoRetry(state.endCause)
        return if (retried) "自动重连 ${state.reconnectAttempt} 次仍未成功。$reason" else reason
    }

    /** 配对失败原因（宿主的 pair-failed.reason，协议 8.2）。 */
    fun pairError(reason: String?, attemptsLeft: Int?): String = when (reason) {
        "bad-token" -> "二维码里的配对令牌已经失效（电脑端重启过，或者配对码被重置过）。请重新扫描电脑上当前显示的二维码，或者输入配对码。"
        "rate-limited" -> "配对请求发得太快，请稍等再试。"
        "locked" -> "电脑端已暂停接受配对，或者这条连接上的尝试次数已用完。"
        else -> if (attemptsLeft != null) "配对码不对，还可以试 $attemptsLeft 次。" else "配对码不对。"
    }

    /** 还要等多久，给用户看：不满一分钟按秒向上取整，否则按分钟向上取整（59.999 秒算「1 分钟」，不写成「60 秒」）。 */
    fun waitText(remainingMs: Long): String {
        require(remainingMs > 0) { "remainingMs must be positive: $remainingMs" }
        val seconds = (remainingMs + 999) / 1_000
        return if (seconds < 60) "$seconds 秒" else "${(seconds + 59) / 60} 分钟"
    }

    /** 电脑端暂停接受配对码期间不受影响的办法：扫电脑上当前的二维码（局域网的二维码带配对令牌）。 */
    const val QR_BYPASS_HINT = "扫描电脑上当前显示的二维码也可以：带配对令牌的二维码（局域网默认带）不受这次暂停影响。"

    /** 明文连接到主机名之前弹出的确认框的标题。 */
    const val CLEARTEXT_HOSTNAME_TITLE = "用明文连接到主机名？"

    /**
     * 明文连接到主机名之前的确认（PROTOCOL.md 第 2 节：明文只用于局域网）。地址里是 IP 时能判断它在不在局域网里，
     * 是主机名时判断不了（局域网里也常用主机名，所以不直接拒绝），只能请用户自己确认。
     */
    fun cleartextHostnameWarning(hostPort: String): String =
        "「${WireText.clip(hostPort, 64)}」是主机名，App 无法判断它是不是局域网里的地址。\n\n" +
            "明文连接（ws://）不加密，路上的设备能看到、也能改动信令消息。" +
            "只在确认这台电脑和手机在同一个局域网里时继续；跨网络请使用 https:// 开头的配对地址。"

    /**
     * 冷却期间不能连接、或者不能再用配对码时的说明（PROTOCOL.md 第 6 节）。
     * [target] 用来判断该不该提「扫码不受影响」：跨网络的二维码不带配对令牌，扫码一样只能用配对码。
     */
    fun cooldown(cooldown: PairCooldown, target: ConnectTarget?): String =
        cooldownWithBypass(cooldown, if (target?.guest != null) null else QR_BYPASS_HINT)

    /**
     * 同 [cooldown]，但由调用方说明电脑端暂停接受配对码期间还有什么办法不受影响（[bypassHint]，
     * 接在说明后面）；没有可提的办法时传 null。这个提示只在 `pair-locked` 的说明后面出现。
     */
    fun cooldownWithBypass(cooldown: PairCooldown, bypassHint: String?): String {
        val wait = waitText(cooldown.remainingMs)
        return when (cooldown.kind) {
            PairCooldownKind.LOCKOUT ->
                "这条连接上配对连续失败 5 次，电脑端断开了连接。请核对电脑屏幕上的配对码，至少等 ${wait}后再试。"

            PairCooldownKind.CODE_LOCKED ->
                "失败的配对尝试太多，电脑端暂时不接受用配对码配对，约 ${wait}后恢复。" + (bypassHint ?: "")
        }
    }
}
