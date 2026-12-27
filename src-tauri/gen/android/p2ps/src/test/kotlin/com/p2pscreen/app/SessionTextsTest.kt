package com.p2pscreen.app

import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.PairCooldown
import com.p2pscreen.core.protocol.PairCooldownKind
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.PairStage
import com.p2pscreen.core.protocol.Pairing
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.app.ui.SessionTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 给用户看的状态文字：每个阶段、每种结束原因都有明确的说明，不会是空的。 */
class SessionTextsTest {
    @Test
    fun `connecting phases show progress, paired and idle do not`() {
        for (phase in listOf(SessionPhase.CONNECTING, SessionPhase.NEGOTIATING, SessionPhase.AWAITING_PAIR, SessionPhase.PAIRING, SessionPhase.PAUSED, SessionPhase.RECONNECTING)) {
            val text = SessionTexts.progress(SessionState(phase = phase))
            assertTrue("$phase 没有提示文字", text.isNotBlank())
        }
        assertEquals("", SessionTexts.progress(SessionState(phase = SessionPhase.PAIRED)))
        assertEquals("", SessionTexts.progress(SessionState()))
    }

    @Test
    fun `reconnecting shows the attempt number`() {
        val text = SessionTexts.progress(SessionState(phase = SessionPhase.RECONNECTING, reconnectAttempt = 3))
        assertTrue(text, text.contains("3"))
    }

    @Test
    fun `every end cause has a specific explanation`() {
        val seen = HashMap<String, EndCause>()
        for (cause in EndCause.entries) {
            val text = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = cause))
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
            SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.SIGNAL_REJECTED, endDetail = detail))
        // 协议附录 B.3：握手阶段的 HTTP 400 是参数不合法，HTTP 503 是信令服务没有配置好。
        assertTrue(rejected("bad-request").contains("地址"))
        assertTrue(rejected("unavailable").contains("信令服务不可用"))
        assertFalse(rejected("unavailable").contains("重新扫描"))

        fun unreachable(detail: String?) =
            SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.SIGNAL_UNREACHABLE, endDetail = detail))
        // 其它 HTTP 状态只用来帮用户找出写错的地址。
        assertTrue(unreachable("http-404").contains("HTTP 404"))
        val plain = "连不上信令服务。请检查地址是否正确、手机是否联网。"
        assertEquals(plain, unreachable(null))
        assertEquals(plain, unreachable("no-welcome"))
    }

    @Test
    fun `ice failure tells the user how to fix it`() {
        val text = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.ICE_FAILED))
        assertTrue(text, text.contains("TURN"))
    }

    @Test
    fun `host gone distinguishes never-joined and left-later`() {
        val absent = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.HOST_GONE, endDetail = "host-absent"))
        val left = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.HOST_GONE, endDetail = "host-left"))
        assertFalse(absent == left)
        assertTrue(absent, absent.contains("启动"))
    }

    @Test
    fun `pair lockout tells a lockout of this connection from a host-wide pause`() {
        val connection = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.PAIR_LOCKOUT, endDetail = "pair-lockout"))
        val hostWide = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.PAIR_LOCKED, endDetail = "pair-locked"))
        // 协议第 6 节规定的两个等待时间，都要原样告诉用户。
        assertTrue(connection, connection.contains("30 秒"))
        assertTrue(hostWide, hostWide.contains("5 分钟") && hostWide.contains("配对码"))
        assertFalse(connection == hostWide)
    }

    @Test
    fun `an unverified host is reported in the words the protocol asks for`() {
        for (detail in listOf("m2-mismatch", "m2-missing", "pair-srp-b-range", "paired-timeout")) {
            val text = SessionTexts.endReason(SessionState(phase = SessionPhase.ENDED, endCause = EndCause.AUTH_FAILED, endDetail = detail))
            assertTrue(text, text.contains("无法确认对面是这台电脑，已断开连接"))
        }
    }

    @Test
    fun `pairing progress says when the phone is waiting for the host to prove itself`() {
        val started = SessionTexts.progress(SessionState(phase = SessionPhase.PAIRING, pairing = Pairing(PairMethod.CODE, PairStage.STARTED)))
        val confirmed = SessionTexts.progress(SessionState(phase = SessionPhase.PAIRING, pairing = Pairing(PairMethod.TOKEN, PairStage.CONFIRMED)))
        assertEquals("正在配对…", started)
        assertTrue(confirmed, confirmed.contains("确认对面是这台电脑"))
    }

    @Test
    fun `awaiting pairing offers a retry only when the credentials still work`() {
        fun awaiting(error: String?, failures: Int) =
            SessionTexts.progress(SessionState(phase = SessionPhase.AWAITING_PAIR, pairError = error, pairFailures = failures))

        assertEquals("已连接，等待配对", awaiting(null, 0))
        // rate-limited 不算失败，凭据还能用：提示重试。
        assertEquals(SessionTexts.RETRY_PAIRING, awaiting("rate-limited", 0))
        assertTrue(awaiting("bad-code", 2).contains("配对码不对"))
        assertTrue(awaiting("bad-token", 1).contains("二维码已失效"))
        // 已经在配对途中、或者不是在等配对：不提重试。
        assertFalse(
            SessionTexts.progress(SessionState(phase = SessionPhase.PAIRING, pairError = "rate-limited")).contains("重试"),
        )
        assertFalse(SessionTexts.progress(SessionState(phase = SessionPhase.RECONNECTING)).contains("配对"))
    }

    @Test
    fun `pair errors mention the remaining attempts when known`() {
        assertTrue(SessionTexts.pairError("bad-code", 3).contains("3"))
        assertFalse(SessionTexts.pairError("bad-code", null).contains("次"))
        assertTrue(SessionTexts.pairError("rate-limited", null).contains("快"))
        assertTrue(SessionTexts.pairError("locked", 0).contains("暂停"))
        // 二维码里的令牌失效了：要提示重新扫描电脑上当前的二维码（协议第 6 节）。
        assertTrue(SessionTexts.pairError("bad-token", 4).contains("重新扫描"))
    }

    @Test
    fun `wait time is rounded up to seconds or minutes`() {
        assertEquals("1 秒", SessionTexts.waitText(1))
        assertEquals("30 秒", SessionTexts.waitText(29_001))
        assertEquals("59 秒", SessionTexts.waitText(59_000))
        // 向上取整到 60 秒时改说 1 分钟
        assertEquals("1 分钟", SessionTexts.waitText(59_001))
        assertEquals("1 分钟", SessionTexts.waitText(60_000))
        assertEquals("2 分钟", SessionTexts.waitText(60_001))
        assertEquals("5 分钟", SessionTexts.waitText(5L * 60_000))
        assertEquals("5 分钟", SessionTexts.waitText(4L * 60_000 + 1))
        assertEquals("60 分钟", SessionTexts.waitText(60L * 60_000))
    }

    @Test
    fun `cooldown text depends on the kind and on whether scanning can bypass it`() {
        val lan = target(guest = null)
        val internet = target(guest = "uvcizimoz3iwmnla")

        val lockout = SessionTexts.cooldown(PairCooldown(PairCooldownKind.LOCKOUT, 29_001), lan)
        assertTrue(lockout, lockout.contains("30 秒"))
        assertFalse(lockout, lockout.contains("二维码"))

        val lanLocked = SessionTexts.cooldown(PairCooldown(PairCooldownKind.CODE_LOCKED, 10L * 60_000), lan)
        assertTrue(lanLocked, lanLocked.contains("10 分钟") && lanLocked.contains("配对码"))
        assertTrue(lanLocked, lanLocked.contains("二维码"))

        // 跨网络的二维码不带配对令牌：扫码也只能用配对码，不能说扫码不受影响。
        val internetLocked = SessionTexts.cooldown(PairCooldown(PairCooldownKind.CODE_LOCKED, 10L * 60_000), internet)
        assertTrue(internetLocked, internetLocked.contains("10 分钟"))
        assertFalse(internetLocked, internetLocked.contains("二维码"))
    }

    @Test
    fun `cooldown text takes the way around the pause from the caller`() {
        val locked = PairCooldown(PairCooldownKind.CODE_LOCKED, 4L * 60_000)
        val reason = "失败的配对尝试太多，电脑端暂时不接受用配对码配对，约 4 分钟后恢复。"
        // 本地回环测试不是真实的电脑，没有二维码可扫：不受影响的办法由调用方说明。
        assertEquals("$reason 点一下「本地回环测试」也可以。", SessionTexts.cooldownWithBypass(locked, " 点一下「本地回环测试」也可以。"))
        // 没有可提的办法时说明照样完整。
        assertEquals(reason, SessionTexts.cooldownWithBypass(locked, null))
        // pair-lockout 两种方式都挡，不存在不受影响的办法。
        val lockout = SessionTexts.cooldownWithBypass(PairCooldown(PairCooldownKind.LOCKOUT, 30_000), " 点一下「本地回环测试」也可以。")
        assertTrue(lockout, lockout.contains("30 秒"))
        assertFalse(lockout, lockout.contains("本地回环测试"))
    }

    @Test
    fun `a cleartext hostname warning names the host and says why the user has to decide`() {
        val expected = "「my-mac.local:8899」是主机名，App 无法判断它是不是局域网里的地址。\n\n" +
            "明文连接（ws://）不加密，路上的设备能看到、也能改动信令消息。" +
            "只在确认这台电脑和手机在同一个局域网里时继续；跨网络请使用 https:// 开头的配对地址。"
        assertEquals(expected, SessionTexts.cleartextHostnameWarning("my-mac.local:8899"))
        // 主机名很长时截短，对话框不会被撑开。
        assertEquals(expected.replace("my-mac.local:8899", "a".repeat(64)), SessionTexts.cleartextHostnameWarning("a".repeat(300)))
        assertEquals("用明文连接到主机名？", SessionTexts.CLEARTEXT_HOSTNAME_TITLE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wait time of nothing is a programming error`() {
        SessionTexts.waitText(0)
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
        assertTrue(SessionTexts.endReason(lost).contains("5 次"))
        // 用户自己断开、宿主主动断开、配对被锁：这些不是重连失败，不能说成重连失败。
        for (cause in listOf(EndCause.USER, EndCause.HOST_SHUTDOWN, EndCause.PAIR_LOCKOUT, EndCause.ICE_FAILED)) {
            val text = SessionTexts.endReason(lost.copy(endCause = cause))
            assertFalse("$cause: $text", text.contains("自动重连"))
        }
    }

    @Test
    fun `no end cause falls back`() {
        assertEquals("默认", SessionTexts.endReason(SessionState(), "默认"))
    }
}
