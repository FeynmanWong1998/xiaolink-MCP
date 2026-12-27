package io.agentbridge.mcp

/**
 * Minimal JSON model, parser and writer. Zero dependencies so the module runs on
 * both plain JVM and Android.
 *
 * Numbers keep their raw source text ([Num.raw]) so JSON-RPC ids echo back
 * byte-identical (a caller that sends `"id": 7` gets `7`, not `7.0`).
 */
sealed interface Json {

    data class Obj(val entries: LinkedHashMap<String, Json> = LinkedHashMap()) : Json {
        operator fun get(key: String): Json? = entries[key]
        fun str(key: String): String? = (entries[key] as? Str)?.value
        fun num(key: String): String? = (entries[key] as? Num)?.raw
        fun obj(key: String): Obj? = entries[key] as? Obj
        fun arr(key: String): Arr? = entries[key] as? Arr
        fun bool(key: String): Boolean? = (entries[key] as? Bool)?.value
        fun has(key: String): Boolean = entries.containsKey(key)
    }

    data class Arr(val items: MutableList<Json> = mutableListOf()) : Json

    data class Str(val value: String) : Json

    data class Num(val raw: String) : Json {
        fun toLong(): Long = raw.toLongOrNull() ?: raw.toDouble().toLong()
        fun toDouble(): Double = raw.toDouble()
        val isIntegral: Boolean get() = raw.none { it == '.' || it == 'e' || it == 'E' }
    }

    data class Bool(val value: Boolean) : Json

    object Null : Json

    class JsonException(message: String) : Exception(message)

    companion object {
        fun of(map: Map<String, Json?>): Obj = Obj(LinkedHashMap<String, Json>().apply {
            map.forEach { (k, v) -> if (v != null) put(k, v) }
        })

        fun arrOf(vararg items: Json): Arr = Arr(items.toMutableList())

        /** Parses [text]; throws [JsonException] on malformed input. */
        fun parse(text: String): Json {
            val p = Parser(text)
            p.skipWs()
            val v = p.parseValue()
            p.skipWs()
            if (!p.atEnd()) throw JsonException("Trailing data at ${p.pos}")
            return v
        }

        fun write(v: Json): String = StringBuilder(64).also { writeTo(v, it) }.toString()

        private fun writeTo(v: Json, sb: StringBuilder) {
            when (v) {
                is Null -> sb.append("null")
                is Bool -> sb.append(if (v.value) "true" else "false")
                is Num -> sb.append(v.raw) // raw text; builder is responsible for validity
                is Str -> writeString(v.value, sb)
                is Arr -> {
                    sb.append('[')
                    v.items.forEachIndexed { i, item ->
                        if (i > 0) sb.append(',')
                        writeTo(item, sb)
                    }
                    sb.append(']')
                }
                is Obj -> {
                    sb.append('{')
                    var first = true
                    for ((k, item) in v.entries) {
                        if (!first) sb.append(',')
                        first = false
                        writeString(k, sb)
                        sb.append(':')
                        writeTo(item, sb)
                    }
                    sb.append('}')
                }
            }
        }

        private fun writeString(s: String, sb: StringBuilder) {
            sb.append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
                }
            }
            sb.append('"')
        }
    }

    private class Parser(private val s: String) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) pos++
        }

        fun parseValue(): Json {
            if (atEnd()) throw JsonException("Unexpected end of input")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> Str(parseString())
                't' -> parseKeyword("true", Bool(true))
                'f' -> parseKeyword("false", Bool(false))
                'n' -> parseKeyword("null", Null)
                else -> parseNumber()
            }
        }

        private fun parseKeyword(word: String, value: Json): Json {
            if (s.length - pos < word.length || !s.startsWith(word, pos)) throw JsonException("Bad literal at $pos")
            pos += word.length
            return value
        }

        private fun parseObject(): Obj {
            expect('{')
            val out = Obj()
            skipWs()
            if (peek() == '}') { pos++; return out }
            while (true) {
                skipWs()
                if (peek() != '"') throw JsonException("Expected object key at $pos")
                val key = parseString()
                skipWs()
                expect(':')
                skipWs()
                out.entries[key] = parseValue()
                skipWs()
                if (peek() == ',') { pos++; continue }
                if (peek() == '}') { pos++; return out }
                throw JsonException("Expected ',' or '}' at $pos")
            }
        }

        private fun parseArray(): Arr {
            expect('[')
            val out = Arr()
            skipWs()
            if (peek() == ']') { pos++; return out }
            while (true) {
                skipWs()
                out.items.add(parseValue())
                skipWs()
                if (peek() == ',') { pos++; continue }
                if (peek() == ']') { pos++; return out }
                throw JsonException("Expected ',' or ']' at $pos")
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonException("Unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw JsonException("Unterminated escape")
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
                                if (s.length - pos < 4) throw JsonException("Bad \\u escape")
                                val hex = s.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)?.takeIf { it in 0..0xFFFF }
                                    ?: throw JsonException("Bad \\u escape: $hex")
                                pos += 4
                                sb.append(code.toChar()) // surrogate halves pass through in pairs
                            }
                            else -> throw JsonException("Bad escape \\$e")
                        }
                    }
                    c.code < 0x20 -> throw JsonException("Raw control char in string")
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): Num {
            val start = pos
            if (peek() == '-') pos++
            if (atEnd() || s[pos] !in '0'..'9') throw JsonException("Bad number at $start")
            while (!atEnd() && s[pos] in '0'..'9') pos++
            if (!atEnd() && s[pos] == '.') {
                pos++
                if (atEnd() || s[pos] !in '0'..'9') throw JsonException("Bad fraction at $pos")
                while (!atEnd() && s[pos] in '0'..'9') pos++
            }
            if (!atEnd() && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (!atEnd() && (s[pos] == '+' || s[pos] == '-')) pos++
                if (atEnd() || s[pos] !in '0'..'9') throw JsonException("Bad exponent at $pos")
                while (!atEnd() && s[pos] in '0'..'9') pos++
            }
            return Num(s.substring(start, pos))
        }

        private fun peek(): Char {
            if (atEnd()) throw JsonException("Unexpected end")
            return s[pos]
        }

        private fun expect(c: Char) {
            if (peek() != c) throw JsonException("Expected '$c' at $pos")
            pos++
        }
    }
}
