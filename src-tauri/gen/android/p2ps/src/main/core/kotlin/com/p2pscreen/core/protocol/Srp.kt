package com.p2pscreen.core.protocol

import com.p2pscreen.core.protocol.Crypto.base64UrlDecode
import com.p2pscreen.core.protocol.Crypto.base64UrlEncode
import com.p2pscreen.core.protocol.Crypto.constantTimeEquals
import com.p2pscreen.core.protocol.Crypto.sha256
import com.p2pscreen.core.protocol.Crypto.xor
import java.math.BigInteger
import java.security.SecureRandom

/** 配对时用哪一个秘密（PROTOCOL.md 第 6 节）。两者的权限相同。 */
enum class PairMethod(val wireName: String) {
    CODE("code"),
    TOKEN("token");

    companion object {
        fun fromWireName(name: String?): PairMethod? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * 配对用的 SRP-6a（PROTOCOL.md 附录 A）：RFC 5054 的算法，散列换成 SHA-256，2048 位的组。
 *
 * 配对码和配对令牌都不在网络上传输。双方各自向对方证明自己掌握同一个秘密：
 * 手机发 `pair-start`，宿主回 `pair-srp`，手机发 `pair-confirm`（M1），宿主回 `paired`（M2）。
 * 任何一段记录都没法拿来离线验证「配对码是不是 X」，所以 6 位的配对码也敢用。
 *
 * 会话密钥 K 里混进了双方的 DTLS 指纹：同时连着手机和真宿主的中间人，即使把配对消息原样转发，
 * 两头的指纹对不上，它转过来的证明就不会成立。
 *
 * 这里既有手机一侧的计算（[begin]，App 用），也有宿主一侧的（[hostBegin]），后者只在单元测试和
 * 调试用的本地回环宿主里使用。两组测试向量（附录 A.5）在 `SrpTest` 里逐字节核对。
 */
object Srp {
    /** RFC 5054 附录 A.3 的 2048 位素数。 */
    val N: BigInteger = BigInteger(
        "AC6BDB41324A9A9BF166DE5E1389582FAF72B6651987EE07FC3192943DB56050" +
            "A37329CBB4A099ED8193E0757767A13DD52312AB4B03310DCD7F48A9DA04FD50" +
            "E8083969EDB767B0CF6095179A163AB3661A05FBD5FAAAE82918A9962F0B93B8" +
            "55F97993EC975EEAA80D740ADBF4FF747359D041D5C33EA71D281E446B14773B" +
            "CA97B43A23FB801676BD207A436C6481F1D2B9078717461A5B9D32E688F87748" +
            "544523B524B0D57D5EA77A2775D2ECFA032CFBDBF52FB3786160279004E57AE6" +
            "AF874E7303CE53299CCC041C7BC308D82A5698F3A8D0C38271AE35F8E9DBFBB6" +
            "94B5C803D89F7AE435DE236D525F54759B65E372FCD68EF20FA7111F9E4AFF73",
        16,
    )

    val g: BigInteger = BigInteger.valueOf(2)

    /** 身份串 I，固定为 `phone`。 */
    const val IDENTITY = "phone"

    /** 会话密钥里混入的上下文串（15 个 ASCII 字节，不含引号）。 */
    private const val CHANNEL_CONTEXT = "p2ps-channel-v1"

    /** PAD(x)：大端，左边补 0 到这个长度。 */
    const val PAD_BYTES = 256

    const val SALT_BYTES = 16
    const val HASH_BYTES = 32

    /** 临时私钥 a / b 的字节数。 */
    const val PRIVATE_BYTES = 32

    /** 线上字段编码成 base64url 之后的长度（不带填充）。 */
    const val PUBLIC_CHARS = 342
    const val SALT_CHARS = 22
    const val HASH_CHARS = 43

    private val hashN: ByteArray = sha256(pad(N))
    private val hashG: ByteArray = sha256(pad(g))

    /** k = H(PAD(N) | PAD(g)) */
    @JvmField
    val k: BigInteger = BigInteger(1, sha256(pad(N), pad(g)))

    private val nXorG: ByteArray = xor(hashN, hashG)
    private val hashIdentity: ByteArray = sha256(IDENTITY)

    /** 派生常量（附录 A.2 的表），给实现自测用。 */
    fun kBytes(): ByteArray = sha256(pad(N), pad(g))
    fun hashOfPadN(): ByteArray = hashN.copyOf()
    fun hashOfPadG(): ByteArray = hashG.copyOf()
    fun hashNXorHashG(): ByteArray = nXorG.copyOf()
    fun hashOfIdentity(): ByteArray = hashIdentity.copyOf()

    // ------------------------------------------------------------------ 编码

    /** 整数 x 的大端字节表示，左边补 0 到 [PAD_BYTES]。x 必须在 0 ≤ x < 2^2048 之内。 */
    fun pad(x: BigInteger): ByteArray {
        require(x.signum() >= 0 && x.bitLength() <= 2048) { "value does not fit in $PAD_BYTES bytes" }
        val magnitude = x.toByteArray()
        // toByteArray() 在最高位是 1 时会在前面多出一个符号字节 0x00，去掉它。
        val start = if (magnitude.size == PAD_BYTES + 1) 1 else 0
        val out = ByteArray(PAD_BYTES)
        System.arraycopy(magnitude, start, out, PAD_BYTES - (magnitude.size - start), magnitude.size - start)
        return out
    }

    /** `a` / `b` 字段（PAD 后的公开值）→ 整数。必须是 [PUBLIC_CHARS] 个合法的 base64url 字符。 */
    fun decodePublic(text: String): ByteArray? {
        if (text.length != PUBLIC_CHARS) return null
        val bytes = base64UrlDecode(text) ?: return null
        if (bytes.size != PAD_BYTES) return null
        return bytes
    }

    /** `salt` 字段 → 16 字节的盐。 */
    fun decodeSalt(text: String): ByteArray? {
        if (text.length != SALT_CHARS) return null
        val bytes = base64UrlDecode(text) ?: return null
        return if (bytes.size == SALT_BYTES) bytes else null
    }

    /** `m1` / `m2` 字段 → 32 字节。 */
    fun decodeHash(text: String): ByteArray? {
        if (text.length != HASH_CHARS) return null
        val bytes = base64UrlDecode(text) ?: return null
        return if (bytes.size == HASH_BYTES) bytes else null
    }

    /** 公开值 PAD(X) 是否在协议要求的 `1 ≤ X < N` 范围内。 */
    fun isValidPublicValue(padded: ByteArray): Boolean {
        if (padded.size != PAD_BYTES) return false
        val x = BigInteger(1, padded)
        return x.signum() > 0 && x.compareTo(N) < 0
    }

    // ------------------------------------------------------------------ 共用的计算

    /** `x = H(s | H(I | ":" | P))`。I、\":\"、P 三个字符串按 UTF-8 直接拼接。 */
    fun hashX(salt: ByteArray, password: String): ByteArray = sha256(salt, sha256("$IDENTITY:$password"))

    /** `v = g^x mod N`：宿主为每个秘密保存的验证子，更换秘密时重算。 */
    fun verifier(salt: ByteArray, password: String): BigInteger = g.modPow(BigInteger(1, hashX(salt, password)), N)

    /** `u = H(PAD(A) | PAD(B))`。 */
    internal fun scramble(a: ByteArray, b: ByteArray): BigInteger = BigInteger(1, sha256(a, b))

    /** `K = H(PAD(S) | "p2ps-channel-v1" | fp_host | fp_phone)`。 */
    internal fun sessionKey(s: BigInteger, fpHost: ByteArray, fpPhone: ByteArray): ByteArray {
        require(fpHost.size == HASH_BYTES && fpPhone.size == HASH_BYTES) { "fingerprints must be $HASH_BYTES bytes" }
        return sha256(pad(s), CHANNEL_CONTEXT.toByteArray(Charsets.US_ASCII), fpHost, fpPhone)
    }

    /**
     * 双方各自计算：
     * `M1 = H( H(PAD(N)) XOR H(PAD(g)) | H(I) | s | PAD(A) | PAD(B) | K )`
     * `M2 = H( H(PAD(N)) XOR H(PAD(g)) | H(PAD(A)) | M1 | K )`
     *
     * 注意 M2 里是 `H(PAD(A))`，不是 `PAD(A)`（附录 A.3；A.5 的向量按这个才对得上）。
     */
    internal fun proofs(a: ByteArray, b: ByteArray, salt: ByteArray, k: ByteArray): Proofs {
        val m1 = sha256(nXorG, hashIdentity, salt, a, b, k)
        val m2 = sha256(nXorG, sha256(a), m1, k)
        return Proofs(m1, m2)
    }

    /** 手机的证明 M1 和手机期待从宿主那里收到的证明 M2。 */
    class Proofs(val m1: ByteArray, val m2: ByteArray)

    private fun randomPrivate(random: SecureRandom): BigInteger {
        while (true) {
            val bytes = ByteArray(PRIVATE_BYTES)
            random.nextBytes(bytes)
            val value = BigInteger(1, bytes)
            if (value.signum() != 0) return value
        }
    }

    // ------------------------------------------------------------------ 手机一侧

    /**
     * 手机开始一次配对：生成临时私钥 a，算出 A。
     * 每次配对都要重新调用（a 不重复使用），配对结束后把这个对象丢掉。
     *
     * @param privateKey 只给测试向量用：固定 a。
     */
    fun begin(random: SecureRandom = SecureRandom(), privateKey: BigInteger? = null): PhoneAttempt =
        PhoneAttempt(privateKey ?: randomPrivate(random))

    /** 手机一侧一次进行中的配对。只掌握自己的临时私钥，口令在 [confirm] 时才用到。 */
    class PhoneAttempt internal constructor(private val a: BigInteger) {
        /** `pair-start` 的 `a` 字段：PAD(A)。 */
        val publicKey: ByteArray = pad(g.modPow(a, N))

        /**
         * 收到宿主的 `pair-srp` 之后，算出自己的证明 M1 和期待宿主给出的 M2。
         *
         * @param salt 16 字节
         * @param hostPublic `b` 字段解码后的 256 字节，必须已经确认 `1 ≤ B < N`（见 [isValidPublicValue]）
         * @param fpHost 宿主 offer 里的 DTLS 指纹，32 字节
         * @param fpPhone 手机 answer 里的 DTLS 指纹，32 字节
         */
        fun confirm(
            password: String,
            salt: ByteArray,
            hostPublic: ByteArray,
            fpHost: ByteArray,
            fpPhone: ByteArray,
        ): Proofs {
            require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
            require(isValidPublicValue(hostPublic)) { "B out of range" }
            val aPadded = publicKey
            val u = scramble(aPadded, hostPublic)
            val s = phoneSecret(aPadded, hostPublic, BigInteger(1, hashX(salt, password)), u)
            return proofs(aPadded, hostPublic, salt, sessionKey(s, fpHost, fpPhone))
        }

        /** `S = (B − k·g^x)^(a + u·x) mod N`。(B − k·g^x) 可能为负，所以先取模。 */
        internal fun phoneSecret(aPadded: ByteArray, bPadded: ByteArray, x: BigInteger, u: BigInteger): BigInteger {
            val base = BigInteger(1, bPadded).subtract(k.multiply(g.modPow(x, N))).mod(N)
            return base.modPow(a.add(u.multiply(x)), N)
        }
    }

    // ------------------------------------------------------------------ 宿主一侧（测试和本地回环宿主用）

    /** 宿主为某个秘密保存的东西：盐 s 和验证子 v。秘密就是 [password]，只在本地用。 */
    class HostSecret(salt: ByteArray, val password: String) {
        val salt: ByteArray = salt.copyOf()
        internal val verifier: BigInteger

        init {
            require(this.salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
            verifier = Srp.verifier(this.salt, password)
        }
    }

    /**
     * 宿主收到 `pair-start` 之后开始一次配对：生成临时私钥 b，记下手机的 A。
     *
     * @param phonePublic `a` 字段解码后的 256 字节
     * @return `pair-srp` 的 `b` 字段：PAD(B)；A 不在 `1 ≤ A < N` 范围内时返回 null（回 `bad-request`，不计入失败次数）
     */
    fun hostBegin(
        secret: HostSecret,
        phonePublic: ByteArray,
        random: SecureRandom = SecureRandom(),
        privateKey: BigInteger? = null,
    ): HostAttempt? {
        if (!isValidPublicValue(phonePublic)) return null
        return HostAttempt(secret, phonePublic, privateKey ?: randomPrivate(random))
    }

    /** 宿主一侧一次进行中的配对。 */
    class HostAttempt internal constructor(
        internal val secret: HostSecret,
        internal val phonePublic: ByteArray,
        internal val b: BigInteger,
    ) {
        /** `pair-srp` 的 `b` 字段：PAD(B)，`B = (k·v + g^b) mod N`。 */
        val publicKey: ByteArray = pad(k.multiply(secret.verifier).add(g.modPow(b, N)).mod(N))

        /**
         * 核对手机的证明 M1。通过时返回宿主自己的证明 M2，不通过返回 null（计入失败次数）。
         * 比对耗时恒定。
         */
        fun verify(m1: ByteArray, fpHost: ByteArray, fpPhone: ByteArray): ByteArray? {
            val aPadded = phonePublic
            val bPadded = publicKey
            val u = scramble(aPadded, bPadded)
            val s = hostSecret(u)
            val expected = proofs(aPadded, bPadded, secret.salt, sessionKey(s, fpHost, fpPhone))
            if (m1.size != HASH_BYTES || !constantTimeEquals(m1, expected.m1)) return null
            return expected.m2
        }

        /**
         * 不核对手机的证明，直接按它给的 M1 算出一个 M2（`M2 = H(nx | H(PAD(A)) | M1 | K)`）。
         * 正常的宿主用不到它（[verify] 通过时返回的就是这个值）：只有手里没有真秘密、却想让手机相信
         * 「我就是这台电脑」的一方才需要这样做。公开出来是为了让调试用的回环宿主能模拟这种冒充者：
         * 拿猜的秘密算出来的 M2，手机校验时不会通过。
         */
        fun hostProof(m1: ByteArray, fpHost: ByteArray, fpPhone: ByteArray): ByteArray {
            require(m1.size == HASH_BYTES) { "m1 must be $HASH_BYTES bytes" }
            val u = scramble(phonePublic, publicKey)
            val key = sessionKey(hostSecret(u), fpHost, fpPhone)
            return sha256(nXorG, sha256(phonePublic), m1, key)
        }

        /** `S = (A · v^u)^b mod N`。 */
        internal fun hostSecret(u: BigInteger): BigInteger =
            BigInteger(1, phonePublic).multiply(secret.verifier.modPow(u, N)).mod(N).modPow(b, N)
    }
}
