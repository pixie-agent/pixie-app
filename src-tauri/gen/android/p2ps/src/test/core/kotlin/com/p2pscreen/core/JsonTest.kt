package com.p2pscreen.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 协议用的极简 JSON 读写。 */
class JsonTest {
    @Test
    fun `objects arrays strings numbers booleans and nulls are parsed`() {
        val v = Json.parseObject("""{"a":1,"b":-2,"c":2.5,"d":1.0,"e":"x","f":true,"g":false,"h":null,"i":[1,"two",{"k":"v"}], "j": {} }""")
        assertEquals(1L, v["a"])
        assertEquals(-2L, v["b"])
        assertEquals(2.5, v["c"])
        assertEquals(1.0, v["d"])
        assertEquals("x", v["e"])
        assertEquals(true, v["f"])
        assertEquals(false, v["g"])
        assertTrue(v.containsKey("h"))
        assertNull(v["h"])
        assertEquals(listOf(1L, "two", mapOf("k" to "v")), v["i"])
        assertEquals(emptyMap<String, Any?>(), v["j"])
    }

    @Test
    fun `escapes and unicode are decoded`() {
        val v = Json.parseObject("""{"s":"a\"b\\c\/d\n\t\r\b\f\u4f60\u597d"}""")
        assertEquals("a\"b\\c/d\n\t\r\b\u000C你好", v["s"])
    }

    @Test
    fun `sdp with escaped line breaks survives a round trip`() {
        val sdp = "v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\ns=-\r\n"
        assertEquals(sdp, Json.parseObject(Json.write(jsonObject("sdp" to sdp)))["sdp"])
        assertFalse(Json.write(jsonObject("sdp" to sdp)).contains('\r'))
    }

    @Test
    fun `non object input is rejected`() {
        for (bad in listOf("[]", "1", "\"x\"", "null", "", "   ", "abc", "{", "{}{}", "{} trailing", "{\"a\":1,}")) {
            try {
                Json.parseObject(bad)
                fail("should reject '$bad'")
            } catch (e: JsonException) {
                // expected
            }
        }
    }

    @Test
    fun `deeply nested input is rejected`() {
        try {
            Json.parse("[".repeat(Json.MAX_DEPTH + 2) + "]".repeat(Json.MAX_DEPTH + 2))
            fail()
        } catch (e: JsonException) {
            // expected
        }
    }

    @Test
    fun `oversized input is rejected`() {
        try {
            Json.parseObject("{\"a\":\"" + "x".repeat(256 * 1024) + "\"}")
            fail()
        } catch (e: JsonException) {
            // expected
        }
    }

    @Test
    fun `numbers are written as plain decimals`() {
        assertEquals("0", Json.formatNumber(-0.0))
        assertEquals("12", Json.formatNumber(12.0))
        assertEquals("12.5", Json.formatNumber(12.5))
        assertEquals("-3", Json.formatNumber(-3.0))
        assertEquals("0.00001", Json.formatNumber(1.0e-5))
        assertEquals("1000000000000000", Json.formatNumber(1.0e15))
        assertEquals("100000000000000000000", Json.formatNumber(1.0e20))
        assertEquals("0.25", Json.formatNumber(0.1 + 0.15))
    }

    @Test
    fun `non finite numbers are rejected everywhere`() {
        try {
            Json.write(jsonObject("x" to Double.NaN))
            fail()
        } catch (e: JsonException) {
            // expected
        }
        try {
            Json.formatNumber(Double.NEGATIVE_INFINITY)
            fail()
        } catch (e: JsonException) {
            // expected
        }
        try {
            Json.round(Float.POSITIVE_INFINITY.toDouble(), 3)
            fail()
        } catch (e: JsonException) {
            // expected
        }
        for (bad in listOf("NaN", "Infinity", "-Infinity", "1e999", "-1e400", "tru", "{\"a\":undefined}", "1,2")) {
            try {
                Json.parse(bad)
                fail("should reject '$bad'")
            } catch (e: JsonException) {
                // expected
            }
        }
    }

    @Test
    fun `writing escapes control characters and quotes`() {
        assertEquals(
            // "n":null 被丢弃：可选字段缺省时不出现。
            """{"s":"a\"b\\c\n\r\t\b\u0001你好","t":true,"list":[1,2.5,"x","a,b"],"e":[],"{}":1}""",
            Json.write(
                jsonObject(
                    "s" to "a\"b\\c\n\r\t\b\u0001你好",
                    "n" to null,
                    "t" to true,
                    "list" to listOf(1, 2.5, "x", "a,b"),
                    "e" to emptyList<Any>(),
                    "{}" to 1,
                ),
            ),
        )
    }

    @Test
    fun `jsonObject drops null values so optional fields stay absent`() {
        assertEquals("""{"type":"x"}""", Json.write(jsonObject("type" to "x", "count" to null, "mods" to null)))
        assertEquals("""{"type":"x","count":0,"flag":false}""", Json.write(jsonObject("type" to "x", "count" to 0, "flag" to false)))
    }

    @Test
    fun `round keeps the requested number of decimals`() {
        assertEquals(0.123, Json.round(0.123456, 3), 0.0)
        assertEquals(0.124, Json.round(0.1235, 3), 0.0)
        assertEquals(-4.5, Json.round(-4.5004, 3), 0.0)
        assertEquals(0.0, Json.round(0.0001, 3), 0.0)
    }

    @Test
    fun `opt helpers tolerate wrong types`() {
        val m = Json.parseObject(
            """{"s":"x","n":7,"f":2.5,"b":false,"o":{"a":1},"arr":[{"i":1},"skip",5],"strs":["a",1,"b"],"num":1.9}""",
        )
        assertEquals("x", m.optString("s"))
        assertNull(m.optString("n"))
        assertNull(m.optString("missing"))
        assertEquals(7L, m.optLong("n"))
        assertEquals(1L, m.optLong("num"))
        assertNull(m.optLong("s"))
        assertEquals(7, m.optInt("n"))
        assertNull(m.optInt("s"))
        assertEquals(2.5, m.optDouble("f")!!, 0.0)
        assertEquals(7.0, m.optDouble("n")!!, 0.0)
        assertEquals(false, m.optBoolean("b"))
        assertNull(m.optBoolean("s"))
        assertEquals(mapOf("a" to 1L), m.optObject("o"))
        assertNull(m.optObject("s"))
        assertEquals(listOf(mapOf("i" to 1L)), m.optObjectList("arr"))
        assertEquals(listOf("a", "b"), m.optStringList("strs"))
        assertNull(m.optStringList("missing"))
    }
}
