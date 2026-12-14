package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.IMAGE_MODE_PROMPT_SUFFIX
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity I: memoryContext + persona/custom instruction wiring,
 * verify-then-fix + lessons sections, plan-first gate.
 * Token fixtures are fake and built by concatenation.
 */
class PromptParityTest {

    @Test
    fun composeInjectsPersonaCustomMemoryAndPlanFirst() {
        val prompt = AgentEngine.composeSystemPrompt(
            base = AgentEngine.DEFAULT_SYSTEM_PROMPT,
            assistantName = "Mili",
            customInstruction = "Always give prices in taka.",
            memoryContext = "Memory notes for this chat only:\n" +
                "- Shop name is Munsi Store",
            buildTurn = true,
        )
        assertTrue(prompt.contains("Persona: the user calls you \"Mili\""))
        assertTrue(prompt.contains("Always give prices in taka."))
        assertTrue(prompt.contains("Shop name is Munsi Store"))
        assertTrue(prompt.contains("Plan-first (this is a build turn)"))
        // Verify/lessons come from the base exactly once.
        assertEquals(1, prompt.split("Verify-then-fix:").size - 1)
        assertEquals(1, prompt.split("Lessons:").size - 1)
    }

    @Test
    fun composeBlankInjectsNothingAndCustomBaseGetsSections() {
        val prompt = AgentEngine.composeSystemPrompt(base = "Base rules.")
        assertTrue(prompt.startsWith("Base rules."))
        assertFalse(prompt.contains("Persona:"))
        assertFalse(prompt.contains("custom instruction"))
        assertFalse(prompt.contains("Memory for this chat"))
        assertFalse(prompt.contains("Plan-first"))
        // A caller base without them still gets verify + lessons.
        assertTrue(prompt.contains("Verify-then-fix:"))
        assertTrue(prompt.contains("Lessons:"))
    }

    @Test
    fun composeCarriesSliceBFlowSectionsExactlyOnce() {
        // Backend ask-once/Firebase-default, similar-site rule
        // and bug-fix flow ride every composed prompt (and the
        // default base), deduped by heading.
        for (base in listOf(
            AgentEngine.DEFAULT_SYSTEM_PROMPT,
            "Base rules.",
        )) {
            val prompt = AgentEngine.composeSystemPrompt(base = base)
            assertEquals(
                1, prompt.split("Backend (ask once").size - 1,
            )
            assertEquals(
                1, prompt.split("Similar-site rule:").size - 1,
            )
            assertEquals(1, prompt.split("Bug-fix flow:").size - 1)
            // Ask once, front-end default, Firebase default, no
            // faked backend / pasted secrets.
            assertTrue(prompt.contains("ask ONCE"))
            assertTrue(prompt.contains("Front-end only by default"))
            assertTrue(prompt.contains("Firebase is the default"))
            assertTrue(prompt.contains("Never fake a backend"))
            // Similar-site: original implementation, no copied
            // brand assets, own reference read first.
            assertTrue(prompt.contains("original"))
            assertTrue(prompt.contains("Never copy another brand"))
            // Bug-fix: root cause first, smallest fix, verify,
            // never claim fixed unverified.
            assertTrue(prompt.contains("root"))
            assertTrue(prompt.contains("smallest fix"))
            assertTrue(prompt.contains("Never claim \"fixed\""))
        }
    }

    @Test
    fun imageModePromptAgreesWithGenerateImageTool() {
        // Slice B contradiction fix: IMAGE advertises
        // generate_image, so the mode prompt must tell the model
        // to call it — not that generation is unavailable.
        assertTrue(
            ExtraBuildTools.GENERATE_IMAGE in
                ExtraBuildTools.allowedNames(AgentMode.IMAGE),
        )
        assertTrue(
            IMAGE_MODE_PROMPT_SUFFIX.contains("generate_image IS available"),
        )
        assertTrue(
            IMAGE_MODE_PROMPT_SUFFIX.contains("call generate_image"),
        )
        assertFalse(
            IMAGE_MODE_PROMPT_SUFFIX.contains(
                "Image generation is not available",
            ),
        )
        // Still honest: no success claim without a tool result.
        assertTrue(
            IMAGE_MODE_PROMPT_SUFFIX.contains(
                "never claim an image was made unless",
            ),
        )
    }

    @Test
    fun composeRedactsSecretsAndCapsStandingText() {
        val fakeToken = "ghp_" + "A".repeat(24)
        val prompt = AgentEngine.composeSystemPrompt(
            base = "Base.",
            assistantName = "x".repeat(200),
            customInstruction = "key $fakeToken " + "y".repeat(5_000),
            memoryContext = "note $fakeToken " + "z".repeat(9_000),
        )
        assertFalse(prompt.contains(fakeToken))
        // Standing text is capped (persona/custom/memory above);
        // the bound includes the fixed verify/lessons + Slice B
        // backend/similar-site/bug-fix sections.
        assertTrue(prompt.length < 11_000)
    }

    @Test
    fun buildTurnGateScopeIsFailSafe() {
        assertTrue(
            AgentEngine.isBuildTurn(
                AgentMode.CODER, TaskClass.CODING, spoken = false,
            ),
        )
        // Spoken / planning / chat / read-only modes never gate.
        assertFalse(
            AgentEngine.isBuildTurn(
                AgentMode.CODER, TaskClass.CODING, spoken = true,
            ),
        )
        assertFalse(
            AgentEngine.isBuildTurn(
                AgentMode.CODER, TaskClass.PLANNING, spoken = false,
            ),
        )
        assertFalse(
            AgentEngine.isBuildTurn(
                AgentMode.GENERAL, TaskClass.CODING, spoken = false,
            ),
        )
        assertTrue(AgentEngine.isPlanText("Plan: index.html then style.css"))
        assertFalse(AgentEngine.isPlanText("ok"))
        assertTrue(ToolDefs.WRITE_FILE in AgentEngine.PLAN_GATED_WRITE_TOOLS)
        assertTrue(ToolDefs.READ_FILE in AgentEngine.PLAN_STEP_TOOLS)
        // The instructed flow is read_skill first, then write:
        // skill loading must satisfy the plan gate.
        assertTrue(ToolDefs.READ_SKILL in AgentEngine.PLAN_STEP_TOOLS)
        assertTrue(ToolDefs.LIST_SKILLS in AgentEngine.PLAN_STEP_TOOLS)
    }

    @Test
    fun skillResultsAreNotTruncatedAtGenericCap() {
        // 411 of 634 bundled skills exceed the 6k generic cap.
        assertTrue(
            AgentEngine.toolResultCap(ToolDefs.READ_SKILL, 6_000) >= 33_000,
        )
        assertTrue(
            AgentEngine.toolResultCap(ToolDefs.LIST_SKILLS, 6_000) >= 8_000,
        )
        assertEquals(
            6_000,
            AgentEngine.toolResultCap(ToolDefs.READ_FILE, 6_000),
        )
        // A larger configured cap still wins.
        assertEquals(
            50_000,
            AgentEngine.toolResultCap(ToolDefs.READ_SKILL, 50_000),
        )
    }

    @Test
    fun generalModeBuildAskUpgradesToCoder() {
        assertEquals(
            AgentMode.CODER,
            AgentEngine.effectiveMode(
                AgentMode.GENERAL, "build a shop website",
            ),
        )
        assertEquals(
            AgentMode.CODER,
            AgentEngine.effectiveMode(
                AgentMode.GENERAL, "ওয়েবসাইট বানাও",
            ),
        )
        // Casual general chat and explicit capability modes stay.
        assertEquals(
            AgentMode.GENERAL,
            AgentEngine.effectiveMode(AgentMode.GENERAL, "hi"),
        )
        assertEquals(
            AgentMode.SEARCH,
            AgentEngine.effectiveMode(
                AgentMode.SEARCH, "build a shop website",
            ),
        )
        assertEquals(
            AgentMode.CODER,
            AgentEngine.effectiveMode(AgentMode.CODER, "hi"),
        )
    }

    // ---------------------------------------------------- gate wiring

    private fun scriptedRouter(
        script: ConcurrentLinkedQueue<String>,
        bodies: MutableList<String>,
    ): Router {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.request().body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    bodies.add(buffer.readUtf8())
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

    private fun sse(content: String?, tool: Triple<String, String, String>?): String {
        val delta = LinkedHashMap<String, Any?>()
        if (content != null) delta["content"] = content
        if (tool != null) {
            delta["tool_calls"] = listOf(
                mapOf(
                    "index" to 0,
                    "id" to tool.first,
                    "type" to "function",
                    "function" to mapOf(
                        "name" to tool.second,
                        "arguments" to tool.third,
                    ),
                ),
            )
        }
        val choice = linkedMapOf<String, Any?>("delta" to delta)
        if (tool != null) choice["finish_reason"] = "tool_calls"
        return "data: " + Json.stringify(
            mapOf("choices" to listOf(choice)),
        ) + "\n\ndata: [DONE]\n\n"
    }

    private fun writeArgs(): String = Json.stringify(
        mapOf("path" to "index.html", "content" to "<h1>Shop</h1>"),
    )

    private fun runScripted(
        script: ConcurrentLinkedQueue<String>,
        bodies: MutableList<String>,
        dir: File,
        confirmations: AtomicInteger,
    ) {
        val engine = AgentEngine(
            router = scriptedRouter(script, bodies),
            files = ProjectFiles(dir),
            config = AgentEngineConfig(
                taskClass = TaskClass.CODING,
                allowKeyless = false,
                assistantName = "Mili",
                customInstruction = "Prices in taka.",
            ),
            confirmation = ToolConfirmationHandler {
                confirmations.incrementAndGet()
                true
            },
        )
        val result = runBlocking {
            engine.runTurn(
                TurnRequest(
                    sessionId = "s-parity-i",
                    userText = "build a shop website",
                    persist = false,
                    memoryContext = "Memory notes for this chat only:\n" +
                        "- Shop name is Munsi Store",
                ),
            )
        }
        assertEquals("stop", result.finishReason)
        assertTrue(script.isEmpty())
    }

    @Test
    fun planFirstBlocksWriteUntilPlanTextThenRuns() {
        val script = ConcurrentLinkedQueue<String>()
        // Round 1: write with no plan -> refused, no confirmation.
        script.add(sse(null, Triple("c1", ToolDefs.WRITE_FILE, writeArgs())))
        // Round 2: plan text + identical write -> runs.
        script.add(
            sse(
                "Plan: create index.html with the shop heading.",
                Triple("c2", ToolDefs.WRITE_FILE, writeArgs()),
            ),
        )
        script.add(sse("Done.", null))
        val bodies = ArrayList<String>()
        val confirmations = AtomicInteger(0)
        val dir = Files.createTempDirectory("parity-i-plan").toFile()
        try {
            // Pre-existing target: the write is an overwrite, but
            // website-build writes never card — neither the
            // blocked write nor the allowed one prompts.
            File(dir, "index.html").writeText("<h1>Old</h1>")
            runScripted(script, bodies, dir, confirmations)
            assertEquals(0, confirmations.get())
            assertTrue(File(dir, "index.html").readText().contains("Shop"))
            // System prompt carried persona/custom/memory/plan-first.
            val first = bodies.first()
            assertTrue(first.contains("Mili"))
            assertTrue(first.contains("Prices in taka."))
            assertTrue(first.contains("Munsi Store"))
            assertTrue(first.contains("Plan-first"))
            // The refusal reached the model as a tool result.
            assertTrue(bodies[1].contains("PLAN-FIRST"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun planFirstFailSafeAllowsWriteAfterBlockCap() {
        val script = ConcurrentLinkedQueue<String>()
        // Never plans: two refusals, then the write proceeds.
        script.add(sse(null, Triple("c1", ToolDefs.WRITE_FILE, writeArgs())))
        script.add(sse(null, Triple("c2", ToolDefs.WRITE_FILE, writeArgs())))
        script.add(sse(null, Triple("c3", ToolDefs.WRITE_FILE, writeArgs())))
        script.add(sse("Done.", null))
        val bodies = ArrayList<String>()
        val confirmations = AtomicInteger(0)
        val dir = Files.createTempDirectory("parity-i-failsafe").toFile()
        try {
            // Pre-existing target: the write is an overwrite, but
            // website-build writes never card — neither the
            // blocked write nor the allowed one prompts.
            File(dir, "index.html").writeText("<h1>Old</h1>")
            runScripted(script, bodies, dir, confirmations)
            assertEquals(0, confirmations.get())
            assertTrue(File(dir, "index.html").readText().contains("Shop"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
