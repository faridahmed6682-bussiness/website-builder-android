package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.core.ActiveEngineRegistry
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.EngineKind
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.LiveReplyMeta
import com.farid.websitebuilder.core.LiveReplyMetaStash
import com.farid.websitebuilder.core.PendingTurn
import com.farid.websitebuilder.core.PendingTurnQueue
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.capBroadcastText
import com.farid.websitebuilder.core.capChars
import com.farid.websitebuilder.core.double
import com.farid.websitebuilder.core.objMap
import com.farid.websitebuilder.core.toolBroadcastStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Regressions for the core App/Prefs/Models/Json fix pass: queue
 * tombstone ownership, surrogate-safe caps, tool-chip status,
 * registry fault isolation, Prefs normalisation/sign-out residue,
 * and Json builder depth / Sequence / map-accessor edges.
 */
class CoreFixPass6Test {

    // -- PendingTurnQueue tombstones ------------------------------------

    private fun overflowedQueue(): PendingTurnQueue {
        val queue = PendingTurnQueue(nowMs = { 0L })
        repeat(PendingTurnQueue.MAX_DEPTH + 1) { i ->
            queue.enqueue("s", PendingTurn("m$i", "coder", "id-$i"))
        }
        return queue
    }

    @Test
    fun boundPollConsumesOnlyItsOwnTombstone() {
        val queue = overflowedQueue()
        val last = PendingTurnQueue.MAX_DEPTH
        // A surviving bound job gets its own turn...
        val surviving = queue.pollTurn("s", "id-$last")
        assertTrue(surviving is PendingTurnQueue.Poll.Turn)
        // ...the dropped job polls bound, finds nothing (persisted
        // fallback in App), and consumes ITS tombstone...
        assertTrue(
            queue.pollTurn("s", "id-0") is PendingTurnQueue.Poll.Empty,
        )
        // ...so the next unbound poll runs the oldest kept turn
        // instead of failing as cap-dropped.
        val next = queue.pollTurn("s")
        assertTrue(next is PendingTurnQueue.Poll.Turn)
        assertEquals(
            "m1",
            (next as PendingTurnQueue.Poll.Turn).turn.text,
        )
    }

    @Test
    fun rejectedDroppedSendClearsItsTombstone() {
        val queue = overflowedQueue()
        // Queue-full rejection for the already-dropped send.
        assertTrue(queue.removeBySendId("id-0"))
        val next = queue.pollTurn("s")
        assertTrue(next is PendingTurnQueue.Poll.Turn)
        assertEquals(
            "m1",
            (next as PendingTurnQueue.Poll.Turn).turn.text,
        )
        // Same via remove(text, sendId) on a fresh overflow.
        val queue2 = overflowedQueue()
        assertTrue(queue2.remove("s", "m0", "id-0"))
        assertTrue(
            queue2.pollTurn("s") is PendingTurnQueue.Poll.Turn,
        )
    }

    @Test
    fun twinDedupeRespectsPreAuthorisation() {
        val queue = PendingTurnQueue(nowMs = { 0L })
        assertTrue(
            queue.enqueue(
                "s",
                PendingTurn("go", "coder", null, false),
            ),
        )
        // Same text/mode inside the twin window but the approve
        // toggle changed: a genuine second send, not the broadcast
        // twin — its pre-authorisation must not be swallowed.
        assertTrue(
            queue.enqueue(
                "s",
                PendingTurn("go", "coder", null, true),
            ),
        )
        assertEquals(2, queue.size("s"))
        // A true twin (identical payload) still dedupes.
        assertFalse(
            queue.enqueue(
                "s",
                PendingTurn("go", "coder", null, true),
            ),
        )
    }

    // -- caps / status / registry / stash --------------------------------

    @Test
    fun capsNeverSplitSurrogatePairs() {
        val emoji = "a\uD83D\uDE00b" // a + 😀 + b
        assertEquals("a", capChars(emoji, 2))
        assertEquals("a\uD83D\uDE00", capChars(emoji, 3))
        assertEquals("", capChars(emoji, -5))
        assertEquals(emoji, capChars(emoji, 99))
        val capped = capBroadcastText(emoji, 2)
        assertTrue(capped.startsWith("a\n"))
        assertFalse(capped.any { it.isHighSurrogate() })
    }

    @Test
    fun cancelledToolBroadcastsAsCancelled() {
        assertEquals(
            "running",
            toolBroadcastStatus(true, ToolCallStatus.RUNNING),
        )
        assertEquals(
            "done",
            toolBroadcastStatus(false, ToolCallStatus.SUCCEEDED),
        )
        assertEquals(
            "failed",
            toolBroadcastStatus(false, ToolCallStatus.FAILED),
        )
        // Cancelled is its own wire value end-to-end: the
        // receiver sets cancelled=true and the card renders
        // ⊘ Cancelled, never ✕ Failed or ✓ Done.
        assertEquals(
            "cancelled",
            toolBroadcastStatus(false, ToolCallStatus.CANCELLED),
        )
        assertEquals("done", toolBroadcastStatus(false, null))
    }

    @Test
    fun registryFaultInOneEngineDoesNotBlockOthers() {
        val cancelled = ArrayList<String>()
        val registry = ActiveEngineRegistry<String>(
            isRunning = { engine ->
                if (engine == "bad") error("boom") else true
            },
            cancel = { engine ->
                if (engine == "throws") error("boom")
                cancelled.add(engine)
            },
        )
        registry.register("s", "bad", EngineKind.TYPED)
        registry.register("s", "throws", EngineKind.TYPED)
        registry.register("s", "good", EngineKind.TYPED)
        assertTrue(registry.cancel("s"))
        assertEquals(listOf("good"), cancelled)
        assertTrue(registry.isRunning("s"))
    }

    @Test
    fun liveReplyMetaFutureTimestampStaysFresh() {
        var now = 10_000L
        val stash = LiveReplyMetaStash(nowMs = { now })
        stash.offer(
            LiveReplyMeta(
                sessionId = "s", text = "reply",
                options = emptyList(), trainsOnPrompts = true,
                isError = false, atMs = now + 5_000L,
            ),
        )
        // Clock moved backwards after the offer: still in flight.
        now -= 1_000L
        assertEquals(true, stash.consume("reply")?.trainsOnPrompts)
    }

    @Test
    fun blankSessionCannotArmLivePreAuthorisation() {
        App.armLivePreAuthorizedEdits("")
        assertFalse(App.consumeLivePreAuthorizedEdits(""))
        App.armLivePreAuthorizedEdits("chat-pass6")
        assertTrue(App.consumeLivePreAuthorizedEdits("chat-pass6"))
        // Consumed once only.
        assertFalse(App.consumeLivePreAuthorizedEdits("chat-pass6"))
    }

    // -- Prefs ------------------------------------------------------------

    private class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as String? ?: defValue
        override fun getStringSet(
            key: String,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = defValue
        override fun getLong(key: String, defValue: Long): Long = defValue
        override fun getFloat(key: String, defValue: Float): Float =
            defValue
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
            private val puts = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            override fun putString(key: String, value: String?) = apply {
                puts[key] = value
            }
            override fun putStringSet(
                key: String,
                values: MutableSet<String>?,
            ) = apply { puts[key] = values }
            override fun putInt(key: String, value: Int) = apply {
                puts[key] = value
            }
            override fun putLong(key: String, value: Long) = apply {
                puts[key] = value
            }
            override fun putFloat(key: String, value: Float) = apply {
                puts[key] = value
            }
            override fun putBoolean(key: String, value: Boolean) =
                apply { puts[key] = value }
            override fun remove(key: String) = apply {
                removals.add(key)
            }
            override fun clear() = apply { removals.addAll(values.keys) }
            override fun commit(): Boolean {
                flush()
                return true
            }
            override fun apply() = flush()
            private fun flush() {
                removals.forEach { values.remove(it) }
                values.putAll(puts)
            }
        }
    }

    @Test
    fun prefsNormalisesPaddedValues() {
        val fake = FakePrefs()
        val prefs = Prefs(fake)
        prefs.accountEmail = "  a@example.com "
        assertEquals("a@example.com", prefs.accountEmail)
        assertTrue(prefs.isSignedIn)
        prefs.activeSessionId = " chat-1 "
        assertEquals("chat-1", prefs.activeSessionId)
        prefs.setPinnedModel(" gemini ", " model-x ")
        assertEquals("gemini", prefs.pinnedModelProvider)
        assertEquals("model-x", prefs.pinnedModelId)
        prefs.setPinnedModel("  ", "model-x")
        assertEquals("", prefs.pinnedModelProvider)
        assertEquals("", prefs.pinnedModelId)
        // Stored mode with case/whitespace drift still reads back.
        fake.values["agent_mode"] = " search "
        assertEquals(AgentMode.SEARCH, prefs.agentMode)
        // Unknown tab names never leak to callers.
        fake.values["last_tab"] = "nope"
        assertEquals(Prefs.TAB_CHAT, prefs.lastTab)
        prefs.lastTab = "nope"
        assertEquals(Prefs.TAB_CHAT, prefs.lastTab)
        prefs.lastTab = Prefs.TAB_BROWSER
        assertEquals(Prefs.TAB_BROWSER, prefs.lastTab)
    }

    @Test
    fun prefsCapsAndSignOutClearsCustomInstruction() {
        val prefs = Prefs(FakePrefs())
        prefs.assistantName = "  " + "x".repeat(300) + "  "
        assertEquals(200, prefs.assistantName.length)
        // Cap must not split the emoji straddling the limit.
        prefs.customInstruction =
            "y".repeat(1_999) + "\uD83D\uDE00" + "z"
        assertEquals(1_999, prefs.customInstruction.length)
        assertFalse(
            prefs.customInstruction.any { it.isHighSurrogate() },
        )
        prefs.accountEmail = "a@example.com"
        prefs.setPinnedModel("gemini", "model-x")
        prefs.clearAccount()
        // Per-account instruction goes; device pin stays.
        assertEquals("", prefs.customInstruction)
        assertEquals("gemini", prefs.pinnedModelProvider)
    }

    // -- Json / Models ------------------------------------------------------

    @Test
    fun jsonBuildersEnforceDepthAtBuildTime() {
        fun nestedLists(depth: Int): Any =
            if (depth == 1) listOf(1) else listOf(nestedLists(depth - 1))
        // Builder container + 255 nested = 256: allowed, stringifies.
        val ok = Json.obj("a" to nestedLists(255))
        assertTrue(Json.stringify(ok).startsWith("{\"a\":[[["))
        assertTrue(Json.stringify(Json.arr(nestedLists(255))).isNotEmpty())
        // One deeper must fail at build, not at stringify.
        try {
            Json.obj("a" to nestedLists(256))
            fail("expected depth rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            Json.arr(nestedLists(256))
            fail("expected depth rejection")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun jsonSequenceSerialisesAsArray() {
        assertEquals("[1,2,3]", Json.stringify(sequenceOf(1, 2, 3)))
        assertEquals(
            "{\"xs\":[\"a\",\"b\"]}",
            Json.stringify(mapOf("xs" to sequenceOf("a", "b"))),
        )
        assertEquals(
            "[1,2]",
            Json.stringify(Json.fromPlain(sequenceOf(1, 2))),
        )
    }

    @Test
    fun jsonMapAccessorsRejectNonFiniteAndNonStringKeys() {
        val map = mapOf<String, Any?>(
            "inf" to Double.POSITIVE_INFINITY,
            "ok" to 1.5,
            "bad" to mapOf(1 to "x"),
            "good" to mapOf("k" to "v"),
        )
        assertEquals(9.0, map.double("inf", 9.0), 0.0)
        assertEquals(1.5, map.double("ok", 9.0), 0.0)
        assertNull(map.objMap("bad"))
        assertEquals(mapOf("k" to "v"), map.objMap("good"))
    }

    @Test
    fun chatMessageDurationClampsAtZero() {
        assertEquals(
            0L,
            ChatMessage(id = "m", durationMs = -50L).durationMsClamped,
        )
        assertEquals(
            50L,
            ChatMessage(id = "m", durationMs = 50L).durationMsClamped,
        )
    }
}
