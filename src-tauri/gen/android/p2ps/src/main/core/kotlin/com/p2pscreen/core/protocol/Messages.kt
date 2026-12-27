package com.p2pscreen.core.protocol

import com.p2pscreen.core.input.InputEvent
import com.p2pscreen.core.input.Key
import com.p2pscreen.core.input.Modifier
import com.p2pscreen.core.input.MouseButton
import com.p2pscreen.core.input.ScrollPhase

/** 协议常量（PROTOCOL.md v2）。 */
object Proto {
    const val VERSION = 2

    /** 宿主在信令里的 peer id。 */
    const val HOST_PEER_ID = "h"

    /** 输入 DataChannel 的标签。 */
    const val DATA_CHANNEL_LABEL = "input"

    /** 手机在 hello 里汇报的实现标识，形如 `android/<版本>`。 */
    const val CLIENT_PREFIX = "android/"

    /** 一条 DataChannel 消息的 UTF-8 上限。 */
    const val MAX_DC_BYTES = 8192

    /** 一条 text 消息的码点上限。 */
    const val MAX_TEXT_CODE_POINTS = 512

    /** 宿主在 1 秒内没有发 config 时使用的默认 STUN 列表。 */
    val DEFAULT_ICE_SERVERS: List<IceServer> = listOf(
        IceServer(listOf("stun:stun.l.google.com:19302")),
        IceServer(listOf("stun:stun1.l.google.com:19302")),
        IceServer(listOf("stun:stun.cloudflare.com:3478")),
    )

    /** ICE 候选：每个会话每个方向最多发这么多条（第 3.2 节），超出的接收方忽略。 */
    const val MAX_CANDIDATES_PER_SESSION = 64

    /** 单条 `candidate` 的上限（字符数，第 3.2 节说 1024 字节；候选里不会有多字节字符）。 */
    const val MAX_CANDIDATE_CHARS = 1024

    /** host-state 里 video 的宽、高的上限（像素），和宿主的 protocol.js 一致。 */
    const val MAX_VIDEO_DIMENSION = 16384

    /** host-state 里 video 的帧率上限。 */
    const val MAX_VIDEO_FPS = 240

    /** 信令路径。 */
    const val SIGNAL_PATH = "/signal"

    val ROOM_ID_PATTERN = Regex("^[a-z2-7]{16}$")
    val TOKEN_PATTERN = Regex("^[A-Za-z0-9_-]{22}$")
    val PAIRING_CODE_PATTERN = Regex("^[0-9]{6}$")

    /** 访客凭据：跨网络配对地址的 `g`，16 个 base32 字符。 */
    val GUEST_PATTERN = Regex("^[a-z2-7]{16}$")

    /** 票据：信令地址的 `t`，43 个 base64url 字符（32 字节）。 */
    val TICKET_PATTERN = Regex("^[A-Za-z0-9_-]{43}$")

    /** 算票据用的消息（附录 B.1）。 */
    const val TICKET_MESSAGE = "p2ps-ticket-v1"

    /**
     * 票据 `t = base64url(HMAC-SHA-256(key = 令牌的 UTF-8 字节, message = "p2ps-ticket-v1"))`。
     * 让带着二维码来的连接在配对之前就能被信付认出来（持票连接），不暴露令牌本身。
     */
    fun ticket(token: String): String = Crypto.base64UrlEncode(Crypto.hmacSha256(token, TICKET_MESSAGE))

    /** 按协议顺序排列修饰键，保证输出稳定。 */
    fun ordered(mods: Collection<Modifier>): List<String> =
        Modifier.entries.filter { it in mods }.map { it.wireName }
}

enum class QualityLevel(val wireName: String) {
    AUTO("auto"), HIGH("high"), MEDIUM("medium"), LOW("low");

    companion object {
        fun fromWireName(name: String?): QualityLevel? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * 电脑上键盘焦点的状态（PROTOCOL.md 8.7，宿主的 `focus` 消息）。宿主只看焦点元素的角色。
 */
enum class HostFocus(val wireName: String) {
    /** 焦点在一个文字输入框上。 */
    TEXT("text"),

    /** 焦点在别的地方：按钮、列表、没有焦点…… */
    OTHER("other"),

    /** 宿主判不了：没有辅助功能权限、应用不响应、网页里的输入框…… */
    UNKNOWN("unknown");

    companion object {
        fun fromWireName(name: String?): HostFocus? = entries.firstOrNull { it.wireName == name }
    }
}

private val Modifier.wireName: String
    get() = when (this) {
        Modifier.SHIFT -> "shift"
        Modifier.CTRL -> "ctrl"
        Modifier.ALT -> "alt"
        Modifier.META -> "meta"
    }

private val MouseButton.wireName: String
    get() = when (this) {
        MouseButton.LEFT -> "left"
        MouseButton.MIDDLE -> "middle"
        MouseButton.RIGHT -> "right"
    }

// ============================================================================ 信令

data class IceServer(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
    val credentialType: String? = null,
)

/** `config.video`，只是提示。 */
data class VideoHint(val maxWidth: Int?, val maxHeight: Int?, val maxFps: Int?, val codec: String?)

/**
 * 信令里一个连接的身份。
 *
 * @param ticket 对方是持票连接时为 true（`welcome.peers[]` / `joined.peer` 里的 `ticket` 字段）
 */
data class PeerInfo(val id: String, val name: String, val ticket: Boolean = false)

/** 对端（宿主）经信令转发过来的消息。 */
sealed class PeerMessage {
    data class Config(val iceServers: List<IceServer>, val video: VideoHint?) : PeerMessage()
    data class Offer(val sdp: String) : PeerMessage()
    data class Answer(val sdp: String) : PeerMessage()
    data class Candidate(
        val candidate: String?,
        val sdpMid: String?,
        val sdpMLineIndex: Int?,
        val usernameFragment: String? = null,
    ) : PeerMessage()

    data class Bye(val reason: String?) : PeerMessage()

    /** 不认识的类型，按协议必须忽略。 */
    data class Unknown(val type: String) : PeerMessage()
}

/** 从信令 WebSocket 收到的一条消息（已经解析）。 */
sealed class SignalMessage {
    data class Welcome(
        val id: String,
        val room: String?,
        val proto: Int?,
        val server: String?,
        val peers: List<PeerInfo>,
    ) : SignalMessage()

    data class Joined(val peer: PeerInfo) : SignalMessage()
    data class Left(val id: String) : SignalMessage()

    /** 另一个连接发来、由服务端转发的消息。 */
    data class Forwarded(val from: String, val message: PeerMessage) : SignalMessage()
    object Pong : SignalMessage()
    data class ServerError(val code: String, val message: String?) : SignalMessage()

    /** 不认识的类型，按协议必须忽略。 */
    data class Unknown(val type: String) : SignalMessage()
}

/** 手机发给信令服务的消息。 */
sealed class OutgoingSignal {
    data class Answer(val to: String, val sdp: String) : OutgoingSignal()
    data class Candidate(
        val to: String,
        val candidate: String,
        val sdpMid: String?,
        val sdpMLineIndex: Int,
        val usernameFragment: String? = null,
    ) : OutgoingSignal()

    data class Bye(val to: String, val reason: String?) : OutgoingSignal()
    object Leave : OutgoingSignal()

    /** 心跳是固定文本 `{"type":"ping"}`，不带其它字段。 */
    object Ping : OutgoingSignal()
}

object SignalCodec {
    fun decode(text: String): SignalMessage {
        val obj = Json.parseObject(text)
        val type = obj.optString("type") ?: throw JsonException("Message has no type")
        val from = obj.optString("from")
        if (from != null) {
            return SignalMessage.Forwarded(from, decodePeer(type, obj))
        }
        return when (type) {
            "welcome" -> {
                @Suppress("UNCHECKED_CAST") val peers = obj.optArray("peers")?.mapNotNull { it as? Map<String, Any?> }?.map {
                    decodePeerInfo(it)
                } ?: emptyList()
                SignalMessage.Welcome(
                    id = obj.optString("id") ?: throw JsonException("welcome has no id"),
                    room = obj.optString("room"),
                    proto = obj.optInt("proto"),
                    server = obj.optString("server"),
                    peers = peers,
                )
            }
            "joined" -> {
                val peer = obj.optObject("peer") ?: throw JsonException("joined has no peer")
                SignalMessage.Joined(decodePeerInfo(peer))
            }
            "left" -> SignalMessage.Left(obj.optString("id") ?: throw JsonException("left has no id"))
            "pong" -> SignalMessage.Pong
            "error" -> SignalMessage.ServerError(
                code = obj.optString("code") ?: "unknown",
                message = obj.optString("message"),
            )
            else -> SignalMessage.Unknown(type)
        }
    }

    private fun decodePeerInfo(o: Map<String, Any?>): PeerInfo = PeerInfo(
        id = o.optString("id") ?: "",
        // 名字会显示在界面上，而它在配对之前是不可信的。
        name = WireText.forDisplay(o.optString("name") ?: ""),
        ticket = o.optBoolean("ticket") ?: false,
    )

    private fun decodePeer(type: String, obj: Map<String, Any?>): PeerMessage = when (type) {
        "config" -> PeerMessage.Config(
            iceServers = obj.optObjectList("iceServers")?.map { server ->
                val urls = when (val u = server["urls"]) {
                    is String -> listOf(u)
                    is List<*> -> u.mapNotNull { it as? String }
                    else -> emptyList()
                }
                IceServer(
                    urls = urls,
                    username = server.optString("username"),
                    credential = server.optString("credential"),
                    credentialType = server.optString("credentialType"),
                )
            }?.filter { it.urls.isNotEmpty() } ?: emptyList(),
            video = obj.optObject("video")?.let {
                VideoHint(
                    maxWidth = it.optInt("maxWidth"),
                    maxHeight = it.optInt("maxHeight"),
                    maxFps = it.optInt("maxFps"),
                    codec = it.optString("codec"),
                )
            },
        )
        "offer" -> PeerMessage.Offer(obj.optString("sdp") ?: throw JsonException("offer has no sdp"))
        "answer" -> PeerMessage.Answer(obj.optString("sdp") ?: throw JsonException("answer has no sdp"))
        "candidate" -> PeerMessage.Candidate(
            candidate = obj.optString("candidate"),
            sdpMid = obj.optString("sdpMid"),
            sdpMLineIndex = obj.optInt("sdpMLineIndex"),
            usernameFragment = obj.optString("usernameFragment"),
        )
        "bye" -> PeerMessage.Bye(obj.optString("reason"))
        else -> PeerMessage.Unknown(type)
    }

    fun encode(message: OutgoingSignal): String = when (message) {
        is OutgoingSignal.Answer -> Json.write(
            jsonObject("type" to "answer", "to" to message.to, "sdp" to message.sdp),
        )
        is OutgoingSignal.Candidate -> {
            // sdpMid 按协议可以是 null（不能省略成别的类型），所以不用会丢掉 null 的 jsonObject。
            val obj = LinkedHashMap<String, Any?>()
            obj["type"] = "candidate"
            obj["to"] = message.to
            obj["candidate"] = message.candidate
            obj["sdpMid"] = message.sdpMid
            obj["sdpMLineIndex"] = message.sdpMLineIndex
            message.usernameFragment?.let { obj["usernameFragment"] = it }
            Json.write(obj)
        }
        is OutgoingSignal.Bye -> Json.write(
            jsonObject("type" to "bye", "to" to message.to, "reason" to message.reason),
        )
        OutgoingSignal.Leave -> Json.write(jsonObject("type" to "leave"))
        OutgoingSignal.Ping -> PING_TEXT
    }

    /** 心跳的固定文本。 */
    const val PING_TEXT = "{\"type\":\"ping\"}"
}

// ============================================================================ DataChannel：手机 → 宿主

/** 输入事件之外、手机主动发给宿主的消息。 */
sealed class PhoneMessage {
    data class Hello(val name: String, val client: String, val features: Collection<String>) : PhoneMessage()

    /** 配对第一步：`a` 是 PAD(A) 的 base64url（342 个字符）。 */
    data class PairStart(val method: PairMethod, val a: String) : PhoneMessage()

    /** 配对第三步：`m1` 是手机的证明（43 个字符）。 */
    data class PairConfirm(val m1: String) : PhoneMessage()

    /** 经 DataChannel 告诉宿主要结束会话（`auth-failed`、`user-disconnect`）。 */
    data class Bye(val reason: String) : PhoneMessage()
    data class Clipboard(val text: String) : PhoneMessage()
    data class Quality(val level: QualityLevel) : PhoneMessage()
    data class SetDisplay(val index: Int) : PhoneMessage()
    object Release : PhoneMessage()
    data class Ping(val ts: Long) : PhoneMessage()
}

/**
 * 把 [InputEvent] 编码成 DataChannel 消息（JSON 文本）。一个事件可能产生多条消息
 * （点击 = move + button down + button up；长文本分段）。
 */
object InputEncoder {
    fun encode(event: InputEvent): List<String> = when (event) {
        is InputEvent.Move -> listOf(move(event.x, event.y))
        is InputEvent.RelativeMove -> {
            val dx = Json.round(event.dx.toDouble(), 3)
            val dy = Json.round(event.dy.toDouble(), 3)
            if (dx == 0.0 && dy == 0.0) emptyList() else listOf(
                Json.write(
                    jsonObject(
                        "type" to "move-rel",
                        "dx" to clampAbs(dx, MAX_DELTA),
                        "dy" to clampAbs(dy, MAX_DELTA),
                    ),
                ),
            )
        }
        is InputEvent.Click -> {
            val out = ArrayList<String>(3)
            out += move(event.x, event.y)
            out += button(event.button, down = true, event.count, event.mods)
            out += button(event.button, down = false, 1, emptySet())
            out
        }
        is InputEvent.ButtonDown -> {
            val out = ArrayList<String>(2)
            if (event.x != null && event.y != null) out += move(event.x, event.y)
            out += button(event.button, down = true, event.count, event.mods)
            out
        }
        is InputEvent.ButtonUp -> listOf(button(event.button, down = false, 1, emptySet()))
        is InputEvent.Scroll -> {
            val dx = Json.round(event.dx.toDouble(), 3)
            val dy = Json.round(event.dy.toDouble(), 3)
            // 位移为 0 的 begin / change / momentum 没有意义；抬手的 end 即使位移为 0 也要发（手势的最后一条）。
            if (dx == 0.0 && dy == 0.0 && event.phase != ScrollPhase.END) emptyList() else listOf(
                Json.write(
                    jsonObject(
                        "type" to "wheel",
                        "dx" to clampAbs(dx, MAX_DELTA),
                        "dy" to clampAbs(dy, MAX_DELTA),
                        "phase" to event.phase.wireName,
                    ),
                ),
            )
        }
        is InputEvent.Text -> textChunks(WireText.forText(event.text))
            .map { Json.write(jsonObject("type" to "text", "text" to it)) }
        is InputEvent.KeyDown -> listOf(key(event.key, down = true, event.mods))
        is InputEvent.KeyUp -> listOf(key(event.key, down = false, event.mods))
        is InputEvent.KeyPress -> listOf(key(event.key, down = true, event.mods), key(event.key, down = false, event.mods))
        is InputEvent.ModifierDown -> listOf(Json.write(jsonObject("type" to "modifier", "mod" to wire(event.mod), "down" to true)))
        is InputEvent.ModifierUp -> listOf(Json.write(jsonObject("type" to "modifier", "mod" to wire(event.mod), "down" to false)))
        InputEvent.ReleaseAll -> listOf("{\"type\":\"release\"}")
    }

    fun encode(message: PhoneMessage): List<String> = when (message) {
        is PhoneMessage.Hello -> listOf(
            Json.write(
                jsonObject(
                    "type" to "hello",
                    "name" to WireText.forDisplay(clipName(message.name)),
                    "client" to WireText.forDisplay(clipName(message.client)),
                    "proto" to Proto.VERSION,
                    "features" to message.features.distinct(),
                ),
            ),
        )
        is PhoneMessage.PairStart -> {
            // 配对码和令牌不在这里出现：线路上只有公开值 PAD(A)。
            require(Srp.decodePublic(message.a) != null) { "pair-start.a must be PAD(A), ${Srp.PUBLIC_CHARS} base64url characters" }
            listOf(Json.write(jsonObject("type" to "pair-start", "method" to message.method.wireName, "a" to message.a)))
        }
        is PhoneMessage.PairConfirm -> {
            require(Srp.decodeHash(message.m1) != null) { "pair-confirm.m1 must be ${Srp.HASH_CHARS} base64url characters" }
            listOf(Json.write(jsonObject("type" to "pair-confirm", "m1" to message.m1)))
        }
        is PhoneMessage.Bye -> {
            require(message.reason.isNotEmpty() && message.reason.all { it.isLowerCase() || it == '-' }) { "Bad bye reason" }
            listOf(Json.write(jsonObject("type" to "bye", "reason" to message.reason)))
        }
        is PhoneMessage.Clipboard -> listOf(
            Json.write(jsonObject("type" to "clipboard", "text" to fitClipboard(message.text))),
        )
        is PhoneMessage.Quality -> listOf(
            Json.write(jsonObject("type" to "quality", "level" to message.level.wireName)),
        )
        is PhoneMessage.SetDisplay -> listOf(Json.write(jsonObject("type" to "set-display", "index" to message.index)))
        PhoneMessage.Release -> listOf("{\"type\":\"release\"}")
        is PhoneMessage.Ping -> listOf(Json.write(jsonObject("type" to "ping", "ts" to message.ts)))
    }

    private const val COORD_DECIMALS = 5
    private const val MAX_DELTA = 10000.0

    private val ScrollPhase.wireName: String
        get() = when (this) {
            ScrollPhase.BEGIN -> "begin"
            ScrollPhase.CHANGE -> "change"
            ScrollPhase.END -> "end"
            ScrollPhase.MOMENTUM -> "momentum"
        }

    private fun wire(mod: Modifier): String = Proto.ordered(setOf(mod)).single()

    private fun move(x: Float, y: Float): String {
        if (x.isNaN() || y.isNaN()) throw JsonException("Coordinates must be finite")
        return Json.write(
            jsonObject(
                "type" to "move",
                "x" to Json.round(x.toDouble().coerceIn(0.0, 1.0), COORD_DECIMALS),
                "y" to Json.round(y.toDouble().coerceIn(0.0, 1.0), COORD_DECIMALS),
            ),
        )
    }

    private fun button(button: MouseButton, down: Boolean, count: Int, mods: Set<Modifier>): String = Json.write(
        jsonObject(
            "type" to "button",
            "button" to button.wireName,
            "down" to down,
            "count" to if (down && count > 1) count.coerceIn(1, 3) else null,
            "mods" to if (down && mods.isNotEmpty()) Proto.ordered(mods) else null,
        ),
    )

    private fun key(key: Key, down: Boolean, mods: Set<Modifier>): String = Json.write(
        jsonObject(
            "type" to "key",
            "key" to key.wireName,
            "down" to down,
            "mods" to if (mods.isNotEmpty()) Proto.ordered(mods) else null,
        ),
    )

    private fun clampAbs(v: Double, max: Double): Double = v.coerceIn(-max, max)

    /** 按码点数分段，每段不超过协议上限。 */
    fun textChunks(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val chunks = ArrayList<String>()
        var start = 0
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val width = Character.charCount(cp)
            if (count == Proto.MAX_TEXT_CODE_POINTS) {
                chunks += text.substring(start, i)
                start = i
                count = 0
            }
            count++
            i += width
        }
        if (start < text.length) chunks += text.substring(start)
        return chunks
    }

    /**
     * 剪贴板文字要装进一条 DataChannel 消息：按 UTF-8 字节（含 JSON 转义）截断。
     * PROTOCOL.md 9.1 说 `text` 不超过 8192 个码点，但一条消息上限是 8192 字节，中文放不下，
     * 所以这里以字节上限为准，截断时在末尾加省略号。
     */
    fun fitClipboard(text: String): String {
        val budget = Proto.MAX_DC_BYTES - CLIPBOARD_RESERVE_BYTES
        if (clipboardMessageBytes(text) <= budget) return text
        // 二分查找最长的前缀，使「前缀 + 省略号」仍然装得下。
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            var mid = (lo + hi + 1) / 2
            // 不能把一个代理对从中间切开。
            while (mid > lo && Character.isHighSurrogate(text[mid - 1])) mid--
            // (lo, hi] 里没有落在码点边界上的切点。
            if (mid == lo) break
            if (clipboardMessageBytes(text.substring(0, mid) + CLIPBOARD_ELLIPSIS) <= budget) lo = mid else hi = mid - 1
        }
        return text.substring(0, lo) + CLIPBOARD_ELLIPSIS
    }

    private fun clipboardMessageBytes(text: String): Int =
        utf8Length(Json.write(jsonObject("type" to "clipboard", "text" to text)))

    /** 给消息里其它字段留的余量。 */
    private const val CLIPBOARD_RESERVE_BYTES = 64
    private const val CLIPBOARD_ELLIPSIS = "…"

    private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    private fun clipName(s: String): String = WireText.clip(s, MAX_NAME_CODE_POINTS)

    private const val MAX_NAME_CODE_POINTS = 64
}

// ============================================================================ DataChannel：宿主 → 手机

data class DisplayInfo(
    val index: Int,
    val name: String?,
    /** 点数。 */
    val width: Int,
    val height: Int,
    val scale: Float,
    /** 该显示器左上角在宿主全局坐标里的位置（点）。 */
    val x: Int,
    val y: Int,
    val main: Boolean,
)

/**
 * 宿主此刻发给这台手机的画面（第 8.3 节的 host-state.video）：分辨率和帧率上限。
 * 只在画质是自动档、宿主换了档位时才有（第 9.2 节）。
 */
data class VideoInfo(val width: Int, val height: Int, val fps: Int) {
    /** 给人看的档位：16:9 的写成「1080p 30 帧」，别的比例把分辨率写全「1728×1117 30 帧」。 */
    val label: String
        get() = if (width * 9 == height * 16) "${height}p $fps 帧" else "$width×$height $fps 帧"
}

data class HostInfo(
    val name: String?,
    val os: String?,
    val osVersion: String?,
    val app: String?,
    val display: DisplayInfo?,
    val displays: List<DisplayInfo>,
)

/** 宿主经 DataChannel 发来的消息（已经解析）。 */
sealed class HostMessage {
    data class Paired(
        val proto: Int?,
        /** 宿主的证明（43 个字符）。缺失或不等于手机期待的值就不算配对完成。 */
        val m2: String?,
        val session: String?,
        val control: Boolean,
        val features: Set<String>,
        val host: HostInfo?,
    ) : HostMessage()

    /** 配对第二步：宿主的公开值。字段原样保留，由 SessionDriver 校验后再解码。 */
    data class PairSrp(val method: String?, val salt: String?, val b: String?) : HostMessage()

    data class PairFailed(val reason: String?, val attemptsLeft: Int?) : HostMessage()

    /** 只有发生变化的字段才非 null。 */
    data class HostState(
        val control: Boolean?,
        val reason: String?,
        val quality: QualityLevel?,
        val display: DisplayInfo?,
        /** 宿主的显示器列表变了（第 0.1 节第 11 点）。 */
        val displays: List<DisplayInfo>?,
        /** 自动画质的档位换了：此刻发来的画面（第 8.3 节的 video）。 */
        val video: VideoInfo? = null,
    ) : HostMessage()

    data class Bye(val reason: String?) : HostMessage()

    data class Error(val code: String, val message: String?) : HostMessage()

    data class Pong(val ts: Long) : HostMessage()

    data class Clipboard(val text: String) : HostMessage()

    /**
     * 电脑上的键盘焦点变了（PROTOCOL.md 8.7）。[secure] 为 true 表示焦点在一个密码框上
     * （只在 [state] 为 [HostFocus.TEXT] 时有意义）。
     */
    data class Focus(val state: HostFocus, val secure: Boolean) : HostMessage()

    /** 不认识的类型，按协议必须忽略。 */
    data class Unknown(val type: String) : HostMessage()
}

object HostMessageDecoder {
    fun decode(text: String): HostMessage {
        val obj = Json.parseObject(text)
        return when (val type = obj.optString("type") ?: throw JsonException("Message has no type")) {
            "paired" -> HostMessage.Paired(
                proto = obj.optInt("proto"),
                m2 = obj.optString("m2"),
                session = obj.optString("session"),
                control = obj.optBoolean("control") ?: true,
                features = obj.optStringList("features")?.toSet() ?: emptySet(),
                host = obj.optObject("host")?.let { decodeHost(it) },
            )
            "pair-failed" -> HostMessage.PairFailed(
                reason = obj.optString("reason"),
                attemptsLeft = obj.optInt("attemptsLeft"),
            )
            "pair-srp" -> HostMessage.PairSrp(
                method = obj.optString("method"),
                salt = obj.optString("salt"),
                b = obj.optString("b"),
            )
            "host-state" -> HostMessage.HostState(
                control = obj.optBoolean("control"),
                reason = obj.optString("reason")?.let { WireText.forDisplay(it) },
                quality = QualityLevel.fromWireName(obj.optString("quality")),
                display = obj.optObject("display")?.let { decodeDisplay(it) },
                displays = obj.optObjectList("displays")?.map { decodeDisplay(it) },
                video = obj.optObject("video")?.let { decodeVideo(it) },
            )
            "bye" -> HostMessage.Bye(obj.optString("reason"))
            "error" -> HostMessage.Error(
                code = obj.optString("code") ?: "unknown",
                message = obj.optString("message"),
            )
            "pong" -> HostMessage.Pong(obj.optLong("ts") ?: 0L)
            "clipboard" -> HostMessage.Clipboard(obj.optString("text") ?: "")
            // 状态不认识、或者没写：按「判不了」处理，手机不会因此弹出输入法。
            "focus" -> {
                val state = HostFocus.fromWireName(obj.optString("state")) ?: HostFocus.UNKNOWN
                // 密码框的标记只在焦点真的在文字输入框上时才算数。
                HostMessage.Focus(state, secure = state == HostFocus.TEXT && obj.optBoolean("secure") == true)
            }
            else -> HostMessage.Unknown(type)
        }
    }

    private fun decodeHost(o: Map<String, Any?>): HostInfo = HostInfo(
        name = o.optString("name")?.let { WireText.forDisplay(it) },
        os = o.optString("os"),
        osVersion = o.optString("osVersion"),
        app = o.optString("app"),
        display = o.optObject("display")?.let { decodeDisplay(it) },
        displays = o.optObjectList("displays")?.map { decodeDisplay(it) }
            ?: emptyList(),
    )

    /** video 的三项都要是范围内的正整数（和宿主的 protocol.videoInfo 一致）；写得不对的整项当作没有。 */
    private fun decodeVideo(o: Map<String, Any?>): VideoInfo? {
        val width = o.optInt("width") ?: return null
        val height = o.optInt("height") ?: return null
        val fps = o.optInt("fps") ?: return null
        val sizeOk = { n: Int -> n in 1..Proto.MAX_VIDEO_DIMENSION }
        if (!sizeOk(width) || !sizeOk(height) || fps !in 1..Proto.MAX_VIDEO_FPS) return null
        return VideoInfo(width, height, fps)
    }

    private fun decodeDisplay(o: Map<String, Any?>): DisplayInfo = DisplayInfo(
        index = o.optInt("index") ?: 0,
        name = o.optString("name")?.let { WireText.forDisplay(it) },
        width = o.optInt("width") ?: 0,
        height = o.optInt("height") ?: 0,
        scale = o.optDouble("scale")?.toFloat() ?: 1f,
        x = o.optInt("x") ?: 0,
        y = o.optInt("y") ?: 0,
        main = o.optBoolean("main") ?: false,
    )
}

// ============================================================================ 配对码

object PairingCode {
    /** 接受 `012 345`、`012-345` 这类带分隔符的写法，返回 6 位数字串（保留前导 0）。 */
    fun normalize(input: String): String? {
        val digits = input.filter { it.isDigit() }
        if (digits.length != 6) return null
        // 只允许 ASCII 数字：全角数字先转成半角。
        return digits.map { if (it.code in 0xFF10..0xFF19) ('0' + it.code - 0xFF10) else it }.joinToString("")
    }

    /** 给人看的格式。 */
    fun format(code: String): String = if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code

    /** 按宿主显示的样式分段，用于输入框的提示。 */
    fun isValid(code: String): Boolean = Proto.PAIRING_CODE_PATTERN.matches(code)
}

// ============================================================================ 文字过滤

/**
 * 协议对文字的两条过滤规则：发送前在手机上先滤一遍，手机上看到的和电脑上注入的就一致。
 */
object WireText {
    /**
     * `text` 消息（第 7.8 节）：宿主会丢弃的字符，这里发送前就去掉。
     * C0 里只保留制表、换行、回车；DEL、C1、落单的代理项、U+202D 和 U+202E 去掉。
     */
    fun forText(text: String): String = filter(text) { cp -> !isDroppedFromText(cp) }

    /**
     * 要显示的文字（第 7.1 节）：C0、DEL、C1、双向控制符（U+202A–U+202E、U+2066–U+2069）和
     * 落单的代理项都去掉。其余的双向控制符是 RTL 文字需要的，`text` 里不丢，这里只用于短的名字。
     */
    fun forDisplay(text: String): String = filter(text) { cp ->
        !isControl(cp) && cp !in 0x202A..0x202E && cp !in 0x2066..0x2069 && cp !in 0xD800..0xDFFF
    }

    /** 截到最多 [max] 个码点，不会把一个代理对切开。 */
    fun clip(text: String, max: Int): String {
        var n = 0
        var i = 0
        while (i < text.length) {
            if (n == max) return text.substring(0, i)
            i += Character.charCount(text.codePointAt(i))
            n++
        }
        return text
    }

    /** 过滤之后按码点重新拼起来：配对的代理对合并成一个字符，落单的代理项在 [keep] 那里被丢掉。 */
    private fun filter(text: String, keep: (Int) -> Boolean): String {
        var out: StringBuilder? = null
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val width = Character.charCount(cp)
            if (keep(cp)) {
                if (out != null) out.append(text, i, i + width)
            } else {
                if (out == null) out = StringBuilder(text.length).append(text, 0, i)
            }
            i += width
        }
        return out?.toString() ?: text
    }

    /** C0、DEL、C1。 */
    private fun isControl(cp: Int): Boolean = cp in 0x0000..0x001F || cp == 0x007F || cp in 0x0080..0x009F

    private fun isDroppedFromText(cp: Int): Boolean = when {
        cp == '\n'.code || cp == '\r'.code || cp == '\t'.code -> false
        isControl(cp) -> true
        cp in 0xD800..0xDFFF -> true
        cp == 0x202D || cp == 0x202E -> true
        else -> false
    }
}
