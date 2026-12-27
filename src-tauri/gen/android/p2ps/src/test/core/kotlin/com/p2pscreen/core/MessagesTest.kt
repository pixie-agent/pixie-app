package com.p2pscreen.core.protocol

import com.p2pscreen.core.input.InputEvent
import com.p2pscreen.core.input.Key
import com.p2pscreen.core.input.Modifier
import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.input.ScrollPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 信令、DataChannel 消息的编解码。样例全部取自 PROTOCOL.md。 */
class MessagesTest {
    // ================================================================ 信令：接收

    @Test
    fun `welcome from the protocol transcript is decoded`() {
        val m = SignalCodec.decode(
            """{"type":"welcome","id":"pabc12","room":"qwertyuiopasdfgh","proto":2,"server":"p2p-screen-signal/2",
               "peers":[{"id":"h","name":"Siwen 的 MacBook Pro"}]}""",
        ) as SignalMessage.Welcome
        assertEquals("pabc12", m.id)
        assertEquals("qwertyuiopasdfgh", m.room)
        assertEquals(2, m.proto)
        assertEquals("p2p-screen-signal/2", m.server)
        assertEquals(listOf(PeerInfo("h", "Siwen 的 MacBook Pro")), m.peers)
    }

    @Test
    fun `peer entries carry the ticket flag`() {
        val m = SignalCodec.decode(
            """{"type":"welcome","id":"pabc12","peers":[{"id":"h","name":"","ticket":true},{"id":"pzz999","name":"x"}]}""",
        ) as SignalMessage.Welcome
        assertEquals(listOf(PeerInfo("h", "", ticket = true), PeerInfo("pzz999", "x")), m.peers)
        assertEquals(
            SignalMessage.Joined(PeerInfo("pabc12", "Pixel 7", ticket = true)),
            SignalCodec.decode("""{"type":"joined","peer":{"id":"pabc12","name":"Pixel 7","ticket":true}}"""),
        )
    }

    @Test
    fun `joined left pong and error are decoded`() {
        assertEquals(SignalMessage.Joined(PeerInfo("h", "")), SignalCodec.decode("""{"type":"joined","peer":{"id":"h","name":""}}"""))
        assertEquals(SignalMessage.Left("pabc12"), SignalCodec.decode("""{"type":"left","id":"pabc12"}"""))
        assertEquals(SignalMessage.Pong, SignalCodec.decode("""{"type":"pong"}"""))
        assertEquals(
            SignalMessage.ServerError("no-such-peer", null),
            SignalCodec.decode("""{"type":"error","code":"no-such-peer","to":"pabc12"}"""),
        )
        assertEquals(
            SignalMessage.ServerError("unauthorized", "bad key"),
            SignalCodec.decode("""{"type":"error","code":"unauthorized","message":"bad key"}"""),
        )
    }

    @Test
    fun `forwarded config carries the ice servers and the video hint`() {
        val m = SignalCodec.decode(
            """{"type":"config","from":"h","iceServers":[{"urls":"stun:stun.l.google.com:19302"},
               {"urls":"stun:stun1.l.google.com:19302"},{"urls":"stun:stun.cloudflare.com:3478"}],
               "video":{"maxWidth":1920,"maxHeight":1080,"maxFps":30,"codec":"h264"}}""",
        ) as SignalMessage.Forwarded
        assertEquals("h", m.from)
        val config = m.message as PeerMessage.Config
        assertEquals(Proto.DEFAULT_ICE_SERVERS, config.iceServers)
        assertEquals(VideoHint(1920, 1080, 30, "h264"), config.video)
    }

    @Test
    fun `turn servers with credentials and array urls are decoded`() {
        val config = SignalCodec.decode(
            """{"type":"config","from":"h","iceServers":[{"urls":["turn:openrelay.metered.ca:443","turns:openrelay.metered.ca:443"],
               "username":"openrelayproject","credential":"openrelayproject","credentialType":"password"},{"urls":[]}]}""",
        ) as SignalMessage.Forwarded
        assertEquals(
            listOf(
                IceServer(
                    listOf("turn:openrelay.metered.ca:443", "turns:openrelay.metered.ca:443"),
                    "openrelayproject",
                    "openrelayproject",
                    "password",
                ),
            ),
            (config.message as PeerMessage.Config).iceServers,
        )
    }

    @Test
    fun `offer answer candidate and bye from the host are decoded`() {
        val offer = SignalCodec.decode("""{"type":"offer","from":"h","sdp":"v=0\r\n…"}""") as SignalMessage.Forwarded
        assertEquals(PeerMessage.Offer("v=0\r\n…"), offer.message)

        val candidate = SignalCodec.decode(
            """{"type":"candidate","from":"h","candidate":"candidate:1 1 udp 2122260223 192.168.1.3 54321 typ host","sdpMid":"0","sdpMLineIndex":0}""",
        ) as SignalMessage.Forwarded
        assertEquals(
            PeerMessage.Candidate("candidate:1 1 udp 2122260223 192.168.1.3 54321 typ host", "0", 0),
            candidate.message,
        )

        val end = SignalCodec.decode("""{"type":"candidate","from":"h","candidate":null,"sdpMid":null,"sdpMLineIndex":null}""") as SignalMessage.Forwarded
        assertEquals(PeerMessage.Candidate(null, null, null), end.message)

        val bye = SignalCodec.decode("""{"type":"bye","from":"h","reason":"ice-failed"}""") as SignalMessage.Forwarded
        assertEquals(SignalMessage.Forwarded("h", PeerMessage.Bye("ice-failed")), bye)
    }

    @Test
    fun `unknown types are reported and must be ignored by the caller`() {
        assertEquals(SignalMessage.Unknown("future-type"), SignalCodec.decode("""{"type":"future-type"}"""))
        assertEquals(
            SignalMessage.Forwarded("h", PeerMessage.Unknown("future-type")),
            SignalCodec.decode("""{"type":"future-type","from":"h"}"""),
        )
    }

    @Test
    fun `malformed signaling messages throw instead of crashing the connection`() {
        for (bad in listOf("", "not json", "[]", "{}", """{"type":"welcome"}""", """{"type":"offer","from":"h"}""")) {
            try {
                SignalCodec.decode(bad)
                fail("should reject '$bad'")
            } catch (e: JsonException) {
                // expected
            }
        }
    }

    // ================================================================ 信令：发送

    @Test
    fun `outgoing signaling messages match the protocol transcript`() {
        assertEquals("""{"type":"answer","to":"h","sdp":"v=0\r\n…"}""", SignalCodec.encode(OutgoingSignal.Answer("h", "v=0\r\n…")))
        assertEquals(
            """{"type":"candidate","to":"h","candidate":"candidate:1 1 udp 2122260223 192.168.1.20 40000 typ host","sdpMid":"0","sdpMLineIndex":0}""",
            SignalCodec.encode(OutgoingSignal.Candidate("h", "candidate:1 1 udp 2122260223 192.168.1.20 40000 typ host", "0", 0)),
        )
        assertEquals(
            """{"type":"candidate","to":"h","candidate":"c","sdpMid":null,"sdpMLineIndex":1,"usernameFragment":"frag"}""",
            SignalCodec.encode(OutgoingSignal.Candidate("h", "c", null, 1, "frag")),
        )
        assertEquals("""{"type":"bye","to":"h","reason":"user-disconnect"}""", SignalCodec.encode(OutgoingSignal.Bye("h", "user-disconnect")))
        assertEquals("""{"type":"leave"}""", SignalCodec.encode(OutgoingSignal.Leave))
    }

    @Test
    fun `the heartbeat is the exact fixed text`() {
        assertEquals("""{"type":"ping"}""", SignalCodec.encode(OutgoingSignal.Ping))
        assertEquals(SignalCodec.PING_TEXT, SignalCodec.encode(OutgoingSignal.Ping))
    }

    // ================================================================ DataChannel：手机 → 宿主

    @Test
    fun `input messages match the protocol examples byte for byte`() {
        fun one(event: InputEvent) = InputEncoder.encode(event).single()

        assertEquals("""{"type":"move","x":0.25,"y":0.75}""", one(InputEvent.Move(0.25f, 0.75f)))
        assertEquals("""{"type":"move-rel","dx":12.5,"dy":-3}""", one(InputEvent.RelativeMove(12.5f, -3f)))
        assertEquals("""{"type":"button","button":"left","down":true,"count":2}""", one(InputEvent.ButtonDown(MouseButton.LEFT, count = 2)))
        assertEquals(
            """{"type":"button","button":"left","down":true,"mods":["shift"]}""",
            one(InputEvent.ButtonDown(MouseButton.LEFT, mods = setOf(Modifier.SHIFT))),
        )
        assertEquals("""{"type":"button","button":"left","down":false}""", one(InputEvent.ButtonUp(MouseButton.LEFT)))
        assertEquals("""{"type":"wheel","dx":0,"dy":-4.5,"phase":"change"}""", one(InputEvent.Scroll(0f, -4.5f)))
        assertEquals("""{"type":"key","key":"escape","down":true}""", one(InputEvent.KeyDown(Key.ESCAPE, emptySet())))
        assertEquals("""{"type":"key","key":"c","down":true,"mods":["meta"]}""", one(InputEvent.KeyDown(Key.C, setOf(Modifier.META))))
        assertEquals("""{"type":"key","key":"c","down":false,"mods":["meta"]}""", one(InputEvent.KeyUp(Key.C, setOf(Modifier.META))))
        assertEquals("""{"type":"text","text":"你好，world"}""", one(InputEvent.Text("你好，world")))
        assertEquals("""{"type":"modifier","mod":"shift","down":true}""", one(InputEvent.ModifierDown(Modifier.SHIFT)))
        assertEquals("""{"type":"modifier","mod":"shift","down":false}""", one(InputEvent.ModifierUp(Modifier.SHIFT)))
        assertEquals("""{"type":"release"}""", one(InputEvent.ReleaseAll))
        assertEquals("""{"type":"ping","ts":1712123456789}""", InputEncoder.encode(PhoneMessage.Ping(1712123456789L)).single())
    }

    @Test
    fun `a click expands to move plus button down and up`() {
        assertEquals(
            listOf("""{"type":"move","x":0.25,"y":0.5}""", """{"type":"button","button":"left","down":true}""", """{"type":"button","button":"left","down":false}"""),
            InputEncoder.encode(InputEvent.Click(MouseButton.LEFT, 0.25f, 0.5f)),
        )
        // 双击：第二下带 count 2（PROTOCOL.md 第 16 节）。
        assertEquals(
            listOf("""{"type":"button","button":"left","down":true,"count":2}""", """{"type":"button","button":"left","down":false}"""),
            InputEncoder.encode(InputEvent.ButtonDown(MouseButton.LEFT, count = 2)) +
                InputEncoder.encode(InputEvent.ButtonUp(MouseButton.LEFT)),
        )
        assertEquals("""{"type":"button","button":"right","down":true}""", InputEncoder.encode(InputEvent.ButtonDown(MouseButton.RIGHT)).single())
        assertEquals("""{"type":"button","button":"middle","down":true}""", InputEncoder.encode(InputEvent.ButtonDown(MouseButton.MIDDLE)).single())
    }

    @Test
    fun `coordinates are clamped rounded and never nan`() {
        val m = Json.parseObject(InputEncoder.encode(InputEvent.Move(1.5f, -0.25f)).single())
        assertEquals(1.0, num(m, "x"), 0.0)
        assertEquals(0.0, num(m, "y"), 0.0)
        val r = Json.parseObject(InputEncoder.encode(InputEvent.Move(0.123456789f, 0.999999f)).single())
        assertEquals(0.12346, num(r, "x"), 0.0)
        assertEquals(1.0, num(r, "y"), 0.0)
        try {
            InputEncoder.encode(InputEvent.Move(Float.NaN, 0f))
            fail()
        } catch (e: JsonException) {
            // expected
        }
    }

    @Test
    fun `deltas are rounded to 3 decimals and clamped to 10000`() {
        val r = Json.parseObject(InputEncoder.encode(InputEvent.RelativeMove(1.23456f, -20000f)).single())
        assertEquals(1.235, num(r, "dx"), 0.0)
        assertEquals(-10000.0, num(r, "dy"), 0.0)
        val w = Json.parseObject(InputEncoder.encode(InputEvent.Scroll(3.14159f, 0.33333f, ScrollPhase.MOMENTUM)).single())
        assertEquals(3.142, num(w, "dx"), 0.0)
        assertEquals(0.333, num(w, "dy"), 0.0)
        assertEquals("momentum", w["phase"])
    }

    @Test
    fun `zero deltas are dropped but the end phase is kept`() {
        assertTrue(InputEncoder.encode(InputEvent.RelativeMove(0f, 0f)).isEmpty())
        assertTrue(InputEncoder.encode(InputEvent.RelativeMove(0.0001f, 0f)).isEmpty()) // 四舍五入后是 0
        assertTrue(InputEncoder.encode(InputEvent.Scroll(0f, 0f, ScrollPhase.CHANGE)).isEmpty())
        assertTrue(InputEncoder.encode(InputEvent.Scroll(0f, 0f, ScrollPhase.BEGIN)).isEmpty())
        assertEquals("""{"type":"wheel","dx":0,"dy":0,"phase":"end"}""", InputEncoder.encode(InputEvent.Scroll(0f, 0f, ScrollPhase.END)).single())
    }

    @Test
    fun `scroll phases use the protocol names`() {
        assertEquals("""{"type":"wheel","dx":0,"dy":-3.25,"phase":"begin"}""", InputEncoder.encode(InputEvent.Scroll(0f, -3.25f, ScrollPhase.BEGIN)).single())
        assertEquals("""{"type":"wheel","dx":0,"dy":-4.2,"phase":"momentum"}""", InputEncoder.encode(InputEvent.Scroll(0f, -4.2f, ScrollPhase.MOMENTUM)).single())
    }

    @Test
    fun `mods are always written in the same order and omitted when empty`() {
        val unordered = setOf(Modifier.META, Modifier.SHIFT, Modifier.ALT, Modifier.CTRL)
        assertEquals(
            """{"type":"key","key":"tab","down":true,"mods":["shift","ctrl","alt","meta"]}""",
            InputEncoder.encode(InputEvent.KeyDown(Key.TAB, unordered)).single(),
        )
        // ⌘⇧3、⌥Tab、⌘,（PROTOCOL.md 第 11 节的组合键示例）。
        assertEquals("""{"type":"key","key":"3","down":true,"mods":["shift","meta"]}""", InputEncoder.encode(InputEvent.KeyPress(Key.D3, setOf(Modifier.META, Modifier.SHIFT))).first())
        assertEquals("""{"type":"key","key":"tab","down":true,"mods":["alt"]}""", InputEncoder.encode(InputEvent.KeyPress(Key.TAB, setOf(Modifier.ALT))).first())
        assertEquals("""{"type":"key","key":"comma","down":true,"mods":["meta"]}""", InputEncoder.encode(InputEvent.KeyPress(Key.COMMA, setOf(Modifier.META))).first())
        assertEquals("""{"type":"key","key":"space","down":true,"mods":["meta"]}""", InputEncoder.encode(InputEvent.KeyPress(Key.SPACE, setOf(Modifier.META))).first())
    }

    @Test
    fun `key press is one down and one up`() {
        assertEquals(
            listOf("""{"type":"key","key":"enter","down":true}""", """{"type":"key","key":"enter","down":false}"""),
            InputEncoder.encode(InputEvent.KeyPress(Key.ENTER, emptySet())),
        )
    }

    @Test
    fun `text is split by code points so surrogate pairs are never broken`() {
        assertTrue(InputEncoder.encode(InputEvent.Text("")).isEmpty())
        assertEquals(
            listOf("""{"type":"text","text":"a"}"""),
            InputEncoder.encode(InputEvent.Text("a")),
        )
        val emoji = "😀" // 一个码点，两个 char
        val chunks = InputEncoder.textChunks(emoji.repeat(Proto.MAX_TEXT_CODE_POINTS + 1))
        assertEquals(2, chunks.size)
        assertEquals(Proto.MAX_TEXT_CODE_POINTS, chunks[0].codePointCount(0, chunks[0].length))
        assertEquals(emoji, chunks[1])
        for (message in InputEncoder.encode(InputEvent.Text(emoji.repeat(600)))) {
            val bytes = message.toByteArray(Charsets.UTF_8).size
            assertTrue("message is $bytes bytes", bytes <= Proto.MAX_DC_BYTES)
        }
        assertEquals(listOf("""{"type":"text","text":"abc"}"""), InputEncoder.encode(InputEvent.Text("abc")))
        assertEquals(2, InputEncoder.encode(InputEvent.Text("a".repeat(Proto.MAX_TEXT_CODE_POINTS + 1))).size)
    }

    @Test
    fun `hello and the extensions are encoded as in the protocol`() {
        assertEquals(
            """{"type":"hello","name":"Pixel 7","client":"android/0.1.0","proto":2,"features":["clipboard"]}""",
            InputEncoder.encode(PhoneMessage.Hello("Pixel 7", "android/0.1.0", listOf("clipboard"))).single(),
        )
        assertEquals("""{"type":"bye","reason":"auth-failed"}""", InputEncoder.encode(PhoneMessage.Bye("auth-failed")).single())
        assertEquals("""{"type":"bye","reason":"user-disconnect"}""", InputEncoder.encode(PhoneMessage.Bye("user-disconnect")).single())
        assertEquals("""{"type":"clipboard","text":"复制的文字"}""", InputEncoder.encode(PhoneMessage.Clipboard("复制的文字")).single())
        assertEquals("""{"type":"quality","level":"high"}""", InputEncoder.encode(PhoneMessage.Quality(QualityLevel.HIGH)).single())
        assertEquals("""{"type":"set-display","index":1}""", InputEncoder.encode(PhoneMessage.SetDisplay(1)).single())
        assertEquals("""{"type":"release"}""", InputEncoder.encode(PhoneMessage.Release).single())
    }

    @Test
    fun `pairing messages carry the public value and the proof as in the protocol transcript`() {
        // 附录 A.5 的两组向量
        assertEquals(
            """{"type":"pair-start","method":"token","a":"${SrpVectors.TOKEN.publicA}"}""",
            InputEncoder.encode(PhoneMessage.PairStart(PairMethod.TOKEN, SrpVectors.TOKEN.publicA)).single(),
        )
        assertEquals(
            """{"type":"pair-start","method":"code","a":"${SrpVectors.CODE.publicA}"}""",
            InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, SrpVectors.CODE.publicA)).single(),
        )
        assertEquals(
            """{"type":"pair-confirm","m1":"${SrpVectors.TOKEN.m1}"}""",
            InputEncoder.encode(PhoneMessage.PairConfirm(SrpVectors.TOKEN.m1)).single(),
        )
    }

    @Test
    fun `nothing secret is ever put on the wire`() {
        val code = SrpVectors.CODE.password
        val token = SrpVectors.TOKEN.password
        val messages = InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, SrpVectors.CODE.publicA)) +
            InputEncoder.encode(PhoneMessage.PairConfirm(SrpVectors.CODE.m1)) +
            InputEncoder.encode(PhoneMessage.PairStart(PairMethod.TOKEN, SrpVectors.TOKEN.publicA)) +
            InputEncoder.encode(PhoneMessage.PairConfirm(SrpVectors.TOKEN.m1)) +
            InputEncoder.encode(PhoneMessage.Hello("Pixel 7", "android/0.1.0", listOf("clipboard")))
        assertTrue(messages.none { it.contains(code) || it.contains(token) })
        // v1 的 pair 消息、它的 code / token 字段都不再存在；线路上只有公开值和证明。
        for (text in messages) {
            val message = Json.parseObject(text)
            assertFalse(text, message["type"] == "pair")
            assertFalse(text, message.containsKey("code"))
            assertFalse(text, message.containsKey("token"))
        }
        assertEquals(setOf("type", "method", "a"), Json.parseObject(messages[0]).keys)
        assertEquals(setOf("type", "m1"), Json.parseObject(messages[1]).keys)
    }

    @Test
    fun `malformed pairing fields are refused locally`() {
        fun refused(block: () -> List<String>) {
            try {
                block()
                fail("should be refused")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
        val a = SrpVectors.CODE.publicA
        refused { InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, a.dropLast(1))) }
        refused { InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, a + "=")) }
        refused { InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, "012345")) }
        refused { InputEncoder.encode(PhoneMessage.PairStart(PairMethod.CODE, SrpVectors.CODE.password)) }
        val m1 = SrpVectors.CODE.m1
        refused { InputEncoder.encode(PhoneMessage.PairConfirm(m1 + "A")) }
        refused { InputEncoder.encode(PhoneMessage.PairConfirm(m1.dropLast(1))) }
        refused { InputEncoder.encode(PhoneMessage.PairConfirm(SrpVectors.CODE.password)) }
        refused { InputEncoder.encode(PhoneMessage.Bye("Auth-Failed")) }
        refused { InputEncoder.encode(PhoneMessage.Bye("")) }
        refused { InputEncoder.encode(PhoneMessage.Bye("reason with spaces")) }
        refused { InputEncoder.encode(PhoneMessage.Bye("")) }
    }

    @Test
    fun `long device names are clipped to 64 code points`() {
        val hello = Json.parseObject(InputEncoder.encode(PhoneMessage.Hello("名".repeat(100), "android/0.1.0", emptyList())).single())
        assertEquals(64, (hello["name"] as String).length)
    }

    @Test
    fun `clipboard text is truncated to fit one data channel message`() {
        assertEquals("hello 你好", InputEncoder.fitClipboard("hello 你好"))
        assertEquals("", InputEncoder.fitClipboard(""))
        // 协议说剪贴板 text 不超过 8192 个码点，但一条 DataChannel 消息只有 8192 字节：以字节上限为准。
        val overhead = Json.write(jsonObject("type" to "clipboard", "text" to "")).toByteArray(Charsets.UTF_8).size
        val budget = Proto.MAX_DC_BYTES - 64
        val long = InputEncoder.fitClipboard("字".repeat(8192))
        // 每个「字」3 字节，省略号「…」也是 3 字节。
        assertEquals("fits as many characters as possible", (budget - overhead - 3) / 3 + 1, long.length)
        assertTrue(long.endsWith("…"))
        assertTrue(clipboardFits(long))
        // 转义后变长的字符也要算进去。
        val quoted = InputEncoder.fitClipboard("\"".repeat(8192))
        assertEquals((budget - overhead - 3) / 2 + 1, quoted.length)
        assertTrue(clipboardFits(quoted))
        // 截断不会把 emoji（代理对）切成两半。
        val emoji = InputEncoder.fitClipboard("😀".repeat(8192))
        assertTrue(clipboardFits(emoji))
        assertEquals("…", emoji.takeLast(1))
        // 去掉省略号后是完整的 emoji，没有孤立的半个代理对。
        val body = emoji.dropLast(1)
        assertEquals(0, body.length % 2)
        assertEquals(body.codePointCount(0, body.length), body.length / 2)
    }

    private fun clipboardFits(text: String): Boolean =
        Json.write(jsonObject("type" to "clipboard", "text" to text)).toByteArray(Charsets.UTF_8).size <= Proto.MAX_DC_BYTES

    // ================================================================ DataChannel：宿主 → 手机

    @Test
    fun `paired with the full host description is decoded`() {
        val m = HostMessageDecoder.decode(
            """{"type":"paired","proto":2,"m2":"${SrpVectors.CODE.m2}","session":"k3j5x9qa","control":true,"features":["clipboard","quality","display"],
               "host":{"name":"Siwen 的 MacBook Pro","os":"macos","osVersion":"14.6.1","app":"p2p-screen/0.1.0",
               "display":{"index":0,"name":"Built-in Retina Display","width":1440,"height":900,"scale":2,"x":0,"y":0,"main":true},
               "displays":[{"index":0,"name":"Built-in Retina Display","width":1440,"height":900,"scale":2,"x":0,"y":0,"main":true}]}}""",
        ) as HostMessage.Paired
        assertEquals(2, m.proto)
        assertEquals(SrpVectors.CODE.m2, m.m2)
        assertEquals("k3j5x9qa", m.session)
        assertEquals(true, m.control)
        assertEquals(setOf("clipboard", "quality", "display"), m.features)
        val display = DisplayInfo(0, "Built-in Retina Display", 1440, 900, 2f, 0, 0, true)
        assertEquals(HostInfo("Siwen 的 MacBook Pro", "macos", "14.6.1", "p2p-screen/0.1.0", display, listOf(display)), m.host)
    }

    @Test
    fun `paired without control defaults to accepting input and unknown fields are ignored`() {
        val m = HostMessageDecoder.decode("""{"type":"paired","future":123}""") as HostMessage.Paired
        assertEquals(true, m.control)
        assertTrue(m.features.isEmpty())
        assertNull(m.host)
        assertNull("m2 缺失时是 null，由 SessionDriver 当作校验失败处理", m.m2)
    }

    @Test
    fun `pair-srp keeps the fields as written`() {
        assertEquals(
            HostMessage.PairSrp("token", SrpVectors.TOKEN.salt, SrpVectors.TOKEN.publicB),
            HostMessageDecoder.decode("""{"type":"pair-srp","method":"token","salt":"${SrpVectors.TOKEN.salt}","b":"${SrpVectors.TOKEN.publicB}"}"""),
        )
        // 字段缺失、类型不对都原样交给 SessionDriver 判断，解码这一步不替它做决定。
        assertEquals(HostMessage.PairSrp(null, null, null), HostMessageDecoder.decode("""{"type":"pair-srp"}"""))
        assertEquals(HostMessage.PairSrp("code", "short", null), HostMessageDecoder.decode("""{"type":"pair-srp","method":"code","salt":"short","b":1234}"""))
    }

    @Test
    fun `pair-failed host-state bye error pong and clipboard are decoded`() {
        assertEquals(HostMessage.PairFailed("bad-code", 3), HostMessageDecoder.decode("""{"type":"pair-failed","reason":"bad-code","attemptsLeft":3}"""))
        assertEquals(HostMessage.PairFailed("locked", null), HostMessageDecoder.decode("""{"type":"pair-failed","reason":"locked"}"""))
        assertEquals(
            HostMessage.HostState(control = false, reason = "用户在电脑上暂停了远程控制", quality = QualityLevel.AUTO, display = null, displays = null),
            HostMessageDecoder.decode("""{"type":"host-state","control":false,"reason":"用户在电脑上暂停了远程控制","quality":"auto"}"""),
        )
        assertEquals(HostMessage.HostState(null, null, QualityLevel.LOW, null, null), HostMessageDecoder.decode("""{"type":"host-state","quality":"low"}"""))
        assertEquals(
            HostMessage.HostState(null, null, null, DisplayInfo(1, "PM1561P", 1920, 1080, 1f, 1440, 0, false), null),
            HostMessageDecoder.decode("""{"type":"host-state","display":{"index":1,"name":"PM1561P","width":1920,"height":1080,"scale":1,"x":1440,"y":0,"main":false}}"""),
        )
        assertEquals(HostMessage.PairFailed("bad-token", 4), HostMessageDecoder.decode("""{"type":"pair-failed","reason":"bad-token","attemptsLeft":4}"""))
        assertEquals(HostMessage.PairFailed("rate-limited", null), HostMessageDecoder.decode("""{"type":"pair-failed","reason":"rate-limited"}"""))
        assertEquals(
            HostMessage.Error("unsupported-version", "phone proto 1"),
            HostMessageDecoder.decode("""{"type":"error","code":"unsupported-version","message":"phone proto 1"}"""),
        )
        assertEquals(HostMessage.Bye("pair-locked"), HostMessageDecoder.decode("""{"type":"bye","reason":"pair-locked"}"""))
        assertEquals(HostMessage.Bye("replaced"), HostMessageDecoder.decode("""{"type":"bye","reason":"replaced"}"""))
        assertEquals(HostMessage.Bye("host-shutdown"), HostMessageDecoder.decode("""{"type":"bye","reason":"host-shutdown"}"""))
        assertEquals(HostMessage.Bye(null), HostMessageDecoder.decode("""{"type":"bye"}"""))
        assertEquals(HostMessage.Error("unsupported", "unknown type: foo"), HostMessageDecoder.decode("""{"type":"error","code":"unsupported","message":"unknown type: foo"}"""))
        assertEquals(HostMessage.Error("no-accessibility", null), HostMessageDecoder.decode("""{"type":"error","code":"no-accessibility"}"""))
        assertEquals(HostMessage.Pong(1712123456789L), HostMessageDecoder.decode("""{"type":"pong","ts":1712123456789}"""))
        assertEquals(HostMessage.Clipboard("复制的文字"), HostMessageDecoder.decode("""{"type":"clipboard","text":"复制的文字"}"""))
    }

    @Test
    fun `host-state can carry the display list`() {
        val main = DisplayInfo(0, "内建显示器", 1440, 900, 2f, 0, 0, true)
        val external = DisplayInfo(1, "PM1561P", 1920, 1080, 1f, 1440, 0, false)
        val m = HostMessageDecoder.decode(
            """{"type":"host-state","display":{"index":1,"name":"PM1561P","width":1920,"height":1080,"scale":1,"x":1440,"y":0,"main":false},
               "displays":[{"index":0,"name":"内建显示器","width":1440,"height":900,"scale":2,"x":0,"y":0,"main":true},
                           {"index":1,"name":"PM1561P","width":1920,"height":1080,"scale":1,"x":1440,"y":0,"main":false}]}""",
        ) as HostMessage.HostState
        assertEquals(external, m.display)
        assertEquals(listOf(main, external), m.displays)
        // 空列表是「宿主一块显示器都没有」，和「没带这个字段」不是一回事。
        val empty = HostMessageDecoder.decode("""{"type":"host-state","displays":[]}""") as HostMessage.HostState
        assertEquals(emptyList<DisplayInfo>(), empty.displays)
    }

    @Test
    fun `focus reports are decoded and anything unknown counts as unknown`() {
        assertEquals(HostMessage.Focus(HostFocus.TEXT, secure = false), HostMessageDecoder.decode("""{"type":"focus","state":"text"}"""))
        assertEquals(HostMessage.Focus(HostFocus.TEXT, secure = false), HostMessageDecoder.decode("""{"type":"focus","state":"text","secure":false}"""))
        assertEquals(
            HostMessage.Focus(HostFocus.TEXT, secure = true),
            HostMessageDecoder.decode("""{"type":"focus","state":"text","secure":true}"""),
        )
        assertEquals(HostMessage.Focus(HostFocus.OTHER, secure = false), HostMessageDecoder.decode("""{"type":"focus","state":"other"}"""))
        assertEquals(HostMessage.Focus(HostFocus.UNKNOWN, secure = false), HostMessageDecoder.decode("""{"type":"focus","state":"unknown"}"""))
        // 密码框的标记只在文字输入框上有意义；以后新增的状态、写错或没写的状态都按「判不了」处理，手机不会因此弹输入法。
        assertEquals(
            HostMessage.Focus(HostFocus.OTHER, secure = false),
            HostMessageDecoder.decode("""{"type":"focus","state":"other","secure":true}"""),
        )
        assertEquals(HostMessage.Focus(HostFocus.UNKNOWN, secure = false), HostMessageDecoder.decode("""{"type":"focus","state":"number"}"""))
        assertEquals(HostMessage.Focus(HostFocus.UNKNOWN, secure = false), HostMessageDecoder.decode("""{"type":"focus"}"""))
        assertEquals("text", HostFocus.TEXT.wireName)
        assertEquals("other", HostFocus.OTHER.wireName)
        assertEquals("unknown", HostFocus.UNKNOWN.wireName)
    }

    // ================================================================ 文字过滤

    @Test
    fun `text keeps printable characters tabs newlines and drops what the host would drop`() {
        // 7.8：宿主丢弃 C0（制表、换行、回车除外）、DEL、C1、落单的代理项、U+202D 和 U+202E。
        assertEquals("a\tb\nc\rd", WireText.forText("a\tb\nc\rd"))
        assertEquals("ab", WireText.forText("a\u0000b"))
        assertEquals("ab", WireText.forText("a\u001Fb"))
        assertEquals("ab", WireText.forText("a\u0008b")) // 退格：应该用 key backspace
        assertEquals("ab", WireText.forText("a\u007Fb")) // DEL
        assertEquals("ab", WireText.forText("a\u0085b")) // C1
        assertEquals("ab", WireText.forText("a\u009Fb"))
        assertEquals("ab", WireText.forText("a\u202Db")) // LRO
        assertEquals("ab", WireText.forText("a\u202Eb")) // RLO
        // 其余双向控制符是 RTL 文字需要的，不丢。
        assertEquals("a\u202Ab", WireText.forText("a\u202Ab"))
        assertEquals("a\u2066b", WireText.forText("a\u2066b"))
        assertEquals("你好，world 😀", WireText.forText("你好，world 😀"))
        assertEquals("", WireText.forText(""))
        assertEquals("plain", WireText.forText("plain"))

        // 落单的代理项被丢掉，配对的不受影响。
        assertEquals("ab", WireText.forText("a\uD83Db"))
        assertEquals("ab", WireText.forText("a\uDE00b"))
        assertEquals("a😀b", WireText.forText("a\uD83D\uDE00b"))

        // 过滤发生在分段之前：被丢掉的字符不占 512 个码点的额度。
        val mixed = "x\u0000".repeat(Proto.MAX_TEXT_CODE_POINTS) + "y"
        val messages = InputEncoder.encode(InputEvent.Text(mixed))
        assertEquals(2, messages.size)
        assertEquals("""{"type":"text","text":"${"x".repeat(Proto.MAX_TEXT_CODE_POINTS)}"}""", messages[0])
        assertEquals("""{"type":"text","text":"y"}""", messages[1])
        // 过滤之后什么都不剩：不发消息。
        assertTrue(InputEncoder.encode(InputEvent.Text("\u0001\u202E")).isEmpty())
    }

    @Test
    fun `display text drops control characters bidi controls and lone surrogates`() {
        // 7.1：C0、DEL、C1、U+202A–U+202E、U+2066–U+2069、落单的代理项。
        assertEquals("ab", WireText.forDisplay("a\nb"))
        assertEquals("ab", WireText.forDisplay("a\tb"))
        assertEquals("ab", WireText.forDisplay("a\u0085b"))
        assertEquals("ab", WireText.forDisplay("a\u202Eb"))
        assertEquals("ab", WireText.forDisplay("a\u202Ab"))
        assertEquals("ab", WireText.forDisplay("a\u2069b"))
        assertEquals("ab", WireText.forDisplay("a\uD83Db"))
        assertEquals("a😀b", WireText.forDisplay("a\uD83D\uDE00b"))
        assertEquals("Siwen 的 MacBook Pro", WireText.forDisplay("Siwen 的 MacBook Pro"))

        // 设备名和客户端标识都走这条规则。
        val hello = Json.parseObject(
            InputEncoder.encode(PhoneMessage.Hello("Pixel\n7\u202E", "android/0.1.0\u0000", emptyList())).single(),
        )
        assertEquals("Pixel7", hello["name"])
        assertEquals("android/0.1.0", hello["client"])

        // 没有要丢的字符时返回原来的字符串本身（不白白复制）。
        assertTrue(WireText.forDisplay("plain") === "plain")
    }

    @Test
    fun `names coming from the signaling server are sanitized before they reach the ui`() {
        val m = SignalCodec.decode("""{"type":"joined","peer":{"id":"pzz999","name":"x\u202Ey\u0001z"}}""") as SignalMessage.Joined
        assertEquals("xyz", m.peer.name)
        val host = HostMessageDecoder.decode("""{"type":"host-state","reason":"a\u202Eb"}""") as HostMessage.HostState
        assertEquals("ab", host.reason)
    }

    @Test
    fun `clip cuts at code point boundaries`() {
        val emoji = "😀"
        assertEquals(emoji.repeat(3), WireText.clip(emoji.repeat(3) + "x", 3))
        assertEquals("ab", WireText.clip("abc", 2))
        assertEquals("", WireText.clip("abc", 0))
        assertEquals("abc", WireText.clip("abc", 10))
        assertEquals("a\uD83D\uDE00", WireText.clip("a\uD83D\uDE00", 2))
        assertEquals("a", WireText.clip("a\uD83D\uDE00", 1)) // 不会把一个代理对切开
        assertEquals("ab\uD83D\uDE00", WireText.clip("ab\uD83D\uDE00", 3))
    }

    @Test
    fun `unknown host messages are reported not fatal`() {
        assertEquals(HostMessage.Unknown("future"), HostMessageDecoder.decode("""{"type":"future","x":1}"""))
        try {
            HostMessageDecoder.decode("garbage")
            fail()
        } catch (e: JsonException) {
            // expected
        }
    }

    // ================================================================ 配对码

    @Test
    fun `pairing codes keep leading zeros and tolerate separators`() {
        assertEquals("012345", PairingCode.normalize("012345"))
        assertEquals("012345", PairingCode.normalize("012 345"))
        assertEquals("012345", PairingCode.normalize(" 012-345 "))
        assertEquals("012345", PairingCode.normalize("０１２３４５"))
        assertNull(PairingCode.normalize("12345"))
        assertNull(PairingCode.normalize("1234567"))
        assertNull(PairingCode.normalize("abc123"))
        assertEquals("012 345", PairingCode.format("012345"))
        assertTrue(PairingCode.isValid("012345"))
        assertTrue(!PairingCode.isValid("012 345"))
    }

    @Test
    fun `protocol constants`() {
        assertEquals(2, Proto.VERSION)
        assertEquals("h", Proto.HOST_PEER_ID)
        assertEquals("input", Proto.DATA_CHANNEL_LABEL)
        assertEquals("/signal", Proto.SIGNAL_PATH)
        assertEquals(listOf("shift", "ctrl", "alt", "meta"), Proto.ordered(unorderedMods()))
        assertTrue(Proto.ROOM_ID_PATTERN.matches("qwertyuiopasdfgh"))
        assertTrue(!Proto.ROOM_ID_PATTERN.matches("qwertyuiopasdfg0"))
        assertTrue(Proto.TOKEN_PATTERN.matches("q3FZ7wL0eT9yK2mN4xRQ1A"))
        assertTrue(!Proto.TOKEN_PATTERN.matches("q3FZ7wL0eT9yK2mN4xRQ1"))
        assertTrue(Proto.GUEST_PATTERN.matches("uvcizimoz3iwmnla"))
        assertTrue(!Proto.GUEST_PATTERN.matches("UVCIZIMOZ3IWMNLA"))
        assertTrue(!Proto.GUEST_PATTERN.matches("uvcizimoz3iwmnl1"))
        assertTrue(!Proto.GUEST_PATTERN.matches("uvcizimoz3iwmnlaa"))
        assertTrue(Proto.TICKET_PATTERN.matches("Fxs6IzGSqicaEVI2y20TMXjK9ZjcVHV2WGguTbpMChU"))
        // 附录 B.1 的例子
        assertEquals("Fxs6IzGSqicaEVI2y20TMXjK9ZjcVHV2WGguTbpMChU", Proto.ticket("q3FZ7wL0eT9yK2mN4xRQ1A"))
        assertTrue(Proto.ticket("q3FZ7wL0eT9yK2mN4xRQ1A") != Proto.ticket("q3FZ7wL0eT9yK2mN4xRQ1B"))
        assertEquals(64, Proto.MAX_CANDIDATES_PER_SESSION)
        assertEquals(1024, Proto.MAX_CANDIDATE_CHARS)
        // 3.3 的默认 STUN 列表
        assertEquals(
            listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302", "stun:stun.cloudflare.com:3478"),
            Proto.DEFAULT_ICE_SERVERS.map { it.urls.single() },
        )
        assertTrue(Proto.DEFAULT_ICE_SERVERS.all { it.username == null && it.credential == null })
        assertEquals(QualityLevel.LOW, QualityLevel.fromWireName("low"))
        assertNull(QualityLevel.fromWireName("ultra"))
    }

    private fun unorderedMods() = setOf(Modifier.META, Modifier.ALT, Modifier.CTRL, Modifier.SHIFT)

    /** 读一个数字字段（整数在解析结果里是 Long）。 */
    private fun num(message: Map<String, Any?>, key: String): Double = (message[key] as Number).toDouble()

    @Test
    fun `host-state 的 video（第 8·3 节）：此刻发来的画面；三项有一项不对，整项当作没有`() {
        val ok = HostMessageDecoder.decode("""{"type":"host-state","video":{"width":960,"height":540,"fps":10}}""") as HostMessage.HostState
        assertEquals(VideoInfo(960, 540, 10), ok.video)
        assertNull(ok.control)
        for (bad in listOf(
            """{"width":0,"height":540,"fps":10}""",
            """{"width":960,"height":540}""",
            """{"width":960,"height":540,"fps":241}""",
            """{"width":16385,"height":540,"fps":10}""",
            """{"width":-960,"height":540,"fps":10}""",
            """{"width":"960","height":540,"fps":10}""",
            """[960, 540, 10]""",
        )) {
            val m = HostMessageDecoder.decode("""{"type":"host-state","video":$bad}""") as HostMessage.HostState
            assertNull("video 写得不对：$bad", m.video)
        }
        // 小数写法的整数也认
        val dot = HostMessageDecoder.decode("""{"type":"host-state","video":{"width":1280.0,"height":720.0,"fps":15.0}}""") as HostMessage.HostState
        assertEquals(VideoInfo(1280, 720, 15), dot.video)
    }

    @Test
    fun `档位写给人看：16 比 9 的写成「1080p 30 帧」，别的比例把分辨率写全`() {
        assertEquals("1080p 30 帧", VideoInfo(1920, 1080, 30).label)
        assertEquals("540p 10 帧", VideoInfo(960, 540, 10).label)
        assertEquals("864×558 30 帧", VideoInfo(864, 558, 30).label)
    }
}
