package com.p2pscreen.core

import com.p2pscreen.core.protocol.CandidateHints
import com.p2pscreen.core.protocol.ConnectTargetParser
import com.p2pscreen.core.protocol.PeerMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateHintsTest {
    private val name = "0c7094a3-f1b4-4c25-8196-2eb51c3f4245.local"
    private val line = "candidate:1 1 udp 2130706431 $name 53123 typ host generation 0 ufrag ABCD network-cost 999"

    private fun candidate(line: String?) = PeerMessage.Candidate(line, "1", 1, "ABCD")

    private fun target(address: String) = ConnectTargetParser.parse(address, room = "abcdefghijklmnop")

    @Test
    fun `the mDNS name is swapped for the given address and everything else stays`() {
        val original = candidate(line)
        val hint = CandidateHints.withAddress(original, "192.168.1.3")
        assertEquals(
            "candidate:1 1 udp 2130706431 192.168.1.3 53123 typ host generation 0 ufrag ABCD network-cost 999",
            hint?.candidate,
        )
        assertEquals(PeerMessage.Candidate(hint?.candidate, "1", 1, "ABCD"), hint)
        // 原来的那条不动。
        assertEquals(line, original.candidate)
        assertTrue(CandidateHints.isMdnsHostCandidate(original))
        assertFalse(CandidateHints.isMdnsHostCandidate(hint!!))
        assertEquals("1 udp 192.168.1.3 53123", CandidateHints.endpoint(hint))
    }

    @Test
    fun `only host candidates named with a local domain are rewritten`() {
        for (line in listOf(
            null,
            "",
            "candidate:",
            "candidate:1 1 udp 1",
            "candidate:1 1 udp 2130706431 192.168.1.3 53123 typ host",
            "candidate:2 1 udp 1694498815 104.28.213.172 53123 typ srflx raddr 192.168.1.3 rport 53123",
            "candidate:3 1 udp 41885439 203.0.113.9 40000 typ relay",
            // 不是主机类型的候选即使名字以 .local 结尾也不动。
            "candidate:4 1 udp 1694498815 $name 53123 typ srflx",
            // `.local` 必须是整个结尾。
            "candidate:5 1 udp 2130706431 host.local.example.com 53123 typ host",
        )) {
            assertNull("should not rewrite: $line", CandidateHints.withAddress(candidate(line), "192.168.1.3"))
            assertFalse(CandidateHints.isMdnsHostCandidate(candidate(line)))
        }
    }

    @Test
    fun `the SDP form and uneven spacing are accepted`() {
        // SDP 属性的写法（带 a=）和多个空格都认；除了换成地址，字段照原样保留（大小写也不改）。
        assertEquals(
            "candidate:1 1 udp 2130706431 192.168.1.3 53123 TYP HOST",
            CandidateHints.withAddress(
                candidate("a=candidate:1  1 udp 2130706431  $name 53123  TYP HOST"),
                "192.168.1.3",
            )?.candidate,
        )
        assertEquals("1 udp 192.168.1.3 53123", CandidateHints.endpoint(candidate("a=candidate:1 1 udp 1 192.168.1.3 53123 typ host")))
    }

    @Test
    fun `the LAN host address comes only from a private IPv4 literal`() {
        assertEquals("192.168.1.3", CandidateHints.lanHostAddress(target("http://192.168.1.3:8899/pair?r=abcdefghijklmnop")))
        assertEquals("192.168.1.3", CandidateHints.lanHostAddress(target("192.168.1.3:8899")))
        assertEquals("192.168.1.3", CandidateHints.lanHostAddress(target("192.168.1.3")))
        assertEquals("192.168.1.3", CandidateHints.lanHostAddress(target("ws://192.168.1.03:8899/signal?r=abcdefghijklmnop")))
        assertEquals("10.0.0.5", CandidateHints.lanHostAddress(target("10.0.0.5:8899")))
        assertEquals("172.16.0.2", CandidateHints.lanHostAddress(target("172.16.0.2:8899")))
        assertEquals("172.31.255.254", CandidateHints.lanHostAddress(target("172.31.255.254:8899")))
        assertEquals("100.64.0.1", CandidateHints.lanHostAddress(target("100.64.0.1:8899")))
        assertEquals("127.0.0.1", CandidateHints.lanHostAddress(target("127.0.0.1:8899")))

        // 跨网络信令：域名或公网地址，不在宿主上。
        assertNull(CandidateHints.lanHostAddress(target("wss://signal.example.com/signal?r=abcdefghijklmnop")))
        assertNull(CandidateHints.lanHostAddress(target("ws://8.8.8.8:8899/signal?r=abcdefghijklmnop")))
        assertNull(CandidateHints.lanHostAddress(target("ws://203.0.113.9:8899/signal?r=abcdefghijklmnop")))
        // 局域网里的主机名要靠解析，不猜。
        assertNull(CandidateHints.lanHostAddress(target("ws://mac.local:8899/signal?r=abcdefghijklmnop")))
        // IPv6 字面量和写得不规范的地址。
        assertNull(CandidateHints.lanHostAddress(target("ws://[fd00::5]:8899/signal?r=abcdefghijklmnop")))
        assertNull(CandidateHints.lanHostAddress(target("ws://192.168.1.256:8899/signal?r=abcdefghijklmnop")))
        assertNull(CandidateHints.lanHostAddress(target("ws://192.168.1.1.1:8899/signal?r=abcdefghijklmnop")))
        // 172.16/12 之外、192.168 之外的不是内网地址。
        assertNull(CandidateHints.lanHostAddress(target("172.32.0.2:8899")))
        assertNull(CandidateHints.lanHostAddress(target("172.15.0.2:8899")))
        assertNull(CandidateHints.lanHostAddress(target("192.169.0.2:8899")))
        assertNull(CandidateHints.lanHostAddress(target("100.128.0.1:8899")))
    }
}
