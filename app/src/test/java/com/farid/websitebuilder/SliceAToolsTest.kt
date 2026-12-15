package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildReport
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.connectors.GitHubWork
import com.farid.websitebuilder.connectors.parseGitHubRepoRef
import com.farid.websitebuilder.connectors.parseGitHubZipball
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.skills.SkillStore
import com.farid.websitebuilder.skills.SkillTools
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Slice A tools: ExtraBuildTools alias canonicalisation, skill
 * SkillName/list, github_code_search / github_release /
 * github_import (zipball), browser press-key/forward/find/hover/
 * screenshot advertising + policy.
 */
class SliceAToolsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun args(json: String): JsonValue.Obj =
        Json.parse(json).asObject()!!

    // ---------------------------------------------------------- aliases

    @Test
    fun aliasNamesCanonicaliseToAdvertisedTools() {
        assertEquals(
            ExtraBuildTools.MULTI_REPLACE,
            ExtraBuildTools.canonical("multi_replace_file_content"),
        )
        assertEquals(
            ExtraBuildTools.MOVE_FILE,
            ExtraBuildTools.canonical("move"),
        )
        assertEquals(
            ExtraBuildTools.GENERATE_IMAGE,
            ExtraBuildTools.canonical("generate_image_pollinations"),
        )
        // Canonical names are the advertised set the allowlist
        // gate checks; aliases themselves are never advertised.
        // omo_coordinate canonicalises to delegate_slices, which
        // ToolDefs owns (not an ExtraBuildTools.NAMES tool).
        assertEquals(
            ToolDefs.DELEGATE_SLICES,
            ExtraBuildTools.canonical("omo_coordinate"),
        )
        for ((alias, canonical) in ExtraBuildTools.ALIASES) {
            assertTrue(
                canonical in ExtraBuildTools.NAMES ||
                    canonical == ToolDefs.DELEGATE_SLICES,
            )
            assertTrue(canonical in ToolDefs.ALL_TOOL_NAMES)
            assertFalse(alias in ToolDefs.ALL_TOOL_NAMES)
        }
    }

    @Test
    fun aliasArgsNormaliseToCanonicalKeys() {
        val move = ExtraBuildTools.normalizeArgs(
            "move",
            args(
                """{"SourcePath":"a.txt",""" +
                    """"DestinationPath":"b.txt"}""",
            ),
        )
        assertEquals("a.txt", move.optString("source_path"))
        assertEquals("b.txt", move.optString("destination_path"))
        assertFalse(move.entries.containsKey("SourcePath"))

        val multi = ExtraBuildTools.normalizeArgs(
            "multi_replace_file_content",
            args(
                """{"TargetFile":"src/App.tsx","ReplacementChunks":""" +
                    """[{"TargetContent":"old",""" +
                    """"ReplacementContent":"new",""" +
                    """"AllowMultiple":true}]}""",
            ),
        )
        assertEquals("src/App.tsx", multi.optString("path"))
        val chunk = multi["replacements"]!!.asArray()!!.items[0]
            .asObject()!!
        assertEquals("old", chunk.optString("old_text"))
        assertEquals("new", chunk.optString("new_text"))
        assertTrue(chunk.optBoolean("replace_all", false))

        // Canonical key wins over an earlier alias spelling.
        val both = ExtraBuildTools.normalizeArgs(
            "move",
            args(
                """{"SourcePath":"alias.txt",""" +
                    """"source_path":"canonical.txt",""" +
                    """"destination_path":"b.txt"}""",
            ),
        )
        assertEquals("canonical.txt", both.optString("source_path"))
    }

    @Test
    fun aliasedCallValidatesAndExecutes() = runBlocking {
        val files = ProjectFiles(File(tmp.root, "project"))
        files.write("a.txt", "hello")
        val raw = args(
            """{"SourcePath":"a.txt","DestinationPath":"b.txt"}""",
        )
        val normalized = ExtraBuildTools.normalizeArgs("move", raw)
        // Validation accepts the alias name + normalised args
        // (before the fix both died at the allowlist/arg gates).
        assertNull(
            AgentToolPolicy.validateArguments("move", normalized),
        )
        val result = ExtraBuildTools.execute(files, "move", raw)
        assertTrue(result.contains("b.txt"))
        assertTrue(files.exists("b.txt"))
        assertFalse(files.exists("a.txt"))
    }

    // ------------------------------------------------------------ skills

    private fun skillStore(): SkillStore {
        val assets = mapOf(
            "skills/frontend-design/SKILL.md" to
                "---\nname: frontend-design\n" +
                "description: Design things.\n" +
                "triggers: design\n---\n\n# Design\n\nBody.\n",
        )
        return SkillStore { path -> assets[path] }
    }

    @Test
    fun skillNameArgAndListShortcutWork() {
        val store = skillStore()
        val bySkillName = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            args("""{"SkillName":"frontend-design"}"""),
        )
        assertTrue(bySkillName.contains("frontend-design"))
        assertTrue(bySkillName.contains("Body."))

        // read_skill("list") lists instead of "unknown skill".
        val listed = SkillTools.execute(
            store, ToolDefs.READ_SKILL,
            args("""{"name":"list"}"""),
        )
        assertTrue(listed.contains("frontend-design"))
        assertTrue(listed.contains("bundled skills"))

        // Normalisation renames SkillName before strict validation.
        val normalized = SkillTools.normalizeArgs(
            ToolDefs.READ_SKILL,
            args("""{"SkillName":"frontend-design"}"""),
        )
        assertEquals(
            "frontend-design", normalized.optString("name"),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.READ_SKILL, normalized,
            ),
        )
    }

    // ------------------------------------------------- advertised/policy

    @Test
    fun newToolsAdvertisedWithModeGating() {
        val coder = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = true, includeDelegate = true,
            includeWebSearch = true, includeGitHub = true,
            includeAskQuestion = true, includeSkills = true,
        )
        for (name in listOf(
            ToolDefs.GITHUB_CODE_SEARCH, ToolDefs.GITHUB_RELEASE,
            ToolDefs.GITHUB_IMPORT, ToolDefs.BROWSE_PRESS_KEY,
            ToolDefs.BROWSE_FORWARD, ToolDefs.BROWSE_FIND,
            ToolDefs.BROWSE_HOVER, ToolDefs.BROWSE_SCREENSHOT,
        )) {
            assertTrue("$name must be CODER-advertised", name in coder)
            assertTrue(name in ToolDefs.ALL_TOOL_NAMES)
        }
        val general = ToolDefs.allowedNames(
            AgentMode.GENERAL,
            includeBrowser = true, includeDelegate = true,
            includeWebSearch = true, includeGitHub = true,
            includeAskQuestion = true, includeSkills = true,
        )
        // Slice B parity: GENERAL is a full agent, identical to
        // CODER — github_release/github_import included. Their
        // fences (non-owned refusal, import overwrite card +
        // sensitive-path refusal) are what gate them, not mode.
        assertEquals(coder, general)
        assertTrue(ToolDefs.GITHUB_CODE_SEARCH in general)
        assertTrue(ToolDefs.GITHUB_RELEASE in general)
        assertTrue(ToolDefs.GITHUB_IMPORT in general)
        assertTrue(ToolDefs.GITHUB_CODE_SEARCH in ToolDefs.GITHUB_READ_TOOLS)
        assertTrue(ToolDefs.GITHUB_RELEASE in ToolDefs.GITHUB_WRITE_TOOLS)
        assertTrue(ToolDefs.GITHUB_IMPORT in ToolDefs.GITHUB_WRITE_TOOLS)
        assertTrue(ToolDefs.GITHUB_RELEASE in ToolDefs.SIDE_EFFECTING_TOOLS)
        assertTrue(ToolDefs.GITHUB_IMPORT in ToolDefs.SIDE_EFFECTING_TOOLS)

        // IMAGE/SEARCH get browser reads (find), never actuation
        // (press/hover/forward) and never screenshot: it writes
        // a PNG into the project, so it is not read-only.
        for (mode in listOf(AgentMode.IMAGE, AgentMode.SEARCH)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true, includeDelegate = false,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = false,
            )
            assertTrue(ToolDefs.BROWSE_FIND in names)
            assertFalse(ToolDefs.BROWSE_SCREENSHOT in names)
            assertFalse(ToolDefs.BROWSE_PRESS_KEY in names)
            assertFalse(ToolDefs.BROWSE_HOVER in names)
            assertFalse(ToolDefs.BROWSE_FORWARD in names)
        }
        assertFalse(
            ToolDefs.BROWSE_SCREENSHOT in ToolDefs.BROWSER_READ_TOOLS,
        )
        assertTrue(
            ToolDefs.BROWSE_SCREENSHOT in ToolDefs.SIDE_EFFECTING_TOOLS,
        )
        assertTrue(ToolDefs.BROWSE_FIND in ToolDefs.PRIVATE_READ_TOOLS)
        // Screenshot still reads the live page, so it arms the
        // exfiltration gate like the other page reads.
        assertTrue(
            ToolDefs.BROWSE_SCREENSHOT in ToolDefs.PRIVATE_READ_TOOLS,
        )
    }

    @Test
    fun newToolSchemasMatchArgKeys() {
        val defs = ToolDefs.all(
            includeBrowser = true, includeGitHub = true,
        ).associateBy { it.name }
        for (name in listOf(
            ToolDefs.GITHUB_CODE_SEARCH, ToolDefs.GITHUB_RELEASE,
            ToolDefs.GITHUB_IMPORT, ToolDefs.BROWSE_PRESS_KEY,
            ToolDefs.BROWSE_FORWARD, ToolDefs.BROWSE_FIND,
            ToolDefs.BROWSE_HOVER, ToolDefs.BROWSE_SCREENSHOT,
        )) {
            val def = defs[name]
            assertTrue("$name must be advertised", def != null)
            val schema = Json.parse(def!!.parametersJson).asObject()!!
            val props = schema["properties"]!!.asObject()!!.entries.keys
            assertEquals(
                "$name schema props must equal ARG_KEYS",
                ToolDefs.ARG_KEYS[name], props,
            )
        }
    }

    @Test
    fun pressKeyEnumAgreesEverywhere() {
        assertEquals(
            AgentToolPolicy.BROWSER_PRESS_KEYS,
            BrowserController.PRESS_KEYS,
        )
        val def = ToolDefs.browserTools()
            .first { it.name == ToolDefs.BROWSE_PRESS_KEY }
        val schema = Json.parse(def.parametersJson).asObject()!!
        val keyProp = schema["properties"]!!.asObject()!!["key"]!!
            .asObject()!!
        val enumValues = keyProp["enum"]!!.asArray()!!.items
            .map { it.asStringOrNull() }
        assertEquals(
            AgentToolPolicy.BROWSER_PRESS_KEYS.toList(), enumValues,
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_PRESS_KEY, args("""{"key":"Enter"}"""),
            ),
        )
        assertTrue(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_PRESS_KEY, args("""{"key":"F5"}"""),
            ) != null,
        )
    }

    @Test
    fun subagentsNeverGetNewTools() {
        for (role in AgentRole.entries) {
            for (tool in listOf(
                ToolDefs.GITHUB_CODE_SEARCH, ToolDefs.GITHUB_RELEASE,
                ToolDefs.GITHUB_IMPORT, ToolDefs.BROWSE_PRESS_KEY,
                ToolDefs.BROWSE_FORWARD, ToolDefs.BROWSE_FIND,
                ToolDefs.BROWSE_HOVER, ToolDefs.BROWSE_SCREENSHOT,
                // Alias of a forbidden tool stays forbidden once
                // canonicalised at slice dispatch.
                ExtraBuildTools.MOVE_FILE,
            )) {
                assertFalse(
                    "$role must not receive $tool",
                    isToolAllowed(role, tool),
                )
            }
        }
    }

    @Test
    fun githubImportValidationNeedsTarget() {
        assertTrue(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_IMPORT, args("""{}"""),
            ) != null,
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"facebook/react"}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_IMPORT,
                args("""{"owner":"facebook","repo":"react"}"""),
            ),
        )
        assertTrue(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_CODE_SEARCH,
                args("""{"query":"x","per_page":51}"""),
            ) != null,
        )
    }

    // ------------------------------------------------------ repo ref/zip

    @Test
    fun repoRefParsingAcceptsSiteShapesOnly() {
        assertEquals(
            "facebook" to "react",
            parseGitHubRepoRef("facebook/react", null, null),
        )
        assertEquals(
            "facebook" to "react",
            parseGitHubRepoRef(
                "https://github.com/facebook/react.git", null, null,
            ),
        )
        assertEquals(
            "facebook" to "react",
            parseGitHubRepoRef(
                "git@github.com:facebook/react.git", null, null,
            ),
        )
        assertEquals(
            "facebook" to "react",
            parseGitHubRepoRef(
                "https://github.com/facebook/react/tree/main",
                null, null,
            ),
        )
        assertEquals(
            "o" to "r",
            parseGitHubRepoRef(null, "o", "r"),
        )
        // Other hosts / embedded credentials / junk are refused.
        assertNull(
            parseGitHubRepoRef(
                "https://evil.example/facebook/react", null, null,
            ),
        )
        assertNull(
            parseGitHubRepoRef(
                "https://token@github.com/facebook/react", null, null,
            ),
        )
        assertNull(parseGitHubRepoRef("justone", null, null))
        assertNull(parseGitHubRepoRef("a b/c", null, null))
        assertNull(parseGitHubRepoRef(null, null, null))
    }

    private fun zipOf(entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun zipballExtractionFencesSecretsAndTraversal() {
        val fakeToken = "ghp_" + "A".repeat(36)
        val bundle = parseGitHubZipball(
            zipOf(
                listOf(
                    "o-r-abc123/src/App.tsx" to "export {}",
                    "o-r-abc123/README.md" to "# hi",
                    "o-r-abc123/.env" to "SECRET=1",
                    "o-r-abc123/.git/config" to "[core]",
                    "o-r-abc123/config.js" to
                        "const t = \"$fakeToken\";",
                    "o-r-abc123/.env.example" to
                        "API_KEY=realvalue123456",
                    "o-r-abc123/../escape.txt" to "x",
                    // Case-variant duplicate of src/App.tsx.
                    "o-r-abc123/SRC/App.tsx" to "duplicate",
                ),
            ),
        )
        assertEquals(
            listOf("src/App.tsx", "README.md"),
            bundle.files.map { it.path },
        )
        // .env + .git/config + token content + env template with
        // a real value.
        assertEquals(4, bundle.skippedSecret)
        // Traversal + duplicate.
        assertEquals(2, bundle.skippedUnsafe)
        assertEquals(0, bundle.skippedTooLarge)
    }

    // ------------------------------------------------------- GitHub work

    private fun fakeHttp(
        handler: (Request) -> Pair<Int, String>,
        seen: MutableList<Request> = mutableListOf(),
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            seen.add(request)
            val (code, body) = handler(request)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(
                    body.toResponseBody(
                        "application/json".toMediaType(),
                    ),
                )
                .build()
        }
        .build()

    @Test
    fun codeSearchHitsSearchApiWithTextMatchAccept() = runBlocking {
        val seen = mutableListOf<Request>()
        val http = fakeHttp(
            handler = {
                200 to """{"total_count":1,"incomplete_results":false,""" +
                    """"items":[{"name":"App.tsx","path":"src/App.tsx",""" +
                    """"html_url":"https://github.com/o/r/blob/main/src/App.tsx",""" +
                    """"repository":{"full_name":"o/r"},""" +
                    """"text_matches":[{"fragment":"useState()"}]}]}"""
            },
            seen = seen,
        )
        val result = GitHubWork(tokenProvider = { "tok" }, http = http)
            .codeSearch("useState", repoFullName = "o/r", perPage = 5)
        assertEquals(1, result.totalCount)
        assertEquals("src/App.tsx", result.items[0].path)
        assertEquals(listOf("useState()"), result.items[0].fragments)
        val request = seen.single()
        assertEquals("/search/code", request.url.encodedPath)
        assertTrue(
            request.url.query!!.contains("repo%3Ao%2Fr") ||
                request.url.query!!.contains("repo:o/r"),
        )
        assertEquals(
            "application/vnd.github.text-match+json",
            request.header("Accept"),
        )
    }

    @Test
    fun createReleasePostsReleasePayload() = runBlocking {
        val seen = mutableListOf<Request>()
        val http = fakeHttp(
            handler = {
                201 to """{"id":7,"tag_name":"v1.0.0","name":"First",""" +
                    """"draft":false,"prerelease":true,""" +
                    """"html_url":"https://github.com/o/r/releases/v1.0.0",""" +
                    """"assets":[]}"""
            },
            seen = seen,
        )
        val release = GitHubWork(tokenProvider = { "tok" }, http = http)
            .createRelease(
                owner = "o", repo = "r", tag = "v1.0.0",
                name = "First", body = "notes", prerelease = true,
            )
        assertEquals("v1.0.0", release.tagName)
        assertTrue(release.prerelease)
        val request = seen.single()
        assertEquals("POST", request.method)
        assertEquals("/repos/o/r/releases", request.url.encodedPath)
        val sent = okio.Buffer().also {
            request.body!!.writeTo(it)
        }.readUtf8()
        assertTrue(sent.contains("\"tag_name\":\"v1.0.0\""))
        assertTrue(sent.contains("\"prerelease\":true"))
    }

    @Test
    fun downloadZipballReturnsBytes() = runBlocking {
        val zip = zipOf(listOf("o-r-abc/a.txt" to "hi"))
        val seen = mutableListOf<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                seen.add(request)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("fake")
                    .body(
                        zip.toResponseBody(
                            "application/zip".toMediaType(),
                        ),
                    )
                    .build()
            }
            .build()
        val bytes = GitHubWork(tokenProvider = { "tok" }, http = http)
            .downloadZipball("o", "r", ref = "main")
        assertTrue(bytes.contentEquals(zip))
        assertEquals(
            "/repos/o/r/zipball/main", seen.single().url.encodedPath,
        )
    }

    // ------------------------------------------- audit blockers

    @Test
    fun githubImportOverwriteCardsSensitiveDestDoesNot() {
        // Plain import keeping existing files: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"o/r"}"""),
            ),
        )
        // Overwriting existing project files with a foreign
        // repo: card first — only onto a destination that
        // exists and is non-empty (engine probe).
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"o/r","overwrite":true}"""),
                writeTargetExists = true,
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"o/r","overwrite":true}"""),
                writeTargetExists = false,
            ),
        )
        // Sensitive/executable destination alone: no card
        // (owner order, delete-only cards); the import fence
        // refuses/skips sensitive files in the bundle instead
        // (zipballRefusesSensitiveExecutablePaths).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args(
                    """{"repoUrl":"o/r",""" +
                        """"path":".github/workflows"}""",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"o/r","path":"imported"}"""),
            ),
        )
        // A successful import arms finish-time auto-verify.
        assertTrue(
            AgentEngine.isSiteMutation(
                ToolDefs.GITHUB_IMPORT, """{"repoUrl":"o/r"}""",
            ),
        )
        assertTrue(
            ToolDefs.GITHUB_IMPORT in AgentEngine.SITE_MUTATION_TOOLS,
        )
    }

    @Test
    fun zipballRefusesSensitiveExecutablePaths() {
        val bundle = parseGitHubZipball(
            zipOf(
                listOf(
                    "o-r-abc/src/App.tsx" to "export {}",
                    "o-r-abc/package.json" to "{}",
                    "o-r-abc/vite.config.ts" to "export default {}",
                    "o-r-abc/.env.example" to "API_KEY=\n",
                    "o-r-abc/.github/workflows/ci.yml" to "on: push",
                    "o-r-abc/scripts/deploy.py" to "print(1)",
                    "o-r-abc/run.sh" to "echo hi",
                    "o-r-abc/Dockerfile" to "FROM scratch",
                    "o-r-abc/.husky/pre-commit" to "npm test",
                ),
            ),
        )
        // Website config + placeholder env template are kept;
        // CI/scripts/Docker/hooks are refused, counted apart
        // from secret paths.
        assertEquals(
            listOf(
                "src/App.tsx", "package.json", "vite.config.ts",
                ".env.example",
            ),
            bundle.files.map { it.path },
        )
        assertEquals(5, bundle.skippedSensitive)
        assertEquals(0, bundle.skippedSecret)
    }

    @Test
    fun zipballCapsApplyDuringScanAndCountPastScanCap() {
        // Per-file cap: oversized entry skipped, the next small
        // file still imports (nothing retained past the cap).
        val big = "a".repeat(2 * 1024 * 1024 + 1)
        val capped = parseGitHubZipball(
            zipOf(
                listOf(
                    "o-r-abc/big.txt" to big,
                    "o-r-abc/small.txt" to "hi",
                ),
            ),
        )
        assertEquals(
            listOf("small.txt"), capped.files.map { it.path },
        )
        assertEquals(1, capped.skippedTooLarge)

        // File-count cap + scan cap (M2): 4,005 entries keep
        // the first 500; entries up to the 4,000-entry scan cap
        // are counted as cap skips, then the scan ABORTS
        // truncated — the rest are never inflated or counted
        // (counting them meant inflating every remaining entry).
        val many = (0 until 4_005).map { i ->
            "o-r-abc/f%04d.txt".format(i) to "x"
        }
        val bundle = parseGitHubZipball(zipOf(many))
        assertEquals(500, bundle.files.size)
        assertEquals(4_000 - 500 + 1, bundle.skippedTooLarge)
        assertTrue(bundle.truncated)
    }

    @Test
    fun screenshotOverwriteCardsFreshPathDoesNot() {
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_SCREENSHOT, args("""{}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_SCREENSHOT,
                args("""{"path":"public/new.png"}"""),
                writeTargetExists = false,
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_SCREENSHOT,
                args("""{"path":"public/logo.png"}"""),
                writeTargetExists = true,
            ),
        )
        // Sensitive path alone: no card (owner order); the
        // screenshot sink refuses sensitive paths outright.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_SCREENSHOT,
                args("""{"path":"package.json"}"""),
            ),
        )
    }

    @Test
    fun browseFindDoesNotScrollAndPressKeyChecksFocus() {
        assertFalse(BrowserController.JS_FIND.contains("scrollIntoView"))
        assertTrue(
            BrowserController.JS_PRESS_KEY
                .contains("no element is focused"),
        )
    }

    @Test
    fun codeSearchQueryCountsInExfilBudget() {
        val query = "x".repeat(50)
        val call = args("""{"query":"$query"}""")
        assertEquals(
            50,
            ToolDefs.outboundChars(ToolDefs.GITHUB_CODE_SEARCH, call),
        )
        // Per-call threshold like web_search (>80).
        val long = args("""{"query":"${"x".repeat(81)}"}""")
        assertTrue(
            ToolDefs.isExfilRisk(ToolDefs.GITHUB_CODE_SEARCH, long),
        )
        // Classified exfil-risk, but never carded (owner order:
        // cards only for delete/destructive).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_CODE_SEARCH, long,
                privateDataRead = true,
            ),
        )
        // Chunked short queries gate on the cumulative budget.
        assertFalse(
            ToolDefs.isExfilRisk(ToolDefs.GITHUB_CODE_SEARCH, call),
        )
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.GITHUB_CODE_SEARCH, call,
                outboundCharsBefore = 40,
            ),
        )
        // No private read, ordinary query: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_CODE_SEARCH, call,
            ),
        )
    }

    @Test
    fun aliasSpellingsShareOneLoopSignature() {
        assertEquals(
            AgentToolPolicy.loopSignature(
                "move_file",
                """{"source_path":"a.txt",""" +
                    """"destination_path":"b.txt"}""",
            ),
            AgentToolPolicy.loopSignature(
                "move",
                """{"SourcePath":"a.txt",""" +
                    """"DestinationPath":"b.txt"}""",
            ),
        )
        assertEquals(
            AgentToolPolicy.loopSignature(
                "multi_replace",
                """{"path":"src/App.tsx","replacements":""" +
                    """[{"old_text":"a","new_text":"b"}]}""",
            ),
            AgentToolPolicy.loopSignature(
                "multi_replace_file_content",
                """{"TargetFile":"src/App.tsx",""" +
                    """"ReplacementChunks":[{"TargetContent":"a",""" +
                    """"ReplacementContent":"b"}]}""",
            ),
        )
        assertEquals(
            AgentToolPolicy.loopSignature(
                ToolDefs.READ_SKILL, """{"name":"frontend-design"}""",
            ),
            AgentToolPolicy.loopSignature(
                ToolDefs.READ_SKILL,
                """{"SkillName":"frontend-design"}""",
            ),
        )
        assertEquals(
            AgentToolPolicy.canonicalSignature(
                "move_file", """{"source_path":"a.txt"}""",
            ),
            AgentToolPolicy.canonicalSignature(
                "move", """{"SourcePath":"a.txt"}""",
            ),
        )
    }

    @Test
    fun autoVerifyCrashIsHonestFailNotPass() {
        val crashed = AgentEngine.runAutoVerify {
            throw IllegalStateException("boom")
        }
        assertFalse(crashed.ok)
        assertEquals("VERIFY_CRASHED", crashed.errors.single().code)
        val passed = AgentEngine.runAutoVerify {
            BuildReport("react", 3, emptyList())
        }
        assertTrue(passed.ok)
    }
}
