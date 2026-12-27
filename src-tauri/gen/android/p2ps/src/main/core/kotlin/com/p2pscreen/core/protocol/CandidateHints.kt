package com.p2pscreen.core.protocol

/**
 * 宿主的候选里只写了 mDNS 名字（`xxxxxxxx-xxxx-….local`）时，再补一条写着宿主局域网地址的候选。
 *
 * Chromium 默认不把本机地址写进候选，而是登记一个随机的 mDNS 名字，让对端用多播 DNS 去解析。
 * 多播不是哪儿都通：模拟器的虚拟网络、滤掉多播的 Wi-Fi、开了客户端隔离的路由器上都解析不出来，
 * 这时候宿主的候选一条都用不上，局域网直连也就建不起来。
 *
 * PROTOCOL.md 第 1、2 节：局域网信令是宿主进程自带的，配对地址里的 IP 就是宿主在局域网里的地址。
 * 所以候选里的 mDNS 名字可以换成信令地址上的 IP 再试一次——手机本来就在往这个地址连信令，
 * 这不比原来多暴露任何东西：能冒充宿主发消息的信令服务本来就能发任意地址的候选，对面的身份
 * 由 DTLS 指纹和配对（第 6 节）确认，地址本身不构成信任。
 *
 * 范围故意收得很窄：
 * - 只处理 `typ host` 且地址以 `.local` 结尾的候选；
 * - 只在信令地址是内网 IPv4 字面量时才补（跨网络信令不在宿主上，没有可用的地址；
 *   主机名要靠解析，也不猜）。
 *
 * 原来的候选照常交给 WebRTC，补的这条只是多一条路；两边最后是同一个地址时 WebRTC 会自己合并。
 */
object CandidateHints {
    private const val SDP_PREFIX = "candidate:"
    private const val LOCAL_SUFFIX = ".local"

    // 候选行的格式（RFC 8839）：candidate:<foundation> <component> <transport> <priority> <address> <port> typ <type> …
    private const val COMPONENT = 1
    private const val TRANSPORT = 2
    private const val ADDRESS = 4
    private const val PORT = 5
    private const val TYPE_KEYWORD = 6
    private const val TYPE = 7

    private val SEPARATORS = Regex("\\s+")

    /** 这条候选是不是只写了 mDNS 名字的主机候选。 */
    fun isMdnsHostCandidate(candidate: PeerMessage.Candidate): Boolean = mdnsName(candidate.candidate) != null

    /** 把 [candidate] 里的 mDNS 名字换成 [address]，其余字段原样保留；不是这种候选时返回 null。 */
    fun withAddress(candidate: PeerMessage.Candidate, address: String): PeerMessage.Candidate? {
        val fields = fields(candidate.candidate) ?: return null
        if (mdnsName(fields) == null) return null
        fields[ADDRESS] = address
        return candidate.copy(candidate = SDP_PREFIX + fields.joinToString(" "))
    }

    /**
     * 候选指向的位置：传输协议、地址、端口、组件。和 foundation、优先级这些无关。
     * 宿主的 IPv4、IPv6 两个 mDNS 名字换到同一个 IPv4 地址上之后就是同一个位置，不需要补两条。
     */
    fun endpoint(candidate: PeerMessage.Candidate): String? {
        val fields = fields(candidate.candidate) ?: return null
        return "${fields[COMPONENT]} ${fields[TRANSPORT].lowercase()} ${fields[ADDRESS]} ${fields[PORT]}"
    }

    /**
     * 信令地址上的内网 IPv4 字面量（去掉了端口）。局域网信令跑在宿主自己进程里，所以它就是宿主的局域网地址。
     * 主机名、公网地址、IPv6 字面量都不是，返回 null。
     */
    fun lanHostAddress(target: ConnectTarget): String? {
        // IPv6 字面量带端口时写作 [地址]:端口。
        if (target.hostPort.startsWith("[")) return null
        val octets = target.hostPort.substringBeforeLast(':').split('.')
        if (octets.size != 4) return null
        if (octets.any { octet -> octet.isEmpty() || octet.length > 3 || octet.any { it !in '0'..'9' } }) return null
        val a = octets.map { it.toInt() }
        if (a.any { it > 255 }) return null
        val private =
            a[0] == 10 || a[0] == 127 ||
                (a[0] == 172 && a[1] in 16..31) ||
                (a[0] == 192 && a[1] == 168) ||
                (a[0] == 169 && a[1] == 254) ||
                (a[0] == 100 && a[1] in 64..127)
        // 重新拼一遍：去掉可能有的前导零（`192.168.1.03`），候选里只写规范的写法。
        return if (private) a.joinToString(".") else null
    }

    /** 候选里写着 mDNS 名字时返回这个字段所在的位置上的名字，否则 null。 */
    private fun mdnsName(candidateLine: String?): String? {
        val fields = fields(candidateLine) ?: return null
        return mdnsName(fields)
    }

    private fun mdnsName(fields: List<String>): String? {
        if (fields[TYPE_KEYWORD].equals("typ", ignoreCase = true) && fields[TYPE].equals("host", ignoreCase = true) &&
            fields[ADDRESS].endsWith(LOCAL_SUFFIX, ignoreCase = true)
        ) {
            return fields[ADDRESS]
        }
        return null
    }

    /** 把候选行拆成字段；不是 `typ xxx` 格式的候选行（空的、只有结束标记、太短的）返回 null。 */
    private fun fields(candidateLine: String?): MutableList<String>? {
        if (candidateLine == null) return null
        var text = candidateLine.trim()
        if (text.startsWith("a=")) text = text.substring(2)
        if (!text.startsWith(SDP_PREFIX)) return null
        val fields = text.substring(SDP_PREFIX.length).trim().split(SEPARATORS).toMutableList()
        return if (fields.size > TYPE) fields else null
    }
}
