package com.farid.websitebuilder

import com.farid.websitebuilder.agents.AgentRole
import com.farid.websitebuilder.agents.isToolAllowed
import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.MemoryToolExecutor
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.chat.MemoryTools
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.ReminderEntry
import com.farid.websitebuilder.chat.ReminderScheduler
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.connectors.ConnectorDef
import com.farid.websitebuilder.connectors.GoogleTools
import com.farid.websitebuilder.connectors.ServiceConnectors
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Json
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
 * Audit B3 wiring: ExtraBuildTools + MemoryTools +
 * ProjectVersions save/list folded into ToolDefs/AgentEngine
 * (advertised == dispatchable, mode-gated), subagent scope, and
 * the owner order — no confirmation cards except
 * delete/destructive.
 */
class ExtraMemoryVersionWiringTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    private fun allowed(
        mode: AgentMode,
        memory: Boolean = true,
        versions: Boolean = true,
    ): Set<String> = ToolDefs.allowedNames(
        mode,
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
        includeMemoryTools = memory,
        includeVersionTools = versions,
    )

    @Test
    fun modeGatingAndAdvertisedEqualsAllowed() {
        val coder = allowed(AgentMode.CODER)
        assertTrue(ToolDefs.EXTRA_BUILD_TOOLS.all { it in coder })
        assertTrue(ToolDefs.MEMORY_TOOLS.all { it in coder })
        assertTrue(ToolDefs.VERSION_TOOLS.all { it in coder })
        assertEquals(ToolDefs.ALL_TOOL_NAMES, coder)

        val general = allowed(AgentMode.GENERAL)
        // Slice B: GENERAL is a full agent, identical to CODER.
        assertEquals(coder, general)
        assertTrue(ToolDefs.EXTRA_BUILD_TOOLS.all { it in general })
        assertTrue(ToolDefs.MEMORY_TOOLS.all { it in general })
        assertTrue(ToolDefs.VERSION_TOOLS.all { it in general })

        val image = allowed(AgentMode.IMAGE)
        assertTrue(ExtraBuildTools.GENERATE_IMAGE in image)
        assertTrue(image.none { it in ToolDefs.MEMORY_TOOLS })
        assertTrue(image.none { it in ToolDefs.VERSION_TOOLS })
        assertFalse(ExtraBuildTools.MOVE_FILE in image)

        val search = allowed(AgentMode.SEARCH)
        assertEquals(
            setOf(ExtraBuildTools.PLAN),
            search intersect ToolDefs.EXTRA_BUILD_TOOLS,
        )
        assertTrue(search.none { it in ToolDefs.MEMORY_TOOLS })
        assertTrue(search.none { it in ToolDefs.VERSION_TOOLS })

        // Unwired executors are never advertised.
        val bare = allowed(
            AgentMode.CODER, memory = false, versions = false,
        )
        assertTrue(bare.none { it in ToolDefs.MEMORY_TOOLS })
        assertTrue(bare.none { it in ToolDefs.VERSION_TOOLS })
        assertTrue(ToolDefs.EXTRA_BUILD_TOOLS.all { it in bare })

        // Schemas on the wire == allowed names, no duplicates.
        // allowed() wires every Google tool name, so all() must
        // receive the matching Google schemas exactly as the
        // engine does (googleToolNames derived from the defs);
        // without them CODER/GENERAL advertised gmail/calendar/
        // drive names with no schema on the wire.
        val googleDefs = GoogleTools.toolDefs(ConnectorDef.GOOGLE_IDS) +
            ServiceConnectors.toolDefs(ServiceConnectors.IDS)
        assertEquals(
            ToolDefs.GOOGLE_TOOLS,
            googleDefs.map { it.name }.toSet(),
        )
        for (mode in AgentMode.entries) {
            val names = allowed(mode)
            val defs = ToolDefs.all(
                includeBrowser = true,
                includeDelegate = true,
                includeWebSearch = true,
                includeGitHub = true,
                includeAskQuestion = true,
                allowedNames = names,
                googleTools = googleDefs,
                // Matching allowed(): connected WhatsApp schemas
                // on the wire exactly when the names are allowed.
                includeWhatsApp = true,
                includeDeploySite = true,
                includeSkills = true,
                includeMemoryTools = true,
                includeVersionTools = true,
            ).map { it.name }
            assertEquals(mode.name, names, defs.toSet())
            assertEquals(mode.name, defs.size, defs.distinct().size)
        }
        // Default all() advertises extra tools (engine dispatch
        // is unconditional) but not memory/version schemas.
        val defaults = ToolDefs.all().map { it.name }.toSet()
        assertTrue(ToolDefs.EXTRA_BUILD_TOOLS.all { it in defaults })
        assertTrue(defaults.none { it in ToolDefs.MEMORY_TOOLS })
        assertTrue(defaults.none { it in ToolDefs.VERSION_TOOLS })
    }

    @Test
    fun argKeysMatchSchemas() {
        val defs = ExtraBuildTools.toolDefs() + MemoryTools.toolDefs() +
            ToolDefs.versionTools()
        assertEquals(
            ToolDefs.EXTRA_BUILD_TOOLS + ToolDefs.MEMORY_TOOLS +
                ToolDefs.VERSION_TOOLS,
            defs.map { it.name }.toSet(),
        )
        for (def in defs) {
            val schema = Json.parse(def.parametersJson).asObject()!!
            val properties = schema["properties"]?.asObject()!!
            assertEquals(
                def.name,
                ToolDefs.ARG_KEYS[def.name],
                properties.keys,
            )
        }
        // Every advertised name has an ARG_KEYS entry (validation
        // never calls a wired tool unknown).
        assertEquals(
            ToolDefs.ALL_TOOL_NAMES,
            ToolDefs.ARG_KEYS.keys,
        )
    }

    @Test
    fun noCardsExceptDeleteDestructive() {
        // Worst case: the overwrite destination exists.
        fun confirm(name: String, json: String): Boolean =
            ToolDefs.requiresConfirmation(
                name, args(json), writeTargetExists = true,
            )

        // Build writes: no card, incl. build config + delegate.
        assertFalse(confirm(
            ToolDefs.WRITE_FILE,
            """{"path":"package.json","content":"{}"}""",
        ))
        assertFalse(confirm(
            ToolDefs.WRITE_FILE,
            """{"path":"vite.config.ts","content":"x"}""",
        ))
        assertFalse(confirm(
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"src/App.tsx","replacements":[]}""",
        ))
        assertFalse(confirm(
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"a.txt","destination_path":"b.txt"}""",
        ))
        assertFalse(confirm(ToolDefs.DELEGATE_SLICES, "{}"))
        assertFalse(confirm(ExtraBuildTools.PLAN, """{"steps":["a"]}"""))
        assertFalse(confirm(ExtraBuildTools.ANALYZE_PROJECT, "{}"))
        assertFalse(confirm(
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"a red shop"}""",
        ))
        for (name in ToolDefs.MEMORY_TOOLS + ToolDefs.VERSION_TOOLS) {
            // cancel_reminder is the one memory delete-type tool.
            if (name == MemoryTools.CANCEL_REMINDER) {
                assertTrue(name, confirm(name, "{}"))
            } else {
                assertFalse(name, confirm(name, "{}"))
            }
        }

        // Delete/destructive: card stays. Secret/external: no card.
        assertTrue(confirm(
            ExtraBuildTools.DELETE_DIR, """{"path":"old"}""",
        ))
        assertTrue(confirm(
            ToolDefs.DELETE_FILE, """{"path":"a.txt"}""",
        ))
        assertFalse(confirm(
            ExtraBuildTools.MULTI_REPLACE, """{"path":".env"}""",
        ))
        assertFalse(confirm(
            ToolDefs.WRITE_FILE,
            """{"path":".github/workflows/ci.yml","content":"x"}""",
        ))
        assertTrue(confirm(
            ExtraBuildTools.MOVE_FILE,
            """{"source_path":"a.txt","destination_path":"b.txt",""" +
                """"overwrite":true}""",
        ))
        assertFalse(confirm(
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"x","overwrite":true}""",
        ))
        assertFalse(confirm(
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"x","path":"package.json"}""",
        ))
        // Long image prompt after a private read: no card.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"${"p".repeat(200)}"}"""),
                privateDataRead = true,
            ),
        )
        assertEquals(
            200,
            ToolDefs.outboundChars(
                ExtraBuildTools.GENERATE_IMAGE,
                args("""{"prompt":"${"p".repeat(200)}"}"""),
            ),
        )

        // Policy sets folded in.
        assertTrue(
            ExtraBuildTools.MULTI_REPLACE in
                ToolDefs.SIDE_EFFECTING_TOOLS,
        )
        assertTrue(
            MemoryTools.SAVE_MEMORY in ToolDefs.SIDE_EFFECTING_TOOLS,
        )
        assertTrue(
            ToolDefs.SAVE_VERSION_SNAPSHOT in
                ToolDefs.SIDE_EFFECTING_TOOLS,
        )
        assertTrue(
            ExtraBuildTools.ANALYZE_PROJECT in
                ToolDefs.PRIVATE_READ_TOOLS,
        )
        assertTrue(
            MemoryTools.READ_MEMORY in ToolDefs.PRIVATE_READ_TOOLS,
        )
        assertTrue(
            ToolDefs.LIST_VERSIONS in ToolDefs.PRIVATE_READ_TOOLS,
        )
    }

    @Test
    fun validationCoversNewTools() {
        fun valid(name: String, json: String) =
            AgentToolPolicy.validateArguments(name, args(json))

        assertNull(valid(
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"a.txt","replacements":""" +
                """[{"old_text":"a","new_text":"b"}]}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"a.txt","replacements":[{"old_text":"a"}]}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.MULTI_REPLACE,
            """{"path":"a.txt","replacements":""" +
                """[{"old_text":"a","new_text":"b","bogus":1}]}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.READ_MULTIPLE_FILES,
            """{"paths":[]}""",
        ))
        assertNull(valid(
            ExtraBuildTools.READ_MULTIPLE_FILES,
            """{"paths":["a.txt","b.txt"]}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.PLAN, """{"steps":[]}""",
        ))
        assertNull(valid(
            ExtraBuildTools.PLAN, """{"steps":["one"]}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"x","aspect_ratio":"2:1"}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.GENERATE_IMAGE,
            """{"prompt":"x","width":10}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.MOVE_FILE, """{"source_path":"a.txt"}""",
        ))
        assertNotNull(valid(
            ExtraBuildTools.DELETE_DIR, "{}",
        ))
        assertNull(valid(
            MemoryTools.SAVE_MEMORY, """{"text":"likes tea"}""",
        ))
        assertNotNull(valid(MemoryTools.SAVE_MEMORY, "{}"))
        assertNotNull(valid(
            MemoryTools.READ_MEMORY, """{"limit":999}""",
        ))
        assertNotNull(valid(
            MemoryTools.LIST_GOALS, """{"status":"bogus"}""",
        ))
        assertNull(valid(
            MemoryTools.SAVE_GOAL,
            """{"title":"Shop","status":"active"}""",
        ))
        assertNotNull(valid(
            MemoryTools.REMIND,
            """{"text":"call","delay_minutes":"soon"}""",
        ))
        assertNull(valid(
            ToolDefs.SAVE_VERSION_SNAPSHOT, """{"label":"v1"}""",
        ))
        assertNotNull(valid(
            ToolDefs.LIST_VERSIONS, """{"label":"v1"}""",
        ))
    }

    @Test
    fun subagentScopeForExtraTools() {
        assertTrue(isToolAllowed(
            AgentRole.RESEARCH, ExtraBuildTools.ANALYZE_PROJECT,
        ))
        assertTrue(isToolAllowed(
            AgentRole.RESEARCH, ExtraBuildTools.READ_MULTIPLE_FILES,
        ))
        assertTrue(isToolAllowed(
            AgentRole.CODER, ExtraBuildTools.MULTI_REPLACE,
        ))
        assertTrue(isToolAllowed(
            AgentRole.TESTER, ExtraBuildTools.ANALYZE_PROJECT,
        ))
        assertTrue(isToolAllowed(
            AgentRole.REVIEWER, ExtraBuildTools.PLAN,
        ))
        for (role in AgentRole.entries) {
            for (name in listOf(
                ExtraBuildTools.DELETE_DIR,
                ExtraBuildTools.MOVE_FILE,
                ExtraBuildTools.GENERATE_IMAGE,
                MemoryTools.SAVE_MEMORY,
                MemoryTools.READ_MEMORY,
                MemoryTools.REMIND,
                ToolDefs.SAVE_VERSION_SNAPSHOT,
                ToolDefs.LIST_VERSIONS,
            )) {
                assertFalse(
                    "${role.id}/$name",
                    isToolAllowed(role, name),
                )
            }
        }
        // Planner stays tool-free (one-round text plan).
        assertTrue(AgentRole.PLANNER.toolAllowlist.isEmpty())
        assertFalse(isToolAllowed(
            AgentRole.CODER, ExtraBuildTools.ANALYZE_PROJECT,
        ))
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
    fun engineDispatchesExtraMemoryVersionWithoutCards() {
        val script = ConcurrentLinkedQueue<String>()
        script.add(sseTool(
            "c1", "plan",
            """{"title":"Shop","steps":["scaffold","build"]}""",
        ))
        script.add(sseTool(
            "c2", "write_file",
            """{"path":"package.json","content":"{\"name\":\"shop\"}"}""",
        ))
        script.add(sseTool(
            "c3", "multi_replace",
            """{"path":"package.json","replacements":""" +
                """[{"old_text":"shop","new_text":"munsi"}]}""",
        ))
        script.add(sseTool(
            "c4", "analyze_project", "{}",
        ))
        script.add(sseTool(
            "c5", "save_memory",
            """{"text":"Owner prefers Bengali replies"}""",
        ))
        script.add(sseTool(
            "c6", "save_version_snapshot",
            """{"label":"before redesign"}""",
        ))
        script.add(sseTool("c7", "list_versions", "{}"))
        script.add(sseTool(
            "c8", "move_file",
            """{"source_path":"package.json",""" +
                """"destination_path":"pkg.json"}""",
        ))
        // Delete still cards: no confirmer wired, so it is
        // denied honestly and the folder survives.
        script.add(sseTool(
            "c9", "delete_dir", """{"path":"keep"}""",
        ))
        script.add(sseText("done"))
        // Slice B auto-verify: package.json was written/moved
        // since the last verify and there is no index.html, so
        // finishing triggers verify_build FAIL + a repair round.
        // The repair write adds the missing page, then the
        // re-check passes and the turn finishes.
        script.add(sseTool(
            "c10", "write_file",
            Json.stringify(
                mapOf(
                    "path" to "index.html",
                    "content" to "<!DOCTYPE html><html><head>" +
                        "<title>Shop</title></head><body>" +
                        "<h1>Shop</h1></body></html>",
                ),
            ),
        ))
        script.add(sseText("done"))
        val bodies = mutableListOf<String>()
        val dir = Files.createTempDirectory("b3-wiring-test").toFile()
        val memoryDir =
            Files.createTempDirectory("b3-memory-test").toFile()
        try {
            File(dir, "keep").mkdirs()
            File(dir, "keep/a.txt").writeText("keep me")
            val versions = ProjectVersions(
                projectRoot = dir,
                versionsRoot = File(dir.parentFile, dir.name + "-versions"),
            )
            val memory = MemoryToolExecutor(
                currentOwnerHash = { "owner-a-hash" },
                store = MemoryToolStore(
                    dir = memoryDir,
                    currentOwnerHash = { "owner-a-hash" },
                ),
                scheduler = object : ReminderScheduler {
                    override fun schedule(reminder: ReminderEntry) = Unit
                    override fun cancel(reminderId: String) = Unit
                },
            )
            val engine = AgentEngine(
                router = scriptedRouter(script, bodies),
                files = ProjectFiles(dir),
                currentOwnerHash = { "owner-a-hash" },
                config = AgentEngineConfig(allowKeyless = false),
                memoryTools = memory,
                projectVersions = { versions },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-b3",
                        userText = "Build a shop website",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
            // Advertised on the wire.
            for (name in listOf(
                "analyze_project", "multi_replace", "plan",
                "save_memory", "save_version_snapshot",
                "list_versions", "delete_dir", "generate_image",
            )) {
                assertTrue(name, bodies.first().contains(name))
            }
            val calls = result.toolCalls
            // 9 model calls + auto verify FAIL + repair write +
            // auto verify PASS (Slice B).
            assertEquals(12, calls.size)
            assertEquals("verify_build", calls[9].name)
            assertTrue(
                calls[9].resultJson.orEmpty()
                    .contains("verify_build: FAIL"),
            )
            assertEquals("verify_build", calls[11].name)
            assertTrue(
                calls[11].resultJson.orEmpty()
                    .contains("verify_build: PASS"),
            )
            // No card spent on build writes: all ran (no
            // confirmer is wired at all in this engine).
            for (call in calls.take(8)) {
                assertEquals(
                    call.name,
                    ToolCallStatus.SUCCEEDED,
                    call.status,
                )
            }
            assertTrue(
                File(dir, "pkg.json").readText().contains("munsi"),
            )
            assertEquals(1, versions.list().size)
            assertEquals(
                "before redesign",
                versions.list().first().label,
            )
            assertTrue(
                calls[6].resultJson.orEmpty()
                    .contains("before redesign"),
            )
            // Delete denied without approval; folder intact.
            assertEquals(
                ToolCallStatus.CANCELLED,
                calls[8].status,
            )
            assertTrue(File(dir, "keep/a.txt").exists())
            // Replacement payload stubbed in stored arguments.
            assertFalse(
                calls[2].argumentsJson.contains("munsi"),
            )
        } finally {
            dir.deleteRecursively()
            File(dir.parentFile, dir.name + "-versions")
                .deleteRecursively()
            memoryDir.deleteRecursively()
        }
    }
}
