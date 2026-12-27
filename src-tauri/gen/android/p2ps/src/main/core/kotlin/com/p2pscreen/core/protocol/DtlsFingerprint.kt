package com.p2pscreen.core.protocol

import com.p2pscreen.core.protocol.Crypto.hexDecode

/**
 * 从 SDP 里取 DTLS 指纹（PROTOCOL.md 第 4 节）。
 *
 * SDP 里的 `a=fingerprint:sha-256 <十六进制，冒号分隔>` 是这个 PeerConnection 的 DTLS 证书的 SHA-256 指纹。
 * WebRTC 会校验连接对端持有的证书与 SDP 里的指纹一致，所以它标识的是「这条连接另一端」的身份。
 * 配对时把它混进会话密钥（附录 A），转发的证明就对不上。
 */
object DtlsFingerprint {
    const val BYTES = Srp.HASH_BYTES

    private const val ALGORITHM = "sha-256"

    // a=fingerprint:<算法><空格或制表符，至少一个><值：只有十六进制字符和冒号>[行尾的空格或制表符]
    private val LINE = Regex("^a=fingerprint:([^ \\t]+)[ \\t]+([0-9A-Fa-f:]+)[ \\t]*$")

    /**
     * SDP 里**所有** `a=fingerprint:` 行（会话级的和各个 m= 段里的）共有的值：32 字节，冒号去掉之后的。
     *
     * 这些行必须逐字节相同。只要有一行和别的不一样就返回 null；没有指纹行也返回 null；
     * 算法不是 `sha-256`（不分大小写）、不是 32 字节、或者不是下面这一种写法，同样返回 null
     * ——这时配对无法完成，手机应当断开连接。
     *
     *   a=fingerprint:sha-256 <十六进制，字节之间可以有冒号>      冒号去掉后必须正好 64 个十六进制字符
     *
     * 不能只取第一行：WebRTC 校验的是 m= 段里的那一行，却接受会话级另有一行、而且不一样的 SDP。
     * 处在中间的转发者于是能在转发的 offer / answer 的会话级各插一行对端真正的指纹，
     * 让两边都「配对成功」（2026-12-22 第二轮审查的 V1）。
     * 写法和电脑端的 `protocol.dtlsFingerprint` 一致。
     */
    fun fromSdp(sdp: String): ByteArray? {
        var found: ByteArray? = null
        // 和 WebRTC 的 SDP 解析一样：只在 \n 处分行，行尾的一个 \r 去掉。单独的 \r 不算换行。
        for (raw in sdp.split('\n')) {
            val line = raw.removeSuffix("\r")
            // 属性行的形状是「a=名字:值」。名字是 fingerprint 的那一行必须是上面那一种严格的写法；
            // 名字的大小写不一样、或者 a= 前面有空格和制表符的，也算指纹行（宁可认错，也不放过）。
            val at = line.indexOf("a=")
            if (at < 0 || !line.substring(0, at).all { it == ' ' || it == '\t' }) continue
            val colon = line.indexOf(':', at + 2)
            val name = line.substring(at + 2, if (colon < 0) line.length else colon).lowercase()
            if (name != "fingerprint") continue
            val match = LINE.matchEntire(line) ?: return null
            if (!match.groupValues[1].equals(ALGORITHM, ignoreCase = true)) return null
            val bytes = hexDecode(match.groupValues[2].replace(":", "")) ?: return null
            if (bytes.size != BYTES) return null
            if (found == null) {
                found = bytes
            } else if (!found.contentEquals(bytes)) {
                return null
            }
        }
        return found
    }
}
