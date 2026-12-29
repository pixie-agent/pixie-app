package com.p2pscreen.app

import com.p2pscreen.app.ui.SessionTexts
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairCooldownKind
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.PairStage
import com.p2pscreen.core.protocol.Pairing
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 给用户看的状态文字：每个阶段、每种结束原因都有明确的说明，不会是空的。
 *
 * i18n 之后文案在资源里，JVM 单元测试读不到 Android 资源：用 [ZH] 桩（与 values/strings.xml 的 zh 文案一致）
 * 走 [SessionTexts.Strings] 核心路径。这里测的是分支和格式逻辑，不是翻译本身。
 */
class SessionTextsTest {
    /** 桩：按资源 id 给 zh 文案（和 values/strings.xml 保持同一句话）。 */
    private val str = object : SessionTexts.Strings {
        private val m = mapOf(
            R.string.session_need_pair_code to "需要配对码，点这里输入",
            R.string.session_retry_pairing to "配对请求发得太快，点这里重试",
            R.string.session_progress_connecting to "正在连接…",
            R.string.session_progress_negotiating to "正在与电脑建立连接…",
            R.string.session_progress_bad_token to "二维码已失效，点这里输入配对码",
            R.string.session_progress_pair_wrong to "配对码不对，点这里重新输入",
            R.string.session_progress_wait_pair to "已连接，等待配对",
            R.string.session_progress_confirming to "正在确认对面是这台电脑…",
            R.string.session_progress_pairing to "正在配对…",
            R.string.remote_paused to "电脑上已暂停远程控制",
            R.string.session_progress_reconnecting to "连接断开，正在重连（%1\${'$'}d）…",
            R.string.session_end_fallback to "连接已结束。",
            R.string.session_end_user to "已断开连接。",
            R.string.session_end_host_shutdown to "电脑端已退出或重启。",
            R.string.session_end_control_revoked to "电脑端断开了这台手机，并更换了配对码和配对令牌。要再连接，请重新扫描电脑上当前显示的二维码。",
            R.string.session_end_too_many_devices to "电脑端接入的设备已满（最多 4 台），请先在电脑上断开一台设备。",
            R.string.session_end_pair_lockout to "这条连接上配对连续失败 5 次，电脑端关闭了连接。请核对电脑屏幕上的配对码，至少等 30 秒后再试。",
            R.string.session_end_pair_locked to "失败的配对尝试太多，电脑端暂时不接受用配对码配对（至少 5 分钟，最长 60 分钟）。如果电脑上的二维码带配对令牌（局域网默认带），扫码连接不受影响；否则请至少等 5 分钟后再试。",
            R.string.session_end_auth_failed to "无法确认对面是这台电脑，已断开连接。请确认连接的是自己的电脑，并把电脑端更新到最新版本后再试。",
            R.string.session_end_unsupported_version to "手机和电脑两端的协议版本不匹配。请把电脑端和这个 App 都更新到最新版本后再连接。",
            R.string.session_end_replaced to "还没配对的连接太多，电脑端断开了这一条。请重新连接，并及时完成配对。",
            R.string.session_end_host_not_ready to "电脑端还没有准备好。请先在电脑上启动宿主程序，等它显示出二维码后再连接。",
            R.string.session_end_pair_timeout to "电脑端没有回应配对请求。请确认电脑端是最新版本并且正常运行，然后重新连接。",
            R.string.session_end_no_fingerprint to "无法建立受保护的连接：连接信息里的 DTLS 指纹缺失或者前后不一致，无法确认对面是自己的电脑。请把电脑端更新到最新版本后重试；仍然这样时，检查手机和电脑之间的网络（路由器、代理）。",
            R.string.session_end_unpaired_timeout to "60 秒内没有完成配对，电脑端关闭了连接。请重新连接并及时输入配对码。",
            R.string.session_end_ice_failed to "无法直连：NAT 穿透失败。请确认两端在同一局域网，或为宿主配置 TURN 中继后重试。",
            R.string.session_end_host_absent to "房间里没有电脑端。请先在电脑上启动宿主程序，再点「连接」。",
            R.string.session_end_no_offer to "电脑端没有应答，可能正在启动或已退出。请确认电脑端正常运行后重试。",
            R.string.session_end_host_gone to "电脑端离开了房间（可能已退出或重启）。",
            R.string.session_end_signal_unauthorized to "信令服务拒绝了连接：访客凭据不对。二维码可能已经过期，或者电脑重启后房间换了，请重新扫描电脑上当前显示的二维码。",
            R.string.session_end_signal_room_full to "信令服务拒绝了连接：房间已满。请稍后重试；手动输入配对码的连接可以改用扫码。",
            R.string.session_end_signal_bad_request to "信令服务拒绝了连接：连接参数不合法。请确认信令地址、房间 ID 和访客凭据完整无误。",
            R.string.session_end_signal_unavailable to "信令服务不可用（没有配置好）。请稍后再试，或联系部署信令服务的人。",
            R.string.session_end_signal_rejected to "信令服务拒绝了连接（%1\${'$'}s）。",
            R.string.session_end_unknown_reason to "未知原因",
            R.string.session_end_signal_http to "连不上信令服务（HTTP %1\${'$'}s）。请检查地址是否正确、手机是否联网。",
            R.string.session_end_signal_unreachable to "连不上信令服务。请检查地址是否正确、手机是否联网。",
            R.string.session_end_connection_lost to "连接已断开。",
            R.string.session_end_internal_error to "手机端发生内部错误，请重新连接。",
            R.string.session_end_retried to "自动重连 %1\${'$'}d 次仍未成功。%2\${'$'}s",
            R.string.session_pair_error_bad_token to "二维码里的配对令牌已经失效（电脑端重启过，或者配对码被重置过）。请重新扫描电脑上当前显示的二维码，或者输入配对码。",
            R.string.session_pair_error_rate_limited to "配对请求发得太快，请稍等再试。",
            R.string.session_pair_error_locked to "电脑端已暂停接受配对，或者这条连接上的尝试次数已用完。",
            R.string.session_pair_error_wrong_n to "配对码不对，还可以试 %1\${'$'}d 次。",
            R.string.session_pair_error_wrong to "配对码不对。",
            R.string.session_wait_seconds to "%1\${'$'}d 秒",
            R.string.session_wait_minutes to "%1\${'$'}d 分钟",
            R.string.session_qr_bypass_hint to "扫描电脑上当前显示的二维码也可以：带配对令牌的二维码（局域网默认带）不受这次暂停影响。",
            R.string.session_cleartext_title to "用明文连接到主机名？",
            R.string.session_cleartext_warning to "「%1\${'$'}s」是主机名，App 无法判断它是不是局域网里的地址。\n\n明文连接（ws://）不加密，路上的设备能看到、也能改动信令消息。只在确认这台电脑和手机在同一个局域网里时继续；跨网络请使用 https:// 开头的配对地址。",
            R.string.session_cooldown_lockout to "这条连接上配对连续失败 5 次，电脑端断开了连接。请核对电脑屏幕上的配对码，至少等 %1\${'$'}s后再试。",
            R.string.session_cooldown_code_locked to "失败的配对尝试太多，电脑端暂时不接受用配对码配对，约 %1\${'$'}s后恢复。",
        )

        override fun plain(id: Int): String = m.getValue(id)

        override fun fmt(id: Int, vararg args: Any?): String = String.format(Locale.ROOT, m.getValue(id), *args)
    }

    @Test
    fun `connecting phases show progress, paired and idle do not`() {
        for (phase in listOf(SessionPhase.CONNECTING, SessionPhase.NEGOTIATING, SessionPhase.AWAITING_PAIR, SessionPhase.PAIRING, SessionPhase.PAUSED, SessionPhase.RECONNECTING)) {
            val text = SessionTexts.progress(str, SessionState(phase = phase))
            assertTrue("$phase 没有提示文字", text.isNotBlank())
        }
        assertEquals("", SessionTexts.progress(str, SessionState(phase = SessionPhase.PAIRED)))
        assertEquals("", SessionTexts.progress(str, SessionState()))
    }

    @Test
    fun `reconnecting shows the attempt number`() {
        val text = SessionTexts.progress(str, SessionState(phase = SessionPhase.RECONNECTING, reconnectAttempt = 3))
        assertTrue(text, text.contains("3"))
    }

    @Test
    fun `every end cause has a specific explanation`() {
        val seen = HashMap<String, EndCause>()
        for (cause in EndCause.entries) {
            val text = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = cause))
            assertTrue("$cause 没有说明", text.isNotBlank())
            assertTrue("$cause 的说明不该是兜底文字", text != "连接已结束。")
            seen.getOrPut(text) { cause }
        }
        // 每种原因的文字各不相同，用户才能知道该做什么。
        assertEquals("不同的结束原因共用了同一段文字", EndCause.entries.size, seen.size)
    }

    @Test
    fun `a handshake rejection names what is wrong with the signaling service`() {
        fun rejected(detail: String) =
            SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.SIGNAL_REJECTED, endDetail = detail))
        // 协议附录 B.3：握手阶段的 HTTP 400 是参数不合法，HTTP 503 是信令服务没有配置好。
        assertTrue(rejected("bad-request").contains("地址"))
        assertTrue(rejected("unavailable").contains("信令服务不可用"))
        assertFalse(rejected("unavailable").contains("重新扫描"))

        fun unreachable(detail: String?) =
            SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.SIGNAL_UNREACHABLE, endDetail = detail))
        // 其它 HTTP 状态只用来帮用户找出写错的地址。
        assertTrue(unreachable("http-404").contains("HTTP 404"))
        val plain = "连不上信令服务。请检查地址是否正确、手机是否联网。"
        assertEquals(plain, unreachable(null))
        assertEquals(plain, unreachable("no-welcome"))
    }

    @Test
    fun `ice failure tells the user how to fix it`() {
        val text = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.ICE_FAILED))
        assertTrue(text, text.contains("TURN"))
    }

    @Test
    fun `host gone distinguishes never-joined and left-later`() {
        val absent = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.HOST_GONE, endDetail = "host-absent"))
        val left = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.HOST_GONE, endDetail = "host-left"))
        assertFalse(absent == left)
        assertTrue(absent, absent.contains("启动"))
    }

    @Test
    fun `pair lockout tells a lockout of this connection from a host-wide pause`() {
        val connection = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.PAIR_LOCKOUT, endDetail = "pair-lockout"))
        val hostWide = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.PAIR_LOCKED, endDetail = "pair-locked"))
        // 协议第 6 节规定的两个等待时间，都要原样告诉用户。
        assertTrue(connection, connection.contains("30 秒"))
        assertTrue(hostWide, hostWide.contains("5 分钟") && hostWide.contains("配对码"))
        assertFalse(connection == hostWide)
    }

    @Test
    fun `an unverified host is reported in the words the protocol asks for`() {
        for (detail in listOf("m2-mismatch", "m2-missing", "pair-srp-b-range", "paired-timeout")) {
            val text = SessionTexts.endReason(str, SessionState(phase = SessionPhase.ENDED, endCause = EndCause.AUTH_FAILED, endDetail = detail))
            assertTrue(text, text.contains("无法确认对面是这台电脑，已断开连接"))
        }
    }

    @Test
    fun `pairing progress says when the phone is waiting for the host to prove itself`() {
        val started = SessionTexts.progress(str, SessionState(phase = SessionPhase.PAIRING, pairing = Pairing(PairMethod.CODE, PairStage.STARTED)))
        val confirmed = SessionTexts.progress(str, SessionState(phase = SessionPhase.PAIRING, pairing = Pairing(PairMethod.TOKEN, PairStage.CONFIRMED)))
        assertEquals("正在配对…", started)
        assertTrue(confirmed, confirmed.contains("确认对面是这台电脑"))
    }

    @Test
    fun `awaiting pairing offers a retry only when the credentials still work`() {
        fun awaiting(error: String?, failures: Int) =
            SessionTexts.progress(str, SessionState(phase = SessionPhase.AWAITING_PAIR, pairError = error, pairFailures = failures))

        assertEquals("已连接，等待配对", awaiting(null, 0))
        // rate-limited 不算失败，凭据还能用：提示重试。
        assertEquals(SessionTexts.retryPairing(str), awaiting("rate-limited", 0))
        assertTrue(awaiting("bad-code", 2).contains("配对码不对"))
        assertTrue(awaiting("bad-token", 1).contains("二维码已失效"))
        // 已经在配对途中、或者不是在等配对：不提重试。
        assertFalse(
            SessionTexts.progress(str, SessionState(phase = SessionPhase.PAIRING, pairError = "rate-limited")).contains("重试"),
        )
        assertFalse(SessionTexts.progress(str, SessionState(phase = SessionPhase.RECONNECTING)).contains("配对"))
    }

    @Test
    fun `pair errors mention the remaining attempts when known`() {
        assertTrue(SessionTexts.pairError(str, "bad-code", 3).contains("3"))
        assertFalse(SessionTexts.pairError(str, "bad-code", null).contains("次"))
        assertTrue(SessionTexts.pairError(str, "rate-limited", null).contains("快"))
        assertTrue(SessionTexts.pairError(str, "locked", 0).contains("暂停"))
        // 二维码里的令牌失效了：要提示重新扫描电脑上当前的二维码（协议第 6 节）。
        assertTrue(SessionTexts.pairError(str, "bad-token", 4).contains("重新扫描"))
    }

    @Test
    fun `wait time is rounded up to seconds or minutes`() {
        assertEquals("1 秒", SessionTexts.waitText(str, 1))
        assertEquals("30 秒", SessionTexts.waitText(str, 29_001))
        assertEquals("59 秒", SessionTexts.waitText(str, 59_000))
        // 向上取整到 60 秒时改说 1 分钟
        assertEquals("1 分钟", SessionTexts.waitText(str, 59_001))
        assertEquals("1 分钟", SessionTexts.waitText(str, 60_000))
        assertEquals("2 分钟", SessionTexts.waitText(str, 60_001))
        assertEquals("5 分钟", SessionTexts.waitText(str, 5L * 60_000))
        assertEquals("5 分钟", SessionTexts.waitText(str, 4L * 60_000 + 1))
        assertEquals("60 分钟", SessionTexts.waitText(str, 60L * 60_000))
    }

    @Test
    fun `cooldown text depends on the kind and on whether scanning can bypass it`() {
        val lan = target(guest = null)
        val internet = target(guest = "uvcizimoz3iwmnla")

        val lockout = SessionTexts.cooldown(str, PairCooldown(PairCooldownKind.LOCKOUT, 29_001), lan)
        assertTrue(lockout, lockout.contains("30 秒"))
        assertFalse(lockout, lockout.contains("二维码"))

        val lanLocked = SessionTexts.cooldown(str, PairCooldown(PairCooldownKind.CODE_LOCKED, 10L * 60_000), lan)
        assertTrue(lanLocked, lanLocked.contains("10 分钟") && lanLocked.contains("配对码"))
        assertTrue(lanLocked, lanLocked.contains("二维码"))

        // 跨网络的二维码不带配对令牌：扫码也只能用配对码，不能说扫码不受影响。
        val internetLocked = SessionTexts.cooldown(str, PairCooldown(PairCooldownKind.CODE_LOCKED, 10L * 60_000), internet)
        assertTrue(internetLocked, internetLocked.contains("10 分钟"))
        assertFalse(internetLocked, internetLocked.contains("二维码"))
    }

    @Test
    fun `cooldown text takes the way around the pause from the caller`() {
        val locked = PairCooldown(PairCooldownKind.CODE_LOCKED, 4L * 60_000)
        val reason = "失败的配对尝试太多，电脑端暂时不接受用配对码配对，约 4 分钟后恢复。"
        // 本地回环测试不是真实的电脑，没有二维码可扫：不受影响的办法由调用方说明。
        assertEquals("$reason 点一下「本地回环测试」也可以。", SessionTexts.cooldownWithBypass(str, locked, " 点一下「本地回环测试」也可以。"))
        // 没有可提的办法时说明照样完整。
        assertEquals(reason, SessionTexts.cooldownWithBypass(str, locked, null))
        // pair-lockout 两种方式都挡，不存在不受影响的办法。
        val lockout = SessionTexts.cooldownWithBypass(str, PairCooldown(PairCooldownKind.LOCKOUT, 30_000), " 点一下「本地回环测试」也可以。")
        assertTrue(lockout, lockout.contains("30 秒"))
        assertFalse(lockout, lockout.contains("本地回环测试"))
    }

    @Test
    fun `a cleartext hostname warning names the host and says why the user has to decide`() {
        val expected = "「my-mac.local:8899」是主机名，App 无法判断它是不是局域网里的地址。\n\n" +
            "明文连接（ws://）不加密，路上的设备能看到、也能改动信令消息。" +
            "只在确认这台电脑和手机在同一个局域网里时继续；跨网络请使用 https:// 开头的配对地址。"
        assertEquals(expected, SessionTexts.cleartextHostnameWarning(str, "my-mac.local:8899"))
        // 主机名很长时截短，对话框不会被撑开。
        assertEquals(expected.replace("my-mac.local:8899", "a".repeat(64)), SessionTexts.cleartextHostnameWarning(str, "a".repeat(300)))
        assertEquals("用明文连接到主机名？", SessionTexts.cleartextHostnameTitle(str))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wait time of nothing is a programming error`() {
        SessionTexts.waitText(str, 0)
    }

    private fun target(guest: String?) = ConnectTarget(
        wsUrl = "wss://relay.example.com/signal?r=roomabcdefgh",
        room = "roomabcdefgh",
        token = null,
        guest = guest,
        ticket = null,
        hostName = null,
        hostPort = "relay.example.com",
        secure = true,
    )

    @Test
    fun `only causes that were retried mention the reconnect attempts`() {
        val lost = SessionState(phase = SessionPhase.ENDED, endCause = EndCause.CONNECTION_LOST, reconnectAttempt = 5)
        assertTrue(SessionTexts.endReason(str, lost).contains("5 次"))
        // 用户自己断开、宿主主动断开、配对被锁：这些不是重连失败，不能说成重连失败。
        for (cause in listOf(EndCause.USER, EndCause.HOST_SHUTDOWN, EndCause.PAIR_LOCKOUT, EndCause.ICE_FAILED)) {
            val text = SessionTexts.endReason(str, lost.copy(endCause = cause))
            assertFalse("$cause: $text", text.contains("自动重连"))
        }
    }

    @Test
    fun `no end cause falls back`() {
        assertEquals("默认", SessionTexts.endReason(str, SessionState(), "默认"))
    }
}
