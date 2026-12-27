package com.p2pscreen.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {
    private val hexOf = "0123456789abcdef"

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(hexOf[v shr 4]).append(hexOf[v and 15])
        }
        return out.toString()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    // ------------------------------------------------------------------ base64url

    @Test
    fun `base64url encode matches RFC 4648 test vectors with the url alphabet`() {
        // RFC 4648 第 10 节的向量（去掉填充）；最后一行用 - 和 _ 代替 + 和 /
        assertEquals("", Crypto.base64UrlEncode(ByteArray(0)))
        assertEquals("Zg", Crypto.base64UrlEncode(bytes(0x66)))
        assertEquals("Zm8", Crypto.base64UrlEncode(bytes(0x66, 0x6F)))
        assertEquals("Zm9v", Crypto.base64UrlEncode(bytes(0x66, 0x6F, 0x6F)))
        assertEquals("Zm9vYg", Crypto.base64UrlEncode(bytes(0x66, 0x6F, 0x6F, 0x62)))
        assertEquals("Zm9vYmE", Crypto.base64UrlEncode(bytes(0x66, 0x6F, 0x6F, 0x62, 0x61)))
        assertEquals("Zm9vYmFy", Crypto.base64UrlEncode(bytes(0x66, 0x6F, 0x6F, 0x62, 0x61, 0x72)))
        assertEquals("__8", Crypto.base64UrlEncode(bytes(0xFF, 0xFF)))
        assertEquals("-_8", Crypto.base64UrlEncode(bytes(0xFB, 0xFF)))
    }

    @Test
    fun `base64url round trips every length`() {
        val random = java.security.SecureRandom()
        for (length in 0..70) {
            val data = ByteArray(length).also(random::nextBytes)
            assertArrayEquals("length $length", data, Crypto.base64UrlDecode(Crypto.base64UrlEncode(data)))
        }
    }

    @Test
    fun `base64url decode rejects anything that is not the one canonical spelling`() {
        assertNull(Crypto.base64UrlDecode("Zg=="))
        assertNull(Crypto.base64UrlDecode("Zm8="))
        assertNull(Crypto.base64UrlDecode("Zm9vYg=="))
        assertNull("standard alphabet +", Crypto.base64UrlDecode("Z+8"))
        assertNull("standard alphabet /", Crypto.base64UrlDecode("Z/8"))
        assertNull("length mod 4 == 1", Crypto.base64UrlDecode("Zm9vY"))
        assertNull("non-zero trailing bits", Crypto.base64UrlDecode("Zh"))
        assertNull("non-zero trailing bits", Crypto.base64UrlDecode("Zm9"))
        assertNull("space", Crypto.base64UrlDecode("Zm9v Yg"))
        assertNull("line break", Crypto.base64UrlDecode("Zm9v\nYg"))
        assertNull("non-ascii", Crypto.base64UrlDecode("Zm9vé"))
        assertArrayEquals(bytes(0x66), Crypto.base64UrlDecode("Zg"))
        assertArrayEquals(bytes(0x66, 0x6F), Crypto.base64UrlDecode("Zm8"))
    }

    // ------------------------------------------------------------------ SHA-256 / HMAC

    @Test
    fun `sha256 matches FIPS 180 vectors`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hex(Crypto.sha256("")),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hex(Crypto.sha256("abc")),
        )
    }

    @Test
    fun `sha256 concatenates its parts before hashing`() {
        val expected = Crypto.sha256("abcdef")
        assertArrayEquals(expected, Crypto.sha256("a", "bc", "def"))
        assertArrayEquals(expected, Crypto.sha256(bytes(0x61), bytes(0x62, 0x63), bytes(0x64, 0x65, 0x66)))
        // 空的一段不影响结果
        assertArrayEquals(Crypto.sha256("ab"), Crypto.sha256("a", "", "b"))
        assertArrayEquals(Crypto.sha256("ab"), Crypto.sha256(bytes(0x61), ByteArray(0), bytes(0x62)))
    }

    @Test
    fun `hmac-sha256 matches RFC 4231 test case 2`() {
        val mac = Crypto.hmacSha256("Jefe".toByteArray(Charsets.UTF_8), "what do ya want for nothing?".toByteArray(Charsets.UTF_8))
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", hex(mac))
    }

    @Test
    fun `ticket in appendix B is reproduced`() {
        // 附录 B.1：令牌 q3FZ7wL0eT9yK2mN4xRQ1A 对应的票据
        val ticket = Crypto.base64UrlEncode(Crypto.hmacSha256("q3FZ7wL0eT9yK2mN4xRQ1A", "p2ps-ticket-v1"))
        assertEquals("Fxs6IzGSqicaEVI2y20TMXjK9ZjcVHV2WGguTbpMChU", ticket)
        assertEquals(43, ticket.length)
    }

    // ------------------------------------------------------------------ 其它

    @Test
    fun `xor is bytewise`() {
        assertArrayEquals(bytes(0x00, 0xFF, 0x0F), Crypto.xor(bytes(0x0F, 0xF0, 0xAA), bytes(0x0F, 0x0F, 0xA5)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `xor refuses different lengths`() {
        Crypto.xor(bytes(1), bytes(1, 2))
    }

    @Test
    fun `constant time equals compares content`() {
        assertTrue(Crypto.constantTimeEquals(bytes(1, 2, 3), bytes(1, 2, 3)))
        assertFalse(Crypto.constantTimeEquals(bytes(1, 2, 3), bytes(1, 2, 4)))
        assertFalse(Crypto.constantTimeEquals(bytes(1, 2, 3), bytes(3, 2, 1)))
        assertFalse(Crypto.constantTimeEquals(bytes(1, 2), bytes(1, 2, 3)))
        assertTrue(Crypto.constantTimeEquals(ByteArray(0), ByteArray(0)))
    }

    @Test
    fun `hexDecode accepts both cases and refuses anything else`() {
        assertArrayEquals(bytes(0xDE, 0xAD, 0xBE, 0xEF), Crypto.hexDecode("DEADBEEF"))
        assertArrayEquals(bytes(0xDE, 0xAD, 0xBE, 0xEF), Crypto.hexDecode("deadBeef"))
        assertArrayEquals(ByteArray(0), Crypto.hexDecode(""))
        assertNull(Crypto.hexDecode("abc"))
        assertNull(Crypto.hexDecode("zz"))
        assertNull(Crypto.hexDecode("de ad"))
        assertNull(Crypto.hexDecode("0x12"))
    }

    @Test
    fun `the test helper hex prints every byte with two digits`() {
        assertArrayEquals(bytes(0x00, 0x01, 0x7F, 0x80, 0xFE, 0xFF), Crypto.hexDecode(hex(bytes(0x00, 0x01, 0x7F, 0x80, 0xFE, 0xFF))))
    }
}
