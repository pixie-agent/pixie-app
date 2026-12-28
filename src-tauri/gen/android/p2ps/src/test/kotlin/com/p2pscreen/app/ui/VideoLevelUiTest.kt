package com.p2pscreen.app.ui

import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 自动画质换档时手机上的提示（见 [VideoLevelUi]）：什么时候提示、提示多久、固定档位不提示、「更多」菜单里的档位。
 * 时钟、重画和延时都是假的。
 */
class VideoLevelUiTest {
    private var now = 0L
    private val refreshed = ArrayList<Long>()
    private val scheduled = ArrayList<Pair<Long, () -> Unit>>()

    private val ui = VideoLevelUi(
        down = { "画质自动降为 $it" },
        up = { "画质自动恢复到 $it" },
        now = { now },
        refresh = { refreshed += now },
        schedule = { delayMs, run -> scheduled += delayMs to run },
        // i18n 后档位标签从外面给（生产环境是 SessionTexts.videoLevelLabel）；测试里按同样的规则拼。
        label = { v ->
            if (v.width * 9 == v.height * 16) "${v.height}p ${v.fps} 帧" else "${v.width}×${v.height} ${v.fps} 帧"
        },
    )

    private val top = VideoInfo(1920, 1080, 30)
    private val middle = VideoInfo(1280, 720, 15)
    private val bottom = VideoInfo(960, 540, 10)
    private val paired = SessionState(phase = SessionPhase.PAIRED)

    /** 会话状态变成 [s]、画质设置是 [q] 之后，状态条上显示的提示。RemoteActivity 画状态条时就是这么问的：只调 notice()。 */
    private fun shown(s: SessionState, q: QualityLevel = QualityLevel.AUTO): String? = ui.notice(s, q)

    @Test
    fun `只问状态条（不另外调 onState）：换档之后一问就是提示`() {
        // 2026-12-23 之前 RemoteActivity 先画状态条、后调 onState()，提示要等下一次状态变化（三秒一次的延迟数字更新）才出来，
        // 那时往往已经过了显示的时间。所以 notice() 自己先看一遍状态。
        assertNull(shown(paired.copy(video = top)))
        now = 1000
        assertEquals("画质自动降为 540p 10 帧", shown(paired.copy(video = bottom)))
        assertEquals("到时间（外加一点余量）之后重画一次", listOf(2550L), scheduled.map { it.first })
        assertNull("固定档位时不提示", shown(paired.copy(video = top), QualityLevel.HIGH))
    }

    @Test
    fun `刚连上之后的第一次报告不算换档：不提示；菜单里画质那一项带上档位`() {
        val s = paired.copy(video = bottom)
        assertNull(shown(s))
        assertEquals("画质：自动 · 540p 10 帧", ui.menuTitle("画质：自动", s, QualityLevel.AUTO))
    }

    @Test
    fun `降档：状态条提示两秒半，到时间后重新画一遍`() {
        assertNull(shown(paired.copy(video = top)))
        now = 10_000
        val s = paired.copy(video = bottom)
        assertEquals("画质自动降为 540p 10 帧", shown(s))
        assertEquals("到时间（外加一点余量）之后重画一次", listOf(2550L), scheduled.map { it.first })
        // 还没到时间：接着显示；到了：不显示了
        now = 12_499
        assertEquals("画质自动降为 540p 10 帧", shown(s))
        now = 12_500
        assertNull(shown(s))
        // 过期之后宿主又换了一次档：重新提示
        assertEquals("画质自动恢复到 1080p 30 帧", shown(paired.copy(video = top)))
        // 只降帧率（分辨率没变）也算降
        assertEquals("画质自动降为 1080p 15 帧", shown(paired.copy(video = VideoInfo(1920, 1080, 15))))
    }

    @Test
    fun `升档：另一种说法；一级一级升回来，每一级都提示`() {
        assertNull(shown(paired.copy(video = bottom)))
        now = 20_000
        assertEquals("画质自动恢复到 720p 15 帧", shown(paired.copy(video = middle)))
        now = 35_000
        assertEquals("画质自动恢复到 1080p 30 帧", shown(paired.copy(video = top)))
    }

    @Test
    fun `提示还没消失时会话状态又变了（延迟的数字更新、换档又报了一次）：接着显示，不重新计时`() {
        assertNull(shown(paired.copy(video = top)))
        now = 1000
        assertEquals("画质自动降为 540p 10 帧", shown(paired.copy(video = bottom, roundTripMs = 12)))
        now = 2000
        assertEquals("画质自动降为 540p 10 帧", shown(paired.copy(video = bottom, roundTripMs = 15)))
        now = 3499
        assertEquals("画质自动降为 540p 10 帧", shown(paired.copy(video = bottom, roundTripMs = 15)))
        now = 3500
        assertNull("还是从第一次换档算起的两秒半", shown(paired.copy(video = bottom, roundTripMs = 15)))
        assertEquals("只为第一次换档排了一次重画", 1, scheduled.size)
    }

    @Test
    fun `固定档位（高、中、低）由用户定：不提示，菜单里也不带档位`() {
        assertNull(shown(paired.copy(video = top), QualityLevel.HIGH))
        now = 1000
        val s = paired.copy(video = bottom)
        assertNull(shown(s, QualityLevel.HIGH))
        assertEquals("画质：高（1080p）", ui.menuTitle("画质：高（1080p）", s, QualityLevel.HIGH))
        // 从固定档位切回自动：之后的第一次报告不算换档
        assertNull(shown(s, QualityLevel.AUTO))
        assertEquals("画质：自动 · 540p 10 帧", ui.menuTitle("画质：自动", s, QualityLevel.AUTO))
        assertEquals(0, scheduled.size)
    }

    @Test
    fun `断开、暂停之后再连上：之前的档位忘掉，状态条不显示提示`() {
        assertNull(shown(paired.copy(video = top)))
        now = 1000
        val s = paired.copy(video = bottom)
        assertEquals("画质自动降为 540p 10 帧", shown(s))
        // 连接断了（会话结束）：提示不显示，菜单里也不带档位
        val ended = paired.copy(phase = SessionPhase.ENDED, video = bottom)
        assertNull(shown(ended))
        assertEquals("画质：自动", ui.menuTitle("画质：自动", ended, QualityLevel.AUTO))
        // 重新连上，宿主再报告一次：不算换档
        now = 5000
        assertNull(shown(s))
    }

    @Test
    fun `宿主不再报告档位（video 没有了）：提示撤掉，菜单里不带档位`() {
        assertNull(shown(paired.copy(video = top)))
        now = 1000
        assertEquals("画质自动降为 540p 10 帧", shown(paired.copy(video = bottom)))
        assertNull(shown(paired))
        assertEquals("画质：自动", ui.menuTitle("画质：自动", paired, QualityLevel.AUTO))
    }
}
