package com.p2pscreen.core

import com.p2pscreen.core.protocol.Cancellable
import com.p2pscreen.core.protocol.ConnectTarget
import com.p2pscreen.core.protocol.Crypto
import com.p2pscreen.core.protocol.DisplayInfo
import com.p2pscreen.core.protocol.EndCause
import com.p2pscreen.core.protocol.FocusInfo
import com.p2pscreen.core.protocol.HostFocus
import com.p2pscreen.core.protocol.IceServer
import com.p2pscreen.core.protocol.Json
import com.p2pscreen.core.protocol.PairMethod
import com.p2pscreen.core.protocol.PairStage
import com.p2pscreen.core.protocol.Pairing
import com.p2pscreen.core.protocol.PeerMessage
import com.p2pscreen.core.protocol.PeerState
import com.p2pscreen.core.protocol.PeerTransport
import com.p2pscreen.core.protocol.Proto
import com.p2pscreen.core.protocol.QualityLevel
import com.p2pscreen.core.protocol.SessionDriver
import com.p2pscreen.core.protocol.SessionPhase
import com.p2pscreen.core.protocol.SessionReducer
import com.p2pscreen.core.protocol.SessionState
import com.p2pscreen.core.protocol.SignalCodec
import com.p2pscreen.core.protocol.SignalLink
import com.p2pscreen.core.protocol.Srp
import com.p2pscreen.core.protocol.SrpReferenceCases
import com.p2pscreen.core.protocol.optLong
import java.math.BigInteger
import java.security.SecureRandom
import java.util.PriorityQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话流程：信令 → WebRTC → DataChannel → 配对（SRP）→ 保活，以及各种超时和断线重连。
 * 传输、时钟、定时器都是假的，电脑端是一个会说配对那几句的替身，可以按测试的需要出错，
 * 所以这里走完的是完整流程，而不只是状态机。
 */
class SessionDriverTest {
    // ================================================================== 正常流程

    @Test
    fun `a session with a token goes from signaling to paired through SRP`() {
        val r = Rig()
        assertEquals(SessionPhase.IDLE, r.state.phase)

        r.start()
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        assertEquals(1, r.signals.size)
        assertTrue(r.signal.url!!.startsWith("ws://example.com:8787/signal?"))

        r.welcome()
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)

        r.config()
        assertEquals(listOf("stun:stun.example.com:3478"), r.peer.iceServers.single().urls)

        r.offer()
        assertEquals(sdpWith(FP_HOST), r.peer.offer)
        val answerJson = Json.parseObject(r.signal.sent.single())
        assertEquals("answer", answerJson["type"])
        assertEquals("h", answerJson["to"])
        assertEquals(sdpWith(FP_PHONE), answerJson["sdp"])
        assertFalse(r.state.inputEnabled)

        r.openChannel()
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertEquals(Pairing(PairMethod.TOKEN, PairStage.STARTED), r.state.pairing)
        var inputs = r.sentInputs()
        assertEquals(listOf("hello", "pair-start"), inputs.map { it["type"] })
        assertEquals("Pixel", inputs[0]["name"])
        assertEquals("android/0.1.0", inputs[0]["client"])
        assertEquals(2L, inputs[0].optLong("proto"))
        assertEquals(listOf("clipboard"), inputs[0]["features"])
        assertEquals("token", inputs[1]["method"])
        assertEquals(Srp.PUBLIC_CHARS, (inputs[1]["a"] as String).length)
        assertEquals(setOf("type", "method", "a"), inputs[1].keys)
        assertTrue(Srp.decodePublic(inputs[1]["a"] as String) != null)
        assertFalse("配对完成之前闸门是关的", r.state.inputEnabled)

        r.srpReply()
        inputs = r.sentInputs()
        assertEquals(listOf("hello", "pair-start", "pair-confirm"), inputs.map { it["type"] })
        assertEquals(Srp.HASH_CHARS, (inputs[2]["m1"] as String).length)
        assertEquals(setOf("type", "m1"), inputs[2].keys)
        assertEquals(PairStage.CONFIRMED, r.state.pairing?.stage)
        assertFalse("手机的证明发出去了，但宿主还没有证明自己", r.state.inputEnabled)

        r.pairedReply()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertTrue(r.state.inputEnabled)
        assertTrue(r.state.paired)
        assertEquals(setOf("clipboard", "quality", "display"), r.state.features)
        assertEquals("Mac", r.state.host?.name)
        assertEquals(1, r.pairedCount)
        assertEquals(listOf(1440 to 900), r.displays.map { it?.width to it?.height })
    }

    @Test
    fun `the pairing code and the token never appear in anything the phone sends`() {
        val byToken = Rig()
        byToken.connectUpToChannel()
        byToken.srpReply()
        byToken.pairedReply()

        val byCode = Rig(token = null)
        byCode.connectUpToChannel()
        byCode.driver.pair("012345")
        byCode.srpReply()
        byCode.pairedReply()

        fun assertNoSecret(r: Rig, vararg secrets: String) {
            val wire = r.peer.sent + r.signal.sent
            // hello、pair-start、pair-confirm 和经信令发的 answer。
            assertTrue(wire.size >= 4)
            for (text in wire) {
                for (secret in secrets) assertFalse(text, text.contains(secret))
            }
        }
        assertNoSecret(byToken, TOKEN, TOKEN.substring(0, 12))
        assertNoSecret(byCode, "012345", CODE)
    }

    @Test
    fun `input is only sent after the host has proved itself`() {
        val move = """{"type":"move","x":0.5,"y":0.5}"""
        val r = Rig()
        r.start()
        r.welcome()
        assertFalse(r.driver.sendInput(move))
        r.config()
        assertFalse(r.driver.sendInput(move))
        r.offer()
        r.openChannel()
        assertFalse("通道开了，但宿主还没有证明自己", r.driver.sendInput(move))
        r.srpReply()
        assertFalse("手机的证明发出去了，宿主的还没有来", r.driver.sendInput(move))
        r.pairedReply()
        assertTrue(r.driver.sendInput(move))
        assertEquals(move, r.peer.sent.last())
    }

    @Test
    fun `a paired message that nobody asked for does not open the input gate`() {
        val move = """{"type":"move","x":0.5,"y":0.5}"""
        val unsolicited = """{"type":"paired","proto":2,"m2":"2Zp56e0bCh_aS8hzlgRa2cmW4lATHTK3c8PP_4cOUB0","control":true,"features":[],"host":null}"""

        // 没发起配对，对面直接说「已配对」。
        val idle = Rig(token = null)
        idle.connectUpToChannel()
        idle.peer.message(unsolicited)
        assertEquals(SessionPhase.AWAITING_PAIR, idle.state.phase)
        assertFalse(idle.driver.sendInput(move))
        assertEquals(0, idle.pairedCount)

        // 配对走到一半（手机还没有发 pair-confirm）也不算数。
        val half = Rig()
        half.connectUpToChannel()
        half.peer.message(unsolicited)
        assertEquals(PairStage.STARTED, half.state.pairing?.stage)
        assertFalse(half.driver.sendInput(move))
        assertEquals(0, half.pairedCount)

        // 发出 pair-confirm 之后收到一个不对的 m2：这是拒绝，见下面的测试。
        val refusing = Rig()
        refusing.connectUpToChannel()
        refusing.srpReply()
        refusing.peer.message(unsolicited)
        assertEquals(SessionPhase.ENDED, refusing.state.phase)
        assertEquals(EndCause.AUTH_FAILED, refusing.state.endCause)
    }

    @Test
    fun `an offer that arrives before the connection exists is answered once the connection is created`() {
        val r = Rig()
        r.start()
        r.welcome()
        // 还没到 config 的宽限期：连接还没建，offer 先记着。
        r.offer()
        assertTrue(r.peers.isEmpty())
        r.config()
        assertEquals(sdpWith(FP_HOST), r.peer.offer)
        assertEquals("answer", r.signal.sent.single().let { Json.parseObject(it)["type"] })
    }

    @Test
    fun `an offer arriving on a connection that already exists is answered too`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        assertEquals(1, r.peers.size)
        r.offer()
        assertEquals(sdpWith(FP_HOST), r.peer.offer)
        assertEquals("answer", Json.parseObject(r.signal.sent.single())["type"])
    }

    @Test
    fun `without config the connection uses the default STUN servers after one second`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.offer()
        r.clock.advance(999)
        assertTrue(r.peers.isEmpty())
        r.clock.advance(1)
        assertEquals(Proto.DEFAULT_ICE_SERVERS, r.peer.iceServers)
        assertEquals(sdpWith(FP_PHONE), Json.parseObject(r.signal.sent.single())["sdp"])
        // 迟到的 config 不能再建第二条连接。
        r.config()
        assertEquals(1, r.peers.size)
    }

    @Test
    fun `a config with an empty ICE list is used as is`() {
        // 协议 3.3：必须用宿主下发的列表。宿主明确说不配 STUN / TURN（比如只在局域网里用）时不自己补。
        val r = Rig()
        r.start()
        r.welcome()
        r.config(iceServers = "[]")
        assertTrue(r.peer.iceServers.isEmpty())
    }

    @Test
    fun `TURN servers from the host are passed through with their credentials`() {
        // TURN 只能由宿主配置并下发：地址、用户名、密码原样交给 PeerConnection，本机没有任何写死的中继。
        val r = Rig()
        r.start()
        r.welcome()
        r.config(
            iceServers = """[
                {"urls":["turn:turn.example.com:3478","turn:192.0.2.1:3478"],"username":"user 1","credential":"pass word"},
                {"urls":"turns:turn.example.com:5349?transport=tcp","username":"u2","credential":"p2"}
            ]""",
        )
        val servers = r.peer.iceServers
        assertEquals(2, servers.size)
        assertEquals(listOf("turn:turn.example.com:3478", "turn:192.0.2.1:3478"), servers[0].urls)
        assertEquals("user 1", servers[0].username)
        assertEquals("pass word", servers[0].credential)
        assertEquals(listOf("turns:turn.example.com:5349?transport=tcp"), servers[1].urls)
        assertEquals("p2", servers[1].credential)
    }

    // ================================================================== 配对：确认对面是这台电脑

    @Test
    fun `pairing over the wire reproduces what the reference host implementation produced`() {
        for (c in SrpReferenceCases.all) {
            val a = BigInteger(c.a, 16)
            // 协议规定 a 是 32 个随机字节；位数更多的那一组只在内积测试（SrpReferenceInteropTest）里核对。
            if (a.bitLength() > 8 * Srp.PRIVATE_BYTES) continue
            val method = PairMethod.fromWireName(if (Proto.PAIRING_CODE_PATTERN.matches(c.password)) "code" else "token")!!
            val r = Rig(
                token = if (method == PairMethod.TOKEN) c.password else null,
                random = FixedRandom(Srp.pad(a).copyOfRange(Srp.PAD_BYTES - Srp.PRIVATE_BYTES, Srp.PAD_BYTES)),
                offerFp = Crypto.hexDecode(c.fpHost)!!,
                answerFp = Crypto.hexDecode(c.fpPhone)!!,
            )
            r.connectUpToChannel()
            if (method == PairMethod.CODE) assertTrue(c.label, r.driver.pair(c.password))
            val start = r.last("pair-start")
            assertEquals("${c.label}: method", method.wireName, start["method"])
            assertEquals("${c.label}: a", c.aField, start["a"])

            // 电脑端用参考实现给出的盐和 b。
            r.peer.message("""{"type":"pair-srp","method":"${method.wireName}","salt":"${c.salt}","b":"${c.bField}"}""")
            assertEquals("${c.label}: m1", c.m1, r.last("pair-confirm")["m1"])

            r.peer.message("""{"type":"paired","proto":2,"m2":"${c.m2}","control":true,"features":[],"host":null}""")
            assertEquals("${c.label}: paired", SessionPhase.PAIRED, r.state.phase)
            assertTrue(c.label, r.state.inputEnabled)
        }
    }

    @Test
    fun `a host that does not know the token cannot get the phone to pair`() {
        val r = Rig()
        assertImpostorIsRejected(r, Srp.HostSecret(SALT_TOKEN, "r8Mz2vQ5xT1wY7bK3nC6dE"))
    }

    @Test
    fun `a host that guesses the pairing code wrong cannot get the phone to pair`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        assertTrue(r.driver.pair("123456"))
        assertImpostorIsRejected(r, Srp.HostSecret(SALT_CODE, "000000"), alreadyConnected = true)
    }

    @Test
    fun `a missing or malformed host proof is rejected`() {
        val cases = listOf<Pair<String, (Rig) -> Unit>>(
            "m2-missing" to { it.pairedReply(m2 = null) },
            "m2-missing" to { it.pairedReply(m2 = "not base64url!") },
            "m2-missing" to { it.pairedReply(m2 = "AAAA") },
            "m2-missing" to { it.pairedReply(m2 = Crypto.base64UrlEncode(ByteArray(Srp.HASH_BYTES - 1))) },
            "m2-missing" to { it.pairedReply(m2 = Crypto.base64UrlEncode(ByteArray(Srp.HASH_BYTES)) + "AA") },
        )
        for ((detail, act) in cases) {
            val r = Rig()
            r.connectUpToChannel()
            r.srpReply()
            act(r)
            assertEquals(detail, SessionPhase.ENDED, r.state.phase)
            assertEquals(detail, EndCause.AUTH_FAILED, r.state.endCause)
            assertEquals(detail, r.state.endDetail)
            assertEquals(detail, 0, r.pairedCount)
            assertEquals("""{"type":"bye","reason":"auth-failed"}""", r.peer.sent.last())
            assertTrue(detail, r.peer.closed)
            r.clock.advance(600_000)
            assertEquals("校验宿主失败之后不自动重连", 1, r.signals.size)
        }
    }

    @Test
    fun `a host proof that does not match is rejected even when it is well formed`() {
        val r = Rig()
        r.connectUpToChannel()
        r.srpReply()
        // 证明的格式完全正确，只是不是这台电脑该给出的那一个。
        val real = Crypto.base64UrlEncode(
            r.host.attempt!!.verify(Crypto.base64UrlDecode(r.last("pair-confirm")["m1"] as String)!!, FP_HOST, FP_PHONE)!!,
        )
        // 最后一个字符里只有高 4 位是数据，低两位必须为 0（解码时会检查）。所以不能随手换成一个别的字符：
        // 原来是 A 时换成 E，否则换成 A，解码之后一定和真的那一个不一样。以前在这里「不是 A 就换成 A、
        // 是 A 就换成 B」，每 16 次有 1 次造出一个不规范的值，手机按「没带证明」处理，这条用例就失败。
        val forged = real.dropLast(1) + if (real.last() == 'A') 'E' else 'A'
        assertEquals(Srp.HASH_CHARS, forged.length)
        r.pairedReply(m2 = forged)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.AUTH_FAILED, r.state.endCause)
        assertEquals("m2-mismatch", r.state.endDetail)
    }

    @Test
    fun `an invalid pair-srp is treated as an untrusted host`() {
        val cases = listOf<Pair<String, (Rig) -> Unit>>(
            // 用令牌配对，宿主却按配对码回应。
            "pair-srp-method" to { it.srpReply(method = "code") },
            "pair-srp-salt" to { it.srpReply(salt = "AAAA") },
            "pair-srp-salt" to { it.srpReply(salt = "not base64url!") },
            "pair-srp-b" to { it.srpReply(b = "AAAA") },
            "pair-srp-b" to { it.srpReply(b = Crypto.base64UrlEncode(ByteArray(Srp.PAD_BYTES - 1))) },
            // B = 0
            "pair-srp-b-range" to { it.srpReply(b = Crypto.base64UrlEncode(ByteArray(Srp.PAD_BYTES))) },
            // B = N
            "pair-srp-b-range" to { it.srpReply(b = Crypto.base64UrlEncode(Srp.pad(Srp.N))) },
            "pair-srp-b-range" to { it.srpReply(b = Crypto.base64UrlEncode(Srp.pad(Srp.N.add(BigInteger.ONE)))) },
        )
        for ((detail, act) in cases) {
            val r = Rig()
            r.connectUpToChannel()
            act(r)
            assertEquals(detail, SessionPhase.ENDED, r.state.phase)
            assertEquals(detail, EndCause.AUTH_FAILED, r.state.endCause)
            assertEquals(detail, r.state.endDetail)
            // 协议第 6 节：字段不对就发 bye（auth-failed）并断开，不要继续。
            assertEquals(detail, """{"type":"bye","reason":"auth-failed"}""", r.peer.sent.last())
            assertEquals(detail, """{"type":"bye","to":"h","reason":"auth-failed"}""", r.signal.sent.last())
            assertTrue(detail, r.peer.closed)
            assertTrue(detail, r.signal.closedByUs)
            // 没有发出手机的证明，更没有输入。
            assertTrue(detail, r.sentInputs().none { it["type"] == "pair-confirm" })
            r.clock.advance(600_000)
            assertEquals(1, r.signals.size)
        }
    }

    @Test
    fun `proofs computed over other DTLS fingerprints do not verify`() {
        // 同时连着手机和真电脑的中间人把配对消息原样转发：两条 WebRTC 连接的 DTLS 证书不同，
        // 会话密钥里混入的指纹就对不上。手机按自己这条连接的指纹算，不认按别的指纹算出来的证明。
        val swapped = Rig()
        swapped.connectUpToChannel()
        swapped.srpReply()
        val relayHost = swapped.host
        swapped.pairedReply(m2 = Crypto.base64UrlEncode(relayHost.forgedM2(FP_PHONE, FP_HOST)))
        assertEquals(EndCause.AUTH_FAILED, swapped.state.endCause)
        assertEquals("m2-mismatch", swapped.state.endDetail)

        // 反过来：电脑端发现手机的证明对不上，回 pair-failed，手机停在未配对。
        val relayed = Rig()
        relayed.connectUpToChannel()
        relayed.srpReply()
        relayed.pairedReply(fpHost = FP_OTHER)
        assertEquals(SessionPhase.AWAITING_PAIR, relayed.state.phase)
        assertEquals("bad-token", relayed.pairErrors.last())
        assertFalse(relayed.state.inputEnabled)
    }

    @Test
    fun `an offer without a single consistent sha-256 DTLS fingerprint is refused`() {
        val plain = sdpWith(FP_HOST).replace(fingerprintLine(FP_HOST), "")
        val sha1 = sdpWith(FP_HOST).replace("sha-256", "sha-1")
        val short = sdpWith(FP_HOST).replace(fingerprintLine(FP_HOST), "a=fingerprint:sha-256 00:01:02")
        // 2026-12-22 第二轮审查的 V1：处在中间的转发者转发的 offer。m= 段里是转发者这条连接的证书，
        // 会话级多出一行电脑真正的指纹——取第一行的实现会拿它去算会话密钥，转发的证明就成立了。
        val forwarded = sdpWith(FP_OTHER).replace("a=group:BUNDLE 0 1", fingerprintLine(FP_HOST) + "\r\na=group:BUNDLE 0 1")
        for (sdp in listOf(plain, sha1, short, forwarded)) {
            val r = Rig()
            r.start()
            r.welcome()
            r.config()
            r.offer(sdp)
            assertEquals(SessionPhase.ENDED, r.state.phase)
            assertEquals(EndCause.NO_FINGERPRINT, r.state.endCause)
            assertEquals("offer", r.state.endDetail)
            assertTrue("指纹缺失或者各行不一致就无法确认对面是这台电脑，不接这个 offer", r.signal.sent.none { Json.parseObject(it)["type"] == "answer" })
            // 告诉宿主是手机拒绝了这条连接（auth-failed），然后离开房间。
            assertEquals("""{"type":"bye","to":"h","reason":"auth-failed"}""", r.signal.sent[r.signal.sent.size - 2])
            assertEquals("""{"type":"leave"}""", r.signal.sent.last())
            assertTrue(r.peer.closed)
            r.clock.advance(600_000)
            assertEquals(1, r.signals.size)
        }
    }

    @Test
    fun `a host that does not answer pair-start is given up after ten seconds`() {
        val r = Rig()
        r.connectUpToChannel()
        r.clock.advance(9_999)
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        r.clock.advance(1)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.PAIR_TIMEOUT, r.state.endCause)
        assertEquals("pair-srp-timeout", r.state.endDetail)
        assertTrue(r.peer.closed)
        assertTrue(r.signal.closedByUs)
        r.clock.advance(600_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a host that never proves itself after pair-confirm is rejected as untrusted`() {
        val r = Rig()
        r.connectUpToChannel()
        r.srpReply()
        r.clock.advance(9_999)
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        r.clock.advance(1)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.AUTH_FAILED, r.state.endCause)
        assertEquals("paired-timeout", r.state.endDetail)
        assertEquals("""{"type":"bye","reason":"auth-failed"}""", r.peer.sent.last())
        assertEquals("""{"type":"bye","to":"h","reason":"auth-failed"}""", r.signal.sent.last())
        r.clock.advance(600_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `an older host version ends the session with a request to upgrade`() {
        val viaError = Rig()
        viaError.connectUpToChannel()
        viaError.peer.message("""{"type":"error","code":"unsupported-version"}""")
        assertEquals(SessionPhase.ENDED, viaError.state.phase)
        assertEquals(EndCause.UNSUPPORTED_VERSION, viaError.state.endCause)
        assertTrue(viaError.peer.closed)
        viaError.clock.advance(600_000)
        assertEquals(1, viaError.signals.size)

        // 证明是对的，但协议版本低于 2。
        val viaPaired = Rig()
        viaPaired.connectUpToChannel()
        viaPaired.srpReply()
        viaPaired.pairedReply(proto = 1)
        assertEquals(SessionPhase.ENDED, viaPaired.state.phase)
        assertEquals(EndCause.UNSUPPORTED_VERSION, viaPaired.state.endCause)
        assertEquals("paired-proto-1", viaPaired.state.endDetail)
        assertEquals(0, viaPaired.pairedCount)
    }

    // ================================================================== 配对：配对码和令牌

    @Test
    fun `a wrong pairing code is reported and not kept`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        assertTrue(r.driver.needsPairingCode)
        assertTrue(r.driver.pair("000000"))
        // 电脑端按它自己的配对码核对：证明不对。
        r.paired()
        assertEquals(SessionPhase.AWAITING_PAIR, r.state.phase)
        assertEquals(listOf("bad-code"), r.pairErrors)
        assertEquals(4, r.state.attemptsLeft)
        assertEquals(1, r.state.pairFailures)
        assertTrue(r.driver.needsPairingCode)
        assertFalse("输错的配对码不再留着", r.driver.canRetryPairing)
        assertNull(r.driver.verifiedPairingCode)

        // 用户重新输入正确的配对码。
        r.clock.advance(SessionReducer.MIN_PAIR_START_INTERVAL_MS)
        assertFalse(r.driver.pair("12345"))
        assertTrue(r.driver.pair("123 456"))
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertEquals("code", r.last("pair-start")["method"])
        assertEquals(listOf("bad-code", null), r.pairErrors)

        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertEquals("123456", r.driver.verifiedPairingCode)
    }

    @Test
    fun `without any credential the phone waits for a pairing code`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        assertEquals(SessionPhase.AWAITING_PAIR, r.state.phase)
        assertTrue(r.driver.needsPairingCode)
        assertFalse(r.driver.canRetryPairing)
        assertEquals(listOf("hello"), r.sentInputs().map { it["type"] })
        assertNull(r.driver.verifiedPairingCode)

        r.driver.pair("123456")
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertEquals("123456", r.driver.verifiedPairingCode)
    }

    @Test
    fun `a rejected token means the QR code is stale and the user is asked for a code`() {
        val r = Rig()
        r.connectUpToChannel()
        assertFalse(r.driver.needsPairingCode)
        // 宿主重启过：二维码里的旧令牌已经失效，宿主手里是另一个。
        r.srpReply(secret = Srp.HostSecret(SALT_TOKEN, "r8Mz2vQ5xT1wY7bK3nC6dE"))
        r.pairedReply()
        assertEquals(SessionPhase.AWAITING_PAIR, r.state.phase)
        assertEquals(listOf("bad-token"), r.pairErrors)
        assertTrue(r.state.tokenStale)
        assertTrue(r.driver.needsPairingCode)
        assertFalse("失效的令牌不再自动拿去配对", r.driver.canRetryPairing)

        // 宿主屏幕上显示着配对码：输入它仍然可以配对。
        r.clock.advance(SessionReducer.MIN_PAIR_START_INTERVAL_MS)
        assertTrue(r.driver.pair("123456"))
        assertFalse(r.state.tokenStale)
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    @Test
    fun `a pairing code typed before connecting is used automatically`() {
        val r = Rig(token = null, initialCode = "123456")
        r.connectUpToChannel()
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertEquals("code", r.last("pair-start")["method"])
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    @Test
    fun `pairing is only possible while a pairing code is awaited`() {
        val r = Rig(token = null)
        assertFalse(r.driver.pair("123456"))
        r.connectUpToChannel()
        assertTrue(r.driver.pair("123456"))
        // 已经发出去了，等宿主回应期间不能再发。
        assertFalse(r.driver.pair("654321"))
    }

    @Test
    fun `pair-start messages are spaced at least half a second apart`() {
        val r = Rig()
        r.connectUpToChannel()
        assertEquals(1, r.count("pair-start"))
        r.peer.message("""{"type":"pair-failed","reason":"rate-limited"}""")
        assertTrue(r.driver.canRetryPairing)
        assertTrue(r.driver.retryPairing())
        // 紧接着再发会被宿主回 rate-limited：等够间隔再发。
        assertEquals(1, r.count("pair-start"))
        r.clock.advance(SessionReducer.MIN_PAIR_START_INTERVAL_MS - 1)
        assertEquals(1, r.count("pair-start"))
        r.clock.advance(1)
        assertEquals(2, r.count("pair-start"))
        assertEquals(SessionPhase.PAIRING, r.state.phase)
    }

    @Test
    fun `a rate limited pairing goes back to waiting and keeps the credential`() {
        val withCode = Rig(token = null)
        withCode.connectUpToChannel()
        withCode.driver.pair("123456")
        withCode.peer.message("""{"type":"pair-failed","reason":"rate-limited"}""")
        assertEquals(SessionPhase.AWAITING_PAIR, withCode.state.phase)
        assertEquals("rate-limited", withCode.pairErrors.last())
        assertEquals("发得太快不算配对失败", 0, withCode.state.pairFailures)
        assertTrue(withCode.driver.canRetryPairing)

        val withToken = Rig()
        withToken.connectUpToChannel()
        withToken.peer.message("""{"type":"pair-failed","reason":"rate-limited"}""")
        assertEquals(SessionPhase.AWAITING_PAIR, withToken.state.phase)
        assertFalse(withToken.driver.needsPairingCode)
        assertTrue(withToken.driver.canRetryPairing)
    }

    @Test
    fun `five wrong codes lead to a lockout that is not retried`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        repeat(4) {
            r.clock.advance(SessionReducer.MIN_PAIR_START_INTERVAL_MS)
            assertTrue(r.driver.pair("000000"))
            r.paired()
            assertEquals(SessionPhase.AWAITING_PAIR, r.state.phase)
        }
        assertEquals(4, r.state.pairFailures)
        assertEquals(4, r.host.failures)
        r.clock.advance(SessionReducer.MIN_PAIR_START_INTERVAL_MS)
        assertTrue(r.driver.pair("000000"))
        r.paired()
        // 第 5 次失败：尝试次数用完，宿主回 locked，再用 pair-lockout 断开这条连接。
        assertEquals("bad-code", r.pairErrors.last())
        assertEquals(0, r.state.attemptsLeft)
        r.peer.message("""{"type":"bye","reason":"pair-lockout"}""")
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.PAIR_LOCKOUT, r.state.endCause)
        assertEquals("pair-lockout", r.state.endDetail)
        assertTrue(r.peer.closed)
        r.clock.advance(120_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a paused code pairing is told apart from a lockout of this connection`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        r.driver.pair("123456")
        // 宿主因为配对码被猜了太多次而暂停：先回 locked，再用 pair-locked 断开。
        r.peer.message("""{"type":"pair-failed","reason":"locked","attemptsLeft":5}""")
        assertEquals(SessionPhase.AWAITING_PAIR, r.state.phase)
        assertEquals("locked", r.pairErrors.last())
        r.peer.message("""{"type":"bye","reason":"pair-locked"}""")
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.PAIR_LOCKED, r.state.endCause)
        assertEquals("pair-locked", r.state.endDetail)
        r.clock.advance(600_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `when the lockout bye is lost the connection is still not retried`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        r.driver.pair("000000")
        r.peer.message("""{"type":"pair-failed","reason":"locked","attemptsLeft":0}""")
        // 宿主关掉了连接，bye 没有送到。
        r.peer.closeChannel()
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.PAIR_LOCKOUT, r.state.endCause)
        r.clock.advance(600_000)
        assertEquals(1, r.signals.size)
    }

    // ------------------------------------------------------------------ 宿主状态与扩展

    @Test
    fun `the host can pause and resume control`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        assertTrue(r.state.inputEnabled)
        r.peer.message("""{"type":"host-state","control":false,"reason":"用户在电脑上暂停了远程控制"}""")
        assertEquals(SessionPhase.PAUSED, r.state.phase)
        assertFalse(r.state.inputEnabled)
        assertTrue(r.state.paired)
        r.peer.message("""{"type":"host-state","control":true}""")
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertTrue(r.state.inputEnabled)
    }

    @Test
    fun `host state before pairing is ignored`() {
        val r = Rig()
        r.connectUpToChannel()
        r.peer.message("""{"type":"host-state","control":true}""")
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertFalse(r.state.inputEnabled)
    }

    @Test
    fun `host state reports quality and the active display`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.message("""{"type":"host-state","quality":"high","display":{"index":1,"name":"External","width":1920,"height":1080,"scale":1,"x":1440,"y":0,"main":false}}""")
        assertEquals(QualityLevel.HIGH, r.state.quality)
        assertEquals(1920, r.state.host?.display?.width)
        assertEquals(listOf(1440, 1920), r.state.host?.displays?.map { it.width })
        assertEquals(1920, r.displays.last()?.width)
    }

    @Test
    fun `a new display list from the host replaces the old one`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.message(
            """{"type":"host-state","display":{"index":1,"name":"PM1561P","width":2560,"height":1440,"scale":1,"x":0,"y":0,"main":true},""" +
                """"displays":[{"index":1,"name":"PM1561P","width":2560,"height":1440,"scale":1,"x":0,"y":0,"main":true}]}""",
        )
        assertEquals(2560, r.state.host?.display?.width)
        assertEquals(1, r.state.host?.displays?.size)
        assertFalse("只剩一台显示器了", r.state.supportsDisplaySwitch)
    }

    @Test
    fun `the quality preference is sent after pairing unless it is auto`() {
        val r = Rig(quality = QualityLevel.LOW)
        r.connectUpToChannel()
        assertTrue(r.sentInputs().none { it["type"] == "quality" })
        r.paired()
        assertEquals(listOf("low"), r.sentInputs().filter { it["type"] == "quality" }.map { it["level"] })

        val auto = Rig()
        auto.connectUpToChannel()
        auto.paired()
        assertTrue(auto.sentInputs().none { it["type"] == "quality" })
    }

    @Test
    fun `extensions are only used when the host lists them`() {
        val r = Rig()
        r.connectUpToChannel()
        r.driver.setQuality(QualityLevel.HIGH)
        r.driver.setDisplay(1)
        r.driver.sendClipboard("text")
        r.paired(features = """["quality"]""")
        r.driver.setQuality(QualityLevel.HIGH)
        r.driver.setDisplay(1)
        r.driver.sendClipboard("text")
        assertEquals(listOf("quality"), r.sentInputs().map { it["type"] }.filter { it == "quality" || it == "set-display" || it == "clipboard" })

        val full = Rig()
        full.connectUpToChannel()
        full.paired()
        full.driver.setDisplay(1)
        full.driver.sendClipboard("来自手机")
        val sent = full.sentInputs()
        assertEquals("set-display", sent[sent.size - 2]["type"])
        assertEquals("来自手机", full.sentInputs().last()["text"])
    }

    @Test
    fun `clipboard text from the host is passed to the listener`() {
        val r = Rig()
        r.connectUpToChannel()
        r.peer.message("""{"type":"clipboard","text":"复制的文字"}""")
        assertTrue(r.clipboards.isEmpty())
        r.paired()
        r.peer.message("""{"type":"clipboard","text":"复制的文字"}""")
        assertEquals(listOf("复制的文字"), r.clipboards)
    }

    @Test
    fun `focus reports reach the state only after pairing`() {
        val r = Rig()
        r.connectUpToChannel()
        r.peer.message("""{"type":"focus","state":"text"}""")
        assertNull(r.state.focus)
        r.paired()
        assertNull(r.state.focus)
        r.peer.message("""{"type":"focus","state":"text","secure":true}""")
        assertEquals(FocusInfo(HostFocus.TEXT, secure = true, reports = 1), r.state.focus)
        r.peer.message("""{"type":"focus","state":"other"}""")
        assertEquals(FocusInfo(HostFocus.OTHER, secure = false, reports = 2), r.state.focus)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        // 写得不对的 focus 不影响会话：按「判不了」处理。
        r.peer.message("""{"type":"focus","state":123}""")
        assertEquals(FocusInfo(HostFocus.UNKNOWN, secure = false, reports = 3), r.state.focus)
    }

    @Test
    fun `a missing accessibility permission is reported to the user`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.message("""{"type":"error","code":"no-accessibility"}""")
        assertEquals(listOf("no-accessibility"), r.hostErrorNotices)
        // 其它错误只记日志，不影响会话；电脑端的权限/采集状态五个 code 都只是说明，全部透传给界面层
        // （*-restored 是清除信号，清除逻辑在界面层），画面不来也不超时断开。
        r.peer.message("""{"type":"error","code":"rate-limited","message":"too fast"}""")
        r.peer.message("""{"type":"error","code":"unsupported"}""")
        r.peer.message("""{"type":"error","code":"no-screen-permission"}""")
        r.peer.message("""{"type":"error","code":"screen-unavailable"}""")
        r.peer.message("""{"type":"error","code":"screen-restored"}""")
        r.peer.message("""{"type":"error","code":"accessibility-restored"}""")
        assertEquals(
            listOf(
                "no-accessibility",
                "no-screen-permission",
                "screen-unavailable",
                "screen-restored",
                "accessibility-restored",
            ),
            r.hostErrorNotices,
        )
        assertEquals(0, r.notices.size)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    // ------------------------------------------------------------------ 保活

    @Test
    fun `an unpaired phone sends no keep-alive pings`() {
        // 协议 7.11：未配对时宿主不回 ping，这些消息只会被丢弃。
        val r = Rig(token = null)
        r.connectUpToChannel()
        r.clock.advance(30_000)
        assertEquals(listOf("hello"), r.sentInputs().map { it["type"] })
    }

    @Test
    fun `a paired phone pings every three seconds and measures the round trip`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.clock.advance(2999)
        assertNull(r.state.roundTripMs)
        r.clock.advance(1)
        val ping = r.sentInputs().last()
        assertEquals("ping", ping["type"])
        r.clock.advance(250)
        r.peer.message("""{"type":"pong","ts":${ping["ts"]}}""")
        assertEquals(250L, r.state.roundTripMs)
        r.clock.advance(3000)
        assertEquals(2, r.sentInputs().count { it["type"] == "ping" })
    }

    @Test
    fun `pings are sent every second while a key is held`() {
        var holding = true
        val r = Rig(holding = { holding })
        r.connectUpToChannel()
        r.paired()
        r.clock.advance(3000)
        assertEquals(3, r.sentInputs().count { it["type"] == "ping" })
        holding = false
        r.clock.advance(3000)
        assertEquals(4, r.sentInputs().count { it["type"] == "ping" })
    }

    @Test
    fun `signaling pings are sent every 25 seconds`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        val pings = { r.signal.sent.filter { it == SignalCodec.PING_TEXT } }
        r.clock.advance(24_999)
        assertTrue(pings().isEmpty())
        r.clock.advance(1)
        assertEquals(1, pings().size)
        r.clock.advance(25_000)
        assertEquals(2, pings().size)
    }

    // ------------------------------------------------------------------ ICE

    @Test
    fun `candidates are buffered until the remote description is set`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.candidate("candidate:1")
        assertTrue(r.peers.isEmpty())
        r.config()
        r.candidate("candidate:2")
        assertEquals(emptyList<PeerMessage.Candidate>(), r.peer.candidates)
        r.offer()
        assertEquals(listOf("candidate:1", "candidate:2"), r.peer.candidates.map { it.candidate })
        r.candidate("candidate:3")
        assertEquals(3, r.peer.candidates.size)
        // null 表示对方候选收集结束。
        r.signal.receive("""{"type":"candidate","from":"h","candidate":null,"sdpMid":null,"sdpMLineIndex":null}""")
        assertEquals(3, r.peer.candidates.size)
    }

    // Chromium 发的主机候选里不写地址，只写一个 mDNS 名字（见 CandidateHints）。
    private val mdnsV4 = "0c7094a3-f1b4-4c25-8196-2eb51c3f4245.local"
    private val mdnsV6 = "9bf75a19-dd36-480f-94ca-bf398bf8be32.local"

    @Test
    fun `an mDNS host candidate is also tried at the address of LAN signaling`() {
        // 局域网信令跑在宿主自己进程里：宿主的 mDNS 名字解析不出来时，把名字换成信令地址上的 IP 再试一次。
        val r = Rig(hostPort = "192.168.1.3:8899")
        r.start()
        r.welcome()
        // 先于 offer 到达的也一样缓存，等 setRemoteDescription 之后再交给连接。
        r.signal.receive(
            """{"type":"candidate","from":"h","candidate":"candidate:1 1 udp 2130706431 $mdnsV4 53123 typ host generation 0 ufrag ABCD network-cost 999",""" +
                """"sdpMid":"1","sdpMLineIndex":1,"usernameFragment":"ABCD"}""",
        )
        r.config()
        r.offer()
        r.signal.receive(
            """{"type":"candidate","from":"h","candidate":"candidate:2 1 udp 2130706431 $mdnsV6 53123 typ host generation 0 ufrag ABCD network-cost 999",""" +
                """"sdpMid":"1","sdpMLineIndex":1,"usernameFragment":"ABCD"}""",
        )
        val plain = r.peer.candidates.filter { !it.candidate.orEmpty().contains(".local") }
        assertEquals("IPv4、IPv6 两个名字换到同一个 IPv4 地址上指向同一个位置，只补一次", 1, plain.size)
        val hint = plain[0]
        assertEquals("candidate:1 1 udp 2130706431 192.168.1.3 53123 typ host generation 0 ufrag ABCD network-cost 999", hint.candidate)
        assertEquals("1", hint.sdpMid)
        assertEquals(1, hint.sdpMLineIndex)
        assertEquals("ABCD", hint.usernameFragment)
        // 原来的那条照常交给 WebRTC（真机上多播 DNS 能解析时两条是同一个地址，WebRTC 自己会合并）。
        assertEquals(listOf(mdnsV4, "192.168.1.3", mdnsV6), r.peer.candidates.map { it.candidate!!.split(' ')[4] })
    }

    @Test
    fun `an mDNS host candidate is left alone unless signaling runs on the host itself`() {
        // 跨网络信令不在宿主上（域名或公网地址），没有可以用的地址；主机名不猜。
        for (hostPort in listOf("example.com:8787", "203.0.113.9:8787", "mac.local:8899", "[fe80::1%en1]:8899", "[fd00::5]:8899")) {
            val r = Rig(hostPort = hostPort)
            r.start()
            r.welcome()
            r.config()
            r.offer()
            r.candidate("candidate:1 1 udp 2130706431 $mdnsV4 53123 typ host")
            assertEquals(hostPort, listOf(mdnsV4), r.peer.candidates.map { it.candidate!!.split(' ')[4] })
        }
        // 地址里没有端口也认（手动输入时可以只写 IP）。
        val lan = Rig(hostPort = "10.2.3.4")
        lan.start()
        lan.welcome()
        lan.config()
        lan.offer()
        lan.candidate("candidate:1 1 udp 2130706431 $mdnsV4 53123 typ host")
        assertEquals(listOf(mdnsV4, "10.2.3.4"), lan.peer.candidates.map { it.candidate!!.split(' ')[4] })
    }

    @Test
    fun `candidates that already carry an address are passed through unchanged`() {
        val r = Rig(hostPort = "192.168.1.3:8899")
        r.start()
        r.welcome()
        r.config()
        r.offer()
        val lines = listOf(
            "candidate:1 1 udp 2130706431 192.168.1.3 53123 typ host",
            "candidate:2 1 udp 1694498815 104.28.213.172 53123 typ srflx raddr 192.168.1.3 rport 53123",
            "candidate:3 1 udp 41885439 203.0.113.9 40000 typ relay raddr 192.168.1.3 rport 53123",
            "candidate:4 1 tcp 1518280447 192.168.1.3 9 typ host tcptype active",
            // 不是主机类型的候选即使名字以 .local 结尾也不动。
            "candidate:5 1 udp 1694498815 $mdnsV4 53123 typ srflx",
        )
        for (line in lines) r.candidate(line)
        assertEquals(lines, r.peer.candidates.map { it.candidate })
    }

    @Test
    fun `added address hints do not use up the candidate limit`() {
        // 协议 3.2 的 64 条限制数的是宿主发来的；手机自己补的不占名额。
        val r = Rig(hostPort = "192.168.1.3:8899")
        r.start()
        r.welcome()
        r.config()
        r.offer()
        repeat(Proto.MAX_CANDIDATES_PER_SESSION) { r.candidate("candidate:$it 1 udp 2130706431 $mdnsV4 $it typ host") }
        r.candidate("candidate:999 1 udp 2130706431 $mdnsV4 999 typ host")
        assertEquals(Proto.MAX_CANDIDATES_PER_SESSION * 2, r.peer.candidates.size)
    }

    @Test
    fun `candidates beyond the protocol limits are ignored`() {
        // 协议 3.2：每个会话每个方向最多 64 条，单条不超过 1024 字节，超出的接收方忽略。
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        repeat(Proto.MAX_CANDIDATES_PER_SESSION) { r.candidate("candidate:$it") }
        r.candidate("candidate:one-too-many")
        r.offer()
        r.candidate("candidate:late")
        assertEquals(Proto.MAX_CANDIDATES_PER_SESSION, r.peer.candidates.size)
    }

    @Test
    fun `oversized candidates are ignored`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        val prefix = "candidate:9 1 udp 1 10.0.0.2 6000 typ host "
        val fits = prefix + "x".repeat(Proto.MAX_CANDIDATE_CHARS - prefix.length)
        assertEquals(Proto.MAX_CANDIDATE_CHARS, fits.toByteArray(Charsets.UTF_8).size)
        r.candidate(fits)
        assertEquals(1, r.peer.candidates.size)
        r.candidate(fits + "x")
        assertEquals(1, r.peer.candidates.size)
        // 中文一个字符占 3 个字节：按字节算。
        val wide = prefix + "中".repeat((Proto.MAX_CANDIDATE_CHARS - prefix.length) / 3)
        assertTrue(wide.length < Proto.MAX_CANDIDATE_CHARS)
        assertTrue(wide.toByteArray(Charsets.UTF_8).size <= Proto.MAX_CANDIDATE_CHARS)
        r.candidate(wide)
        assertEquals(2, r.peer.candidates.size)
        r.candidate(wide + "中")
        assertEquals(2, r.peer.candidates.size)
    }

    @Test
    fun `local candidates are forwarded to the host over signaling within the limits`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        val sdp = "candidate:9 1 udp 1 10.0.0.2 6000 typ host"
        r.peer.localCandidate(sdp, sdpMid = "1", sdpMLineIndex = 1)
        val sent = Json.parseObject(r.signal.sent.single())
        assertEquals("candidate", sent["type"])
        assertEquals("h", sent["to"])
        assertEquals(sdp, sent["candidate"])
        assertEquals("1", sent["sdpMid"])
        assertEquals(1L, sent.optLong("sdpMLineIndex"))

        // 候选收集结束的标记不用发；超长和超出条数的也不发。
        r.peer.localCandidate(null, sdpMid = null, sdpMLineIndex = 0)
        r.peer.localCandidate("y".repeat(Proto.MAX_CANDIDATE_CHARS + 1), sdpMid = null, sdpMLineIndex = 0)
        assertEquals(1, r.signal.sent.size)
        repeat(Proto.MAX_CANDIDATES_PER_SESSION - 1) { r.peer.localCandidate("candidate:$it", sdpMid = null, sdpMLineIndex = 0) }
        assertEquals(Proto.MAX_CANDIDATES_PER_SESSION, r.signal.sent.size)
        r.peer.localCandidate("candidate:overflow", sdpMid = null, sdpMLineIndex = 0)
        assertEquals(Proto.MAX_CANDIDATES_PER_SESSION, r.signal.sent.size)
    }

    @Test
    fun `a channel that never opens ends the session as an ICE failure`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        r.clock.advance(19_999)
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        r.clock.advance(1)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.ICE_FAILED, r.state.endCause)
        assertEquals("channel-timeout", r.state.endDetail)
        assertTrue(r.peer.closed)
        r.clock.advance(120_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `the channel timeout is cancelled once the channel opens`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        r.clock.advance(19_000)
        r.openChannel()
        r.srpReply()
        r.pairedReply()
        r.clock.advance(120_000)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    @Test
    fun `ICE failing before the channel opens is a connection failure`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        r.peer.fail()
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.ICE_FAILED, r.state.endCause)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `ICE failing on a working connection reconnects`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.fail()
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertFalse(r.state.inputEnabled)
        r.clock.advance(1000)
        assertEquals(2, r.signals.size)
    }

    @Test
    fun `a closed peer connection reconnects at once`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.state(PeerState.CLOSED)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertFalse(r.state.inputEnabled)
    }

    @Test
    fun `a brief disconnection recovers without reconnecting`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.state(PeerState.DISCONNECTED)
        // 可能只是切换 Wi-Fi / 蜂窝网络：先等几秒，期间连接照常可用。
        r.clock.advance(4_999)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertTrue(r.state.inputEnabled)
        r.peer.state(PeerState.CONNECTED)
        r.clock.advance(60_000)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertEquals(1, r.signals.size)
        assertFalse(r.peer.closed)
    }

    @Test
    fun `a disconnection that does not recover reconnects after a few seconds`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.peer.state(PeerState.DISCONNECTED)
        r.clock.advance(5_000)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertFalse(r.state.inputEnabled)
        assertTrue(r.peer.closed)
        assertTrue(r.signal.closedByUs)
        r.clock.advance(1000)
        assertEquals(2, r.signals.size)
    }

    @Test
    fun `a disconnection before the channel opens is left to the connection timeout`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        r.peer.state(PeerState.DISCONNECTED)
        r.clock.advance(6_000)
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        // 等到能自己恢复：通道打开，照常配对。
        r.peer.openChannel()
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    @Test
    fun `a closed channel reconnects`() {
        val r = Rig()
        r.connectUpToChannel()
        r.peer.closeChannel()
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
    }

    @Test
    fun `a failing answer ends the session with an internal error`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.peer.answerFails = true
        r.offer()
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.INTERNAL_ERROR, r.state.endCause)
        assertTrue(r.signal.sent.isEmpty())
    }

    // ------------------------------------------------------------------ 超时

    @Test
    fun `the welcome timeout is cancelled when the welcome arrives`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.clock.advance(14_999)
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a host that never sends an offer ends the session without reconnecting`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.clock.advance(15_000)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.HOST_GONE, r.state.endCause)
        assertEquals("no-offer", r.state.endDetail)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `the offer timeout is cancelled when the offer arrives`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.clock.advance(14_000)
        r.offer()
        r.clock.advance(5000)
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
    }

    @Test
    fun `the phone waits for the host on the same connection`() {
        val r = Rig()
        r.start()
        r.welcome(host = false)
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        r.clock.advance(19_000)
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        r.hostJoined()
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        r.clock.advance(1000)
        r.config()
        assertEquals(1, r.peers.size)
        r.offer()
        assertEquals("answer", Json.parseObject(r.signal.sent.single())["type"])
    }

    @Test
    fun `a host that never comes ends the session without reconnecting`() {
        val r = Rig()
        r.start()
        r.welcome(host = false)
        r.clock.advance(20_000)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.HOST_GONE, r.state.endCause)
        assertEquals("host-absent", r.state.endDetail)
        assertEquals(0, r.state.reconnectAttempt)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a room without a host is retried every second and a half before giving up`() {
        val r = Rig()
        r.start()
        r.signal.receive("""{"type":"error","code":"no-host"}""")
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        // 服务端随后以 4007 关闭连接：不算第二次失败。
        r.signal.onClosed(4007, "no host")
        r.clock.advance(1499)
        assertEquals(1, r.signals.size)
        r.clock.advance(1)
        assertEquals(2, r.signals.size)

        // 电脑端一直没有连上：协议要求隔 1–2 秒重试，几次之后告诉用户电脑端还没有准备好。
        repeat(4) {
            r.signal.receive("""{"type":"error","code":"no-host"}""")
            r.signal.onClosed(4007, null)
            r.clock.advance(1500)
        }
        assertEquals(6, r.signals.size)
        r.signal.receive("""{"type":"error","code":"no-host"}""")
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.HOST_NOT_READY, r.state.endCause)
        assertEquals("no-host", r.state.endDetail)
        r.clock.advance(600_000)
        assertEquals(6, r.signals.size)
    }

    @Test
    fun `the no-host close code alone also triggers the retry`() {
        val r = Rig()
        r.start()
        r.signal.onClosed(4007, null)
        r.clock.advance(1500)
        assertEquals(2, r.signals.size)
        // 宿主来了：照常连接，重试次数清零。
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    // ------------------------------------------------------------------ 断线重连

    @Test
    fun `the host leaving triggers a reconnect that pairs again with the token`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        val firstPeer = r.peer
        val firstSignal = r.signal
        r.signal.receive("""{"type":"left","id":"h"}""")
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertEquals(1, r.state.reconnectAttempt)
        assertFalse(r.state.inputEnabled)
        assertTrue(firstPeer.closed)
        assertTrue(firstSignal.closedByUs)

        r.clock.advance(1000)
        assertEquals(2, r.signals.size)
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        // 新的连接是全新的会话：必须重新配对，闸门重新关上。
        assertEquals(listOf("hello", "pair-start"), r.sentInputs().map { it["type"] })
        assertEquals("token", r.last("pair-start")["method"])
        assertFalse(r.state.inputEnabled)
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertEquals(2, r.pairedCount)
    }

    @Test
    fun `a reconnect after losing the connection pairs again with the verified code`() {
        val r = Rig(token = null)
        r.connectUpToChannel()
        r.driver.pair("123456")
        r.paired()
        r.signal.onFailureToPeer() // 模拟信令断开
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(1000)
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        assertEquals("code", r.last("pair-start")["method"])
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertFalse(r.state.inputEnabled)
    }

    @Test
    fun `reconnects back off and finally end with the last cause`() {
        val r = Rig()
        r.start()
        val start = r.clock.now
        repeat(5) { attempt ->
            r.clock.advance(15_000)
            assertEquals(SessionPhase.RECONNECTING, r.state.phase)
            assertEquals(attempt + 1, r.state.reconnectAttempt)
            val expected = start + 15_000L * (attempt + 1) + listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L)[attempt]
            assertEquals(expected, r.clock.now)
            r.clock.advance(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L)[attempt])
            assertEquals(attempt + 2, r.signals.size)
        }
        r.clock.advance(15_000)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.SIGNAL_UNREACHABLE, r.state.endCause)
        assertEquals(5, r.state.reconnectAttempt)
        assertEquals(6, r.signals.size)
        // 结束之后不会再重连。
        r.clock.advance(600_000)
        assertEquals(6, r.signals.size)
    }

    @Test
    fun `a successful reconnect resets the retry budget`() {
        val r = Rig()
        r.start()
        r.clock.advance(15_000)
        r.clock.advance(1000)
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        r.paired()
        // 第二次掉线又从头开始计 5 次。
        r.peer.closeChannel()
        assertEquals(1, r.state.reconnectAttempt)
    }

    @Test
    fun `a reconnect attempt does not wait long for an absent host`() {
        val r = Rig()
        r.start()
        r.signal.onFailureToPeer()
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(1000)
        r.welcome(host = false)
        r.clock.advance(2999)
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        r.clock.advance(1)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertEquals(2, r.state.reconnectAttempt)
    }

    @Test
    fun `stale callbacks from a dropped connection are ignored`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        val oldPeer = r.peer
        val oldSignal = r.signal
        r.signal.receive("""{"type":"left","id":"h"}""")
        oldPeer.message("""{"type":"bye","reason":"host-shutdown"}""")
        oldPeer.fail()
        oldPeer.closeChannel()
        oldSignal.onClosed(1006, "abnormal")
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(1000)
        assertEquals(SessionPhase.CONNECTING, r.state.phase)
        assertEquals(2, r.signals.size)
    }

    @Test
    fun `a pair-srp from a dropped connection cannot complete a pairing on the new one`() {
        val r = Rig()
        r.connectUpToChannel()
        val oldPeer = r.peer
        val oldA = r.last("pair-start")["a"]
        // 旧的 a 已经发给宿主，连接断了；新连接上重新发起，a 重新生成。
        r.peer.closeChannel()
        r.clock.advance(1000)
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        assertEquals(PairStage.STARTED, r.state.pairing?.stage)
        assertFalse("每次配对的临时私钥都重新生成", oldA == r.last("pair-start")["a"])
        // 旧连接上迟到的 pair-srp 被丢弃，新连接上的配对还在等它自己的回应。
        oldPeer.message("""{"type":"pair-srp","method":"token","salt":"${Crypto.base64UrlEncode(SALT_TOKEN)}","b":"${Crypto.base64UrlEncode(Srp.pad(BigInteger.TWO))}"}""")
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertEquals(PairStage.STARTED, r.state.pairing?.stage)
        assertEquals(0, r.count("pair-confirm"))
        // 新连接上照常配对。
        r.paired()
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    // ------------------------------------------------------------------ 信令断开与拒绝

    @Test
    fun `signaling closing before the host is seen is retried`() {
        val r = Rig()
        r.start()
        r.clock.advance(2000)
        r.signal.fail(IllegalStateException("refused"))
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(1000)
        assertEquals(2, r.signals.size)
        // 重连一直失败，最后按「连不上信令」结束。
        r.clock.advance(600_000)
        assertEquals(EndCause.SIGNAL_UNREACHABLE, r.state.endCause)
    }

    @Test
    fun `signaling closing after the host was seen means the connection was lost`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.signal.onClosed(1006, null)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        assertTrue(r.peer.closed)
        // 之后每次重连都等不到 welcome：次数用完时按最后这次的原因结束，并记着试了 5 次。
        r.clock.advance(600_000)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.SIGNAL_UNREACHABLE, r.state.endCause)
        assertEquals(5, r.state.reconnectAttempt)
    }

    @Test
    fun `a rejected credential or a full room is not retried`() {
        val wrongCredential = Rig()
        wrongCredential.start()
        wrongCredential.signal.onClosed(4003, "unauthorized")
        assertEquals(SessionPhase.ENDED, wrongCredential.state.phase)
        assertEquals(EndCause.SIGNAL_REJECTED, wrongCredential.state.endCause)
        assertEquals("unauthorized", wrongCredential.state.endDetail)

        val full = Rig()
        full.start()
        full.signal.onClosed(4002, "room-full")
        assertEquals(EndCause.SIGNAL_REJECTED, full.state.endCause)
        assertEquals("room-full", full.state.endDetail)

        val explicit = Rig()
        explicit.start()
        explicit.signal.receive("""{"type":"error","code":"unauthorized","message":"bad guest credential"}""")
        assertEquals(EndCause.SIGNAL_REJECTED, explicit.state.endCause)
        assertEquals("unauthorized", explicit.state.endDetail)
    }

    @Test
    fun `a handshake rejected with 400 or 503 is not retried`() {
        // 协议附录 B.3：400 是参数不合法（地址或手动输入的内容有误），503 是信令服务没有配置好。
        val badRequest = Rig()
        badRequest.start()
        badRequest.signal.handshakeRejected(400)
        assertEquals(SessionPhase.ENDED, badRequest.state.phase)
        assertEquals(EndCause.SIGNAL_REJECTED, badRequest.state.endCause)
        assertEquals("bad-request", badRequest.state.endDetail)

        val unavailable = Rig()
        unavailable.start()
        unavailable.signal.handshakeRejected(503)
        assertEquals(SessionPhase.ENDED, unavailable.state.phase)
        assertEquals(EndCause.SIGNAL_REJECTED, unavailable.state.endCause)
        assertEquals("unavailable", unavailable.state.endDetail)
        // 「不要反复重试」：等再久也没有第二次连接。
        unavailable.clock.advance(600_000)
        assertEquals(1, unavailable.signals.size)
    }

    @Test
    fun `other HTTP errors at the handshake are retried like an unreachable server`() {
        val r = Rig()
        r.start()
        r.signal.handshakeRejected(502)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(1000)
        assertEquals(2, r.signals.size)
    }

    @Test
    fun `a signaling error that needs no action is ignored`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.signal.receive("""{"type":"error","code":"no-such-peer","to":"h"}""")
        r.signal.receive("""{"type":"error","code":"rate-limited"}""")
        r.signal.receive("""{"type":"pong"}""")
        r.signal.receive("""{"type":"something-new"}""")
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
    }

    @Test
    fun `handshake messages from connections other than the host are ignored`() {
        // 协议 3.5 第 6 点：房间里的其它连接也是手机。只处理来自宿主（h）的消息。
        val r = Rig()
        r.start()
        r.welcome()
        r.signal.receive("""{"type":"config","from":"pzzz99","iceServers":[{"urls":"stun:evil.example.com:3478"}]}""")
        r.signal.receive(json("type" to "offer", "from" to "pzzz99", "sdp" to sdpWith(FP_HOST)))
        r.signal.receive("""{"type":"candidate","from":"pzzz99","candidate":"candidate:1","sdpMid":"0","sdpMLineIndex":0}""")
        r.signal.receive("""{"type":"bye","from":"pzzz99","reason":"host-shutdown"}""")
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        assertTrue(r.peers.isEmpty())
        // 宿主的照常处理。
        r.config()
        r.offer()
        assertEquals(sdpWith(FP_HOST), r.peer.offer)
    }

    @Test
    fun `bye reasons end the session without reconnecting`() {
        val cases = mapOf(
            "host-shutdown" to EndCause.HOST_SHUTDOWN,
            "control-revoked" to EndCause.CONTROL_REVOKED,
            "too-many-devices" to EndCause.TOO_MANY_DEVICES,
            "pair-lockout" to EndCause.PAIR_LOCKOUT,
            "pair-locked" to EndCause.PAIR_LOCKED,
            "unpaired-timeout" to EndCause.UNPAIRED_TIMEOUT,
            "ice-failed" to EndCause.ICE_FAILED,
            "replaced" to EndCause.REPLACED,
            "unsupported-version" to EndCause.UNSUPPORTED_VERSION,
        )
        for ((reason, cause) in cases) {
            val r = Rig()
            r.connectUpToChannel()
            r.paired()
            r.peer.message("""{"type":"bye","reason":"$reason"}""")
            assertEquals(reason, SessionPhase.ENDED, r.state.phase)
            assertEquals(reason, cause, r.state.endCause)
            assertTrue(reason, r.peer.closed)
            r.clock.advance(60_000)
            assertEquals(reason, 1, r.signals.size)
        }
    }

    @Test
    fun `a connection replaced while still unpaired ends without reconnecting`() {
        val r = Rig()
        r.connectUpToChannel()
        r.peer.message("""{"type":"bye","reason":"replaced"}""")
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.REPLACED, r.state.endCause)
        r.clock.advance(60_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `bye over signaling also ends the session`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.signal.receive("""{"type":"bye","from":"h","reason":"unpaired-timeout"}""")
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.UNPAIRED_TIMEOUT, r.state.endCause)
    }

    // ------------------------------------------------------------------ 用户断开与释放

    @Test
    fun `disconnecting tells the host and leaves the room`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.driver.disconnect()
        // PROTOCOL.md 16 ④：通道上松开一切，信令上 bye + leave。
        assertEquals("""{"type":"release"}""", r.peer.sent.last())
        assertEquals(
            listOf(
                answerJson(),
                """{"type":"bye","to":"h","reason":"user-disconnect"}""",
                """{"type":"leave"}""",
            ),
            r.signal.sent,
        )
        assertTrue(r.peer.closed)
        assertTrue(r.signal.closedByUs)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.USER, r.state.endCause)
        // 之后迟到的消息不能改变结果，也不会重连。
        r.peer.message("""{"type":"bye","reason":"host-shutdown"}""")
        r.signal.onClosed(1006, null)
        r.clock.advance(60_000)
        assertEquals(EndCause.USER, r.state.endCause)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `dispose releases everything and silences the driver`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.driver.dispose()
        assertTrue(r.signal.closedByUs)
        assertTrue(r.peer.closed)
        val states = r.states.size
        r.clock.advance(60_000)
        r.signal.receive("""{"type":"left","id":"h"}""")
        r.peer.fail()
        assertEquals(states, r.states.size)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a failure to create the connection ends the session`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.failPeerCreation = true
        r.config()
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.INTERNAL_ERROR, r.state.endCause)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `malformed messages are ignored`() {
        val r = Rig()
        r.connectUpToChannel()
        r.signal.receive("not json at all")
        r.signal.receive("""{"type":"offer"}""")
        r.signal.receive("""{"nonsense":true}""")
        r.peer.message("{oops")
        r.peer.message("""{"type":"something-new"}""")
        r.peer.message("""{"type":"paired","m2":123}""")
        assertEquals(SessionPhase.PAIRING, r.state.phase)
        assertEquals(listOf("hello", "pair-start"), r.sentInputs().map { it["type"] })
    }

    @Test
    fun `a session that recovers forgets how many reconnects it took`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.signal.onClosed(1006, null)
        assertEquals(1, r.state.reconnectAttempt)
        r.clock.advance(1000)
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        assertEquals(1, r.state.reconnectAttempt)
        r.paired()
        assertEquals(0, r.state.reconnectAttempt)
        // 之后用户主动断开，不能说成「自动重连失败」。
        r.driver.disconnect()
        assertEquals(EndCause.USER, r.state.endCause)
        assertEquals(0, r.state.reconnectAttempt)
    }

    @Test
    fun `disconnecting while reconnecting is not reported as a failed reconnect`() {
        val r = Rig()
        r.connectUpToChannel()
        r.paired()
        r.signal.onClosed(1006, null)
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.driver.disconnect()
        assertEquals(EndCause.USER, r.state.endCause)
        assertEquals(0, r.state.reconnectAttempt)
        r.clock.advance(60_000)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a welcome delivered inside connect is not lost`() {
        // 信令实现可能在 connect() 里就回调（握手一完成 welcome 就到）。这时连接必须已经登记好：
        // 丢了 welcome 的话 15 秒后会按「信令没回应」断开重连，而会话其实一直是好的。
        val r = Rig()
        r.welcomeInsideConnect = true
        r.start()
        assertEquals(SessionPhase.NEGOTIATING, r.state.phase)
        r.config()
        r.offer()
        r.openChannel()
        r.paired()
        // 远超 welcome 的超时时间：不能自己断开。
        r.clock.advance(120_000)
        assertEquals(SessionPhase.PAIRED, r.state.phase)
        assertEquals(1, r.signals.size)
    }

    @Test
    fun `a signaling connection that throws while connecting counts as unreachable`() {
        val r = Rig()
        r.failSignalConnect = true
        r.start()
        assertEquals(SessionPhase.RECONNECTING, r.state.phase)
        r.clock.advance(60_000)
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.SIGNAL_UNREACHABLE, r.state.endCause)
        // 1 次首连 + 5 次重连。
        assertEquals(6, r.signals.size)
    }

    @Test
    fun `a newer protocol version is reported but tolerated`() {
        val r = Rig()
        r.start()
        r.welcome(proto = 3)
        r.config()
        r.offer()
        r.openChannel()
        r.srpReply()
        r.pairedReply(proto = 3)
        assertEquals(2, r.notices.size)
        assertTrue(r.notices.all { it.contains("请更新本应用") })
        assertEquals(SessionPhase.PAIRED, r.state.phase)
    }

    @Test
    fun `state changes are reported in order and only when something changed`() {
        val r = Rig()
        r.start()
        r.welcome()
        r.config()
        r.offer()
        r.openChannel()
        r.srpReply()
        r.pairedReply()
        r.pairedReply()
        assertEquals(
            listOf(
                SessionPhase.CONNECTING,
                SessionPhase.NEGOTIATING,
                SessionPhase.AWAITING_PAIR,
                SessionPhase.PAIRING,
                // pair-confirm 发出之后阶段不变，但配对的步骤变了，界面要跟着更新。
                SessionPhase.PAIRING,
                SessionPhase.PAIRED,
            ),
            r.states.map { it.phase },
        )
    }

    // ================================================================== 工具

    /**
     * 冒充者占着「宿主」的位置，但手里没有真秘密：用它猜的那一个走完流程，再硬算一个「证明」。
     * 手机只认按真秘密算出来的那一个：配对不成立，断开，也不重连，期间没有发出任何输入。
     */
    private fun assertImpostorIsRejected(r: Rig, guess: Srp.HostSecret, alreadyConnected: Boolean = false) {
        if (!alreadyConnected) r.connectUpToChannel()
        r.srpReply(secret = guess)
        val impostor = r.host
        r.pairedReply(m2 = Crypto.base64UrlEncode(impostor.forgedM2(FP_HOST, FP_PHONE)))
        assertEquals(SessionPhase.ENDED, r.state.phase)
        assertEquals(EndCause.AUTH_FAILED, r.state.endCause)
        assertEquals("m2-mismatch", r.state.endDetail)
        assertEquals(listOf("hello", "pair-start", "pair-confirm", "bye"), r.sentInputs().map { it["type"] })
        assertFalse(r.state.inputEnabled)
        assertEquals(0, r.pairedCount)
        assertNull(r.driver.verifiedPairingCode)
        assertEquals("""{"type":"bye","reason":"auth-failed"}""", r.peer.sent.last())
        assertEquals("""{"type":"bye","to":"h","reason":"auth-failed"}""", r.signal.sent.last())
        assertTrue(r.peer.closed)
        assertTrue(r.signal.closedByUs)
        // 协议第 6 节：不要自动重试，由用户决定是否重新连接。
        r.clock.advance(600_000)
        assertEquals(1, r.signals.size)
    }

    private companion object {
        const val CODE = "123456"
        const val TOKEN = "q3FZ7wL0eT9yK2mN4xRQ1A"

        val SALT_CODE = ByteArray(Srp.SALT_BYTES) { it.toByte() }
        val SALT_TOKEN = ByteArray(Srp.SALT_BYTES) { (it + 0x40).toByte() }

        /** 电脑端的临时私钥 b（测试里固定）。 */
        val HOST_B = BigInteger("0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF", 16)

        /** 双方 SDP 里的 DTLS 指纹。 */
        val FP_HOST = Crypto.hexDecode("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")!!
        val FP_PHONE = Crypto.hexDecode("ffe0fdcfdbe7d9d1c3b5a79f8b9b8d9fafb3bdc7c5d1dfd9e7eff3fbf7e3cda1")!!

        /** 别的连接的指纹（中间人的）。 */
        val FP_OTHER = Crypto.hexDecode("aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55aa55")!!

        /** 一条信令消息的 JSON（SDP 里有换行，要经过转义）。 */
        fun json(vararg pairs: Pair<String, Any?>): String = Json.write(com.p2pscreen.core.protocol.jsonObject(*pairs))

        /** 手机对 offer 的回答在信令上的样子。 */
        fun answerJson(): String = json("type" to "answer", "to" to "h", "sdp" to sdpWith(FP_PHONE))

        /** [Rig.pairedReply] 的默认值：用核对成功之后算出的证明。 */
        const val VERIFY = "verify-with-the-computed-proof"

        fun fingerprintLine(fp: ByteArray) = "a=fingerprint:sha-256 " + fp.joinToString(":") { "%02x".format(it) }

        /** 一段带 DTLS 指纹的 SDP（会话级的没有，第一个媒体段的和第二个媒体段的相同，BUNDLE）。 */
        fun sdpWith(fp: ByteArray): String = buildString {
            append("v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n")
            append("a=group:BUNDLE 0 1\r\na=msid-semantic: WMS\r\n")
            append("m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\nc=IN IP4 0.0.0.0\r\n")
            append("a=ice-ufrag:EsAw\r\na=ice-pwd:P2uYro0UCOQ4zxjKXaWCBui1\r\na=setup:actpass\r\na=mid:0\r\n")
            append(fingerprintLine(fp)).append("\r\n")
            append("m=video 9 UDP/TLS/RTP/SAVPF 96 97\r\nc=IN IP4 0.0.0.0\r\na=ice-ufrag:EsAw\r\n")
            append("a=ice-pwd:P2uYro0UCOQ4zxjKXaWCBui1\r\na=setup:actpass\r\na=mid:1\r\na=recvonly\r\n")
            append(fingerprintLine(fp)).append("\r\n")
        }
    }

    /** 随机数来源固定：每次配对的临时私钥 a 都由它给出（重放参考实现生成的向量用）。 */
    private class FixedRandom(private val bytes: ByteArray) : SecureRandom() {
        override fun nextBytes(buffer: ByteArray) {
            check(buffer.size == bytes.size) { "unexpected request for ${buffer.size} random bytes" }
            bytes.copyInto(buffer)
        }
    }

    /** 虚拟时钟 + 定时器队列。 */
    private class FakeScheduler {
        var now = 100_000L
            private set

        private var order = 0L
        private val tasks = PriorityQueue<Task>(compareBy({ it.at }, { it.order }))

        private class Task(val at: Long, val order: Long, val action: () -> Unit) {
            var cancelled = false
        }

        fun after(delayMs: Long, action: () -> Unit): Cancellable {
            val task = Task(now + delayMs, order++, action)
            tasks += task
            return Cancellable { task.cancelled = true }
        }

        /** 推进 [ms] 毫秒，依次执行到期的任务（包括执行过程中新排进去的）。 */
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val task = tasks.peek() ?: break
                if (task.at > end) break
                tasks.poll()
                if (task.cancelled) continue
                now = maxOf(now, task.at)
                task.action()
            }
            now = end
        }
    }

    /** 一条信令连接：记录手机发出的消息，测试代码直接往里面塞服务端的消息。 */
    private class FakeSignal(val listener: SignalLink.Listener) : SignalLink {
        var url: String? = null
        var closedByUs = false
        val sent = ArrayList<String>()

        /** 握手一完成就回调：welcome 在 connect() 返回之前送到。 */
        var greetInsideConnect = false

        /** 模拟 connect() 直接抛异常（例如地址无法解析）。 */
        var failConnect = false

        override fun connect(url: String) {
            this.url = url
            if (failConnect) throw IllegalStateException("invalid url")
            listener.onOpen()
            if (greetInsideConnect) {
                listener.onMessage(
                    """{"type":"welcome","id":"pabc12","room":"abcdefghijklmnop","proto":2,"server":"test","peers":[{"id":"h","name":"Mac"}]}""",
                )
            }
        }

        override fun send(text: String): Boolean {
            if (closedByUs) return false
            sent += text
            return true
        }

        override fun close() {
            closedByUs = true
        }

        fun receive(text: String) = listener.onMessage(text)

        fun onFailureToPeer() = listener.onFailure(IllegalStateException("connection reset"))

        fun onClosed(code: Int, reason: String?) = listener.onClosed(code, reason)
        fun fail(error: Throwable) = listener.onFailure(error)

        /** 模拟信令服务在 WebSocket 握手阶段就回了 HTTP [status]（协议附录 B.3）。 */
        fun handshakeRejected(status: Int) =
            listener.onHandshakeRejected(status, IllegalStateException("Expected HTTP 101 response but was '$status'"))
    }

    /** 一条手机侧的 PeerConnection。 */
    private class FakePeer(
        val iceServers: List<IceServer>,
        val listener: PeerTransport.Listener,
        /** 手机 answer 的 SDP，带着手机这一侧的 DTLS 指纹。 */
        val answerSdp: String,
    ) : PeerTransport {
        var offer: String? = null
        var answerFails = false
        val candidates = ArrayList<PeerMessage.Candidate>()
        val sent = ArrayList<String>()
        var channelOpen = false
            private set
        var closed = false
            private set

        override fun acceptOffer(sdp: String, onAnswer: (String?) -> Unit) {
            offer = sdp
            onAnswer(if (answerFails) null else answerSdp)
        }

        override fun addCandidate(candidate: PeerMessage.Candidate): Boolean {
            if (candidate.candidate == null || closed) return false
            return candidates.add(candidate)
        }

        override fun send(text: String): Boolean {
            if (!channelOpen || closed) return false
            return sent.add(text)
        }

        override fun close() {
            closed = true
            channelOpen = false
        }

        fun openChannel() {
            channelOpen = true
            listener.onChannelState(open = true, closed = false)
        }

        fun closeChannel() {
            channelOpen = false
            listener.onChannelState(open = false, closed = true)
        }

        fun fail() = state(PeerState.FAILED)

        fun state(state: PeerState) = listener.onPeerState(state)

        fun message(json: String) = listener.onChannelMessage(json)

        fun localCandidate(sdp: String?, sdpMid: String?, sdpMLineIndex: Int) =
            listener.onLocalCandidate(PeerMessage.Candidate(sdp, sdpMid, sdpMLineIndex))
    }

    /** 假的电脑端：只会说配对那几句（协议第 6 节）。测试按需要让它老实，或者出错。 */
    private class FakeHost {
        val code = Srp.HostSecret(SALT_CODE, CODE)
        val token = Srp.HostSecret(SALT_TOKEN, TOKEN)

        /** 当前这一次配对（电脑端一侧的状态）。 */
        var attempt: Srp.HostAttempt? = null
        var method: PairMethod? = null

        /** 这条连接上手机的证明不对了几次。 */
        var failures = 0

        fun secret(method: PairMethod) = if (method == PairMethod.CODE) code else token

        /**
         * 不管手机的证明对不对，都算出一个 m2：冒充者手里没有真秘密，就拿它猜的那一个硬算一个「证明」，
         * 想让手机相信它就是这台电脑。
         */
        fun forgedM2(fpHost: ByteArray, fpPhone: ByteArray): ByteArray {
            val a = checkNotNull(attempt)
            val u = Srp.scramble(a.phonePublic, a.publicKey)
            return Srp.proofs(a.phonePublic, a.publicKey, a.secret.salt, Srp.sessionKey(a.hostSecret(u), fpHost, fpPhone)).m2
        }
    }

    /**
     * 一台手机、一台假电脑和它需要的全部替身。[token] 为 null 表示二维码里没有令牌。
     */
    private inner class Rig(
        token: String? = TOKEN,
        initialCode: String? = null,
        holding: () -> Boolean = { false },
        quality: QualityLevel = QualityLevel.AUTO,
        /** 配对用的随机数来源。 */
        random: SecureRandom? = null,
        /** 两端 SDP 里的 DTLS 指纹。 */
        offerFp: ByteArray = FP_HOST,
        answerFp: ByteArray = FP_PHONE,
        /** 信令的主机和端口。默认是跨网络信令的域名；写成内网 IP 就是宿主自带的局域网信令。 */
        hostPort: String = "example.com:8787",
    ) {
        val clock = FakeScheduler()
        val signals = ArrayList<FakeSignal>()
        val peers = ArrayList<FakePeer>()
        val states = ArrayList<SessionState>()
        val pairErrors = ArrayList<String?>()
        val displays = ArrayList<DisplayInfo?>()
        val notices = ArrayList<String>()
        val hostErrorNotices = ArrayList<String>()
        val clipboards = ArrayList<String>()
        val host = FakeHost()
        private val randomSource: SecureRandom? = random
        private val answerSdp: String = sdpWith(answerFp)
        private val offerSdp: String = sdpWith(offerFp)
        var pairedCount = 0
        var failPeerCreation = false

        /** 把驱动的日志打到标准输出（排查单个测试用）。 */
        var trace = false

        /** 建出来的信令连接会在 connect() 里同步送来 welcome。 */
        var welcomeInsideConnect = false

        /** 建出来的信令连接 connect() 时抛异常。 */
        var failSignalConnect = false

        private val target = ConnectTarget(
            wsUrl = "ws://$hostPort/signal?r=abcdefghijklmnop&role=phone&v=2&name=Pixel",
            room = "abcdefghijklmnop",
            token = token,
            guest = null,
            ticket = token?.let { Proto.ticket(it) },
            hostName = null,
            hostPort = hostPort,
            secure = false,
        )

        private val env = object : SessionDriver.Environment {
            override fun createSignal(listener: SignalLink.Listener): SignalLink =
                FakeSignal(listener).also {
                    it.greetInsideConnect = welcomeInsideConnect
                    it.failConnect = failSignalConnect
                    signals += it
                }

            override fun createPeer(iceServers: List<IceServer>, listener: PeerTransport.Listener): PeerTransport {
                check(!failPeerCreation) { "createPeerConnection failed" }
                return FakePeer(iceServers, listener, answerSdp).also { peers += it }
            }

            override fun now(): Long = clock.now

            override fun after(delayMs: Long, action: () -> Unit): Cancellable = clock.after(delayMs, action)

            override fun log(message: String) {
                if (trace) println("[log] $message")
            }

            override fun warn(message: String) {
                if (trace) println("[warn] $message")
            }

            override fun random(): SecureRandom = randomSource ?: super.random()
        }

        private val listener = object : SessionDriver.Listener {
            override fun onState(state: SessionState) {
                states += state
            }

            override fun onPairError(reason: String?) {
                pairErrors += reason
            }

            override fun onHostDisplay(display: DisplayInfo?) {
                displays += display
            }

            override fun onNotice(text: String) {
                notices += text
            }

            override fun onCodedNotice(code: String, args: List<String>) {
                // i18n 之后 driver 只发 code（SessionController 在界面层翻文字）：测试用 zh 桩按资源同一句式翻。
                if (code != "proto-newer") return
                val who = if (args.getOrNull(0) == "signal") "信令服务" else "电脑端"
                val proto = args.getOrNull(1)?.toIntOrNull() ?: return
                val mine = args.getOrNull(2)?.toIntOrNull() ?: return
                notices += "$who 使用的协议版本较新（v$proto），请更新本应用。目前按 v$mine 尽力连接。"
            }

            override fun onHostErrorNotice(code: String) {
                hostErrorNotices += code
            }

            override fun onClipboard(text: String) {
                clipboards += text
            }

            override fun onPaired() {
                pairedCount++
            }
        }

        val driver = SessionDriver(
            target,
            SessionDriver.Profile("Pixel", "android/0.1.0", qualityPreference = { quality }, holdingKeys = holding),
            env,
            listener,
            initialCode,
        )

        val state: SessionState get() = driver.current
        val signal: FakeSignal get() = signals.last()
        val peer: FakePeer get() = peers.last()

        fun start() = driver.start()

        fun welcome(host: Boolean = true, proto: Int? = 2) = signal.receive(
            """{"type":"welcome","id":"pabc12","room":"abcdefghijklmnop","proto":$proto,"server":"test","peers":${
                if (host) """[{"id":"h","name":"Mac"}]""" else "[]"
            }}""",
        )

        fun hostJoined() = signal.receive("""{"type":"joined","peer":{"id":"h","name":"Mac"}}""")

        fun config(iceServers: String = """[{"urls":"stun:stun.example.com:3478"}]""") =
            signal.receive("""{"type":"config","from":"h","iceServers":$iceServers,"video":{"codec":"h264"}}""")

        fun offer(sdp: String = offerSdp) = signal.receive(json("type" to "offer", "from" to "h", "sdp" to sdp))

        fun candidate(sdp: String) =
            signal.receive("""{"type":"candidate","from":"h","candidate":"$sdp","sdpMid":"0","sdpMLineIndex":0}""")

        fun openChannel() = peer.openChannel()

        /** 走到通道打开：welcome（宿主在房间里）→ config → offer → 通道打开。有凭据的话 pair-start 已经发出。 */
        fun connectUpToChannel() {
            start()
            welcome()
            config()
            offer()
            openChannel()
        }

        fun sentInputs(): List<Map<String, Any?>> = peer.sent.map { Json.parseObject(it) }

        /** 手机发出的最后一条 [type] 消息。 */
        fun last(type: String): Map<String, Any?> = sentInputs().last { it["type"] == type }

        fun count(type: String): Int = sentInputs().count { it["type"] == type }

        /**
         * 电脑端回应手机的 pair-start：回 pair-srp。默认按协议老老实实地算；
         * 参数用来让它出错（或者冒充），看手机会不会拒绝。
         */
        fun srpReply(
            /** 用别的秘密：冒充者手里没有真秘密，只能拿猜的那一个。 */
            secret: Srp.HostSecret? = null,
            method: String? = null,
            salt: String? = null,
            b: String? = null,
        ) {
            val start = last("pair-start")
            val asked = PairMethod.fromWireName(start["method"] as String)!!
            val use = secret ?: host.secret(asked)
            val attempt = Srp.hostBegin(use, Crypto.base64UrlDecode(start["a"] as String)!!, privateKey = HOST_B)!!
            host.attempt = attempt
            host.method = asked
            peer.message(
                """{"type":"pair-srp","method":"${method ?: asked.wireName}","salt":"${salt ?: Crypto.base64UrlEncode(use.salt)}",""" +
                    """"b":"${b ?: Crypto.base64UrlEncode(attempt.publicKey)}"}""",
            )
        }

        /**
         * 电脑端核对手机的 pair-confirm，回应 paired（带电脑端的证明 m2）。
         * 证明不对时按协议回 pair-failed。
         *
         * @param m2 [VERIFY] 表示用核对成功之后算出的证明；null 表示不带这个字段；其它值原样填入
         */
        fun pairedReply(
            control: Boolean = true,
            features: String = """["clipboard","quality","display"]""",
            proto: Int? = 2,
            m2: String? = VERIFY,
            /** 电脑端算证明时用的指纹：默认是双方 SDP 里的那两个。 */
            fpHost: ByteArray = FP_HOST,
            fpPhone: ByteArray = FP_PHONE,
        ) {
            val m1 = Crypto.base64UrlDecode(last("pair-confirm")["m1"] as String)!!
            val proved = checkNotNull(host.attempt).verify(m1, fpHost, fpPhone)
            if (m2 == VERIFY) {
                if (proved == null) {
                    host.failures++
                    peer.message(
                        """{"type":"pair-failed","reason":"${if (host.method == PairMethod.CODE) "bad-code" else "bad-token"}",""" +
                            """"attemptsLeft":${5 - host.failures}}""",
                    )
                    return
                }
                sendPaired(Crypto.base64UrlEncode(proved), control, features, proto)
            } else {
                sendPaired(m2, control, features, proto)
            }
        }

        private fun sendPaired(m2: String?, control: Boolean, features: String, proto: Int?) {
            val m2Field = if (m2 == null) "" else "\"m2\":\"$m2\","
            peer.message(
                """{"type":"paired","proto":$proto,${m2Field}"session":"k3j5x9qa","control":$control,"features":$features,""" +
                    """"host":{"name":"Mac","os":"macos",""" +
                    """"display":{"index":0,"name":"Built-in","width":1440,"height":900,"scale":2,"x":0,"y":0,"main":true},""" +
                    """"displays":[{"index":0,"name":"Built-in","width":1440,"height":900,"scale":2,"x":0,"y":0,"main":true},""" +
                    """{"index":1,"name":"External","width":1920,"height":1080,"scale":1,"x":1440,"y":0,"main":false}]}}""",
            )
        }

        /** 老实的电脑端走完配对：回应 pair-start，核对 pair-confirm，回 paired。 */
        fun paired(control: Boolean = true, features: String = """["clipboard","quality","display"]""") {
            srpReply()
            pairedReply(control = control, features = features)
        }
    }
}
