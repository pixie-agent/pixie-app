package com.p2pscreen.core.protocol

import com.p2pscreen.core.protocol.Crypto.hexDecode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * PROTOCOL.md 第 4 节：从 offer / answer 的 SDP 里取 DTLS 指纹。
 * 规则和电脑端的 `protocol.dtlsFingerprint` 一致（`test/unit/protocol.test.js` 里有同样的用例）。
 */
class DtlsFingerprintTest {
    private val value = "FE:DC:BA:98:76:54:32:10:FE:DC:BA:98:76:54:32:10:FE:DC:BA:98:76:54:32:10:FE:DC:BA:98:76:54:32:10"
    private val bytes = hexDecode(value.replace(":", ""))!!
    private val other = List(32) { "11" }.joinToString(":")

    private fun sdp(vararg lines: String) = lines.joinToString("\r\n", postfix = "\r\n")
    private fun line(fingerprint: String) = "a=fingerprint:sha-256 $fingerprint"

    /** 会话级一行 + 每个媒体段里各一行（BUNDLE 下都相同）。WebRTC 接受这种写法。 */
    private fun withSessionLine(fingerprint: String) = sdp(
        "v=0",
        "o=- 4611731400430051336 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0 1",
        "a=extmap-allow-mixed",
        "a=msid-semantic: WMS",
        line(fingerprint),
        "a=setup:active",
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
        "c=IN IP4 0.0.0.0",
        "a=ice-ufrag:4ZcD",
        "a=ice-pwd:2/1muCWoOi3uLifh0NuRHl+H",
        "a=ice-options:trickle",
        line(fingerprint),
        "a=setup:active",
        "a=mid:0",
        "a=sctp-port:5000",
        "a=max-message-size:262144",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 97",
        "c=IN IP4 0.0.0.0",
        "a=ice-ufrag:4ZcD",
        "a=ice-pwd:2/1muCWoOi3uLifh0NuRHl+H",
        line(fingerprint),
        "a=mid:1",
        "a=recvonly",
        "a=rtcp-mux",
    )

    /** WebRTC 自己生成的 SDP 的形状：指纹只出现在各个 m= 段里，没有会话级的。 */
    private fun mediaSectionsOnly(fingerprint: String) = withSessionLine(fingerprint).replace("a=msid-semantic: WMS\r\n${line(fingerprint)}\r\n", "a=msid-semantic: WMS\r\n")

    @Test
    fun `reads the fingerprint from a real shaped sdp`() {
        assertEquals(32, bytes.size)
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp(withSessionLine(value)))
    }

    @Test
    fun `reads a fingerprint that only appears in media sections`() {
        // WebRTC 生成的 SDP 就是这样：没有会话级的指纹行
        assertFalse(mediaSectionsOnly(value).substringBefore("m=").contains("fingerprint"))
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp(mediaSectionsOnly(value)))
    }

    @Test
    fun `reads a fingerprint that only appears in the first media section`() {
        val sdp = sdp(
            "v=0",
            "o=- 1 1 IN IP4 127.0.0.1",
            "s=-",
            "t=0 0",
            "a=group:BUNDLE 0",
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
            line(value),
            "a=mid:0",
        )
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp(sdp))
    }

    @Test
    fun `bare LF line endings and a missing final line break are fine`() {
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp("v=0\na=fingerprint:sha-256 $value\nm=audio 0\n"))
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp("v=0\na=fingerprint:sha-256 $value"))
    }

    @Test
    fun `formatting differences are not differences`() {
        // 十六进制和算法名的大小写、冒号、空格或制表符、行尾的空白，都不影响比较
        val sdp = sdp(
            "v=0",
            "a=fingerprint:SHA-256 ${value.replace(":", "").lowercase()}",
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
            line(value),
            "m=video 9 UDP/TLS/RTP/SAVPF 96 97",
            "a=fingerprint:sha-256\t$value\t",
        )
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp(sdp))
    }

    @Test
    fun `an extra different fingerprint line at session level is refused`() {
        // 2026-12-22 第二轮审查的 V1：处在中间的转发者在转发的 offer / answer 的会话级插一行对端真正的指纹。
        // WebRTC 只按 m= 段里的那一行校验证书，所以两行不一样时哪一行都不能取。
        val plain = mediaSectionsOnly(value)
        val injected = plain.replace("a=msid-semantic: WMS\r\n", "a=msid-semantic: WMS\r\n${line(other)}\r\n")
        assertFalse(injected == plain)
        assertNull(DtlsFingerprint.fromSdp(injected))
        // 反过来：会话级是真的那一行，m= 段里是转发者的
        assertNull(DtlsFingerprint.fromSdp(mediaSectionsOnly(other).replace("a=msid-semantic: WMS\r\n", "a=msid-semantic: WMS\r\n${line(value)}\r\n")))
        // 复查脚本里的写法：在每个 m= 行之前插一行
        assertNull(DtlsFingerprint.fromSdp(plain.replace(Regex("^m=", RegexOption.MULTILINE), line(other) + "\r\nm=")))
    }

    @Test
    fun `fingerprint lines that differ anywhere are refused`() {
        assertNull(DtlsFingerprint.fromSdp(sdp("v=0", line(value), line(other))))
        assertNull(DtlsFingerprint.fromSdp(sdp("v=0", line(value), "m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(other))))
        assertNull(DtlsFingerprint.fromSdp(sdp("v=0", "m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(value), line(other), "a=mid:0")))
        assertNull(DtlsFingerprint.fromSdp(sdp("v=0", "m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(value), "a=mid:0", line(other))))
        // 两个媒体段不一样（没有会话级的）
        assertNull(DtlsFingerprint.fromSdp(sdp("m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(value), "m=video 9 UDP/TLS/RTP/SAVPF 96 97", line(other))))
        // 中间有一行不一样，前后两行相同，也不行
        assertNull(DtlsFingerprint.fromSdp(sdp(line(value), line(other), line(value))))
    }

    @Test
    fun `hex digits and the algorithm name are case-insensitive`() {
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${value.lowercase()}\r\n"))
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp("a=fingerprint:SHA-256 $value\r\n"))
    }

    @Test
    fun `no fingerprint line means null`() {
        assertNull(DtlsFingerprint.fromSdp("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"))
        assertNull(DtlsFingerprint.fromSdp(""))
        assertNull(DtlsFingerprint.fromSdp("a=setup:actpass\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"))
    }

    @Test
    fun `the same text inside another line does not count`() {
        // 必须是单独的属性行
        assertNull(DtlsFingerprint.fromSdp("a=msid: a=fingerprint:sha-256 $value\r\n"))
        assertNull(DtlsFingerprint.fromSdp(" a=fingerprint:sha-256 $value\r\n"))
        assertNull(DtlsFingerprint.fromSdp("x=a=fingerprint:sha-256 $value\r\n"))
        // 别的行里带着不一样的指纹文字，不影响正常的一行
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp(sdp("a=msid: a=fingerprint:sha-256 $other", "x=${line(other)}", line(value))))
    }

    @Test
    fun `another hash function is not accepted wherever it appears`() {
        val sha384 = (0 until 48).joinToString(":") { "%02X".format(it) }
        // 在一行正常的指纹之前
        assertNull(DtlsFingerprint.fromSdp(sdp("a=fingerprint:sha-384 $sha384", "m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(value))))
        // 在一行正常的指纹之后
        assertNull(DtlsFingerprint.fromSdp(sdp(line(value), "a=fingerprint:sha-384 $sha384")))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-1 ${value.substring(0, 40)}\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-512 ${(sha384 + ":" + sha384)}\r\n"))
    }

    @Test
    fun `a fingerprint line that is not in the exact form makes the whole sdp unusable`() {
        // 哪怕另有一行是对的：WebRTC 怎么解析这种写法并不确定，不能指望它和这里看到的是同一个值
        val wrong = listOf(
            "a=fingerprint:sha-256 AB:CD",
            "a=fingerprint:sha-256 ${value.dropLast(3)}",
            "a=fingerprint:sha-256 $value:00",
            "a=fingerprint:sha-256 ${value}GG:00",
            "a=fingerprint:sha-256 $value extra",
            "a=fingerprint:sha-256:$value",
            "a=fingerprint:sha-256",
            "a=fingerprint:sha-256 ",
            "a=Fingerprint:sha-256 $value",
            "\ta=fingerprint:sha-256 $value",
            "a=fingerprint:sha-256 $value\r",
            "a=fingerprint:sha-256 $value\u0000",
        )
        for (bad in wrong) {
            assertNull(bad, DtlsFingerprint.fromSdp(sdp(line(value), bad, "m=application 9 UDP/DTLS/SCTP webrtc-datachannel")))
            assertNull(bad, DtlsFingerprint.fromSdp(sdp("m=application 9 UDP/DTLS/SCTP webrtc-datachannel", line(value), bad)))
        }
    }

    @Test
    fun `the value must be exactly 32 bytes of hex`() {
        val parts = value.split(":")
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${parts.dropLast(1).joinToString(":")}\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${(parts + "01").joinToString(":")}\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${parts.drop(2).joinToString(":")}\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${value.replaceFirst("FE:", "GG:")}\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256 \r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256\r\n"))
        assertNull(DtlsFingerprint.fromSdp("a=fingerprint:sha-256\r\na=fingerprint:sha-256 $value\r\n"))
        // 冒号去掉之后仍然是 32 字节的十六进制，所以也算
        assertArrayEquals(bytes, DtlsFingerprint.fromSdp("a=fingerprint:sha-256 ${value.replace(":", "")}\r\n"))
    }

    @Test
    fun `changing one byte of the SDP changes the result`() {
        val original = DtlsFingerprint.fromSdp(withSessionLine(value))!!
        val lastByteChanged = value.substringBeforeLast(':') + ":11"
        val changed = DtlsFingerprint.fromSdp(withSessionLine(lastByteChanged))!!
        assertEquals(31, changed.indices.count { changed[it] == original[it] })
        assertFalse(original.contentEquals(changed))
    }
}
