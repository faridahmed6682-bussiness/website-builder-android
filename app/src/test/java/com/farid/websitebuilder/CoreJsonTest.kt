package com.farid.websitebuilder

import com.farid.websitebuilder.core.AgentEvent
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Attachment
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.ConnectorState
import com.farid.websitebuilder.core.ConnectorStatus
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonParseException
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.arrList
import com.farid.websitebuilder.core.bool
import com.farid.websitebuilder.core.double
import com.farid.websitebuilder.core.int
import com.farid.websitebuilder.core.long
import com.farid.websitebuilder.core.objMap
import com.farid.websitebuilder.core.str
import com.farid.websitebuilder.core.stringList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM tests for core/Json.kt and core/Models.kt.
 *
 * Neither file touches Android or org.json, so these run unchanged under
 * Gradle's unit-test task and under a plain kotlinc + JUnit4 invocation.
 */
class CoreJsonTest {

    // -- Json.parse: primitives ---------------------------------------------

    @Test
    fun parsePrimitives() {
        assertEquals(JsonValue.Str("hello"), Json.parse("\"hello\""))
        assertEquals(JsonValue.Str(""), Json.parse("\"\""))
        assertEquals(JsonValue.Bool(true), Json.parse("true"))
        assertEquals(JsonValue.Bool(false), Json.parse("false"))
        assertSame(JsonValue.Null, Json.parse("null"))
        assertEquals(JsonValue.Num("42"), Json.parse("42"))
        assertEquals(JsonValue.Num("-7"), Json.parse("-7"))
        assertEquals(JsonValue.Num("0"), Json.parse("0"))
        assertEquals(JsonValue.Num("-0.5e+10"), Json.parse("-0.5e+10"))
    }

    @Test
    fun parseIgnoresSurroundingWhitespace() {
        assertEquals(JsonValue.Num("1"), Json.parse("  \t\r\n 1 \n\t "))
        assertEquals(JsonValue.Obj(), Json.parse(" { } "))
        assertEquals(JsonValue.Arr(), Json.parse("\n[\t]\r"))
    }

    @Test
    fun parseNestedObjectAndArray() {
        val value = Json.parse(
            """{"name":"shop","tags":["a","b"],"price":12.5,"inStock":true,""" +
                """"meta":{"count":3},"missing":null}""",
        )
        val obj = value.asObject()!!
        assertEquals(6, obj.size)
        assertTrue(obj.contains("name"))
        assertFalse(obj.contains("nope"))
        assertEquals(
            setOf("name", "tags", "price", "inStock", "meta", "missing"),
            obj.keys,
        )
        assertEquals("shop", value.optString("name"))
        assertEquals(12.5, value.optDouble("price"), 0.0)
        assertTrue(value.optBoolean("inStock"))
        assertEquals(3, value["meta"]!!.optInt("count"))
        assertTrue(value["missing"]!!.isNull)
        val tags = value["tags"]!!.asArray()!!
        assertEquals(2, tags.size)
        assertEquals("a", tags.items[0].asString())
        assertEquals("b", value["tags"]!![1]!!.asString())
    }

    @Test
    fun parsePreservesKeyOrderAndLastDuplicateWins() {
        val obj = Json.parse("""{"b":1,"a":2,"b":3}""").asObject()!!
        assertEquals(listOf("b", "a"), obj.keys.toList())
        assertEquals(3, obj["b"]!!.asInt())
        assertEquals(2, obj.size)
    }

    @Test
    fun parseNestedArrays() {
        val value = Json.parse("[[1,2],[3],[]]")
        assertEquals(3, value.asArray()!!.size)
        assertEquals(2, value[0]!![1]!!.asInt())
        assertEquals(3, value[1]!![0]!!.asInt())
        assertEquals(0, value[2]!!.asArray()!!.size)
    }

    // -- Numbers -------------------------------------------------------------

    @Test
    fun numbersKeepRawTextForRoundTrip() {
        // A 19-digit id must survive exactly (it would not as a Double).
        val big = "1234567890123456789"
        val parsed = Json.parse("""{"id":$big}""")
        assertEquals(big, (parsed["id"] as JsonValue.Num).raw)
        assertEquals(big.toLong(), parsed.optLong("id"))
        assertEquals("""{"id":$big}""", Json.stringify(parsed))
        assertEquals("1e3", (Json.parse("1e3") as JsonValue.Num).raw)
        assertEquals("1E-9", (Json.parse("1E-9") as JsonValue.Num).raw)
    }

    @Test
    fun numberConversions() {
        assertEquals(1000.0, JsonValue.Num("1e3").doubleValue, 0.0)
        assertEquals(1000L, JsonValue.Num("1e3").longValue)
        assertEquals(3L, JsonValue.Num("3.9").longValue)
        assertEquals(-3, JsonValue.Num("-3.9").intValue)
        // Invalid raw is rejected at construction (injection footgun).
        assertThrowsIllegalArgument { JsonValue.Num("not-a-number") }
        assertThrowsIllegalArgument { JsonValue.Num("") }
        assertThrowsIllegalArgument { JsonValue.Num("1,\"x\":2") }
        assertThrowsIllegalArgument { JsonValue.Num("01") }
        assertThrowsIllegalArgument { JsonValue.Num("1.") }
        assertEquals(Long.MAX_VALUE, JsonValue.Num("9223372036854775807").longValue)
    }

    // -- Strings -------------------------------------------------------------

    @Test
    fun parseStringEscapes() {
        val parsed = Json.parse(""" "a\"b\\c\/d\be\ff\ng\rh\ti" """)
        assertEquals("a\"b\\c/d\be\u000Cf\ng\rh\ti", parsed.asString())
    }

    @Test
    fun parseUnicodeEscapes() {
        assertEquals("Aé", Json.parse("\"\\u0041\\u00e9\"").asString())
        // Bengali text via \u escapes.
        assertEquals("বাংলা", Json.parse("\"\\u09ac\\u09be\\u0982\\u09b2\\u09be\"").asString())
    }

    @Test
    fun parseSurrogatePair() {
        // U+1F600 as a UTF-16 surrogate pair.
        val parsed = Json.parse("\"\\uD83D\\uDE00\"").asString()
        assertEquals("\uD83D\uDE00", parsed)
        assertEquals(2, parsed.length)
    }

    @Test
    fun parseLoneHighSurrogateDoesNotSwallowNextEscape() {
        // Lone surrogate becomes U+FFFD (UTF-8-safe); the next escape
        // is still parsed as itself, not swallowed.
        val parsed = Json.parse("\"\\uD83D\\u0041\"").asString()
        assertEquals("\uFFFDA", parsed)
        assertEquals("\uFFFD", Json.parse("\"\\uDE00\"").asString())
    }

    @Test
    fun parseRawUnicodeText() {
        assertEquals("দোকান ✓", Json.parse("\"দোকান ✓\"").asString())
    }

    // -- Parse errors --------------------------------------------------------

    private fun assertParseFails(text: String) {
        try {
            Json.parse(text)
            fail("expected JsonParseException for: $text")
        } catch (expected: JsonParseException) {
            assertTrue(expected.position >= 0)
            assertTrue(expected.message!!.contains("at"))
        }
        assertNull(Json.parseOrNull(text))
    }

    @Test
    fun malformedInputThrows() {
        assertParseFails("")
        assertParseFails("   ")
        assertParseFails("{")
        assertParseFails("[1,")
        assertParseFails("[1,]")
        assertParseFails("""{"a":1,}""")
        assertParseFails("""{"a" 1}""")
        assertParseFails("""{'a':1}""")
        assertParseFails("{a:1}")
        assertParseFails("\"unterminated")
        assertParseFails("tru")
        assertParseFails("nulL")
        assertParseFails("True")
        assertParseFails("1 2")
        assertParseFails("{} extra")
        assertParseFails("[1 2]")
        assertParseFails("""{"a":1 "b":2}""")
    }

    @Test
    fun malformedNumbersThrow() {
        assertParseFails("-")
        assertParseFails("-x")
        assertParseFails("01") // leading zero leaves trailing content
        assertParseFails("1.")
        assertParseFails("1.e3")
        assertParseFails("1e")
        assertParseFails("1e+")
        assertParseFails("+1")
        assertParseFails(".5")
    }

    @Test
    fun malformedStringsThrow() {
        assertParseFails("\"bad \\x escape\"")
        assertParseFails("\"bad \\u12\"")
        assertParseFails("\"bad \\uZZZZ\"")
        assertParseFails("\"trailing backslash\\")
        assertParseFails("\"raw\nnewline\"") // unescaped control character
        assertParseFails("\"raw\ttab\"")
    }

    @Test
    fun excessivelyNestedInputThrowsInsteadOfOverflowing() {
        assertParseFails("[".repeat(300) + "]".repeat(300))
        assertParseFails("{\"a\":".repeat(300) + "1" + "}".repeat(300))
        // Reasonable nesting still parses.
        val ok = "[".repeat(50) + "1" + "]".repeat(50)
        assertTrue(Json.parse(ok) is JsonValue.Arr)
    }

    @Test
    fun parseOrNullHandlesNullAndBlank() {
        assertNull(Json.parseOrNull(null))
        assertNull(Json.parseOrNull(""))
        assertNull(Json.parseOrNull("  \n "))
        assertEquals(JsonValue.Num("5"), Json.parseOrNull("5"))
    }

    // -- Safe accessors ------------------------------------------------------

    @Test
    fun safeAccessorsReturnDefaultsOnTypeMismatch() {
        val str = JsonValue.Str("x")
        assertNull(str.asObject())
        assertNull(str.asArray())
        assertEquals("x", str.asString())
        assertEquals("x", str.asString("fallback"))
        assertNull(str.asBooleanOrNull())
        assertTrue(str.asBoolean(true))
        assertNull(str.asDoubleOrNull())
        assertEquals(1.5, str.asDouble(1.5), 0.0)
        assertNull(str.asLongOrNull())
        assertEquals(9L, str.asLong(9L))
        assertNull(str.asIntOrNull())
        assertEquals(9, str.asInt(9))
        assertFalse(str.isNull)
        assertTrue(JsonValue.Null.isNull)
        assertEquals("", JsonValue.Null.asString())
        assertEquals("d", JsonValue.Null.asString("d"))
    }

    @Test
    fun fieldAndIndexAccessAreNullSafe() {
        val obj = Json.parse("""{"a":[10,20]}""")
        assertNull(obj["missing"])
        assertNull(obj[0]) // index access on an object
        assertNull(obj["a"]!!["key"]) // key access on an array
        assertNull(obj["a"]!![2]) // out of range
        assertNull(obj["a"]!![-1])
        assertEquals(10, obj["a"]!![0]!!.asInt())
        assertNull(JsonValue.Str("s")["a"])
        assertNull(JsonValue.Null[0])
    }

    @Test
    fun optAccessorsUseDefaultsForMissingOrWrongType() {
        val obj = Json.parse("""{"s":"v","b":true,"i":7,"l":8,"d":2.5,"n":null}""")
        assertEquals("v", obj.optString("s"))
        assertEquals("fallback", obj.optString("missing", "fallback"))
        assertEquals("fallback", obj.optString("i", "fallback"))
        assertEquals("fallback", obj.optString("n", "fallback"))
        assertTrue(obj.optBoolean("b"))
        assertTrue(obj.optBoolean("missing", true))
        assertEquals(7, obj.optInt("i"))
        assertEquals(-1, obj.optInt("s", -1))
        assertEquals(8L, obj.optLong("l"))
        assertEquals(-1L, obj.optLong("missing", -1L))
        assertEquals(2.5, obj.optDouble("d"), 0.0)
        assertEquals(0.25, obj.optDouble("missing", 0.25), 0.0)
        // opt* on a non-object also falls back.
        assertEquals("fallback", JsonValue.Arr().optString("s", "fallback"))
        assertEquals(3, JsonValue.Null.optInt("i", 3))
    }

    // -- Plain conversion ----------------------------------------------------

    @Test
    fun toPlainConvertsToKotlinValues() {
        val plain = Json.parse(
            """{"s":"v","n":2.5,"i":3,"b":false,"z":null,"arr":[1,"x"],"obj":{"k":true}}""",
        ).toPlain()
        assertTrue(plain is Map<*, *>)
        @Suppress("UNCHECKED_CAST")
        val map = plain as Map<String, Any?>
        assertEquals("v", map["s"])
        assertEquals(2.5, map["n"]) // numbers become Double in plain form
        assertEquals(3.0, map["i"])
        assertEquals(false, map["b"])
        assertTrue(map.containsKey("z"))
        assertNull(map["z"])
        assertEquals(listOf(1.0, "x"), map["arr"])
        assertEquals(mapOf("k" to true), map["obj"])
        assertEquals(listOf("s", "n", "i", "b", "z", "arr", "obj"), map.keys.toList())
    }

    @Test
    fun parsePlainAndParseObjectOrNull() {
        assertEquals(listOf(1.0, 2.0), Json.parsePlain("[1,2]"))
        assertEquals("x", Json.parsePlain("\"x\""))
        assertNull(Json.parsePlain("null"))
        assertNull(Json.parsePlain("not json"))
        assertNull(Json.parsePlain(null))

        assertEquals(mapOf("a" to 1.0), Json.parseObjectOrNull("""{"a":1}"""))
        assertNull(Json.parseObjectOrNull("[1,2]"))
        assertNull(Json.parseObjectOrNull("\"str\""))
        assertNull(Json.parseObjectOrNull("{broken"))
        assertNull(Json.parseObjectOrNull(null))
    }

    // -- Stringify / builders ------------------------------------------------

    @Test
    fun stringifyPlainValues() {
        assertEquals("null", Json.stringify(null))
        assertEquals("\"hi\"", Json.stringify("hi"))
        assertEquals("true", Json.stringify(true))
        assertEquals("false", Json.stringify(false))
        assertEquals("42", Json.stringify(42))
        assertEquals("42", Json.stringify(42L))
        assertEquals("2.5", Json.stringify(2.5))
        assertEquals("[1,\"a\",null,true]", Json.stringify(listOf(1, "a", null, true)))
        assertEquals("[1,2]", Json.stringify(arrayOf(1, 2)))
        assertEquals("[1,2]", Json.stringify(intArrayOf(1, 2).asList()))
        assertEquals("""{"a":1,"b":[2]}""", Json.stringify(mapOf("a" to 1, "b" to listOf(2))))
        assertEquals("{}", Json.stringify(emptyMap<String, Any?>()))
        assertEquals("[]", Json.stringify(emptyList<Any?>()))
    }

    @Test
    fun stringifyNonStringMapKeysAndUnknownTypes() {
        assertEquals("""{"1":"one"}""", Json.stringify(mapOf(1 to "one")))
        // Unknown types serialise as their toString() string.
        assertEquals("\"x\"", Json.stringify('x'))
        assertEquals("\"GENERAL\"", Json.stringify(AgentMode.GENERAL))
    }

    @Test
    fun stringifyNonFiniteNumbersAsNull() {
        assertEquals("null", Json.stringify(Double.NaN))
        assertEquals("null", Json.stringify(Double.POSITIVE_INFINITY))
        assertEquals("null", Json.stringify(Float.NEGATIVE_INFINITY))
        assertEquals("""{"v":null}""", Json.stringify(mapOf("v" to Double.NaN)))
        assertEquals("[null]", Json.stringify(listOf(Float.NaN)))
    }

    @Test
    fun stringifyJsonValueTreeAndToString() {
        val value = Json.obj(
            "name" to "shop",
            "count" to 3,
            "tags" to Json.arr("a", "b"),
            "nested" to Json.obj("ok" to true),
            "nothing" to null,
        )
        val expected = """{"name":"shop","count":3,"tags":["a","b"],"nested":{"ok":true},"nothing":null}"""
        assertEquals(expected, Json.stringify(value))
        // Every subclass overrides toString() with the JSON form.
        assertEquals("null", JsonValue.Null.toString())
        assertEquals(expected, value.toString())
        assertEquals("[1,2]", Json.arr(1, 2).toString())
        assertEquals("\"x\"", JsonValue.Str("x").toString())
        assertEquals("42", JsonValue.Num("42").toString())
        assertEquals("true", JsonValue.Bool(true).toString())
    }

    @Test
    fun escapeProducesJsonSafeTextWithoutQuotes() {
        assertEquals("plain", Json.escape("plain"))
        assertEquals("a\\\"b", Json.escape("a\"b"))
        assertEquals("a\\\\b", Json.escape("a\\b"))
        assertEquals("a\\nb\\rc\\td", Json.escape("a\nb\rc\td"))
        assertEquals("\\b\\f", Json.escape("\b\u000C"))
        assertEquals("\\u0001\\u001f", Json.escape("\u0001\u001F"))
        // Non-ASCII is passed through unescaped.
        assertEquals("বাংলা", Json.escape("বাংলা"))
    }

    @Test
    fun fromPlainConvertsEveryShape() {
        assertSame(JsonValue.Null, Json.fromPlain(null))
        val already = JsonValue.Str("keep")
        assertSame(already, Json.fromPlain(already))
        assertEquals(JsonValue.Str("s"), Json.fromPlain("s"))
        assertEquals(JsonValue.Bool(true), Json.fromPlain(true))
        assertEquals(JsonValue.Num("7"), Json.fromPlain(7))
        assertEquals(JsonValue.Num("7"), Json.fromPlain(7L))
        assertEquals(JsonValue.Num("1.5"), Json.fromPlain(1.5f))
        assertSame(JsonValue.Null, Json.fromPlain(Double.NaN))
        assertEquals(
            JsonValue.Arr(listOf(JsonValue.Num("1"), JsonValue.Str("a"))),
            Json.fromPlain(listOf(1, "a")),
        )
        assertEquals(
            JsonValue.Arr(listOf(JsonValue.Num("1"))),
            Json.fromPlain(arrayOf(1)),
        )
        val obj = Json.fromPlain(mapOf("a" to listOf(true))) as JsonValue.Obj
        assertEquals(JsonValue.Arr(listOf(JsonValue.Bool(true))), obj["a"])
        assertEquals(JsonValue.Str("x"), Json.fromPlain('x'))
    }

    @Test
    fun objAndArrBuilders() {
        assertEquals(JsonValue.Obj(), Json.obj())
        assertEquals(JsonValue.Arr(), Json.arr())
        val built = Json.obj("a" to 2, "b" to Json.arr(1, null))
        assertEquals(2, built.size)
        assertEquals(2, built["a"]!!.asInt())
        assertEquals("""{"a":2,"b":[1,null]}""", Json.stringify(built))
        // Duplicate keys reject, like stringify/fromPlain (pass5 L4):
        // silently collapsing them hid caller bugs.
        try {
            Json.obj("a" to 1, "a" to 2)
            fail("duplicate obj key must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Duplicate"))
        }
    }

    @Test
    fun roundTripPreservesStructure() {
        val source = """{"s":"a\"b\nবাংলা","arr":[1,2.5,true,null,{"k":[]}],"n":-0.25e2}"""
        val parsed = Json.parse(source)
        assertEquals(source, Json.stringify(parsed))
        assertEquals(parsed, Json.parse(Json.stringify(parsed)))

        val plain = mapOf(
            "title" to "Shop",
            "items" to listOf(mapOf("id" to 1, "ok" to true), mapOf("id" to 2, "ok" to false)),
            "note" to null,
        )
        val reparsed = Json.parseObjectOrNull(Json.stringify(plain))!!
        assertEquals("Shop", reparsed.str("title"))
        assertEquals(2, reparsed.arrList("items").size)
        assertTrue(reparsed.containsKey("note"))
        assertNull(reparsed["note"])
    }

    // -- Plain-map extension accessors ---------------------------------------

    @Test
    fun mapAccessorsReadTypedValues() {
        val map = Json.parseObjectOrNull(
            """{"s":"v","b":true,"d":2.5,"i":7,"obj":{"k":"x"},""" +
                """"arr":[1,"two"],"strs":["a","b",3,null]}""",
        )!!
        assertEquals("v", map.str("s"))
        assertTrue(map.bool("b"))
        assertEquals(2.5, map.double("d"), 0.0)
        assertEquals(7.0, map.double("i"), 0.0)
        assertEquals(7L, map.long("i"))
        assertEquals(2L, map.long("d")) // truncates toward zero
        assertEquals(7, map.int("i"))
        assertEquals(mapOf("k" to "x"), map.objMap("obj"))
        assertEquals(listOf(1.0, "two"), map.arrList("arr"))
        assertEquals(listOf("a", "b"), map.stringList("strs"))
    }

    @Test
    fun mapAccessorsFallBackOnMissingOrWrongType() {
        val map: Map<String, Any?> = mapOf("s" to 5, "n" to null)
        assertEquals("", map.str("missing"))
        assertEquals("d", map.str("missing", "d"))
        assertEquals("d", map.str("s", "d")) // wrong type
        assertEquals("d", map.str("n", "d")) // explicit null
        assertFalse(map.bool("missing"))
        assertTrue(map.bool("s", true))
        assertEquals(1.5, map.double("missing", 1.5), 0.0)
        assertEquals(5L, map.long("s")) // Number values convert
        assertEquals(9L, map.long("missing", 9L))
        assertEquals(5, map.int("s"))
        assertEquals(-1, map.int("missing", -1))
        assertNull(map.objMap("missing"))
        assertNull(map.objMap("s"))
        assertEquals(emptyList<Any?>(), map.arrList("missing"))
        assertEquals(emptyList<Any?>(), map.arrList("s"))
        assertEquals(emptyList<String>(), map.stringList("missing"))
    }

    // -- Models --------------------------------------------------------------

    @Test
    fun enumShapesAreStable() {
        assertEquals(
            listOf("USER", "ASSISTANT", "SYSTEM", "TOOL", "ERROR"),
            MessageRole.entries.map { it.name },
        )
        assertEquals(
            listOf("GENERAL", "CODER", "IMAGE", "SEARCH"),
            AgentMode.entries.map { it.name },
        )
        assertEquals(
            listOf("PENDING", "RUNNING", "SUCCEEDED", "FAILED", "CANCELLED"),
            ToolCallStatus.entries.map { it.name },
        )
        assertEquals(
            listOf(
                "DISCONNECTED", "CONNECTING", "CONNECTED",
                "NEEDS_CREDENTIALS", "ERROR", "DISABLED",
            ),
            ConnectorStatus.entries.map { it.name },
        )
        assertEquals(10, AgentEvent.Type.entries.size)
        assertEquals(AgentEvent.Type.UNKNOWN, AgentEvent.Type.valueOf("UNKNOWN"))
    }

    @Test
    fun attachmentDefaults() {
        val attachment = Attachment(id = "a1")
        assertEquals("", attachment.name)
        assertEquals("", attachment.mimeType)
        assertEquals("", attachment.uri)
        assertEquals(0L, attachment.sizeBytes)
        assertEquals(
            attachment.copy(name = "photo.png", sizeBytes = 10L),
            Attachment(id = "a1", name = "photo.png", sizeBytes = 10L),
        )
    }

    @Test
    fun toolCallDefaultsAndFinishedStates() {
        val call = ToolCall(id = "t1", name = "read_file")
        assertEquals("{}", call.argumentsJson)
        assertEquals(ToolCallStatus.PENDING, call.status)
        assertNull(call.resultJson)
        assertEquals("", call.summary)
        assertFalse(call.isFinished)
        assertFalse(call.copy(status = ToolCallStatus.RUNNING).isFinished)
        assertTrue(call.copy(status = ToolCallStatus.SUCCEEDED).isFinished)
        assertTrue(call.copy(status = ToolCallStatus.FAILED).isFinished)
        assertTrue(call.copy(status = ToolCallStatus.CANCELLED).isFinished)
    }

    @Test
    fun toolCallDuration() {
        val base = ToolCall(id = "t1", name = "x")
        assertEquals(0L, base.durationMs)
        assertEquals(
            1500L,
            base.copy(startedAtMs = 1000L, finishedAtMs = 2500L).durationMs,
        )
        assertEquals(
            0L,
            base.copy(startedAtMs = 1000L, finishedAtMs = 1000L).durationMs,
        )
        // Clock skew / unfinished calls report 0 rather than a negative span.
        assertEquals(
            0L,
            base.copy(startedAtMs = 2500L, finishedAtMs = 1000L).durationMs,
        )
        assertEquals(0L, base.copy(finishedAtMs = 2500L).durationMs)
    }

    @Test
    fun chatMessageDefaultsAndTextAlias() {
        val before = System.currentTimeMillis()
        val message = ChatMessage(id = "m1", content = "hello")
        val after = System.currentTimeMillis()
        assertEquals("", message.sessionId)
        assertEquals(MessageRole.ASSISTANT, message.role)
        assertEquals("hello", message.text)
        assertTrue(message.createdAtMs in before..after)
        assertEquals("", message.model)
        assertEquals(emptyList<ToolCall>(), message.toolCalls)
        assertEquals(emptyList<Attachment>(), message.attachments)
        assertFalse(message.isStreaming)
        assertFalse(message.isError)
        assertNull(message.checkpointId)
        assertEquals(0L, message.durationMs)
        assertEquals("bye", message.copy(content = "bye").text)
    }

    @Test
    fun sessionDefaults() {
        val session = Session(id = "s1", createdAtMs = 100L, updatedAtMs = 200L)
        assertEquals("", session.title)
        assertEquals(AgentMode.CODER, session.mode)
        assertEquals(0, session.messageCount)
        assertNull(session.projectId)
        assertNull(session.previewUrl)
        assertFalse(session.isRunning)
        assertEquals("", session.lastMessagePreview)
        assertTrue(session.copy(isRunning = true).isRunning)
    }

    @Test
    fun agentEventFactoriesAndTerminalStates() {
        val delta = AgentEvent.textDelta("s1", "turn1", "hel")
        assertEquals(AgentEvent.Type.TEXT_DELTA, delta.type)
        assertEquals("s1", delta.sessionId)
        assertEquals("turn1", delta.turnId)
        assertEquals("hel", delta.text)
        assertEquals(-1, delta.progressPercent)
        assertNull(delta.message)
        assertNull(delta.toolCall)
        assertEquals("", delta.rawJson)
        assertFalse(delta.isTerminal)

        val status = AgentEvent.status("s1", "turn1", "Building…")
        assertEquals(AgentEvent.Type.STATUS, status.type)
        assertEquals("Building…", status.text)
        assertFalse(status.isTerminal)

        val error = AgentEvent.error("s1", "turn1", "boom")
        assertEquals(AgentEvent.Type.ERROR, error.type)
        assertEquals("boom", error.text)
        assertTrue(error.isTerminal)

        val done = AgentEvent.done("s1", "turn1")
        assertEquals(AgentEvent.Type.TURN_DONE, done.type)
        assertEquals("", done.text)
        assertTrue(done.isTerminal)

        // Unknown future event kinds keep their raw payload.
        val unknown = AgentEvent(
            type = AgentEvent.Type.UNKNOWN,
            rawJson = """{"type":"future_kind"}""",
        )
        assertFalse(unknown.isTerminal)
        assertEquals("future_kind", Json.parse(unknown.rawJson).optString("type"))
    }

    @Test
    fun connectorStateDefaultsAndConnectedFlag() {
        val state = ConnectorState(id = "github", name = "GitHub")
        assertEquals("", state.description)
        assertEquals(ConnectorStatus.DISCONNECTED, state.status)
        assertFalse(state.enabled)
        assertFalse(state.needsCredentials)
        assertEquals("", state.message)
        assertEquals(0L, state.lastCheckedAtMs)
        assertFalse(state.isConnected)
        assertTrue(
            state.copy(status = ConnectorStatus.CONNECTED, enabled = true).isConnected,
        )
        assertFalse(state.copy(status = ConnectorStatus.CONNECTING).isConnected)
        assertFalse(state.copy(status = ConnectorStatus.NEEDS_CREDENTIALS).isConnected)
        assertFalse(state.copy(status = ConnectorStatus.ERROR).isConnected)
        assertFalse(state.copy(status = ConnectorStatus.DISABLED).isConnected)
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun integerAccessorsSaturateInsteadOfWrapping() {
        assertEquals(Int.MAX_VALUE, Json.parse("3000000000").asInt())
        assertEquals(Int.MIN_VALUE, Json.parse("-3000000000").asInt())
        assertEquals(Long.MAX_VALUE, JsonValue.Num("1e30").longValue)
        assertEquals(Long.MIN_VALUE, JsonValue.Num("-1e30").longValue)
        assertEquals(
            Long.MAX_VALUE,
            Json.parse("99999999999999999999").asLong(),
        )
        assertEquals(Int.MAX_VALUE, mapOf("n" to 3.0e9).int("n"))
        assertEquals(Long.MAX_VALUE, mapOf("n" to 1.0e30).long("n"))
    }

    @Test
    fun hugeExponentIsLosslessInTreeAndNullInPlain() {
        val parsed = Json.parse("1e999")
        assertEquals("1e999", Json.stringify(parsed))
        assertTrue((parsed as JsonValue.Num).doubleValue.isInfinite())
        assertNull(parsed.toPlain())
        assertEquals("null", Json.stringify(parsed.toPlain()))
    }

    @Test
    fun cyclicAndDeepPlainValuesThrowInsteadOfOverflowing() {
        val cyclic = HashMap<String, Any?>()
        cyclic["self"] = cyclic
        assertThrowsIllegalArgument { Json.stringify(cyclic) }
        assertThrowsIllegalArgument { Json.fromPlain(cyclic) }
        var deep: Any = 1
        repeat(300) { deep = listOf(deep) }
        assertThrowsIllegalArgument { Json.stringify(deep) }
        assertThrowsIllegalArgument { Json.fromPlain(deep) }
        // A shared (non-cyclic) sublist is fine.
        val shared = listOf(1, 2)
        assertEquals("[[1,2],[1,2]]", Json.stringify(listOf(shared, shared)))
    }

    @Test
    fun bomIsStrippedAndOversizeParseOrNullIsRefused() {
        assertEquals(
            JsonValue.Num("1"),
            Json.parse("\uFEFF{\"a\":1}")["a"],
        )
        assertNull(Json.parseOrNull("1".repeat(4 * 1024 * 1024 + 1)))
        // Valid JSON null vs malformed: tree form distinguishes them.
        assertSame(JsonValue.Null, Json.parseOrNull("null"))
        assertNull(Json.parseOrNull("{bad"))
    }

    @Test
    fun depthBoundary() {
        val atCap = "[".repeat(256) + "1" + "]".repeat(256)
        // Parser cap is depth > 256; 256 opens stay within it.
        assertTrue(Json.parseOrNull(atCap) is JsonValue.Arr)
        val overCap = "[".repeat(300) + "1" + "]".repeat(300)
        assertNull(Json.parseOrNull(overCap))
    }

    @Test
    fun primitiveArraysAndNullKeys() {
        assertEquals("[1,2]", Json.stringify(intArrayOf(1, 2)))
        assertEquals("[1,2]", Json.stringify(byteArrayOf(1, 2)))
        assertEquals("[true,false]", Json.stringify(booleanArrayOf(true, false)))
        assertEquals("[1.5]", Json.stringify(doubleArrayOf(1.5)))
        assertEquals("[1,2]", Json.stringify(Json.fromPlain(longArrayOf(1, 2))))
        assertThrowsIllegalArgument {
            Json.stringify(mapOf<String?, Int>(null to 1))
        }
        assertThrowsIllegalArgument {
            Json.fromPlain(mapOf<String?, Int>(null to 1))
        }
    }

    @Test
    fun loneSurrogatesAndLineSeparatorsEscapeSafely() {
        assertEquals("\"\uFFFD\"", Json.stringify("\uD83D"))
        assertEquals("\"\uFFFD\"", Json.stringify("\uDE00"))
        // A valid pair passes through untouched.
        assertEquals("\"\uD83D\uDE00\"", Json.stringify("\uD83D\uDE00"))
        assertEquals("\"\\u2028\"", Json.stringify("\u2028"))
        assertEquals("\"\\u2029\"", Json.stringify("\u2029"))
    }

    @Test
    fun modelInvariantsAreClampedOnRead() {
        assertEquals(0L, Attachment(id = "a", sizeBytes = -5L).sizeBytesClamped)
        assertEquals(
            100,
            AgentEvent(AgentEvent.Type.STATUS, progressPercent = 250)
                .progressPercentClamped,
        )
        assertEquals(
            -1,
            AgentEvent(AgentEvent.Type.STATUS, progressPercent = -9)
                .progressPercentClamped,
        )
        assertFalse(
            ConnectorState(
                id = "x", name = "X",
                status = ConnectorStatus.DISABLED, enabled = true,
            ).isEnabled,
        )
        assertEquals(0, Session(id = "s", messageCount = -3).messageCountClamped)
    }

    @Test
    fun modelsComposeWithJsonToolArguments() {
        // The shape the agent loop actually carries: raw JSON text on the model.
        val call = ToolCall(
            id = "t1",
            name = "write_file",
            argumentsJson = Json.stringify(
                Json.obj("path" to "index.html", "overwrite" to true),
            ),
            status = ToolCallStatus.SUCCEEDED,
            resultJson = """{"bytes":128}""",
            startedAtMs = 10L,
            finishedAtMs = 60L,
        )
        val args = Json.parseObjectOrNull(call.argumentsJson)!!
        assertEquals("index.html", args.str("path"))
        assertTrue(args.bool("overwrite"))
        assertEquals(128, Json.parse(call.resultJson!!).optInt("bytes"))
        assertEquals(50L, call.durationMs)

        val message = ChatMessage(
            id = "m1",
            sessionId = "s1",
            role = MessageRole.ASSISTANT,
            content = "done",
            toolCalls = listOf(call),
        )
        assertEquals(1, message.toolCalls.count { it.isFinished })
    }

    @Test
    fun parseItselfCapsOversizedInput() {
        // The cap is in parse(), not only parseOrNull: a stored-file
        // caller cannot reopen the OOM by choosing parse().
        val oversized = "\"" + "x".repeat(4 * 1024 * 1024) + "\""
        try {
            Json.parse(oversized)
            fail("expected JsonParseException for oversized input")
        } catch (expected: JsonParseException) {
            // expected
        }
        assertNull(Json.parseOrNull(oversized))
    }

    // -- pass-4 L8 edges ----------------------------------------------------

    @Test
    fun unicodeEscapeRejectsNonAsciiHexDigits() {
        // Arabic-Indic digits used to parse via digitToIntOrNull(16).
        assertNull(Json.parseOrNull("\"\\u\u0661\u0662\u0663\u0664\""))
        assertEquals(
            "\u1234",
            (Json.parse("\"\\u1234\"") as JsonValue.Str).value,
        )
    }

    @Test
    fun duplicateConvertedKeysRejectedEverywhere() {
        val colliding = mapOf<Any, String>(1 to "a", "1" to "b")
        assertThrowsIllegalArgument { Json.stringify(colliding) }
        assertThrowsIllegalArgument { Json.fromPlain(colliding) }
    }

    @Test
    fun depthCapAlignedAcrossShapes() {
        fun nestedLists(depth: Int): Any {
            var value: Any = 1
            repeat(depth) { value = listOf(value) }
            return value
        }
        // 256 containers pass in every shape; 257 fail in every shape.
        val atCapText = "[".repeat(256) + "1" + "]".repeat(256)
        val overCapText = "[".repeat(257) + "1" + "]".repeat(257)
        assertTrue(Json.parseOrNull(atCapText) is JsonValue.Arr)
        assertNull(Json.parseOrNull(overCapText))
        assertNull(Json.parseOrNull("[".repeat(257) + "]".repeat(257)))
        Json.stringify(nestedLists(256))
        assertThrowsIllegalArgument { Json.stringify(nestedLists(257)) }
        Json.fromPlain(nestedLists(256))
        assertThrowsIllegalArgument { Json.fromPlain(nestedLists(257)) }
        Json.stringify(Json.parse(atCapText))
        Json.parse(atCapText).toPlain()
    }

    @Test
    fun rawLoneSurrogateSanitisedAtParse() {
        val parsed = Json.parse("\"\uD83D\"") as JsonValue.Str
        assertEquals("\uFFFD", parsed.value)
        // Round-trip is identity now.
        assertEquals("\"\uFFFD\"", Json.stringify(parsed))
        val pair = Json.parse("\"\uD83D\uDE00\"") as JsonValue.Str
        assertEquals("\uD83D\uDE00", pair.value)
    }

    @Test
    fun nanMapAccessorsReturnDefault() {
        val map = mapOf<String, Any?>("n" to Double.NaN)
        assertEquals(7L, map.long("n", 7L))
        assertEquals(7, map.int("n", 7))
        assertEquals(1.5, map.double("n", 1.5), 0.0)
        // Truncation documented: 1.9 -> 1.
        assertEquals(1L, JsonValue.Num("1.9").longValue)
        assertEquals(-1L, JsonValue.Num("-1.9").longValue)
    }

    @Test
    fun selfReferencingArrayReportsCycle() {
        val array = arrayOfNulls<Any>(1)
        array[0] = array
        try {
            Json.stringify(array)
            fail("expected cycle rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(
                expected.message!!.contains("Cyclic"),
            )
        }
    }

    @Test
    fun mapLongIntKeepIntegralPrecision() {
        // Above 2^53 a Double round-trip loses the low bits (L4).
        val big = 9_007_199_254_740_993L
        assertEquals(big, mapOf<String, Any?>("v" to big).long("v"))
        assertEquals(
            Int.MAX_VALUE,
            mapOf<String, Any?>("v" to Long.MAX_VALUE).int("v"),
        )
        assertEquals(7L, mapOf<String, Any?>("v" to 7).long("v"))
        assertEquals(3, mapOf<String, Any?>("v" to 3.9).int("v"))
    }

    @Test
    fun fromPlainPrimitiveArrayAndNestedTreeDepth() {
        // Primitive array at the depth boundary counts as a
        // container (L4): MAX_DEPTH nested lists around it throw.
        var deep: Any = intArrayOf(1)
        repeat(Json.MAX_DEPTH) { deep = listOf(deep) }
        try {
            Json.fromPlain(deep)
            fail("primitive array past depth cap must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("too deeply"))
        }
        // A nested JsonValue is validated, not passed through: a
        // cyclic tree throws here instead of at stringify.
        val cyclic = JsonValue.Obj()
        cyclic.entries["self"] = cyclic
        try {
            Json.fromPlain(mapOf("x" to cyclic))
            fail("cyclic nested tree must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Cyclic"))
        }
        // A shallow nested tree still passes through.
        val ok = Json.obj("a" to Json.obj("b" to 1))
        assertEquals(1, ok["a"]!!["b"]!!.asInt())
    }
}
