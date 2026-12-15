package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildPhase
import com.farid.websitebuilder.chat.ProjectFileException
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.ui.WorkingPanelData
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
 * Loop fix: chunked append_file, progress-aware loop guard
 * (identical write = informative no-op, A-B-A revert allowed,
 * oscillation blocked, escalating nudges + max-2 in-turn loop
 * continuations, stop only after 4 no-progress rounds),
 * incomplete finishes retained for resume, and resume under a
 * jobId-rN continuation identity executing fresh.
 */
class LoopFixTest {

    // ------------------------------------------------ ProjectFiles.append

    @Test
    fun appendOrderMismatchAndIdempotentDuplicate() {
        val dir = Files.createTempDirectory("loop-append").toFile()
        try {
            val files = ProjectFiles(dir)
            val first = files.append("src/App.txt", "line1\n", 0)
            assertFalse(first.alreadyApplied)
            assertEquals(6L, first.info.sizeBytes)
            assertEquals(1, first.stats.lineCount)
            assertEquals(64, first.stats.sha256.length)

            val second = files.append("src/App.txt", "line2\n", 6)
            assertEquals(12L, second.info.sizeBytes)
            assertEquals(2, second.stats.lineCount)

            // Exact duplicate of the last chunk: idempotent,
            // nothing appended twice.
            val duplicate = files.append("src/App.txt", "line2\n", 6)
            assertTrue(duplicate.alreadyApplied)
            assertEquals(0, duplicate.appendedBytes)
            assertEquals(12L, duplicate.info.sizeBytes)
            assertEquals(
                "line1\nline2\n",
                File(dir, "src/App.txt").readText(),
            )

            // Out-of-order chunk: mismatch, nothing appended,
            // error names the real current size.
            try {
                files.append("src/App.txt", "lineX\n", 6)
                fail("expected mismatch")
            } catch (expected: ProjectFileException) {
                assertTrue(
                    expected.message!!.contains(
                        "expected_bytes=12",
                    ),
                )
            }
            assertEquals(
                "line1\nline2\n",
                File(dir, "src/App.txt").readText(),
            )

            // contentHash / stats agree with the payload hash.
            assertEquals(
                AgentToolPolicy.hashText("line1\nline2\n"),
                files.contentHash("src/App.txt"),
            )
            assertEquals(12L, files.stats("src/App.txt")!!.sizeBytes)
            assertNull(files.contentHash("missing.txt"))
            assertNull(files.stats("missing.txt"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun appendRefusesSecretAndSymlink() {
        val dir = Files.createTempDirectory("loop-append-guard").toFile()
        try {
            val files = ProjectFiles(dir)
            files.write(".env", "A=1\n")
            try {
                files.append(".env", "B=2\n", 4)
                fail("expected secret refusal")
            } catch (expected: ProjectFileException) {
                assertTrue(expected.message!!.contains("secret"))
            }
            assertEquals("A=1\n", File(dir, ".env").readText())
            assertNull(files.contentHash(".env"))
            assertNull(files.stats(".env"))

            File(dir, "real.txt").writeText("real\n")
            Files.createSymbolicLink(
                File(dir, "link.txt").toPath(),
                File(dir, "real.txt").toPath(),
            )
            try {
                files.append("link.txt", "more\n", 5)
                fail("expected symlink refusal")
            } catch (expected: ProjectFileException) {
                assertTrue(expected.message!!.contains("symlink"))
            }
            assertEquals("real\n", File(dir, "real.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun appendToolWiring() {
        assertTrue(ToolDefs.APPEND_FILE in ToolDefs.LOCAL_FILE_TOOLS)
        assertTrue(ToolDefs.APPEND_FILE in ToolDefs.ALL_TOOL_NAMES)
        assertTrue(ToolDefs.APPEND_FILE in ToolDefs.SIDE_EFFECTING_TOOLS)
        assertEquals(
            setOf("path", "content", "expected_bytes"),
            ToolDefs.ARG_KEYS[ToolDefs.APPEND_FILE],
        )
        val coder = ToolDefs.allowedNames(
            AgentMode.CODER,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = false,
            includeGitHub = false,
            includeAskQuestion = false,
        )
        assertTrue(ToolDefs.APPEND_FILE in coder)
        val search = ToolDefs.allowedNames(
            AgentMode.SEARCH,
            includeBrowser = false,
            includeDelegate = false,
            includeWebSearch = false,
            includeGitHub = false,
            includeAskQuestion = false,
        )
        assertFalse(ToolDefs.APPEND_FILE in search)
        assertTrue(
            ToolDefs.fileTools().any { it.name == ToolDefs.APPEND_FILE },
        )
        assertTrue(AgentEngine.PLAN_GATED_WRITE_TOOLS.contains(
            ToolDefs.APPEND_FILE,
        ))
        assertTrue(
            AgentEngine.isSiteMutation(
                ToolDefs.APPEND_FILE,
                """{"path":"src/App.tsx","content":"x","expected_bytes":0}""",
            ),
        )
        assertTrue(isToolAllowed(AgentRole.CODER, "append_file"))
        assertFalse(isToolAllowed(AgentRole.RESEARCH, "append_file"))
        assertFalse(isToolAllowed(AgentRole.TESTER, "append_file"))
        assertEquals(
            "Append file",
            WorkingPanelData.toolLabelBn("append_file"),
        )
        // Validation: expected_bytes required, integer, bounded.
        fun args(json: String) = Json.parse(json).asObject()!!
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.APPEND_FILE,
                args("""{"path":"a.txt","content":"x"}"""),
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.APPEND_FILE,
                args(
                    """{"path":"a.txt","content":"x","expected_bytes":-1}""",
                ),
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.APPEND_FILE,
                args(
                    """{"path":"a.txt","content":"x","expected_bytes":0}""",
                ),
            ),
        )
        // Guidance numbers are in the advertised descriptions.
        val appendDef = ToolDefs.fileTools()
            .first { it.name == ToolDefs.APPEND_FILE }
        assertTrue(appendDef.description.contains("12,000"))
        assertTrue(appendDef.description.contains("expected_bytes"))
        assertTrue(appendDef.description.contains("300 lines"))
    }

    // ------------------------------------------------ engine loop

    @Test
    fun growingAppendChunksTenRoundsNoTrip() {
        val script = ConcurrentLinkedQueue<String>()
        var expected = 0
        val chunks = (0..10).map { "chunk-$it\n" }
        script.add(
            sseTool(
                "c0", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf("path" to "big.txt", "content" to chunks[0]),
                ),
            ),
        )
        expected += chunks[0].length
        for (i in 1..10) {
            script.add(
                sseTool(
                    "c$i", ToolDefs.APPEND_FILE,
                    Json.stringify(
                        mapOf(
                            "path" to "big.txt",
                            "content" to chunks[i],
                            "expected_bytes" to expected,
                        ),
                    ),
                ),
            )
            expected += chunks[i].length
        }
        script.add(sseText("Done in chunks."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-chunks").toFile()
        try {
            val result = runBlocking {
                engine(script, bodies, dir).runTurn(
                    TurnRequest(
                        sessionId = "s-chunks",
                        userText = "write the big page in chunks",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(12, result.rounds)
            assertEquals(
                chunks.joinToString(""),
                File(dir, "big.txt").readText(),
            )
            // Append results carry bytes + lines + sha prefix.
            val appendResult = result.toolCalls[1].resultJson.orEmpty()
            assertTrue(appendResult.contains("bytes"))
            assertTrue(appendResult.contains("lines"))
            assertTrue(appendResult.contains("sha256"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun abaRevertAllowedAndIdenticalWriteIsNoOp() {
        val script = ConcurrentLinkedQueue<String>()
        fun write(id: String, content: String) = sseTool(
            id, ToolDefs.WRITE_FILE,
            Json.stringify(
                mapOf("path" to "a.txt", "content" to content),
            ),
        )
        script.add(write("c1", "version A\n"))
        script.add(write("c2", "version B\n"))
        // A-B-A revert: payload differs from disk, so it runs
        // even though this exact call ran in round 1.
        script.add(write("c3", "version A\n"))
        // Identical rewrite: informative no-op, not executed,
        // and one no-progress round does not kill the turn.
        script.add(write("c4", "version A\n"))
        script.add(sseText("Kept version A."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-aba").toFile()
        try {
            val result = runBlocking {
                engine(script, bodies, dir).runTurn(
                    TurnRequest(
                        sessionId = "s-aba",
                        userText = "write then revert the page",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals("version A\n", File(dir, "a.txt").readText())
            assertEquals(4, result.toolCalls.size)
            val noop = result.toolCalls[3].resultJson.orEmpty()
            assertTrue(noop.contains("UNCHANGED"))
            assertTrue(noop.contains("append_file"))
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun batchDuplicatesDoNotKillTurn() {
        val script = ConcurrentLinkedQueue<String>()
        // One batch: write A, identical write A again, write B.
        // The duplicate is a no-op beside real progress.
        script.add(
            sseTools(
                listOf(
                    Triple(
                        "c1", ToolDefs.WRITE_FILE,
                        Json.stringify(
                            mapOf(
                                "path" to "a.txt",
                                "content" to "version A\n",
                            ),
                        ),
                    ),
                    Triple(
                        "c2", ToolDefs.WRITE_FILE,
                        Json.stringify(
                            mapOf(
                                "path" to "a.txt",
                                "content" to "version A\n",
                            ),
                        ),
                    ),
                    Triple(
                        "c3", ToolDefs.WRITE_FILE,
                        Json.stringify(
                            mapOf(
                                "path" to "a.txt",
                                "content" to "version B\n",
                            ),
                        ),
                    ),
                ),
            ),
        )
        script.add(sseText("Done."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-batch").toFile()
        try {
            val result = runBlocking {
                engine(script, bodies, dir).runTurn(
                    TurnRequest(
                        sessionId = "s-batch",
                        userText = "write the page",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(2, result.rounds)
            assertEquals("version B\n", File(dir, "a.txt").readText())
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oscillationStopsAfterFourNoProgressRounds() {
        val script = ConcurrentLinkedQueue<String>()
        // A B A run; B is then oscillation-blocked, A is an
        // identical no-op, alternating — 4 no-progress rounds
        // (with 2 loop continuations) stop the turn.
        val contents = listOf("A\n", "B\n", "A\n", "B\n", "A\n", "B\n", "A\n")
        contents.forEachIndexed { i, content ->
            script.add(
                sseTool(
                    "c$i", ToolDefs.WRITE_FILE,
                    Json.stringify(
                        mapOf("path" to "a.txt", "content" to content),
                    ),
                ),
            )
        }
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-osc").toFile()
        try {
            val result = runBlocking {
                engine(script, bodies, dir).runTurn(
                    TurnRequest(
                        sessionId = "s-osc",
                        userText = "keep flipping the page",
                        persist = false,
                    ),
                )
            }
            assertEquals("loop_detected", result.finishReason)
            assertTrue(result.isError)
            assertEquals(7, result.rounds)
            assertEquals("A\n", File(dir, "a.txt").readText())
            assertTrue(
                bodies.any { it.contains("loop continuation") },
            )
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun loopContinuationThenDifferentCallFinishes() {
        val script = ConcurrentLinkedQueue<String>()
        fun write(id: String, content: String) = sseTool(
            id, ToolDefs.WRITE_FILE,
            Json.stringify(
                mapOf("path" to "a.txt", "content" to content),
            ),
        )
        script.add(write("c1", "version A\n"))
        script.add(write("c2", "version A\n")) // no-op round 1: nudge
        script.add(write("c3", "version A\n")) // no-op round 2: continuation
        // Different call after the continuation: progress, finish.
        script.add(
            sseTool(
                "c4", ToolDefs.APPEND_FILE,
                Json.stringify(
                    mapOf(
                        "path" to "a.txt",
                        "content" to "more\n",
                        "expected_bytes" to "version A\n".length,
                    ),
                ),
            ),
        )
        script.add(sseText("Finished with the append."))
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-cont").toFile()
        try {
            val result = runBlocking {
                engine(script, bodies, dir).runTurn(
                    TurnRequest(
                        sessionId = "s-cont",
                        userText = "write the page",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertEquals(
                "version A\nmore\n",
                File(dir, "a.txt").readText(),
            )
            assertTrue(
                bodies.any {
                    it.contains("loop continuation") &&
                        it.contains("append_file") &&
                        it.contains("expected_bytes")
                },
            )
            assertTrue(script.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------ incomplete + resume

    @Test
    fun incompleteFinishRetainsCheckpointAndErrorRow() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(
            sseTool(
                "c1", ToolDefs.WRITE_FILE,
                Json.stringify(
                    mapOf("path" to "a.txt", "content" to "part\n"),
                ),
            ),
        )
        val bodies = ArrayList<String>()
        val dir = Files.createTempDirectory("loop-incomplete").toFile()
        val storeDir = File(dir, "chat")
        val prefs = FakePrefs()
        try {
            val store = SessionStore(storeDir)
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(File(dir, "project")),
                sessions = store,
                checkpointPrefs = prefs,
                config = AgentEngineConfig(
                    allowKeyless = false,
                    taskClass = TaskClass.CHAT,
                    maxRounds = 1,
                ),
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-incomplete",
                        userText = "write the whole page",
                        persist = true,
                        clientTurnId = "job-1",
                    ),
                )
            }
            assertEquals("max_rounds", result.finishReason)
            assertTrue(result.isError)
            assertTrue(
                result.finishReason in
                    AgentEngine.INCOMPLETE_FINISH_REASONS,
            )
            val assistant = store.messages("s-incomplete")
                .last { it.role == MessageRole.ASSISTANT }
            assertTrue(assistant.isError)
            assertEquals("assistant-job-1", assistant.id)
            // Checkpoint retained interrupted, not cleared.
            val checkpoint = engine.loadCheckpoint("s-incomplete")
            assertNotNull(checkpoint)
            assertEquals("interrupted", checkpoint!!.state)
            assertEquals("job-1", checkpoint.turnId)
            // Build checkpoint likewise resumable interrupted.
            val build = store.buildCheckpoint("s-incomplete")
            assertNotNull(build)
            assertEquals(BuildPhase.INTERRUPTED, build!!.phase)
            assertTrue(build.filesWritten.contains("a.txt"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resumeAfterToolsExecutesUnderContinuationId() {
        val dir = Files.createTempDirectory("loop-resume").toFile()
        val store = SessionStore(File(dir, "chat"))
        val prefs = FakePrefs()
        val project = ProjectFiles(File(dir, "project"))
        try {
            // Attempt 1: writes, then hits max_rounds incomplete.
            val script1 = ConcurrentLinkedQueue<String>()
            script1.add(
                sseTool(
                    "c1", ToolDefs.WRITE_FILE,
                    Json.stringify(
                        mapOf(
                            "path" to "a.txt",
                            "content" to "first\n",
                        ),
                    ),
                ),
            )
            val first = runBlocking {
                AgentEngine(
                    router = scriptedRouter(script1, ArrayList()),
                    files = project,
                    sessions = store,
                    checkpointPrefs = prefs,
                    config = AgentEngineConfig(
                        allowKeyless = false,
                        taskClass = TaskClass.CHAT,
                        maxRounds = 1,
                    ),
                ).runTurn(
                    TurnRequest(
                        sessionId = "s-resume",
                        userText = "write the whole page",
                        persist = true,
                        clientTurnId = "job-9",
                    ),
                )
            }
            assertEquals("max_rounds", first.finishReason)

            // Build checkpoint migrates to the continuation id.
            val resumed = store.beginBuildResume("s-resume", "job-9")
            assertNotNull(resumed)
            assertEquals("job-9-r1", resumed!!.turnId)
            assertEquals(1, resumed.resumeCount)
            assertEquals(
                "job-9-r1",
                AgentToolPolicy.nextContinuationTurnId(
                    "job-9",
                    store.messages("s-resume").map { it.id },
                ),
            )

            // Attempt 2 under job-9-r1 executes fresh instead of
            // duplicate-returning the incomplete row.
            val script2 = ConcurrentLinkedQueue<String>()
            script2.add(
                sseTool(
                    "c2", ToolDefs.APPEND_FILE,
                    Json.stringify(
                        mapOf(
                            "path" to "a.txt",
                            "content" to "second\n",
                            "expected_bytes" to "first\n".length,
                        ),
                    ),
                ),
            )
            script2.add(sseText("Finished on resume."))
            val second = runBlocking {
                AgentEngine(
                    router = scriptedRouter(script2, ArrayList()),
                    files = project,
                    sessions = store,
                    checkpointPrefs = prefs,
                    config = AgentEngineConfig(
                        allowKeyless = false,
                        taskClass = TaskClass.CHAT,
                    ),
                ).runTurn(
                    TurnRequest(
                        sessionId = "s-resume",
                        userText = "write the whole page",
                        history = store.messages("s-resume"),
                        persist = true,
                        clientTurnId = "job-9-r1",
                        resumeContext = resumed.resumePrompt(),
                    ),
                )
            }
            assertEquals("stop", second.finishReason)
            assertEquals(
                "first\nsecond\n",
                File(dir, "project/a.txt").readText(),
            )
            val messages = store.messages("s-resume")
            // One user row (no duplicate per resume), two
            // assistant rows (incomplete + finished).
            assertEquals(
                1,
                messages.count { it.role == MessageRole.USER },
            )
            assertEquals(
                listOf("assistant-job-9", "assistant-job-9-r1"),
                messages.filter { it.role == MessageRole.ASSISTANT }
                    .map { it.id },
            )
            // Clean finish clears the checkpoint.
            val engine = AgentEngine(
                router = scriptedRouter(
                    ConcurrentLinkedQueue(), ArrayList(),
                ),
                files = project,
                sessions = store,
                checkpointPrefs = prefs,
            )
            assertNull(engine.loadCheckpoint("s-resume"))
            assertTrue(script2.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun continuationIdHelpers() {
        assertEquals(
            "job-1-r2",
            AgentToolPolicy.continuationTurnId("job-1", 2),
        )
        assertEquals("job-1", AgentToolPolicy.baseTurnId("job-1-r2"))
        assertEquals("job-1", AgentToolPolicy.baseTurnId("job-1"))
        assertEquals(2, AgentToolPolicy.continuationAttempt("job-1-r2"))
        assertEquals(0, AgentToolPolicy.continuationAttempt("job-1"))
        assertTrue(
            AgentToolPolicy.isSameTurnFamily("job-1", "job-1-r3"),
        )
        assertTrue(
            AgentToolPolicy.isSameTurnFamily("job-1-r1", "job-1-r2"),
        )
        assertFalse(
            AgentToolPolicy.isSameTurnFamily("job-1", "job-2"),
        )
        assertEquals(
            "job-1-r3",
            AgentToolPolicy.nextContinuationTurnId(
                "job-1",
                listOf(
                    "assistant-job-1",
                    "assistant-job-1-r2",
                    "assistant-other",
                ),
            ),
        )
    }

    // ------------------------------------------------ harness

    private fun engine(
        script: ConcurrentLinkedQueue<String>,
        bodies: MutableList<String>,
        dir: File,
    ): AgentEngine = AgentEngine(
        router = scriptedRouter(script, bodies),
        files = ProjectFiles(dir),
        config = AgentEngineConfig(
            allowKeyless = false,
            taskClass = TaskClass.CHAT,
        ),
    )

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
    ): String = sseTools(listOf(Triple(id, name, argumentsJson)))

    private fun sseTools(
        calls: List<Triple<String, String, String>>,
    ): String = "data: " + Json.stringify(
        mapOf(
            "choices" to listOf(
                mapOf(
                    "delta" to mapOf(
                        "tool_calls" to calls.mapIndexed {
                                index, (id, name, argumentsJson) ->
                            mapOf(
                                "index" to index,
                                "id" to id,
                                "type" to "function",
                                "function" to mapOf(
                                    "name" to name,
                                    "arguments" to argumentsJson,
                                ),
                            )
                        },
                    ),
                    "finish_reason" to "tool_calls",
                ),
            ),
        ),
    ) + "\n\ndata: [DONE]\n\n"

    private class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as String? ?: defValue
        override fun getStringSet(
            key: String,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int =
            values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long): Long =
            values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float): Float =
            defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as Boolean? ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            override fun putString(key: String, value: String?) = apply {
                puts[key] = value
            }
            override fun putStringSet(
                key: String,
                values: MutableSet<String>?,
            ) = apply { puts[key] = values }
            override fun putInt(key: String, value: Int) = apply {
                puts[key] = value
            }
            override fun putLong(key: String, value: Long) = apply {
                puts[key] = value
            }
            override fun putFloat(key: String, value: Float) = apply {
                puts[key] = value
            }
            override fun putBoolean(key: String, value: Boolean) =
                apply { puts[key] = value }
            override fun remove(key: String) = apply {
                removals.add(key)
            }
            override fun clear() = apply {
                removals.addAll(values.keys)
            }
            override fun commit(): Boolean {
                flush()
                return true
            }
            override fun apply() = flush()
            private fun flush() {
                removals.forEach { values.remove(it) }
                values.putAll(puts)
            }
        }
    }
}
