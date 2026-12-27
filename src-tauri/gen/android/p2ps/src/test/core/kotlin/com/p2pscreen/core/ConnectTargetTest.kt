package com.p2pscreen.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 配对地址 / 手动输入 → 信令 WebSocket 地址（PROTOCOL.md 第 2、3 节和附录 B）。 */
class ConnectTargetTest {
    private val room = "qwertyuiopasdfgh"
    private val token = "q3FZ7wL0eT9yK2mN4xRQ1A"
    private val ticket = "Fxs6IzGSqicaEVI2y20TMXjK9ZjcVHV2WGguTbpMChU"
    private val guest = "uvcizimoz3iwmnla"

    @Test
    fun `lan pairing url becomes a cleartext signaling url with the ticket`() {
        val t = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room&k=$token&n=My%20Mac", deviceName = "Pixel 7")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2&name=Pixel%207&t=$ticket", t.wsUrl)
        assertEquals(room, t.room)
        assertEquals(token, t.token)
        assertNull(t.guest)
        // 附录 B.1：票据是令牌的 HMAC，不是令牌本身
        assertEquals(ticket, t.ticket)
        assertFalse(t.wsUrl.contains(token))
        assertEquals("My Mac", t.hostName)
        assertEquals("192.168.1.3:8899", t.hostPort)
        assertEquals("ws://192.168.1.3:8899/signal", t.signalingAddress)
        assertEquals("My Mac", t.displayName)
        assertFalse(t.secure)
        assertEquals(CleartextUse.ALLOWED, ConnectTargetParser.cleartextUse(t))
    }

    @Test
    fun `lan address without a token has no ticket and pairs with a code`() {
        val t = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room&n=Mac")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2", t.wsUrl)
        assertNull(t.token)
        assertNull(t.ticket)
        assertEquals(CleartextUse.ALLOWED, ConnectTargetParser.cleartextUse(t))
    }

    @Test
    fun `internet pairing url passes the guest credential through and needs no ticket`() {
        val t = ConnectTargetParser.parse("https://screen.example.com/pair?r=$room&n=Mac&g=$guest", deviceName = "Pixel 7")
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2&name=Pixel%207&g=$guest", t.wsUrl)
        assertTrue(t.secure)
        assertNull("跨网络地址默认不带令牌，需要输入配对码", t.token)
        assertEquals(guest, t.guest)
        assertNull(t.ticket)
        assertEquals("screen.example.com", t.hostPort)
        assertEquals(CleartextUse.ALLOWED, ConnectTargetParser.cleartextUse(t))
    }

    @Test
    fun `a cross network address with a token does not hand the ticket to the signaling service`() {
        // 跨网络信令不校验票据（有 g 的连接都按持票对待），所以不把它交给跨网络的服务。
        val t = ConnectTargetParser.parse("https://screen.example.com/pair?r=$room&k=$token&g=$guest")
        assertEquals(token, t.token)
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2&g=$guest", t.wsUrl)
        assertNull(t.ticket)
    }

    @Test
    fun `the guest credential and the ticket never appear in the address written to logs`() {
        val internet = ConnectTargetParser.parse("https://screen.example.com/pair?r=$room&g=$guest")
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2&g=***", internet.redactedWsUrl)
        assertFalse(internet.redactedWsUrl.contains(guest))
        assertTrue("连接用的地址本身不变", internet.wsUrl.endsWith("&g=$guest"))

        val lan = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room&k=$token")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2&t=***", lan.redactedWsUrl)
        assertFalse(lan.redactedWsUrl.contains(ticket))
        assertFalse(lan.redactedWsUrl.contains(token))
        assertTrue(lan.wsUrl.endsWith("&t=$ticket"))

        // 只有一个字符时也要被换掉（解析器不接受这种凭据，所以直接构造）。
        val shortOne = internet.copy(wsUrl = "wss://screen.example.com/signal?r=$room&role=phone&v=2&g=a&t=b")
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2&g=***&t=***", shortOne.redactedWsUrl)

        // 宿主名字里的「g=」「t=」只是编码后的普通文字，不会被误换。
        val odd = ConnectTargetParser.parse("http://10.0.2.2:8797/pair?r=$room&n=a%20g%3Dx", deviceName = "a t=x")
        assertEquals("ws://10.0.2.2:8797/signal?r=$room&role=phone&v=2&name=a%20t%3Dx", odd.redactedWsUrl)
        assertEquals("ws://10.0.2.2:8797/signal?r=$room&role=phone&v=2&name=a%20t%3Dx", odd.wsUrl)

        // 既没有访客凭据也没有票据时地址原样可用。
        val plain = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room")
        assertEquals(plain.wsUrl, plain.redactedWsUrl)
    }

    @Test
    fun `v1 service keys are rejected with a hint to update the host`() {
        for (url in listOf(
            "https://screen.example.com/pair?r=$room&key=s3cret%2Bkey",
            "https://screen.example.com/pair?r=$room&n=Mac&key=k&k=$token",
            "wss://screen.example.com/signal?r=$room&key=",
        )) {
            try {
                val t = ConnectTargetParser.parse(url)
                fail("should reject '$url' but got ${t.wsUrl}")
            } catch (e: ConnectTargetException) {
                assertTrue(e.message ?: "", (e.message ?: "").contains("旧版电脑端"))
            }
        }
    }

    @Test
    fun `malformed guest credentials are rejected locally`() {
        for (bad in listOf("uvcizimoz3iwmnl1", "UVCIZIMOZ3IWMNLA", "uvcizimoz3iwmnlaa", "uvcizimoz3iwmnl", "abcdefgh23456789")) {
            try {
                ConnectTargetParser.parse("https://screen.example.com/pair?r=$room&g=$bad")
                fail("should reject '$bad'")
            } catch (e: ConnectTargetException) {
                assertTrue(e.message ?: "", (e.message ?: "").contains("访客凭据"))
            }
        }
    }

    @Test
    fun `a guest credential can be given separately when typing cross network details by hand`() {
        val t = ConnectTargetParser.parse("wss://screen.example.com/signal", room = room, guest = " $guest ")
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2&g=$guest", t.wsUrl)
        assertEquals(guest, t.guest)
        // 地址里自带的优先。
        val other = "abcdefghijklmnop"
        assertEquals(other, ConnectTargetParser.parse("https://screen.example.com/pair?r=$room&g=$other", guest = guest).guest)
        try {
            ConnectTargetParser.parse("wss://screen.example.com/signal", room = room, guest = "nope")
            fail()
        } catch (e: ConnectTargetException) {
            // expected
        }
    }

    @Test
    fun `signaling addresses shown by the host are accepted with or without a room`() {
        val withRoom = ConnectTargetParser.parse("ws://192.168.1.3:8899/signal?r=$room")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2", withRoom.wsUrl)
        assertNull(withRoom.token)

        val withoutRoom = ConnectTargetParser.parse("  wss://example.com/signal  ", room = room)
        assertEquals("wss://example.com/signal?r=$room&role=phone&v=2", withoutRoom.wsUrl)
        assertEquals("example.com", withoutRoom.hostPort)

        val bare = ConnectTargetParser.parse("192.168.1.3:8899", room = room, deviceName = "手机")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2&name=%E6%89%8B%E6%9C%BA", bare.wsUrl)
        assertNull(bare.hostName)
        assertEquals("192.168.1.3:8899", bare.displayName)
    }

    @Test
    fun `a host only name uses the default port and a fragment is ignored`() {
        val t = ConnectTargetParser.parse("https://screen.example.com/pair?r=$room#section")
        assertEquals("wss://screen.example.com/signal?r=$room&role=phone&v=2", t.wsUrl)
        val v6 = ConnectTargetParser.parse("ws://[::1]:8899/signal?r=$room")
        assertEquals("ws://[::1]:8899/signal?r=$room&role=phone&v=2", v6.wsUrl)
    }

    @Test
    fun `room ids are case folded and tokens fall back to a previous one when reconnecting`() {
        val upper = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=QWERTYUIOPASDFGH")
        assertEquals(room, upper.room)
        // 重连时沿用上次的令牌：票据也跟着算出来。
        val fallback = ConnectTargetParser.parse("ws://192.168.1.3:8899/signal?r=$room", fallbackToken = token)
        assertEquals(token, fallback.token)
        assertEquals(ticket, fallback.ticket)
        assertTrue(fallback.wsUrl.endsWith("&t=$ticket"))
        // 地址里的令牌优先于传入的。
        val other = "AAAAAAAAAAAAAAAAAAAAAA"
        val explicit = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room&k=$other", fallbackToken = token)
        assertEquals(Proto.ticket(other), explicit.ticket)
        assertFalse(explicit.wsUrl.contains(ticket))
    }

    @Test
    fun `full width punctuation from chinese keyboards is normalized`() {
        val t = ConnectTargetParser.parse("http：//192.168.1.3：8899/pair？r=$room＆k=$token")
        assertEquals("ws://192.168.1.3:8899/signal?r=$room&role=phone&v=2&t=$ticket", t.wsUrl)
        assertEquals(token, t.token)
    }

    private fun expectError(input: String, room: String? = null) {
        try {
            ConnectTargetParser.parse(input, room = room)
            fail("should reject '$input'")
        } catch (e: ConnectTargetException) {
            // expected
        }
    }

    @Test
    fun `invalid input is rejected with a message`() {
        expectError("")
        expectError("   ")
        expectError("ftp://192.168.1.3/pair?r=$room")
        expectError("http:///pair?r=$room")
        expectError("http://bad host/pair?r=$room")
        expectError("http://192.168.1.3:99999/pair?r=$room")
        expectError("http://192.168.1.3:0/pair?r=$room")
        expectError("192.168.1.3:8899") // 缺房间 ID
        expectError("http://192.168.1.3/pair?r=short")
        expectError("http://192.168.1.3/pair?r=qwertyuiopasdfg0") // 字符集是 [a-z2-7]
        expectError("http://192.168.1.3/pair?r=qwertyuiopasdfg1")
        expectError("http://192.168.1.3/pair?r=$room&k=short")
        expectError("http://192.168.1.3/pair?r=$room&k=" + "a".repeat(23))
        expectError("http://192.168.1.3/pair?r=$room&k=%E4%BD%A0%E5%A5%BD%E5%A5%BD%E5%A5%BD")
        expectError("http://192.168.1.3/pair?r=$room&n=%zz")
    }

    @Test
    fun `cleartext signaling is allowed for private and loopback ip addresses and refused for public ones`() {
        fun use(host: String) = ConnectTargetParser.cleartextUse(ConnectTargetParser.parse("ws://$host/signal?r=$room"))
        for (host in listOf(
            "192.168.1.3:8899", "10.1.2.3", "172.16.0.1", "172.31.255.254:8899", "127.0.0.1", "169.254.10.20:8899",
            "100.64.0.9", "[::1]:8899", "[fe80::1]:8899", "[fd00::1]",
        )) {
            assertEquals("ws://$host 应该可以直接连", CleartextUse.ALLOWED, use(host))
        }
        for (host in listOf("8.8.8.8:8899", "1.1.1.1", "172.32.0.1", "100.128.0.1", "11.0.0.1", "0.0.0.1", "[2001:db8::1]:8899")) {
            assertEquals("ws://$host 是公网地址的明文连接，应该拒绝", CleartextUse.REFUSED_PUBLIC_ADDRESS, use(host))
        }
        assertEquals(CleartextUse.ALLOWED, ConnectTargetParser.cleartextUse(ConnectTargetParser.parse("wss://8.8.8.8/signal?r=$room")))
    }

    @Test
    fun `a cleartext hostname needs the user to confirm because the address cannot tell whether it is on the lan`() {
        fun use(host: String) = ConnectTargetParser.cleartextUse(ConnectTargetParser.parse("ws://$host/signal?r=$room"))
        // 主机名不拒绝（局域网里也常常用主机名），但从地址上判断不了，连接之前要用户确认。
        for (host in listOf("my-mac.local:8899", "screen.example.com", "my-mac", "192.168.1", "a.b.c.d")) {
            assertEquals("ws://$host", CleartextUse.CONFIRM_HOSTNAME, use(host))
        }
        // 同一个主机名换成加密连接就不用确认。
        assertEquals(CleartextUse.ALLOWED, ConnectTargetParser.cleartextUse(ConnectTargetParser.parse("wss://screen.example.com/signal?r=$room")))
        // 二维码里的配对地址（http → ws）和最近连接里存的信令地址是同一个判断。
        val scanned = ConnectTargetParser.parse("http://screen.example.com/pair?r=$room&k=$token")
        assertEquals(CleartextUse.CONFIRM_HOSTNAME, ConnectTargetParser.cleartextUse(scanned))
        val scannedPublic = ConnectTargetParser.parse("http://8.8.8.8/pair?r=$room&k=$token")
        assertEquals(CleartextUse.REFUSED_PUBLIC_ADDRESS, ConnectTargetParser.cleartextUse(scannedPublic))
    }

    @Test
    fun `device names are url encoded sanitized and clipped to 64 code points`() {
        val t = ConnectTargetParser.parse("ws://192.168.1.3/signal?r=$room", deviceName = "  我的 手机 + 1  ")
        assertEquals("%E6%88%91%E7%9A%84%20%E6%89%8B%E6%9C%BA%20%2B%201", t.wsUrl.substringAfter("&name=").substringBefore("&"))
        assertEquals("我的 手机 + 1", java.net.URLDecoder.decode(t.wsUrl.substringAfter("&name="), "UTF-8"))
        val long = ConnectTargetParser.parse("ws://192.168.1.3/signal?r=$room", deviceName = "名".repeat(100))
        val name = java.net.URLDecoder.decode(long.wsUrl.substringAfter("&name="), "UTF-8")
        assertEquals(64, name.length)
        val blank = ConnectTargetParser.parse("ws://192.168.1.3/signal?r=$room", deviceName = "   ")
        assertFalse(blank.wsUrl.contains("name="))
        // 控制字符和双向控制符不会进到信令地址里。
        val dirty = ConnectTargetParser.parse("ws://192.168.1.3/signal?r=$room", deviceName = "a\nb\u202Ec")
        assertEquals("ws://192.168.1.3/signal?r=$room&role=phone&v=2&name=abc", dirty.wsUrl)
        val host = ConnectTargetParser.parse("http://192.168.1.3:8899/pair?r=$room&n=x%0Ay%E2%80%AEz")
        assertEquals("xyz", host.hostName)
    }
}
