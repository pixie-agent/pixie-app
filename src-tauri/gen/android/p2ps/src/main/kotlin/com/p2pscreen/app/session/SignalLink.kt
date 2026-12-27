package com.p2pscreen.app.session

import com.p2pscreen.core.protocol.SignalLink
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * 信令 WebSocket（PROTOCOL.md 第 3 节）。接口 [SignalLink] 定义在 core 模块，会话流程只认那个接口；
 * 调试用内置的本地回环（见 debug 包）用内存管道实现同一个接口。
 *
 * 回调来自 OkHttp 的线程，这里通过 [post] 切到会话线程再通知 [listener]。
 */
class WebSocketSignalLink(
    private val listener: SignalLink.Listener,
    private val post: (() -> Unit) -> Unit,
    /** 整个 App 共用一个（[sharedClient]）。测试可以换成自己的。 */
    internal val client: OkHttpClient = sharedClient(),
) : SignalLink {
    private var socket: WebSocket? = null

    /** 我们主动关的：之后的 onClosed / onFailure 是自己造成的，不能再当成连接中断。 */
    @Volatile
    private var closedByUs = false

    override fun connect(url: String) {
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    post { listener.onOpen() }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    post { if (!closedByUs) listener.onMessage(text) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    post { if (!closedByUs) listener.onClosed(code, reason) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // 服务端主动关闭（发得太快 4004、消息太大 4006、空闲超时 4005 等）时必须在这里回应。
                    // OkHttp 不会自己回应；不回应的话对方会一直等我们的关闭帧，onClosed 也就迟迟不来
                    // （实测要等 30 秒，直到服务端自己放弃），期间会话流程拿不到关闭码。
                    // 回应之后 OkHttp 紧接着回调 onClosed。
                    //
                    // 回应时原样带上关闭码。OkHttp 只接受 1000..4999、原因不超过 123 字节，
                    // 遇到不合法的就退回普通的「离开」，免得在它的线程上抛异常。
                    val legal = code in 1000..4999 && reason.toByteArray(Charsets.UTF_8).size <= 123
                    if (legal) webSocket.close(code, reason) else webSocket.close(CODE_LEAVE, "leave")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // 握手阶段就被拒绝时 OkHttp 会带上那个 HTTP 响应（协议附录 B.3：400 参数不合法、503 服务没配置好）。
                    val status = response?.code
                    post {
                        if (closedByUs) return@post
                        if (status != null) listener.onHandshakeRejected(status, t) else listener.onFailure(t)
                    }
                }
            },
        )
    }

    override fun send(text: String): Boolean = !closedByUs && socket?.send(text) == true

    override fun close() {
        closedByUs = true
        socket?.close(CODE_LEAVE, "leave")
    }

    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 90L
        private const val CODE_LEAVE = 1000

        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                // 服务端每 25 秒左右会回一次 pong；90 秒没有任何帧说明连接已经死了。
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        /**
         * 整个 App 共用的那一个 OkHttp 客户端。每次连接、每次自动重连、每次从最近连接重连都会新建一条 [WebSocketSignalLink]；
         * 以前每条都自己新建一个 client，线程池和连接池用完不释放。现在共用一个，随第一条连接创建，之后一直复用。
         */
        fun sharedClient(): OkHttpClient = shared
    }
}
