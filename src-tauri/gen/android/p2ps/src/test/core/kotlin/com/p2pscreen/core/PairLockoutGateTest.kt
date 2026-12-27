package com.p2pscreen.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/** pair-lockout 之后至少 30 秒不再连同一台电脑；pair-locked 只挡配对码（PROTOCOL.md 第 6 节）。 */
class PairLockoutGateTest {
    private var clock = 0L
    private val gate = PairLockoutGate(now = { clock })

    private fun target(
        room: String = "roomabcdefgh",
        host: String = "192.168.1.3:8899",
        secure: Boolean = false,
        token: String? = null,
        guest: String? = null,
        name: String? = null,
    ) = ConnectTarget(
        wsUrl = "ws://$host/signal?r=$room",
        room = room,
        token = token,
        guest = guest,
        ticket = null,
        hostName = name,
        hostPort = host,
        secure = secure,
    )

    @Test
    fun `nothing is blocked before a lockout`() {
        assertEquals(0L, gate.remainingMs(target(), PairMethod.CODE))
        assertEquals(0L, gate.remainingMs(target(), PairMethod.TOKEN))
        assertEquals(null, gate.cooldown(target(), PairMethod.CODE))
        assertEquals(null, gate.cooldown(target(), PairMethod.TOKEN))
    }

    // ---- 冷却的种类 ----

    @Test
    fun `cooldown tells which kind is blocking and for how long`() {
        val host = target()
        gate.lockout(host)
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 30_000L), gate.cooldown(host, PairMethod.CODE))
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 30_000L), gate.cooldown(host, PairMethod.TOKEN))
        clock = 30_000L
        assertEquals(null, gate.cooldown(host, PairMethod.CODE))

        // pair-lockout 的冷却过了，pair-locked 的还在：配对码仍然不能用，令牌可以。
        gate.lockCode(host)
        clock += 60_000L
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 4L * 60_000L), gate.cooldown(host, PairMethod.CODE))
        assertEquals(null, gate.cooldown(host, PairMethod.TOKEN))
    }

    @Test
    fun `while both cool down the longer wait is reported for the code and only the lockout for the token`() {
        val host = target()
        gate.lockCode(host)
        gate.lockout(host)
        // 配对码要等完 5 分钟（pair-locked 更久，它包含了 pair-lockout 的 30 秒）；令牌只受 pair-lockout 影响。
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 5L * 60_000L), gate.cooldown(host, PairMethod.CODE))
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 30_000L), gate.cooldown(host, PairMethod.TOKEN))
        assertEquals(5L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
        clock = 30_000L
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 5L * 60_000L - 30_000L), gate.cooldown(host, PairMethod.CODE))
        assertEquals(null, gate.cooldown(host, PairMethod.TOKEN))

        // 反过来：暂停快结束时又来一次 pair-lockout，它剩下的时间更长。
        clock = 5L * 60_000L - 10_000L
        gate.lockout(host)
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 30_000L), gate.cooldown(host, PairMethod.CODE))
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.CODE))
        clock = 5L * 60_000L + 20_000L
        assertEquals(null, gate.cooldown(host, PairMethod.CODE))
    }

    @Test
    fun `cooldown of another host is not reported`() {
        gate.lockout(target())
        gate.lockCode(target())
        assertEquals(null, gate.cooldown(target(room = "otherroomabcdefgh"), PairMethod.CODE))
        assertEquals(null, gate.cooldown(target(room = "otherroomabcdefgh"), PairMethod.TOKEN))
    }

    @Test
    fun `pair-lockout blocks both methods for the whole cooldown`() {
        val host = target()
        gate.lockout(host)
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.CODE))
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.TOKEN))
        clock = 29_999L
        assertEquals(1L, gate.remainingMs(host, PairMethod.CODE))
        assertEquals(1L, gate.remainingMs(host, PairMethod.TOKEN))
        clock = 30_000L
        assertEquals(0L, gate.remainingMs(host, PairMethod.CODE))
        assertEquals(0L, gate.remainingMs(host, PairMethod.TOKEN))
        clock = 120_000L
        assertEquals(0L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `a new pair-lockout starts the cooldown over`() {
        val host = target()
        gate.lockout(host)
        clock = 20_000L
        gate.lockout(host)
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `other hosts are not affected`() {
        gate.lockout(target())
        gate.lockCode(target())
        assertEquals(0L, gate.remainingMs(target(room = "otherroomabcdefgh"), PairMethod.CODE))
        assertEquals(0L, gate.remainingMs(target(host = "192.168.1.4:8899"), PairMethod.CODE))
        assertEquals(0L, gate.remainingMs(target(host = "relay.example.com:443", secure = true), PairMethod.CODE))
    }

    @Test
    fun `a different token, guest credential or device name is still the same host`() {
        gate.lockout(target())
        assertEquals(30_000L, gate.remainingMs(target(token = "another-token", guest = "a234567890bcdefg", name = "别的名字"), PairMethod.CODE))
    }

    @Test
    fun `connecting another host does not shorten the cooldown`() {
        val locked = target()
        gate.lockout(locked)
        clock = 5_000L
        assertEquals(0L, gate.remainingMs(target(room = "otherroomabcdefgh"), PairMethod.CODE))
        assertEquals(25_000L, gate.remainingMs(locked, PairMethod.CODE))
    }

    @Test
    fun `a successful pairing lifts the pair-lockout cooldown`() {
        val host = target()
        gate.lockout(host)
        gate.clearLockout(host)
        assertEquals(0L, gate.remainingMs(host, PairMethod.CODE))
    }

    // ---- pair-locked：宿主暂停接受配对码 ----

    @Test
    fun `pair-locked blocks the code for five minutes but not the token`() {
        val host = target()
        gate.lockCode(host)
        assertEquals(5L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
        assertEquals(0L, gate.remainingMs(host, PairMethod.TOKEN))
        clock = 5L * 60_000L - 1
        assertEquals(1L, gate.remainingMs(host, PairMethod.CODE))
        clock = 5L * 60_000L
        assertEquals(0L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `each repeated pair-locked within an hour doubles the wait up to sixty minutes`() {
        val host = target()
        var expected = 5L * 60_000L
        for (step in 0 until 6) {
            gate.lockCode(host)
            assertEquals("第 ${step + 1} 次暂停", expected, gate.remainingMs(host, PairMethod.CODE))
            assertEquals(0L, gate.remainingMs(host, PairMethod.TOKEN))
            clock += 60_000L
            expected = minOf(expected * 2, 60L * 60_000L)
        }
        // 第 6 次仍然是最长 60 分钟
        gate.lockCode(host)
        assertEquals(60L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `the wait starts over at five minutes after a quiet hour`() {
        val host = target()
        gate.lockCode(host)
        clock = 60_000L
        gate.lockCode(host)
        assertEquals(10L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
        clock += 60L * 60_000L + 1
        gate.lockCode(host)
        assertEquals(5L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `a repeat an hour after the previous pause still doubles the wait`() {
        val host = target()
        gate.lockCode(host)
        clock = 60L * 60_000L
        gate.lockCode(host)
        assertEquals(10L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `a new pair-lockout does not touch the code pause and the other way round`() {
        val host = target()
        gate.lockCode(host)
        clock = 1_000L
        gate.lockout(host)
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.TOKEN))
        assertEquals(5L * 60_000L - 1_000L, gate.remainingMs(host, PairMethod.CODE))
        clock = 60_000L
        assertEquals(0L, gate.remainingMs(host, PairMethod.TOKEN))
        assertEquals(4L * 60_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `the code pause is remembered for a different connection to the same host`() {
        // 被暂停的那条连接带的是令牌，用户之后换用配对码连接：仍然要等。
        gate.lockCode(target(token = "q3FZ7wL0eT9yK2mN4xRQ1A"))
        assertEquals(5L * 60_000L, gate.remainingMs(target(), PairMethod.CODE))
    }

    @Test
    fun `expired entries are dropped`() {
        val a = target(room = "aaaaaaaaaaaaaaaa")
        val b = target(room = "bbbbbbbbbbbbbbbb")
        gate.lockout(a)
        gate.lockCode(b)
        assertEquals(2, gate.trackedHostCount)
        clock = 30_000L
        gate.prune()
        // a 的冷却到了，被清掉；b 还在暂停期内：不受影响
        assertEquals(1, gate.trackedHostCount)
        assertEquals(4L * 60_000L + 30_000L, gate.remainingMs(b, PairMethod.CODE))
        clock = 10L * 60_000L
        gate.prune()
        assertEquals(0, gate.trackedHostCount)
        assertEquals(0L, gate.remainingMs(b, PairMethod.CODE))
    }

    // ---- 跨进程：存盘与恢复（协议要求「至少等 5 分钟再重试」，App 被回收或重开也要接着等） ----

    private fun key(target: ConnectTarget) = "${target.signalingAddress}|${target.room}"

    @Test
    fun `cooldowns are saved in wall-clock time and come back after a restart`() {
        var mono = 0L
        var wall = 1_700_000_000_000L
        var changes = 0
        val first = PairLockoutGate(now = { mono }, wallNow = { wall }, onChanged = { changes++ })
        val paused = target()
        val kicked = target(room = "kickdefghijklmnop")
        first.lockCode(paused)
        first.lockout(kicked)
        assertEquals(2, changes)

        mono = 60_000L
        wall += 60_000L
        val saved = first.snapshot()
        // pair-lockout 的 30 秒已经过去，不再存；pair-locked 还剩 4 分钟，上一次暂停的时刻也记下来
        assertEquals(setOf(key(paused)), saved.keys)
        assertEquals(PairCooldownRecord(lockoutUntil = 0, codeUntil = wall + 4L * 60_000L, codeLockedAt = 1_700_000_000_000L, codeStep = 0), saved[key(paused)])

        // 「重启」：单调钟从头算，墙钟又走了 30 秒
        mono = 0L
        wall += 30_000L
        val second = PairLockoutGate(now = { mono }, wallNow = { wall })
        second.restore(saved)
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 3L * 60_000L + 30_000L), second.cooldown(paused, PairMethod.CODE))
        assertEquals(null, second.cooldown(paused, PairMethod.TOKEN))
        assertEquals(null, second.cooldown(kicked, PairMethod.CODE))
        assertEquals(null, second.cooldown(kicked, PairMethod.TOKEN))
        assertEquals(1, second.trackedHostCount)

        // 恢复之后又收到一次 pair-locked：接着阶梯加倍（第二次是 10 分钟）
        mono = 30_000L
        second.lockCode(paused)
        assertEquals(10L * 60_000L, second.remainingMs(paused, PairMethod.CODE))
    }

    @Test
    fun `cooldowns that expired while the app was not running are not restored`() {
        var mono = 0L
        var wall = 1_700_000_000_000L
        val gate = PairLockoutGate(now = { mono }, wallNow = { wall })
        val gone = target()
        gate.lockCode(gone)
        val saved = gate.snapshot() // 暂停 5 分钟
        // App 过了 10 分钟才再打开
        wall += 10L * 60_000L
        val reopened = PairLockoutGate(now = { 0L }, wallNow = { wall })
        reopened.restore(saved)
        assertEquals(null, reopened.cooldown(gone, PairMethod.CODE))
        assertEquals(0, reopened.trackedHostCount)
    }

    @Test
    fun `a pair-lockout is saved too and restored with the time that is left`() {
        var mono = 0L
        var wall = 1_700_000_000_000L
        val first = PairLockoutGate(now = { mono }, wallNow = { wall })
        val host = target(room = "waitabcdefghijk")
        first.lockout(host)
        mono = 10_000L
        wall += 10_000L
        val saved = first.snapshot()
        assertEquals(PairCooldownRecord(lockoutUntil = wall + 20_000L, codeUntil = 0, codeLockedAt = 0, codeStep = -1), saved[key(host)])
        val restarted = PairLockoutGate(now = { 0L }, wallNow = { wall })
        restarted.restore(saved)
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 20_000L), restarted.cooldown(host, PairMethod.TOKEN))
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 20_000L), restarted.cooldown(host, PairMethod.CODE))
    }

    @Test
    fun `records left by a wrong system clock are not restored`() {
        var mono = 0L
        var wall = 1_700_000_000_000L
        val first = PairLockoutGate(now = { mono }, wallNow = { wall })
        val host = target()
        first.lockCode(host) // 存盘时系统时间是对的
        val saved = first.snapshot()
        // 重启之后系统时间还没有对上（回到了 1970 年）：剩下的时间长得不可能，不恢复
        val restarted = PairLockoutGate(now = { 0L }, wallNow = { 0L })
        restarted.restore(saved)
        assertEquals(null, restarted.cooldown(host, PairMethod.CODE))
        assertEquals(0, restarted.trackedHostCount)
    }

    @Test
    fun `a lockout and a code pause are both restored with the time that is left`() {
        var mono = 0L
        val wall = 1_700_000_000_000L
        val gate = PairLockoutGate(now = { mono }, wallNow = { wall })
        val host = target(room = "bothabcdefghijk")
        gate.restore(
            mapOf(
                key(host) to PairCooldownRecord(lockoutUntil = wall + 20_000L, codeUntil = wall + 4L * 60_000L, codeLockedAt = wall - 60_000L, codeStep = 0),
            ),
        )
        assertEquals(PairCooldown(PairCooldownKind.LOCKOUT, 20_000L), gate.cooldown(host, PairMethod.TOKEN))
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 4L * 60_000L), gate.cooldown(host, PairMethod.CODE))
        // 配对成功只解除 pair-lockout；pair-locked 接着等
        mono = 10_000L
        gate.clearLockout(host)
        assertEquals(null, gate.cooldown(host, PairMethod.TOKEN))
        assertEquals(PairCooldown(PairCooldownKind.CODE_LOCKED, 4L * 60_000L - 10_000L), gate.cooldown(host, PairMethod.CODE))
    }

    @Test
    fun `without a wall clock nothing is saved or restored`() {
        val host = target()
        gate.lockout(host)
        assertEquals(emptyMap<String, PairCooldownRecord>(), gate.snapshot())
        gate.restore(mapOf(key(host) to PairCooldownRecord(lockoutUntil = 0, codeUntil = 1, codeLockedAt = 0, codeStep = 0)))
        assertEquals(1, gate.trackedHostCount)
        assertEquals(30_000L, gate.remainingMs(host, PairMethod.CODE))
    }

    @Test
    fun `every change is reported once so the app knows when to save`() {
        var changes = 0
        val reporting = PairLockoutGate(now = { clock }, onChanged = { changes++ })
        val host = target()
        reporting.clearLockout(host) // 本来就没有冷却：不算变化
        reporting.prune()
        reporting.cooldown(host, PairMethod.CODE)
        assertEquals(0, changes)
        reporting.lockout(host)
        assertEquals(1, changes)
        reporting.clearLockout(host)
        assertEquals(2, changes)
        reporting.lockCode(host)
        assertEquals(3, changes)
        clock = 5L * 60_000L
        reporting.prune() // 过期的记录被清掉
        assertEquals(4, changes)
        assertEquals(0, reporting.trackedHostCount)
    }
}
