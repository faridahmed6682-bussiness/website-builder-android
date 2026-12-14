package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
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
        assertFalse(ToolDefs.DELEGATE_SLICES in names)
        assertTrue(names.none { it.startsWith("github_") })
    }

    @Test
    fun generalAndImageModesAreReadOnly() {
        for (mode in listOf(AgentMode.GENERAL, AgentMode.IMAGE)) {
            val names = ToolDefs.allowedNames(
                mode,
                includeBrowser = true,
                includeDelegate = true,
                includeWebSearch = true,
                includeGitHub = true,
                includeAskQuestion = true,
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
            assertFalse(ToolDefs.DELEGATE_SLICES in names)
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
        )
        assertEquals(ToolDefs.ALL_TOOL_NAMES, full)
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
        assertTrue(bare.none { it.startsWith("github_") })
        assertTrue(ToolDefs.DELETE_FILE in bare)
    }

    @Test
    fun confirmationPolicyCoversDestructiveOnly() {
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.DELETE_FILE, args("""{"path":"a.txt"}"""),
            ),
        )
        assertTrue(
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
        // Planting sensitive/executable config gates even when new (H1).
        for (path in listOf(
            ".env", ".github/workflows/ci.yml", "build.gradle.kts",
            "deploy.sh", "package.json",
        )) {
            assertTrue(
                path,
                ToolDefs.requiresConfirmation(
                    ToolDefs.WRITE_FILE,
                    args("{\"path\":\"$path\",\"content\":\"x\"}"),
                    writeTargetExists = false,
                ),
            )
        }
        // Every edit gates, single-occurrence included (H1).
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.EDIT_FILE,
                args(
                    """{"path":"a.txt","old_text":"x","new_text":"y"}""",
                ),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_CLICK, args("""{"ref":"e1"}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":true}"""),
            ),
        )
        // Typing gates even without submit (H2).
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_TYPE,
                args("""{"text":"hi","submit":false}"""),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.BROWSE_NAVIGATE,
                args("""{"url":"https://example.com/"}"""),
            ),
        )
        // Long-query fetch is an exfiltration channel (H2).
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args(
                    "{\"url\":\"https://example.com/?d=" +
                        "A".repeat(100) + "\"}",
                ),
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_PUSH_FILES, args("""{"branch":"main"}"""),
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_READ_FILE, args("""{"path":"a"}"""),
            ),
        )
        assertTrue(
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
        assertEquals(a, b)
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
}
