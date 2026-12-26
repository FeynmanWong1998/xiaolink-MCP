package io.agentbridge.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonTest {

    @Test
    fun nestedRoundTrip() {
        val source = """
            {
              "name": "glasses",
              "n": 7,
              "ratio": 1.5e3,
              "ok": true,
              "none": null,
              "tags": ["a", "b", {"deep": [1, 2, {"x": "中文"}]}],
              "emptyObj": {},
              "emptyArr": []
            }
        """.trimIndent()

        val parsed = Json.parse(source) as Json.Obj
        val written = Json.write(parsed)

        assertEquals(written, Json.write(Json.parse(written)))
        assertEquals(parsed, Json.parse(written))

        assertEquals("glasses", parsed.str("name"))
        assertEquals("7", parsed.num("n"))
        assertEquals("1.5e3", parsed.num("ratio"))
        assertEquals(true, parsed.bool("ok"))
        assertSame(Json.Null, parsed["none"])
        assertEquals(3, parsed.arr("tags")!!.items.size)

        val tags = parsed.arr("tags")!!
        assertEquals("a", (tags.items[0] as Json.Str).value)
        val deep = (tags.items[2] as Json.Obj).arr("deep")!!
        assertEquals("中文", (deep.items[2] as Json.Obj).str("x"))
        assertTrue(parsed.obj("emptyObj")!!.entries.isEmpty())
        assertTrue(parsed.arr("emptyArr")!!.items.isEmpty())

        val encoded = Json.write(parsed)
        assertTrue(encoded.startsWith("{\"name\":\"glasses\""))
        assertTrue(encoded.contains("\"x\":\"中文\""))
        assertTrue(encoded.contains("\"none\":null"))
        assertEquals(1, Regex("\"中文\"").findAll(encoded).count())
    }

    @Test
    fun stringEscapesRoundTrip() {
        val text = "line1\nquote=\"back\\slash\u00e9 中文\ttab\rcr\u000Cend"
        val json = Json.write(Json.Str(text))

        // \n, \" and \\ are escaped; non-ASCII (é, 中文) stays literal; \f is written as \f.
        assertEquals(
            "\"line1\\nquote=\\\"back\\\\slash\u00e9 中文\\ttab\\rcr\\fend\"",
            json,
        )
        assertEquals(Json.Str(text), Json.parse(json))
    }

    @Test
    fun stringEscapesParse() {
        val parsed = Json.parse("\"caf\\u00e9 \\u4e2d\\u6587 \\\"q\\\" \\\\ \\n \\t \\r \\b \\/\"") as Json.Str
        assertEquals("café 中文 \"q\" \\ \n \t \r \b /", parsed.value)

        // Surrogate pairs pass through as two chars.
        val emoji = Json.parse("\"\\ud83d\\ude00\"") as Json.Str
        assertEquals("\uD83D\uDE00", emoji.value)
        assertEquals("😀", emoji.value)

        // A literal \f escape decodes to U+000C and round-trips back to "\f".
        assertEquals(Json.Str("\u000C"), Json.parse("\"\\f\""))
        assertEquals("\"\\f\"", Json.write(Json.Str("\u000C")))
    }

    @Test
    fun rawFormFeedControlCharIsRejected() {
        // A raw U+000C inside a JSON string is a control character and must be refused.
        assertJsonFails("\"a\u000Cb\"")
        // The escape sequence form is the only valid spelling.
        assertEquals(Json.Str("a\u000Cb"), Json.parse("\"a\\u000Cb\""))
        assertEquals(Json.Str("a\u000Cb"), Json.parse("\"a\\fb\""))
    }

    @Test
    fun numberRawFidelity() {
        assertEquals("7", Json.write(Json.parse("7")))
        assertEquals("1.5e3", Json.write(Json.parse("1.5e3")))
        assertEquals("1.50", Json.write(Json.parse("1.50")))
        assertEquals("-0.25E-2", Json.write(Json.parse("-0.25E-2")))
        assertEquals("0", Json.write(Json.parse("0")))

        assertEquals(7L, (Json.parse("7") as Json.Num).toLong())
        assertEquals(1500.0, (Json.parse("1.5e3") as Json.Num).toDouble(), 0.0)
        assertTrue((Json.parse("7") as Json.Num).isIntegral)
        assertTrue((Json.parse("-12") as Json.Num).isIntegral)
        assertFalse((Json.parse("1.5e3") as Json.Num).isIntegral)
        assertFalse((Json.parse("1.0") as Json.Num).isIntegral)

        // Raw tokens survive a full object round trip (JSON-RPC id echo relies on this).
        val src = "{\"id\":7,\"v\":1.5e3}"
        assertEquals(src, Json.write(Json.parse(src)))
        assertEquals("7", (Json.parse(src) as Json.Obj).num("id"))
        assertEquals("1.5e3", (Json.parse(src) as Json.Obj).num("v"))
    }

    @Test
    fun errorPathsThrowJsonException() {
        // Trailing data after a complete value.
        assertJsonFails("{} trailing")
        assertJsonFails("[1,2]x")
        assertJsonFails("7 7")
        assertJsonFails("{\"a\":1}}")

        // Bad string escapes.
        assertJsonFails("\"\\q\"")
        assertJsonFails("\"\\u12\"")
        assertJsonFails("\"\\u12ZZ\"")
        assertJsonFails("\"dangling\\")

        // Unterminated strings / containers.
        assertJsonFails("\"unterminated")
        assertJsonFails("")
        assertJsonFails("{")
        assertJsonFails("[1,")
        assertJsonFails("{\"a\":1")

        // Malformed structure.
        assertJsonFails("{\"a\":}")
        assertJsonFails("{\"a\" 1}")
        assertJsonFails("{a:1}")
        assertJsonFails("}")

        // Bad literals / numbers.
        assertJsonFails("tru")
        assertJsonFails("nul")
        assertJsonFails("falsex")
        assertJsonFails("-")
        assertJsonFails("1.")
        assertJsonFails("1e")
        assertJsonFails("1e+")
        assertJsonFails("+1")
        assertJsonFails(".5")
    }

    @Test
    fun helpersAndAccessors() {
        val obj = Json.of(mapOf("a" to Json.Num("1"), "b" to null, "c" to Json.Str("x")))
        assertEquals(setOf("a", "c"), obj.entries.keys)
        assertTrue(obj.has("a"))
        assertFalse(obj.has("b"))
        assertEquals(null, obj.str("a"))
        assertEquals(null, obj.obj("missing"))
        assertEquals(null, obj.arr("missing"))
        assertEquals(null, obj.bool("missing"))

        val arr = Json.arrOf(Json.Num("1"), Json.Num("2"))
        assertEquals("[1,2]", Json.write(arr))
        assertEquals("[]", Json.write(Json.Arr()))
        assertEquals("{}", Json.write(Json.Obj()))
        assertEquals("null", Json.write(Json.Null))
        assertEquals("true", Json.write(Json.Bool(true)))
        assertEquals("false", Json.write(Json.Bool(false)))
    }

    private fun assertJsonFails(text: String) {
        try {
            val value = Json.parse(text)
            fail("Expected JsonException for <$text>, got <$value>")
        } catch (e: Json.JsonException) {
            // expected
        }
    }
}
