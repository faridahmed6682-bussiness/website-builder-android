package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.DEFAULT_BATCH_TOKEN_BUDGET
import com.farid.websitebuilder.agents.DelegateEventKind
import com.farid.websitebuilder.agents.DelegateRequest
import com.farid.websitebuilder.agents.DelegateResult
import com.farid.websitebuilder.agents.MAX_ACCEPTANCE_CHARS
import com.farid.websitebuilder.agents.MAX_ARCHITECTURE_CHARS
import com.farid.websitebuilder.agents.MAX_DEPENDS_ON
import com.farid.websitebuilder.agents.MAX_FILES_PER_SLICE
import com.farid.websitebuilder.agents.MAX_FILE_PATH_CHARS
import com.farid.websitebuilder.agents.MAX_GOAL_CHARS
import com.farid.websitebuilder.agents.MAX_SLICES
import com.farid.websitebuilder.agents.MAX_SLICE_ID_CHARS
import com.farid.websitebuilder.agents.MAX_SLICE_PROMPT_CHARS
import com.farid.websitebuilder.agents.MAX_SLICE_TITLE_CHARS
import com.farid.websitebuilder.agents.MIN_SLICES
import com.farid.websitebuilder.agents.MergeOutcome
import com.farid.websitebuilder.agents.SliceMerger
import com.farid.websitebuilder.agents.SliceOutcome
import com.farid.websitebuilder.agents.SliceResult
import com.farid.websitebuilder.agents.SliceRunner
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.agents.StopReason
import com.farid.websitebuilder.agents.SubagentEngine
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.agents.sliceTokenReservation
import com.farid.websitebuilder.agents.validateDelegateRequest
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Omo parallel-coders parity: delegate schema == engine caps/roles
 * (tester is real), planner -> parallel coders -> tester hands
 * results over, merge/log events, distinct Gmail key group per coder.
 */
class ParallelCodersParityTest {

    private fun slice(
        id: String,
        role: AgentRole,
        files: List<String> = emptyList(),
        deps: List<String> = emptyList(),
    ) = SliceSpec(
        id = id, role = role, title = id, files = files,
        dependsOn = deps, prompt = "do $id",
        acceptance = "done when $id works",
    )

    // ------------------------------------------------------------ schema

    @Test
    fun delegateSchemaCapsAndRolesMatchEngine() {
        val def = ToolDefs.delegateSlices()
        val schema = Json.parse(def.parametersJson) as JsonValue.Obj
        val props = schema["properties"]!!.asObject()!!
        assertEquals(
            MAX_GOAL_CHARS,
            props["goal"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        assertEquals(
            MAX_ARCHITECTURE_CHARS,
            props["architecture"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        val slices = props["slices"]!!.asObject()!!
        assertEquals(MIN_SLICES, slices["minItems"]!!.asIntOrNull())
        assertEquals(MAX_SLICES, slices["maxItems"]!!.asIntOrNull())
        val itemProps = slices["items"]!!.asObject()!!["properties"]!!
            .asObject()!!
        val roles = itemProps["role"]!!.asObject()!!["enum"]!!.asArray()!!
            .items.map { it.asStringOrNull() }
        assertEquals(AgentRole.entries.map { it.id }, roles)
        assertTrue("tester" in roles)
        assertEquals(
            MAX_SLICE_ID_CHARS,
            itemProps["id"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        assertEquals(
            MAX_SLICE_TITLE_CHARS,
            itemProps["title"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        assertEquals(
            MAX_SLICE_PROMPT_CHARS,
            itemProps["prompt"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        assertEquals(
            MAX_ACCEPTANCE_CHARS,
            itemProps["acceptance"]!!.asObject()!!["maxLength"]!!
                .asIntOrNull(),
        )
        val files = itemProps["files"]!!.asObject()!!
        assertEquals(MAX_FILES_PER_SLICE, files["maxItems"]!!.asIntOrNull())
        assertEquals(
            MAX_FILE_PATH_CHARS,
            files["items"]!!.asObject()!!["maxLength"]!!.asIntOrNull(),
        )
        assertEquals(
            MAX_DEPENDS_ON,
            itemProps["depends_on"]!!.asObject()!!["maxItems"]!!.asIntOrNull(),
        )
        // Default build shape is in the tool description itself.
        assertTrue(def.description.contains("planner -> parallel coders"))
        assertTrue(def.description.contains("tester"))
    }

    // ------------------------------------------------------------ tester

    @Test
    fun testerRoleIsRealReadOnlyAndNeedsFiles() {
        assertEquals(AgentRole.TESTER, AgentRole.fromId("tester"))
        assertFalse(AgentRole.TESTER.writesAllowed)
        assertTrue(isToolAllowed(AgentRole.TESTER, "read_file"))
        assertFalse(isToolAllowed(AgentRole.TESTER, "write_file"))
        assertFalse(isToolAllowed(AgentRole.TESTER, "delegate_slices"))

        val noFiles = validateDelegateRequest(
            DelegateRequest(
                goal = "g",
                slices = listOf(
                    slice("c1", AgentRole.CODER, listOf("a.kt")),
                    slice("t1", AgentRole.TESTER, deps = listOf("c1")),
                ),
            ),
        )
        assertTrue(noFiles.errors.any { it.contains("tester slice needs") })

        val ok = validateDelegateRequest(
            DelegateRequest(
                goal = "g",
                slices = listOf(
                    slice("c1", AgentRole.CODER, listOf("a.kt")),
                    slice(
                        "t1", AgentRole.TESTER,
                        files = listOf("a.kt"), deps = listOf("c1"),
                    ),
                ),
            ),
        )
        assertEquals(emptyList<String>(), ok.errors)
    }

    @Test
    fun validationEnforcesAlignedCaps() {
        val base = listOf(
            slice("c1", AgentRole.CODER, listOf("a.kt")),
            slice("c2", AgentRole.CODER, listOf("b.kt")),
        )
        fun errors(request: DelegateRequest) =
            validateDelegateRequest(request).errors
        assertTrue(
            errors(
                DelegateRequest(
                    goal = "x".repeat(MAX_GOAL_CHARS + 1), slices = base,
                ),
            ).any { it.contains("goal is") },
        )
        assertTrue(
            errors(
                DelegateRequest(
                    goal = "g",
                    slices = listOf(
                        base[0].copy(
                            prompt = "x".repeat(MAX_SLICE_PROMPT_CHARS + 1),
                        ),
                        base[1],
                    ),
                ),
            ).any { it.contains("prompt is") },
        )
        assertTrue(
            errors(
                DelegateRequest(
                    goal = "g",
                    slices = listOf(
                        base[0].copy(
                            files = listOf("a".repeat(MAX_FILE_PATH_CHARS + 1)),
                        ),
                        base[1],
                    ),
                ),
            ).any { it.contains("file path is") },
        )
        assertTrue(
            errors(
                DelegateRequest(
                    goal = "g",
                    slices = listOf(
                        base[0].copy(
                            dependsOn = (1..MAX_DEPENDS_ON + 1)
                                .map { "d$it" },
                        ),
                        base[1],
                    ),
                ),
            ).any { it.contains("dependencies") },
        )
    }

    @Test
    fun parseDelegateRequestAcceptsTesterAndNamesItOnError() {
        val args = Json.parse(
            """{"goal":"g","slices":[""" +
                """{"id":"c1","role":"coder","title":"C",""" +
                """"files":["a.kt"],"prompt":"write"},""" +
                """{"id":"t1","role":"tester","title":"T",""" +
                """"files":["a.kt"],"depends_on":["c1"],""" +
                """"prompt":"verify"}]}""",
        ) as JsonValue.Obj
        val request = Wiring.parseDelegateRequest(args)
        assertEquals(AgentRole.TESTER, request.slices[1].role)

        val bad = Json.parse(
            """{"goal":"g","slices":[""" +
                """{"id":"x","role":"wizard","title":"X","prompt":"p"},""" +
                """{"id":"y","role":"coder","title":"Y",""" +
                """"files":["a.kt"],"prompt":"p"}]}""",
        ) as JsonValue.Obj
        try {
            Wiring.parseDelegateRequest(bad)
            fail("expected unknown-role rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("tester"))
        }
    }

    // ------------------------------------------- planner -> coders -> tester

    @Test
    fun plannerCodersTesterBatchHandsOverAndLogsMerge() = runBlocking {
        val prompts = ConcurrentHashMap<String, String>()
        val events = CopyOnWriteArrayList<DelegateEventKind>()
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                prompts[context.slice.id] = context.systemPrompt
                when (context.role) {
                    AgentRole.PLANNER -> SliceOutcome(
                        "ARCHITECTURE: App exports default. " +
                            "PARTS: ui=[src/App.tsx] data=[src/data.ts]",
                        tokensIn = 1, tokensOut = 1,
                    )
                    AgentRole.CODER -> SliceOutcome(
                        "wrote " + context.slice.files,
                        filesWritten = context.slice.files,
                        tokensIn = 1, tokensOut = 1,
                    )
                    AgentRole.TESTER -> {
                        // Read scope: assigned merged files only.
                        assertTrue(
                            context.isPathReadable("src/App.tsx"),
                        )
                        assertFalse(
                            context.isPathReadable("src/secret.ts"),
                        )
                        SliceOutcome(
                            "PASS acceptance", tokensIn = 1, tokensOut = 1,
                        )
                    }
                    else -> SliceOutcome("ok", tokensIn = 1, tokensOut = 1)
                }
            },
            merger = object : SliceMerger {
                override suspend fun merge(
                    slice: SliceSpec,
                    result: com.farid.websitebuilder.agents.SliceResult,
                ) = merge(slice, result) {}

                override suspend fun merge(
                    slice: SliceSpec,
                    result: com.farid.websitebuilder.agents.SliceResult,
                    onApplied: (String) -> Unit,
                ): MergeOutcome {
                    slice.files.forEach(onApplied)
                    return MergeOutcome(applied = slice.files)
                }
            },
            retryBackoffMs = 0L,
            batchId = "batch-omo",
            onEvent = { events += it.kind },
        )
        val result = engine.delegate(
            DelegateRequest(
                goal = "build shop",
                architecture = "React + TS",
                slices = listOf(
                    slice("plan", AgentRole.PLANNER),
                    slice(
                        "ui", AgentRole.CODER,
                        files = listOf("src/App.tsx"),
                        deps = listOf("plan"),
                    ),
                    slice(
                        "data", AgentRole.CODER,
                        files = listOf("src/data.ts"),
                        deps = listOf("plan"),
                    ),
                    slice(
                        "test", AgentRole.TESTER,
                        files = listOf("src/App.tsx", "src/data.ts"),
                        deps = listOf("ui", "data"),
                    ),
                ),
            ),
        )
        assertTrue(result.allDone)
        assertEquals(
            listOf(SliceStatus.DONE), result.slices.map { it.status }
                .distinct(),
        )
        // Coders received the planner's plan; tester received the
        // coders' merge outcome.
        assertTrue(prompts.getValue("ui").contains("PARTS: ui="))
        assertTrue(prompts.getValue("data").contains("PARTS: ui="))
        assertTrue(prompts.getValue("test").contains("merged=[src/App.tsx]"))
        assertTrue(prompts.getValue("test").contains("wrote [src/data.ts]"))
        // Merge + log events, in the result and streamed live.
        val kinds = result.events.map { it.kind }
        assertEquals(DelegateEventKind.BATCH_STARTED, kinds.first())
        assertEquals(DelegateEventKind.BATCH_DONE, kinds.last())
        assertEquals(2, kinds.count { it == DelegateEventKind.MERGE_APPLIED })
        assertEquals(kinds, events)
        assertTrue(
            result.events.all { "PARTS" !in it.toLogLine() },
        )
        val text = result.toCoordinatorText()
        assertTrue(text.contains("Merged into workspace:"))
        assertTrue(text.contains("src/App.tsx"))
    }

    @Test
    fun heldBackMergeIsLoggedAndReported() = runBlocking {
        val engine = SubagentEngine(
            runner = SliceRunner { context ->
                SliceOutcome(
                    "wrote", filesWritten = context.slice.files,
                    tokensIn = 1, tokensOut = 1,
                )
            },
            merger = SliceMerger { slice, _ ->
                MergeOutcome(
                    applied = slice.files.drop(1),
                    heldBack = slice.files.take(1),
                )
            },
            retryBackoffMs = 0L,
            batchId = "batch-held",
        )
        val result = engine.delegate(
            DelegateRequest(
                goal = "g",
                slices = listOf(
                    slice("c1", AgentRole.CODER, listOf("a.kt")),
                    slice("c2", AgentRole.CODER, listOf("b.kt")),
                ),
            ),
        )
        assertFalse(result.allDone)
        assertEquals(
            2,
            result.events.count {
                it.kind == DelegateEventKind.MERGE_HELD_BACK
            },
        )
        assertTrue(result.toCoordinatorText().contains("Held back"))
    }

    @Test
    fun coordinatorTextKeepsLedgerVisibleForFullBatch() {
        // NO-GO regression: 6 slices x 4,000-char summaries under
        // the generic 6k tool cap truncated the result before
        // the merge ledger, hiding held-back files.
        fun batch(summaryChars: Int): DelegateResult =
            DelegateResult(
                slices = (1..6).map { i ->
                    val tail = "-end-$i"
                    SliceResult(
                        id = "s$i",
                        role = AgentRole.CODER,
                        status = SliceStatus.DONE,
                        stopReason = StopReason.COMPLETED,
                        summary = "x".repeat(summaryChars - tail.length) + tail,
                        filesWritten = listOf("src/f$i.ts"),
                        filesMerged = if (i == 6) {
                            emptyList()
                        } else {
                            listOf("src/f$i.ts")
                        },
                        filesHeldBack = if (i == 6) {
                            listOf("src/held.ts")
                        } else {
                            emptyList()
                        },
                    )
                },
            )
        val cap = AgentEngine.toolResultCap(ToolDefs.DELEGATE_SLICES, 6_000)
        assertTrue("delegate cap $cap < 26k", cap >= 26_000)
        val text = batch(4_000).toCoordinatorText()
        assertTrue(text.length <= DelegateResult.COORDINATOR_TEXT_BUDGET_CHARS)
        // Whole at the wire cap: no truncation note, ledger and
        // every summary tail visible, ledger before summaries.
        assertEquals(text, AgentEngine.truncateToolResult(text, cap))
        assertTrue(text.contains("Held back"))
        assertTrue(text.contains("src/held.ts"))
        assertTrue(
            text.indexOf("Held back") < text.indexOf("Summaries:"),
        )
        for (i in 1..6) {
            assertTrue("slice $i header", text.contains("[s$i] coder done"))
            assertTrue("slice $i summary tail", text.contains("-end-$i"))
        }
        // Oversize summaries share the leftover budget fairly:
        // the total stays bounded and the ledger stays first.
        val oversize = batch(8_000).toCoordinatorText()
        assertTrue(
            oversize.length <= DelegateResult.COORDINATOR_TEXT_BUDGET_CHARS,
        )
        assertTrue(oversize.contains("src/held.ts"))
        assertTrue(
            oversize.indexOf("Held back") <
                oversize.indexOf("Summaries:"),
        )
        for (i in 1..6) {
            assertTrue(
                "slice $i summary start",
                oversize.contains("[s$i] xxxx"),
            )
        }
        assertTrue(oversize.contains("summary truncated"))
    }

    @Test
    fun batchBudgetAdmitsFourCoderReservations() {
        assertTrue(
            DEFAULT_BATCH_TOKEN_BUDGET >=
                4 * sliceTokenReservation(AgentRole.CODER),
        )
    }

    // ------------------------------------------------- distinct key groups

    @Test
    fun assignCoderKeyGroupsDistinctWrapAndFailSoft() {
        assertEquals(
            mapOf("c1" to "gmail-a", "c2" to "gmail-b"),
            Wiring.assignCoderKeyGroups(
                listOf("c1", "c2"),
                listOf("Gmail-A", "gmail-b", "gmail-a"),
            ),
        )
        // More coders than groups: wrap (later wave reuses).
        assertEquals(
            mapOf("c1" to "a", "c2" to "b", "c3" to "a"),
            Wiring.assignCoderKeyGroups(
                listOf("c1", "c2", "c3"), listOf("a", "b"),
            ),
        )
        // Fail-soft: one coder or one group = no pin.
        assertTrue(
            Wiring.assignCoderKeyGroups(listOf("c1"), listOf("a", "b"))
                .isEmpty(),
        )
        assertTrue(
            Wiring.assignCoderKeyGroups(listOf("c1", "c2"), listOf("a"))
                .isEmpty(),
        )
    }

    @Test
    fun groupFirstKeySourcePinsFirstThenRotates() {
        fun entry(id: String, group: String?) = KeyEntry(
            providerId = "gemini", secret = "s-$id",
            group = group, id = id,
        )
        val all = listOf(
            entry("k1", "gmail-a"),
            entry("k2", "gmail-b"),
            entry("k3", "gmail-a"),
            entry("k4", null),
        )
        val source = Wiring.GroupFirstKeySource(
            object : KeySource {
                override fun keysFor(providerId: String) = all
            },
            group = "gmail-b",
        )
        // Pinned group first, everyone else still available to rotate.
        assertEquals(
            listOf("k2", "k1", "k3", "k4"),
            source.keysFor("gemini").map { it.id },
        )
        assertTrue(source.hasKeys("gemini"))
    }
}

/** Audit B4: slice rounds share the one slice deadline. */
class SliceRemainingAuditTest {

    @Test
    fun sliceRemainingShrinksAndFloorsAtZero() {
        assertEquals(
            120_000L,
            Wiring.sliceRemainingMs(120_000L, 1_000L, 1_000L),
        )
        assertEquals(
            30_000L,
            Wiring.sliceRemainingMs(120_000L, 1_000L, 91_000L),
        )
        assertEquals(
            0L,
            Wiring.sliceRemainingMs(120_000L, 1_000L, 999_000L),
        )
    }
}
