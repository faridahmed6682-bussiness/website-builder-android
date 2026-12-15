package com.farid.websitebuilder

import com.farid.websitebuilder.chat.BuildScaffold
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.skills.Skill
import com.farid.websitebuilder.skills.SkillCatalog
import com.farid.websitebuilder.skills.SkillMeta
import com.farid.websitebuilder.skills.SkillStore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Site-exact build scaffold + skill preload + PLAN.md/tasks.md
 * (chat/BuildScaffold.kt, hooked from core/App.kt): stack
 * default, deterministic scaffold seeding, stub/corrupt
 * package.json handling, top-3 + frontend-developer preload,
 * and plan persistence without resume duplication.
 */
class BuildScaffoldTest {

    private fun tempProject(): ProjectFiles {
        val dir = Files.createTempDirectory("wba-scaffold")
            .toFile()
        dir.deleteOnExit()
        return ProjectFiles(dir)
    }

    private fun read(files: ProjectFiles, path: String): String =
        File(files.root, path).readText(Charsets.UTF_8)

    private fun skillMd(id: String): String =
        "---\nname: $id\ndescription: Does $id things.\n" +
            "triggers: alpha\n---\n\n# $id\n\nBody of $id.\n"

    /** Catalog with the 5 core skills first (store requirement). */
    private fun skillStore(): SkillStore {
        val ids = SkillCatalog.CORE_IDS + listOf(
            "frontend-developer", "shop-frontend", "blog-frontend",
        )
        val triggers = mapOf(
            "frontend-design" to "website, design, shop",
            "frontend-developer" to "frontend",
            "shop-frontend" to "shop, store, ecommerce",
            "blog-frontend" to "blog",
        )
        val catalog = buildString {
            for (id in ids) {
                append(id).append('\t')
                    .append("Does $id things.").append('\t')
                    .append(triggers[id] ?: "alpha").append('\n')
            }
        }
        val assets = HashMap<String, String>()
        assets[SkillCatalog.CATALOG_PATH] = catalog
        for (id in ids) assets["skills/$id/SKILL.md"] = skillMd(id)
        return SkillStore { path -> assets[path] }
    }

    // ------------------------------------------------------------ stack

    @Test
    fun `stack defaults to react for all site types`() {
        for (prompt in listOf(
            "build a shop website",
            "create a SaaS analytics dashboard with charts",
            "build a personal blog site",
            "build a landing page for an architecture studio",
            "একটি অনলাইন দোকান বানাও",
            "make a portfolio",
        )) {
            assertEquals(
                prompt,
                BuildScaffold.BuildStack.REACT,
                BuildScaffold.detectPreferredBuildStack(prompt),
            )
        }
    }

    @Test
    fun `html only on explicit ask`() {
        for (prompt in listOf(
            "build a todo app in plain html without react",
            "make a vanilla html page",
            "single html file please",
            "static html site, no react",
            "শুধু html দিয়ে বানাও",
            "এক ফাইলে বানাও",
            "",
        )) {
            assertEquals(
                prompt,
                BuildScaffold.BuildStack.HTML,
                BuildScaffold.detectPreferredBuildStack(prompt),
            )
        }
    }

    // --------------------------------------------------------- scaffold

    @Test
    fun `scaffold bundle is the site bundle, package json last`() {
        val files = BuildScaffold.scaffoldFiles("My Session_1")
        assertEquals(
            listOf(
                "vite.config.ts", "tsconfig.json", "index.html",
                "src/main.tsx", "src/App.tsx", "src/index.css",
                "src/vite-env.d.ts", "package.json",
            ),
            files.map { it.first },
        )
        val byPath = files.toMap()
        val manifest = Json.parseOrNull(byPath.getValue("package.json"))
            as JsonValue.Obj
        assertEquals("my-session-1", manifest.optString("name"))
        val deps = manifest["dependencies"] as JsonValue.Obj
        assertEquals("^19.0.1", deps.optString("react"))
        assertEquals("^19.0.1", deps.optString("react-dom"))
        val devDeps = manifest["devDependencies"] as JsonValue.Obj
        assertEquals("^8.3.0", devDeps.optString("vite"))
        assertEquals(
            "^6.1.1", devDeps.optString("@vitejs/plugin-react"),
        )
        val scripts = manifest["scripts"] as JsonValue.Obj
        assertEquals(
            "tsc --noEmit && vite build", scripts.optString("build"),
        )
        val index = byPath.getValue("index.html")
        assertTrue(index.contains("<div id=\"root\"></div>"))
        assertTrue(index.contains("src=\"/src/main.tsx\""))
        // Tailwind Play CDN: the URL the site injects in preview.
        assertTrue(index.contains("https://cdn.tailwindcss.com"))
        assertTrue(
            byPath.getValue("src/main.tsx")
                .contains("createRoot(document.getElementById('root')!)"),
        )
        assertTrue(
            byPath.getValue("tsconfig.json")
                .contains("\"jsx\": \"react-jsx\""),
        )
    }

    @Test
    fun `ensure scaffold seeds fresh project and never overwrites`() {
        val files = tempProject()
        val first = BuildScaffold.ensureScaffold(files, "sess-1")
        assertEquals(8, first.written.size)
        assertTrue(first.failures.isEmpty())
        assertEquals("package.json", first.written.last())

        // Model replaces App.tsx; a re-run must preserve it and
        // write nothing.
        files.write("src/App.tsx", "export default function App() { return null; }\n")
        val second = BuildScaffold.ensureScaffold(files, "sess-1")
        assertTrue(second.written.isEmpty())
        assertEquals(8, second.existing.size)
        assertTrue(
            read(files, "src/App.tsx").contains("return null"),
        )
    }

    @Test
    fun `stub package json is merged, corrupt is backed aside`() {
        val files = tempProject()
        files.write(
            "package.json",
            """{"name":"mine","dependencies":{"axios":"^1.0.0"},""" +
                """"scripts":{"dev":"my-dev"}}""",
        )
        val merged = BuildScaffold.ensureScaffold(files, "sess-2")
        assertTrue("package.json" in merged.written)
        assertNull(merged.corruptBackup)
        val manifest = Json.parseOrNull(read(files, "package.json"))
            as JsonValue.Obj
        assertEquals("mine", manifest.optString("name"))
        val deps = manifest["dependencies"] as JsonValue.Obj
        assertEquals("^1.0.0", deps.optString("axios"))
        assertEquals("^19.0.1", deps.optString("react"))
        val scripts = manifest["scripts"] as JsonValue.Obj
        assertEquals("my-dev", scripts.optString("dev"))
        assertEquals(
            "tsc --noEmit && vite build", scripts.optString("build"),
        )

        val corrupt = tempProject()
        corrupt.write("package.json", "{not json")
        val repaired = BuildScaffold.ensureScaffold(corrupt, "sess-3")
        assertNotNull(repaired.corruptBackup)
        assertEquals(
            "{not json",
            read(corrupt, repaired.corruptBackup!!),
        )
        val replaced = Json.parseOrNull(
            read(corrupt, "package.json"),
        ) as JsonValue.Obj
        assertEquals("sess-3", replaced.optString("name"))
    }

    // ------------------------------------------------------ skill preload

    @Test
    fun `preload is top three plus frontend developer for react`() {
        val metas = listOf(
            SkillMeta("a-skill", "A.", listOf("shop")),
            SkillMeta("b-skill", "B.", listOf("shop")),
            SkillMeta("c-skill", "C.", listOf("shop")),
            SkillMeta("d-skill", "D.", listOf("shop")),
            SkillMeta(
                "frontend-developer", "FE.", listOf("frontend"),
            ),
        )
        val react = BuildScaffold.preloadMetas(
            "build a shop", BuildScaffold.BuildStack.REACT, metas,
        )
        assertEquals(
            listOf("a-skill", "b-skill", "c-skill", "frontend-developer"),
            react.map { it.id },
        )
        val html = BuildScaffold.preloadMetas(
            "build a shop", BuildScaffold.BuildStack.HTML, metas,
        )
        assertEquals(
            listOf("a-skill", "b-skill", "c-skill"),
            html.map { it.id },
        )
        // Already matched: never duplicated.
        val matched = BuildScaffold.preloadMetas(
            "frontend shop", BuildScaffold.BuildStack.REACT, metas,
        )
        assertEquals(
            1, matched.count { it.id == "frontend-developer" },
        )
        assertTrue(matched.size <= 4)
    }

    @Test
    fun `preload block caps huge bodies honestly`() {
        val huge = Skill(
            SkillMeta("big-skill", "Big.", emptyList()),
            "x".repeat(50_000),
        )
        val block = BuildScaffold.preloadBlock(listOf(huge))
        assertTrue(block.contains("PRE-LOADED SKILLS"))
        assertTrue(block.contains("truncated"))
        assertTrue(
            block.length <
                BuildScaffold.MAX_SKILL_BODY_CHARS + 1_000,
        )
    }

    // ------------------------------------------------------------ prepare

    @Test
    fun `prepare seeds scaffold, preloads skills, persists plan`() {
        val files = tempProject()
        val prepared = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-shop",
        )
        assertNotNull(prepared)
        prepared!!
        assertEquals(BuildScaffold.BuildStack.REACT, prepared.stack)
        assertEquals(8, prepared.scaffold.written.size)
        assertTrue(prepared.planPersisted)
        assertTrue(
            "frontend-developer" in prepared.preloadedSkillIds,
        )
        assertTrue(prepared.preloadedSkillIds.size <= 4)
        assertTrue(files.exists("PLAN.md"))
        assertTrue(files.exists("tasks.md"))
        val tasks = read(files, "tasks.md")
        assertTrue(tasks.contains("- [x] package.json"))
        assertTrue(tasks.contains("- [x] src/App.tsx"))
        val plan = read(files, "PLAN.md")
        assertTrue(plan.contains("ARCHITECTURE:"))
        assertTrue(plan.contains("PARTS:"))
        val suffix = prepared.systemPromptSuffix
        assertTrue(suffix.contains("PRE-LOADED SKILLS"))
        assertTrue(suffix.contains("Body of frontend-developer."))
        assertTrue(suffix.contains("Persisted plan:"))
        assertTrue(suffix.contains("Do not rewrite them"))

        // Resume re-run of the same turn: no rewrites, no
        // duplicated plan entries.
        val again = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-shop",
        )!!
        assertTrue(again.scaffold.written.isEmpty())
        val planAfter = read(files, "PLAN.md")
        assertEquals(
            1, planAfter.split("wba-turn:").size - 1,
        )
        assertEquals(plan, planAfter)
    }

    @Test
    fun `explicit html seeds no react scaffold but persists plan`() {
        val files = tempProject()
        val prepared = BuildScaffold.prepare(
            files, "build a page in plain html without react",
            AgentMode.CODER, skillStore(), "sess-html",
        )!!
        assertEquals(BuildScaffold.BuildStack.HTML, prepared.stack)
        assertTrue(prepared.scaffold.written.isEmpty())
        assertFalse(files.exists("package.json"))
        assertFalse(files.exists("src/App.tsx"))
        assertTrue(
            "frontend-developer" !in prepared.preloadedSkillIds,
        )
        assertTrue(prepared.planPersisted)
        assertTrue(
            read(files, "PLAN.md").contains("PARTS: none"),
        )
    }

    @Test
    fun `disk stack wins over prompt default both ways`() {
        // Existing plain-HTML project: a shop ask must not
        // React-scaffold over it.
        val htmlProject = tempProject()
        htmlProject.write("index.html", "<html>mine</html>\n")
        val htmlPrepared = BuildScaffold.prepare(
            htmlProject, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-old-html",
        )!!
        assertEquals(
            BuildScaffold.BuildStack.HTML, htmlPrepared.stack,
        )
        assertFalse(htmlProject.exists("package.json"))
        assertEquals(
            "<html>mine</html>\n", read(htmlProject, "index.html"),
        )

        // Existing React project: a plain-html ask keeps React
        // and fills the missing scaffold files.
        val reactProject = tempProject()
        reactProject.write(
            "src/App.tsx",
            "export default function App() { return null; }\n",
        )
        val reactPrepared = BuildScaffold.prepare(
            reactProject, "make it plain html", AgentMode.CODER,
            skillStore(), "sess-old-react",
        )!!
        assertEquals(
            BuildScaffold.BuildStack.REACT, reactPrepared.stack,
        )
        assertTrue(reactProject.exists("package.json"))
        assertTrue(
            read(reactProject, "src/App.tsx")
                .contains("return null"),
        )
    }

    @Test
    fun `non build turns seed nothing`() {
        val files = tempProject()
        assertNull(
            BuildScaffold.prepare(
                files, "build a shop website", AgentMode.GENERAL,
                skillStore(), "sess-x",
            ),
        )
        assertNull(
            BuildScaffold.prepare(
                files, "hello, how are you?", AgentMode.CODER,
                skillStore(), "sess-x",
            ),
        )
        assertNull(
            BuildScaffold.prepare(
                files, "build a shop website", AgentMode.IMAGE,
                skillStore(), "sess-x",
            ),
        )
        assertFalse(files.exists("package.json"))
        assertFalse(files.exists("PLAN.md"))
    }

    @Test
    fun `oversized plan is never clobbered`() {
        val files = tempProject()
        val big = "# Plan\n" + "x".repeat(600_000) + "\n"
        files.write("PLAN.md", big)
        val prepared = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-big-plan",
        )!!
        assertFalse(prepared.planPersisted)
        assertEquals(big, read(files, "PLAN.md"))
        assertTrue(
            prepared.failures.any { it.contains("PLAN.md") },
        )
    }

    @Test
    fun `plan symlink to secret file is not read`() {
        val files = tempProject()
        files.write(".env", "SECRET=do-not-read\n")
        val link = File(files.root, "PLAN.md")
        val created = runCatching {
            Files.createSymbolicLink(
                link.toPath(),
                File(files.root, ".env").toPath(),
            )
        }.isSuccess
        if (!created) return // filesystem without symlinks
        assertNull(BuildScaffold.readRaw(files, "PLAN.md"))
        val prepared = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-link",
        )!!
        assertFalse(
            prepared.systemPromptSuffix.contains("do-not-read"),
        )
        assertEquals(
            "SECRET=do-not-read\n", read(files, ".env"),
        )
    }

    @Test
    fun `later turn appends to plan and ticks scaffold tasks`() {
        val files = tempProject()
        BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            skillStore(), "sess-two",
        )
        // Simulate an unticked scaffold item, then a new turn.
        files.write(
            "tasks.md",
            read(files, "tasks.md")
                .replace("- [x] package.json", "- [ ] package.json"),
        )
        BuildScaffold.prepare(
            files, "add a blog page to the shop", AgentMode.CODER,
            skillStore(), "sess-two",
        )
        val plan = read(files, "PLAN.md")
        assertTrue(plan.contains("## Turn update"))
        assertTrue(plan.contains("add a blog page"))
        val tasks = read(files, "tasks.md")
        assertTrue(tasks.contains("- [x] package.json"))
        assertTrue(tasks.contains("- [ ] add a blog page"))
    }
}

/** Audit B7: explicit-build gate + PLAN redact/cap. */
class BuildScaffoldAuditB7Test {

    private fun tempProject(): ProjectFiles {
        val dir = Files.createTempDirectory("wba-scaffold-b7")
            .toFile()
        dir.deleteOnExit()
        return ProjectFiles(dir)
    }

    private fun read(files: ProjectFiles, path: String): String =
        File(files.root, path).readText(Charsets.UTF_8)

    @Test
    fun `explicit build ask needs creation verb and artifact`() {
        for (prompt in listOf(
            "build a shop website",
            "create a SaaS dashboard",
            "make a portfolio page",
            "একটি অনলাইন দোকান বানাও",
            "ওয়েবসাইট তৈরি করো",
            "build a page in plain html without react",
        )) {
            assertTrue(prompt, BuildScaffold.hasExplicitBuildAsk(prompt))
        }
        for (prompt in listOf(
            "fix this error in my code",
            "debug the api crash",
            "explain this react component",
            "how do I build a website?",
            "what is the best way to create an app?",
            "don't build a website, just explain the idea",
            "write a function to sort a list",
            "create a logo image for my shop",
            "review my website code",
            "https://example.com/some/page",
        )) {
            assertFalse(
                prompt,
                BuildScaffold.hasExplicitBuildAsk(prompt),
            )
        }
    }

    @Test
    fun `non build coding turns seed nothing on a fresh project`() {
        for (prompt in listOf(
            "fix this error in my code",
            "how do I build a website?",
            "explain this react component",
        )) {
            val files = tempProject()
            assertNull(
                prompt,
                BuildScaffold.prepare(
                    files, prompt, AgentMode.CODER, null, "sess-b7",
                ),
            )
            assertFalse(files.exists("package.json"))
            assertFalse(files.exists("PLAN.md"))
        }
    }

    @Test
    fun `continuation edit admitted only on existing project`() {
        // Fresh folder: "add a blog page" seeds nothing.
        val fresh = tempProject()
        assertNull(
            BuildScaffold.prepare(
                fresh, "add a blog page to the shop",
                AgentMode.CODER, null, "sess-b7-fresh",
            ),
        )
        assertFalse(fresh.exists("PLAN.md"))

        // Existing React project: the same ask is a build turn.
        val existing = tempProject()
        BuildScaffold.prepare(
            existing, "build a shop website", AgentMode.CODER,
            null, "sess-b7-existing",
        )
        val prepared = BuildScaffold.prepare(
            existing, "add a blog page to the shop",
            AgentMode.CODER, null, "sess-b7-existing",
        )
        assertNotNull(prepared)
        assertTrue(read(existing, "PLAN.md").contains("add a blog page"))
    }

    @Test
    fun `plan persists redacted capped task and excerpt redacts`() {
        val files = tempProject()
        // Fake token fixture, built by concatenation.
        val fakeKey = "sk-" + "a1b2c3d4e5f6a7b8c9d0e1f2"
        val longTask = "build a shop website with key $fakeKey " +
            "x".repeat(5_000)
        val prepared = BuildScaffold.prepare(
            files, longTask, AgentMode.CODER, null, "sess-b7-plan",
        )!!
        val plan = read(files, "PLAN.md")
        val tasks = read(files, "tasks.md")
        assertFalse(plan.contains(fakeKey))
        assertFalse(tasks.contains(fakeKey))
        assertFalse(prepared.systemPromptSuffix.contains(fakeKey))
        assertTrue(plan.contains("[redacted]"))
        assertTrue(plan.contains("Task truncated at"))
        assertTrue(
            plan.length <
                BuildScaffold.MAX_PLAN_TASK_CHARS + 2_000,
        )

        // A secret planted in PLAN.md by hand is redacted on
        // read-back into the prompt, before the excerpt cap.
        files.write(
            "PLAN.md",
            "# Plan\napi_key=$fakeKey\n" + "y".repeat(6_000),
        )
        val excerpt = BuildScaffold.planExcerpt(files)
        assertFalse(excerpt.contains(fakeKey))
        assertTrue(excerpt.contains("[redacted]"))
        assertTrue(
            excerpt.length <=
                BuildScaffold.MAX_PLAN_EXCERPT_CHARS + 200,
        )
    }
}

/** Website-build fixes: natural asks, blank placeholders, plan tail. */
class BuildScaffoldBuildFixTest {

    private fun tempProject(): ProjectFiles {
        val dir = Files.createTempDirectory("wba-scaffold-fix")
            .toFile()
        dir.deleteOnExit()
        return ProjectFiles(dir)
    }

    @Test
    fun `natural bengali and want-need asks seed a build`() {
        for (prompt in listOf(
            "আমার দোকানের জন্য একটা ওয়েবসাইট বানিয়ে দাও",
            "একটা পোর্টফোলিও ওয়েবসাইট বানাতে চাই",
            "ওয়েবসাইট ডিজাইন করো",
            "I want a shop website",
            "I need an e-commerce website",
            "give me a landing page",
        )) {
            assertTrue(prompt, BuildScaffold.hasExplicitBuildAsk(prompt))
        }
        for (prompt in listOf(
            "I want to learn how a website works",
            "I need help with my website code",
        )) {
            assertFalse(
                prompt,
                BuildScaffold.hasExplicitBuildAsk(prompt),
            )
        }
    }

    @Test
    fun `blank scaffold placeholders are reseeded not kept`() {
        val files = tempProject()
        files.write("index.html", "")
        files.write("src/App.tsx", "  \n")
        // Blank index.html must not pin the project to HTML.
        assertNull(BuildScaffold.diskStack(files))
        val prepared = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            null, "sess-blank",
        )!!
        assertEquals(
            BuildScaffold.BuildStack.REACT, prepared.stack,
        )
        assertTrue("index.html" in prepared.scaffold.written)
        assertTrue("src/App.tsx" in prepared.scaffold.written)
        assertTrue(
            File(files.root, "index.html").readText()
                .contains("id=\"root\""),
        )
        assertTrue(
            File(files.root, "src/App.tsx").readText()
                .contains("export default"),
        )
    }

    @Test
    fun `wrong typed package fields are repaired`() {
        val files = tempProject()
        files.write(
            "package.json",
            """{"name":"shop","scripts":"vite",""" +
                """"dependencies":[],"private":"yes"}""",
        )
        BuildScaffold.ensureScaffold(files, "shop")
        val pkg = Json.parse(
            File(files.root, "package.json").readText(),
        ).asObject()!!
        assertTrue(pkg["scripts"] is JsonValue.Obj)
        assertTrue(pkg["dependencies"] is JsonValue.Obj)
        assertTrue(
            (pkg["dependencies"] as JsonValue.Obj)
                .entries.containsKey("react"),
        )
        assertEquals(
            true, (pkg["private"] as JsonValue.Bool).value,
        )
    }

    @Test
    fun `plan excerpt keeps the latest turn update`() {
        val files = tempProject()
        files.write(
            "PLAN.md",
            "# Plan\n" + "x".repeat(6_000) +
                "\n## Turn update\nTask: LATEST-TASK-MARKER\n",
        )
        val excerpt = BuildScaffold.planExcerpt(files)
        assertTrue(excerpt.contains("LATEST-TASK-MARKER"))
        assertTrue(excerpt.startsWith("PLAN.md:"))
        assertTrue(
            excerpt.length <=
                BuildScaffold.MAX_PLAN_EXCERPT_CHARS + 200,
        )
    }
}

/** Audit slice D: vite.config alone is not a React scaffold. */
class BuildScaffoldAuditFixDTest {

    private fun tempProject(): ProjectFiles {
        val dir = Files.createTempDirectory("wba-scaffold-fix-d")
            .toFile()
        dir.deleteOnExit()
        return ProjectFiles(dir)
    }

    @Test
    fun `vanilla vite js project is html not react`() {
        val files = tempProject()
        files.write(
            "index.html",
            "<!DOCTYPE html><html><head><title>V</title></head>" +
                "<body><div id=\"app\"></div>" +
                "<script type=\"module\" src=\"/src/main.js\">" +
                "</script></body></html>\n",
        )
        files.write(
            "package.json",
            """{"name":"vanilla","scripts":{"dev":"vite"},""" +
                """"devDependencies":{"vite":"^8.0.0"}}""",
        )
        files.write(
            "vite.config.js",
            "import { defineConfig } from 'vite';\n" +
                "export default defineConfig({});\n",
        )
        files.write("src/main.js", "console.log('hi');\n")
        assertEquals(
            BuildScaffold.BuildStack.HTML,
            BuildScaffold.diskStack(files),
        )
        // A build ask must not React-scaffold over it.
        val prepared = BuildScaffold.prepare(
            files, "build a shop website", AgentMode.CODER,
            null, "sess-vanilla",
        )!!
        assertEquals(
            BuildScaffold.BuildStack.HTML, prepared.stack,
        )
        assertFalse(files.exists("src/main.tsx"))
        assertTrue(
            File(files.root, "package.json").readText()
                .contains("\"vanilla\""),
        )
    }

    @Test
    fun `vite config alone pins neither stack`() {
        val files = tempProject()
        files.write(
            "vite.config.ts",
            "import { defineConfig } from 'vite';\n" +
                "export default defineConfig({});\n",
        )
        assertNull(BuildScaffold.diskStack(files))
    }

    @Test
    fun `react dep plugin or main tsx still pin react`() {
        val byDep = tempProject()
        byDep.write("index.html", "<html>mine</html>\n")
        byDep.write(
            "package.json",
            """{"dependencies":{"react":"^19.0.1"}}""",
        )
        assertEquals(
            BuildScaffold.BuildStack.REACT,
            BuildScaffold.diskStack(byDep),
        )

        val byPlugin = tempProject()
        byPlugin.write("index.html", "<html>mine</html>\n")
        byPlugin.write(
            "vite.config.js",
            "import react from '@vitejs/plugin-react';\n" +
                "export default { plugins: [react()] };\n",
        )
        assertEquals(
            BuildScaffold.BuildStack.REACT,
            BuildScaffold.diskStack(byPlugin),
        )

        val byEntry = tempProject()
        byEntry.write("index.html", "<html>mine</html>\n")
        byEntry.write(
            "src/main.tsx",
            "import { createRoot } from 'react-dom/client';\n",
        )
        assertEquals(
            BuildScaffold.BuildStack.REACT,
            BuildScaffold.diskStack(byEntry),
        )

        // A script NAMED react is not a react dependency.
        val scriptOnly = tempProject()
        scriptOnly.write("index.html", "<html>mine</html>\n")
        scriptOnly.write(
            "package.json",
            """{"scripts":{"react":"vite"},"devDependencies":""" +
                """{"vite":"^8.0.0"}}""",
        )
        assertEquals(
            BuildScaffold.BuildStack.HTML,
            BuildScaffold.diskStack(scriptOnly),
        )
    }
}

/** Wave3 D: peer/optional signal + commented plugin masking. */
class BuildScaffoldWave3DTest {

    private fun tempProject(): ProjectFiles {
        val dir = Files.createTempDirectory("wba-scaffold-wave3d")
            .toFile()
        dir.deleteOnExit()
        return ProjectFiles(dir)
    }

    @Test
    fun `peer and optional react deps do not pin react`() {
        for (field in listOf("peerDependencies", "optionalDependencies")) {
            val withIndex = tempProject()
            withIndex.write("index.html", "<html>mine</html>\n")
            withIndex.write(
                "package.json",
                "{\"name\":\"widget\",\"$field\":" +
                    "{\"react\":\"^19.0.0\"," +
                    "\"react-dom\":\"^19.0.0\"}}",
            )
            assertEquals(
                field,
                BuildScaffold.BuildStack.HTML,
                BuildScaffold.diskStack(withIndex),
            )
            // No index either: still no React pin.
            val bare = tempProject()
            bare.write(
                "package.json",
                "{\"name\":\"widget\",\"$field\":" +
                    "{\"react\":\"^19.0.0\"}}",
            )
            assertNull(field, BuildScaffold.diskStack(bare))
        }
        // Control: devDependency react still pins React.
        val dev = tempProject()
        dev.write("index.html", "<html>mine</html>\n")
        dev.write(
            "package.json",
            "{\"devDependencies\":{\"react\":\"^19.0.0\"}}",
        )
        assertEquals(
            BuildScaffold.BuildStack.REACT,
            BuildScaffold.diskStack(dev),
        )
    }

    @Test
    fun `commented plugin import does not pin react`() {
        val files = tempProject()
        files.write("index.html", "<html>mine</html>\n")
        files.write(
            "vite.config.js",
            "// import react from '@vitejs/plugin-react';\n" +
                "/* import reactSwc from " +
                "'@vitejs/plugin-react-swc'; */\n" +
                "const note = \"import react from " +
                "'@vitejs/plugin-react'\";\n" +
                "import { defineConfig } from 'vite';\n" +
                "export default defineConfig({});\n",
        )
        assertEquals(
            BuildScaffold.BuildStack.HTML,
            BuildScaffold.diskStack(files),
        )
    }
}
