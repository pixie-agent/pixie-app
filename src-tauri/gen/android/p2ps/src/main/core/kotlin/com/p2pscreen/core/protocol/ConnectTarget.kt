package com.p2pscreen.core.protocol

import java.io.UnsupportedEncodingException
import java.net.URLDecoder
import java.net.URLEncoder

class ConnectTargetException(
    /** 稳定的机器码；界面层按 code 取本地语言的文案（message 只是 zh 兜底/日志用）。 */
    val code: String,
    val args: List<String> = emptyList(),
    message: String,
) : RuntimeException(message)

/** 明文 `ws://` 的地址怎么处理。界面在发起会话之前问一次，据此决定直接连接、先请用户确认，还是拒绝。 */
enum class CleartextUse {
    /** 直接连：加密连接，或者明文连的是局域网、回环、链路本地的 IP 地址。 */
    ALLOWED,

    /** 明文连的是主机名：从地址上看不出它在不在局域网里，连接之前要用户确认。 */
    CONFIRM_HOSTNAME,

    /** 明文连的是公网 IP 地址：拒绝。 */
    REFUSED_PUBLIC_ADDRESS,
}

/**
 * 一次连接需要的全部信息。
 *
 * @property wsUrl 信令 WebSocket 地址，已带上 `r`、`role=phone`、`v=2` 和可选的 `name`、`g`、`t`
 * @property room 房间 ID
 * @property token 配对令牌（二维码里的 `k`），有它就不需要配对码
 * @property guest 访客凭据（跨网络配对地址里的 `g`），连跨网络信令必须带
 * @property ticket 票据（由令牌算出的 `t`），局域网地址里有令牌时才有
 * @property hostName 宿主显示名（`n`），仅用于显示
 * @property hostPort 信令的 host:port
 * @property secure 是否是 wss
 */
data class ConnectTarget(
    val wsUrl: String,
    val room: String,
    val token: String?,
    val guest: String?,
    val ticket: String?,
    val hostName: String?,
    val hostPort: String,
    val secure: Boolean,
) {
    /** 不带查询参数的信令地址，用于历史记录和手动输入回填。 */
    val signalingAddress: String get() = "${if (secure) "wss" else "ws"}://$hostPort${Proto.SIGNAL_PATH}"

    /**
     * 可以写进日志的连接地址：访客凭据（`g`）、票据（`t`）换成固定文字，连长度也不透露。
     * 令牌（`k`）和配对码本来就不在信令地址里。v1 的服务密钥（`key`）也一并挡住。
     */
    val redactedWsUrl: String
        get() = SECRET_PARAM.replace(wsUrl, "$1$2=***")

    private companion object {
        private val SECRET_PARAM = Regex("(^|[?&])(g|t|key)=[^&]*")
    }

    /** 界面上显示的名字：优先用宿主自报的名字。 */
    val displayName: String get() = hostName?.takeIf { it.isNotBlank() } ?: hostPort
}

/**
 * 解析用户扫描到的二维码内容或手动输入的地址，生成信令连接地址（PROTOCOL.md 第 2 节）。
 *
 * 接受这些写法：
 * - 配对地址：`http://192.168.1.3:8899/pair?r=…&k=…&n=…`、`https://example.com/pair?r=…&g=…`（二维码内容）；
 * - 信令地址：`ws://192.168.1.3:8899/signal`、`wss://example.com/signal`（可带或不带 `r`）；
 * - 只有主机和端口：`192.168.1.3:8899`（按明文 ws 处理，房间 ID 需要另外提供）。
 *
 * scheme 换算：`http` → `ws`，`https` → `wss`；host、port 不变；路径固定为 `/signal`。
 *
 * 信令凭据（v2）：
 * - 跨网络地址带访客凭据 `g`，原样放进信令地址；
 * - 局域网地址里有令牌 `k` 时带票据 `t`（附录 B.1），让信令把这条连接当成持票连接；
 * - v1 的服务密钥 `key` 已经取消，扫到带它的旧二维码时直接提示更新电脑端。
 */
object ConnectTargetParser {
    private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val HOST_PORT = Regex("^(\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9._-]+)(?::([0-9]{1,5}))?$")

    const val DEFAULT_DEVICE_NAME = "Android"

    /**
     * @param input 二维码内容或手动输入的地址
     * @param room 地址里没有 `r` 时使用的房间 ID
     * @param guest 地址里没有 `g` 时使用的访客凭据（手动输入跨网络信息时）
     * @param deviceName 写进信令地址 `name` 参数的设备名（宿主界面上显示）
     * @param fallbackToken 地址里没有 `k` 时使用的令牌（例如重连时沿用）
     */
    @Throws(ConnectTargetException::class)
    fun parse(
        input: String,
        room: String? = null,
        deviceName: String? = null,
        fallbackToken: String? = null,
        guest: String? = null,
    ): ConnectTarget {
        var text = input.trim()
        // 中文输入法容易打出全角标点。
        text = text.replace('：', ':').replace('？', '?').replace('＆', '&')
        if (text.isEmpty()) throw ConnectTargetException("empty-address", message = "地址不能为空")

        val match = SCHEME.matchEntire(text)
        val scheme = match?.groupValues?.get(1)?.lowercase()
        val rest = if (match != null) match.groupValues[2] else text
        val kind = when (scheme) {
            null -> "ws"
            "ws", "http" -> "ws"
            "wss", "https" -> "wss"
            else -> throw ConnectTargetException("bad-scheme", args = listOf(scheme), message = "不支持的地址类型「$scheme://」，请使用 http/https/ws/wss")
        }

        // 去掉 fragment，再拆成 查询串 和 主机+路径。
        val body = rest.substringBefore('#')
        val query = body.substringAfter('?', "")
        val hostAndPath = body.substringBefore('?')
        val slash = hostAndPath.indexOf('/')
        val hostPort = (if (slash >= 0) hostAndPath.substring(0, slash) else hostAndPath).trim()
        if (hostPort.isEmpty()) throw ConnectTargetException("missing-host", message = "地址里缺少主机名")
        val hp = HOST_PORT.matchEntire(hostPort) ?: throw ConnectTargetException("bad-host-port", args = listOf(hostPort), message = "主机名或端口格式不对：$hostPort")
        val port = hp.groupValues[2].toIntOrNull()
        if (port != null && port !in 1..65535) throw ConnectTargetException("port-out-of-range", args = listOf(port.toString()), message = "端口超出范围：$port")

        val params = parseQuery(query)
        val roomId = (params["r"] ?: room ?: "").trim().lowercase()
        if (roomId.isEmpty()) throw ConnectTargetException("missing-room", message = "缺少房间 ID（地址里没有 r 参数）")
        if (!Proto.ROOM_ID_PATTERN.matches(roomId)) {
            throw ConnectTargetException("bad-room", message = "房间 ID 应该是 16 个字符（小写字母 a-z 和数字 2-7）")
        }
        val rawToken = params["k"] ?: fallbackToken
        val token = rawToken?.trim()?.takeIf { it.isNotEmpty() }
        if (token != null && !Proto.TOKEN_PATTERN.matches(token)) {
            throw ConnectTargetException("bad-token-format", message = "配对令牌格式不对（应为 22 个字符）")
        }
        val guestCredential = (params["g"] ?: guest)?.trim()?.takeIf { it.isNotEmpty() }
        if (params["key"] != null && params["g"] == null) {
            throw ConnectTargetException("legacy-pair-url", message = "这是旧版电脑端的配对地址：请先把电脑端更新到最新版本，再重新扫描二维码")
        }
        if (guestCredential != null && !Proto.GUEST_PATTERN.matches(guestCredential)) {
            throw ConnectTargetException("bad-guest", message = "访客凭据格式不对（应为 16 个字符，小写字母 a-z 和数字 2-7）")
        }
        val hostName = params["n"]?.trim()?.takeIf { it.isNotEmpty() }?.let { WireText.clip(it, 64) }
            ?.let { WireText.forDisplay(it) }

        val wsScheme = if (kind == "wss") "wss" else "ws"
        val queryParts = ArrayList<String>()
        queryParts += "r=$roomId"
        queryParts += "role=phone"
        queryParts += "v=${Proto.VERSION}"
        val name = deviceName?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { WireText.forDisplay(WireText.clip(it, 64)) }
        if (name != null) queryParts += "name=${encode(name)}"
        if (guestCredential != null) queryParts += "g=${encode(guestCredential)}"
        // 票据只在局域网信令有用（跨网络信令不校验它），所以不把它交给跨网络的服务。
        val ticket = if (token != null && guestCredential == null) Proto.ticket(token) else null
        if (ticket != null) queryParts += "t=${encode(ticket)}"
        val wsUrl = "$wsScheme://$hostPort${Proto.SIGNAL_PATH}?${queryParts.joinToString("&")}"

        return ConnectTarget(
            wsUrl = wsUrl,
            room = roomId,
            token = token,
            guest = guestCredential,
            ticket = ticket,
            hostName = hostName,
            hostPort = hostPort,
            secure = wsScheme == "wss",
        )
    }

    /**
     * 明文 `ws://` 只应该用于局域网（PROTOCOL.md 第 2 节）。
     * - 加密连接（`wss`）一律可以；
     * - 明文连公网 IP 会把信令暴露在网络上，拒绝；
     * - 明文连局域网、回环、链路本地的 IP 可以；
     * - 主机名无法判断内外网：不拒绝，但要用户确认（[CleartextUse.CONFIRM_HOSTNAME]）。
     *
     * 发起会话的每一条路（手动输入、扫码、粘贴、最近连接）都要在建立连接之前调用它，不能只在其中一条路上查：
     * 扫到的、粘贴来的地址同样可能是公网的明文地址。
     */
    fun cleartextUse(target: ConnectTarget): CleartextUse = when {
        target.secure -> CleartextUse.ALLOWED
        !isIpLiteral(target.hostPort) -> CleartextUse.CONFIRM_HOSTNAME
        isPublicIpLiteral(target.hostPort) -> CleartextUse.REFUSED_PUBLIC_ADDRESS
        else -> CleartextUse.ALLOWED
    }

    /** `hostPort` 里的是不是 IP 地址（点分十进制的 IPv4，或者带冒号的 IPv6），而不是主机名。 */
    private fun isIpLiteral(hostPort: String): Boolean {
        val host = hostOf(hostPort)
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } }
    }

    private fun isPublicIpLiteral(hostPort: String): Boolean {
        val host = hostOf(hostPort)
        val parts = host.split('.')
        if (parts.size != 4) return host.contains(':') && host != "::1" && !host.startsWith("fe80") && !host.startsWith("fc") && !host.startsWith("fd")
        val octets = parts.map { it.toIntOrNull() ?: return false }
        val a = octets[0]
        val b = octets[1]
        val d = octets[3]
        val loopback = a == 127
        val linkLocal = a == 169 && b == 254
        val private10 = a == 10
        val private172 = a == 172 && b in 16..31
        val private192 = a == 192 && b == 168
        val cgNat = a == 100 && b in 64..127
        // 0.x.x.x、255.255.255.255 这类不是可用的单播地址，也拒绝。
        // （修订说明：这一句原来的写法把它们算成了「不是公网地址」，结果明文连接 0.0.0.1 是放行的，和这里的注释相反；
        // 2026-12-22 改成和注释一致。）
        val unusable = a == 0 || d == 255
        return unusable || !(loopback || linkLocal || private10 || private172 || private192 || cgNat)
    }

    /** `hostPort`（`主机` 或 `主机:端口`；IPv6 字面量带端口时写作 `[地址]:端口`）里的主机部分。 */
    private fun hostOf(hostPort: String): String = if (hostPort.startsWith("[")) {
        hostPort.substring(1, hostPort.indexOf(']').let { if (it < 0) hostPort.length else it })
    } else {
        hostPort.substringBeforeLast(':')
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (piece in query.split('&')) {
            if (piece.isEmpty()) continue
            val key = decode(piece.substringBefore('='))
            val value = decode(piece.substringAfter('=', ""))
            if (key.isNotEmpty() && key !in result) result[key] = value
        }
        return result
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: UnsupportedEncodingException) {
        s
    } catch (e: IllegalArgumentException) {
        throw ConnectTargetException("bad-escape", args = listOf(s), message = "地址里有无法解析的转义：$s")
    }

    /** 百分号编码（空格写成 %20 而不是表单的 `+`，任何服务端都能正确解码）。 */
    private fun encode(s: String): String = try {
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    } catch (e: UnsupportedEncodingException) {
        s
    }
}
