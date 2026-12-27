package com.p2pscreen.core.protocol

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * PROTOCOL.md 附录 A、B 用到的几个原语：SHA-256、HMAC-SHA-256、base64url（不带填充）。
 * 只用 JDK 里就有的类（Android 和 JVM 单元测试都能跑），不依赖任何第三方库。
 */
object Crypto {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** `H(…)`：把各个参数依次拼接起来再做 SHA-256。 */
    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (part in parts) md.update(part)
        return md.digest()
    }

    fun sha256(text: String): ByteArray = sha256(text.toByteArray(Charsets.UTF_8))

    /** 各段按 UTF-8 编码后依次拼接再做 SHA-256。 */
    fun sha256(vararg parts: String): ByteArray =
        sha256(*parts.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray())

    /** HMAC-SHA-256。 */
    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun hmacSha256(key: String, message: String): ByteArray =
        hmacSha256(key.toByteArray(Charsets.UTF_8), message.toByteArray(Charsets.UTF_8))

    /** RFC 4648 第 5 节的 base64url，不带填充 `=`。 */
    fun base64UrlEncode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        fun byte(index: Int) = bytes[index].toInt() and 0xFF
        while (i + 3 <= bytes.size) {
            val n = byte(i) shl 16 or (byte(i + 1) shl 8) or byte(i + 2)
            out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
                .append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = byte(i) shl 16
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63])
            }
            2 -> {
                val n = byte(i) shl 16 or (byte(i + 1) shl 8)
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63])
            }
        }
        return out.toString()
    }

    /**
     * 严格的 base64url 解码：字母表之外的字符（包括填充 `=`、`+`、`/`）、长度不对（除以 4 余 1）、
     * 或者末尾多出来的位不是 0（同一个字节串只有一种写法），都算不合法，返回 null。
     */
    fun base64UrlDecode(text: String): ByteArray? {
        val length = text.length
        if (length % 4 == 1) return null
        val out = ByteArray(length * 3 / 4)
        var i = 0
        var o = 0
        while (i < length) {
            val c0 = value(text[i])
            val c1 = value(text[i + 1])
            if (c0 < 0 || c1 < 0) return null
            // 长度除以 4 只可能是 0、2、3，所以每组要么 4 个字符，要么正好是最后 2 个或 3 个
            val has2 = i + 2 < length
            val has3 = i + 3 < length
            val c2 = if (has2) value(text[i + 2]) else -1
            val c3 = if (has3) value(text[i + 3]) else -1
            if (has2 && c2 < 0) return null
            if (has3 && c3 < 0) return null
            // 末尾用不到的低位必须是 0：只剩 1 个字节时是 c1 的低 4 位，只剩 2 个字节时是 c2 的低 2 位。
            if (!has2 && c1 and 0x0F != 0) return null
            if (has2 && !has3 && c2 and 0x03 != 0) return null
            out[o++] = (c0 shl 2 or (c1 shr 4)).toByte()
            if (has2) out[o++] = (c1 shl 4 or (c2 shr 2)).toByte()
            if (has3) out[o++] = (c2 shl 6 or c3).toByte()
            i += 4
        }
        return out
    }

    private fun value(c: Char): Int = when {
        c in 'A'..'Z' -> c - 'A'
        c in 'a'..'z' -> c - 'a' + 26
        c in '0'..'9' -> c - '0' + 52
        c == '-' -> 62
        c == '_' -> 63
        else -> -1
    }

    /** 两个字节串逐字节异或；长度必须相同。 */
    fun xor(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size) { "lengths differ" }
        return ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }
    }

    /** 耗时只和长度有关的比较：内容不同也不会提前返回。 */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    /** 十六进制（不区分大小写）；有别的字符或者长度是奇数时返回 null。 */
    fun hexDecode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = nibble(text[i * 2])
            val lo = nibble(text[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = (hi shl 4 or lo).toByte()
        }
        return out
    }

    private fun nibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
