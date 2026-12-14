package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DelegateEventKind
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.MAX_GOAL_CHARS
import com.farid.websitebuilder.agents.MAX_SLICE_PROMPT_CHARS
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StagingCleanup
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.systemPromptFor
import com.farid.websitebuilder.bg.BuildProgressClassifier
import com.farid.websitebuilder.bg.Notifications
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.bg.parsePushPayload
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass-6 agents/bg regressions: concurrent delegate on one engine,
 * sequential-reuse event leakage, quoted NO_CHANGE_NEEDED marker,
 * staging symlink escape, PendingIntent identity collisions, push
 * payload normalisation, stream-EOF substring false positive,
 * locale-sensitive token hash, prompt caps.
 */
class AgentsBgFixPass6Test {

    private fun coder(id: String, file: String) = SliceSpec(
        id = id, role = AgentRole.CODER, title = id,
        files = listOf(file), prompt = "write $file",
    )

    private fun request(vararg slices: SliceSpec) =
        DelegateRequest(goal = "goal", slices = slices.toList())

    private fun okRunner() = SliceRunner { context ->
        SliceOutcome(
            "done", filesWritten = context.slice.files,
            tokensIn = 1, tokensOut = 1,
        )
    }

    @Test
    fun concurrentDelegateOnSameEngineIsRejectedNotInterleaved() = runBlocking {
        // Deterministic latch, no sleeps: the runner signals it is
        // inside the first batch, then suspends until released, so
        // the first batch is provably still active (delegateActive
        // held) when the second call is made, however slow the
        // scheduler is. Suspending (not a blocking latch) keeps the
        // single runBlocking thread free to run the second call.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                entered.complete(Unit)
                release.await()
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
            batchId = "batch-concurrent",
        )
        val first = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        try {
            withTimeout(5_000L) { entered.await() }
            // If the guard regressed, the second batch would reach
            // the runner and park on release: fail on timeout
            // instead of hanging.
            val second = withTimeout(5_000L) {
                engine.delegate(
                    request(coder("c", "c.kt"), coder("d", "d.kt")),
                )
            }
            assertTrue(second.rejected)
            assertTrue(second.slices.isEmpty())
        } finally {
            release.complete(Unit)
        }
        val firstResult = withTimeout(5_000L) { first.await() }
        assertTrue(firstResult.allDone)
        assertEquals(listOf("a", "b"), firstResult.slices.map { it.id })
    }

    @Test
    fun sequentialReuseStartsCleanAndRejectedBatchDoesNotPoison() = runBlocking {
        val engine = SubagentEngine(
            runner = okRunner(),
            retryBackoffMs = 0L,
            batchId = "batch-reuse",
        )
        // Stop-all recorded before a batch that then fails
        // validation must not cancel the next, valid batch.
        engine.requestStopAll()
        val rejected = engine.delegate(
            DelegateRequest(goal = "", slices = listOf(coder("a", "a.kt"))),
        )
        assertTrue(rejected.rejected)
        val first = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt")),
        )
        assertTrue(first.allDone)
        val second = engine.delegate(
            request(coder("c", "c.kt"), coder("d", "d.kt")),
        )
        assertTrue(second.allDone)
        // Events are this batch's only: one BATCH_STARTED, and the
        // slice ids are the second batch's.
        assertEquals(
            1,
            second.events.count { it.kind == DelegateEventKind.BATCH_STARTED },
        )
        assertTrue(
            second.events.none { it.sliceId == "a" || it.sliceId == "b" },
        )
    }

    @Test
    fun quotedNoChangeMarkerDoesNotSettleDone() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") {
                    SliceOutcome(
                        "I considered NO_CHANGE_NEEDED but the file " +
                            "is actually wrong; I did not write it.",
                        filesWritten = emptyList(),
                        tokensIn = 1, tokensOut = 1,
                    )
                } else {
                    SliceOutcome(
                        "NO_CHANGE_NEEDED\nverified b.kt already correct",
                        filesWritten = emptyList(),
                        tokensIn = 1, tokensOut = 1,
                    )
                }
            },
            retryBackoffMs = 0L,
            batchId = "batch-marker",
        )
        val result = engine.delegate(
            request(coder("a", "a.kt"), coder("b", "b.kt")),
        )
        val a = result.slices.first { it.id == "a" }
        val b = result.slices.first { it.id == "b" }
        assertEquals(SliceStatus.FAILED, a.status)
        assertEquals(StopReason.NO_FILES_WRITTEN, a.stopReason)
        assertEquals(SliceStatus.DONE, b.status)
    }

    @Test
    fun stagingPruneNeverDeletesThroughSymlink() {
        val root = Files.createTempDirectory("staging-prune").toFile()
        try {
            val outside = File(root, "outside").apply { mkdirs() }
            val precious = File(outside, "precious.txt")
                .apply { writeText("keep me") }
            val staging = File(root, "staging").apply { mkdirs() }
            val session = File(staging, "session").apply { mkdirs() }
            val run = File(session, "run-old").apply { mkdirs() }
            File(run, "staged.kt").writeText("staged")
            Files.createSymbolicLink(
                File(run, "link").toPath(), outside.toPath(),
            )
            val old = System.currentTimeMillis() -
                StagingCleanup.DEFAULT_MAX_AGE_MS - 60_000L
            File(run, "staged.kt").setLastModified(old)
            run.setLastModified(old)

            val deleted = StagingCleanup.prune(staging)

            assertEquals(1, deleted)
            assertFalse(run.exists())
            assertTrue(precious.isFile)
            assertEquals("keep me", precious.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stagingPruneSkipsSymlinkedRunAlias() {
        val root = Files.createTempDirectory("staging-alias").toFile()
        try {
            val session = File(root, "session").apply { mkdirs() }
            val realRun = File(session, "run-real").apply { mkdirs() }
            File(realRun, "staged.kt").writeText("staged")
            Files.createSymbolicLink(
                File(session, "run-alias").toPath(), realRun.toPath(),
            )
            // Fresh run, generous cap: nothing is pruned, and the
            // alias must not cause the real run to be processed
            // (or counted) twice.
            val deleted = StagingCleanup.prune(root)
            assertEquals(0, deleted)
            assertTrue(File(realRun, "staged.kt").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingIntentIdentitySeparatesJobsAndIgnoresExtraOrder() {
        val one = Notifications.pendingIntentIdentityUri(
            "open", listOf("chat-1", "job-1", "false", "true"),
        )
        val same = Notifications.pendingIntentIdentityUri(
            "open", listOf("chat-1", "job-1", "false", "true"),
        )
        val otherJob = Notifications.pendingIntentIdentityUri(
            "open", listOf("chat-1", "job-2", "false", "true"),
        )
        val otherKind = Notifications.pendingIntentIdentityUri(
            "dismiss", listOf("chat-1", "job-1", "false", "true"),
        )
        // Length-prefixing: ("ab","c") must differ from ("a","bc").
        val splitA = Notifications.pendingIntentIdentityUri(
            "open", listOf("ab", "c"),
        )
        val splitB = Notifications.pendingIntentIdentityUri(
            "open", listOf("a", "bc"),
        )
        assertEquals(one, same)
        assertNotEquals(one, otherJob)
        assertNotEquals(one, otherKind)
        assertNotEquals(splitA, splitB)
        assertTrue(one.startsWith("websitebuilder://notification/open/"))
        // No raw ids in the uri.
        assertFalse(one.contains("chat-1"))
        assertFalse(one.contains("job-1"))
    }

    @Test
    fun pushPayloadNormalisesIdsTypeAndCaps() {
        val payload = parsePushPayload(
            data = mapOf(
                "title" to "  Hello  ",
                "body" to "x".repeat(5_000),
                "chat_id" to "  chat-9 ",
                "job_id" to " job-9\t",
                "type" to " Needs_Input ",
                "bad key!" to "nope",
                "custom" to "kept",
            ),
            notificationTitle = null,
            notificationBody = null,
            defaultTitle = "default title",
            defaultBody = "default body",
        )
        assertEquals("Hello", payload.title)
        assertEquals(1_000, payload.body.length)
        assertEquals("chat-9", payload.chatId)
        assertEquals("job-9", payload.jobId)
        assertTrue(payload.needsInput)
        assertFalse(payload.resumeJob)
        assertEquals("kept", payload.extras["push_custom"])
        assertFalse(payload.extras.keys.any { it.contains("bad") })

        val resume = parsePushPayload(
            data = mapOf("type" to "AGENT_INTERRUPTED", "needs_input" to "yes"),
            notificationTitle = "  ",
            notificationBody = null,
            defaultTitle = "default title",
            defaultBody = "default body",
        )
        assertTrue(resume.resumeJob)
        assertTrue(resume.needsInput)
        assertEquals("default title", resume.title)
        assertEquals("default body", resume.body)
    }

    @Test
    fun streamEndFailureDoesNotMatchThereof() {
        assertFalse(
            BuildProgressClassifier.isStreamEndFailure(
                "The file, or a part thereof, could not be parsed",
            ),
        )
        assertTrue(
            BuildProgressClassifier.isStreamEndFailure(
                "unexpected EOF from provider",
            ),
        )
        assertTrue(
            BuildProgressClassifier.isStreamEndFailure(
                "stream ended early",
            ),
        )
    }

    @Test
    fun tokenHashIsLocaleStableAsciiHex() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val hash = PushTokenRegistrar.tokenHash("token-123")
            assertEquals(64, hash.length)
            assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
            Locale.setDefault(Locale.ROOT)
            assertEquals(hash, PushTokenRegistrar.tokenHash("token-123"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun systemPromptCapsGoalAndSlicePrompt() {
        val slice = coder("a", "a.kt").copy(
            prompt = "p".repeat(MAX_SLICE_PROMPT_CHARS + 5_000),
        )
        val prompt = systemPromptFor(
            role = AgentRole.CODER,
            goal = "g".repeat(MAX_GOAL_CHARS + 5_000),
            architecture = "a".repeat(10_000),
            slice = slice,
        )
        assertFalse(prompt.contains("g".repeat(MAX_GOAL_CHARS + 1)))
        assertFalse(
            prompt.contains("p".repeat(MAX_SLICE_PROMPT_CHARS + 1)),
        )
    }

    @Test
    fun stoppedSliceEmitsCancelledEventOnce() = runBlocking {
        val events = CopyOnWriteArrayList<DelegateEventKind>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                if (context.slice.id == "a") delay(60_000L)
                SliceOutcome(
                    "done", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            retryBackoffMs = 0L,
            batchId = "batch-cancel-event",
            onEvent = { events += it.kind },
        )
        val deferred = async {
            engine.delegate(request(coder("a", "a.kt"), coder("b", "b.kt")))
        }
        withTimeout(5_000L) {
            while (engine.states.value.none {
                    it.id == "a" && it.status == SliceStatus.RUNNING
                }
            ) {
                delay(5L)
            }
        }
        assertTrue(engine.stopSlice("batch-cancel-event/a"))
        val result = withTimeout(5_000L) { deferred.await() }
        assertEquals(
            SliceStatus.CANCELLED,
            result.slices.first { it.id == "a" }.status,
        )
        assertEquals(
            1,
            result.events.count {
                it.kind == DelegateEventKind.SLICE_CANCELLED &&
                    it.sliceId == "a"
            },
        )
        assertEquals(
            1,
            events.count { it == DelegateEventKind.SLICE_CANCELLED },
        )
    }
}
