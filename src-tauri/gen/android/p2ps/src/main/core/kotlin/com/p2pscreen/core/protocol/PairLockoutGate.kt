package com.p2pscreen.core.protocol

/** 冷却的种类：哪一种配对方式被挡住，决定给用户看的说明和哪些连接还能发起。 */
enum class PairCooldownKind {
    /** 这一条连接上配对失败了 5 次（`bye pair-lockout`）：两种配对方式都至少等 30 秒。 */
    LOCKOUT,

    /** 宿主暂停接受配对码（`bye pair-locked`）：只有配对码不能用，令牌不受影响。 */
    CODE_LOCKED,
}

/** 一次还没结束的冷却：种类和还要等多久（毫秒）。 */
data class PairCooldown(val kind: PairCooldownKind, val remainingMs: Long)

/**
 * 一台电脑的冷却存档，时刻都用墙钟（epoch 毫秒）记。冷却要跨进程生效：被宿主暂停之后，
 * App 在后台被系统回收、或者用户手动重开，都不应该把「至少等 5 分钟」重新从头算（见 [PairLockoutGate.snapshot]）。
 *
 * @property lockoutUntil pair-lockout 的截止时刻；0 表示没有
 * @property codeUntil pair-locked 的截止时刻；0 表示没有
 * @property codeLockedAt 上一次 pair-locked 的时刻；0 表示还没有被暂停过
 * @property codeStep 上一次 pair-locked 在阶梯上的档位
 */
data class PairCooldownRecord(
    val lockoutUntil: Long,
    val codeUntil: Long,
    val codeLockedAt: Long,
    val codeStep: Int,
)

/**
 * 被宿主拒绝配对之后的冷却（PROTOCOL.md 第 6 节）。冷却按宿主记（信令地址 + 房间），只挡住再次连同一台电脑。
 *
 * 两种冷却分开记：
 *
 * - **pair-lockout**（[lockout]）：这一条连接上配对失败了 5 次。两种配对方式都至少等 30 秒。
 *   新开一条连接就多得到 5 次尝试机会；等够 30 秒是协议的要求，也给用户留出核对配对码的时间。
 * - **pair-locked**（[lockCode]）：宿主因为配对码被猜了太多次，暂停接受配对码方式的配对。
 *   只挡配对码，用令牌配对不受影响。宿主每次暂停最短 5 分钟，1 小时内每再暂停一次就加倍
 *   （5、10、20、40、60 分钟），但没有告诉手机还要等多久，所以手机按同样的节奏等：
 *   重试后仍然收到 pair-locked 就再等加倍的时间。
 *
 * 冷却存在内存里。要在进程重启之后接着等，给 [wallNow] 和 [onChanged]：每次冷却有变化时用 [snapshot]
 * 取出还在生效的冷却去存盘，启动时用 [restore] 放回来。
 *
 * @property now 单调时钟（毫秒）
 * @property lockoutCooldownMs pair-lockout 的冷却时长
 * @property lockedStepsMs pair-locked 的阶梯：第 n 次暂停等第 n 项，超出取最后一项
 * @property repeatWindowMs 距上一次 pair-locked 超过这么久，再被暂停就从阶梯的第一档重新开始
 * @property wallNow 墙钟（epoch 毫秒）；没有它 [snapshot] 为空、[restore] 不做任何事
 * @property onChanged 冷却变了（新增、解除、过期的记录被清掉）之后调用，在持有锁的情况下、在调用线程上执行
 */
class PairLockoutGate(
    private val now: () -> Long,
    private val lockoutCooldownMs: Long = SessionReducer.PAIR_LOCKOUT_COOLDOWN_MS,
    private val lockedStepsMs: List<Long> = SessionReducer.PAIR_LOCKED_COOLDOWN_STEPS_MS,
    private val repeatWindowMs: Long = REPEAT_WINDOW_MS,
    private val wallNow: (() -> Long)? = null,
    private val onChanged: (() -> Unit)? = null,
) {
    private class Entry {
        /** pair-lockout：到这个时刻为止两种方式都不能用（0 表示没有）。 */
        var lockoutUntil = 0L

        /** pair-locked：到这个时刻为止不能配对码（0 表示没有）。 */
        var codeUntil = 0L

        /** 上一次 pair-locked 的时刻；[NEVER] 表示还没被暂停过。 */
        var codeLockedAt = NEVER

        /** 上一次 pair-locked 在阶梯上的档位。 */
        var codeStep = -1
    }

    private val hosts = HashMap<String, Entry>()

    /** 宿主用 `bye pair-lockout` 断开了会话：从现在起 [lockoutCooldownMs] 之内不再连这台电脑。 */
    @Synchronized
    fun lockout(target: ConnectTarget) {
        entry(hostKey(target)).lockoutUntil = now() + lockoutCooldownMs
        changed()
    }

    /**
     * 宿主用 `bye pair-locked` 暂停接受配对码：从现在起一段时间内不用配对码连这台电脑。
     * 1 小时内每再被暂停一次，等待时间加倍，最长 [lockedStepsMs] 的最后一项。
     */
    @Synchronized
    fun lockCode(target: ConnectTarget) {
        val t = now()
        val e = entry(hostKey(target))
        val step = if (t - e.codeLockedAt > repeatWindowMs) 0 else e.codeStep + 1
        e.codeStep = step.coerceIn(0, lockedStepsMs.lastIndex)
        e.codeLockedAt = t
        e.codeUntil = t + lockedStepsMs[e.codeStep]
        changed()
    }

    /**
     * 距离可以用 [method] 再连 [target] 还有多久（毫秒）；不受冷却影响时为 0。
     * `pair-locked` 的冷却不挡令牌方式的配对。
     */
    @Synchronized
    fun remainingMs(target: ConnectTarget, method: PairMethod): Long = cooldown(target, method)?.remainingMs ?: 0L

    /**
     * 用 [method] 配对 [target] 现在被哪种冷却挡住、还要等多久；不受影响时为 null。
     * pair-lockout 两种方式都挡；pair-locked 只在 [method] 是配对码时才算数。
     * 两个同时生效时报还要等得更久的那一个：等够它，另一个自然也过了（[remainingMs] 是两者中较大的）。
     */
    @Synchronized
    fun cooldown(target: ConnectTarget, method: PairMethod): PairCooldown? {
        val e = hosts[hostKey(target)] ?: return null
        val t = now()
        val lockout = e.lockoutUntil - t
        val codeLocked = if (method == PairMethod.CODE) e.codeUntil - t else 0L
        return when {
            lockout <= 0 && codeLocked <= 0 -> null
            codeLocked > lockout -> PairCooldown(PairCooldownKind.CODE_LOCKED, codeLocked)
            else -> PairCooldown(PairCooldownKind.LOCKOUT, lockout)
        }
    }

    /** 配对成功了：这一条连接上的失败次数在宿主那边已经不再重要，解除 pair-lockout 的冷却。 */
    @Synchronized
    fun clearLockout(target: ConnectTarget) {
        val e = hosts[hostKey(target)] ?: return
        if (e.lockoutUntil <= 0L) return
        e.lockoutUntil = 0L
        changed()
    }

    /** 丢掉已经过期的记录，免得连过的电脑越记越多。 */
    @Synchronized
    fun prune() {
        val t = now()
        if (hosts.entries.removeAll { (_, e) -> e.lockoutUntil <= t && e.codeUntil <= t }) changed()
    }

    /** 目前记着多少台电脑（测试用）。 */
    internal val trackedHostCount: Int
        @Synchronized get() = hosts.size

    /**
     * 还在生效的冷却，时刻换成墙钟，用来存盘。已经过去的部分不写。
     * 没有给 [wallNow] 时为空。
     */
    @Synchronized
    fun snapshot(): Map<String, PairCooldownRecord> {
        prune()
        val wall = wallNow?.invoke() ?: return emptyMap()
        val t = now()
        // 墙钟 − 单调钟：存盘和恢复时各算一次，中间经过的时间按单调钟走，不受改系统时间影响。
        val offset = wall - t
        return hosts.mapNotNull { (key, e) ->
            if (e.lockoutUntil <= t && e.codeUntil <= t) {
                null
            } else {
                key to PairCooldownRecord(
                    lockoutUntil = if (e.lockoutUntil > t) e.lockoutUntil + offset else 0L,
                    codeUntil = if (e.codeUntil > t) e.codeUntil + offset else 0L,
                    codeLockedAt = if (e.codeLockedAt == NEVER) 0L else e.codeLockedAt + offset,
                    codeStep = e.codeStep,
                )
            }
        }.toMap()
    }

    /**
     * 把存盘的冷却放回来，剩下的时间接着算；已经过期的不再恢复。
     * 剩下的时间比协议里最长的冷却（60 分钟）还多的记录不恢复：那只可能是存盘或恢复的时候系统时间不对，
     * 这种记录不可信。大不了再连一次，宿主会再告诉一次。
     * 没有给 [wallNow] 时不做任何事。
     */
    @Synchronized
    fun restore(records: Map<String, PairCooldownRecord>) {
        val wall = wallNow?.invoke() ?: return
        val t = now()
        fun remaining(deadline: Long): Long? {
            if (deadline <= 0L) return 0L
            val left = deadline - wall
            return when {
                left <= 0L -> 0L
                left > MAX_COOLDOWN_MS -> null
                else -> left
            }
        }
        for ((key, r) in records) {
            val lockoutLeft = remaining(r.lockoutUntil) ?: continue
            val codeLeft = remaining(r.codeUntil) ?: continue
            if (lockoutLeft <= 0L && codeLeft <= 0L) continue
            val e = entry(key)
            if (lockoutLeft > 0L) e.lockoutUntil = maxOf(e.lockoutUntil, t + lockoutLeft)
            if (codeLeft > 0L) {
                e.codeUntil = maxOf(e.codeUntil, t + codeLeft)
                // 阶梯跟着存档走：之后再收到 pair-locked 要接着加倍。
                e.codeStep = maxOf(e.codeStep, r.codeStep)
                if (r.codeLockedAt > 0L) {
                    val sincePause = (wall - r.codeLockedAt).coerceAtLeast(0L)
                    e.codeLockedAt = maxOf(e.codeLockedAt, t - sincePause)
                }
            }
        }
    }

    private fun changed() {
        onChanged?.invoke()
    }

    /** 令牌、访客凭据、设备名都可能变，不算「另一台电脑」。 */
    private fun hostKey(target: ConnectTarget) = "${target.signalingAddress}|${target.room}"

    private fun entry(key: String): Entry = hosts.getOrPut(key, { Entry() })

    private companion object {
        const val REPEAT_WINDOW_MS = 60L * 60_000L

        /** 协议里最长的冷却（pair-locked 的最后一档）。 */
        const val MAX_COOLDOWN_MS = 60L * 60_000L
        const val NEVER = Long.MIN_VALUE / 4
    }
}
