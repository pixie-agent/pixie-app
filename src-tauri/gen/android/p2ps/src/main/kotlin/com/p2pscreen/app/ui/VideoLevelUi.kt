package com.p2pscreen.app.ui

import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.VideoInfo

/**
 * 画质的自动档换了档位时，手机上怎么提示（PROTOCOL.md 8.3 的 host-state.video、9.2 的自动档）。
 *
 * 电脑那边的线路变差时，自动档会先把帧率降下来、再降分辨率；线路好转再一级一级升回去。宿主每换一次档位，
 * 就把此刻发来的画面（分辨率、帧率上限）告诉手机。这里拿它做两件事：
 * - 换档之后的一小会儿，状态条上先说「画质自动降为 540p 10 帧」／「画质自动恢复到 720p 15 帧」，
 *   免得画面忽然变糊让人以为出了故障；
 * - 「更多」菜单里画质那一项的标题后面带上此刻的档位。
 *
 * 只在画质设置是「自动」时才有：固定档位（高 / 中 / 低）由用户定，宿主不报告档位。
 * 刚连上（或者刚从固定档位切回自动）之后的第一次报告不算「换档」，不提示。
 * 字符串、时钟和怎么回到主线程都从外面给，这个类本身可以在单元测试里直接跑。
 */
internal class VideoLevelUi(
    private val down: (level: String) -> String,
    private val up: (level: String) -> String,
    private val now: () -> Long,
    /** 提示到时间之后重新画一遍状态条。 */
    private val refresh: () -> Unit,
    private val schedule: (delayMs: Long, run: () -> Unit) -> Unit,
    /** 提示显示多久。 */
    private val lingerMs: Long = LINGER_MS,
    /** 档位给人看的标签（本地语言文案；原来直接用 core 的 VideoInfo.label，i18n 后从外面给）。 */
    private val label: (VideoInfo) -> String,
) {
    /** 上一次看到的档位；null 表示现在不在自动档上，或者宿主还没有报告过。 */
    private var seen: VideoInfo? = null
    private var notice: Pair<String, Long>? = null // 提示的文字、显示到什么时候

    /**
     * 会话状态变了调用一次。[quality] 是此刻生效的画质设置。
     * 画状态条的人只管调 [notice]：它会先调用这里，同一个状态多给几次没有影响。
     */
    fun onState(next: SessionState, quality: QualityLevel) {
        if (next.phase != SessionPhase.PAIRED || quality != QualityLevel.AUTO) {
            seen = null
            notice = null
            return
        }
        val before = seen
        val video = next.video
        seen = video
        if (video == null) {
            notice = null
            return
        }
        // 和上一份一样（例如只是延迟的数字变了）：接着显示原来的提示，不用重新计时
        if (before == null || video == before) return
        val text = if (video.isLowerThan(before)) down(label(video)) else up(label(video))
        notice = text to now() + lingerMs
        schedule(lingerMs + EXPIRE_SLACK_MS) { refresh() }
    }

    /**
     * 状态条上此刻要先显示的换档提示；没有就返回 null。[quality] 是此刻生效的画质设置。
     *
     * 先让 [onState] 看一遍 [state] 再回答：画状态条的人不用记「先调 onState 再画」的顺序。
     * 2026-12-23 之前 RemoteActivity 是先画状态条、后调 onState，换档的提示要等下一次状态变化（三秒一次的延迟数字更新）
     * 才画得出来，那时往往已经过了显示的时间。在模拟器上核对到的是：有的提示晚一两秒、只闪一下，有的一次也不显示。
     */
    fun notice(state: SessionState, quality: QualityLevel): String? {
        onState(state, quality)
        val (text, until) = notice ?: return null
        if (state.phase != SessionPhase.PAIRED || now() >= until) {
            notice = null
            return null
        }
        return text
    }

    /** 「更多」菜单里画质那一项的标题：自动档上宿主报告过档位时，在 [base] 后面带上它。 */
    fun menuTitle(base: String, state: SessionState, quality: QualityLevel): String {
        val video = state.video
        return if (quality == QualityLevel.AUTO && state.phase == SessionPhase.PAIRED && video != null) base + SEPARATOR + label(video) else base
    }

    private fun VideoInfo.isLowerThan(other: VideoInfo): Boolean =
        width.toLong() * height < other.width.toLong() * other.height || fps < other.fps

    private companion object {
        /** 和「已连接」的停留时间一样。 */
        const val LINGER_MS = 2500L
        const val EXPIRE_SLACK_MS = 50L
        const val SEPARATOR = " · "
    }
}
