package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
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
 * catalog + every bundled asset are parsed too (5 core + 629
 * website file skills + 37 inline-only website skills = 671), so
 * a malformed SKILL.md fails here, not on the user's phone.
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

    private val extraIds = listOf("pandas", "pocock-tdd", "react-19")

    // The 37 inline-only website registry skills extracted by
    // tools/bundle_skills.py (of 41 inline-only; the other 4 are
    // already hand-written core skills). Pinned by name so a swap
    // cannot hide behind the exact catalog count.
    private val inlineOnlyIds = listOf(
        "applet-seo", "bd-blog-frontend", "bd-business-frontend",
        "bd-media-frontend", "bd-shop-frontend",
        "clawhip-event-routing", "cloudsql-execute-sql",
        "cloudsql-setup", "cloudsql-update-schema",
        "debugging-error-analysis", "figma-import",
        "firebase-integration", "focus-mode", "gemini-api",
        "gemini-interactions-api", "github-import-migration",
        "github-import-rewrite", "google-maps-platform",
        "image-generation", "motion-brew-components",
        "multi-file-context-diff", "oauth-integration",
        "omo-multi-agent-coordination", "omx-structured-execution",
        "open-code-review-delegate", "performance-optimization",
        "planning-mode", "precise-edits", "pwa-integration",
        "real-time-and-multi-user", "security-audit", "shadcn-ui",
        "structured-code-output", "system-instructions-persona",
        "threejs", "ultraworkers-claw-harness",
        "workspace-integration",
    )

    private val openedPaths = mutableListOf<String>()

    private fun catalogText(): String = buildString {
        append("# test catalog\n")
        for (id in SkillCatalog.CORE_IDS + extraIds) {
            append(id).append('\t')
                .append(
                    if (id == "react-19") {
                        "React UI library.\t"
                    } else {
                        "Does $id things.\t"
                    },
                )
                .append("alpha, ").append(id.replace('-', ' '))
                .append('\n')
        }
    }

    private fun store(): SkillStore = SkillStore { path ->
        openedPaths += path
        when {
            path == SkillCatalog.CATALOG_PATH -> catalogText()
            else -> {
                val id = path.removePrefix("skills/")
                    .removeSuffix("/SKILL.md")
                if (id in SkillCatalog.CORE_IDS + extraIds) {
                    skillMd(id)
                } else {
                    null
                }
            }
        }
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
        val catalogFile = File(assetsDir, SkillCatalog.CATALOG_PATH)
        assertTrue("missing catalog $catalogFile", catalogFile.isFile)
        val metas = SkillCatalog.parseCatalog(catalogFile.readText())
        // 5 core first, then 629 website file skills + 37 of the
        // website's 41 inline-only registry skills (the other 4 —
        // frontend-design, code-review, testing, accessibility —
        // are already core), ids unique: 671 = the website's 670
        // registry skills + the app-only core `security`.
        assertEquals(671, metas.size)
        val ids = metas.map { it.id }.toSet()
        for (inlineId in inlineOnlyIds) {
            assertTrue("inline-only skill missing: $inlineId", inlineId in ids)
        }
        // security-audit (inline) is distinct from core security.
        assertTrue("security" in ids && "security-audit" in ids)
        assertEquals(
            SkillCatalog.CORE_IDS,
            metas.take(SkillCatalog.CORE_IDS.size).map { it.id },
        )
        assertEquals(metas.size, metas.map { it.id }.toSet().size)
        // Every catalog id has exactly one flattened asset dir.
        val dirs = File(assetsDir, "skills").listFiles()
            ?.filter { it.isDirectory }?.map { it.name }?.toSet()
        assertEquals(metas.map { it.id }.toSet(), dirs)
        for (meta in metas) {
            val file = File(assetsDir, meta.assetPath)
            assertTrue("missing asset $file", file.isFile)
            val text = file.readText()
            assertFalse(
                "Nexus wording left in ${meta.id}",
                text.contains("Nexus"),
            )
            val skill = SkillCatalog.parse(meta.id, text)
            assertNotNull("unparseable asset ${meta.id}", skill)
            assertEquals(meta.description, skill!!.meta.description)
            assertEquals(meta.triggers, skill.meta.triggers)
            assertTrue(
                "no triggers in ${meta.id}",
                skill.meta.triggers.isNotEmpty(),
            )
            assertTrue(
                "empty body in ${meta.id}",
                skill.body.isNotBlank(),
            )
            if (meta.id in SkillCatalog.CORE_IDS) {
                assertTrue(
                    "core body too thin in ${meta.id}",
                    skill.body.length > 500,
                )
            }
        }
    }

    @Test
    fun realCatalogTriggerMatchKeepsCoreFirst() {
        val assetsDir = findAssetsDir()
        val metas = SkillCatalog.parseCatalog(
            File(assetsDir, SkillCatalog.CATALOG_PATH).readText(),
        )
        val design = SkillTriggers.match(
            "design a landing page for my website", metas,
        )
        assertEquals("frontend-design", design.first().id)
        val pandas = SkillTriggers.match("use pandas please", metas)
        assertEquals(listOf("pandas"), pandas.map { it.id })
        assertTrue(
            SkillTriggers.match("hello there", metas).isEmpty(),
        )
        // Inline-only skills keep their registry triggers and win
        // their niche prompts.
        assertEquals(
            "bd-shop-frontend",
            SkillTriggers.match(
                "bkash diye payment nibo, online shop banao", metas,
            ).first().id,
        )
        assertEquals(
            "motion-brew-components",
            SkillTriggers.match("motion brew animation chai", metas)
                .first().id,
        )
        assertEquals(
            "firebase-integration",
            SkillTriggers.match("add firebase login", metas)
                .first().id,
        )
        // Any bundled skill is readable by its catalog id, and a
        // unique bare suffix resolves to the prefixed id.
        assertEquals(
            "pocock-tdd",
            SkillCatalog.resolveId("tdd", metas),
        )
        assertEquals(
            "code-review",
            SkillCatalog.resolveId("code-review", metas),
        )
        assertNull(SkillCatalog.resolveId("../catalog", metas))
        assertNull(SkillCatalog.resolveId("no-such-skill", metas))
    }

    @Test
    fun parseCatalogDropsMalformedAndDuplicateRows() {
        val metas = SkillCatalog.parseCatalog(
            "# comment\n" +
                "good-one\tGood.\talpha, beta phrase\n" +
                "good-one\tDuplicate.\talpha\n" +
                "Bad Id\tNope.\talpha\n" +
                "missing-cols\tOnly two\n" +
                "blank-desc\t\talpha\n" +
                "\n",
        )
        assertEquals(listOf("good-one"), metas.map { it.id })
        assertEquals(
            listOf("alpha", "beta phrase"), metas[0].triggers,
        )
    }

    @Test
    fun searchRanksIdOverDescriptionAndRequiresAllTokens() {
        val metas = listOf(
            SkillMeta("react-19", "UI library.", listOf("react")),
            SkillMeta("other", "Mentions react here.", listOf("x")),
            SkillMeta("react-native", "Mobile.", listOf("react")),
        )
        assertEquals(
            listOf("react-19", "react-native", "other"),
            SkillCatalog.search(metas, "react", 25).map { it.id },
        )
        assertEquals(
            listOf("react-native"),
            SkillCatalog.search(metas, "react mobile", 25)
                .map { it.id },
        )
        assertTrue(SkillCatalog.search(metas, "  ", 25).isEmpty())
        assertTrue(SkillCatalog.search(metas, "zzz", 25).isEmpty())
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
            SkillCatalog.CORE_IDS + extraIds,
            store.list().map { it.id },
        )
        // Listing reads the catalog only — no skill bodies.
        assertEquals(
            listOf(SkillCatalog.CATALOG_PATH), openedPaths,
        )
        // No query: core skills + search hint, never the full dump.
        val listed = store.listText()
        assertTrue(listed.contains("frontend-design"))
        assertTrue(listed.contains("8 bundled skills"))
        assertTrue(listed.contains("query"))
        assertFalse(listed.contains("react-19"))
        assertTrue(
            listed.lines().size <= SkillStore.MAX_LISTED + 2,
        )
        // Query: ranked matches only, capped.
        val searched = store.listText("react")
        assertTrue(searched.contains("react-19"))
        assertFalse(searched.contains("pandas"))
        assertTrue(
            store.listText("zzzz").contains("No bundled skill"),
        )
        assertTrue(
            store.readText(" Frontend_Design ")
                .contains("# Skill: frontend-design"),
        )
        // Unique bare suffix resolves; reading opens one body.
        openedPaths.clear()
        assertTrue(
            store.readText("tdd").contains("# Skill: pocock-tdd"),
        )
        assertEquals(
            listOf("skills/pocock-tdd/SKILL.md"), openedPaths,
        )
        try {
            store.readText("pocock-nope")
            fail("unknown skill must throw")
        } catch (e: IllegalArgumentException) {
            // Close matches + search hint, not every bundled id.
            assertTrue(e.message!!.contains("pocock-tdd"))
            assertTrue(e.message!!.contains("list_skills"))
            assertFalse(e.message!!.contains("accessibility"))
        }
        try {
            store.readText("  ")
            fail("blank skill must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("needs a skill name"))
        }
    }

    @Test
    fun storeFallsBackToCoreWhenCatalogMissing() {
        val store = SkillStore { path ->
            val id = path.removePrefix("skills/")
                .removeSuffix("/SKILL.md")
            if (id in SkillCatalog.CORE_IDS) skillMd(id) else null
        }
        assertEquals(
            SkillCatalog.CORE_IDS,
            store.list().map { it.id },
        )
        assertTrue(
            store.readText("testing").contains("# Skill: testing"),
        )
    }

    @Test
    fun skillToolsExecutorDispatchesBothTools() {
        val store = store()
        val listed = SkillTools.execute(
            store, ToolDefs.LIST_SKILLS,
            Json.parse("{}").asObject()!!,
        )
        assertTrue(listed.contains("accessibility"))
        val searched = SkillTools.execute(
            store, ToolDefs.LIST_SKILLS,
            Json.parse("{\"query\":\"pandas\"}").asObject()!!,
        )
        assertTrue(searched.contains("- pandas:"))
        assertFalse(searched.contains("- react-19:"))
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
            includeMemoryTools = true,
            includeVersionTools = true,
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
            setOf("query"),
            ToolDefs.ARG_KEYS[ToolDefs.LIST_SKILLS],
        )
    }

    @Test
    fun subagentSlicesCanLoadSkills() {
        // Coder/research/reviewer slices load the same bundled
        // playbooks as the coordinator; planner stays tool-less.
        for (role in listOf(
            AgentRole.CODER, AgentRole.RESEARCH, AgentRole.REVIEWER,
        )) {
            assertTrue(isToolAllowed(role, ToolDefs.READ_SKILL))
            assertTrue(isToolAllowed(role, ToolDefs.LIST_SKILLS))
        }
        assertFalse(isToolAllowed(AgentRole.PLANNER, ToolDefs.READ_SKILL))
    }
}
