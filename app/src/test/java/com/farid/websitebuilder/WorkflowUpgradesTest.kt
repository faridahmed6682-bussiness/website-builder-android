package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.BuildSeverity
import com.farid.websitebuilder.chat.BuildVerify
import com.farid.websitebuilder.chat.CodeDiff
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.GitHubException
import com.farid.websitebuilder.connectors.GitHubToolExecutor
import com.farid.websitebuilder.connectors.GitHubWork
import com.farid.websitebuilder.connectors.ServiceConnectorClient
import com.farid.websitebuilder.connectors.ServiceConnectors
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.ui.PreviewHealthReport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.toList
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

class WorkflowUpgradesTest {

    // ---- #4: CodeDiff ------------------------------------------------------

    @Test
    fun codeDiffProducesUnifiedHunksAndRedactsSecrets() {
        val before = """
            export function Header() {
              return <h1>Old Title</h1>;
            }
        """.trimIndent()
        val after = """
            export function Header() {
              const tok = "ghp_1234567890abcdef1234567890abcdef1234";
              return <h1>New Title</h1>;
            }
        """.trimIndent()

        val diff = CodeDiff.compute("src/Header.tsx", before, after)
        assertTrue(diff.addedLines >= 2)
        assertTrue(diff.removedLines >= 1)
        assertTrue(diff.unified.contains("--- a/src/Header.tsx"))
        assertTrue(diff.unified.contains("+++ b/src/Header.tsx"))
        assertTrue(diff.unified.contains("+  return <h1>New Title</h1>;"))
        assertTrue(diff.unified.contains("-  return <h1>Old Title</h1>;"))
        assertFalse(diff.unified.contains("ghp_1234567890"))
    }

    @Test
    fun codeDiffSkipsSecretPathsAndIdenticalContent() {
        val secretDiff = CodeDiff.compute(".env", "A=1", "A=2")
        assertEquals("", secretDiff.unified)
        assertEquals(0, secretDiff.addedLines)

        val sameDiff = CodeDiff.compute("src/App.tsx", "const a = 1;", "const a = 1;")
        assertEquals("", sameDiff.unified)

        val binaryDiff = CodeDiff.compute("img.png", "\u0000abc", "\u0000def")
        assertTrue(binaryDiff.unified.contains("binary or large file"))
    }

    // ---- #3: PreviewHealth + Multimodal vision fallback --------------------

    @Test
    fun previewHealthParsesProbeAndBuildsRedactedFixPrompt() {
        val jsResult = Json.stringify(
            """{"rootEmpty":true,"visibleTextLen":0,"brokenImages":["/hero.png"],"overflowX":true,"errorOverlayText":"ReferenceError: Foo is not defined (token: ghp_123456789012345678901234567890123456)"}""",
        )
        val report = PreviewHealthReport.parseProbeResult(
            jsResult,
            consoleErrors = listOf("Uncaught TypeError: Cannot read properties of undefined"),
        )
        assertTrue(report.hasIssues)
        assertTrue(report.rootEmpty)
        assertEquals(0, report.visibleTextLen)
        assertEquals(listOf("/hero.png"), report.brokenImages)
        assertTrue(report.overflowX)

        val banner = report.shortBannerText()
        assertTrue(banner.contains("runtime error"))
        assertTrue(banner.contains("Blank"))
        assertTrue(banner.contains("broken image"))
        assertTrue(banner.contains("Horizontal overflow"))

        val prompt = report.buildFixPrompt(hasScreenshot = true)
        assertTrue(prompt.contains("screenshot attached"))
        assertTrue(prompt.contains("[UNTRUSTED PREVIEW DOM DIAGNOSTICS]"))
        assertTrue(prompt.contains("[UNTRUSTED PREVIEW CONSOLE ERRORS]"))
        assertFalse(prompt.contains("ghp_1234567890"))
    }

    @Test
    fun openAiClientEncodesMultimodalAndRouterFallsBackToTextOnImageRejection() {
        val capturedBodies = mutableListOf<String>()
        var attempt = 0
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val buf = Buffer()
                chain.request().body?.writeTo(buf)
                capturedBodies.add(buf.readUtf8())
                attempt++
                if (attempt == 1) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body(
                            """{"error":{"message":"image_url content is not supported by this model"}}"""
                                .toResponseBody("application/json".toMediaType()),
                        )
                        .build()
                } else {
                    val sse = "data: " + Json.stringify(
                        mapOf(
                            "choices" to listOf(
                                mapOf(
                                    "delta" to mapOf("content" to "Fixed it!"),
                                    "finish_reason" to "stop",
                                ),
                            ),
                        ),
                    ) + "\n\ndata: [DONE]\n\n"
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }
            }
            .build()

        assertTrue(
            ApiException(
                providerId = Providers.GROQ.id,
                model = "llama-3.3-70b-versatile",
                httpStatus = 400,
                body = "image_url not supported",
            ).mentionsImage,
        )

        val router = Router(
            keySource = KeySource { id ->
                if (id == Providers.GEMINI.id) listOf(KeyEntry(id, "fake-key")) else emptyList()
            },
            clientFor = { p -> OpenAiCompatClient(p, http, http) },
        )
        val routed = runBlocking {
            router.chat(
                task = TaskClass.CHAT,
                messages = listOf(
                    ChatMessage.user("Fix layout", listOf("data:image/jpeg;base64,AAAA")),
                ),
                allowKeyless = false,
            )
        }
        assertEquals(2, capturedBodies.size)
        assertTrue(capturedBodies[0].contains("image_url"))
        assertTrue(capturedBodies[0].contains("data:image/jpeg;base64,AAAA"))
        assertFalse(capturedBodies[1].contains("image_url"))
        assertEquals("Fixed it!", routed.result.content)
    }

    // ---- #2: BuildVerify compiler-grade static checks ----------------------

    @Test
    fun buildVerifyDetectsTsxInTsDuplicateDeclsAndReactVersionSkew() {
        val broken = mapOf(
            "package.json" to """{"name":"app","dependencies":{"react":"^18.3.1","react-dom":"^19.0.0"},"scripts":{"build":"vite build"}}""",
            "index.html" to """<!DOCTYPE html><html><body><div id="root"></div><script type="module" src="/src/main.tsx"></script></body></html>""",
            "src/main.tsx" to """import React from "react"; import { createRoot } from "react-dom/client"; import { App } from "./App"; createRoot(document.getElementById("root")!).render(<App />);""",
            "src/App.tsx" to """export function App() { return <div>Hi</div>; }""",
            "src/utils.ts" to """
                export const x = 1;
                export const x = 2;
                export function Card() {
                  return <div className="box">JSX inside .ts</div>;
                }
            """.trimIndent(),
        )
        val report = BuildVerify.verify(broken)
        val errorCodes = report.errors.map { it.code }.toSet()
        assertTrue("Expected REACT_VERSION_MISMATCH in $errorCodes", "REACT_VERSION_MISMATCH" in errorCodes)
        assertTrue("Expected TSX_IN_TS_FILE in $errorCodes", "TSX_IN_TS_FILE" in errorCodes)
        assertTrue("Expected DUPLICATE_DECLARATION in $errorCodes", "DUPLICATE_DECLARATION" in errorCodes)
    }

    @Test
    fun buildVerifyAllowsValidTypeScriptOverloadsCompanionTypesAndGenerics() {
        val valid = mapOf(
            "package.json" to """{"name":"app","dependencies":{"react":"^19.0.0","react-dom":"^19.0.0"},"scripts":{"build":"vite build"}}""",
            "index.html" to """<!DOCTYPE html><html><body><div id="root"></div><script type="module" src="/src/main.tsx"></script></body></html>""",
            "src/main.tsx" to """import React from "react"; import { createRoot } from "react-dom/client"; import { App } from "./App"; createRoot(document.getElementById("root")!).render(<App />);""",
            "src/App.tsx" to """import { formatVal } from "./helpers"; export function App() { return <div>{formatVal("ok")}</div>; }""",
            "src/helpers.ts" to """
                export type Status = "idle" | "done";
                export const Status = { IDLE: "idle" } as const;
                export function identity<T>(x: T): T { return x; }
                export function formatVal(v: string): string;
                export function formatVal(v: number): string;
                export function formatVal(v: string | number): string {
                  const arr = <Array<string>>[];
                  return String(v) + arr.length;
                }
            """.trimIndent(),
        )
        val report = BuildVerify.verify(valid)
        val codes = report.findings.filter { it.severity == BuildSeverity.ERROR }.map { it.code }
        assertTrue("Unexpected errors on valid TS: ${report.errors}", codes.isEmpty())
    }

    // ---- #5: github_actions_logs & redirect header stripping ---------------

    @Test
    fun githubActionsLogsStripsAuthOnRedirectAndRedactsSecrets() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        val token = "ghp_" + "a".repeat(36)
        store.saveToken("github", token, verified = true)

        var apiAuthSawBearer = false
        var blobSawAuthHeader = false
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.endsWith("/actions/runs/9876543210/jobs?per_page=30") -> {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"jobs":[{"id":555,"name":"build","status":"completed","conclusion":"failure","steps":[{"name":"Typecheck","conclusion":"failure"}]}]}"""
                                    .toResponseBody("application/json".toMediaType()),
                            )
                            .build()
                    }
                    url.endsWith("/check-runs/555/annotations?per_page=30") -> {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """[{"path":"src/App.tsx","start_line":14,"annotation_level":"failure","title":"tsc","message":"Property 'foo' does not exist"}]"""
                                    .toResponseBody("application/json".toMediaType()),
                            )
                            .build()
                    }
                    url.endsWith("/actions/jobs/555/logs") -> {
                        apiAuthSawBearer = req.header("Authorization") == "Bearer $token"
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://logs.example.invalid/job-555?sig=ok")
                            .body("".toResponseBody(null))
                            .build()
                    }
                    url.startsWith("https://logs.example.invalid/") -> {
                        blobSawAuthHeader = req.header("Authorization") != null
                        val logText = "\u001B[31m##[error]src/App.tsx(14,5): error TS2339: Property 'foo' does not exist\u001B[0m\n" +
                            "Leaked token: $token\n"
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(logText.toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected URL: $url")
                }
            }
            .build()

        val work = GitHubWork(
            tokenProvider = { store.tokenFor("github") },
            baseUrl = "https://api.github.com",
            http = http,
        )
        val executor = GitHubToolExecutor(store, work = work)
        val output = runBlocking {
            executor.execute(
                ToolDefs.GITHUB_ACTIONS_LOGS,
                Json.parse(
                    """{"owner":"octocat","repo":"site","run_id":9876543210}""",
                ).asObject()!!,
            )
        }
        assertTrue("Expected Authorization sent to GitHub API", apiAuthSawBearer)
        assertFalse("Authorization header MUST NOT be forwarded to 302 log storage host", blobSawAuthHeader)
        assertTrue(output.contains("job_id=555"))
        assertTrue(output.contains("Typecheck (failure)"))
        assertTrue(output.contains("src/App.tsx:14"))
        assertTrue(output.contains("error TS2339"))
        assertFalse("GitHub token must be redacted in log output", output.contains(token))
        assertTrue(output.contains("UNTRUSTED"))

        // Reject unsafe http:// or private redirects from https://api.github.com
        try {
            GitHubWork.validateLogRedirectUrl("http://127.0.0.1:8080/logs", "https://api.github.com")
            fail("Must block loopback http redirect")
        } catch (_: GitHubException) {
            // expected
        }
    }

    // ---- #5: Render / Vercel / Netlify deploy log tools & validation -------

    @Test
    fun serviceDeployLogToolsParseRedactAndValidate() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        val token = "svc_" + "z".repeat(28)
        for (id in listOf("render", "vercel", "netlify")) {
            store.saveToken(id, token, verified = true)
        }

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val u = req.url.toString()
                val jsonBody = when {
                    u.startsWith("https://api.render.com/v1/services/srv-1/deploys") ->
                        """[{"deploy":{"id":"dep-r1","status":"build_failed","commit":{"message":"fix build"}}}]"""
                    u.startsWith("https://api.render.com/v1/logs") ->
                        """{"logs":[{"timestamp":"2026-12-15T10:00:00Z","message":"Error: missing module $token"}]}"""
                    u.startsWith("https://api.vercel.com/v6/deployments") ->
                        """{"deployments":[{"uid":"dpl_123","readyState":"ERROR","url":"site.vercel.app"}]}"""
                    u.startsWith("https://api.vercel.com/v3/deployments/dpl_123/events") ->
                        """[{"type":"stderr","payload":{"text":"Build failed: TS2304"}}]"""
                    u.startsWith("https://api.netlify.com/api/v1/sites/site_9/deploys") ->
                        """[{"id":"dep_n9"}]"""
                    u.startsWith("https://api.netlify.com/api/v1/deploys/dep_n9") ->
                        """{"id":"dep_n9","state":"error","branch":"main","error_message":"Command failed with exit code 1","summary":{"messages":[{"title":"Build failed","description":"npm run build failed"}]}}"""
                    else -> throw AssertionError("Unexpected service URL: $u")
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(jsonBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = ServiceConnectorClient(store, http)
        runBlocking {
            val renderOut = client.fetchLogs("render", Json.parse("""{"service_id":"srv-1"}""").asObject()!!)
            assertTrue(renderOut.contains("dep-r1 [build_failed]"))
            assertTrue(renderOut.contains("missing module"))
            assertTrue(renderOut.contains("[UNTRUSTED render CONTENT"))

            val vercelOut = client.fetchLogs("vercel", Json.parse("""{"project_id":"prj_1"}""").asObject()!!)
            assertTrue(vercelOut.contains("dpl_123 [ERROR]"))
            assertTrue(vercelOut.contains("Build failed: TS2304"))
            assertTrue(vercelOut.contains("[UNTRUSTED vercel CONTENT"))

            val netlifyOut = client.fetchLogs("netlify", Json.parse("""{"site_id":"site_9"}""").asObject()!!)
            assertTrue(netlifyOut.contains("dep_n9 [error]"))
            assertTrue(netlifyOut.contains("npm run build failed"))
            assertTrue(netlifyOut.contains("[UNTRUSTED netlify CONTENT"))
        }

        // Strict resource ID rejection (prevents path traversal)
        try {
            runBlocking {
                client.fetchLogs("render", Json.parse("""{"service_id":"../admin"}""").asObject()!!)
            }
            fail("Must reject path traversal service_id")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // ARG_KEYS <-> ServiceConnectors schemas parity
        for (def in ServiceConnectors.toolDefs(ServiceConnectors.IDS)) {
            val props = Json.parse(def.parametersJson).asObject()!!["properties"]?.asObject()!!.keys
            assertEquals(def.name, ToolDefs.ARG_KEYS[def.name], props)
        }

        // Policy checks 64-bit run_id and netlify identifiers
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_ACTIONS_LOGS,
                Json.parse("""{"owner":"a","repo":"b","run_id":9876543210}""").asObject()!!,
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.NETLIFY_DEPLOY_LOGS,
                Json.parse("""{"limit":10}""").asObject()!!,
            ),
        )
    }

    // ---- #4: AgentEngine turn auto-checkpoint & tool diff population -------

    @Test
    fun agentEngineCreatesAutoCheckpointAndAttachesDiffOnFileMutations() {
        val script = ConcurrentLinkedQueue<String>()
        val sseWrite = "data: " + Json.stringify(
            mapOf(
                "choices" to listOf(
                    mapOf(
                        "delta" to mapOf(
                            "tool_calls" to listOf(
                                mapOf(
                                    "index" to 0,
                                    "id" to "c1",
                                    "type" to "function",
                                    "function" to mapOf(
                                        "name" to "edit_file",
                                        "arguments" to Json.stringify(
                                            mapOf(
                                                "path" to "index.html",
                                                "old_text" to "<h1>Before</h1>",
                                                "new_text" to "<h1>After</h1>",
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                        "finish_reason" to "tool_calls",
                    ),
                ),
            ),
        ) + "\n\ndata: [DONE]\n\n"
        val sseDone = "data: " + Json.stringify(
            mapOf(
                "choices" to listOf(
                    mapOf(
                        "delta" to mapOf("content" to "Updated heading."),
                        "finish_reason" to "stop",
                    ),
                ),
            ),
        ) + "\n\ndata: [DONE]\n\n"
        script.add(sseWrite)
        script.add(sseDone)

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val next = script.poll()!!
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(next.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()
        val router = Router(
            keySource = KeySource { id ->
                if (id == Providers.GEMINI.id) listOf(KeyEntry(id, "fake-key")) else emptyList()
            },
            clientFor = { p -> OpenAiCompatClient(p, http, http) },
        )

        val dir = Files.createTempDirectory("cp-engine-test").toFile()
        val versionsDir = Files.createTempDirectory("cp-versions-test").toFile()
        try {
            File(dir, "index.html").writeText(
                "<!DOCTYPE html><html><head><title>App</title></head><body><h1>Before</h1></body></html>",
            )
            val versions = ProjectVersions(dir, versionsDir)
            val engine = AgentEngine(
                router = router,
                files = ProjectFiles(dir),
                currentOwnerHash = { "owner" },
                config = AgentEngineConfig(allowKeyless = false),
                projectVersions = { versions },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-cp",
                        userText = "Change heading to After",
                        persist = false,
                    ),
                )
            }
            val cpId = result.checkpointId
            assertNotNull("Expected turn auto-checkpoint ID", cpId)
            assertTrue("Manual versions.list() must stay empty", versions.list().isEmpty())
            assertTrue(File(dir, "index.html").readText().contains("<h1>After</h1>"))

            val editCall = result.toolCalls.first { it.name == "edit_file" }
            val resultObj = Json.parse(editCall.resultJson!!).asObject()!!
            val diffText = resultObj["diff"]?.asStringOrNull().orEmpty()
            assertTrue(diffText.contains("-<!DOCTYPE html>") || diffText.contains("-"))
            assertTrue(diffText.contains("<h1>Before</h1>"))
            assertTrue(diffText.contains("<h1>After</h1>"))

            // 1-Tap Undo restores pre-turn content AND creates a backup in versions.list()
            versions.restore(cpId!!, backupCurrent = true)
            assertTrue(File(dir, "index.html").readText().contains("<h1>Before</h1>"))
            assertEquals(1, versions.list().size)
        } finally {
            dir.deleteRecursively()
            versionsDir.deleteRecursively()
        }
    }
}
