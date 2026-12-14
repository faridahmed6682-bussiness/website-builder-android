package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.BrowserToolHandler
import com.farid.websitebuilder.chat.BuildCheckpoint
import com.farid.websitebuilder.chat.BuildPhase
import com.farid.websitebuilder.chat.CheckpointToolCall
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.QuestionHandler
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.chat.WebSearchHandler
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Audit B1+B2 wiring: BrowserTurnPolicy must actually run in the
 * engine (restrict + forced first tool + directive + surface
 * before round 1, voice turns included), Wiring must surface
 * before its controller check and wait for registration, and a
 * resumed turn must carry BuildCheckpoint.resumePrompt() into
 * the system prompt the model receives.
 */
class BrowserResumeWiringTest {

    private fun scriptedRouter(
        script: ConcurrentLinkedQueue<String>,
        bodies: MutableList<String>,
        order: MutableList<String>? = null,
    ): Router {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    bodies.add(buffer.readUtf8())
                }
                order?.add("request")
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

    private fun toolNames(body: String): List<String> {
        val root = Json.parse(body).asObject()!!
        return root["tools"]?.asArray()?.items.orEmpty().map {
            it["function"]?.optString("name").orEmpty()
        }
    }

    private fun toolChoice(body: String): String =
        Json.parse(body).asObject()!!.optString("tool_choice")

    private fun systemText(body: String): String {
        val messages = Json.parse(body).asObject()!!["messages"]
            ?.asArray()?.items.orEmpty()
        return messages.firstOrNull {
            it.optString("role") == "system"
        }?.optString("content").orEmpty()
    }

    private fun browserHandler(
        order: MutableList<String>,
    ): BrowserToolHandler = object : BrowserToolHandler {
        override suspend fun surface() {
            order.add("surface")
        }

        override suspend fun execute(
            toolName: String,
            args: JsonValue.Obj,
        ): String {
            order.add("execute:$toolName")
            return "URL: https://example.com/\nTitle: Example"
        }
    }

    @Test
    fun soleBrowserOpenVoiceTurnForcesSnapshotAndRestrictsTools() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTool("c1", ToolDefs.BROWSE_SNAPSHOT, "{}"))
        script.add(sseText("Browser is open."))
        val bodies = ArrayList<String>()
        val order = ArrayList<String>()
        val dir = Files.createTempDirectory("browser-wiring").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies, order),
                files = ProjectFiles(dir),
                browser = browserHandler(order),
                questions = QuestionHandler { _, _ -> null },
                webSearch = WebSearchHandler { _, _ -> "unused" },
                // GENERAL + CHAT is how a spoken turn arrives;
                // the engine must still run the browser policy.
                config = AgentEngineConfig(
                    taskClass = TaskClass.CHAT,
                    allowKeyless = false,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-browser",
                        userText = "ব্রাউজার খোলো",
                        mode = AgentMode.GENERAL,
                        spoken = true,
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            // Surface before the first model round, then the
            // forced browse call — never list_files/read_file.
            assertEquals(
                listOf(
                    "surface", "request",
                    "execute:browse_snapshot", "request",
                ),
                order,
            )
            assertEquals(2, bodies.size)
            // Round 1: only the forced tool, call required.
            assertEquals(
                listOf(ToolDefs.BROWSE_SNAPSHOT), toolNames(bodies[0]),
            )
            assertEquals("required", toolChoice(bodies[0]))
            // Later rounds: browse_* + ask_question only.
            val round2 = toolNames(bodies[1]).toSet()
            assertTrue(ToolDefs.BROWSER_TOOLS.all { it in round2 })
            assertTrue(ToolDefs.ASK_QUESTION in round2)
            assertFalse(ToolDefs.LIST_FILES in round2)
            assertFalse(ToolDefs.READ_FILE in round2)
            assertFalse(ToolDefs.WEB_SEARCH in round2)
            assertEquals("auto", toolChoice(bodies[1]))
            // Directive reached the model.
            val system = systemText(bodies[0])
            assertTrue(system.contains("Browser-work turn"))
            assertTrue(system.contains("Only browse_* tools"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun namedSiteForcesNavigateWithExactUrlAndConfirmation() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            sseTool(
                "c1", ToolDefs.BROWSE_NAVIGATE,
                """{"url":"https://www.youtube.com"}""",
            ),
        )
        script.add(sseText("YouTube is open."))
        val bodies = ArrayList<String>()
        val order = ArrayList<String>()
        val confirmations = ArrayList<String>()
        val dir = Files.createTempDirectory("browser-nav").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies, order),
                files = ProjectFiles(dir),
                browser = browserHandler(order),
                questions = QuestionHandler { _, _ -> null },
                confirmation = ToolConfirmationHandler { request ->
                    confirmations.add(request.toolName)
                    true
                },
                config = AgentEngineConfig(allowKeyless = false),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-nav",
                        userText = "youtube খোলো",
                        mode = AgentMode.CODER,
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(
                listOf(ToolDefs.BROWSE_NAVIGATE), toolNames(bodies[0]),
            )
            assertEquals("required", toolChoice(bodies[0]))
            assertTrue(
                systemText(bodies[0])
                    .contains("https://www.youtube.com"),
            )
            // Forcing does not waive the actuation card.
            assertEquals(
                listOf(ToolDefs.BROWSE_NAVIGATE), confirmations,
            )
            assertTrue("execute:browse_navigate" in order)
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mixedBrowserAndCodingSurfacesButKeepsFullToolset() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseText("Opening, then building."))
        val bodies = ArrayList<String>()
        val order = ArrayList<String>()
        val dir = Files.createTempDirectory("browser-mixed").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies, order),
                files = ProjectFiles(dir),
                browser = browserHandler(order),
                questions = QuestionHandler { _, _ -> null },
                config = AgentEngineConfig(
                    taskClass = TaskClass.CODING,
                    allowKeyless = false,
                ),
            )
            runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-mixed",
                        userText = "ব্রাউজার খোলো, তারপর একটা ওয়েবসাইট বানাও",
                        mode = AgentMode.CODER,
                        persist = false,
                    ),
                )
            }
            assertEquals(listOf("surface", "request"), order)
            val names = toolNames(bodies.single()).toSet()
            assertTrue(ToolDefs.LIST_FILES in names)
            assertTrue(ToolDefs.BROWSE_SNAPSHOT in names)
            assertTrue(ToolDefs.WRITE_FILE in names)
            assertEquals("auto", toolChoice(bodies.single()))
            assertTrue(
                systemText(bodies.single())
                    .contains("Browser-work turn"),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wiringHandlerSurfacesBeforeControllerCheckAndWaits() {
        // No controller is registered in the unit-test process:
        // the handler must still surface FIRST (that is what
        // creates the controller on device), wait for
        // registration, and only then fail honestly. A second
        // call surfaces again — the latch must not stick on a
        // controller that never arrived.
        var surfaceCalls = 0
        val previous = Wiring.browserSurfaceHandler
        Wiring.browserSurfaceHandler = {
            surfaceCalls++
            true
        }
        try {
            val handler = Wiring.browserHandler(controllerWaitMs = 150)
            val args = Json.parse("{}").asObject()!!
            val started = System.currentTimeMillis()
            try {
                runBlocking {
                    handler.execute(ToolDefs.BROWSE_SNAPSHOT, args)
                }
                fail("expected IllegalStateException")
            } catch (expected: IllegalStateException) {
                assertTrue(
                    expected.message.orEmpty()
                        .contains("Browser is not available"),
                )
            }
            assertEquals(1, surfaceCalls)
            assertTrue(
                "waited for registration",
                System.currentTimeMillis() - started >= 100,
            )
            try {
                runBlocking {
                    handler.execute(ToolDefs.BROWSE_SNAPSHOT, args)
                }
                fail("expected IllegalStateException")
            } catch (expected: IllegalStateException) {
                // expected
            }
            assertEquals(2, surfaceCalls)
        } finally {
            Wiring.browserSurfaceHandler = previous
        }
    }

    @Test
    fun resumedTurnCarriesCheckpointPromptIntoSystemPrompt() {
        val checkpoint = BuildCheckpoint(
            sessionId = "s-resume",
            turnId = "job-1",
            phase = BuildPhase.RESUMING,
            plan = "Build the shop home page, then the cart.",
            filesWritten = listOf("src/App.tsx", "src/Cart.tsx"),
            toolCalls = listOf(
                CheckpointToolCall(
                    id = "c1", name = "write_file",
                    status = "SUCCEEDED", summary = "App.tsx",
                ),
            ),
            skillsLoaded = listOf("frontend-developer"),
            resumeCount = 1,
        )
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseText("Continuing the build."))
        script.add(sseText("Fresh answer."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("resume-wiring").toFile()
        try {
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
            )
            runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-resume",
                        userText = "একটা দোকানের ওয়েবসাইট বানাও",
                        mode = AgentMode.CODER,
                        persist = false,
                        resumeContext = checkpoint.resumePrompt(),
                    ),
                )
            }
            val system = systemText(bodies[0])
            assertTrue(system.contains("Resumed build checkpoint"))
            assertTrue(system.contains("do not restart"))
            assertTrue(system.contains("Build the shop home page"))
            assertTrue(system.contains("src/App.tsx"))
            assertTrue(system.contains("frontend-developer"))
            assertTrue(system.contains("write_file(succeeded)"))

            // A fresh turn injects nothing.
            runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-fresh",
                        userText = "একটা দোকানের ওয়েবসাইট বানাও",
                        mode = AgentMode.CODER,
                        persist = false,
                    ),
                )
            }
            assertFalse(
                systemText(bodies[1])
                    .contains("Resumed build checkpoint"),
            )
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
