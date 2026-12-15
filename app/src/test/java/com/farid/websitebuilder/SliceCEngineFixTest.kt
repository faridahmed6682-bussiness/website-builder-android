package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BrowserToolHandler
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.GitHubToolHandler
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.connectors.GhImportFile
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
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
import org.junit.Test

/**
 * Slice C engine fixes: move/github_import cards only onto an
 * existing/non-empty destination, plan object-step validation,
 * verify-signature clearing on PASS/mutation, github_import in
 * the repair cap, isSiteMutation folder/.vue/.svelte/.less,
 * loopSignature path canonicalisation, cardField 512+ellipsis,
 * screenshot TOCTOU re-probe before write.
 */
class SliceCEngineFixTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    // ------------------------------------------------------ policy

    @Test
    fun moveAndImportCardOnlyWhenDestinationExists() {
        val move = args(
            """{"source_path":"a.txt","destination_path":"b.txt",""" +
                """"overwrite":true}""",
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE, move,
                writeTargetExists = false,
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE, move,
                writeTargetExists = true,
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE, move,
                writeTargetExists = false,
            ),
        )
        val import = args(
            """{"repoUrl":"o/r","path":"imported",""" +
                """"overwrite":true}""",
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT, import,
                writeTargetExists = false,
            ),
        )
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT, import,
                writeTargetExists = true,
            ),
        )
        // No overwrite flag: never cards, existing dest or not
        // (the executors keep/refuse instead of replacing).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.GITHUB_IMPORT,
                args("""{"repoUrl":"o/r"}"""),
                writeTargetExists = true,
            ),
        )
    }

    @Test
    fun planObjectStepsValidateLikeSchemaAndExecutor() {
        // Object steps {text,status}: advertised by the schema,
        // accepted by the executor — validator must accept too.
        assertNull(
            AgentToolPolicy.validateArguments(
                ExtraBuildTools.PLAN,
                args(
                    """{"title":"Build","steps":[""" +
                        """{"text":"Scaffold","status":"completed"},""" +
                        """{"text":"Style it","status":"in_progress"},""" +
                        """"Verify"]}""",
                ),
            ),
        )
        // Executor aliases/synonyms validate too.
        assertNull(
            AgentToolPolicy.validateArguments(
                ExtraBuildTools.PLAN,
                args(
                    """{"steps":[{"title":"Scaffold",""" +
                        """"status":"done"},{"step":"Ship"}]}""",
                ),
            ),
        )
        // Bad shapes still refused.
        for (bad in listOf(
            """{"steps":[{"status":"pending"}]}""",
            """{"steps":[{"text":"  "}]}""",
            """{"steps":[{"text":"x","status":"bogus"}]}""",
            """{"steps":[{"text":"x","evil":1}]}""",
            """{"steps":[{"text":42}]}""",
            """{"steps":[42]}""",
            """{"steps":[]}""",
        )) {
            assertNotNull(
                bad,
                AgentToolPolicy.validateArguments(
                    ExtraBuildTools.PLAN, args(bad),
                ),
            )
        }
    }

    @Test
    fun siteMutationCoversFoldersAndWebExtensions() {
        for ((name, json) in listOf(
            ToolDefs.WRITE_FILE to """{"path":"src/App.vue"}""",
            ToolDefs.WRITE_FILE to """{"path":"src/App.svelte"}""",
            ToolDefs.EDIT_FILE to """{"path":"styles/main.less"}""",
            ToolDefs.WRITE_FILE to """{"path":"src/pages/Home.astro"}""",
            ToolDefs.WRITE_FILE to """{"path":"assets/logo.png"}""",
            ToolDefs.WRITE_FILE to """{"path":"components/notes.txt"}""",
            ToolDefs.WRITE_FILE to """{"path":"Dockerfile"}""",
            ExtraBuildTools.DELETE_DIR to """{"path":"old-stuff"}""",
            ExtraBuildTools.MOVE_FILE to
                """{"source_path":"components",""" +
                """"destination_path":"ui/components"}""",
            "move" to
                """{"SourcePath":"src/App.vue",""" +
                """"DestinationPath":"src/Main.vue"}""",
            ToolDefs.DELETE_FILE to """{"path":"legacy/"}""",
        )) {
            assertTrue(
                "$name $json",
                AgentEngine.isSiteMutation(name, json),
            )
        }
        for ((name, json) in listOf(
            ToolDefs.WRITE_FILE to """{"path":"notes/readme.md"}""",
            ToolDefs.WRITE_FILE to """{"path":".env"}""",
            ExtraBuildTools.MOVE_FILE to
                """{"source_path":"notes/a.md",""" +
                """"destination_path":"docs/a.md"}""",
            ToolDefs.READ_FILE to """{"path":"src/App.vue"}""",
        )) {
            assertFalse(
                "$name $json",
                AgentEngine.isSiteMutation(name, json),
            )
        }
    }

    @Test
    fun loopSignatureCanonicalisesPaths() {
        val base = AgentToolPolicy.loopSignature(
            ToolDefs.EDIT_FILE,
            """{"path":"src/App.tsx","old_text":"a",""" +
                """"new_text":"b"}""",
        )
        for (variant in listOf(
            "./src/App.tsx",
            "src//App.tsx",
            "src/./App.tsx",
            "src/sub/../App.tsx",
            "src\\App.tsx",
            "/src/App.tsx",
            "src/App.tsx/",
        )) {
            val json = Json.stringify(
                mapOf(
                    "path" to variant,
                    "old_text" to "a",
                    "new_text" to "b",
                ),
            )
            assertEquals(
                variant, base,
                AgentToolPolicy.loopSignature(
                    ToolDefs.EDIT_FILE, json,
                ),
            )
        }
        // Case still distinguishes (case-sensitive filesystem),
        // and an escape attempt never aliases the in-project path.
        assertFalse(
            base == AgentToolPolicy.loopSignature(
                ToolDefs.EDIT_FILE,
                """{"path":"src/app.tsx","old_text":"a",""" +
                    """"new_text":"b"}""",
            ),
        )
        assertFalse(
            base == AgentToolPolicy.loopSignature(
                ToolDefs.EDIT_FILE,
                """{"path":"../src/App.tsx","old_text":"a",""" +
                    """"new_text":"b"}""",
            ),
        )
        // Nested/array path fields canonicalise too.
        assertEquals(
            AgentToolPolicy.loopSignature(
                ExtraBuildTools.READ_MULTIPLE_FILES,
                """{"paths":["src/a.ts","src/b.ts"]}""",
            ),
            AgentToolPolicy.loopSignature(
                ExtraBuildTools.READ_MULTIPLE_FILES,
                """{"paths":["./src/a.ts","src/x/../b.ts"]}""",
            ),
        )
    }

    @Test
    fun cardFieldCapsAt512WithEllipsis() {
        val long = "a".repeat(600)
        val capped = AgentToolPolicy.cardField(long, 512)
        assertEquals(512, capped.length)
        assertTrue(capped.endsWith("…"))
        // A cap above the ceiling is clamped to 512.
        assertEquals(
            512, AgentToolPolicy.cardField(long, 5_000).length,
        )
        // Exact fit and short values get no ellipsis.
        assertEquals(
            "a".repeat(512),
            AgentToolPolicy.cardField("a".repeat(512), 512),
        )
        assertEquals("short", AgentToolPolicy.cardField("short"))
        val small = AgentToolPolicy.cardField(long, 10)
        assertEquals(10, small.length)
        assertTrue(small.endsWith("…"))
    }

    @Test
    fun clearVerifySignaturesAndRepairCapPredicate() {
        val counts = mutableMapOf(
            "verify_build:abc" to 3,
            "run_check:def" to 2,
            "write_file:ghi" to 1,
        )
        AgentToolPolicy.clearVerifySignatures(counts)
        assertEquals(mapOf("write_file:ghi" to 1), counts)

        assertTrue(
            AgentEngine.isRepairCapBlocked(ToolDefs.GITHUB_IMPORT),
        )
        assertTrue(
            AgentEngine.isRepairCapBlocked(ToolDefs.VERIFY_BUILD),
        )
        assertTrue(AgentEngine.isRepairCapBlocked("move"))
        assertFalse(
            AgentEngine.isRepairCapBlocked(ToolDefs.READ_FILE),
        )
        // Screenshot sink gate: existing target needs approval.
        assertTrue(
            AgentToolPolicy.screenshotWriteAllowed(
                targetExistsNow = false, overwriteApproved = false,
            ),
        )
        assertFalse(
            AgentToolPolicy.screenshotWriteAllowed(
                targetExistsNow = true, overwriteApproved = false,
            ),
        )
        assertTrue(
            AgentToolPolicy.screenshotWriteAllowed(
                targetExistsNow = true, overwriteApproved = true,
            ),
        )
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
    ): Router {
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

    private fun runScripted(
        script: ConcurrentLinkedQueue<String>,
        dir: File,
        github: GitHubToolHandler? = null,
        browser: BrowserToolHandler? = null,
        confirmations: AtomicInteger = AtomicInteger(0),
        userText: String = "Do the requested tool work",
    ) = runBlocking {
        AgentEngine(
            router = scriptedRouter(script),
            files = ProjectFiles(dir),
            browser = browser,
            github = github,
            confirmation = ToolConfirmationHandler {
                confirmations.incrementAndGet()
                true
            },
            config = AgentEngineConfig(allowKeyless = false),
        ).runTurn(
            TurnRequest(
                sessionId = "s-slice-c",
                userText = userText,
                mode = AgentMode.GENERAL,
                persist = false,
            ),
        )
    }

    @Test
    fun moveCardsOnlyOntoExistingDestination() {
        val script = ConcurrentLinkedQueue<String>()
        // b.txt does not exist: overwrite=true deletes nothing,
        // no card. c.txt exists: card, approved, replaced.
        script.add(
            sseTool(
                "c1", ExtraBuildTools.MOVE_FILE,
                """{"source_path":"a.txt",""" +
                    """"destination_path":"b.txt",""" +
                    """"overwrite":true}""",
            ),
        )
        script.add(
            sseTool(
                "c2", ExtraBuildTools.MOVE_FILE,
                """{"source_path":"b.txt",""" +
                    """"destination_path":"c.txt",""" +
                    """"overwrite":true}""",
            ),
        )
        script.add(sseText("moved"))
        val dir = Files.createTempDirectory("slice-c-move").toFile()
        try {
            File(dir, "a.txt").writeText("new")
            File(dir, "c.txt").writeText("old")
            val confirmations = AtomicInteger(0)
            val result = runScripted(
                script, dir, confirmations = confirmations,
            )
            assertEquals(1, confirmations.get())
            assertEquals(2, result.toolCalls.size)
            assertTrue(
                result.toolCalls.all {
                    it.status == ToolCallStatus.SUCCEEDED
                },
            )
            assertEquals("new", File(dir, "c.txt").readText())
            assertFalse(File(dir, "a.txt").exists())
            assertFalse(File(dir, "b.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importCardsOnlyOntoNonEmptyDestination() {
        val script = ConcurrentLinkedQueue<String>()
        // imported/ absent: no card. Root non-empty by the
        // second import: card.
        script.add(
            sseTool(
                "c1", ToolDefs.GITHUB_IMPORT,
                """{"repoUrl":"o/r","path":"imported",""" +
                    """"overwrite":true}""",
            ),
        )
        script.add(
            sseTool(
                "c2", ToolDefs.GITHUB_IMPORT,
                """{"repoUrl":"o/other","overwrite":true}""",
            ),
        )
        script.add(sseText("imported"))
        val dir = Files.createTempDirectory("slice-c-import").toFile()
        try {
            val executions = AtomicInteger(0)
            val github = object : GitHubToolHandler {
                override suspend fun execute(
                    toolName: String,
                    args: JsonValue.Obj,
                ): String {
                    if (executions.incrementAndGet() == 1) {
                        val target = File(dir, "imported/index.html")
                        target.parentFile?.mkdirs()
                        target.writeText("<html></html>")
                    }
                    return "import ok"
                }
            }
            val confirmations = AtomicInteger(0)
            val result = runScripted(
                script, dir, github = github,
                confirmations = confirmations,
            )
            assertEquals(1, confirmations.get())
            assertEquals(2, executions.get())
            assertTrue(
                result.toolCalls.all {
                    it.status == ToolCallStatus.SUCCEEDED
                },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyPassClearsLoopSignatureBudget() {
        val script = ConcurrentLinkedQueue<String>()
        // Four identical PASSing verifies: each PASS clears the
        // signature, so the 4th is not duplicate-blocked.
        repeat(4) { i ->
            script.add(
                sseTool("c$i", ToolDefs.VERIFY_BUILD, "{}"),
            )
        }
        script.add(sseText("done"))
        val dir = Files.createTempDirectory("slice-c-verify").toFile()
        try {
            File(dir, "index.html").writeText(
                "<!DOCTYPE html><html><head><title>Shop</title>" +
                    "</head><body><h1>Shop</h1></body></html>",
            )
            val result = runScripted(script, dir)
            assertEquals(4, result.toolCalls.size)
            assertTrue(
                result.toolCalls.all {
                    it.status == ToolCallStatus.SUCCEEDED &&
                        it.resultJson.orEmpty()
                            .contains("verify_build: PASS")
                },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun githubImportBlockedAtRepairCap() {
        val script = ConcurrentLinkedQueue<String>()
        // Empty project FAILs 3 rounds; the import that would
        // rewrite the project wholesale is then refused too.
        repeat(3) { i ->
            script.add(
                sseTool("c$i", ToolDefs.VERIFY_BUILD, "{}"),
            )
        }
        script.add(
            sseTool(
                "c9", ToolDefs.GITHUB_IMPORT,
                """{"repoUrl":"o/r","overwrite":true}""",
            ),
        )
        script.add(sseText("stopped, reporting honestly"))
        val dir = Files.createTempDirectory("slice-c-cap").toFile()
        try {
            val executions = AtomicInteger(0)
            val github = object : GitHubToolHandler {
                override suspend fun execute(
                    toolName: String,
                    args: JsonValue.Obj,
                ): String {
                    executions.incrementAndGet()
                    return "import ok"
                }
            }
            val result = runScripted(script, dir, github = github)
            assertEquals(0, executions.get())
            val importCall = result.toolCalls.last()
            assertEquals(ToolCallStatus.CANCELLED, importCall.status)
            assertTrue(
                importCall.resultJson.orEmpty().contains("STOP"),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun screenshotApprovalFlagIsEngineOnly() {
        val script = ConcurrentLinkedQueue<String>()
        // Model tries to self-approve both times. Fresh target:
        // no card, handler sees approved=false. Existing target:
        // card fires despite the flag, handler sees true.
        script.add(
            sseTool(
                "c1", ToolDefs.BROWSE_SCREENSHOT,
                """{"path":"public/new.png",""" +
                    """"overwrite_approved":true}""",
            ),
        )
        script.add(
            sseTool(
                "c2", ToolDefs.BROWSE_SCREENSHOT,
                """{"path":"public/logo.png",""" +
                    """"overwrite_approved":true}""",
            ),
        )
        script.add(sseText("shots done"))
        val dir = Files.createTempDirectory("slice-c-shot").toFile()
        try {
            val logo = File(dir, "public/logo.png")
            logo.parentFile?.mkdirs()
            logo.writeBytes(byteArrayOf(1, 2, 3))
            val approvedSeen = mutableListOf<Boolean>()
            val browser = BrowserToolHandler { _, handlerArgs ->
                approvedSeen.add(
                    handlerArgs.optBoolean(
                        AgentEngine
                            .SCREENSHOT_OVERWRITE_APPROVED_ARG,
                        false,
                    ),
                )
                "screenshot ok"
            }
            val confirmations = AtomicInteger(0)
            // Owner rule (2026-12-15): browse_* is offered ONLY
            // on an explicit browser ask, so the generic harness
            // prompt strips browse_screenshot before dispatch.
            // Mixed browser+build ask: explicit browser unlocks
            // it, the build half keeps the full toolset with no
            // forced first browse call (restrictTools=false).
            val result = runScripted(
                script, dir, browser = browser,
                confirmations = confirmations,
                userText = "ব্রাউজার খোলো, তারপর একটা " +
                    "ওয়েবসাইট বানাও আর স্ক্রিনশট নাও",
            )
            assertEquals(1, confirmations.get())
            assertEquals(listOf(false, true), approvedSeen)
            assertTrue(
                result.toolCalls.all {
                    it.status == ToolCallStatus.SUCCEEDED
                },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun githubImportDestAppearingDuringDownloadIsKept() {
        val script = ConcurrentLinkedQueue<String>()
        // Model tries to self-approve both times. Import 1:
        // destination folder absent at probe -> card-free,
        // approved=false; the fake download creates a file at
        // the target meanwhile, and the sink must keep it.
        // Import 2: destination non-empty -> card fires despite
        // the flag, approved=true, existing file replaced.
        script.add(
            sseTool(
                "c1", ToolDefs.GITHUB_IMPORT,
                """{"repoUrl":"o/r","path":"imported",""" +
                    """"overwrite":true,"overwrite_approved":true}""",
            ),
        )
        script.add(
            sseTool(
                "c2", ToolDefs.GITHUB_IMPORT,
                """{"repoUrl":"o/r2","path":"imported",""" +
                    """"overwrite":true,"overwrite_approved":true}""",
            ),
        )
        script.add(sseText("imports done"))
        val dir = Files.createTempDirectory("slice-c-import").toFile()
        try {
            val approvedSeen = mutableListOf<Boolean>()
            val summaries = mutableListOf<String>()
            var downloads = 0
            val github = object : GitHubToolHandler {
                override suspend fun execute(
                    toolName: String,
                    args: JsonValue.Obj,
                ): String {
                    downloads++
                    if (downloads == 1) {
                        // Fake download window: the destination
                        // file appears after the engine's probe.
                        val appeared = File(dir, "imported/index.html")
                        appeared.parentFile?.mkdirs()
                        appeared.writeText("appeared")
                    }
                    val approved = args.optBoolean(
                        ToolDefs.OVERWRITE_APPROVED_ARG, false,
                    )
                    approvedSeen.add(approved)
                    val summary = Wiring.importFilesInto(
                        ProjectFiles(dir),
                        listOf(
                            GhImportFile(
                                "index.html",
                                "imported".toByteArray(),
                            ),
                            // Duplicate bundle path: first copy
                            // wins, this one is counted, not
                            // written over it.
                            GhImportFile(
                                "index.html",
                                "duplicate".toByteArray(),
                            ),
                            GhImportFile(
                                "app.js", "js".toByteArray(),
                            ),
                        ),
                        args.optString("path").ifBlank { null },
                        args.optBoolean("overwrite", false),
                        approved,
                    )
                    summaries.add(summary)
                    return summary
                }
            }
            val confirmations = AtomicInteger(0)
            val result = runScripted(
                script, dir, github = github,
                confirmations = confirmations,
            )
            assertEquals(1, confirmations.get())
            assertEquals(listOf(false, true), approvedSeen)
            assertTrue(
                result.toolCalls.all {
                    it.status == ToolCallStatus.SUCCEEDED
                },
            )
            // Unapproved: appeared file kept + counted, other
            // file written, duplicate counted.
            assertTrue(summaries[0].contains("Kept 1 existing"))
            assertTrue(summaries[0].contains("duplicate"))
            // Approved re-issue replaced it with the first copy.
            assertEquals(
                "imported",
                File(dir, "imported/index.html").readText(),
            )
            assertEquals(
                "js", File(dir, "imported/app.js").readText(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
