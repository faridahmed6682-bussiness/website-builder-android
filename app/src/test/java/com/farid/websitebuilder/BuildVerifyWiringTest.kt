package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.agents.systemPromptFor
import com.farid.websitebuilder.agents.SliceSpec
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildVerify
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.ui.PreviewConsoleLog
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
import org.junit.Test

/**
 * BuildVerify wiring: verify_build/run_check tool defs + dispatch,
 * tester/reviewer run_check, engine-enforced max-3 repair loop,
 * preview console errors into the check.
 */
class BuildVerifyWiringTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    @Test
    fun verifyToolsAdvertisedCoderGeneralOnlyReadOnly() {
        assertTrue(ToolDefs.VERIFY_BUILD in ToolDefs.ALL_TOOL_NAMES)
        assertTrue(ToolDefs.RUN_CHECK in ToolDefs.ALL_TOOL_NAMES)
        for (mode in listOf(AgentMode.CODER, AgentMode.GENERAL)) {
            val names = ToolDefs.allowedNames(
                mode, includeBrowser = false, includeDelegate = false,
                includeWebSearch = false, includeGitHub = false,
                includeAskQuestion = false,
            )
            assertTrue(mode.name, ToolDefs.VERIFY_TOOLS.all { it in names })
            val defs = ToolDefs.all(
                includeBrowser = false, includeDelegate = false,
                includeWebSearch = false, includeAskQuestion = false,
                allowedNames = names,
            ).map { it.name }
            assertTrue(mode.name, ToolDefs.VERIFY_TOOLS.all { it in defs })
        }
        for (mode in listOf(AgentMode.IMAGE, AgentMode.SEARCH)) {
            val names = ToolDefs.allowedNames(
                mode, includeBrowser = true, includeDelegate = true,
                includeWebSearch = true, includeGitHub = true,
                includeAskQuestion = true,
            )
            assertTrue(mode.name, names.none { it in ToolDefs.VERIFY_TOOLS })
        }
        // Pure read: no confirmation, not side-effecting, but a
        // private read for the exfiltration gate.
        for (name in ToolDefs.VERIFY_TOOLS) {
            assertFalse(
                ToolDefs.requiresConfirmation(name, args("""{"round":1}""")),
            )
            assertFalse(name in ToolDefs.SIDE_EFFECTING_TOOLS)
            assertTrue(name in ToolDefs.PRIVATE_READ_TOOLS)
            assertEquals(setOf("round"), ToolDefs.ARG_KEYS[name])
            val def = ToolDefs.verifyTool(name)
            assertTrue(def.parametersJson.contains("\"round\""))
            assertTrue(def.description.contains("not a bundler build"))
        }
        // Argument validation: round is an int in 1..3, nothing else.
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.VERIFY_BUILD, args("""{"round":3}"""),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.RUN_CHECK, args("{}"),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.VERIFY_BUILD, args("""{"round":4}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.VERIFY_BUILD, args("""{"round":"1"}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.RUN_CHECK, args("""{"path":"src"}"""),
            ),
        )
    }

    @Test
    fun testerReviewerGetRunCheckOthersDoNot() {
        assertTrue(isToolAllowed(AgentRole.TESTER, "run_check"))
        assertTrue(isToolAllowed(AgentRole.REVIEWER, "run_check"))
        for (role in AgentRole.entries) {
            // The coordinator alias never reaches a slice.
            assertFalse(role.id, isToolAllowed(role, "verify_build"))
            if (role != AgentRole.TESTER && role != AgentRole.REVIEWER) {
                assertFalse(role.id, isToolAllowed(role, "run_check"))
            }
        }
        for (role in listOf(AgentRole.TESTER, AgentRole.REVIEWER)) {
            val prompt = systemPromptFor(
                role, "goal", "arch",
                SliceSpec(
                    id = "s1", role = role, title = "verify",
                    files = listOf("src/App.tsx"), prompt = "check it",
                ),
            )
            assertTrue(role.id, prompt.contains("run_check"))
        }
    }

    @Test
    fun promptCarriesMaxThreeRepairLoopOnce() {
        val section = AgentEngine.VERIFY_THEN_FIX_SECTION
        assertTrue(section.contains("verify_build"))
        assertTrue(section.contains("At most 3 repair rounds"))
        assertFalse(section.contains("At most 2 repair"))
        val prompt = AgentEngine.composeSystemPrompt(
            AgentEngine.DEFAULT_SYSTEM_PROMPT,
        )
        assertEquals(1, prompt.split("Verify-then-fix:").size - 1)
        assertTrue(prompt.contains("verify_build"))
    }

    @Test
    fun previewConsoleScopedPerProjectAndLoad() {
        PreviewConsoleLog.clear()
        try {
            PreviewConsoleLog.add(
                "error", "boom", "app.js", 3, projectKey = "/p/a",
            )
            PreviewConsoleLog.add(
                "error", "boom", "app.js", 3, projectKey = "/p/a",
            )
            PreviewConsoleLog.add(
                "warn", "key warning", projectKey = "/p/a",
            )
            PreviewConsoleLog.add(
                "info", "entry loaded", projectKey = "/p/a",
            )
            PreviewConsoleLog.add(
                "error", "other chat", projectKey = "/p/b",
            )
            assertEquals(
                listOf("error: boom (app.js:3)", "warn: key warning"),
                PreviewConsoleLog.verifyEntries("/p/a"),
            )
            // Hook readback: duplicate console.error not re-added,
            // early window error is.
            val added = PreviewConsoleLog.addHookEntries(
                listOf(
                    "error: boom",
                    "error: window.onerror: early failure",
                    "log: ignored",
                ),
                projectKey = "/p/a",
            )
            assertEquals(1, added)
            assertTrue(
                PreviewConsoleLog.verifyEntries("/p/a")
                    .any { it.contains("early failure") },
            )
            // Fresh load clears only this project's stale lines.
            PreviewConsoleLog.beginLoad("/p/a")
            assertTrue(PreviewConsoleLog.verifyEntries("/p/a").isEmpty())
            assertEquals(
                listOf("error: other chat"),
                PreviewConsoleLog.verifyEntries("/p/b"),
            )
        } finally {
            PreviewConsoleLog.clear()
        }
    }

    // ------------------------------------------------------ engine

    private fun sseText(content: String): String =
        "data: " + Json.stringify(
            mapOf(
                "choices" to listOf(
                    mapOf("delta" to mapOf("content" to content)),
                ),
            ),
        ) + "\n\ndata: [DONE]\n\n"

    private fun sseTool(
        id: String,
        name: String,
        argumentsJson: String,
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
                    "finish_reason" to "tool_calls",
                ),
            ),
        ),
    ) + "\n\ndata: [DONE]\n\n"

    private fun scriptedRouter(
        script: ConcurrentLinkedQueue<String>,
        requestBodies: MutableList<String>,
    ): Router {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    synchronized(requestBodies) {
                        requestBodies.add(buffer.readUtf8())
                    }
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

    @Test
    fun engineRepairLoopCapsAtThreeAndFeedsConsoleErrors() {
        val script = ConcurrentLinkedQueue<String>()
        // Empty project FAILs every time. The model claims
        // round=1 twice and alternates alias names; the engine
        // still counts 1, 2, 3 and then refuses writes/checks.
        script.add(sseTool("c1", "verify_build", """{"round":1}"""))
        script.add(sseTool("c2", "run_check", """{"round":1}"""))
        script.add(sseTool("c3", "verify_build", "{}"))
        script.add(
            sseTool(
                "c4", "write_file",
                """{"path":"a.txt","content":"hi"}""",
            ),
        )
        script.add(sseTool("c5", "verify_build", """{"round":1}"""))
        script.add(sseText("stopped, reporting honestly"))
        val bodies = mutableListOf<String>()
        val dir = Files.createTempDirectory("verify-wiring-test").toFile()
        try {
            var consoleRoot: File? = null
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
                previewConsoleEntries = { root ->
                    consoleRoot = root
                    listOf("error: TypeError: boom is not a function")
                },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-verify",
                        userText = "Build a shop website and verify it",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
            // Advertised on the wire, console scoped to this root.
            assertTrue(bodies.first().contains("verify_build"))
            assertTrue(bodies.first().contains("run_check"))
            assertEquals(dir.canonicalFile, consoleRoot?.canonicalFile)

            val calls = result.toolCalls
            assertEquals(5, calls.size)
            val results = calls.map { it.resultJson.orEmpty() }
            assertTrue(results[0], results[0].contains("verify_build: FAIL"))
            assertTrue(results[0], results[0].contains("repair round 1/3"))
            // Preview console error reached the check.
            assertTrue(results[0], results[0].contains("PREVIEW_CONSOLE_ERROR"))
            assertTrue(results[0], results[0].contains("boom"))
            // Alias + claimed round=1 still counted as round 2.
            assertTrue(results[1], results[1].contains("run_check: FAIL"))
            assertTrue(results[1], results[1].contains("repair round 2/3"))
            assertTrue(results[2], results[2].contains("repair round 3/3"))
            assertTrue(results[2], results[2].contains("STOP"))
            // Cap enforced: write and further check refused, not run.
            assertEquals(ToolCallStatus.CANCELLED, calls[3].status)
            assertTrue(results[3], results[3].contains("STOP"))
            assertFalse(File(dir, "a.txt").exists())
            assertEquals(ToolCallStatus.CANCELLED, calls[4].status)
            assertTrue(results[4], results[4].contains("STOP"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun passingVerifyResetsRepairBudget() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTool("c1", "verify_build", """{"round":1}"""))
        script.add(sseTool("c2", "verify_build", """{"round":1}"""))
        script.add(sseText("done"))
        val dir = Files.createTempDirectory("verify-pass-test").toFile()
        try {
            File(dir, "index.html").writeText(
                "<!DOCTYPE html><html><head><title>Shop</title>" +
                    "</head><body><h1>Shop</h1></body></html>",
            )
            val engine = AgentEngine(
                router = scriptedRouter(script, mutableListOf()),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-pass",
                        userText = "Build a shop website and verify it",
                        persist = false,
                    ),
                )
            }
            assertEquals(2, result.toolCalls.size)
            for (call in result.toolCalls) {
                assertEquals(ToolCallStatus.SUCCEEDED, call.status)
                assertTrue(
                    call.resultJson.orEmpty(),
                    call.resultJson.orEmpty()
                        .contains("verify_build: PASS"),
                )
                assertTrue(
                    call.resultJson.orEmpty()
                        .contains("repair round 1/3"),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------ Slice B auto-verify

    @Test
    fun siteMutationClassifierScopesAutoVerify() {
        assertTrue(
            AgentEngine.isSiteMutation(
                ToolDefs.WRITE_FILE,
                """{"path":"index.html","content":"x"}""",
            ),
        )
        assertTrue(
            AgentEngine.isSiteMutation(
                ToolDefs.EDIT_FILE,
                """{"path":"src/App.tsx"}""",
            ),
        )
        assertTrue(
            AgentEngine.isSiteMutation(
                ToolDefs.DELEGATE_SLICES, """{"goal":"build"}""",
            ),
        )
        // Non-site writes and asset generation never trigger a
        // scaffold check.
        assertFalse(
            AgentEngine.isSiteMutation(
                ToolDefs.WRITE_FILE,
                """{"path":"notes/readme.md","content":"x"}""",
            ),
        )
        assertFalse(
            AgentEngine.isSiteMutation(
                "generate_image", """{"prompt":"a shop"}""",
            ),
        )
        assertFalse(
            AgentEngine.isSiteMutation(
                ToolDefs.READ_FILE, """{"path":"index.html"}""",
            ),
        )
        // Gate: CODER/GENERAL only, only with unverified writes.
        assertTrue(
            AgentEngine.shouldAutoVerify(AgentMode.GENERAL, true),
        )
        assertTrue(
            AgentEngine.shouldAutoVerify(AgentMode.CODER, true),
        )
        assertFalse(
            AgentEngine.shouldAutoVerify(AgentMode.IMAGE, true),
        )
        assertFalse(
            AgentEngine.shouldAutoVerify(AgentMode.CODER, false),
        )
    }

    @Test
    fun autoVerifyOnFinishFailsThenRepairRoundPasses() {
        val script = ConcurrentLinkedQueue<String>()
        // Write a page referencing a missing app.js, then try to
        // finish without verifying: the engine must run
        // verify_build itself, feed the FAIL back, and only
        // finish after the repair write re-verifies PASS.
        script.add(
            sseTool(
                "c1", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf(
                        "path" to "index.html",
                        "content" to "<!DOCTYPE html><html><head>" +
                            "<title>Shop</title></head><body>" +
                            "<h1>Shop</h1>" +
                            "<script src=\"app.js\"></script>" +
                            "</body></html>",
                    ),
                ),
            ),
        )
        script.add(sseText("Done."))
        script.add(
            sseTool(
                "c2", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf(
                        "path" to "app.js",
                        "content" to "console.log('hi');",
                    ),
                ),
            ),
        )
        script.add(sseText("Fixed and done."))
        val bodies = mutableListOf<String>()
        val dir = Files.createTempDirectory("auto-verify-test").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-auto-verify",
                        userText = "Build a shop website",
                        mode = AgentMode.GENERAL,
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
            // write, auto-verify FAIL, repair write, auto-verify PASS.
            assertEquals(
                listOf(
                    ToolDefs.WRITE_FILE, ToolDefs.VERIFY_BUILD,
                    ToolDefs.WRITE_FILE, ToolDefs.VERIFY_BUILD,
                ),
                result.toolCalls.map { it.name },
            )
            assertTrue(
                result.toolCalls[1].resultJson.orEmpty()
                    .contains("verify_build: FAIL"),
            )
            assertTrue(
                result.toolCalls[1].resultJson.orEmpty()
                    .contains("HTML_REF_MISSING"),
            )
            assertTrue(
                result.toolCalls[3].resultJson.orEmpty()
                    .contains("verify_build: PASS"),
            )
            // The FAIL findings reached the model as a repair note.
            assertTrue(
                bodies[2].contains("ran verify_build itself"),
            )
            assertTrue(bodies[2].contains("HTML_REF_MISSING"))
            // Final text states the auto-check result honestly.
            assertTrue(result.text.contains("Auto verify_build: PASS"))
            assertTrue(File(dir, "app.js").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun autoVerifyPassFinishesWithoutExtraRoundAndNonSiteSkips() {
        // Site write that already passes: one auto-verify, no
        // extra model round.
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            sseTool(
                "c1", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf(
                        "path" to "index.html",
                        "content" to "<!DOCTYPE html><html><head>" +
                            "<title>Shop</title></head><body>" +
                            "<h1>Shop</h1></body></html>",
                    ),
                ),
            ),
        )
        script.add(sseText("Done."))
        val dir = Files.createTempDirectory("auto-verify-pass").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, mutableListOf()),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-auto-pass",
                        userText = "Build a shop website",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
            assertEquals(2, result.toolCalls.size)
            assertEquals(
                ToolDefs.VERIFY_BUILD, result.toolCalls[1].name,
            )
            assertTrue(result.text.contains("Auto verify_build: PASS"))
        } finally {
            dir.deleteRecursively()
        }

        // Non-site write: no auto-verify at all.
        val script2 = ConcurrentLinkedQueue<String>()
        script2.add(
            sseTool(
                "c1", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf(
                        "path" to "notes.md",
                        "content" to "# Notes",
                    ),
                ),
            ),
        )
        script2.add(sseText("Saved."))
        val dir2 = Files.createTempDirectory("auto-verify-skip").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script2, mutableListOf()),
                files = ProjectFiles(dir2),
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-auto-skip",
                        userText = "Save my notes",
                        mode = AgentMode.GENERAL,
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script2.isEmpty())
            assertEquals(1, result.toolCalls.size)
            assertFalse(result.text.contains("Auto verify_build"))
        } finally {
            dir2.deleteRecursively()
        }
    }
}

/** Wave3 D: Wiring forwards oversized staged paths by name. */
class BuildVerifyWiringWave3DTest {

    @Test
    fun oversizedStagedPathForwardedSoOverlayWarningFires() {
        val stagingDir = Files.createTempDirectory("wba-stage-wave3d")
            .toFile()
        val projectDir = Files.createTempDirectory("wba-proj-wave3d")
            .toFile()
        try {
            val staging = ProjectFiles(stagingDir)
            staging.write("src/small.js", "console.log('new');\n")
            staging.write("src/big.js", "x".repeat(600_000))
            val (overlay, notChecked) = Wiring.stagedCheckOverlay(
                staging,
                setOf("src/small.js", "src/big.js", "src/gone.js"),
            )
            assertEquals(
                mapOf("src/small.js" to "console.log('new');\n"),
                overlay,
            )
            assertEquals(setOf("src/big.js"), notChecked)

            // End to end: the forwarded path makes the warning
            // fire instead of passing the stale on-disk copy.
            val project = ProjectFiles(projectDir)
            project.write(
                "index.html",
                "<!DOCTYPE html>\n<html><head><title>S</title>" +
                    "</head><body><h1>Shop</h1></body></html>\n",
            )
            project.write("src/big.js", "console.log('stale');\n")
            val report = BuildVerify.verifyProject(
                project,
                overlayContents = overlay,
                overlayNotCheckedPaths = notChecked,
            )
            val warning = report.findings.firstOrNull {
                it.code == "OVERLAY_NOT_CHECKED"
            }
            assertTrue(report.findings.toString(), warning != null)
            assertEquals("src/big.js", warning!!.path)
        } finally {
            stagingDir.deleteRecursively()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun noStagingForwardsNothing() {
        val (overlay, notChecked) = Wiring.stagedCheckOverlay(
            null, setOf("src/big.js"),
        )
        assertTrue(overlay.isEmpty())
        assertTrue(notChecked.isEmpty())
    }
}
