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

    /**
     * Object node. Treat [entries] as immutable after construction:
     * mutating it into a cycle makes data-class equals/hashCode
     * overflow the stack (stringify/toPlain are depth/cycle-capped,
     * equality is not).
     */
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

    /**
     * [raw] is the exact source text, e.g. "1e3" or a 19-digit id.
     * Validated against the JSON number grammar at construction: an
     * unvalidated raw was an injection footgun (Num("1,\"x\":2")
     * stringified straight out of its value).
     */
    data class Num(val raw: String) : JsonValue() {
        init {
            require(isValidJsonNumber(raw)) { "Invalid JSON number" }
        }

        /** May be infinite for huge exponents ("1e999"); see [toPlain]. */
        val doubleValue: Double get() = raw.toDoubleOrNull() ?: 0.0

        /**
         * Saturates at [Long.MIN_VALUE]/[Long.MAX_VALUE], never
         * wraps. Fractional values truncate toward zero
         * ("1.9" -> 1, "-1.9" -> -1).
         */
        val longValue: Long
            get() = raw.toLongOrNull()
                ?: doubleValue.coerceIn(
                    Long.MIN_VALUE.toDouble(), Long.MAX_VALUE.toDouble(),
                ).toLong()

        /** Saturates at [Int.MIN_VALUE]/[Int.MAX_VALUE], never wraps. */
        val intValue: Int
            get() = longValue.coerceIn(
                Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(),
            ).toInt()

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

    /**
     * Converts to plain Kotlin values (Map/List/String/Double/Boolean/null).
     * A number too large for Double ("1e999") becomes null rather than
     * Infinity (plain values must re-stringify as valid JSON); the raw
     * tree keeps it losslessly. Depth-capped like the parser: a cyclic
     * tree (reachable by mutating [Obj.entries]) throws
     * [IllegalArgumentException] instead of overflowing the stack.
     */
    fun toPlain(): Any? = toPlain(0)

    internal fun toPlain(depth: Int): Any? {
        // Container depth cap, aligned across parser/tree/plain
        // shapes (audit L8): MAX_DEPTH nested containers pass, the
        // (MAX_DEPTH+1)-th is rejected; scalars never count.
        if (this is Obj || this is Arr) {
            require(depth < Json.MAX_DEPTH) { "JSON nested too deeply" }
        }
        return when (this) {
            is Obj -> {
                val result = LinkedHashMap<String, Any?>()
                for ((k, v) in entries) result[k] = v.toPlain(depth + 1)
                result
            }
            is Arr -> items.map { it.toPlain(depth + 1) }
            is Str -> value
            is Num -> doubleValue.takeIf { it.isFinite() }
            is Bool -> value
            is Null -> null
        }
    }

    override fun toString(): String = Json.stringify(this)
}

/** Thrown by [Json.parse] on malformed input; [position] is a char offset. */
class JsonParseException(message: String, val position: Int) :
    Exception("$message (at $position)")

/** Linear scan of the JSON number grammar; no regex, any length. */
internal fun isValidJsonNumber(raw: String): Boolean {
    var i = 0
    val n = raw.length
    if (i < n && raw[i] == '-') i++
    if (i >= n) return false
    when {
        raw[i] == '0' -> i++
        raw[i] in '1'..'9' -> while (i < n && raw[i] in '0'..'9') i++
        else -> return false
    }
    if (i < n && raw[i] == '.') {
        i++
        if (i >= n || raw[i] !in '0'..'9') return false
        while (i < n && raw[i] in '0'..'9') i++
    }
    if (i < n && (raw[i] == 'e' || raw[i] == 'E')) {
        i++
        if (i < n && (raw[i] == '+' || raw[i] == '-')) i++
        if (i >= n || raw[i] !in '0'..'9') return false
        while (i < n && raw[i] in '0'..'9') i++
    }
    return i == n
}

object Json {

    internal const val MAX_DEPTH = 256

    /** [parseOrNull] refuses inputs longer than this (OOM guard). */
    internal const val MAX_PARSE_CHARS = 4 * 1024 * 1024

    /**
     * Parses [text] into a [JsonValue] tree. Throws
     * [JsonParseException] on malformed input and on inputs over
     * [MAX_PARSE_CHARS] — the cap lives here, not only in
     * [parseOrNull], so a future caller feeding [parse] a stored
     * file cannot reopen the OOM the cap exists to prevent.
     */
    fun parse(text: String): JsonValue {
        if (text.length > MAX_PARSE_CHARS) {
            throw JsonParseException(
                "JSON input too large (${text.length} chars, " +
                    "max $MAX_PARSE_CHARS)",
                MAX_PARSE_CHARS,
            )
        }
        return Parser(text).parseDocument()
    }

    /**
     * Like [parse] but returns null instead of throwing. Inputs over
     * [MAX_PARSE_CHARS] also return null: a corrupt/huge stored file
     * must not OOM the phone. Note the tree form distinguishes a valid
     * JSON `null` ([JsonValue.Null]) from malformed input (null here);
     * [parsePlain] cannot.
     */
    fun parseOrNull(text: String?): JsonValue? {
        if (text.isNullOrBlank() || text.length > MAX_PARSE_CHARS) return null
        return try {
            parse(text)
        } catch (e: JsonParseException) {
            null
        }
    }

    /**
     * Parses into plain Kotlin values; null on malformed input AND for
     * a valid JSON `null` — use [parseOrNull] when the two differ.
     */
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
        writeValue(
            sb, value, 0,
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap()),
        )
        return sb.toString()
    }

    /**
     * Builds a JSON object from pairs; values may be plain or
     * [JsonValue]. Duplicate keys are rejected, like stringify/
     * fromPlain (audit L4): silently collapsing them hid caller bugs.
     */
    fun obj(vararg pairs: Pair<String, Any?>): JsonValue.Obj {
        val map = LinkedHashMap<String, JsonValue>()
        for ((key, value) in pairs) {
            require(!map.containsKey(key)) {
                "Duplicate JSON object key: $key"
            }
            // Depth 1: the object being built is itself a container,
            // so a MAX_DEPTH-deep value must fail HERE, not build a
            // MAX_DEPTH+1 tree that only stringify/toPlain reject.
            map[key] = fromPlain(
                value, 1,
                java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap(),
                ),
            )
        }
        return JsonValue.Obj(map)
    }

    /** Builds a JSON array; values may be plain or [JsonValue]. */
    fun arr(vararg values: Any?): JsonValue.Arr =
        JsonValue.Arr(values.map {
            fromPlain(
                it, 1,
                java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap(),
                ),
            )
        })

    /**
     * Converts plain Kotlin values into a [JsonValue] tree.
     * Depth-capped and cycle-checked: a self-referencing map/list or
     * nesting past [MAX_DEPTH] throws [IllegalArgumentException]
     * instead of [StackOverflowError]. Primitive arrays convert
     * element-wise; a null map key is rejected (it used to become the
     * string "null").
     */
    fun fromPlain(value: Any?): JsonValue =
        fromPlain(value, 0, java.util.Collections.newSetFromMap(java.util.IdentityHashMap()))

    private fun fromPlain(value: Any?, depth: Int, path: MutableSet<Any>): JsonValue {
        // Primitive arrays are containers too (audit L4): without
        // them here a primitive array at the boundary sat one level
        // deeper than the aligned cap.
        if (value is Map<*, *> || value is Iterable<*> ||
            value is Sequence<*> ||
            value is Array<*> || value is IntArray || value is LongArray ||
            value is DoubleArray || value is FloatArray ||
            value is BooleanArray || value is ByteArray ||
            value is ShortArray || value is CharArray
        ) {
            require(depth < MAX_DEPTH) { "JSON nested too deeply" }
        }
        return when (value) {
            null -> JsonValue.Null
            // A nested tree is validated, not passed through unchecked
            // (audit L4): depth/cycle surface here, not at stringify.
            is JsonValue -> value.also { validateTree(it, depth, path) }
            is String -> JsonValue.Str(value)
            is Boolean -> JsonValue.Bool(value)
            is Number -> numberValue(value)
            is Map<*, *> -> withPath(value, path) {
                JsonValue.Obj(
                    LinkedHashMap<String, JsonValue>().apply {
                        for ((k, v) in value) {
                            require(k != null) { "JSON object key must not be null" }
                            val key = k.toString()
                            // 1 and "1" must not silently collapse
                            // (audit L8); stringify rejects them too.
                            require(!containsKey(key)) {
                                "Duplicate JSON object key after conversion: $key"
                            }
                            put(key, fromPlain(v, depth + 1, path))
                        }
                    },
                )
            }
            is Iterable<*> -> withPath(value, path) {
                JsonValue.Arr(value.map { fromPlain(it, depth + 1, path) })
            }
            // A Sequence is a container, not an unknown type: it
            // used to fall through to toString() and serialise as
            // its identity string instead of its elements.
            is Sequence<*> -> withPath(value, path) {
                JsonValue.Arr(
                    value.map { fromPlain(it, depth + 1, path) }.toList(),
                )
            }
            is Array<*> -> withPath(value, path) {
                JsonValue.Arr(value.map { fromPlain(it, depth + 1, path) })
            }
            is IntArray -> JsonValue.Arr(value.map { JsonValue.Num(it.toString()) })
            is LongArray -> JsonValue.Arr(value.map { JsonValue.Num(it.toString()) })
            is DoubleArray -> JsonValue.Arr(value.map { numberValue(it) })
            is FloatArray -> JsonValue.Arr(value.map { numberValue(it) })
            is BooleanArray -> JsonValue.Arr(value.map { JsonValue.Bool(it) })
            is ByteArray -> JsonValue.Arr(value.map { JsonValue.Num(it.toString()) })
            is ShortArray -> JsonValue.Arr(value.map { JsonValue.Num(it.toString()) })
            is CharArray -> JsonValue.Arr(value.map { JsonValue.Str(it.toString()) })
            else -> JsonValue.Str(value.toString())
        }
    }

    /** Depth/cycle check for a [JsonValue] handed to [fromPlain]. */
    private fun validateTree(value: JsonValue, depth: Int, path: MutableSet<Any>) {
        when (value) {
            is JsonValue.Obj -> {
                require(depth < MAX_DEPTH) { "JSON nested too deeply" }
                withPath(value, path) {
                    for (child in value.entries.values) {
                        validateTree(child, depth + 1, path)
                    }
                }
            }
            is JsonValue.Arr -> {
                require(depth < MAX_DEPTH) { "JSON nested too deeply" }
                withPath(value, path) {
                    for (child in value.items) {
                        validateTree(child, depth + 1, path)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun <T> withPath(value: Any, path: MutableSet<Any>, block: () -> T): T {
        require(path.add(value)) { "Cyclic value cannot be serialised as JSON" }
        try {
            return block()
        } finally {
            path.remove(value)
        }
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

    private fun writeValue(
        sb: StringBuilder,
        value: Any?,
        depth: Int,
        path: MutableSet<Any>,
    ) {
        if (value is Map<*, *> || value is Iterable<*> ||
            value is Sequence<*> ||
            value is Array<*> || value is IntArray || value is LongArray ||
            value is DoubleArray || value is FloatArray ||
            value is BooleanArray || value is ByteArray ||
            value is ShortArray || value is CharArray
        ) {
            require(depth < MAX_DEPTH) { "JSON nested too deeply" }
        }
        when (value) {
            null -> sb.append("null")
            is JsonValue -> writeJsonValue(sb, value, depth, path)
            is String -> {
                sb.append('"')
                writeEscaped(sb, value)
                sb.append('"')
            }
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> writeJsonValue(sb, numberValue(value), depth, path)
            is Map<*, *> -> withPath(value, path) {
                sb.append('{')
                var first = true
                val seenKeys = HashSet<String>()
                for ((k, v) in value) {
                    require(k != null) { "JSON object key must not be null" }
                    val key = k.toString()
                    // Duplicate keys in output are invalid-ish JSON
                    // every parser reads differently (audit L8).
                    require(seenKeys.add(key)) {
                        "Duplicate JSON object key after conversion: $key"
                    }
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"')
                    writeEscaped(sb, key)
                    sb.append("\":")
                    writeValue(sb, v, depth + 1, path)
                }
                sb.append('}')
            }
            is Iterable<*> -> withPath(value, path) {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item, depth + 1, path)
                }
                sb.append(']')
            }
            is Sequence<*> -> withPath(value, path) {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item, depth + 1, path)
                }
                sb.append(']')
            }
            // withPath on the array itself: asList() minted a fresh
            // list per level, defeating the cycle check and reporting
            // self-referencing arrays as "nested too deeply" (L8).
            is Array<*> -> withPath(value, path) {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item, depth + 1, path)
                }
                sb.append(']')
            }
            // Primitive arrays: element-wise, never the identity hash
            // ("[I@3b9a45b3") their toString() would produce.
            is IntArray -> writeValue(sb, value.toList(), depth, path)
            is LongArray -> writeValue(sb, value.toList(), depth, path)
            is DoubleArray -> writeValue(sb, value.toList(), depth, path)
            is FloatArray -> writeValue(sb, value.toList(), depth, path)
            is BooleanArray -> writeValue(sb, value.toList(), depth, path)
            is ByteArray -> writeValue(sb, value.toList(), depth, path)
            is ShortArray -> writeValue(sb, value.toList(), depth, path)
            is CharArray -> writeValue(sb, value.map { it.toString() }, depth, path)
            else -> writeValue(sb, value.toString(), depth, path)
        }
    }

    private fun writeJsonValue(
        sb: StringBuilder,
        value: JsonValue,
        depth: Int,
        path: MutableSet<Any>,
    ) {
        if (value is JsonValue.Obj || value is JsonValue.Arr) {
            require(depth < MAX_DEPTH) { "JSON nested too deeply" }
        }
        when (value) {
            is JsonValue.Obj -> withPath(value, path) {
                sb.append('{')
                var first = true
                for ((k, v) in value.entries) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"')
                    writeEscaped(sb, k)
                    sb.append("\":")
                    writeJsonValue(sb, v, depth + 1, path)
                }
                sb.append('}')
            }
            is JsonValue.Arr -> withPath(value, path) {
                sb.append('[')
                var first = true
                for (item in value.items) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonValue(sb, item, depth + 1, path)
                }
                sb.append(']')
            }
            is JsonValue.Str -> {
                sb.append('"')
                writeEscaped(sb, value.value)
                sb.append('"')
            }
            // Raw is grammar-validated at Num construction.
            is JsonValue.Num -> sb.append(value.raw)
            is JsonValue.Bool -> sb.append(if (value.value) "true" else "false")
            is JsonValue.Null -> sb.append("null")
        }
    }

    private fun writeEscaped(sb: StringBuilder, text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                // Valid JSON raw, but breaks JS embedding if inlined.
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> when {
                    c < ' ' -> {
                        sb.append("\\u")
                        sb.append(c.code.toString(16).padStart(4, '0'))
                    }
                    // Unpaired surrogates corrupt on UTF-8 encode
                    // (silent '?' replacement); emit U+FFFD instead.
                    c.isHighSurrogate() -> {
                        val next = text.getOrNull(i + 1)
                        if (next != null && next.isLowSurrogate()) {
                            sb.append(c).append(next)
                            i++
                        } else {
                            sb.append('\uFFFD')
                        }
                    }
                    c.isLowSurrogate() -> sb.append('\uFFFD')
                    else -> sb.append(c)
                }
            }
            i++
        }
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseDocument(): JsonValue {
            // One leading BOM (some servers/files prepend it) is not
            // part of the document.
            if (pos < text.length && text[pos] == '\uFEFF') pos++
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
            // Container cap aligned with stringify/fromPlain (L8):
            // checked where a container opens, below.
            skipWhitespace()
            return when (val c = peek()) {
                '{' -> {
                    if (depth >= MAX_DEPTH) fail("JSON nested too deeply")
                    parseObject(depth)
                }
                '[' -> {
                    if (depth >= MAX_DEPTH) fail("JSON nested too deeply")
                    parseArray(depth)
                }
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
                        when {
                            // Raw lone surrogates sanitise like the
                            // \u escape form (audit L8), so parse ->
                            // stringify round-trips are identity.
                            c.isHighSurrogate() -> {
                                val next = text.getOrNull(pos)
                                if (next != null && next.isLowSurrogate()) {
                                    sb.append(c).append(next)
                                    pos++
                                } else {
                                    sb.append('\uFFFD')
                                }
                            }
                            c.isLowSurrogate() -> sb.append('\uFFFD')
                            else -> sb.append(c)
                        }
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
            // Lone surrogate (high without low, or a bare low): keep
            // the string UTF-8-encodable instead of corrupting later.
            if (first in 0xD800..0xDFFF) return "\uFFFD"
            return first.toChar().toString()
        }

        private fun readHex4(): Int {
            if (pos + 4 > text.length) fail("Truncated \\u escape")
            var value = 0
            repeat(4) {
                // ASCII hex only: digitToIntOrNull also accepts
                // non-ASCII digits (e.g. Arabic-Indic), which no
                // other JSON parser accepts (audit L8, verified).
                val digit = when (val ch = text[pos++]) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> fail("Invalid hex digit in \\u escape")
                }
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
    // Non-finite is "no value" like NaN in long()/int() below: plain
    // JSON values cannot hold Infinity, so handing it back only
    // deferred the surprise to a later stringify-as-null.
    (this[key] as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: default

fun Map<String, Any?>.long(key: String, default: Long = 0L): Long =
    (this[key] as? Number)?.let { number ->
        // Integral fast path (audit L4): routing a Long through
        // Double loses precision above 2^53 (values handed in from
        // non-core parsers can be real Longs).
        when (number) {
            is Long, is Int, is Short, is Byte -> number.toLong()
            else -> {
                val d = number.toDouble()
                // NaN is "no value", not 0: caller's default (L8).
                if (d.isNaN()) {
                    default
                } else {
                    d.coerceIn(
                        Long.MIN_VALUE.toDouble(),
                        Long.MAX_VALUE.toDouble(),
                    ).toLong()
                }
            }
        }
    } ?: default

fun Map<String, Any?>.int(key: String, default: Int = 0): Int =
    (this[key] as? Number)?.let { number ->
        when (number) {
            is Int, is Short, is Byte -> number.toInt()
            is Long -> number.coerceIn(
                Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(),
            ).toInt()
            else -> {
                val d = number.toDouble()
                if (d.isNaN()) {
                    default
                } else {
                    d.coerceIn(
                        Int.MIN_VALUE.toDouble(),
                        Int.MAX_VALUE.toDouble(),
                    ).toInt()
                }
            }
        }
    } ?: default

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.objMap(key: String): Map<String, Any?>? =
    // Validate the keys, not just the map shape: an unchecked cast
    // of a Map<Int, *> handed callers a Map<String, Any?> whose
    // first key read threw ClassCastException far from here.
    (this[key] as? Map<*, *>)
        ?.takeIf { map -> map.keys.all { it is String } }
        as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.arrList(key: String): List<Any?> =
    (this[key] as? List<Any?>) ?: emptyList()

fun Map<String, Any?>.stringList(key: String): List<String> =
    arrList(key).filterIsInstance<String>()
