package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.skills.FrontendDesignGate
import com.farid.websitebuilder.skills.SkillCatalog
import com.farid.websitebuilder.skills.SkillMeta
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.skills.SkillTools
import com.farid.websitebuilder.skills.SkillTriggers
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Parity fix H: bundled skills — frontmatter parsing, trigger
 * matching/injection, the mandatory frontend-design gate, the
 * read_skill/list_skills executor, and ToolDefs gating. The real
 * assets are parsed too, so a malformed SKILL.md fails here, not
 * on the user's phone.
 */
class SkillsTest {

    private fun skillMd(
        name: String,
        description: String = "Does $name things.",
        triggers: String = "alpha, beta phrase",
        body: String = "# $name\n\nBody text.",
    ): String =
        "---\nname: $name\ndescription: $description\n" +
            "triggers: $triggers\n---\n\n$body\n"

    private fun store(): SkillStore = SkillStore { path ->
        val id = path.removePrefix("skills/").removeSuffix("/SKILL.md")
        if (id in SkillCatalog.BUNDLED_IDS) skillMd(id) else null
    }

    private fun metas(): List<SkillMeta> = listOf(
        SkillMeta(
            "frontend-design", "UI design.",
            listOf("design", "landing page", "ওয়েবসাইট"),
        ),
        SkillMeta(
            "testing", "Tests.",
            listOf("test", "unit test"),
        ),
        SkillMeta(
            "security", "Security.",
            listOf("security", "api key"),
        ),
    )

    @Test
    fun parsesFrontmatterAndBody() {
        val skill = SkillCatalog.parse("testing", skillMd("testing"))
        assertNotNull(skill)
        assertEquals("testing", skill!!.meta.id)
        assertEquals(listOf("alpha", "beta phrase"), skill.meta.triggers)
        assertTrue(skill.body.startsWith("# testing"))
    }

    @Test
    fun parseFailsClosedOnMismatchOrMissingFrontmatter() {
        assertNull(SkillCatalog.parse("testing", skillMd("security")))
        assertNull(SkillCatalog.parse("testing", "# no frontmatter"))
        assertNull(
            SkillCatalog.parse(
                "testing",
                "---\nname: testing\n---\n\nBody.",
            ),
        )
    }

    @Test
    fun bundledAssetsAllParseWithTriggers() {
        val assetsDir = findAssetsDir()
        for (id in SkillCatalog.BUNDLED_IDS) {
            val file = File(assetsDir, "skills/$id/SKILL.md")
            assertTrue("missing asset $file", file.isFile)
            val skill = SkillCatalog.parse(id, file.readText())
            assertNotNull("unparseable asset $id", skill)
            assertTrue(
                "no triggers in $id",
                skill!!.meta.triggers.isNotEmpty(),
            )
            assertTrue(
                "body too thin in $id",
                skill.body.length > 500,
            )
        }
    }

    private fun findAssetsDir(): File {
        var dir: File? = File("").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(current, "src/main/assets"),
                File(current, "app/src/main/assets"),
            )) {
                if (File(candidate, "skills").isDirectory) {
                    return candidate
                }
            }
            dir = current.parentFile
        }
        fail("assets/skills not found from ${File("").absolutePath}")
        error("unreachable")
    }

    @Test
    fun triggerMatchRanksPhraseOverKeywordAndCapsAtTopTwo() {
        val matches = SkillTriggers.match(
            "Design a landing page and write a unit test, " +
                "check security too",
            metas(),
        )
        assertEquals(2, matches.size)
        assertEquals("frontend-design", matches[0].id)
        assertEquals("testing", matches[1].id)
    }

    @Test
    fun triggerMatchIsWordBoundedAndHandlesBengali() {
        // "test" inside "latest" must not fire.
        assertTrue(
            SkillTriggers.match("show the latest news", metas())
                .isEmpty(),
        )
        val bengali = SkillTriggers.match(
            "আমার দোকানের ওয়েবসাইট বানাও",
            metas(),
        )
        assertEquals(listOf("frontend-design"), bengali.map { it.id })
        // Naming the skill is decisive.
        val named = SkillTriggers.match(
            "use the security skill please",
            metas(),
        )
        assertEquals("security", named.first().id)
    }

    @Test
    fun injectionNamesTopMatchesOnlyWhenMatched() {
        assertEquals(
            "",
            SkillTriggers.injectionText("hello there", metas()),
        )
        val text = SkillTriggers.injectionText(
            "design a landing page",
            metas(),
        )
        assertTrue(text.contains("read_skill"))
        assertTrue(text.contains("frontend-design"))
        assertTrue(text.contains("mandatory"))
        assertFalse(text.contains("- security"))
    }

    @Test
    fun storeListsReadsAndRejectsUnknown() {
        val store = store()
        assertEquals(
            SkillCatalog.BUNDLED_IDS,
            store.list().map { it.id },
        )
        assertTrue(store.listText().contains("frontend-design"))
        assertTrue(
            store.readText(" Frontend_Design ")
                .contains("# Skill: frontend-design"),
        )
        try {
            store.readText("nope")
            fail("unknown skill must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("frontend-design"))
        }
        try {
            store.readText("  ")
            fail("blank skill must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("needs a skill name"))
        }
    }

    @Test
    fun skillToolsExecutorDispatchesBothTools() {
        val store = store()
        val listed = SkillTools.execute(
            store, ToolDefs.LIST_SKILLS,
            Json.parse("{}").asObject()!!,
        )
        assertTrue(listed.contains("accessibility"))
        val read = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            Json.parse("""{"name":"testing"}""").asObject()!!,
        )
        assertTrue(read.contains("# Skill: testing"))
    }

    @Test
    fun frontendGateBlocksFirstFrontendWriteUntilRead() {
        val gate = FrontendDesignGate()
        assertNotNull(
            gate.checkWrite(ToolDefs.WRITE_FILE, "src/App.tsx"),
        )
        assertNotNull(
            gate.checkWrite(ToolDefs.EDIT_FILE, "src/index.css"),
        )
        assertNotNull(
            gate.checkWrite(
                ToolDefs.GITHUB_WRITE_FILE, "index.html",
            ),
        )
        // Non-frontend writes are never gated.
        assertNull(gate.checkWrite(ToolDefs.WRITE_FILE, "README.md"))
        assertNull(
            gate.checkWrite(
                ToolDefs.WRITE_FILE, "src/App.test.tsx",
            ),
        )
        assertNull(
            gate.checkWrite(
                ToolDefs.WRITE_FILE, "tailwind.config.ts",
            ),
        )
        assertNull(
            gate.checkWrite(ToolDefs.WRITE_FILE, "server/api.ts"),
        )
        // Reading another skill does not satisfy the gate.
        gate.markSkillRead("testing")
        assertFalse(gate.isSatisfied)
        gate.markSkillRead("frontend-design")
        assertTrue(gate.isSatisfied)
        assertNull(gate.checkWrite(ToolDefs.WRITE_FILE, "src/App.tsx"))
    }

    @Test
    fun frontendGateSeedsFromHistoryAndClassifiesPaths() {
        val gate = FrontendDesignGate()
        gate.seed(listOf("security", "frontend_design"))
        assertTrue(gate.isSatisfied)
        assertTrue(
            FrontendDesignGate.isFrontendPath(
                "src/components/Card.ts",
            ),
        )
        assertTrue(
            FrontendDesignGate.isFrontendPath("public\\page.html"),
        )
        assertFalse(
            FrontendDesignGate.isFrontendPath("src/lib/format.ts"),
        )
        assertFalse(
            FrontendDesignGate.isFrontendPath("types.d.ts"),
        )
        assertFalse(FrontendDesignGate.isFrontendPath(""))
    }

    @Test
    fun toolDefsGateSkillsBehindIncludeSkills() {
        val without = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = true, includeDelegate = true,
            includeWebSearch = true, includeGitHub = true,
            includeAskQuestion = true,
            googleToolNames = ToolDefs.GOOGLE_TOOLS,
        )
        assertTrue(without.none { it in ToolDefs.SKILL_TOOLS })
        val with = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = true, includeDelegate = true,
            includeWebSearch = true, includeGitHub = true,
            includeAskQuestion = true,
            googleToolNames = ToolDefs.GOOGLE_TOOLS,
            includeSkills = true,
        )
        assertEquals(ToolDefs.ALL_TOOL_NAMES, with)
        // SEARCH/IMAGE never get skills, even when wired.
        for (mode in listOf(AgentMode.SEARCH, AgentMode.IMAGE)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true, includeDelegate = true,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = true,
                includeSkills = true,
            )
            assertTrue(names.none { it in ToolDefs.SKILL_TOOLS })
        }
        // Schemas appear only when included; no confirmation needed.
        assertTrue(
            ToolDefs.all().none { it.name in ToolDefs.SKILL_TOOLS },
        )
        assertEquals(
            ToolDefs.SKILL_TOOLS,
            ToolDefs.all(includeSkills = true)
                .map { it.name }
                .filter { it in ToolDefs.SKILL_TOOLS }
                .toSet(),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.READ_SKILL,
                Json.parse("""{"name":"testing"}""").asObject()!!,
            ),
        )
        assertEquals(setOf("name"), ToolDefs.ARG_KEYS[ToolDefs.READ_SKILL])
        assertEquals(
            emptySet<String>(),
            ToolDefs.ARG_KEYS[ToolDefs.LIST_SKILLS],
        )
    }
}
