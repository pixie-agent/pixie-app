package com.p2pscreen.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 会话状态机：只有「已配对且宿主接受控制」时输入闸门才打开。 */
class SessionStateTest {
    private val display = DisplayInfo(0, "Built-in", 1440, 900, 2f, 0, 0, true)
    private val external = DisplayInfo(1, "External", 1920, 1080, 1f, 1440, 0, false)
    private val host = HostInfo("Mac", "macos", "14.6.1", "p2p-screen/0.1.0", display, listOf(display, external))

    private val pairedEvent = SessionEvent.Paired(control = true, features = setOf("clipboard"), host = host)

    /** 从头走到「已发出 pair-confirm、等宿主的 paired」。 */
    private fun confirming(): SessionState {
        var s = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.CODE))
        return SessionReducer.reduce(s, SessionEvent.PairConfirmSent)
    }

    private fun paired() = SessionReducer.reduce(confirming(), pairedEvent)

    @Test
    fun `input stays disabled until the host has proven itself`() {
        var s = SessionState()
        assertFalse(s.inputEnabled)
        s = SessionReducer.reduce(s, SessionEvent.Connecting)
        assertEquals(SessionPhase.CONNECTING, s.phase)
        assertFalse(s.inputEnabled)
        s = SessionReducer.reduce(s, SessionEvent.SignalOpen)
        s = SessionReducer.reduce(s, SessionEvent.ChannelOpen)
        assertEquals(SessionPhase.AWAITING_PAIR, s.phase)
        assertFalse("channel open is not enough", s.inputEnabled)
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.CODE))
        assertEquals(SessionPhase.PAIRING, s.phase)
        assertEquals(Pairing(PairMethod.CODE, PairStage.STARTED), s.pairing)
        assertFalse("pair-start sent is not enough", s.inputEnabled)
        s = SessionReducer.reduce(s, SessionEvent.PairConfirmSent)
        assertEquals(PairStage.CONFIRMED, s.pairing?.stage)
        assertFalse("the phone's own proof has been sent, but the host has not proved anything yet", s.inputEnabled)
        s = SessionReducer.reduce(s, pairedEvent)
        assertEquals(SessionPhase.PAIRED, s.phase)
        assertTrue(s.paired)
        assertTrue(s.inputEnabled)
        assertNull("配对完成后没有进行中的配对", s.pairing)
        assertTrue(s.supportsClipboard)
        assertFalse(s.supportsQuality)
        assertFalse("宿主没有列出 display，也没有显示器列表", s.supportsDisplaySwitch)
        val full = SessionReducer.reduce(confirming(), SessionEvent.Paired(true, setOf("quality", "display"), host))
        assertTrue(full.supportsQuality)
        assertTrue(full.supportsDisplaySwitch)
        assertFalse(
            "只有一台显示器时没必要切换",
            SessionReducer.reduce(confirming(), SessionEvent.Paired(true, setOf("display"), host.copy(displays = listOf(display)))).supportsDisplaySwitch,
        )
    }

    @Test
    fun `a paired message nobody asked for does not pair the session`() {
        val idle = SessionState()
        val open = SessionReducer.reduce(idle, SessionEvent.ChannelOpen)
        val started = SessionReducer.reduce(open, SessionEvent.PairStarted(PairMethod.TOKEN))
        for (s in listOf(idle, open, started)) {
            val after = SessionReducer.reduce(s, pairedEvent)
            assertEquals("没发过 pair-confirm 就收到的 paired 不算数", s, after)
            assertFalse(after.inputEnabled)
        }
    }

    @Test
    fun `events from other stages are ignored`() {
        val negotiating = SessionReducer.reduce(SessionState(), SessionEvent.SignalOpen)
        assertEquals(negotiating, SessionReducer.reduce(negotiating, SessionEvent.PairStarted(PairMethod.CODE)))
        assertEquals(negotiating, SessionReducer.reduce(negotiating, SessionEvent.PairFailed("bad-code", 1)))
        assertEquals(negotiating, SessionReducer.reduce(negotiating, SessionEvent.PairConfirmSent))
        val awaiting = SessionReducer.reduce(negotiating, SessionEvent.ChannelOpen)
        assertEquals(awaiting, SessionReducer.reduce(awaiting, SessionEvent.Negotiating))
        val connecting = SessionReducer.reduce(SessionState(), SessionEvent.Connecting)
        assertEquals(SessionPhase.NEGOTIATING, SessionReducer.reduce(connecting, SessionEvent.Negotiating).phase)
    }

    @Test
    fun `only one pairing runs at a time`() {
        val open = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        val started = SessionReducer.reduce(open, SessionEvent.PairStarted(PairMethod.CODE))
        // 配对进行中再发起一次：不改变任何东西。
        assertEquals(started, SessionReducer.reduce(started, SessionEvent.PairStarted(PairMethod.TOKEN)))
        // 已经配对了的连接不会再发起配对。
        assertEquals(paired(), SessionReducer.reduce(paired(), SessionEvent.PairStarted(PairMethod.CODE)))
    }

    @Test
    fun `paired but paused by the host keeps video but disables input`() {
        val s = SessionReducer.reduce(confirming(), SessionEvent.Paired(control = false, features = emptySet(), host = null))
        assertEquals(SessionPhase.PAUSED, s.phase)
        assertTrue(s.paired)
        assertFalse(s.inputEnabled)
        assertFalse(s.control)
    }

    @Test
    fun `a wrong pairing code goes back to awaiting input with the gate still closed`() {
        var s = confirming()
        s = SessionReducer.reduce(s, SessionEvent.PairFailed("bad-code", 3))
        assertEquals(SessionPhase.AWAITING_PAIR, s.phase)
        assertEquals(3, s.attemptsLeft)
        assertEquals(1, s.pairFailures)
        assertEquals("bad-code", s.pairError)
        assertNull(s.pairing)
        assertFalse(s.inputEnabled)
        assertFalse("配对码输错不等于令牌失效", s.tokenStale)
        s = SessionReducer.reduce(s, SessionEvent.PairFailed("bad-code", 2))
        assertEquals(2, s.pairFailures)
        // 用户再输一次：重新走到配对中。
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.CODE))
        assertEquals(SessionPhase.PAIRING, s.phase)
        assertNull("重新提交后不显示上一次的错误", s.pairError)
        s = SessionReducer.reduce(s, SessionEvent.PairConfirmSent)
        s = SessionReducer.reduce(s, pairedEvent)
        assertEquals(SessionPhase.PAIRED, s.phase)
        assertEquals(0, s.pairFailures)
        assertNull(s.attemptsLeft)
        assertNull(s.pairError)
    }

    @Test
    fun `a rejected token means the QR code is stale`() {
        var s = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.TOKEN))
        s = SessionReducer.reduce(s, SessionEvent.PairFailed("bad-token", null))
        assertEquals(SessionPhase.AWAITING_PAIR, s.phase)
        assertTrue(s.tokenStale)
        assertNull(s.attemptsLeft)
        // 之后用配对码配对成功：不再提示令牌失效。
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.CODE))
        assertFalse(s.tokenStale)
    }

    @Test
    fun `host state pauses resumes and tracks quality and display`() {
        var s = paired()
        s = SessionReducer.reduce(
            s,
            SessionEvent.HostState(control = false, reason = "用户在电脑上暂停了远程控制", quality = null, display = null, displays = null),
        )
        assertEquals(SessionPhase.PAUSED, s.phase)
        assertFalse(s.inputEnabled)
        s = SessionReducer.reduce(s, SessionEvent.HostState(control = true, reason = null, quality = QualityLevel.LOW, display = null, displays = null))
        assertEquals(SessionPhase.PAIRED, s.phase)
        assertEquals(QualityLevel.LOW, s.quality)
        // 切换显示器：替换 displays 里对应的一项，并更新当前显示器。
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, external, null))
        assertEquals(external, s.host?.display)
        assertEquals(listOf(display, external), s.host?.displays)
        assertNull(
            "未变化的质量档位保持不变",
            SessionReducer.reduce(s.copy(quality = null), SessionEvent.HostState(null, null, null, null, null)).quality,
        )
    }

    @Test
    fun `a new display list replaces the old one and reindexes it`() {
        var s = paired()
        // 接入了一台显示器，index 都变了；宿主同时给出当前显示器和新的列表。
        val moved = external.copy(index = 2)
        val newMain = display.copy(index = 1)
        s = SessionReducer.reduce(
            s,
            SessionEvent.HostState(null, null, null, display = moved, displays = listOf(newMain, DisplayInfo(0, "Projector", 1280, 720, 1f, -1280, 0, false), moved)),
        )
        assertEquals(moved, s.host?.display)
        assertEquals(listOf(newMain, DisplayInfo(0, "Projector", 1280, 720, 1f, -1280, 0, false), moved), s.host?.displays)

        // 只给列表、不给当前显示器：列表照宿主给的；当前显示器按 index 对到新列表上，对不上就先留着。
        val list = listOf(DisplayInfo(1, "Built-in", 1440, 900, 2f, 0, 0, true), DisplayInfo(0, "Projector", 1280, 720, 1f, -1280, 0, false))
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, null, list))
        assertEquals(moved, s.host?.display)
        assertEquals(list, s.host?.displays)
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, null, listOf(DisplayInfo(2, "External", 1920, 1080, 1.5f, 1440, 0, false))))
        assertEquals("按 index 对上之后用当前显示器的信息", DisplayInfo(2, "External", 1920, 1080, 1f, 1440, 0, false), s.host?.display)
    }

    @Test
    fun `host state before pairing is ignored`() {
        val s = SessionReducer.reduce(SessionState(), SessionEvent.PairFailed("bad-code", 1))
        val open = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        val event = SessionEvent.HostState(false, "x", QualityLevel.LOW, external, listOf(external))
        assertEquals(open, SessionReducer.reduce(open, event))
        assertEquals(s, SessionReducer.reduce(s, event))
    }

    @Test
    fun `latency is only recorded while paired`() {
        val idle = SessionReducer.reduce(SessionState(), SessionEvent.Pong(12))
        assertNull(idle.roundTripMs)
        val paired = paired()
        assertEquals(42L, SessionReducer.reduce(paired, SessionEvent.Pong(42)).roundTripMs)
    }

    @Test
    fun `bye reasons map to end causes`() {
        val expected = mapOf(
            "host-shutdown" to EndCause.HOST_SHUTDOWN,
            "ice-failed" to EndCause.ICE_FAILED,
            "pair-lockout" to EndCause.PAIR_LOCKOUT,
            "pair-locked" to EndCause.PAIR_LOCKED,
            "unpaired-timeout" to EndCause.UNPAIRED_TIMEOUT,
            "too-many-devices" to EndCause.TOO_MANY_DEVICES,
            "control-revoked" to EndCause.CONTROL_REVOKED,
            "unsupported-version" to EndCause.UNSUPPORTED_VERSION,
            "replaced" to EndCause.REPLACED,
            "future-reason" to EndCause.HOST_GONE,
        )
        for ((reason, cause) in expected) assertEquals(reason, cause, SessionReducer.causeForByeReason(reason))
        assertEquals(EndCause.HOST_GONE, SessionReducer.causeForByeReason(null))
        for (reason in expected.keys) {
            val s = SessionReducer.reduce(confirming(), SessionEvent.HostEnded(reason))
            assertEquals(SessionPhase.ENDED, s.phase)
            assertFalse(s.inputEnabled)
            assertEquals(reason, s.endDetail)
            assertNull("结束之后没有进行中的配对", s.pairing)
        }
    }

    @Test
    fun `signal rejection, loss and the phone's own decision end the session with their cause`() {
        val rejected = SessionReducer.reduce(SessionState(), SessionEvent.SignalRejected("unauthorized"))
        assertEquals(EndCause.SIGNAL_REJECTED, rejected.endCause)
        assertEquals("unauthorized", rejected.endDetail)
        val lost = SessionReducer.reduce(confirming(), SessionEvent.Lost(EndCause.CONNECTION_LOST, "ice disconnected"))
        assertEquals(EndCause.CONNECTION_LOST, lost.endCause)
        assertEquals("ice disconnected", lost.endDetail)
        assertEquals(SessionPhase.ENDED, lost.phase)
        assertNull(lost.pairing)
        // 校验宿主失败：手机主动断开，原因要说清楚是没能确认对面是这台电脑。
        val refused = SessionReducer.reduce(confirming(), SessionEvent.Aborted(EndCause.AUTH_FAILED, "m2-mismatch"))
        assertEquals(EndCause.AUTH_FAILED, refused.endCause)
        assertEquals("m2-mismatch", refused.endDetail)
        assertEquals(SessionPhase.ENDED, refused.phase)
        assertFalse(refused.inputEnabled)
        val byUser = SessionReducer.reduce(confirming(), SessionEvent.EndByUser)
        assertEquals(EndCause.USER, byUser.endCause)
        assertNull(byUser.endDetail)
    }

    @Test
    fun `only transient problems are retried automatically`() {
        assertTrue(SessionReducer.shouldAutoRetry(EndCause.HOST_GONE))
        assertTrue(SessionReducer.shouldAutoRetry(EndCause.CONNECTION_LOST))
        assertTrue(SessionReducer.shouldAutoRetry(EndCause.SIGNAL_UNREACHABLE))
        val final = listOf(
            EndCause.USER, EndCause.HOST_SHUTDOWN, EndCause.ICE_FAILED, EndCause.PAIR_LOCKOUT, EndCause.TOO_MANY_DEVICES,
            EndCause.SIGNAL_REJECTED, EndCause.UNPAIRED_TIMEOUT, EndCause.CONTROL_REVOKED, EndCause.INTERNAL_ERROR,
            // 校验宿主失败之后由用户决定是否重新连接：自动重试会放大冒充者猜配对码的机会。
            EndCause.AUTH_FAILED, EndCause.PAIR_LOCKED, EndCause.UNSUPPORTED_VERSION, EndCause.REPLACED,
            EndCause.HOST_NOT_READY, EndCause.PAIR_TIMEOUT, EndCause.NO_FINGERPRINT,
        )
        for (cause in final) assertFalse("$cause", SessionReducer.shouldAutoRetry(cause))
        assertFalse(SessionReducer.shouldAutoRetry(null))
    }

    @Test
    fun `a lockout blocks both pairing methods but a code pause only blocks the code`() {
        assertEquals(setOf(PairMethod.CODE, PairMethod.TOKEN), SessionReducer.blockedMethods(EndCause.PAIR_LOCKOUT))
        assertEquals(setOf(PairMethod.CODE), SessionReducer.blockedMethods(EndCause.PAIR_LOCKED))
        for (cause in listOf(EndCause.AUTH_FAILED, EndCause.USER, EndCause.HOST_SHUTDOWN, EndCause.REPLACED, null)) {
            assertTrue("$cause", SessionReducer.blockedMethods(cause).isEmpty())
        }
    }

    @Test
    fun `cooldowns follow the protocol`() {
        assertEquals(30_000L, SessionReducer.PAIR_LOCKOUT_COOLDOWN_MS)
        assertEquals(listOf(5L, 10L, 20L, 40L, 60L).map { it * 60_000L }, SessionReducer.PAIR_LOCKED_COOLDOWN_STEPS_MS)
        assertEquals(500L, SessionReducer.MIN_PAIR_START_INTERVAL_MS)
        assertEquals(10_000L, SessionReducer.PAIR_RESPONSE_TIMEOUT_MS)
        assertEquals(60_000L, SessionReducer.UNPAIRED_TIMEOUT_MS)
        // no-host：隔 1–2 秒重试。
        assertTrue(SessionReducer.NO_HOST_RETRY_DELAYS_MS.isNotEmpty())
        for (delay in SessionReducer.NO_HOST_RETRY_DELAYS_MS) assertTrue("$delay", delay in 1000L..2000L)
    }

    @Test
    fun `reconnecting closes the input gate`() {
        val s = SessionReducer.reduce(paired(), SessionEvent.Reconnecting(2))
        assertEquals(SessionPhase.RECONNECTING, s.phase)
        assertFalse(s.inputEnabled)
        assertFalse(s.paired)
        assertEquals(2, s.reconnectAttempt)
        // 重连期间还保留着宿主信息用于显示；重新连上后是全新的会话，配对和扩展都要重新来。
        assertEquals("Mac", s.host?.name)
        val again = SessionReducer.reduce(s, SessionEvent.Connecting)
        assertTrue(again.features.isEmpty())
        assertNull(again.host)
    }

    @Test
    fun `pairing again after a reconnect starts the attempt count over`() {
        val paired = paired()
        val retrying = SessionReducer.reduce(paired, SessionEvent.Reconnecting(2))
        assertEquals(2, retrying.reconnectAttempt)
        // 新的连接是全新的会话：重新走到配对，宿主重新证明自己。
        var again = SessionReducer.reduce(retrying, SessionEvent.Connecting)
        again = SessionReducer.reduce(again, SessionEvent.ChannelOpen)
        again = SessionReducer.reduce(again, SessionEvent.PairStarted(PairMethod.TOKEN))
        again = SessionReducer.reduce(again, SessionEvent.PairConfirmSent)
        val recovered = SessionReducer.reduce(again, pairedEvent)
        assertEquals(SessionPhase.PAIRED, recovered.phase)
        assertEquals(0, recovered.reconnectAttempt)
    }

    @Test
    fun `starting over clears the previous end reason`() {
        val ended = SessionReducer.reduce(SessionState(), SessionEvent.SignalRejected("room-full"))
        val s = SessionReducer.reduce(ended, SessionEvent.Connecting)
        assertEquals(SessionPhase.CONNECTING, s.phase)
        assertNull(s.endCause)
        assertNull(s.endDetail)
    }

    @Test
    fun `host-state 的 video（自动画质的档位）：带着时记下，没带时保留；没配对的连接上不算；重新连接时清掉`() {
        val low = VideoInfo(960, 540, 10)
        var s = paired()
        assertNull(s.video)
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, null, null, low))
        assertEquals(low, s.video)
        // 之后的 host-state 不带 video（只是换了显示器、报了延迟）：保留
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, external, null))
        s = SessionReducer.reduce(s, SessionEvent.Pong(12))
        assertEquals(low, s.video)
        // 画质设置换了（这里是换成固定档位）：之前的档位报告作废
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, QualityLevel.LOW, null, null))
        assertEquals(QualityLevel.LOW, s.quality)
        assertNull(s.video)
        s = SessionReducer.reduce(s, SessionEvent.HostState(null, null, null, null, null, VideoInfo(1280, 720, 15)))
        assertEquals(VideoInfo(1280, 720, 15), s.video)
        // 没有配对的连接发来的 host-state 不算
        var t = confirming()
        t = SessionReducer.reduce(t, SessionEvent.HostState(null, null, null, null, null, low))
        assertNull(t.video)
        // 重新连接：清掉
        s = SessionReducer.reduce(s, SessionEvent.Connecting)
        assertNull(s.video)
    }
}

/** 键盘焦点的报告（PROTOCOL.md 8.7）：只在已配对时记下，重新连接和结束之后清空。 */
class SessionFocusTest {
    private val host = HostInfo("Mac", "macos", "14.6.1", "p2p-screen/0.1.0", null, emptyList())

    @Test
    fun `focus reports are kept only on a paired connection`() {
        var s = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        s = SessionReducer.reduce(s, SessionEvent.Focus(HostFocus.TEXT, secure = false))
        assertNull("没配对的连接发来的 focus 不能留下", s.focus)
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.CODE))
        s = SessionReducer.reduce(s, SessionEvent.Focus(HostFocus.TEXT, secure = false))
        assertNull("配对进行中发来的 focus 也不能留下", s.focus)
        s = SessionReducer.reduce(s, SessionEvent.PairConfirmSent)

        s = SessionReducer.reduce(
            s,
            SessionEvent.Paired(control = true, features = setOf("clipboard"), host = host),
        )
        assertNull(s.focus)
        s = SessionReducer.reduce(s, SessionEvent.Focus(HostFocus.TEXT, secure = true))
        assertEquals(FocusInfo(HostFocus.TEXT, secure = true, reports = 1), s.focus)

        // 宿主每收到一次点击都会把点完的焦点再报告一次，状态可能没变：每份报告都要让界面看得出「又来了一份」。
        val again = SessionReducer.reduce(s, SessionEvent.Focus(HostFocus.TEXT, secure = true))
        assertEquals(FocusInfo(HostFocus.TEXT, secure = true, reports = 2), again.focus)
        assertTrue("状态没变的那份报告不等于上一份", again != s)
        assertTrue(again.focus!!.sameStateAs(s.focus))
        assertEquals("原来的状态没有被改动", 1, s.focus!!.reports)

        // 暂停控制时留着（宿主会另行报告焦点）。
        val paused = SessionReducer.reduce(
            again,
            SessionEvent.HostState(control = false, reason = null, quality = null, display = null, displays = null),
        )
        assertEquals(again.focus, paused.focus)
    }

    @Test
    fun `the focus of the previous connection is forgotten`() {
        var s = SessionReducer.reduce(SessionState(), SessionEvent.ChannelOpen)
        s = SessionReducer.reduce(s, SessionEvent.PairStarted(PairMethod.TOKEN))
        s = SessionReducer.reduce(s, SessionEvent.PairConfirmSent)
        s = SessionReducer.reduce(s, SessionEvent.Paired(control = true, features = emptySet(), host = host))
        s = SessionReducer.reduce(s, SessionEvent.Focus(HostFocus.OTHER, secure = false))
        assertNotNull(s.focus)

        val events = listOf<SessionEvent>(SessionEvent.Reconnecting(1), SessionEvent.Connecting, SessionEvent.HostEnded("bye"))
        for (event in events) {
            val next = SessionReducer.reduce(s, event)
            assertNull("$event 之后不再知道焦点在哪", next.focus)
        }
    }
}

class ReconnectPolicyTest {
    @Test
    fun `delays back off and stop after the maximum number of attempts`() {
        val p = ReconnectPolicy()
        assertEquals(0, p.attemptNumber)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 8000L), List(5) { p.nextDelayMs() })
        assertEquals(5, p.attemptNumber)
        assertNull(p.nextDelayMs())
    }

    @Test
    fun `a successful connection resets the budget`() {
        val p = ReconnectPolicy(maxAttempts = 2, baseDelayMs = 100, maxDelayMs = 150)
        assertEquals(100L, p.nextDelayMs())
        assertEquals(150L, p.nextDelayMs())
        assertNull(p.nextDelayMs())
        p.reset()
        assertEquals(0, p.attemptNumber)
        assertEquals(100L, p.nextDelayMs())
        assertEquals(150L, p.nextDelayMs())
        assertNull(p.nextDelayMs())
    }
}

class CandidateBacklogTest {
    @Test
    fun `candidates arriving before the remote description are buffered`() {
        val backlog = CandidateBacklog<String>()
        val applied = ArrayList<String>()
        assertFalse(backlog.add("c1") { applied += it })
        assertFalse(backlog.add("c2") { applied += it })
        assertEquals(2, backlog.size)
        assertTrue(applied.isEmpty())
        backlog.onRemoteDescriptionSet { applied += it }
        assertEquals(listOf("c1", "c2"), applied)
        assertEquals(0, backlog.size)
        // 之后到达的直接应用。
        assertTrue(backlog.add("c3") { applied += it })
        assertEquals(listOf("c1", "c2", "c3"), applied)
        assertEquals("重新应用不会重复", 3, applied.size)
    }

    @Test
    fun `clear drops buffered candidates for a new connection`() {
        val backlog = CandidateBacklog<String>()
        val applied = ArrayList<String>()
        backlog.add("old") { applied += it }
        backlog.clear()
        assertFalse("新的连接还没有设置远端描述", backlog.add("new") { applied += it })
        backlog.onRemoteDescriptionSet { applied += it }
        assertEquals(listOf("new"), applied)
        backlog.onRemoteDescriptionSet { applied += it }
        assertEquals(listOf("new"), applied)
    }
}
