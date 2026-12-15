package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.agents.validateDelegateRequest
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.Wiring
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
        // The translated call passes argument validation under
        // both spellings.
        assertNull(
            AgentToolPolicy.validateArguments(
                ExtraBuildTools.OMO_COORDINATE, normalized,
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, normalized,
            ),
        )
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
        // files, so the synthesised coder slice is refused by
        // delegate validation until the coordinator re-issues
        // delegate_slices with an assigned file set. That is the
        // ONLY engine error for the default handoff.
        val normalized = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args("""{"task":"Build a shop site"}"""),
        )
        val errors = validateDelegateRequest(
            Wiring.parseDelegateRequest(normalized),
        ).errors
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("coder slice needs"))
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

        // Malformed subAgents is kept verbatim and refused as an
        // unknown argument; normalizeArgs itself never throws
        // (the loop-signature path calls it pre-dispatch).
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
            assertNotNull(
                AgentToolPolicy.validateArguments(
                    ToolDefs.DELEGATE_SLICES, normalized,
                ),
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

        // More sub-agents than the slice cap: refused by slice
        // count validation, not truncated.
        val many = ExtraBuildTools.normalizeArgs(
            ExtraBuildTools.OMO_COORDINATE,
            args(
                """{"task":"Build it","subAgents":[""" +
                    """"planner","research","research",""" +
                    """"research","research","research",""" +
                    """"reviewer"]}""",
            ),
        )
        assertEquals(7, slicesOf(many).size)
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES, many,
            ),
        )
    }
}
