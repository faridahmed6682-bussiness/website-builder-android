package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.core.ActiveEngineRegistry
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.CooldownPersistDebouncer
import com.farid.websitebuilder.core.EngineKind
import com.farid.websitebuilder.core.HandledResumeJobs
import com.farid.websitebuilder.core.LiveReplyMeta
import com.farid.websitebuilder.core.LiveReplyMetaStash
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.PendingTurn
import com.farid.websitebuilder.core.PendingTurnQueue
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.core.capBroadcastText
import com.farid.websitebuilder.core.decodeEntities
import com.farid.websitebuilder.core.freeLanePolicy
import com.farid.websitebuilder.core.spokenTaskClass
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.core.htmlAttribute
import com.farid.websitebuilder.core.htmlTagEnd
import com.farid.websitebuilder.core.isSearchUrlAllowed
import com.farid.websitebuilder.keys.StoredKey
import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.PartialStreamException
import com.farid.websitebuilder.core.parseRetryAfterSec
import com.farid.websitebuilder.core.parseSearchResults
import com.farid.websitebuilder.core.stripHtml
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.net.ChatMessage as WireMessage
import com.farid.websitebuilder.net.ToolCall as WireToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM tests for the core wiring helpers (stripHtml, search-result
 * parsing, Retry-After, delegate validation, key-lookup cache), the App
 * pending-turn queue / free-lane policy, and Prefs over a fake
 * SharedPreferences. None of these touch Android runtime behaviour.
 */
class CoreWiringTest {

    // -- stripHtml (H1 ReDoS regression) ----------------------------------

    @Test
    fun stripHtmlUnclosedScriptPayloadIsLinear() {
        // The audit payload: ~480 KB of unclosed <script> opens. The old
        // lazy-regex version did not finish in 120 s. The bound is
        // deliberately wide (10 s): it only has to separate linear
        // from quadratic, and a 1 s bound flaked on loaded CI runners.
        stripHtml("<p>warm up</p>") // JIT/class-load, untimed
        val payload = "<script>".repeat(60_000)
        val started = System.nanoTime()
        val text = stripHtml(payload)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("", text)
        assertTrue("stripHtml took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun stripHtmlMixedUnclosedPayloadsAreLinear() {
        val payload = "<style>".repeat(20_000) +
            "<noscript>".repeat(20_000) +
            "<!--".repeat(20_000)
        val started = System.nanoTime()
        stripHtml(payload)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("stripHtml took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    @Test
    fun stripHtmlBasics() {
        assertEquals(
            "Hello world",
            stripHtml("<p>Hello <b>world</b></p>"),
        )
        assertEquals(
            "one\ntwo",
            stripHtml("<div>one</div><div>two</div>"),
        )
        assertEquals("a\nb", stripHtml("a<br>b"))
        assertEquals(
            "visible",
            stripHtml(
                "<script>var x = 1;</script>visible" +
                    "<style>.a{}</style><noscript>no</noscript>",
            ),
        )
        assertEquals("kept", stripHtml("<!-- comment -->kept"))
        assertEquals("a < b", stripHtml("a < b"))
        assertEquals(
            "quoted > inside",
            stripHtml("<a title=\"1 > 0\">quoted &gt; inside</a>"),
        )
        assertEquals("", stripHtml("<script>never closed"))
    }

    @Test
    fun stripHtmlDecodesEntities() {
        assertEquals("fish & chips", stripHtml("fish &amp; chips"))
        assertEquals("&lt;", stripHtml("&amp;lt;")) // no double-decode
        assertEquals("it's", stripHtml("it&#39;s"))
        assertEquals("it's", stripHtml("it&#x27;s"))
        assertEquals("it's", stripHtml("it&#X27;s"))
        assertEquals("a b", stripHtml("a&nbsp;b"))
        assertEquals("&unknown;", decodeEntities("&unknown;"))
        assertEquals("100 & counting", decodeEntities("100 & counting"))
    }

    // -- web_search result parsing ----------------------------------------

    @Test
    fun parseSearchResultsUnwrapsRedirectsAndSnippets() {
        val html = """
            <div class="result">
              <a rel="nofollow" class="result__a"
                 href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fpage&amp;rut=abc">
                Example &amp; Title</a>
              <a class="result__snippet" href="//duckduckgo.com/l/?uddg=x">
                A snippet here.</a>
            </div>
            <div class="result">
              <a class="result__a" href="https://second.example.org/">Second</a>
            </div>
        """.trimIndent()
        val results = parseSearchResults(html, limit = 5)
        assertEquals(2, results.size)
        assertEquals("Example & Title", results[0].title)
        assertEquals("https://example.com/page", results[0].url)
        assertEquals("A snippet here.", results[0].snippet)
        assertEquals("https://second.example.org/", results[1].url)
        assertEquals(1, parseSearchResults(html, limit = 1).size)
        assertTrue(parseSearchResults("<p>no results</p>", 5).isEmpty())
    }

    // -- Retry-After --------------------------------------------------------

    @Test
    fun parseRetryAfterDeltaAndHttpDate() {
        assertEquals(120L, parseRetryAfterSec("120", nowMs = 0L))
        assertEquals(0L, parseRetryAfterSec("-5", nowMs = 0L))
        assertNull(parseRetryAfterSec(null, nowMs = 0L))
        assertNull(parseRetryAfterSec("soon", nowMs = 0L))
        // Wed, 21 Oct 2015 07:28:00 GMT; 60 s before it -> 60.
        val date = "Wed, 21 Oct 2015 07:28:00 GMT"
        val epochMs = 1_445_412_480_000L
        assertEquals(60L, parseRetryAfterSec(date, nowMs = epochMs - 60_000L))
        assertEquals(0L, parseRetryAfterSec(date, nowMs = epochMs + 60_000L))
    }

    // -- delegate request validation ---------------------------------------

    private fun delegateArgs(sliceCount: Int, timeoutMs: Long = 0L): JsonValue.Obj {
        val slices = (1..sliceCount).joinToString(",") { i ->
            """{"id":"s$i","role":"coder","title":"T$i",""" +
                """"files":["f$i.kt"],"prompt":"do it","timeout_ms":$timeoutMs}"""
        }
        return Json.parse("""{"goal":"g","slices":[$slices]}""") as JsonValue.Obj
    }

    @Test
    fun parseDelegateRequestValidatesSliceCountAndTimeout() {
        assertEquals(2, Wiring.parseDelegateRequest(delegateArgs(2)).slices.size)
        assertEquals(6, Wiring.parseDelegateRequest(delegateArgs(6)).slices.size)
        for (bad in listOf(0, 1, 7)) {
            try {
                Wiring.parseDelegateRequest(delegateArgs(bad))
                fail("expected rejection for $bad slices")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        val clamped = Wiring.parseDelegateRequest(
            delegateArgs(2, timeoutMs = 999_999_999L),
        )
        assertEquals(180_000L, clamped.slices[0].timeoutMs)
        val unset = Wiring.parseDelegateRequest(delegateArgs(2))
        assertNull(unset.slices[0].timeoutMs)
    }

    // -- pending-turn queue / free-lane policy / broadcast cap -------------

    @Test
    fun pendingTurnQueueIsFifoAndDedupesStashBroadcastPair() {
        val queue = PendingTurnQueue()
        queue.enqueue("s1", PendingTurn("first", "coder"))
        // Same payload again = the SEND_MESSAGE broadcast twin.
        queue.enqueue("s1", PendingTurn("first", "coder"))
        queue.enqueue("s1", PendingTurn("second", "general"))
        queue.enqueue("s2", PendingTurn("other", "coder"))
        assertEquals(2, queue.size("s1"))
        assertEquals("first", queue.poll("s1")?.text)
        assertEquals("second", queue.poll("s1")?.text)
        assertNull(queue.poll("s1"))
        assertEquals("other", queue.poll("s2")?.text)
    }

    @Test
    fun freeLanePolicyMatrix() {
        // Toggle on: prefer free, keyless allowed (signed-in opt-in).
        assertEquals(true, freeLanePolicy(toggleOn = true, hasUsableOwnKey = true).preferFree)
        assertEquals(true, freeLanePolicy(toggleOn = true, hasUsableOwnKey = true).allowKeyless)
        // Toggle off + own keys: own keys only.
        assertEquals(false, freeLanePolicy(toggleOn = false, hasUsableOwnKey = true).preferFree)
        assertEquals(false, freeLanePolicy(toggleOn = false, hasUsableOwnKey = true).allowKeyless)
        // Toggle off + no usable own key: keyless free lanes still run.
        assertEquals(false, freeLanePolicy(toggleOn = false, hasUsableOwnKey = false).preferFree)
        assertEquals(true, freeLanePolicy(toggleOn = false, hasUsableOwnKey = false).allowKeyless)
    }

    @Test
    fun spokenTurnsClassifyLikeTypedTurns() {
        // Greeting / chat on a call: cheap chain, free lanes first,
        // never Hydrogen.
        assertEquals(
            TaskClass.CHAT,
            spokenTaskClass(AgentMode.CODER, "আসসালামু আলাইকুম, কেমন আছো?"),
        )
        // A spoken build ask is coding work, same as typed: Hydrogen
        // chain, not the cheap chat chain it was forced onto before.
        assertEquals(
            TaskClass.CODING,
            spokenTaskClass(AgentMode.CODER, "একটা দোকানের ওয়েবসাইট বানাও"),
        )
        assertEquals(
            TaskClass.CHEAP,
            spokenTaskClass(AgentMode.SEARCH, "আজকের খবর কী"),
        )
        assertEquals(
            TaskClass.CHAT,
            spokenTaskClass(AgentMode.GENERAL, "একটা ওয়েবসাইট বানাও"),
        )
    }

    @Test
    fun capBroadcastTextBoundsLongReplies() {
        assertEquals("short", capBroadcastText("short"))
        val capped = capBroadcastText("x".repeat(200_000))
        assertTrue(capped.length < 101_000)
        assertTrue(capped.startsWith("x".repeat(100_000)))
    }

    // -- Prefs over a fake SharedPreferences --------------------------------

    private class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        var commitCount = 0

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as String? ?: defValue
        override fun getStringSet(
            key: String,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int =
            values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long): Long =
            values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float): Float =
            values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as Boolean? ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply {
                pending[key] = value
            }
            override fun putStringSet(key: String, values: MutableSet<String>?) =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply {
                pending[key] = value
            }
            override fun putLong(key: String, value: Long) = apply {
                pending[key] = value
            }
            override fun putFloat(key: String, value: Float) = apply {
                pending[key] = value
            }
            override fun putBoolean(key: String, value: Boolean) = apply {
                pending[key] = value
            }
            override fun remove(key: String) = apply { removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                commitCount++
                flush()
                return true
            }
            override fun apply() = flush()

            private fun flush() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }
    }

    @Test
    fun prefsTypeMismatchReturnsDefaultsInsteadOfCrashing() {
        val fake = FakePrefs()
        // Wrong types stored under the real keys (old build/migration).
        fake.values["free_lanes_enabled"] = "yes"
        fake.values["account_email"] = 42
        fake.values["agent_mode"] = "NOPE"
        fake.values["unsent_draft"] = true
        val prefs = Prefs(fake)
        // Free lanes are default-ON (free-first routing; settings is
        // the kill switch), so a type-mismatched stored value falls
        // back to true, not false.
        assertTrue(prefs.freeLanesEnabled)
        assertEquals("", prefs.accountEmail)
        assertEquals(AgentMode.CODER, prefs.agentMode)
        assertEquals("", prefs.unsentDraft)
        assertEquals(Prefs.TAB_CHAT, prefs.lastTab)
        // The kill switch still writes over the corrupt value.
        prefs.freeLanesEnabled = false
        assertFalse(prefs.freeLanesEnabled)
    }

    @Test
    fun prefsRoundTripAndSignOutClearsResidue() {
        val fake = FakePrefs()
        val prefs = Prefs(fake)
        prefs.accountEmail = "a@example.com"
        prefs.accountDisplayName = "A"
        prefs.activeSessionId = "chat-1"
        prefs.unsentDraft = "half typed"
        prefs.freeLanesEnabled = true
        prefs.agentMode = AgentMode.SEARCH
        assertTrue(prefs.isSignedIn)
        assertTrue(prefs.freeLanesEnabled)
        assertEquals(AgentMode.SEARCH, prefs.agentMode)
        // Durable writes commit (draft/account/toggles).
        assertTrue(fake.commitCount >= 4)

        prefs.clearAccount()
        assertFalse(prefs.isSignedIn)
        assertEquals("", prefs.accountDisplayName)
        assertEquals("", prefs.activeSessionId)
        assertEquals("", prefs.unsentDraft)
        // Device-level choices survive sign-out.
        assertTrue(prefs.freeLanesEnabled)
        assertEquals(AgentMode.SEARCH, prefs.agentMode)
    }

    // -- pass-3 regressions -------------------------------------------------

    @Test
    fun decodeEntitiesAmpDensePageIsLinear() {
        // Audit M2 payload: '&' everywhere, no ';' at all. The old
        // unbounded indexOf rescanned the remainder per ampersand.
        decodeEntities("&lt;warm up&gt;") // JIT/class-load, untimed
        val payload = "&a".repeat(200_000)
        val started = System.nanoTime()
        val decoded = decodeEntities(payload)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(payload, decoded)
        assertTrue("decodeEntities took ${elapsedMs}ms", elapsedMs < 10_000)
        // Real entities still decode; over-long bodies stay literal.
        assertEquals("<x>", decodeEntities("&lt;x&gt;"))
        assertEquals("&abcdefghijk;", decodeEntities("&abcdefghijk;"))
    }

    @Test
    fun parseSearchResultsHonoursLimitWithoutSnippets() {
        val html = (1..5).joinToString("") { i ->
            """<a class="result__a" href="https://r$i.example/">R$i</a>"""
        }
        assertEquals(1, parseSearchResults(html, limit = 1).size)
        assertEquals(3, parseSearchResults(html, limit = 3).size)
        assertTrue(parseSearchResults(html, limit = 0).isEmpty())
        // The last in-limit result still gets its snippet.
        val withSnippet = """
            <a class="result__a" href="https://one.example/">One</a>
            <a class="result__snippet" href="https://one.example/">snip</a>
            <a class="result__a" href="https://two.example/">Two</a>
        """.trimIndent()
        val limited = parseSearchResults(withSnippet, limit = 1)
        assertEquals(1, limited.size)
        assertEquals("snip", limited[0].snippet)
    }

    @Test
    fun parseSearchResultsDropsNonHttpsUrls() {
        val html = """
            <a class="result__a" href="http://plain.example/">Plain</a>
            <a class="result__a" href="javascript:alert(1)">Script</a>
            <a class="result__a" href="https://ok.example/">Ok</a>
        """.trimIndent()
        val results = parseSearchResults(html, limit = 5)
        assertEquals(listOf("https://ok.example/"), results.map { it.url })
    }

    @Test
    fun htmlAttributeMatchesWholeNamesOutsideQuotes() {
        val tag = """<a data-class="result__a" title="href=fake" """ +
            """class="real" href="https://x.example/">"""
        assertEquals("real", htmlAttribute(tag, "class"))
        assertEquals("https://x.example/", htmlAttribute(tag, "href"))
        assertNull(htmlAttribute("""<a data-href="https://y.example/">""", "href"))
        assertEquals(
            "https://z.example/",
            htmlAttribute("<a href=https://z.example/>", "href"),
        )
    }

    @Test
    fun parseDelegateRequestRejectsDuplicateIdsAndCaps() {
        val dupIds = Json.parse(
            """{"goal":"g","slices":[
              {"id":"s1","role":"coder","title":"A","files":["a.kt"],"prompt":"p"},
              {"id":"s1","role":"coder","title":"B","files":["b.kt"],"prompt":"p"}
            ]}""",
        ) as JsonValue.Obj
        try {
            Wiring.parseDelegateRequest(dupIds)
            fail("expected duplicate-id rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        // Duplicate files within a slice dedupe instead of failing.
        val dupFiles = Json.parse(
            """{"goal":"g","slices":[
              {"id":"s1","role":"coder","title":"A","files":["a.kt","A.kt"],"prompt":"p"},
              {"id":"s2","role":"coder","title":"B","files":["b.kt"],"prompt":"p"}
            ]}""",
        ) as JsonValue.Obj
        assertEquals(
            listOf("a.kt"),
            Wiring.parseDelegateRequest(dupFiles).slices[0].files,
        )
        val longPrompt = "x".repeat(4_001)
        val capped = Json.parse(
            """{"goal":"g","slices":[
              {"id":"s1","role":"coder","title":"A","files":["a.kt"],"prompt":"$longPrompt"},
              {"id":"s2","role":"coder","title":"B","files":["b.kt"],"prompt":"p"}
            ]}""",
        ) as JsonValue.Obj
        try {
            Wiring.parseDelegateRequest(capped)
            fail("expected prompt-cap rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun pendingTurnQueueLegitRepeatSurvivesTwinWindow() {
        var now = 1_000L
        val queue = PendingTurnQueue(nowMs = { now })
        assertTrue(queue.enqueue("s", PendingTurn("yes", "coder")))
        // Broadcast twin inside the window dedupes...
        now += 100
        assertFalse(queue.enqueue("s", PendingTurn("yes", "coder")))
        assertEquals("yes", queue.poll("s")?.text)
        // ...a twin arriving after the poll still dedupes...
        now += 100
        assertFalse(queue.enqueue("s", PendingTurn("yes", "coder")))
        // ...but a genuine re-send after the window queues.
        now += PendingTurnQueue.TWIN_WINDOW_MS + 1
        assertTrue(queue.enqueue("s", PendingTurn("yes", "coder")))
        assertEquals("yes", queue.poll("s")?.text)
        assertNull(queue.poll("s"))
    }

    @Test
    fun pendingTurnQueueDedupesBySendIdAndCapsDepth() {
        val queue = PendingTurnQueue()
        assertTrue(queue.enqueue("s", PendingTurn("hi", "coder", "send-1")))
        assertFalse(queue.enqueue("s", PendingTurn("hi", "coder", "send-1")))
        assertTrue(queue.enqueue("s", PendingTurn("hi", "coder", "send-2")))
        assertEquals(2, queue.size("s"))
        repeat(PendingTurnQueue.MAX_DEPTH + 5) { i ->
            queue.enqueue("cap", PendingTurn("m$i", "coder", "id-$i"))
        }
        assertEquals(PendingTurnQueue.MAX_DEPTH, queue.size("cap"))
        // Oldest 5 dropped: their jobs get explicit Dropped
        // tombstones (audit L1), then the kept turns run in order.
        repeat(5) {
            assertTrue(
                queue.pollTurn("cap") is PendingTurnQueue.Poll.Dropped,
            )
        }
        var last: String? = null
        while (true) {
            val poll = queue.pollTurn("cap")
            if (poll !is PendingTurnQueue.Poll.Turn) break
            last = poll.turn.text
        }
        assertEquals("m${PendingTurnQueue.MAX_DEPTH + 4}", last)
    }

    @Test
    fun pendingTurnQueueConcurrentEnqueuePollLosesNothingSilently() {
        // Producers and consumers truly interleave (audit L9): every
        // send is accounted for as a consumed turn or an explicit
        // cap-drop tombstone, never silently lost or duplicated.
        val queue = PendingTurnQueue()
        val consumed = java.util.Collections.synchronizedSet(HashSet<String>())
        val dropped = java.util.concurrent.atomic.AtomicInteger(0)
        val producersDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val perThread = 250
        val producers = (0 until 4).map { t ->
            Thread {
                repeat(perThread) { i ->
                    queue.enqueue(
                        "s$t", PendingTurn("m-$t-$i", "coder", "id-$t-$i"),
                    )
                }
            }
        }
        val consumers = (0 until 4).map { t ->
            Thread {
                while (true) {
                    when (val poll = queue.pollTurn("s$t")) {
                        is PendingTurnQueue.Poll.Turn ->
                            assertTrue(consumed.add(poll.turn.sendId!!))
                        PendingTurnQueue.Poll.Dropped ->
                            dropped.incrementAndGet()
                        PendingTurnQueue.Poll.Empty -> {
                            if (producersDone.get() &&
                                queue.size("s$t") == 0
                            ) {
                                // One last poll for a tombstone that
                                // landed after the size check.
                                when (val last = queue.pollTurn("s$t")) {
                                    is PendingTurnQueue.Poll.Turn ->
                                        assertTrue(
                                            consumed.add(last.turn.sendId!!),
                                        )
                                    PendingTurnQueue.Poll.Dropped ->
                                        dropped.incrementAndGet()
                                    PendingTurnQueue.Poll.Empty -> break
                                }
                            } else {
                                Thread.yield()
                            }
                        }
                    }
                }
            }
        }
        consumers.forEach { it.start() }
        producers.forEach { it.start() }
        producers.forEach { it.join() }
        producersDone.set(true)
        consumers.forEach { it.join(10_000) }
        consumers.forEach { assertFalse(it.isAlive) }
        assertEquals(4 * perThread, consumed.size + dropped.get())
    }

    @Test
    fun keyLookupCacheTtlsAndIdentity() {
        var now = 0L
        val cache = Wiring.KeyLookupCache(nowMs = { now })
        val hash = Wiring.secretHash("sk-test-value")
        assertEquals(hash, Wiring.secretHash("sk-test-value"))
        assertFalse(hash.contains("sk-test"))
        assertNull(cache.identity(hash))
        assertFalse(cache.isNegative(hash))
        cache.rememberNegative(hash)
        assertTrue(cache.isNegative(hash))
        now += Wiring.KeyLookupCache.NEGATIVE_TTL_MS + 1
        assertFalse(cache.isNegative(hash))
        cache.rememberIdentity(
            hash, Wiring.KeyLookupCache.Identity("key-1", KeyProvider.GEMINI),
        )
        assertEquals("key-1", cache.identity(hash)?.id)
        cache.forgetIdentity(hash)
        assertNull(cache.identity(hash))
        cache.rememberSiblings(KeyProvider.GEMINI, setOf("a", "b"))
        assertEquals(setOf("a", "b"), cache.siblingIds(KeyProvider.GEMINI))
        now += Wiring.KeyLookupCache.SIBLING_TTL_MS + 1
        assertNull(cache.siblingIds(KeyProvider.GEMINI))
        cache.rememberSiblings(KeyProvider.GEMINI, setOf("a"))
        cache.invalidateProvider(KeyProvider.GEMINI)
        assertNull(cache.siblingIds(KeyProvider.GEMINI))
        assertNull(cache.snapshot(KeyProvider.GEMINI))
        assertNull(cache.hasKeys(KeyProvider.GEMINI))
    }

    @Test
    fun compactWireCountsAndStubsToolCallArguments() {
        val bigArgs = """{"path":"a.kt","content":"${"x".repeat(5_000)}"}"""
        val wire = mutableListOf(
            WireMessage.system("sys"),
            WireMessage.user("go"),
            WireMessage.assistant(
                null,
                listOf(WireToolCall("c1", "write_file", bigArgs)),
            ),
            WireMessage.toolResult("c1", "wrote"),
            WireMessage.assistant(
                null,
                listOf(WireToolCall("c2", "write_file", bigArgs)),
            ),
        )
        Wiring.compactWire(wire, maxChars = 1_000)
        // Oldest arguments stubbed to valid JSON; newest untouched.
        assertEquals("{}", wire[2].toolCalls[0].argumentsJson)
        assertEquals(bigArgs, wire[4].toolCalls[0].argumentsJson)
        // Under the cap: no-op.
        val small = mutableListOf(WireMessage.user("hi"))
        Wiring.compactWire(small, maxChars = 1_000)
        assertEquals("hi", small[0].content)
    }

    // -- pass-4 regressions -------------------------------------------------

    @Test
    fun stripHtmlApostropheInUnquotedAttributeKeepsPage() {
        // Audit M5 verified repro: used to return "".
        assertEquals(
            "hello world",
            stripHtml("<a title=don't>hello</a> world"),
        )
        assertEquals(
            "kept",
            stripHtml("<a href=https://x.example/it's>kept</a>"),
        )
        // Quoted values still honour '>' inside them.
        assertEquals(
            "quoted",
            stripHtml("<a title=\"1 > 0\">quoted</a>"),
        )
        assertEquals(
            "single",
            stripHtml("<a title='1 > 0'>single</a>"),
        )
        // htmlAttribute sees attrs after an unquoted apostrophe.
        assertEquals(
            "https://x.example/",
            htmlAttribute(
                "<a title=don't href=\"https://x.example/\">", "href",
            ),
        )
        assertTrue(htmlTagEnd("<a title=don't>hi", 0) > 0)
    }

    @Test
    fun parseSearchResultsRejectsCredentialAndPrivateUrls() {
        // Audit M6 verified repro + class-token + quoted-'>' cases.
        val html = """
            <a class="result__a" href="https://user:pass@127.0.0.1/admin">Bad1</a>
            <a class="result__a" href="https://127.0.0.1/admin">Bad2</a>
            <a class="result__a" href="https://192.168.1.1/">Bad3</a>
            <a class="result__abc" href="https://sneaky.example/">Bad4</a>
            <a class="result__a" href="https://ok.example/a>b">OkQuoted</a>
            <a class="result__a" href="https://other.example/?uddg=https%3A%2F%2Fevil.example%2F">NotDdg</a>
        """.trimIndent()
        val results = parseSearchResults(html, limit = 10)
        assertEquals(
            listOf(
                "https://ok.example/a%3Eb",
                "https://other.example/?uddg=https%3A%2F%2Fevil.example%2F",
            ),
            results.map { it.url },
        )
        assertFalse(isSearchUrlAllowed("https://user:pass@example.com/"))
        assertFalse(isSearchUrlAllowed("https://localhost/"))
        assertFalse(isSearchUrlAllowed("http://example.com/"))
        assertTrue(isSearchUrlAllowed("https://example.com/page"))
    }

    @Test
    fun parseRetryAfterSaturatesAndRejectsPlus() {
        assertEquals(
            7L * 24 * 60 * 60,
            parseRetryAfterSec("99999999999999999999", nowMs = 0L),
        )
        assertNull(parseRetryAfterSec("+120", nowMs = 0L))
        assertEquals(120L, parseRetryAfterSec("120", nowMs = 0L))
    }

    @Test
    fun classifyKeyFailureOnlyParksKeyFaults() {
        assertEquals(401, Wiring.classifyKeyFailure(401, null))
        assertEquals(403, Wiring.classifyKeyFailure(403, null))
        assertEquals(429, Wiring.classifyKeyFailure(429, null))
        assertEquals(503, Wiring.classifyKeyFailure(503, null))
        // Expired/invalid key reported as 400 records as 401 (L7).
        assertEquals(
            401,
            Wiring.classifyKeyFailure(400, "API key expired. Please renew."),
        )
        assertEquals(
            401,
            Wiring.classifyKeyFailure(400, "API_KEY_INVALID"),
        )
        // Request/model/other faults park nothing.
        for (code in listOf(400, 402, 404, 408, 422, 301, 200)) {
            assertNull(
                "code $code",
                Wiring.classifyKeyFailure(code, "some error"),
            )
        }
    }

    @Test
    fun fetchGuardRefusesSsrfShapes() {
        fun guard(url: String) =
            Wiring.fetchGuardError(java.net.URI(url), "web_fetch")
        assertNull(guard("https://example.com/page"))
        assertTrue(guard("http://example.com/") != null)
        assertTrue(guard("https://user:pass@example.com/") != null)
        assertTrue(guard("https://127.0.0.1/admin") != null)
        assertTrue(guard("https://192.168.0.1/") != null)
        assertTrue(guard("https://localhost/") != null)
        assertTrue(guard("file:///etc/passwd") != null)
        // Refusals never echo credentials.
        assertFalse(guard("https://user:pass@example.com/")!!.contains("pass"))
    }

    @Test
    fun publicOnlyDnsRefusesRebindingAnswers() {
        // Core H1: a public hostname resolving to the LAN must be
        // refused at lookup, even mixed with a public address.
        fun addr(vararg bytes: Int) = java.net.InetAddress.getByAddress(
            "rebind.example.com",
            ByteArray(bytes.size) { bytes[it].toByte() },
        )
        fun dnsOf(vararg addresses: java.net.InetAddress) =
            Wiring.publicOnlyDns(object : okhttp3.Dns {
                override fun lookup(
                    hostname: String,
                ): List<java.net.InetAddress> = addresses.toList()
            })
        // Public answers pass through untouched.
        val public = addr(93, 184, 216, 34)
        assertEquals(
            listOf(public),
            dnsOf(public).lookup("rebind.example.com"),
        )
        for (bad in listOf(
            addr(127, 0, 0, 1),
            addr(192, 168, 1, 1),
            addr(10, 0, 0, 5),
            addr(169, 254, 169, 254),
            addr(100, 64, 0, 1),
            // IPv6 loopback / unique-local.
            java.net.InetAddress.getByAddress(
                "rebind.example.com",
                ByteArray(16).also { it[15] = 1 },
            ),
            java.net.InetAddress.getByAddress(
                "rebind.example.com",
                ByteArray(16).also { it[0] = 0xFD.toByte() },
            ),
        )) {
            for (dns in listOf(dnsOf(bad), dnsOf(public, bad))) {
                try {
                    dns.lookup("rebind.example.com")
                    fail("non-public answer must be refused: $bad")
                } catch (e: java.net.UnknownHostException) {
                    // Host named, resolved LAN address never echoed.
                    assertTrue(e.message!!.contains("rebind.example.com"))
                    assertFalse(e.message!!.contains(bad.hostAddress))
                }
            }
        }
        // Empty answer fails closed too.
        try {
            dnsOf().lookup("rebind.example.com")
            fail("empty answer must be refused")
        } catch (e: java.net.UnknownHostException) {
            // expected
        }
    }

    private class FakeLookup(
        var blocked: Boolean = false,
        val rows: MutableMap<String, StoredKey> = HashMap(),
    ) : Wiring.SentKeyLookup {
        var byValueScans = 0
        override fun stored(id: String): StoredKey? =
            if (blocked) null else rows[id]
        override fun storedByValue(
            value: String,
            provider: KeyProvider?,
        ): StoredKey? {
            byValueScans++
            if (blocked) return null
            return rows.values.firstOrNull {
                it.value == value &&
                    (provider == null || it.provider == provider)
            }
        }
        override fun isScopeBlocked(): Boolean = blocked
    }

    @Test
    fun resolveSentKeyScopeBlockedMissIsNotNegativeCached() {
        var now = 0L
        val cache = Wiring.KeyLookupCache(nowMs = { now })
        val secret = "sk-test-secret-value"
        val row = StoredKey(
            id = "key-uuid-1",
            provider = KeyProvider.GEMINI,
            value = secret,
            group = "",
            label = "",
            addedAtMs = 0L,
            disabled = false,
        )
        val lookup = FakeLookup(blocked = true, rows = hashMapOf(row.id to row))
        // During the scoping window: unresolvable, but NOT cached.
        assertNull(Wiring.resolveSentKey(lookup, cache, secret))
        assertFalse(cache.isNegative(Wiring.secretHash(secret)))
        // Sign-in completes: the very next call resolves + counts.
        lookup.blocked = false
        assertEquals(row.id, Wiring.resolveSentKey(lookup, cache, secret)?.id)
        // Identity cache: second resolve needs no by-value scan.
        val scans = lookup.byValueScans
        assertEquals(row.id, Wiring.resolveSentKey(lookup, cache, secret)?.id)
        assertEquals(scans, lookup.byValueScans)
        // A true keyless token negative-caches, but only briefly.
        assertNull(Wiring.resolveSentKey(lookup, cache, "keyless-token"))
        assertTrue(cache.isNegative(Wiring.secretHash("keyless-token")))
        now += Wiring.KeyLookupCache.NEGATIVE_TTL_MS + 1
        assertFalse(cache.isNegative(Wiring.secretHash("keyless-token")))
        assertEquals(2_000L, Wiring.KeyLookupCache.NEGATIVE_TTL_MS)
    }

    @Test
    fun keyLookupCacheEmptyAndFalseExpireFastAndSecretsEvict() {
        var now = 0L
        val cache = Wiring.KeyLookupCache(nowMs = { now })
        val entry = KeyEntry(
            providerId = "gemini", secret = "sk-x", id = "key-1",
        )
        cache.rememberSnapshot(KeyProvider.GEMINI, listOf(entry))
        cache.rememberSnapshot(KeyProvider.GROQ, emptyList())
        cache.rememberHasKeys(KeyProvider.GROQ, false)
        cache.rememberHasKeys(KeyProvider.GEMINI, true)
        // Empty/false expire after EMPTY_TTL (just-added key visible).
        now += Wiring.KeyLookupCache.EMPTY_TTL_MS + 1
        assertNull(cache.snapshot(KeyProvider.GROQ))
        assertNull(cache.hasKeys(KeyProvider.GROQ))
        assertEquals(true, cache.hasKeys(KeyProvider.GEMINI))
        assertEquals(1, cache.snapshot(KeyProvider.GEMINI)?.size)
        // Success invalidates the secret snapshot for re-ordering.
        cache.invalidateSnapshot(KeyProvider.GEMINI)
        assertNull(cache.snapshot(KeyProvider.GEMINI))
        // Expired secret snapshots evict on any cache access (M3).
        cache.rememberSnapshot(KeyProvider.GEMINI, listOf(entry))
        now += Wiring.KeyLookupCache.SNAPSHOT_TTL_MS + 1
        cache.rememberHasKeys(KeyProvider.GROQ, true)
        assertNull(cache.snapshot(KeyProvider.GEMINI))
    }

    @Test
    fun pendingTurnQueueExpiryAndRemoveLastIdentical() {
        var now = 0L
        val queue = PendingTurnQueue(nowMs = { now })
        assertTrue(queue.enqueue("s", PendingTurn("yes", "coder", "id-1")))
        assertTrue(queue.enqueue("s", PendingTurn("yes", "coder", "id-2")))
        // Blank sendId removes the LAST identical turn (L1).
        assertTrue(queue.remove("s", "yes", null))
        assertEquals("id-1", queue.poll("s")?.sendId)
        // Send-id dedupe expires: same id after retention queues.
        now += PendingTurnQueue.SEND_ID_RETENTION_MS + 1
        assertTrue(queue.enqueue("s", PendingTurn("yes", "coder", "id-1")))
        assertEquals("id-1", queue.poll("s")?.sendId)
    }

    // -- pass 5 core fixes ------------------------------------------------

    @Test
    fun activeEngineRegistryKindScopedCancel() {
        val cancelled = ArrayList<String>()
        val registry = ActiveEngineRegistry<String>(
            isRunning = { true },
            cancel = { cancelled.add(it) },
        )
        registry.register("s", "typed", EngineKind.TYPED)
        registry.register("s", "live", EngineKind.LIVE)
        // Ending the call cancels only the live turn (M2).
        assertTrue(registry.cancel("s", EngineKind.LIVE))
        assertEquals(listOf("live"), cancelled)
        assertTrue(registry.isRunning("s", EngineKind.TYPED))
        // Typed Stop cancels only the typed turn.
        assertTrue(registry.cancel("s", EngineKind.TYPED))
        assertEquals(listOf("live", "typed"), cancelled)
        // Delete (null kind) cancels both; unknown session: false.
        assertTrue(registry.cancel("s"))
        assertFalse(registry.cancel("nope"))
        registry.unregister("s", "typed")
        assertEquals(1, registry.size("s"))
        registry.unregister("s", "live")
        assertEquals(0, registry.size("s"))
        assertFalse(registry.isRunning("s"))
    }

    @Test
    fun activeEngineRegistryConcurrentRegisterUnregister() {
        // M1: concurrent register/unregister for one session must
        // never lose a live registration.
        val registry = ActiveEngineRegistry<Int>(
            isRunning = { true },
            cancel = {},
        )
        val threads = (0 until 8).map { t ->
            Thread {
                repeat(500) { i ->
                    // Offset so loop ids never collide with the
                    // final LIVE ids below (thread 0's loop ids
                    // 0..499 used to unregister other threads'
                    // final registrations 1..7 — CI run 28).
                    val id = (t + 1) * 100_000 + i
                    registry.register("s", id, EngineKind.TYPED)
                    registry.unregister("s", id)
                }
                registry.register("s", t, EngineKind.LIVE)
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(8, registry.size("s"))
    }

    @Test
    fun liveReplyMetaStashOverlapAndMismatch() {
        var now = 1_000L
        val stash = LiveReplyMetaStash(nowMs = { now })
        fun meta(text: String, trains: Boolean) = LiveReplyMeta(
            sessionId = "s", text = text, options = emptyList(),
            trainsOnPrompts = trains, isError = false, atMs = now,
        )
        // Overlapping turns: second offer must not evict the first,
        // and consuming the first must not discard the second (M7).
        stash.offer(meta("first", trains = true))
        stash.offer(meta("second", trains = false))
        assertEquals(true, stash.consume("first")?.trainsOnPrompts)
        assertEquals(false, stash.consume("second")?.trainsOnPrompts)
        // Mismatch keeps the stash for its real reply.
        stash.offer(meta("real", trains = true))
        assertNull(stash.consume("unrelated"))
        assertEquals(true, stash.consume("real")?.trainsOnPrompts)
        // Stale metas never label a later reply.
        stash.offer(meta("old", trains = true))
        now += LiveReplyMetaStash.FRESH_MS + 1
        assertNull(stash.consume("old"))
    }

    @Test
    fun handledResumeJobsExpire() {
        var now = 0L
        val handled = HandledResumeJobs(nowMs = { now })
        assertTrue(handled.tryAcquire("job"))
        assertFalse(handled.tryAcquire("job"))
        handled.release("job")
        assertTrue(handled.tryAcquire("job"))
        // Never released (runner never ran): expires (L6).
        now += HandledResumeJobs.TTL_MS + 1
        assertTrue(handled.tryAcquire("job"))
    }

    @Test
    fun pendingTurnQueueRemoveAllClearsTombstone() {
        val queue = PendingTurnQueue(nowMs = { 0L })
        repeat(PendingTurnQueue.MAX_DEPTH + 2) { i ->
            queue.enqueue("s", PendingTurn("m$i", "coder", "id-$i"))
        }
        // Cancel/delete dequeues the jobs AND the tombstones (M8):
        // the next send must run, not fail as cap-dropped.
        queue.removeAll("s")
        assertTrue(
            queue.enqueue("s", PendingTurn("next", "coder", "id-next")),
        )
        val polled = queue.pollTurn("s")
        assertTrue(polled is PendingTurnQueue.Poll.Turn)
        assertEquals(
            "next",
            (polled as PendingTurnQueue.Poll.Turn).turn.text,
        )
    }

    @Test
    fun cooldownDebouncerWritesSnapshotArrivingDuringWrite() {
        // M3/net M2 lost-update: a snapshot scheduled while a write
        // is in flight must still be written.
        val written = java.util.Collections.synchronizedList(
            ArrayList<String>(),
        )
        val writeStarted = java.util.concurrent.CountDownLatch(1)
        val releaseWrite = java.util.concurrent.CountDownLatch(1)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() +
                kotlinx.coroutines.Dispatchers.IO,
        )
        val debouncer = CooldownPersistDebouncer(scope, 10L) { snap ->
            val tag = snap.keys.single()
            if (tag == "first") {
                writeStarted.countDown()
                releaseWrite.await(30, java.util.concurrent.TimeUnit.SECONDS)
            }
            written.add(tag)
        }
        fun snap(tag: String): Map<String, Map<String, Any>> =
            mapOf(tag to mapOf("parkedUntilMs" to 1L))
        debouncer.schedule(snap("first"))
        assertTrue(
            "first write never started",
            writeStarted.await(30, java.util.concurrent.TimeUnit.SECONDS),
        )
        // Arrives during the write: previously lost forever.
        debouncer.schedule(snap("second"))
        releaseWrite.countDown()
        val deadline = System.currentTimeMillis() + 30_000
        while (written.size < 2 &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(listOf("first", "second"), written.toList())
        // And a later schedule after idle still writes (job handle
        // was cleared atomically with the empty check).
        debouncer.schedule(snap("third"))
        val deadline2 = System.currentTimeMillis() + 30_000
        while (written.size < 3 &&
            System.currentTimeMillis() < deadline2
        ) {
            Thread.sleep(10)
        }
        assertEquals(listOf("first", "second", "third"), written.toList())
    }

    @Test
    fun normalizeCooldownJsonCapsAndNormalises() {
        // M4 minimal parity: core-Json normalisation + size cap
        // before net MiniJson ever sees the stored string.
        assertEquals(
            """{"k":{"parkedUntilMs":5}}""",
            Wiring.normalizeCooldownJsonForRestore(
                """{ "k" : { "parkedUntilMs" : 5 } }""",
            ),
        )
        assertNull(Wiring.normalizeCooldownJsonForRestore(null))
        assertNull(Wiring.normalizeCooldownJsonForRestore("{not json"))
        assertNull(Wiring.normalizeCooldownJsonForRestore("[1,2]"))
        assertNull(
            Wiring.normalizeCooldownJsonForRestore(
                "x".repeat(Wiring.MAX_COOLDOWN_JSON_CHARS + 1),
            ),
        )
    }

    @Test
    fun sliceTrainsLabelFromPartialStream() {
        // net M1: trains lane emitted then failed mid-stream.
        val partial = PartialStreamException(
            ApiException("kilo", "m", 500, "boom"),
            trainsOnPrompts = true,
        )
        assertTrue(Wiring.sliceTrainsOnPrompts(partial, false))
        assertTrue(Wiring.sliceTrainsOnPrompts(partial, true))
        val plain = PartialStreamException(
            ApiException("gemini", "m", 500, "boom"),
            trainsOnPrompts = false,
        )
        assertFalse(Wiring.sliceTrainsOnPrompts(plain, false))
        assertTrue(
            Wiring.sliceTrainsOnPrompts(RuntimeException("x"), true),
        )
    }

    @Test
    fun stripHtmlRawTextEdges() {
        // L3: </scriptx> does not close a script; <script/> drops
        // nothing; title/textarea content is not visible text.
        assertEquals(
            "kept",
            stripHtml(
                "<script>var a=1;</scriptx>still code</script>kept",
            ),
        )
        assertEquals("after", stripHtml("<script/>after"))
        assertEquals(
            "body",
            stripHtml(
                "<title>Page Title</title><textarea>draft</textarea>body",
            ),
        )
    }

    @Test
    fun parseSearchResultsAnchorBoundaryAndDedupe() {
        // L2: <article> is not an anchor and must not swallow the
        // real result link after it; duplicate URLs dedupe.
        val html = """
            <article class="result__a" href="https://example.com/x">
              <a class="result__a" href="https://example.com/a">A</a>
              <a class="result__a" href="https://example.com/a">A dup</a>
              <a class="result__a" href="https://example.com/b">B</a>
            </article>
        """.trimIndent()
        val results = parseSearchResults(html, limit = 5)
        assertEquals(
            listOf("https://example.com/a", "https://example.com/b"),
            results.map { it.url },
        )
    }

    @Test
    fun looksBinaryAndScrubSecret() {
        assertFalse(Wiring.looksBinary("hello\nworld".toByteArray()))
        assertTrue(
            Wiring.looksBinary(byteArrayOf(0x68, 0x00, 0x69)),
        )
        // Late binary past the old 1 KB head check (L1).
        val late = ByteArray(4096) { 'a'.code.toByte() }
        late[3000] = 0
        assertTrue(Wiring.looksBinary(late))
        // L9: exact, URL-encoded and JSON-escaped echoes scrubbed.
        val secret = "sk-a/b c"
        assertEquals(
            "key *** bad",
            Wiring.scrubSecret("key $secret bad", secret),
        )
        assertFalse(
            Wiring.scrubSecret("key sk-a%2Fb+c bad", secret)
                .contains("sk-a"),
        )
        assertFalse(
            Wiring.scrubSecret("key sk-a\\/b c bad", secret)
                .contains("sk-a"),
        )
    }

    @Test
    fun keyLookupCacheUsableAndBoundedEviction() {
        var now = 0L
        val cache = Wiring.KeyLookupCache(nowMs = { now })
        cache.rememberUsable(KeyProvider.GEMINI, true)
        cache.rememberUsable(KeyProvider.GROQ, false)
        assertEquals(true, cache.usable(KeyProvider.GEMINI))
        now += Wiring.KeyLookupCache.EMPTY_TTL_MS + 1
        assertNull(cache.usable(KeyProvider.GROQ))
        assertEquals(true, cache.usable(KeyProvider.GEMINI))
        cache.invalidateProvider(KeyProvider.GEMINI)
        assertNull(cache.usable(KeyProvider.GEMINI))
        // L8: crossing the cap evicts a slice, not everything.
        val big = Wiring.KeyLookupCache(nowMs = { now })
        repeat(Wiring.KeyLookupCache.MAX_IDENTITIES + 50) { i ->
            big.rememberIdentity(
                "h$i",
                Wiring.KeyLookupCache.Identity("id$i", KeyProvider.GEMINI),
            )
        }
        val retained = (0..Wiring.KeyLookupCache.MAX_IDENTITIES + 49)
            .count { big.identity("h$it") != null }
        assertTrue("retained=$retained", retained > 800)
        assertTrue(
            "retained=$retained",
            retained <= Wiring.KeyLookupCache.MAX_IDENTITIES,
        )
    }
}
