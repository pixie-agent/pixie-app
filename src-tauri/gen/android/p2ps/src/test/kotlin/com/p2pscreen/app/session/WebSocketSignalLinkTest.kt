package com.p2pscreen.app.session

import com.p2pscreen.core.protocol.SignalLink
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 起一个真实的 WebSocket 服务端，验证信令连接的握手、消息顺序和关闭：
 * 服务端主动关闭时手机必须马上回应，会话流程才能立刻拿到关闭码（而不是等服务端超时断开 TCP）。
 */
class WebSocketSignalLinkTest {
    /** 手机一侧收到的回调。 */
    private class Recorder : SignalLink.Listener {
        val done = CountDownLatch(1)
        val messages = ArrayList<String>()
        @Volatile var closeCode = -1
        @Volatile var closeReason: String? = null
        @Volatile var failure: Throwable? = null

        /** 握手阶段被拒绝时的 HTTP 状态码；没有发生时为 -1。 */
        @Volatile var handshakeStatus = -1

        override fun onOpen() = Unit

        override fun onMessage(text: String) {
            messages += text
        }

        override fun onClosed(code: Int, reason: String?) {
            closeCode = code
            closeReason = reason
            done.countDown()
        }

        override fun onFailure(error: Throwable) {
            failure = error
            done.countDown()
        }

        override fun onHandshakeRejected(httpStatus: Int, error: Throwable) {
            handshakeStatus = httpStatus
            failure = error
            done.countDown()
        }
    }

    /** 服务端：握手成功后发 [toSend]，然后按 [closeCode] 主动关闭，并记下手机回应的关闭码。 */
    private class Server(private val toSend: List<String>, private val closeCode: Int, private val closeReason: String) : WebSocketListener() {
        val acknowledged = CountDownLatch(1)
        val opened = CountDownLatch(1)
        @Volatile var ackCode = -1
        @Volatile var ackReason: String? = null
        @Volatile var received = ArrayList<String>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.countDown()
            for (text in toSend) webSocket.send(text)
            if (closeCode != 0) webSocket.close(closeCode, closeReason)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received += text
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            ackCode = code
            ackReason = reason
            acknowledged.countDown()
            webSocket.close(code, reason)
        }
    }

    private fun handshake(server: MockWebServer, listener: WebSocketListener) {
        server.enqueue(MockResponse().withWebSocketUpgrade(listener))
    }

    private fun linkTo(server: MockWebServer, recorder: Recorder): WebSocketSignalLink =
        WebSocketSignalLink(recorder, post = { task -> task() }).also { it.connect(server.url("/signal").toString()) }

    private fun await(latch: CountDownLatch, what: String) {
        assertTrue("等了 5 秒还没有等到：$what", latch.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `every signal link uses one shared OkHttp client with the protocol timeouts`() {
        // 每次连接、每次自动重连都新建一条信令连接，但它们共用一个 client：线程池和连接池不再每条各建一套、用完不释放。
        val first = WebSocketSignalLink(Recorder(), post = { task -> task() })
        val second = WebSocketSignalLink(Recorder(), post = { task -> task() })
        assertTrue(first.client === second.client)
        assertTrue(first.client === WebSocketSignalLink.sharedClient())
        assertEquals(10_000, first.client.connectTimeoutMillis)
        assertEquals(90_000, first.client.readTimeoutMillis)
        // 共用的 client 上连续建立、关闭几条连接，每一条都照常收到消息。
        repeat(3) {
            MockWebServer().use { server ->
                handshake(server, Server(listOf("welcome"), 1000, "bye"))
                val recorder = Recorder()
                linkTo(server, recorder)
                await(recorder.done, "第 ${it + 1} 条连接 onClosed")
                assertEquals(listOf("welcome"), recorder.messages)
            }
        }
    }

    @Test
    fun `messages sent before a server close arrive first, then the close code`() {
        // Worker 拒绝连接的做法：先发一条 error，紧接着用约定的关闭码关闭。
        MockWebServer().use { server ->
            val backend = Server(listOf("""{"type":"error","code":"unauthorized"}"""), 4003, "unauthorized")
            handshake(server, backend)
            val recorder = Recorder()
            linkTo(server, recorder)

            await(recorder.done, "onClosed")
            assertEquals(listOf("""{"type":"error","code":"unauthorized"}"""), recorder.messages)
            assertEquals(4003, recorder.closeCode)
            assertEquals("unauthorized", recorder.closeReason)
            assertNull(recorder.failure)
            // 手机回应了关闭，而且带回了同样的码；不回应的话服务端会一直挂着。
            await(backend.acknowledged, "手机回应关闭帧")
            assertEquals(4003, backend.ackCode)
            assertEquals("unauthorized", backend.ackReason)
        }
    }

    @Test
    fun `every protocol close code is passed through`() {
        val reasons = mapOf(
            4000 to "bad request", 4001 to "room already has a host", 4002 to "room full",
            4003 to "unauthorized", 4004 to "rate limited", 4005 to "idle timeout", 4006 to "message too big",
        )
        for ((code, reason) in reasons) {
            MockWebServer().use { server ->
                val backend = Server(emptyList(), code, reason)
                handshake(server, backend)
                val recorder = Recorder()
                linkTo(server, recorder)

                await(recorder.done, "onClosed ($code)")
                assertNull("close $code", recorder.failure)
                assertEquals(code, recorder.closeCode)
                assertEquals(reason, recorder.closeReason)
                await(backend.acknowledged, "手机回应关闭帧 ($code)")
                assertEquals(code, backend.ackCode)
            }
        }
    }

    @Test
    fun `a close started by the phone is not reported as a disconnect`() {
        MockWebServer().use { server ->
            val backend = Server(emptyList(), 0, "")
            handshake(server, backend)
            val recorder = Recorder()
            val link = linkTo(server, recorder)
            await(backend.opened, "服务端握手完成")

            link.close()
            // 服务端收到的是「离开」。
            await(backend.acknowledged, "服务端收到离开")
            assertEquals(1000, backend.ackCode)
            assertEquals("leave", backend.ackReason)
            // 手机这边不会再把它当成连接中断来报告。
            assertEquals(false, recorder.done.await(700, TimeUnit.MILLISECONDS))
            assertEquals(-1, recorder.closeCode)
        }
    }

    @Test
    fun `a server that cannot be reached is reported as a failure`() {
        MockWebServer().use { server ->
            val url = server.url("/signal").toString()
            server.shutdown()
            val recorder = Recorder()
            WebSocketSignalLink(recorder, post = { task -> task() }).connect(url)

            await(recorder.done, "onFailure")
            assertNotNull(recorder.failure)
            assertEquals(-1, recorder.closeCode)
            assertEquals(-1, recorder.handshakeStatus)
        }
    }

    @Test
    fun `a handshake rejected with an HTTP status reports that status`() {
        // 协议附录 B.3：参数不合法回 400，信令服务没有配置好回 503。连接没有建立，只有状态码可报。
        for (status in listOf(400, 503)) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status).setBody("""{"type":"error","code":"unavailable"}"""))
                val recorder = Recorder()
                linkTo(server, recorder)

                await(recorder.done, "onHandshakeRejected ($status)")
                assertEquals(status, recorder.handshakeStatus)
                assertNotNull(recorder.failure)
                assertEquals(-1, recorder.closeCode)
                assertTrue(recorder.messages.toString(), recorder.messages.isEmpty())
            }
        }
    }

    @Test
    fun `a listener that ignores handshake rejections still hears about the failure`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
            val heard = CountDownLatch(1)
            var heardStatus = -1
            val plain = object : SignalLink.Listener {
                override fun onOpen() = Unit
                override fun onMessage(text: String) = Unit
                override fun onClosed(code: Int, reason: String?) = Unit
                override fun onFailure(error: Throwable) {
                    heard.countDown()
                }

                override fun onHandshakeRejected(httpStatus: Int, error: Throwable) {
                    heardStatus = httpStatus
                    super.onHandshakeRejected(httpStatus, error)
                }
            }
            WebSocketSignalLink(plain, post = { task -> task() }).connect(server.url("/signal").toString())

            await(heard, "默认实现把握手被拒绝当成连接失败")
            assertEquals(400, heardStatus)
        }
    }

    @Test
    fun `text messages are delivered in order`() {
        MockWebServer().use { server ->
            val backend = Server(listOf("welcome", "joined", "forwarded"), 1000, "bye")
            handshake(server, backend)
            val recorder = Recorder()
            linkTo(server, recorder)

            await(recorder.done, "onClosed")
            assertEquals(listOf("welcome", "joined", "forwarded"), recorder.messages)
            assertEquals(1000, recorder.closeCode)
        }
    }
}
