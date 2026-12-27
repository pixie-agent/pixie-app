package com.p2pscreen.core.protocol

class JsonException(message: String) : RuntimeException(message)

/**
 * 极简 JSON 读写，只服务协议消息。值的类型：
 * 对象 → `Map<String, Any?>`，数组 → `List<Any?>`，字符串 → `String`，整数 → `Long`，
 * 小数 → `Double`，另有 `Boolean` 和 `null`。不依赖 Android 的 `org.json`，所以能在普通 JVM 上测试。
 */
object Json {
    /** 嵌套深度上限，防止畸形消息把栈打穿。 */
    const val MAX_DEPTH = 32

    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.readValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw parser.error("Unexpected trailing content")
        return value
    }

    /** 解析一个 JSON 对象；不是对象时抛出 [JsonException]。 */
    fun parseObject(text: String): Map<String, Any?> {
        if (text.length > MAX_INPUT_CHARS) throw JsonException("Message too long")
        @Suppress("UNCHECKED_CAST")
        return parse(text) as? Map<String, Any?> ?: throw JsonException("Expected a JSON object")
    }

    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeTo(sb, value)
        return sb.toString()
    }

    /** 把数字写成协议要求的普通十进制：不出现科学计数法，整数值不带小数点。 */
    fun formatNumber(value: Double): String {
        if (value.isNaN() || value.isInfinite()) throw JsonException("Number must be finite: $value")
        if (value == Math.floor(value) && Math.abs(value) < 1e15) return value.toLong().toString()
        var s = value.toString()
        val e = s.indexOf('E')
        if (e >= 0) {
            s = java.math.BigDecimal(s).stripTrailingZeros().toPlainString()
        }
        return s
    }

    /** 保留 [decimals] 位小数并去掉末尾的 0（用于坐标、位移这类浮点数）。 */
    fun round(value: Double, decimals: Int): Double {
        if (value.isNaN() || value.isInfinite()) throw JsonException("Number must be finite: $value")
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        return Math.round(value * factor) / factor
    }

    private fun writeTo(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value)
            is Int, is Long, is Short, is Byte -> sb.append(value)
            is Float -> sb.append(formatNumber(value.toDouble()))
            is Double -> sb.append(formatNumber(value))
            is Number -> sb.append(formatNumber(value.toDouble()))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeTo(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeTo(sb, v)
                }
                sb.append(']')
            }
            else -> throw JsonException("Cannot serialize ${value::class.simpleName}")
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private const val MAX_INPUT_CHARS = 256 * 1024

    private class Parser(val s: String) {
        var pos = 0

        fun atEnd(): Boolean = pos >= s.length

        fun error(message: String): JsonException = JsonException("$message at offset $pos")

        fun skipWhitespace() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun expect(word: String) {
            if (!s.startsWith(word, pos)) throw error("Invalid literal")
            pos += word.length
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw error("Nested too deeply")
            if (atEnd()) throw error("Unexpected end of input")
            val c = s[pos]
            return when {
                c == '{' -> readObject(depth)
                c == '[' -> readArray(depth)
                c == '"' -> readString()
                c == 't' -> {
                    expect("true")
                    true
                }
                c == 'f' -> {
                    expect("false")
                    false
                }
                c == 'n' -> {
                    expect("null")
                    null
                }
                c == '-' || c.isDigit() -> readNumber()
                else -> throw error("Unexpected character '$c'")
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            pos++ // {
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && s[pos] == '}') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || s[pos] != '"') throw error("Expected string key")
                val key = readString()
                skipWhitespace()
                if (atEnd() || s[pos] != ':') throw error("Expected ':'")
                pos++
                skipWhitespace()
                result[key] = readValue(depth + 1)
                skipWhitespace()
                if (atEnd()) throw error("Unexpected end of object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return result
                    }
                    else -> throw error("Expected ',' or '}'")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            pos++ // [
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && s[pos] == ']') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                result += readValue(depth + 1)
                skipWhitespace()
                if (atEnd()) throw error("Unexpected end of array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return result
                    }
                    else -> throw error("Expected ',' or ']'")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw error("Unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw error("Unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw error("Bad unicode escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: throw error("Bad unicode escape")
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw error("Bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun readNumber(): Any {
            val start = pos
            if (!atEnd() && s[pos] == '-') pos++
            while (!atEnd() && (s[pos].isDigit() || s[pos] == '.' || s[pos] == 'e' || s[pos] == 'E' || s[pos] == '+' || s[pos] == '-')) pos++
            val token = s.substring(start, pos)
            val asLong = token.toLongOrNull()
            if (asLong != null) return asLong
            val asDouble = token.toDoubleOrNull() ?: throw error("Invalid number '$token'")
            // 协议要求数值必须是有限的 JSON number。
            if (asDouble.isInfinite()) throw error("Number is too large '$token'")
            return asDouble
        }
    }
}

// ---------------------------------------------------------------------------- 常用取值辅助

fun Map<String, Any?>.optString(key: String): String? = this[key] as? String

fun Map<String, Any?>.optDouble(key: String): Double? = (this[key] as? Number)?.toDouble()

fun Map<String, Any?>.optLong(key: String): Long? {
    val v = this[key]
    return when (v) {
        is Long -> v
        is Double -> if (v.isFinite()) v.toLong() else null
        is Int -> v.toLong()
        else -> null
    }
}

fun Map<String, Any?>.optInt(key: String): Int? = optLong(key)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }

fun Map<String, Any?>.optBoolean(key: String): Boolean? = this[key] as? Boolean

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.optObject(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.optArray(key: String): List<Any?>? = this[key] as? List<Any?>

@Suppress("UNCHECKED_CAST")
/** 数组里是对象的字段，例如 `iceServers`、`displays`。不是对象的元素被跳过。 */
fun Map<String, Any?>.optObjectList(key: String): List<Map<String, Any?>>? =
    this[key]?.let { (it as? List<Any?>)?.mapNotNull { e -> e as? Map<String, Any?> } }

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.optStringList(key: String): List<String>? {
    val v = this[key] as? List<Any?> ?: return null
    return v.mapNotNull { it as? String }
}

/** 构造 JSON 对象，值为 null 的项不写入。 */
fun jsonObject(vararg pairs: Pair<String, Any?>): Map<String, Any?> {
    val map = LinkedHashMap<String, Any?>()
    for ((k, v) in pairs) if (v != null) map[k] = v
    return map
}
