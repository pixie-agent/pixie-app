package com.p2pscreen.core.input

/** 控制面板上某个修饰键的状态。 */
enum class ModifierMode {
    /** 没有按下。 */
    OFF,

    /** 单击一次：只作用于下一个按键或点击，用完自动失效（随事件带 `mods`，不单独发消息）。 */
    LATCHED,

    /** 快速点两次：一直保持到再点一次（用 `modifier` 消息让宿主保持）。 */
    LOCKED,
}

/**
 * 界面上可切换的修饰键状态机（不产生任何事件，事件由 [KeyboardController] 发出）。
 *
 * 点一次进入 [ModifierMode.LATCHED]；在 [lockDoubleTapMs] 内再点一次进入 [ModifierMode.LOCKED]；
 * 超过这个时间再点一次则直接关闭；[ModifierMode.LOCKED] 状态下点一次关闭。
 */
class ModifierLatches(private val lockDoubleTapMs: Long = DEFAULT_LOCK_DOUBLE_TAP_MS) {
    private val latched = LinkedHashSet<Modifier>()
    private val locked = LinkedHashSet<Modifier>()
    private val latchedAt = HashMap<Modifier, Long>()

    /** 当前只作用于下一次按键 / 点击的修饰键。 */
    val latchedModifiers: Set<Modifier> get() = latched

    /** 当前保持按下的修饰键。 */
    val lockedModifiers: Set<Modifier> get() = locked

    /** 当前生效的全部修饰键（LATCHED + LOCKED）。 */
    val active: Set<Modifier> get() = latched + locked

    val isEmpty: Boolean get() = latched.isEmpty() && locked.isEmpty()

    fun mode(mod: Modifier): ModifierMode = when {
        mod in locked -> ModifierMode.LOCKED
        mod in latched -> ModifierMode.LATCHED
        else -> ModifierMode.OFF
    }

    /**
     * 用户点了一下修饰键。
     *
     * @return `true` 表示现在开始保持（应发 `modifier down:true`），
     *         `false` 表示取消保持（应发 `modifier down:false`），
     *         `null` 表示只在粘滞和关闭之间变化，不需要发消息。
     */
    fun tap(mod: Modifier, now: Long): Boolean? {
        val latchedSince = latchedAt[mod]
        return when (mode(mod)) {
            ModifierMode.OFF -> {
                latched += mod
                latchedAt[mod] = now
                null
            }
            ModifierMode.LATCHED -> {
                latched -= mod
                latchedAt.remove(mod)
                if (latchedSince != null && now - latchedSince <= lockDoubleTapMs) {
                    locked += mod
                    true
                } else {
                    null
                }
            }
            ModifierMode.LOCKED -> {
                locked -= mod
                false
            }
        }
    }

    /** 用掉全部 LATCHED（它们已经作用在一个按键 / 点击上了）。LOCKED 的保持不变。 */
    fun consumeLatches() {
        latched.clear()
        latchedAt.clear()
    }

    /** 全部清除，不产生事件。 */
    fun clear() {
        latched.clear()
        locked.clear()
        latchedAt.clear()
    }

    companion object {
        const val DEFAULT_LOCK_DOUBLE_TAP_MS = 350L
    }
}
