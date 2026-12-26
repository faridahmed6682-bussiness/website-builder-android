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
 * website file skills + 37 inline-only website skills
 * + 4 Gemini skills = 675), so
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
        // are already core) + 4 Gemini skills (gemini-api-dev,
        // gemini-live-api-dev, gemini-api-cli,
        // gemini-omni-flash-api), ids unique: 675 = the website's
        // 670 registry skills + the app-only core `security`
        // + the 4 Gemini skills + 3 local script-free playbooks
        // (form-filler, ocr-pro, social-media-manager).
        assertEquals(678, metas.size)
        for (geminiId in listOf(
            "gemini-api-dev", "gemini-live-api-dev",
            "gemini-api-cli", "gemini-omni-flash-api",
        )) {
            assertTrue(
                "Gemini skill missing: $geminiId",
                metas.any { it.id == geminiId },
            )
            // Attributed local summary pointing at the Docs MCP
            // read tools, never an unattributed verbatim copy.
            val body = File(
                assetsDir, "skills/$geminiId/SKILL.md",
            ).readText()
            assertTrue(body.contains("google-gemini/gemini-skills"))
            assertTrue(body.contains("Apache License 2.0"))
            assertTrue(
                body.contains("mcp_gemini_docs_gemini_search_docs"),
            )
            assertTrue(
                body.contains("mcp_gemini_docs_gemini_get_doc"),
            )
        }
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
    fun workspaceIntegrationCatalogRowMatchesHonestFrontmatter() {
        // F9: the catalog row is what list_skills/trigger matching
        // show before the body is read, so it must carry the same
        // honest read-only limits as the SKILL.md frontmatter —
        // not the old client-side OAuth / Bearer-header wording,
        // which invited putting tokens in generated code.
        val assetsDir = findAssetsDir()
        val metas = SkillCatalog.parseCatalog(
            File(assetsDir, SkillCatalog.CATALOG_PATH).readText(),
        )
        val meta = metas.single { it.id == "workspace-integration" }
        val skill = SkillCatalog.parse(
            meta.id,
            File(assetsDir, meta.assetPath).readText(),
        )
        assertNotNull(skill)
        assertEquals(skill!!.meta.description, meta.description)
        assertEquals(skill.meta.triggers, meta.triggers)
        assertTrue(meta.description.contains("read-only"))
        assertTrue(
            meta.description.contains("Docs and Sheets by link/ID"),
        )
        assertTrue(
            meta.description.contains("no tokens in chat or code"),
        )
        assertFalse(meta.description.contains("client-side OAuth"))
        assertFalse(meta.description.contains("Bearer"))
        // Docs/Sheets cannot be listed/searched or edited; the
        // body the catalog row points at must keep saying so.
        assertTrue(
            skill.body.contains("cannot be listed or searched"),
        )
        assertTrue(skill.body.contains("edit/upload"))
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
                "one-col-only\n" +
                "\n",
        )
        assertEquals(listOf("good-one"), metas.map { it.id })
        assertEquals(
            listOf("alpha", "beta phrase"), metas[0].triggers,
        )
    }

    @Test
    fun parseCatalogRecoversDegradedRowsInsteadOfDroppingSkills() {
        // BOM on the first (core) row, a tab inside a
        // description, a two-column row and a blank description
        // must not make skills unloadable.
        val metas = SkillCatalog.parseCatalog(
            "\uFEFFfrontend-design\tDesign.\tdesign, landing page\n" +
                "tabbed\tHas\ta tab inside.\talpha\n" +
                "two-cols\tOnly a description.\n" +
                "blank-desc\t\talpha\n",
        )
        assertEquals(
            listOf(
                "frontend-design", "tabbed", "two-cols",
                "blank-desc",
            ),
            metas.map { it.id },
        )
        assertEquals("Has a tab inside.", metas[1].description)
        assertEquals(listOf("alpha"), metas[1].triggers)
        assertEquals("Only a description.", metas[2].description)
        assertTrue(metas[2].triggers.isEmpty())
        assertEquals("blank desc", metas[3].description)
    }

    @Test
    fun resolveIdAcceptsEverySpellingModelsUse() {
        val metas = SkillCatalog.CORE_IDS.map {
            SkillMeta(it, "Core.", listOf("x"))
        } + listOf(
            SkillMeta("pocock-tdd", "TDD.", listOf("tdd")),
            SkillMeta("playwright-skill", "PW.", listOf("pw")),
            SkillMeta("canvas-design", "Canvas.", listOf("canvas")),
        )
        for (spelling in listOf(
            "frontend-design",
            " Frontend_Design ",
            "`frontend-design`",
            "\"frontend-design\"",
            "frontend design",
            "skills/frontend-design/SKILL.md",
            "./skills/frontend-design/",
            "assets/skills/frontend-design",
            "frontend-design.md",
            "frontend-design skill",
            "skill: frontend-design",
            "website/frontend-design",
        )) {
            assertEquals(
                spelling,
                "frontend-design",
                SkillCatalog.resolveId(spelling, metas),
            )
        }
        // Website namespaced name flattens to the catalog id.
        assertEquals(
            "pocock-tdd",
            SkillCatalog.resolveId("pocock/tdd", metas),
        )
        // A real id ending in -skill still resolves exactly,
        // not to a stripped non-existent id.
        assertEquals(
            "playwright-skill",
            SkillCatalog.resolveId("playwright-skill", metas),
        )
        // Ambiguous bare name: no guess, exact candidates named.
        assertNull(SkillCatalog.resolveId("design", metas))
        assertEquals(
            listOf("frontend-design", "canvas-design"),
            SkillCatalog.ambiguousIds("design", metas),
        )
        assertNull(SkillCatalog.resolveId("../catalog", metas))
        assertNull(SkillCatalog.resolveId("no-such-skill", metas))
    }

    @Test
    fun parseAcceptsAuthorDialectFrontmatter() {
        // BOM + CRLF + trailing-space delimiters + quoted
        // scalars + flow-style triggers.
        val quoted = SkillCatalog.parse(
            "testing",
            "\uFEFF--- \r\nname: \"testing\"\r\n" +
                "description: 'Tests things.'\r\n" +
                "triggers: [alpha, \"beta phrase\"]\r\n" +
                "--- \r\n\r\n# testing\r\n\r\nBody.\r\n",
        )
        assertNotNull(quoted)
        assertEquals("Tests things.", quoted!!.meta.description)
        assertEquals(
            listOf("alpha", "beta phrase"), quoted.meta.triggers,
        )
        // Block-style trigger list + folded description.
        val block = SkillCatalog.parse(
            "testing",
            "---\nname: testing\ndescription: >\n" +
                "  Tests things\n  thoroughly.\n" +
                "triggers:\n  - alpha\n  - beta phrase\n" +
                "---\n\nBody.\n",
        )
        assertNotNull(block)
        assertEquals(
            "Tests things thoroughly.", block!!.meta.description,
        )
        assertEquals(
            listOf("alpha", "beta phrase"), block.meta.triggers,
        )
        // Namespaced frontmatter name matches the flattened id.
        val namespaced = SkillCatalog.parse(
            "pocock-tdd",
            skillMd("pocock/tdd"),
        )
        assertNotNull(namespaced)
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
            // WhatsApp is connected-only: ALL_TOOL_NAMES (which
            // includes whatsapp_*) is reached only with the flag
            // the engine derives from handler availability.
            includeWhatsApp = true,
            includeDeploySite = true,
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
    fun storeLoadsCatalogEvenWhenCoreRowsAreShuffledOrMissing() {
        // Catalog with core rows shuffled and one core row
        // (security) missing entirely: the old acceptance test
        // rejected the whole catalog to the 5-skill fallback.
        val rows = listOf(
            "pandas", "testing", "frontend-design",
            "accessibility", "code-review", "react-19",
        )
        val catalog = rows.joinToString("\n") {
            "$it\tDoes $it things.\talpha"
        }
        val store = SkillStore { path ->
            when {
                path == SkillCatalog.CATALOG_PATH -> catalog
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
        assertEquals(
            SkillCatalog.CORE_IDS + listOf("pandas", "react-19"),
            store.list().map { it.id },
        )
        assertTrue(
            store.readText("pandas").contains("# Skill: pandas"),
        )
        assertTrue(
            store.readText("security")
                .contains("# Skill: security"),
        )
    }

    @Test
    fun storeRecoversAfterTransientCatalogReadFailure() {
        var catalogReads = 0
        val store = SkillStore { path ->
            when {
                path == SkillCatalog.CATALOG_PATH -> {
                    catalogReads++
                    // First read fails transiently.
                    if (catalogReads == 1) null else catalogText()
                }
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
        // Degraded to core, but not pinned there.
        assertEquals(
            SkillCatalog.CORE_IDS,
            store.list().map { it.id },
        )
        assertEquals(
            SkillCatalog.CORE_IDS + extraIds,
            store.list().map { it.id },
        )
    }

    @Test
    fun readTextDistinguishesUnloadableAndAmbiguous() {
        // Catalog lists pandas, but its asset is missing:
        // "bundled but could not be loaded", not "unknown".
        val broken = SkillStore { path ->
            when {
                path == SkillCatalog.CATALOG_PATH -> catalogText()
                path == "skills/pandas/SKILL.md" -> null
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
        try {
            broken.readText("pandas")
            fail("unloadable skill must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("could not be loaded"))
            assertTrue(e.message!!.contains("Do not retry"))
        }
        // Ambiguous bare name names the exact candidates.
        val ambiguous = SkillStore { path ->
            when (path) {
                SkillCatalog.CATALOG_PATH ->
                    SkillCatalog.CORE_IDS.joinToString("\n") {
                        "$it\tCore.\talpha"
                    } + "\ncanvas-design\tCanvas.\talpha\n"
                else -> {
                    val id = path.removePrefix("skills/")
                        .removeSuffix("/SKILL.md")
                    skillMd(id)
                }
            }
        }
        try {
            ambiguous.readText("design")
            fail("ambiguous skill must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("ambiguous"))
            assertTrue(e.message!!.contains("frontend-design"))
            assertTrue(e.message!!.contains("canvas-design"))
        }
    }

    @Test
    fun skillToolsAcceptAliasArgumentSpellings() {
        val store = store()
        val bySkill = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            Json.parse("""{"skill":"testing"}""").asObject()!!,
        )
        assertTrue(bySkill.contains("# Skill: testing"))
        val byPath = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            Json.parse(
                """{"path":"skills/testing/SKILL.md"}""",
            ).asObject()!!,
        )
        assertTrue(byPath.contains("# Skill: testing"))
        val byArray = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            Json.parse("""{"name":["testing"]}""").asObject()!!,
        )
        assertTrue(byArray.contains("# Skill: testing"))
        val searched = SkillTools.execute(
            store, ToolDefs.LIST_SKILLS,
            Json.parse("""{"q":"pandas"}""").asObject()!!,
        )
        assertTrue(searched.contains("- pandas:"))
    }

    @Test
    fun triggerMatchHandlesSeparatorAndCaseVariants() {
        val variantMetas = listOf(
            SkillMeta(
                "frontend-design", "UI.",
                listOf("front-end", "landing-page"),
            ),
            SkillMeta(
                "pipeline", "CI.",
                listOf("ci/cd", "Don't Break"),
            ),
        )
        // Hyphenated trigger, spaced prompt (and a newline
        // inside the phrase).
        assertEquals(
            "frontend-design",
            SkillTriggers.match(
                "build the front\nend please", variantMetas,
            ).first().id,
        )
        assertEquals(
            "frontend-design",
            SkillTriggers.match(
                "a landing page please", variantMetas,
            ).first().id,
        )
        // Slash trigger, spaced prompt; curly apostrophe and
        // mixed-case trigger.
        assertEquals(
            "pipeline",
            SkillTriggers.match(
                "set up ci cd", variantMetas,
            ).first().id,
        )
        assertEquals(
            "pipeline",
            SkillTriggers.match(
                "don\u2019t break it", variantMetas,
            ).first().id,
        )
    }

    @Test
    fun searchRanksExactIdFirst() {
        val metas = listOf(
            SkillMeta("pocock-code-review", "Review.", listOf("x")),
            SkillMeta("code-review", "Review.", listOf("x")),
        )
        assertEquals(
            "code-review",
            SkillCatalog.search(metas, "code-review", 25)
                .first().id,
        )
        assertEquals(
            "pocock-code-review",
            SkillCatalog.search(metas, "pocock/code-review", 25)
                .first().id,
        )
    }

    @Test
    fun frontendGateAcceptsAliasSpellingsAndTools() {
        for (spelling in listOf(
            "skills/frontend-design/SKILL.md",
            "frontend-design skill",
            "`frontend-design`",
        )) {
            val gate = FrontendDesignGate()
            gate.markSkillRead(spelling)
            assertTrue(spelling, gate.isSatisfied)
        }
        val gate = FrontendDesignGate()
        // Site-alias write tools must not bypass the gate.
        assertNotNull(
            gate.checkWrite(
                "multi_replace_file_content", "src/App.tsx",
            ),
        )
        assertNotNull(gate.checkWrite("move", "src/App.tsx"))
        assertNotNull(
            gate.checkWrite(ToolDefs.WRITE_FILE, "page.mdx"),
        )
        assertTrue(
            FrontendDesignGate.isFrontendPath(
                "src/widgets/Card.cts",
            ),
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
