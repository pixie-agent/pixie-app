package com.p2pscreen.core.protocol

import com.p2pscreen.core.protocol.Crypto.base64UrlDecode
import com.p2pscreen.core.protocol.Crypto.base64UrlEncode
import com.p2pscreen.core.protocol.Crypto.hexDecode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.SecureRandom

/**
 * PROTOCOL.md 附录 A：派生常量和 A.5 的两组测试向量逐字节核对，加上协议第 6 节要求手机检查的各种边界。
 */
class SrpTest {
    private val random = SecureRandom()

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(digits[v shr 4]).append(digits[v and 15])
        }
        return out.toString()
    }

    /** 文档里的 v、S 是 PAD 成 256 字节的十六进制，u、K、x 是 32 字节。 */
    private fun hex256(value: BigInteger): String = hex(Srp.pad(value))
    private fun hex32(value: BigInteger): String = hex(Srp.pad(value).takeLast(32).toByteArray())

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    /** 按「输入」一栏走完一次配对，逐项对照「期望结果」。 */
    private fun checkVector(v: SrpVector) {
        val salt = base64UrlDecode(v.salt)!!
        val fpHost = hexDecode(v.fpHost)!!
        val fpPhone = hexDecode(v.fpPhone)!!
        // 向量 2 的 b 是 65 个十六进制字符（260 位），所以按整数解析，和参考实现的 BigInt('0x' + bHex) 一样
        val a = BigInteger(v.a, 16)
        val b = BigInteger(v.b, 16)
        assertTrue(a.signum() > 0 && b.signum() > 0)
        if (v === SrpVectors.TOKEN) assertEquals("向量 2 的 b 在文档里是 65 个十六进制字符", 65, v.b.length)

        // A.3：宿主为每个秘密保存的 x 和 v
        assertEquals("x", v.x, hex(Srp.hashX(salt, v.password)))
        assertEquals("v", v.v, hex256(Srp.verifier(salt, v.password)))

        // 手机：A = g^a mod N，也就是 pair-start 的 a 字段
        val phone = Srp.begin(random, privateKey = a)
        assertEquals("PAD(A)", v.publicA, base64UrlEncode(phone.publicKey))
        assertEquals(342, v.publicA.length)

        // 宿主：B = (k·v + g^b) mod N，也就是 pair-srp 的 b 字段
        val host = Srp.hostBegin(Srp.HostSecret(salt, v.password), phone.publicKey, random, privateKey = b)!!
        assertEquals("PAD(B)", v.publicB, base64UrlEncode(host.publicKey))
        assertEquals(342, v.publicB.length)

        // 中间量：两边的 u、S 必须相同，K 由 S 和两个指纹得出
        val u = Srp.scramble(phone.publicKey, host.publicKey)
        assertEquals("u", v.u, hex32(u))
        val x = BigInteger(1, Srp.hashX(salt, v.password))
        val phoneSecret = phone.phoneSecret(phone.publicKey, host.publicKey, x, u)
        assertEquals("S (phone)", v.s, hex256(phoneSecret))
        assertEquals("S (host)", v.s, hex256(host.hostSecret(u)))
        assertEquals("K", v.k, hex(Srp.sessionKey(phoneSecret, fpHost, fpPhone)))

        // 手机算出 M1 和期待的 M2
        val proofs = phone.confirm(v.password, salt, host.publicKey, fpHost, fpPhone)
        assertEquals("M1", v.m1, base64UrlEncode(proofs.m1))
        assertEquals("M2", v.m2, base64UrlEncode(proofs.m2))
        assertEquals(43, v.m1.length)
        assertEquals(43, v.m2.length)

        // 宿主核对 M1，给出 M2
        assertArrayEquals("M2 from host", base64UrlDecode(v.m2), host.verify(proofs.m1, fpHost, fpPhone))
    }

    @Test
    fun `vector 1 - pairing code - matches the document byte for byte`() = checkVector(SrpVectors.CODE)

    @Test
    fun `vector 2 - pairing token - matches the document byte for byte`() = checkVector(SrpVectors.TOKEN)

    @Test
    fun `M2 hashes the padded public value - using it raw would be a different proof`() {
        // 公式里是 H(PAD(A))。把这一步写错（直接用 PAD(A)）时，M1 仍然对得上、只有 M2 对不上，
        // 这条测试专门盯着这一处。
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!
        val proofs = phone.confirm("123456", salt, host.publicKey, fpHost, fpPhone)
        val u = Srp.scramble(phone.publicKey, host.publicKey)
        val x = BigInteger(1, Srp.hashX(salt, "123456"))
        val k = Srp.sessionKey(phone.phoneSecret(phone.publicKey, host.publicKey, x, u), fpHost, fpPhone)
        assertArrayEquals(proofs.m2, Crypto.sha256(Srp.hashNXorHashG(), Crypto.sha256(phone.publicKey), proofs.m1, k))
        assertArrayEquals(proofs.m1, Crypto.sha256(Srp.hashNXorHashG(), Srp.hashOfIdentity(), salt, phone.publicKey, host.publicKey, k))
    }

    @Test
    fun `derived constants match appendix A2`() {
        assertEquals(SrpVectors.N_HEX, Srp.N.toString(16).uppercase())
        assertEquals(2048, Srp.N.bitLength())
        assertEquals(BigInteger.valueOf(2), Srp.g)
        assertEquals("phone", Srp.IDENTITY)

        val d = SrpVectors.Derived
        assertEquals("k", d.k, hex(Srp.kBytes()))
        assertEquals(BigInteger(1, hexDecode(d.k)), Srp.k)
        assertEquals("H(PAD(N))", d.hashOfPadN, hex(Srp.hashOfPadN()))
        assertEquals("H(PAD(g))", d.hashOfPadG, hex(Srp.hashOfPadG()))
        assertEquals("H(PAD(N)) XOR H(PAD(g))", d.hashNXorHashG, hex(Srp.hashNXorHashG()))
        assertEquals("H(I)", d.hashOfIdentity, hex(Srp.hashOfIdentity()))

        // 返回的是副本，改了不会影响 Srp 里的常量
        Srp.hashNXorHashG()[0] = 0
        assertEquals(d.hashNXorHashG, hex(Srp.hashNXorHashG()))
    }

    @Test
    fun `PAD is big endian and always 256 bytes`() {
        val zero = Srp.pad(BigInteger.ZERO)
        assertEquals(256, zero.size)
        assertTrue(zero.all { it == 0.toByte() })

        val one = Srp.pad(BigInteger.ONE)
        assertEquals(0, one[0].toInt())
        assertEquals(1, one[255].toInt())

        // 最高位是 1 时 toByteArray() 会在前面多出一个符号字节，PAD 要把它去掉
        val topBit = BigInteger.ONE.shiftLeft(2047)
        val padded = Srp.pad(topBit)
        assertEquals(256, padded.size)
        assertEquals(0x80, padded[0].toInt() and 0xFF)
        assertEquals(topBit, BigInteger(1, padded))

        val full = BigInteger.TWO.pow(2048).subtract(BigInteger.ONE)
        assertEquals(256, Srp.pad(full).size)
        assertTrue(Srp.pad(full).all { it == 0xFF.toByte() })
    }

    @Test
    fun `PAD refuses values that do not fit`() {
        for (bad in listOf(BigInteger.ONE.shiftLeft(2048), BigInteger.TWO.pow(2100), BigInteger.valueOf(-1))) {
            try {
                Srp.pad(bad)
                throw AssertionError("accepted $bad.bitLength() bits")
            } catch (expected: IllegalArgumentException) {
                // 这就对了
            }
        }
    }

    @Test
    fun `begin picks a fresh random key every time`() {
        val seen = HashSet<String>()
        repeat(24) {
            val attempt = Srp.begin(random)
            val encoded = base64UrlEncode(attempt.publicKey)
            assertEquals(Srp.PUBLIC_CHARS, encoded.length)
            assertTrue(Srp.isValidPublicValue(attempt.publicKey))
            assertTrue("public value repeated", seen.add(encoded))
        }
    }

    @Test
    fun `phone and host agree with random keys for both kinds of secret`() {
        repeat(12) { index ->
            // 交替用配对码和令牌，覆盖 (B − k·g^x) 为正和为负两种情况
            roundTrip(if (index % 2 == 0) "000000" else "q3FZ7wL0eT9yK2mN4xRQ1A")
        }
    }

    private class RoundTrip(val proofs: Srp.Proofs, val hostM2: ByteArray?)

    private fun roundTrip(password: String): RoundTrip {
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host = Srp.hostBegin(Srp.HostSecret(salt, password), phone.publicKey, random)!!

        val proofs = phone.confirm(password, salt, host.publicKey, fpHost, fpPhone)
        val hostM2 = host.verify(proofs.m1, fpHost, fpPhone)
        assertArrayEquals("M2", proofs.m2, hostM2)

        val u = Srp.scramble(phone.publicKey, host.publicKey)
        val x = BigInteger(1, Srp.hashX(salt, password))
        assertEquals(host.hostSecret(u), phone.phoneSecret(phone.publicKey, host.publicKey, x, u))
        return RoundTrip(proofs, hostM2)
    }

    @Test
    fun `a wrong secret is caught on both sides`() {
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!

        // 手机手里的配对码不对：宿主核对 M1 不成立
        val wrong = phone.confirm("654321", salt, host.publicKey, fpHost, fpPhone)
        assertNull("host must reject a wrong code", host.verify(wrong.m1, fpHost, fpPhone))

        // 对面没有这个秘密（冒充的宿主随便回了一个 B）：手机期待的 M2 和任何合法的 M2 都不同
        val honest = phone.confirm("123456", salt, host.publicKey, fpHost, fpPhone)
        assertNotEquals(hex(honest.m2), hex(wrong.m2))
        assertNotEquals(hex(honest.m1), hex(wrong.m1))

        // 换一个盐也算不出同一对证明：录下来的记录没法重放
        val otherSaltProofs = phone.confirm("123456", randomBytes(Srp.SALT_BYTES), host.publicKey, fpHost, fpPhone)
        assertNull(host.verify(otherSaltProofs.m1, fpHost, fpPhone))
    }

    @Test
    fun `hostProof forges a proof even without the secret - and it never equals what the phone expects`() {
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)

        // 真宿主：核对通过时给出的 M2，和不经核对直接算出来的是同一个值。
        val real = Srp.hostBegin(Srp.HostSecret(randomBytes(Srp.SALT_BYTES), "123456"), phone.publicKey, random)!!
        val honest = phone.confirm("123456", real.secret.salt, real.publicKey, fpHost, fpPhone)
        assertArrayEquals(real.verify(honest.m1, fpHost, fpPhone), real.hostProof(honest.m1, fpHost, fpPhone))

        // 冒充者：手里没有配对码，拿猜的那个建了验证子。手机的 M1 它核对不上，
        // 但仍然可以把 M1 原样拼进去算一个「证明」发给手机。
        val impostor = Srp.hostBegin(Srp.HostSecret(randomBytes(Srp.SALT_BYTES), "000000"), phone.publicKey, random)!!
        assertNull(impostor.verify(honest.m1, fpHost, fpPhone))
        val forged = impostor.hostProof(honest.m1, fpHost, fpPhone)
        assertEquals(Srp.HASH_BYTES, forged.size)
        // 手机手里有真配对码：它期待的 M2 只可能来自知道这个秘密的一方，冒充者的这个对不上。
        assertFalse(Crypto.constantTimeEquals(forged, honest.m2))
        assertNotEquals(hex(forged), hex(honest.m2))

        // 换一对 DTLS 指纹，同一个冒充者算出来的也不一样：证明确实绑在这次连接上。
        val otherChannel = impostor.hostProof(honest.m1, fpHost, randomBytes(Srp.HASH_BYTES))
        assertNotEquals(hex(forged), hex(otherChannel))
    }

    @Test
    fun `M1 with the wrong length is rejected without throwing`() {
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!
        val proofs = phone.confirm("123456", salt, host.publicKey, fpHost, fpPhone)
        assertNull(host.verify(ByteArray(0), fpHost, fpPhone))
        assertNull(host.verify(proofs.m1.copyOf(31), fpHost, fpPhone))
        assertNull(host.verify(proofs.m1 + byteArrayOf(0), fpHost, fpPhone))
        assertArrayEquals(proofs.m2, host.verify(proofs.m1.copyOf(), fpHost, fpPhone))
    }

    @Test
    fun `proofs are bound to both DTLS fingerprints`() {
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!

        // 中间人同时连着手机和真宿主，把配对消息原样转发：手机看到的是中间人的证书，
        // 真宿主看到的是中间人的另一张证书，两头的指纹对和任何一侧用的都不一样。
        val phoneSide = phone.confirm("123456", salt, host.publicKey, randomBytes(Srp.HASH_BYTES), fpPhone)
        assertNull("forwarded M1 must not verify", host.verify(phoneSide.m1, fpHost, randomBytes(Srp.HASH_BYTES)))
        assertNull(host.verify(phoneSide.m1, fpHost, fpPhone))

        // 四个位置任意换一个指纹，证明都不一样
        val good = phone.confirm("123456", salt, host.publicKey, fpHost, fpPhone)
        val variations = listOf(
            phone.confirm("123456", salt, host.publicKey, randomBytes(Srp.HASH_BYTES), fpPhone),
            phone.confirm("123456", salt, host.publicKey, fpHost, randomBytes(Srp.HASH_BYTES)),
        )
        for (other in variations) {
            assertNotEquals(hex(good.m1), hex(other.m1))
            assertNotEquals(hex(good.m2), hex(other.m2))
            assertNull(host.verify(other.m1, fpHost, fpPhone))
        }
        // 指纹顺序也不能反（fp_host 在前）
        assertNotEquals(hex(good.m1), hex(phone.confirm("123456", salt, host.publicKey, fpPhone, fpHost).m1))
        assertArrayEquals(good.m2, host.verify(good.m1, fpHost, fpPhone))
    }

    @Test
    fun `proofs depend on the public values A and B`() {
        val salt = randomBytes(Srp.SALT_BYTES)
        val fpHost = randomBytes(Srp.HASH_BYTES)
        val fpPhone = randomBytes(Srp.HASH_BYTES)
        val phone = Srp.begin(random)
        val host1 = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!
        val host2 = Srp.hostBegin(Srp.HostSecret(salt, "123456"), phone.publicKey, random)!!
        val first = phone.confirm("123456", salt, host1.publicKey, fpHost, fpPhone)
        val second = phone.confirm("123456", salt, host2.publicKey, fpHost, fpPhone)
        assertNotEquals(hex(first.m1), hex(second.m1))
        assertNotEquals(hex(first.m2), hex(second.m2))
        assertArrayEquals(first.m2, host1.verify(first.m1, fpHost, fpPhone))
        assertArrayEquals(second.m2, host2.verify(second.m1, fpHost, fpPhone))
    }

    @Test
    fun `confirm refuses a B that is out of range or a salt of the wrong size`() {
        val phone = Srp.begin(random)
        val fp = randomBytes(Srp.HASH_BYTES)
        for (bad in listOf(BigInteger.ZERO, Srp.N, BigInteger.TWO.pow(2048).subtract(BigInteger.ONE))) {
            try {
                phone.confirm("123456", randomBytes(Srp.SALT_BYTES), Srp.pad(bad), fp, fp)
                throw AssertionError("accepted B with bitLength ${bad.bitLength()}")
            } catch (expected: IllegalArgumentException) {
                // 这就对了
            }
        }
        val host = Srp.hostBegin(Srp.HostSecret(randomBytes(Srp.SALT_BYTES), "123456"), phone.publicKey, random)!!
        for (size in listOf(0, 15, 17, 32)) {
            try {
                phone.confirm("123456", ByteArray(size), host.publicKey, fp, fp)
                throw AssertionError("accepted salt of $size bytes")
            } catch (expected: IllegalArgumentException) {
                // 这就对了
            }
        }
    }

    @Test
    fun `host rejects an A that is out of range`() {
        val secret = Srp.HostSecret(randomBytes(Srp.SALT_BYTES), "123456")
        assertNull(Srp.hostBegin(secret, Srp.pad(BigInteger.ZERO), random))
        assertNull(Srp.hostBegin(secret, Srp.pad(Srp.N), random))
        assertNull(Srp.hostBegin(secret, Srp.pad(BigInteger.TWO.pow(2048).subtract(BigInteger.ONE)), random))
        assertNull(Srp.hostBegin(secret, ByteArray(255), random))
        assertNull(Srp.hostBegin(secret, ByteArray(257), random))
        assertNotNull(Srp.hostBegin(secret, Srp.pad(BigInteger.ONE), random))
        assertNotNull(Srp.hostBegin(secret, Srp.pad(Srp.N.subtract(BigInteger.ONE)), random))
    }

    @Test
    fun `isValidPublicValue follows the range 1 to N`() {
        assertFalse(Srp.isValidPublicValue(Srp.pad(BigInteger.ZERO)))
        assertFalse(Srp.isValidPublicValue(Srp.pad(Srp.N)))
        assertTrue(Srp.isValidPublicValue(Srp.pad(BigInteger.ONE)))
        assertTrue(Srp.isValidPublicValue(Srp.pad(Srp.N.subtract(BigInteger.ONE))))
        assertFalse(Srp.isValidPublicValue(ByteArray(255)))
        assertFalse(Srp.isValidPublicValue(ByteArray(257)))
    }

    @Test
    fun `decoding wire fields checks length alphabet and decoded size`() {
        // a / b 字段：342 个字符 → 256 字节
        assertEquals(256, Srp.decodePublic(SrpVectors.CODE.publicA)!!.size)
        assertEquals(SrpVectors.CODE.publicA, base64UrlEncode(Srp.decodePublic(SrpVectors.CODE.publicA)!!))
        assertNull(Srp.decodePublic(SrpVectors.CODE.publicA + "A"))
        assertNull(Srp.decodePublic(SrpVectors.CODE.publicA.dropLast(1)))
        assertNull(Srp.decodePublic(SrpVectors.CODE.publicA + "="))
        assertNull(Srp.decodePublic(SrpVectors.CODE.publicA.replace('-', '+')))
        assertNull(Srp.decodePublic(""))

        // salt 字段：22 个字符 → 16 字节
        assertArrayEquals(ByteArray(16) { it.toByte() }, Srp.decodeSalt("AAECAwQFBgcICQoLDA0ODw"))
        assertNull(Srp.decodeSalt("AAECAwQFBgcICQoLDA0ODx")) // 第 16 字节的低位不为 0
        assertNull(Srp.decodeSalt("AAECAwQFBgcICQoLDA0OD"))
        assertNull(Srp.decodeSalt("AAECAwQFBgcICQoLDA0ODwA"))
        assertNull(Srp.decodeSalt("AAECAwQFBgcICQoLDA0ODw=="))

        // m1 / m2 字段：43 个字符 → 32 字节
        assertEquals(32, Srp.decodeHash(SrpVectors.CODE.m1)!!.size)
        assertEquals(SrpVectors.CODE.m1, base64UrlEncode(Srp.decodeHash(SrpVectors.CODE.m1)!!))
        assertEquals(SrpVectors.TOKEN.m2, base64UrlEncode(Srp.decodeHash(SrpVectors.TOKEN.m2)!!))
        assertNull(Srp.decodeHash(SrpVectors.CODE.m1.dropLast(1)))
        assertNull(Srp.decodeHash(SrpVectors.CODE.m1 + "A"))
        assertNull(Srp.decodeHash(SrpVectors.TOKEN.m2.replace('_', '/')))
        assertNull(Srp.decodeHash(SrpVectors.TOKEN.m2 + "="))
        assertNull(Srp.decodeHash(""))
    }

    @Test
    fun `wire lengths follow from the byte counts`() {
        // 字节数 n 的 base64url 长度是 ceil(4n / 3)
        assertEquals((4 * Srp.PAD_BYTES + 2) / 3, Srp.PUBLIC_CHARS)
        assertEquals((4 * Srp.SALT_BYTES + 2) / 3, Srp.SALT_CHARS)
        assertEquals((4 * Srp.HASH_BYTES + 2) / 3, Srp.HASH_CHARS)
        assertEquals(342, Srp.PUBLIC_CHARS)
        assertEquals(22, Srp.SALT_CHARS)
        assertEquals(43, Srp.HASH_CHARS)
    }

    @Test
    fun `HostSecret copies the salt and rejects a wrong size`() {
        val salt = randomBytes(Srp.SALT_BYTES)
        val secret = Srp.HostSecret(salt, "123456")
        salt[0] = (salt[0].toInt() xor 0x55).toByte()
        assertNotEquals(salt[0], secret.salt[0])
        assertEquals(Srp.verifier(secret.salt, "123456"), secret.verifier)
        try {
            Srp.HostSecret(ByteArray(15), "123456")
            throw AssertionError("accepted a 15 byte salt")
        } catch (expected: IllegalArgumentException) {
            // 这就对了
        }
    }

    @Test
    fun `method names are the ones used on the wire`() {
        assertEquals("code", PairMethod.CODE.wireName)
        assertEquals("token", PairMethod.TOKEN.wireName)
        assertEquals(PairMethod.CODE, PairMethod.fromWireName("code"))
        assertEquals(PairMethod.TOKEN, PairMethod.fromWireName("token"))
        assertNull(PairMethod.fromWireName("CODE"))
        assertNull(PairMethod.fromWireName("password"))
        assertNull(PairMethod.fromWireName(null))
    }
}
