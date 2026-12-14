package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.browser.BrowserController
import com.farid.websitebuilder.chat.AgentToolPolicy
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
        for ((alias, canonical) in ExtraBuildTools.ALIASES) {
            assertTrue(canonical in ExtraBuildTools.NAMES)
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
            includeBrowser = true, includeDelegate = false,
            includeWebSearch = true, includeGitHub = true,
            includeAskQuestion = true, includeSkills = true,
        )
        // Code search is a GitHub read; release/import are writes.
        assertTrue(ToolDefs.GITHUB_CODE_SEARCH in general)
        assertFalse(ToolDefs.GITHUB_RELEASE in general)
        assertFalse(ToolDefs.GITHUB_IMPORT in general)
        assertTrue(ToolDefs.GITHUB_CODE_SEARCH in ToolDefs.GITHUB_READ_TOOLS)
        assertTrue(ToolDefs.GITHUB_RELEASE in ToolDefs.GITHUB_WRITE_TOOLS)
        assertTrue(ToolDefs.GITHUB_IMPORT in ToolDefs.GITHUB_WRITE_TOOLS)
        assertTrue(ToolDefs.GITHUB_RELEASE in ToolDefs.SIDE_EFFECTING_TOOLS)
        assertTrue(ToolDefs.GITHUB_IMPORT in ToolDefs.SIDE_EFFECTING_TOOLS)

        // IMAGE/SEARCH get browser reads (find/screenshot), never
        // actuation (press/hover/forward).
        for (mode in listOf(AgentMode.IMAGE, AgentMode.SEARCH)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true, includeDelegate = false,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = false,
            )
            assertTrue(ToolDefs.BROWSE_FIND in names)
            assertTrue(ToolDefs.BROWSE_SCREENSHOT in names)
            assertFalse(ToolDefs.BROWSE_PRESS_KEY in names)
            assertFalse(ToolDefs.BROWSE_HOVER in names)
            assertFalse(ToolDefs.BROWSE_FORWARD in names)
        }
        assertTrue(ToolDefs.BROWSE_FIND in ToolDefs.PRIVATE_READ_TOOLS)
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
}
