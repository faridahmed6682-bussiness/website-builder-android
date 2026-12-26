package com.farid.websitebuilder

import com.farid.websitebuilder.features.BroadcastCompare
import com.farid.websitebuilder.features.BroadcastKind
import com.farid.websitebuilder.features.BroadcastResult
import com.farid.websitebuilder.features.BroadcastTarget
import com.farid.websitebuilder.features.Note
import com.farid.websitebuilder.features.NotesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Broadcast/compare + notes pure logic. JVM only — no Android, no org.json.
 */
class BroadcastNotesTest {

    private fun target(id: String, label: String = id) =
        BroadcastTarget(id = id, label = label, kind = BroadcastKind.MODEL)

    private fun result(
        id: String,
        text: String,
        ok: Boolean = true,
        latencyMs: Long = 100L,
    ) = BroadcastResult(
        targetId = id,
        label = id,
        text = if (ok) text else "",
        ok = ok,
        error = if (ok) null else "ভুল",
        latencyMs = latencyMs,
    )

    // ---- BroadcastCompare: validation ----

    @Test
    fun validateAcceptsTwoToFourTargets() {
        assertTrue(BroadcastCompare.validateTargets(listOf(target("a"), target("b"))).ok)
        assertTrue(
            BroadcastCompare.validateTargets(
                listOf(target("a"), target("b"), target("c"), target("d")),
            ).ok,
        )
    }

    @Test
    fun validateRejectsTooFewAndTooMany() {
        val one = BroadcastCompare.validateTargets(listOf(target("a")))
        assertFalse(one.ok)
        assertNotNull(one.errorBn)
        val five = BroadcastCompare.validateTargets(
            listOf(target("a"), target("b"), target("c"), target("d"), target("e")),
        )
        assertFalse(five.ok)
        assertNotNull(five.errorBn)
        assertFalse(BroadcastCompare.validateTargets(emptyList()).ok)
    }

    @Test
    fun validateDedupesByIdKeepingFirstAndDropsBlanks() {
        val v = BroadcastCompare.validateTargets(
            listOf(
                target(" a ", "প্রথম"),
                target("a", "দ্বিতীয়"),
                target("  ", "খালি"),
                target("b"),
            ),
        )
        assertTrue(v.ok)
        assertEquals(listOf("a", "b"), v.targets.map { it.id })
        assertEquals("প্রথম", v.targets[0].label)
    }

    @Test
    fun validateFallsBackToIdForBlankLabelAndCapsLabel() {
        val v = BroadcastCompare.validateTargets(
            listOf(target("a", "   "), target("b", "x".repeat(200))),
        )
        assertEquals("a", v.targets[0].label)
        assertEquals(BroadcastCompare.MAX_LABEL_CHARS, v.targets[1].label.length)
    }

    @Test
    fun capPromptTrimsAndCaps() {
        assertEquals("হ্যালো", BroadcastCompare.capPrompt("  হ্যালো  "))
        val long = "ক".repeat(BroadcastCompare.MAX_PROMPT_CHARS + 500)
        assertEquals(BroadcastCompare.MAX_PROMPT_CHARS, BroadcastCompare.capPrompt(long).length)
        assertNotNull(BroadcastCompare.promptErrorBn("   "))
        assertNull(BroadcastCompare.promptErrorBn("প্রশ্ন"))
    }

    // ---- BroadcastCompare: runBroadcast ----

    @Test
    fun runBroadcastCollectsAllInOrder() {
        val results = BroadcastCompare.runBroadcast(
            prompt = "রাজধানী কী?",
            targets = listOf(target("a", "মডেল এ"), target("b", "মডেল বি")),
            sender = { t, _ -> Result.success("${t.id}-উত্তর") },
        )
        assertEquals(2, results.size)
        assertTrue(results.all { it.ok })
        assertEquals("a-উত্তর", results[0].text)
        assertEquals("মডেল বি", results[1].label)
        assertNull(results[0].error)
    }

    @Test
    fun runBroadcastIsolatesFailureResultAndException() {
        val results = BroadcastCompare.runBroadcast(
            prompt = "প্রশ্ন",
            targets = listOf(target("a"), target("b"), target("c")),
            sender = { t, _ ->
                when (t.id) {
                    "a" -> Result.failure(RuntimeException("লিমিট শেষ"))
                    "b" -> throw IllegalStateException("নেটওয়ার্ক ভুল")
                    else -> Result.success("ঠিক আছে")
                }
            },
        )
        assertEquals(3, results.size)
        assertFalse(results[0].ok)
        assertEquals("লিমিট শেষ", results[0].error)
        assertFalse(results[1].ok)
        assertEquals("নেটওয়ার্ক ভুল", results[1].error)
        assertTrue(results[2].ok)
        assertEquals("ঠিক আছে", results[2].text)
    }

    @Test
    fun runBroadcastBlankAnswerCountsAsFailure() {
        val results = BroadcastCompare.runBroadcast(
            prompt = "প্রশ্ন",
            targets = listOf(target("a"), target("b")),
            sender = { t, _ -> Result.success(if (t.id == "a") "  " else "উত্তর") },
        )
        assertFalse(results[0].ok)
        assertNotNull(results[0].error)
        assertTrue(results[1].ok)
    }

    @Test
    fun runBroadcastMeasuresLatencyWithInjectedClock() {
        var now = 1_000L
        val results = BroadcastCompare.runBroadcast(
            prompt = "প্রশ্ন",
            targets = listOf(target("a"), target("b")),
            sender = { _, _ ->
                now += 250L
                Result.success("উত্তর")
            },
            clock = { now },
        )
        assertEquals(250L, results[0].latencyMs)
        assertEquals(250L, results[1].latencyMs)
    }

    @Test
    fun runBroadcastClampsNegativeLatency() {
        var now = 5_000L
        val results = BroadcastCompare.runBroadcast(
            prompt = "প্রশ্ন",
            targets = listOf(target("a"), target("b")),
            sender = { _, _ ->
                now -= 100L
                Result.success("উত্তর")
            },
            clock = { now },
        )
        assertEquals(0L, results[0].latencyMs)
    }

    @Test
    fun runBroadcastSendsCappedPrompt() {
        var seenLength = -1
        BroadcastCompare.runBroadcast(
            prompt = "ক".repeat(BroadcastCompare.MAX_PROMPT_CHARS + 10),
            targets = listOf(target("a"), target("b")),
            sender = { _, prompt ->
                seenLength = prompt.length
                Result.success("উত্তর")
            },
        )
        assertEquals(BroadcastCompare.MAX_PROMPT_CHARS, seenLength)
    }

    @Test
    fun runBroadcastThrowsOnBlankPromptOrBadTargets() {
        try {
            BroadcastCompare.runBroadcast("  ", listOf(target("a"), target("b"))) { _, _ ->
                Result.success("x")
            }
            fail("blank prompt should throw")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            BroadcastCompare.runBroadcast("প্রশ্ন", listOf(target("a"))) { _, _ ->
                Result.success("x")
            }
            fail("single target should throw")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // ---- BroadcastCompare: summarize ----

    @Test
    fun summarizePicksLongestShortestFastest() {
        val summary = BroadcastCompare.summarize(
            listOf(
                result("a", "ছোট", latencyMs = 300L),
                result("b", "অনেক লম্বা উত্তর এখানে", latencyMs = 900L),
                result("c", "মাঝারি উত্তর", latencyMs = 50L),
                result("d", "", ok = false),
            ),
        )
        assertEquals(4, summary.total)
        assertEquals(3, summary.succeeded)
        assertEquals(1, summary.failed)
        assertEquals("b", summary.longest?.targetId)
        assertEquals("a", summary.shortest?.targetId)
        assertEquals("c", summary.fastest?.targetId)
        assertFalse(summary.allSame)
        assertTrue(summary.averageChars > 0)
    }

    @Test
    fun summarizeDetectsAllSameIgnoringCaseAndWhitespace() {
        val summary = BroadcastCompare.summarize(
            listOf(
                result("a", "Dhaka is the capital"),
                result("b", "  dhaka   is the\ncapital "),
            ),
        )
        assertTrue(summary.allSame)
        assertTrue(summary.agreementNoteBn.contains("একই"))
    }

    @Test
    fun summarizeDetectsMajorityAgreement() {
        val summary = BroadcastCompare.summarize(
            listOf(
                result("a", "একই উত্তর"),
                result("b", "একই উত্তর"),
                result("c", "আলাদা উত্তর"),
            ),
        )
        assertFalse(summary.allSame)
        assertTrue(summary.agreementNoteBn.contains("বেশিরভাগ"))
    }

    @Test
    fun summarizeAllDifferentAndNoneSucceeded() {
        val different = BroadcastCompare.summarize(
            listOf(result("a", "এক"), result("b", "দুই")),
        )
        assertTrue(different.agreementNoteBn.contains("আলাদা"))

        val none = BroadcastCompare.summarize(
            listOf(result("a", "", ok = false), result("b", "", ok = false)),
        )
        assertEquals(0, none.succeeded)
        assertEquals(2, none.failed)
        assertNull(none.longest)
        assertNull(none.shortest)
        assertNull(none.fastest)
        assertEquals(0, none.averageChars)
    }

    @Test
    fun summarizeSingleSuccessAndEmpty() {
        val single = BroadcastCompare.summarize(
            listOf(result("a", "উত্তর"), result("b", "", ok = false)),
        )
        assertEquals(1, single.succeeded)
        assertTrue(single.agreementNoteBn.contains("একটি"))

        val empty = BroadcastCompare.summarize(emptyList())
        assertEquals(0, empty.total)
        assertNull(empty.longest)
    }

    @Test
    fun validateDropsOverLongIdsInsteadOfTruncating() {
        val longId = "x".repeat(BroadcastCompare.MAX_ID_CHARS + 1)
        val v = BroadcastCompare.validateTargets(
            listOf(target("a"), target(longId), target("b")),
        )
        assertTrue(v.ok)
        assertEquals(listOf("a", "b"), v.targets.map { it.id })
        // Dropping can also make the list too small — reported, not hidden.
        assertFalse(
            BroadcastCompare.validateTargets(listOf(target("a"), target(longId))).ok,
        )
    }

    @Test
    fun runBroadcastRethrowsCancellation() {
        try {
            BroadcastCompare.runBroadcast(
                prompt = "প্রশ্ন",
                targets = listOf(target("a"), target("b")),
                sender = { _, _ ->
                    throw kotlin.coroutines.cancellation.CancellationException("cancelled")
                },
            )
            fail("cancellation should propagate")
        } catch (expected: kotlin.coroutines.cancellation.CancellationException) {
            // expected
        }
        // The java.util.concurrent form propagates too.
        try {
            BroadcastCompare.runBroadcast(
                prompt = "প্রশ্ন",
                targets = listOf(target("a"), target("b")),
                sender = { _, _ ->
                    throw java.util.concurrent.CancellationException("cancelled")
                },
            )
            fail("cancellation should propagate")
        } catch (expected: java.util.concurrent.CancellationException) {
            // expected
        }
        // And a cancellation returned as a failure Result.
        try {
            BroadcastCompare.runBroadcast(
                prompt = "প্রশ্ন",
                targets = listOf(target("a"), target("b")),
                sender = { _, _ ->
                    Result.failure(
                        kotlin.coroutines.cancellation.CancellationException("cancelled"),
                    )
                },
            )
            fail("cancellation should propagate")
        } catch (expected: kotlin.coroutines.cancellation.CancellationException) {
            // expected
        }
    }

    @Test
    fun runBroadcastCapsAnswerAndErrorText() {
        val results = BroadcastCompare.runBroadcast(
            prompt = "প্রশ্ন",
            targets = listOf(target("a"), target("b"), target("c")),
            sender = { t, _ ->
                when (t.id) {
                    "a" -> Result.success("x".repeat(BroadcastCompare.MAX_ANSWER_CHARS + 5_000))
                    "b" -> Result.failure(RuntimeException("e".repeat(5_000)))
                    else -> throw IllegalStateException("f".repeat(5_000))
                }
            },
        )
        assertTrue(results[0].ok)
        assertEquals(BroadcastCompare.MAX_ANSWER_CHARS, results[0].text.length)
        assertFalse(results[1].ok)
        assertEquals(BroadcastCompare.MAX_ERROR_CHARS, results[1].error?.length)
        assertFalse(results[2].ok)
        assertEquals(BroadcastCompare.MAX_ERROR_CHARS, results[2].error?.length)
    }

    @Test
    fun summarizeTwoOfFourIsPartialAgreement() {
        val summary = BroadcastCompare.summarize(
            listOf(
                result("a", "একই উত্তর"),
                result("b", "একই উত্তর"),
                result("c", "আলাদা উত্তর"),
                result("d", "আরেকটি উত্তর"),
            ),
        )
        assertFalse(summary.allSame)
        assertTrue(summary.agreementNoteBn, summary.agreementNoteBn.contains("কিছু"))
        assertTrue(summary.agreementNoteBn, summary.agreementNoteBn.contains("2/4"))
    }

    @Test
    fun formatSummaryBnMentionsCountsAndLabels() {
        val text = BroadcastCompare.formatSummaryBn(
            BroadcastCompare.summarize(
                listOf(
                    result("মডেল এ", "লম্বা উত্তর এখানে আছে"),
                    result("মডেল বি", "", ok = false),
                ),
            ),
        )
        assertTrue(text.contains("2"))
        assertTrue(text.contains("মডেল এ"))
        assertTrue(text.contains("ব্যর্থ"))
    }

    // ---- NotesStore: CRUD + ordering ----

    private fun note(
        id: String,
        title: String = "শিরোনাম $id",
        body: String = "বডি $id",
        tags: List<String> = emptyList(),
        pinned: Boolean = false,
        createdAt: Long = 100L,
        updatedAt: Long = 100L,
    ) = Note(id, title, body, tags, pinned, createdAt, updatedAt)

    @Test
    fun addGetDeleteAndDuplicateRejection() {
        val store = NotesStore()
        assertTrue(store.add(note("1")))
        assertFalse(store.add(note("1")))
        assertFalse(store.add(note("   ")))
        assertEquals(1, store.size)
        assertEquals("শিরোনাম 1", store.get("1")?.title)
        assertNull(store.get("nope"))
        assertTrue(store.delete("1"))
        assertFalse(store.delete("1"))
        assertEquals(0, store.size)
    }

    @Test
    fun createStampsTimestamps() {
        val store = NotesStore()
        val created = store.create("n1", "আমার নোট", "কিছু কথা", listOf("কাজ"), now = 777L)
        assertNotNull(created)
        assertEquals(777L, created?.createdAt)
        assertEquals(777L, created?.updatedAt)
        assertNull(store.create("n1", "আবার", "x", now = 888L))
    }

    @Test
    fun updateKeepsUntouchedFieldsAndBumpsUpdatedAt() {
        val store = NotesStore(listOf(note("1", tags = listOf("কাজ"))))
        val updated = store.update("1", body = "নতুন বডি", now = 999L)
        assertEquals("নতুন বডি", updated?.body)
        assertEquals("শিরোনাম 1", updated?.title)
        assertEquals(listOf("কাজ"), updated?.tags)
        assertEquals(999L, updated?.updatedAt)
        assertEquals(100L, updated?.createdAt)
        assertNull(store.update("nope", body = "x", now = 1L))
    }

    @Test
    fun orderingPinnedFirstThenUpdatedDesc() {
        val store = NotesStore(
            listOf(
                note("old", updatedAt = 100L),
                note("new", updatedAt = 300L),
                note("pinnedOld", pinned = true, updatedAt = 50L),
                note("mid", updatedAt = 200L),
            ),
        )
        assertEquals(
            listOf("pinnedOld", "new", "mid", "old"),
            store.all().map { it.id },
        )
    }

    @Test
    fun togglePinMovesNoteToFront() {
        val store = NotesStore(
            listOf(note("a", updatedAt = 300L), note("b", updatedAt = 100L)),
        )
        val toggled = store.togglePin("b", now = 400L)
        assertTrue(toggled?.pinned == true)
        assertEquals("b", store.all().first().id)
        assertFalse(store.togglePin("b", now = 500L)?.pinned ?: true)
        assertNull(store.togglePin("nope", now = 1L))
    }

    @Test
    fun normalizeCapsFieldsAndCleansTags() {
        val store = NotesStore()
        store.add(
            note(
                id = "1",
                title = "  " + "ক".repeat(300) + "  ",
                body = "খ".repeat(NotesStore.MAX_BODY_CHARS + 100),
                tags = listOf("#কাজ", " কাজ ", "Work", "work", "", "  "),
            ),
        )
        val stored = store.get("1")
        assertEquals(NotesStore.MAX_TITLE_CHARS, stored?.title?.length)
        assertEquals(NotesStore.MAX_BODY_CHARS, stored?.body?.length)
        assertEquals(listOf("কাজ", "Work"), stored?.tags)
    }

    @Test
    fun tagCapPerNote() {
        val store = NotesStore()
        store.add(note("1", tags = (1..20).map { "tag$it" }))
        assertEquals(NotesStore.MAX_TAGS_PER_NOTE, store.get("1")?.tags?.size)
    }

    @Test
    fun storeCapRejectsBeyondMax() {
        val store = NotesStore()
        repeat(NotesStore.MAX_NOTES) { i ->
            assertTrue(store.add(note("n$i")))
        }
        assertFalse(store.add(note("overflow")))
        assertEquals(NotesStore.MAX_NOTES, store.size)
    }

    // ---- NotesStore: search ----

    @Test
    fun searchMatchesTitleBodyAndTagsCaseInsensitively() {
        val store = NotesStore(
            listOf(
                note("1", title = "বাজারের লিস্ট", body = "চাল ডাল"),
                note("2", title = "Meeting", body = "Discuss Budget"),
                note("3", title = "অন্য", body = "কিছু", tags = listOf("জরুরি")),
            ),
        )
        assertEquals(listOf("1"), store.search("বাজার").map { it.id })
        assertEquals(listOf("2"), store.search("budget").map { it.id })
        assertEquals(listOf("3"), store.search("জরুরি").map { it.id })
        assertEquals(3, store.search("").size)
        assertTrue(store.search("নেই এমন").isEmpty())
    }

    @Test
    fun searchByTagExactIgnoringHashAndCase() {
        val store = NotesStore(
            listOf(
                note("1", tags = listOf("Work")),
                note("2", tags = listOf("workshop")),
                note("3", tags = listOf("বাসা")),
            ),
        )
        assertEquals(listOf("1"), store.search(tag = "#work").map { it.id })
        assertEquals(listOf("3"), store.search(tag = "বাসা").map { it.id })
        assertEquals(3, store.search(tag = " ").size)
        // Text and tag combine.
        assertTrue(store.search(query = "শিরোনাম", tag = "workshop").map { it.id } == listOf("2"))
        assertTrue(store.search(query = "নেই", tag = "work").isEmpty())
    }

    @Test
    fun allTagsDistinctSorted() {
        val store = NotesStore(
            listOf(
                note("1", tags = listOf("Work", "বাসা")),
                note("2", tags = listOf("work", "কাজ")),
            ),
        )
        val tags = store.allTags()
        assertEquals(3, tags.size)
        assertTrue(tags.contains("Work"))
    }

    // ---- NotesStore: markdown export ----

    @Test
    fun exportMarkdownIncludesTitleTagsBodyAndPin() {
        val store = NotesStore(
            listOf(
                note(
                    "1",
                    title = "বাজারের লিস্ট",
                    body = "চাল\nডাল",
                    tags = listOf("বাসা"),
                    pinned = true,
                ),
                note("2", title = "", body = ""),
            ),
        )
        val md = store.exportMarkdown()
        assertTrue(md.startsWith("# আমার নোট"))
        assertTrue(md.contains("## বাজারের লিস্ট (পিন করা)"))
        assertTrue(md.contains("#বাসা"))
        assertTrue(md.contains("চাল\nডাল"))
        assertTrue(md.contains("(শিরোনাম নেই)"))
    }

    @Test
    fun exportMarkdownEmptyStore() {
        val md = NotesStore().exportMarkdown()
        assertTrue(md.contains("কোনো নোট নেই"))
    }

    // ---- NotesStore: serialization round-trip ----

    @Test
    fun serializeRoundTripsBengaliQuotesAndNewlines() {
        val tricky = Note(
            id = "n-1",
            title = "সে বলল \"হ্যালো\" \\ পথ",
            body = "প্রথম লাইন\nদ্বিতীয়\tলাইন\r\n\"উদ্ধৃতি\" ও \\ ব্যাকস্ল্যাশ। ইমোজি: 🙂",
            tags = listOf("কাজ", "বাসা"),
            pinned = true,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_100_000L,
        )
        val store = NotesStore(listOf(tricky, note("n-2")))
        val json = store.serialize()
        val restored = NotesStore.deserialize(json)
        assertNotNull(restored)
        assertEquals(store.all(), restored?.all())
        assertEquals(tricky.body, restored?.get("n-1")?.body)
    }

    @Test
    fun serializeEmptyStoreRoundTrips() {
        val json = NotesStore().serialize()
        assertEquals("[]", json)
        val restored = NotesStore.deserialize(json)
        assertNotNull(restored)
        assertEquals(0, restored?.size)
    }

    @Test
    fun deserializeRejectsMalformedInput() {
        assertNull(NotesStore.deserialize(""))
        assertNull(NotesStore.deserialize("not json"))
        assertNull(NotesStore.deserialize("[{\"id\":}]"))
        assertNull(NotesStore.deserialize("{\"id\":\"1\"}"))
        assertNull(NotesStore.deserialize("[{\"title\":\"no id\"}]"))
        assertNull(NotesStore.deserialize("[{\"id\":\"1\"}] trailing"))
        assertNull(NotesStore.deserialize("[{\"id\":\"1\",\"tags\":[5]}]"))
    }

    @Test
    fun deserializeToleratesMissingOptionalFieldsAndUnicodeEscapes() {
        val json = "[{\"id\":\"x\",\"title\":\"\\u09ac\\u09be\\u0982\\u09b2\\u09be\"}]"
        val restored = NotesStore.deserialize(json)
        assertNotNull(restored)
        assertEquals("বাংলা", restored?.get("x")?.title)
        assertEquals("", restored?.get("x")?.body)
        assertEquals(false, restored?.get("x")?.pinned)
        assertEquals(0L, restored?.get("x")?.createdAt)
    }

    @Test
    fun deserializeDedupesIdsKeepingFirst() {
        val json = "[{\"id\":\"1\",\"title\":\"প্রথম\"},{\"id\":\"1\",\"title\":\"দ্বিতীয়\"}]"
        val restored = NotesStore.deserialize(json)
        assertEquals(1, restored?.size)
        assertEquals("প্রথম", restored?.get("1")?.title)
    }

    @Test
    fun overLongIdIsRejectedNotTruncated() {
        val store = NotesStore()
        val tooLong = "x".repeat(NotesStore.MAX_ID_CHARS + 1)
        assertFalse(store.add(note(tooLong)))
        assertNull(store.create(tooLong, "শিরোনাম", "বডি", now = 1L))
        assertNull(NotesStore.normalize(note(tooLong)))
        assertEquals(0, store.size)
        // Exactly at the cap is fine.
        val atCap = "x".repeat(NotesStore.MAX_ID_CHARS)
        assertTrue(store.add(note(atCap)))
        // Two distinct ids sharing the 128-char prefix must not collide
        // into one truncated note: both are rejected outright.
        val prefix = "y".repeat(NotesStore.MAX_ID_CHARS)
        assertFalse(store.add(note(prefix + "a")))
        assertFalse(store.add(note(prefix + "b")))
        assertEquals(1, store.size)
        assertNull(store.get(prefix))
    }

    @Test
    fun deserializeRejectsDeeplyNestedJson() {
        // Far beyond the depth cap: null, not a StackOverflowError.
        val deep = "[".repeat(10_000) + "]".repeat(10_000)
        assertNull(NotesStore.deserialize(deep))
        val deepField = "[{\"id\":\"x\",\"extra\":" +
            "[".repeat(1_000) + "]".repeat(1_000) + "}]"
        assertNull(NotesStore.deserialize(deepField))
        // Modest nesting in an unknown field still loads.
        val shallowField = "[{\"id\":\"x\",\"extra\":[[[[1]]]]}]"
        assertNotNull(NotesStore.deserialize(shallowField))
    }

    @Test
    fun deserializeRejectsOversizedText() {
        assertNull(
            NotesStore.deserialize(" ".repeat(NotesStore.MAX_SERIALIZED_CHARS + 1)),
        )
    }

    @Test
    fun serializeEscapesControlCharacters() {
        val store = NotesStore(listOf(note("1", body = "a\u0001b\u000Bc")))
        val json = store.serialize()
        assertTrue(json.contains("\\u0001"))
        val restored = NotesStore.deserialize(json)
        assertEquals("a\u0001b\u000Bc", restored?.get("1")?.body)
    }

    // ---- NotesStore: deserializeStrict ----

    @Test
    fun deserializeStrictRoundTripsSerializedStore() {
        val store = NotesStore(
            listOf(
                note(
                    "n-1",
                    title = "বাজারের লিস্ট",
                    body = "চাল\nডাল \"উদ্ধৃতি\"",
                    tags = listOf("বাসা", "Work"),
                    pinned = true,
                    createdAt = 1_700_000_000_000L,
                    updatedAt = 1_700_000_100_000L,
                ),
                note("n-2", title = "", body = ""),
            ),
        )
        val restored = NotesStore.deserializeStrict(store.serialize())
        assertNotNull(restored)
        assertEquals(store.all(), restored?.all())
        // Empty store and absent optional fields lose nothing.
        assertEquals(0, NotesStore.deserializeStrict("[]")?.size)
        val sparse = NotesStore.deserializeStrict("[{\"id\":\"x\"}]")
        assertEquals(1, sparse?.size)
        assertEquals("", sparse?.get("x")?.title)
        assertEquals(0L, sparse?.get("x")?.createdAt)
    }

    @Test
    fun deserializeStrictRejectsBlankOverLongAndDuplicateIds() {
        assertNull(NotesStore.deserializeStrict("[{\"id\":\"\"}]"))
        assertNull(NotesStore.deserializeStrict("[{\"id\":\"   \"}]"))
        val tooLong = "x".repeat(NotesStore.MAX_ID_CHARS + 1)
        assertNull(NotesStore.deserializeStrict("[{\"id\":\"$tooLong\"}]"))
        // Exactly at the cap is fine.
        val atCap = "x".repeat(NotesStore.MAX_ID_CHARS)
        assertNotNull(NotesStore.deserializeStrict("[{\"id\":\"$atCap\"}]"))
        // Duplicates the lenient decode would merge (first wins),
        // including a pair that only collides after trimming.
        assertNull(
            NotesStore.deserializeStrict(
                "[{\"id\":\"1\",\"title\":\"প্রথম\"},{\"id\":\"1\",\"title\":\"দ্বিতীয়\"}]",
            ),
        )
        assertNull(
            NotesStore.deserializeStrict("[{\"id\":\"1\"},{\"id\":\" 1 \"}]"),
        )
        // Lenient decode is unchanged: it still merges.
        assertEquals(
            1,
            NotesStore.deserialize(
                "[{\"id\":\"1\",\"title\":\"প্রথম\"},{\"id\":\"1\",\"title\":\"দ্বিতীয়\"}]",
            )?.size,
        )
    }

    @Test
    fun deserializeStrictRejectsMoreThanMaxNotes() {
        fun rows(count: Int): String = (0 until count)
            .joinToString(",", "[", "]") { "{\"id\":\"n$it\"}" }
        assertEquals(
            NotesStore.MAX_NOTES,
            NotesStore.deserializeStrict(rows(NotesStore.MAX_NOTES))?.size,
        )
        assertNull(NotesStore.deserializeStrict(rows(NotesStore.MAX_NOTES + 1)))
        // Lenient decode is unchanged: it caps at MAX_NOTES.
        assertEquals(
            NotesStore.MAX_NOTES,
            NotesStore.deserialize(rows(NotesStore.MAX_NOTES + 1))?.size,
        )
    }

    @Test
    fun deserializeStrictRejectsTruncatedTitleBodyAndTags() {
        val longTitle = "ক".repeat(NotesStore.MAX_TITLE_CHARS + 1)
        assertNull(
            NotesStore.deserializeStrict("[{\"id\":\"1\",\"title\":\"$longTitle\"}]"),
        )
        val longBody = "খ".repeat(NotesStore.MAX_BODY_CHARS + 1)
        assertNull(
            NotesStore.deserializeStrict("[{\"id\":\"1\",\"body\":\"$longBody\"}]"),
        )
        // At the caps exactly: fine.
        val capTitle = "ক".repeat(NotesStore.MAX_TITLE_CHARS)
        val capBody = "খ".repeat(NotesStore.MAX_BODY_CHARS)
        assertNotNull(
            NotesStore.deserializeStrict(
                "[{\"id\":\"1\",\"title\":\"$capTitle\",\"body\":\"$capBody\"}]",
            ),
        )
        // A title normalize() would trim is a change, not a restore.
        assertNull(
            NotesStore.deserializeStrict("[{\"id\":\"1\",\"title\":\"  শিরোনাম  \"}]"),
        )
        // Lenient decode is unchanged: it truncates.
        assertEquals(
            NotesStore.MAX_TITLE_CHARS,
            NotesStore.deserialize("[{\"id\":\"1\",\"title\":\"$longTitle\"}]")
                ?.get("1")?.title?.length,
        )
    }

    @Test
    fun deserializeStrictRejectsTagsNormalizeWouldChange() {
        fun withTags(tagsJson: String): String =
            "[{\"id\":\"1\",\"tags\":$tagsJson}]"
        // Over-long tag (would be capped).
        val longTag = "t".repeat(NotesStore.MAX_TAG_CHARS + 1)
        assertNull(NotesStore.deserializeStrict(withTags("[\"$longTag\"]")))
        // More tags than the per-note cap (extras would be dropped).
        val manyTags = (1..NotesStore.MAX_TAGS_PER_NOTE + 1)
            .joinToString(",", "[", "]") { "\"tag$it\"" }
        assertNull(NotesStore.deserializeStrict(withTags(manyTags)))
        // Case-insensitive duplicates (would be merged).
        assertNull(NotesStore.deserializeStrict(withTags("[\"Work\",\"work\"]")))
        // Blank, '#'-prefixed and whitespace-messy tags (cleaned away).
        assertNull(NotesStore.deserializeStrict(withTags("[\"কাজ\",\"\"]")))
        assertNull(NotesStore.deserializeStrict(withTags("[\"#কাজ\"]")))
        assertNull(NotesStore.deserializeStrict(withTags("[\" দুই  শব্দ \"]")))
        // Clean tags at the cap pass.
        val capTags = (1..NotesStore.MAX_TAGS_PER_NOTE)
            .joinToString(",", "[", "]") { "\"tag$it\"" }
        assertNotNull(NotesStore.deserializeStrict(withTags(capTags)))
        assertNotNull(NotesStore.deserializeStrict(withTags("[\"দুই শব্দ\"]")))
    }

    @Test
    fun deserializeStrictRejectsWrongTypes() {
        val bad = listOf(
            "[{\"id\":5}]",
            "[{\"id\":null}]",
            "[{\"id\":\"1\",\"title\":5}]",
            "[{\"id\":\"1\",\"body\":true}]",
            "[{\"id\":\"1\",\"tags\":\"কাজ\"}]",
            "[{\"id\":\"1\",\"tags\":[5]}]",
            "[{\"id\":\"1\",\"tags\":null}]",
            "[{\"id\":\"1\",\"pinned\":\"yes\"}]",
            "[{\"id\":\"1\",\"createdAt\":\"100\"}]",
            "[{\"id\":\"1\",\"createdAt\":1.5}]",
            "[{\"id\":\"1\",\"updatedAt\":null}]",
            "[\"not an object\"]",
            "{\"id\":\"1\"}",
            "not json",
            "",
        )
        for (json in bad) {
            assertNull(json, NotesStore.deserializeStrict(json))
        }
        // Lenient decode is unchanged: wrong-typed optionals default.
        val lenient = NotesStore.deserialize(
            "[{\"id\":\"1\",\"title\":5,\"pinned\":\"yes\",\"createdAt\":1.5}]",
        )
        assertNotNull(lenient)
        assertEquals("", lenient?.get("1")?.title)
        assertEquals(false, lenient?.get("1")?.pinned)
        assertEquals(1L, lenient?.get("1")?.createdAt)
    }
}
