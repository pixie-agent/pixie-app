package com.p2pscreen.app.debug

import com.p2pscreen.app.ui.RemoteActivity
import org.webrtc.PeerConnection

/** debug 构建的测试钩子在 release 里是空实现（见 debug 源集里的同名文件）。 */
object DebugHooks {
    fun attached(activity: RemoteActivity) = Unit

    fun detached(activity: RemoteActivity) = Unit

    /** debug 构建里记下建好的 PeerConnection 给延迟探针读统计；release 里什么都不做。 */
    @Suppress("UNUSED_PARAMETER")
    fun watch(pc: PeerConnection) = Unit

    /** debug 构建里把输入事件的处理过程写进日志；release 里什么都不做。 */
    inline fun trace(message: () -> String) = Unit

    /** debug 构建里有输入法调用的诊断日志；release 里没有这个开关。 */
    @Suppress("UNUSED_PARAMETER")
    inline fun imeTrace(message: () -> String) = Unit

    /** debug 构建里可以让连接收发不了 ICE 候选（模拟打洞失败）；release 里永远是 false。 */
    val blackholeIce: Boolean get() = false
}
