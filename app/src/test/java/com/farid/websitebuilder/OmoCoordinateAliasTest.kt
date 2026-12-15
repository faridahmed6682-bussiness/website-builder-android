package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.agents.validateDelegateRequest
import com.farid.websitebuilder.bg.BuildProgressClassifier
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildEventType
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.ui.WorkingPanelData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S11: site `omo_coordinate` (task/context/subAgents) is an alias
 * of `delegate_slices` (goal/architecture/slices) via
 * ExtraBuildTools.ALIASES + normalizeArgs. Canonical keys win,
 * unknown keys/roles are refused by argument validation, and the
 * alias is never advertised nor available to subagents.
 */
class OmoCoordinateAliasTest {

    private fun args(json: String): JsonValue.Obj =
        Json.parse(json).asObject()!!

    private fun slicesOf(normalized: JsonValue.Obj) =
        normalized["slices"]!!.asArray()!!.items
            .map { it.asObject()!! }

    private fun rolesOf(normalized: JsonValue.Obj) =
        slicesOf(normalized).map { it.optString("role") }

    @Test
    fun omoCanonicalisesToDelegateSlicesNeverAdvertised() {
        assertEquals(
            ToolDefs.DELEGATE_SLICES,
            ExtraBuildTools.canonical(ExtraBuildTools.OMO_COORDINATE),
        )
        assertEquals(
            ToolDefs.DELEGATE_SLICES,
            ExtraBuildTools.ALIASES[ExtraBuildTools.OMO_COORDINATE],
        )
        // Alias only: not advertised, not an ExtraBuildTools tool
        // (dispatch must route it to the delegate handler).
        assertFalse(
            ExtraBuildTools.OMO_COORDINATE in ToolDefs.ALL_TOOL_NAMES,
        )
        assertFalse(
            ExtraBuildTools.OMO_COORDINATE in ExtraBuildTools.NAMES,
        )
        assertFalse(ToolDefs.DELEGATE_SLICES in ExtraBuildTools.NAMES)
        // Depth = 1 fence covers the alias spelling too.
        for (role in AgentRole.entries) {
            assertFalse(
                isToolAllowed(role, ExtraBuildTools.OMO_COORDINATE),
            )
        }
    }

    @Test
    fun taskContextAndDefaultHandoffTranslate() {
        val normalized = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Build a shop site",""" +
                    """"context":"React + Tailwind"}""",
            ),
        )
        assertEquals("Build a shop site", normalized.optString("goal"))
        assertEquals(
            "React + Tailwind",
            normalized.optString("architecture"),
        )
        assertFalse(normalized.entries.containsKey("task"))
        assertFalse(normalized.entries.containsKey("context"))
        assertFalse(normalized.entries.containsKey("subAgents"))
        // Default planner -> coder -> reviewer, chained.
        assertEquals(
            listOf("planner", "coder", "reviewer"),
            rolesOf(normalized),
        )
        val slices = slicesOf(normalized)
        assertEquals(
            listOf("planner", "coder", "reviewer"),
            slices.map { it.optString("id") },
        )
        assertNull(slices[0]["depends_on"])
        assertEquals(
            listOf("planner"),
            slices[1]["depends_on"]!!.asArray()!!.items
                .map { it.asStringOrNull() },
        )
        assertEquals(
            listOf("coder"),
            slices[2]["depends_on"]!!.asArray()!!.items
                .map { it.asStringOrNull() },
        )
        for (slice in slices) {
            assertTrue(slice.optString("title").isNotBlank())
            assertTrue(
                slice.optString("prompt")
                    .contains("Build a shop site"),
            )
        }
        // The synthesised coder has no assigned files (the site
        // call names none), so argument validation refuses the
        // call as a FAILED tool call under both spellings, with
        // the actionable fix — it must not dispatch and then
        // bookkeep the engine rejection as success.
        for (spelling in listOf(
            ExtraBuildTools.OMO_COORDINATE,
            ToolDefs.DELEGATE_SLICES,
        )) {
            val refusal = AgentToolPolicy.validateArguments(
                spelling, normalized,
            )
            assertNotNull(refusal)
            assertTrue(refusal!!.contains("no assigned files"))
            assertTrue(refusal.contains("nothing was run"))
            assertTrue(
                refusal.contains("re-issue delegate_slices"),
            )
            assertTrue(refusal.contains("disjoint"))
        }
    }

    @Test
    fun subAgentsSynthesiseChainedSlices() {
        val normalized = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Fix checkout","subAgents":""" +
                    """["Architect","Executor","Reviewer"]}""",
            ),
        )
        assertEquals(
            listOf("planner", "coder", "reviewer"),
            rolesOf(normalized),
        )

        // Canonical role ids, case/space-insensitive, duplicates
        // get unique ids and stay chained in order.
        val dup = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Research then plan","subAgents":""" +
                    """[" research ","Planner","planner"]}""",
            ),
        )
        assertEquals(
            listOf("research", "planner", "planner"),
            rolesOf(dup),
        )
        assertEquals(
            listOf("research", "planner", "planner-2"),
            slicesOf(dup).map { it.optString("id") },
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, dup,
            ),
        )
        // File-free roles synthesise a request the delegate
        // engine itself accepts.
        val request = Wiring.parseDelegateRequest(dup)
        assertEquals("Research then plan", request.goal)
        assertEquals(
            listOf(
                AgentRole.RESEARCH,
                AgentRole.PLANNER,
                AgentRole.PLANNER,
            ),
            request.slices.map { it.role },
        )
        assertEquals(
            emptyList<String>(),
            validateDelegateRequest(request).errors,
        )

        // Empty subAgents = the default handoff.
        val empty = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args("""{"task":"Build it","subAgents":[]}"""),
        )
        assertEquals(
            listOf("planner", "coder", "reviewer"),
            rolesOf(empty),
        )
    }

    @Test
    fun synthesisedCoderNeedsAssignedFilesAtEngine() {
        // Honest limit of the translation: the site call names no
        // files, so the synthesised coder slice is refused until
        // the coordinator re-issues delegate_slices with disjoint
        // assigned files. That is the ONLY engine error for the
        // default handoff, and it is actionable at both layers
        // (argument validation refuses first, as a failed call;
        // engine validation is the backstop).
        val normalized = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args("""{"task":"Build a shop site"}"""),
        )
        val errors = validateDelegateRequest(
            Wiring.parseDelegateRequest(normalized),
        ).errors
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("coder slice needs"))
        assertTrue(
            errors.single().contains("re-issue delegate_slices"),
        )
        assertTrue(errors.single().contains("disjoint"))
    }

    @Test
    fun fileLessTesterAndCanonicalCoderRefusedActionably() {
        // Synthesised tester: same failed, actionable refusal.
        val tester = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Verify it","subAgents":""" +
                    """["Architect","tester"]}""",
            ),
        )
        val testerRefusal = AgentToolPolicy.validateArguments(
            ExtraBuildTools.OMO_COORDINATE, tester,
        )
        assertNotNull(testerRefusal)
        assertTrue(testerRefusal!!.contains("(tester)"))
        assertTrue(testerRefusal.contains("no assigned files"))
        assertTrue(
            testerRefusal.contains("re-issue delegate_slices"),
        )
        assertTrue(testerRefusal.contains("disjoint"))
        assertTrue(testerRefusal.contains("depends_on"))
        val testerErrors = validateDelegateRequest(
            Wiring.parseDelegateRequest(tester),
        ).errors
        assertTrue(
            testerErrors.single()
                .contains("re-issue delegate_slices"),
        )

        // Canonical delegate_slices with a file-less coder (or
        // an empty files list) is refused the same way, before
        // dispatch — never a successful no-op.
        for (files in listOf("", ""","files":[]""")) {
            val canonical = args(
                """{"goal":"g","slices":[""" +
                    """{"id":"c1","role":"coder","title":"Code",""" +
                    """"prompt":"Code it"$files},""" +
                    """{"id":"r1","role":"reviewer",""" +
                    """"title":"Review","prompt":"Review it",""" +
                    """"depends_on":["c1"]}]}""",
            )
            val refusal = AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, canonical,
            )
            assertNotNull(refusal)
            assertTrue(refusal!!.contains("no assigned files"))
            assertTrue(
                refusal.contains("re-issue delegate_slices"),
            )
            assertTrue(refusal.contains("disjoint"))
        }

        // Assigned disjoint files pass argument validation.
        val assigned = args(
            """{"goal":"g","slices":[""" +
                """{"id":"c1","role":"coder","title":"Code",""" +
                """"prompt":"Code it","files":["index.html"]},""" +
                """{"id":"t1","role":"tester","title":"Verify",""" +
                """"prompt":"Verify it","files":["index.html"],""" +
                """"depends_on":["c1"]}]}""",
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, assigned,
            ),
        )
    }

    @Test
    fun omoLabelSitesMatchDelegateSlices() {
        // Progress classifier: the alias spelling logs OMO,
        // exactly like the canonical name.
        assertEquals(
            BuildEventType.OMO,
            BuildProgressClassifier
                .classify("omo_coordinate Build a shop")
                .single().type,
        )
        assertEquals(
            BuildProgressClassifier.classify("delegate_slices"),
            BuildProgressClassifier.classify("omo_coordinate"),
        )
        // Working-panel label: same human label, never the raw
        // humanised "omo coordinate".
        assertEquals(
            WorkingPanelData.toolLabelBn("delegate_slices"),
            WorkingPanelData.toolLabelBn("omo_coordinate"),
        )
        assertEquals(
            "Delegate tasks to team",
            WorkingPanelData.toolLabelBn("omo_coordinate"),
        )
    }

    @Test
    fun canonicalKeysWinOverSiteSpellings() {
        val normalized = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"site task","goal":"canonical goal",""" +
                    """"context":"site context",""" +
                    """"architecture":"canonical architecture",""" +
                    """"subAgents":["Architect","Reviewer"],""" +
                    """"slices":[{"id":"s1","role":"research",""" +
                    """"title":"Look","prompt":"Look around"},""" +
                    """{"id":"s2","role":"planner",""" +
                    """"title":"Plan","prompt":"Plan it",""" +
                    """"depends_on":["s1"]}]}""",
            ),
        )
        assertEquals("canonical goal", normalized.optString("goal"))
        assertEquals(
            "canonical architecture",
            normalized.optString("architecture"),
        )
        // Canonical slices kept verbatim; no synthesis.
        assertEquals(listOf("research", "planner"), rolesOf(normalized))
        assertFalse(normalized.entries.containsKey("task"))
        assertFalse(normalized.entries.containsKey("context"))
        assertFalse(normalized.entries.containsKey("subAgents"))
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, normalized,
            ),
        )

        // A canonical delegate_slices call with site keys mixed
        // in translates the same way.
        val mixed = ExtraBuildTools.normalizeArgs(
            ToolDefs.DELEGATE_SLICES,
            args(
                """{"task":"Mixed call","subAgents":""" +
                    """["Architect","Reviewer"]}""",
            ),
        )
        assertEquals("Mixed call", mixed.optString("goal"))
        assertEquals(listOf("planner", "reviewer"), rolesOf(mixed))

        // A purely canonical call passes through unchanged.
        val canonical = args(
            """{"goal":"g","slices":[{"id":"s1",""" +
                """"role":"planner","title":"Plan",""" +
                """"prompt":"Plan it"}]}""",
        )
        assertEquals(
            canonical,
            ExtraBuildTools.normalizeArgs(
                ToolDefs.DELEGATE_SLICES, canonical,
            ),
        )
    }

    @Test
    fun unknownKeysRolesAndShapesAreRefused() {
        // Unknown top-level key is kept, then refused.
        val unknownKey = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args("""{"task":"Build it","bogus":true}"""),
        )
        assertTrue(unknownKey.entries.containsKey("bogus"))
        val keyError = AgentToolPolicy.validateArguments(
            ToolDefs.DELEGATE_SLICES, unknownKey,
        )
        assertNotNull(keyError)
        assertTrue(keyError!!.contains("Unknown argument 'bogus'"))

        // Unknown sub-agent name becomes a raw-role slice, then
        // role validation refuses it (never silently remapped).
        val unknownRole = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Build it","subAgents":""" +
                    """["Architect","Wizard"]}""",
            ),
        )
        assertEquals(listOf("planner", "Wizard"), rolesOf(unknownRole))
        val roleError = AgentToolPolicy.validateArguments(
            ToolDefs.DELEGATE_SLICES, unknownRole,
        )
        assertNotNull(roleError)
        assertTrue(roleError!!.contains("Slice role must be one of"))

        // Malformed subAgents is kept verbatim and refused
        // actionably; normalizeArgs itself never throws (the
        // loop-signature path calls it pre-dispatch).
        for (bad in listOf(
            """{"task":"Build it","subAgents":"Architect"}""",
            """{"task":"Build it","subAgents":[42,"Reviewer"]}""",
            """{"task":"Build it","subAgents":["","Reviewer"]}""",
        )) {
            val normalized = ExtraBuildTools.normalizeArgs(
                ExtraBuildTools.OMO_COORDINATE, args(bad),
            )
            assertTrue(normalized.entries.containsKey("subAgents"))
            assertFalse(normalized.entries.containsKey("slices"))
            val refusal = AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, normalized,
            )
            assertNotNull(refusal)
            assertTrue(refusal!!.contains("subAgents"))
            assertTrue(
                refusal.contains("re-issue delegate_slices"),
            )
        }

        // Missing task and no goal: required-argument refusal,
        // not a synthesised empty goal.
        val noTask = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args("""{"context":"only context"}"""),
        )
        assertFalse(noTask.entries.containsKey("goal"))
        val missing = AgentToolPolicy.validateArguments(
            ToolDefs.DELEGATE_SLICES, noTask,
        )
        assertNotNull(missing)
        assertTrue(missing!!.contains("Missing required argument 'goal'"))

        // More sub-agents than the slice cap: synthesis is
        // capped BEFORE allocation — no slices are synthesised
        // at all (and nothing is silently truncated to 6); the
        // subAgents array is kept verbatim and argument
        // validation refuses it actionably as a failed call.
        val many = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Build it","subAgents":[""" +
                    """"planner","research","research",""" +
                    """"research","research","research",""" +
                    """"reviewer"]}""",
            ),
        )
        assertFalse(many.entries.containsKey("slices"))
        assertEquals(
            7,
            many["subAgents"]!!.asArray()!!.items.size,
        )
        val manyRefusal = AgentToolPolicy.validateArguments(
            ToolDefs.DELEGATE_SLICES, many,
        )
        assertNotNull(manyRefusal)
        assertTrue(manyRefusal!!.contains("7 entries"))
        assertTrue(manyRefusal.contains("max 6"))
        assertTrue(manyRefusal.contains("nothing was run"))
        assertTrue(
            manyRefusal.contains("re-issue delegate_slices"),
        )
        assertTrue(manyRefusal.contains("disjoint"))

        // A huge subAgents array likewise synthesises nothing:
        // normalizeArgs must not allocate a slice (with prompt)
        // per entry on the pre-dispatch path.
        val huge = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Build it","subAgents":[""" +
                    List(10_000) { "\"research\"" }
                        .joinToString(",") + "]}",
            ),
        )
        assertFalse(huge.entries.containsKey("slices"))
        assertEquals(
            10_000,
            huge["subAgents"]!!.asArray()!!.items.size,
        )
        val hugeRefusal = AgentToolPolicy.validateArguments(
            ExtraBuildTools.OMO_COORDINATE, huge,
        )
        assertNotNull(hugeRefusal)
        assertTrue(hugeRefusal!!.contains("10000 entries"))
        assertTrue(hugeRefusal.contains("max 6"))
    }
}
