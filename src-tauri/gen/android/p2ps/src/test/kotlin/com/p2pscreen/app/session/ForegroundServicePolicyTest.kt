package com.p2pscreen.app.session

import com.p2pscreen.app.session.ForegroundServicePolicy.Step
import com.p2pscreen.core.protocol.SessionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前台服务的启动顺序。2026-12-22 在模拟器上出过的事：信令服务一连上就拒绝，会话在服务进入前台之前就结束了，
 * 服务收到「已结束」直接停掉自己，应用被系统崩溃掉（ForegroundServiceDidNotStartInTimeException）。
 */
class ForegroundServicePolicyTest {
    private val alive = listOf(
        SessionPhase.CONNECTING,
        SessionPhase.NEGOTIATING,
        SessionPhase.AWAITING_PAIR,
        SessionPhase.PAIRING,
        SessionPhase.PAIRED,
        SessionPhase.PAUSED,
        SessionPhase.RECONNECTING,
    )

    @Test
    fun `a session that ends before the service is in the foreground must not stop the service`() {
        assertEquals(Step.NONE, ForegroundServicePolicy.onState(isForeground = false, phase = SessionPhase.ENDED))
        assertEquals(Step.NONE, ForegroundServicePolicy.onState(isForeground = false, phase = SessionPhase.IDLE))
    }

    @Test
    fun `the start command promotes first and stops right after when the session is already gone`() {
        assertEquals(Step.PROMOTE_THEN_STOP, ForegroundServicePolicy.onStart(isForeground = false, phase = SessionPhase.ENDED))
        assertEquals(Step.PROMOTE_THEN_STOP, ForegroundServicePolicy.onStart(isForeground = false, phase = SessionPhase.IDLE))
    }

    @Test
    fun `the start command promotes and keeps running while the session is alive`() {
        for (phase in alive) {
            assertEquals("$phase", Step.PROMOTE, ForegroundServicePolicy.onStart(isForeground = false, phase = phase))
        }
    }

    @Test
    fun `the start command does nothing when already in the foreground`() {
        for (phase in alive + listOf(SessionPhase.ENDED, SessionPhase.IDLE)) {
            assertEquals("$phase", Step.NONE, ForegroundServicePolicy.onStart(isForeground = true, phase = phase))
        }
    }

    @Test
    fun `an ending session stops the service once it is in the foreground`() {
        assertEquals(Step.STOP, ForegroundServicePolicy.onState(isForeground = true, phase = SessionPhase.ENDED))
        assertEquals(Step.STOP, ForegroundServicePolicy.onState(isForeground = true, phase = SessionPhase.IDLE))
    }

    @Test
    fun `a running session only updates the notification, and only when in the foreground`() {
        for (phase in alive) {
            assertEquals("$phase", Step.UPDATE, ForegroundServicePolicy.onState(isForeground = true, phase = phase))
            assertEquals("$phase", Step.NONE, ForegroundServicePolicy.onState(isForeground = false, phase = phase))
        }
    }

    @Test
    fun `nothing is ever stopped before the service was promoted`() {
        for (phase in SessionPhase.entries) {
            if (ForegroundServicePolicy.onState(isForeground = false, phase = phase) == Step.STOP) {
                throw AssertionError("$phase: 没进入前台就停服务会让应用崩溃")
            }
            assertTrue(ForegroundServicePolicy.onStart(isForeground = false, phase = phase) != Step.STOP)
        }
    }

    @Test
    fun `a session is alive in every phase except ended and idle`() {
        for (phase in alive) assertTrue("$phase", ForegroundServicePolicy.sessionAlive(phase))
        assertFalse(ForegroundServicePolicy.sessionAlive(SessionPhase.ENDED))
        assertFalse(ForegroundServicePolicy.sessionAlive(SessionPhase.IDLE))
    }
}
