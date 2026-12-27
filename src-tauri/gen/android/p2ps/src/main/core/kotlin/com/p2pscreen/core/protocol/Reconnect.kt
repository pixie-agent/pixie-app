package com.p2pscreen.core.protocol

/** Trickle ICE：candidate 可能在对应的 offer / answer 之前到达，必须先缓存，等 setRemoteDescription 之后再添加。 */
class CandidateBacklog<T> {
    private val pending = ArrayList<T>()
    private var remoteDescriptionSet = false

    val size: Int get() = pending.size

    /**
     * 远端描述已经设置好时直接应用 [candidate]，否则缓存起来。
     * @return true 表示立即应用了，false 表示已缓存
     */
    fun add(candidate: T, apply: (T) -> Unit): Boolean {
        if (remoteDescriptionSet) {
            apply(candidate)
            return true
        }
        pending += candidate
        return false
    }

    /** setRemoteDescription 成功后调用：之后到达的 candidate 直接应用，之前缓存的一次性应用。 */
    fun onRemoteDescriptionSet(apply: (T) -> Unit) {
        remoteDescriptionSet = true
        if (pending.isEmpty()) return
        val queued = pending.toList()
        pending.clear()
        for (candidate in queued) apply(candidate)
    }

    fun clear() {
        pending.clear()
        remoteDescriptionSet = false
    }
}

/** 断线重连的退避节奏：1 s、2 s、4 s、8 s、8 s……最多 [maxAttempts] 次。 */
class ReconnectPolicy(
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val baseDelayMs: Long = 1000,
    val maxDelayMs: Long = 8000,
) {
    private var attempt = 0

    /** 当前是第几次重连（从 1 开始）。 */
    val attemptNumber: Int get() = attempt

    /** 还能重连时返回下一次重连前要等待的毫秒数并计数；次数用完返回 null。 */
    fun nextDelayMs(): Long? {
        if (attempt >= maxAttempts) return null
        val delay = minOf(maxDelayMs, baseDelayMs shl minOf(attempt, 20))
        attempt++
        return delay
    }

    /** 连接成功过：重新开始计数。 */
    fun reset() {
        attempt = 0
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
    }
}
