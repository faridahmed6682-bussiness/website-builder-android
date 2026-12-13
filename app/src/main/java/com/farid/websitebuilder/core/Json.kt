package com.farid.websitebuilder.core

/**
 * Minimal JSON parse/build helpers in pure Kotlin.
 *
 * Deliberately NOT built on `org.json`: its methods are stubs on the JVM
 * unit-test classpath and throw there, which would make every parser built
 * on it untestable. This file has no Android or third-party dependencies,
 * so the exact code that runs on the phone also runs in unit tests.
 *
 * Two shapes are offered:
 *  - [JsonValue] tree ([Json.parse]) for typed, lossless access. Numbers
 *    keep their raw text, so large ids survive a round trip.
 *  - Plain Kotlin values ([Json.parsePlain] / [JsonValue.toPlain]):
 *    `Map<String, Any?>`, `List<Any?>`, `String`, `Double`, `Boolean`, null.
 *    The `Map` extension helpers at the bottom read those maps safely.
 */
sealed class JsonValue {

    data class Obj(val entries: LinkedHashMap<String, JsonValue> = linkedMapOf()) : JsonValue() {
        fun contains(key: String): Boolean = entries.containsKey(key)
        val keys: Set<String> get() = entries.keys
        val size: Int get() = entries.size
        override fun toString(): String = Json.stringify(this)
    }

    data class Arr(val items: List<JsonValue> = emptyList()) : JsonValue() {
        val size: Int get() = items.size
        override fun toString(): String = Json.stringify(this)
    }

    data class Str(val value: String) : JsonValue() {
        override fun toString(): String = Json.stringify(this)
    }

    /** [raw] is the exact source text, e.g. "1e3" or a 19-digit id. */
    data class Num(val raw: String) : JsonValue() {
        val doubleValue: Double get() = raw.toDoubleOrNull() ?: 0.0
        val longValue: Long
            get() = raw.toLongOrNull() ?: doubleValue.toLong()
        val intValue: Int get() = longValue.toInt()
        override fun toString(): String = Json.stringify(this)
    }

    data class Bool(val value: Boolean) : JsonValue() {
        override fun toString(): String = Json.stringify(this)
    }

    object Null : JsonValue()

    // -- Safe accessors (never throw; return null / the default) -----------

    fun asObject(): Obj? = this as? Obj
    fun asArray(): Arr? = this as? Arr
    fun asStringOrNull(): String? = (this as? Str)?.value
    fun asString(default: String = ""): String = asStringOrNull() ?: default
    fun asBooleanOrNull(): Boolean? = (this as? Bool)?.value
    fun asBoolean(default: Boolean = false): Boolean = asBooleanOrNull() ?: default
    fun asDoubleOrNull(): Double? = (this as? Num)?.doubleValue
    fun asDouble(default: Double = 0.0): Double = asDoubleOrNull() ?: default
    fun asLongOrNull(): Long? = (this as? Num)?.longValue
    fun asLong(default: Long = 0L): Long = asLongOrNull() ?: default
    fun asIntOrNull(): Int? = (this as? Num)?.intValue
    fun asInt(default: Int = 0): Int = asIntOrNull() ?: default
    val isNull: Boolean get() = this is Null

    /** Field access on objects; null for non-objects or missing keys. */
    operator fun get(key: String): JsonValue? = (this as? Obj)?.entries?.get(key)

    /** Index access on arrays; null for non-arrays or out of range. */
    operator fun get(index: Int): JsonValue? = (this as? Arr)?.items?.getOrNull(index)

    fun optString(key: String, default: String = ""): String =
        get(key)?.asStringOrNull() ?: default

    fun optBoolean(key: String, default: Boolean = false): Boolean =
        get(key)?.asBooleanOrNull() ?: default

    fun optInt(key: String, default: Int = 0): Int =
        get(key)?.asIntOrNull() ?: default

    fun optLong(key: String, default: Long = 0L): Long =
        get(key)?.asLongOrNull() ?: default

    fun optDouble(key: String, default: Double = 0.0): Double =
        get(key)?.asDoubleOrNull() ?: default

    /** Converts to plain Kotlin values (Map/List/String/Double/Boolean/null). */
    fun toPlain(): Any? = when (this) {
        is Obj -> {
            val result = LinkedHashMap<String, Any?>()
            for ((k, v) in entries) result[k] = v.toPlain()
            result
        }
        is Arr -> items.map { it.toPlain() }
        is Str -> value
        is Num -> doubleValue
        is Bool -> value
        is Null -> null
    }

    override fun toString(): String = Json.stringify(this)
}

/** Thrown by [Json.parse] on malformed input; [position] is a char offset. */
class JsonParseException(message: String, val position: Int) :
    Exception("$message (at $position)")

object Json {

    private const val MAX_DEPTH = 256

    /** Parses [text] into a [JsonValue] tree. Throws [JsonParseException]. */
    fun parse(text: String): JsonValue = Parser(text).parseDocument()

    /** Like [parse] but returns null instead of throwing. */
    fun parseOrNull(text: String?): JsonValue? {
        if (text.isNullOrBlank()) return null
        return try {
            parse(text)
        } catch (e: JsonParseException) {
            null
        }
    }

    /** Parses into plain Kotlin values; null on malformed input. */
    fun parsePlain(text: String?): Any? = parseOrNull(text)?.toPlain()

    /** Parses a JSON object into a plain map; null if not an object / malformed. */
    @Suppress("UNCHECKED_CAST")
    fun parseObjectOrNull(text: String?): Map<String, Any?>? =
        parsePlain(text) as? Map<String, Any?>

    /**
     * Serialises [value] to JSON text. Accepts [JsonValue], `Map<*, *>`,
     * `Iterable<*>`, arrays, `String`, `Number`, `Boolean` and null.
     * Non-finite doubles/floats become `null` (JSON has no NaN/Infinity).
     * Unknown types are serialised as their `toString()` string.
     */
    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    /** Builds a JSON object from pairs; values may be plain or [JsonValue]. */
    fun obj(vararg pairs: Pair<String, Any?>): JsonValue.Obj {
        val map = LinkedHashMap<String, JsonValue>()
        for ((key, value) in pairs) map[key] = fromPlain(value)
        return JsonValue.Obj(map)
    }

    /** Builds a JSON array; values may be plain or [JsonValue]. */
    fun arr(vararg values: Any?): JsonValue.Arr =
        JsonValue.Arr(values.map { fromPlain(it) })

    /** Converts plain Kotlin values into a [JsonValue] tree. */
    fun fromPlain(value: Any?): JsonValue = when (value) {
        null -> JsonValue.Null
        is JsonValue -> value
        is String -> JsonValue.Str(value)
        is Boolean -> JsonValue.Bool(value)
        is Number -> numberValue(value)
        is Map<*, *> -> JsonValue.Obj(
            LinkedHashMap<String, JsonValue>().apply {
                for ((k, v) in value) put(k.toString(), fromPlain(v))
            },
        )
        is Iterable<*> -> JsonValue.Arr(value.map { fromPlain(it) })
        is Array<*> -> JsonValue.Arr(value.map { fromPlain(it) })
        else -> JsonValue.Str(value.toString())
    }

    /** Escapes a string for inclusion inside JSON quotes (quotes not added). */
    fun escape(text: String): String {
        val sb = StringBuilder(text.length + 8)
        writeEscaped(sb, text)
        return sb.toString()
    }

    private fun numberValue(value: Number): JsonValue = when (value) {
        is Double -> if (value.isFinite()) JsonValue.Num(value.toString()) else JsonValue.Null
        is Float -> if (value.isFinite()) JsonValue.Num(value.toString()) else JsonValue.Null
        else -> JsonValue.Num(value.toString())
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is JsonValue -> writeJsonValue(sb, value)
            is String -> {
                sb.append('"')
                writeEscaped(sb, value)
                sb.append('"')
            }
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> writeJsonValue(sb, numberValue(value))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"')
                    writeEscaped(sb, k.toString())
                    sb.append("\":")
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, value.asList())
            else -> writeValue(sb, value.toString())
        }
    }

    private fun writeJsonValue(sb: StringBuilder, value: JsonValue) {
        when (value) {
            is JsonValue.Obj -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.entries) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"')
                    writeEscaped(sb, k)
                    sb.append("\":")
                    writeJsonValue(sb, v)
                }
                sb.append('}')
            }
            is JsonValue.Arr -> {
                sb.append('[')
                var first = true
                for (item in value.items) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonValue(sb, item)
                }
                sb.append(']')
            }
            is JsonValue.Str -> {
                sb.append('"')
                writeEscaped(sb, value.value)
                sb.append('"')
            }
            is JsonValue.Num -> sb.append(value.raw)
            is JsonValue.Bool -> sb.append(if (value.value) "true" else "false")
            is JsonValue.Null -> sb.append("null")
        }
    }

    private fun writeEscaped(sb: StringBuilder, text: String) {
        for (c in text) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c < ' ') {
                        sb.append("\\u")
                        sb.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseDocument(): JsonValue {
            val value = parseValue(0)
            skipWhitespace()
            if (pos != text.length) fail("Trailing content after JSON value")
            return value
        }

        private fun fail(message: String): Nothing = throw JsonParseException(message, pos)

        private fun skipWhitespace() {
            while (pos < text.length) {
                val c = text[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        private fun peek(): Char {
            if (pos >= text.length) fail("Unexpected end of input")
            return text[pos]
        }

        private fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) fail("JSON nested too deeply")
            skipWhitespace()
            return when (val c = peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected character '$c'")
            }
        }

        private fun parseLiteral(word: String, value: JsonValue): JsonValue {
            if (!text.regionMatches(pos, word, 0, word.length)) fail("Invalid literal")
            pos += word.length
            return value
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            pos++ // '{'
            val map = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("Expected object key string")
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') fail("Expected ':' after object key")
                pos++
                map[key] = parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(map)
                    }
                    else -> fail("Expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            pos++ // '['
            val items = mutableListOf<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonValue.Arr(items)
            }
            while (true) {
                items.add(parseValue(depth + 1))
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(items)
                    }
                    else -> fail("Expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) fail("Unterminated string")
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> sb.append(parseEscape())
                    else -> {
                        if (c < ' ') fail("Unescaped control character in string")
                        sb.append(c)
                    }
                }
            }
        }

        private fun parseEscape(): String {
            if (pos >= text.length) fail("Unterminated escape")
            return when (val e = text[pos++]) {
                '"' -> "\""
                '\\' -> "\\"
                '/' -> "/"
                'b' -> "\b"
                'f' -> "\u000C"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                'u' -> parseUnicodeEscape()
                else -> fail("Invalid escape '\\$e'")
            }
        }

        private fun parseUnicodeEscape(): String {
            val first = readHex4()
            // Combine a surrogate pair when a low surrogate follows.
            if (first in 0xD800..0xDBFF &&
                pos + 1 < text.length && text[pos] == '\\' && text[pos + 1] == 'u'
            ) {
                val saved = pos
                pos += 2
                val second = readHex4()
                if (second in 0xDC00..0xDFFF) {
                    return String(charArrayOf(first.toChar(), second.toChar()))
                }
                pos = saved
            }
            return first.toChar().toString()
        }

        private fun readHex4(): Int {
            if (pos + 4 > text.length) fail("Truncated \\u escape")
            var value = 0
            repeat(4) {
                val digit = text[pos++].digitToIntOrNull(16)
                    ?: fail("Invalid hex digit in \\u escape")
                value = value * 16 + digit
            }
            return value
        }

        private fun parseNumber(): JsonValue.Num {
            val start = pos
            if (peek() == '-') pos++
            if (pos >= text.length) fail("Truncated number")
            when {
                text[pos] == '0' -> pos++
                text[pos] in '1'..'9' -> {
                    while (pos < text.length && text[pos] in '0'..'9') pos++
                }
                else -> fail("Invalid number")
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') {
                    fail("Expected digit after decimal point")
                }
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') {
                    fail("Expected digit in exponent")
                }
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            return JsonValue.Num(text.substring(start, pos))
        }
    }
}

// -- Plain-map accessors (for values from Json.parsePlain) -------------------

fun Map<String, Any?>.str(key: String, default: String = ""): String =
    (this[key] as? String) ?: default

fun Map<String, Any?>.bool(key: String, default: Boolean = false): Boolean =
    (this[key] as? Boolean) ?: default

fun Map<String, Any?>.double(key: String, default: Double = 0.0): Double =
    (this[key] as? Number)?.toDouble() ?: default

fun Map<String, Any?>.long(key: String, default: Long = 0L): Long =
    (this[key] as? Number)?.toLong() ?: default

fun Map<String, Any?>.int(key: String, default: Int = 0): Int =
    (this[key] as? Number)?.toInt() ?: default

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.objMap(key: String): Map<String, Any?>? =
    this[key] as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.arrList(key: String): List<Any?> =
    (this[key] as? List<Any?>) ?: emptyList()

fun Map<String, Any?>.stringList(key: String): List<String> =
    arrList(key).filterIsInstance<String>()
