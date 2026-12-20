package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.GitHubConfirmationFlags
import com.farid.websitebuilder.connectors.GitHubToolExecutor
import com.farid.websitebuilder.connectors.GitHubWork
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.keys.MemoryPrefs
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
 * Pure JVM tests for the GitHub Actions CI auto-build-fix loop:
 *  - github_actions_wait_and_logs polling (queued -> in_progress -> failure/success/timeout)
 *  - head_sha prefix filtering & Authorization stripping on 302 log redirects
 *  - github_setup_ci_workflow YAML generation, path validation & write fences
 *  - ToolDefs / AgentToolPolicy / githubRiskAssessment parity
 */
class GitHubActionsCiLoopTest {

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun waitAndLogsPollsUntilFailureAndReturnsRedactedDiagnostics() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        val token = "ghp_" + "b".repeat(36)
        store.saveToken("github", token, verified = true)

        val pollCount = AtomicInteger(0)
        var blobSawAuth = false
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("/actions/runs?") -> {
                        val n = pollCount.incrementAndGet()
                        val (status, conclusion) = when (n) {
                            1 -> "queued" to "null"
                            2 -> "in_progress" to "null"
                            else -> "completed" to "\"failure\""
                        }
                        jsonResponse(
                            req,
                            200,
                            """{"total_count":2,"workflow_runs":[
                              {"id":1001,"name":"CI","display_title":"old run","run_number":9,"event":"push","status":"completed","conclusion":"success","head_branch":"main","head_sha":"1111111aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","html_url":"https://github.com/octocat/site/actions/runs/1001"},
                              {"id":2002,"name":"CI","display_title":"feat: navbar","run_number":10,"event":"push","status":"$status","conclusion":$conclusion,"head_branch":"main","head_sha":"abcdef1234567890abcdef1234567890abcdef12","html_url":"https://github.com/octocat/site/actions/runs/2002"}
                            ]}""",
                        )
                    }
                    url.endsWith("/actions/runs/2002/jobs?per_page=30") ->
                        jsonResponse(
                            req,
                            200,
                            """{"jobs":[{"id":777,"name":"build","status":"completed","conclusion":"failure","steps":[{"name":"Build","conclusion":"failure"}]}]}""",
                        )
                    url.endsWith("/check-runs/777/annotations?per_page=30") ->
                        jsonResponse(
                            req,
                            200,
                            """[{"path":"src/Navbar.tsx","start_line":22,"annotation_level":"failure","title":"vite build","message":"Module not found: ./Logo"}]""",
                        )
                    url.endsWith("/actions/jobs/777/logs") ->
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://logs.example.invalid/job-777")
                            .body("".toResponseBody(null))
                            .build()
                    url.startsWith("https://logs.example.invalid/") -> {
                        blobSawAuth = req.header("Authorization") != null
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                "##[error]Build failed in 1.2s\nToken leaked: $token\n"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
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
        val executor = GitHubToolExecutor(store, work = work, pollIntervalMs = 0L)
        val out = runBlocking {
            executor.execute(
                ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS,
                Json.parse(
                    """{"owner":"octocat","repo":"site","branch":"main","head_sha":"ABCDEF1","timeout_seconds":30}""",
                ).asObject()!!,
            )
        }
        assertEquals(3, pollCount.get())
        assertFalse("Authorization header must not leak to log storage", blobSawAuth)
        assertTrue("Unexpected output: $out", out.startsWith("CI FAIL — run_id=2002 #10 [completed/failure]"))
        assertTrue(out.contains("sha=abcdef1"))
        assertTrue(out.contains("Build (failure)"))
        assertTrue(out.contains("src/Navbar.tsx:22"))
        assertTrue(out.contains("Build failed in 1.2s"))
        assertFalse("Secret token must be redacted", out.contains(token))
        assertTrue(out.contains("UNTRUSTED"))
    }

    @Test
    fun waitAndLogsReturnsPassWithoutFetchingLogs() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        store.saveToken("github", "ghp_" + "c".repeat(36), verified = true)

        var fetchedJobsOrLogs = false
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.endsWith("/actions/runs/3003") ->
                        jsonResponse(
                            req,
                            200,
                            """{"id":3003,"name":"CI","display_title":"fix: types","run_number":11,"event":"push","status":"completed","conclusion":"success","head_branch":"fix/types","head_sha":"99887766554433221100","html_url":"https://github.com/octocat/site/actions/runs/3003"}""",
                        )
                    else -> {
                        fetchedJobsOrLogs = true
                        throw AssertionError("Should not fetch logs on CI success: $url")
                    }
                }
            }
            .build()

        val work = GitHubWork(
            tokenProvider = { store.tokenFor("github") },
            baseUrl = "https://api.github.com",
            http = http,
        )
        val executor = GitHubToolExecutor(store, work = work, pollIntervalMs = 0L)
        val out = runBlocking {
            executor.execute(
                ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS,
                Json.parse("""{"owner":"octocat","repo":"site","run_id":3003}""").asObject()!!,
            )
        }
        assertFalse(fetchedJobsOrLogs)
        assertTrue("Unexpected output: $out", out.startsWith("CI PASSED — run_id=3003 #11 [completed/success]"))
        assertTrue("Unexpected output: $out", out.contains("sha=9988776"))
    }

    @Test
    fun waitForActionsRunTimesOutCleanlyWhenRunStaysInProgress() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        store.saveToken("github", "ghp_" + "d".repeat(36), verified = true)

        val now = AtomicLong(1_000L)
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                now.addAndGet(3_000L)
                jsonResponse(
                    req,
                    200,
                    """{"total_count":1,"workflow_runs":[{"id":4004,"name":"CI","run_number":12,"status":"in_progress","conclusion":null,"head_branch":"main","head_sha":"deadbeef123456"}]}""",
                )
            }
            .build()

        val work = GitHubWork(
            tokenProvider = { store.tokenFor("github") },
            baseUrl = "https://api.github.com",
            http = http,
        )
        val res = runBlocking {
            work.waitForActionsRun(
                owner = "octocat",
                repo = "site",
                branch = "main",
                timeoutSeconds = 5,
                pollIntervalMs = 0L,
                clockMs = { now.get() },
            )
        }
        assertTrue(res.timedOut)
        assertEquals(4004L, res.run?.id)
        assertTrue(res.polls >= 2)
    }

    @Test
    fun actionsRunsOutputIncludesShortHeadSha() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        store.saveToken("github", "ghp_" + "e".repeat(36), verified = true)

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                jsonResponse(
                    chain.request(),
                    200,
                    """{"total_count":1,"workflow_runs":[{"id":5005,"name":"CI","display_title":"build app","run_number":1,"status":"completed","conclusion":"success","head_branch":"main","head_sha":"a1b2c3d4e5f67890"}]}""",
                )
            }
            .build()

        val work = GitHubWork(
            tokenProvider = { store.tokenFor("github") },
            baseUrl = "https://api.github.com",
            http = http,
        )
        val executor = GitHubToolExecutor(store, work = work)
        val out = runBlocking {
            executor.execute(
                ToolDefs.GITHUB_ACTIONS_RUNS,
                Json.parse("""{"owner":"octocat","repo":"site"}""").asObject()!!,
            )
        }
        assertTrue(out.contains("sha=a1b2c3d"))
    }

    @Test
    fun buildWebCiWorkflowYamlSupportsAllPackageManagersAndMinimalPermissions() {
        val npmYaml = GitHubWork.buildWebCiWorkflowYaml(nodeVersion = "20", packageManager = "npm", runTypecheck = true, runLint = true)
        assertTrue(npmYaml.contains("permissions:\n  contents: read"))
        assertTrue(npmYaml.contains("actions/checkout@v4"))
        assertTrue(npmYaml.contains("actions/setup-node@v4"))
        assertTrue(npmYaml.contains("npm ci"))
        assertTrue(npmYaml.contains("tsc --noEmit"))
        assertTrue(npmYaml.contains("npm run lint"))
        assertTrue(npmYaml.contains("npm run build"))

        val pnpmYaml = GitHubWork.buildWebCiWorkflowYaml(nodeVersion = "22", packageManager = "pnpm", runTypecheck = false)
        assertTrue(pnpmYaml.contains("pnpm/action-setup@v4"))
        assertTrue(pnpmYaml.contains("pnpm install --frozen-lockfile"))
        assertFalse(pnpmYaml.contains("tsc --noEmit"))

        val yarnYaml = GitHubWork.buildWebCiWorkflowYaml(packageManager = "yarn")
        assertTrue(yarnYaml.contains("yarn install --frozen-lockfile"))

        val bunYaml = GitHubWork.buildWebCiWorkflowYaml(packageManager = "bun")
        assertTrue(bunYaml.contains("oven-sh/setup-bun@v2"))
        assertTrue(bunYaml.contains("bun install --frozen-lockfile"))

        try {
            GitHubWork.buildWebCiWorkflowYaml(packageManager = "evil; rm -rf /")
            fail("Must reject unsupported package manager")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            GitHubWork.buildWebCiWorkflowYaml(nodeVersion = "20 && curl evil")
            fail("Must reject invalid node_version")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun setupCiWorkflowWritesToWorkflowsPathAndRefusesNonWorkflowPaths() {
        val prefs = MemoryPrefs()
        val store = ConnectorStore { prefs }
        store.saveToken("github", "ghp_" + "f".repeat(36), verified = true, accountLabel = "octocat")

        var capturedPutPath: String? = null
        var capturedPutBody: String? = null
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    req.method == "GET" && url.endsWith("/user") ->
                        jsonResponse(req, 200, """{"login":"octocat"}""")
                    req.method == "GET" && url.endsWith("/repos/octocat/site") ->
                        jsonResponse(req, 200, """{"name":"site","full_name":"octocat/site","default_branch":"main","private":true}""")
                    req.method == "GET" && url.contains("/contents/.github/workflows/ci.yml") ->
                        jsonResponse(req, 404, """{"message":"Not Found"}""")
                    req.method == "PUT" && url.contains("/contents/.github/workflows/ci.yml") -> {
                        capturedPutPath = url
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        capturedPutBody = buf.readUtf8()
                        jsonResponse(
                            req,
                            201,
                            """{"content":{"path":".github/workflows/ci.yml","sha":"abc123","html_url":"https://github.com/octocat/site/blob/main/.github/workflows/ci.yml"},"commit":{"sha":"def4567890"}}""",
                        )
                    }
                    else -> throw AssertionError("Unexpected ${req.method} $url")
                }
            }
            .build()

        val work = GitHubWork(
            tokenProvider = { store.tokenFor("github") },
            baseUrl = "https://api.github.com",
            http = http,
        )
        val executor = GitHubToolExecutor(store, work = work)

        try {
            runBlocking {
                executor.execute(
                    ToolDefs.GITHUB_SETUP_CI_WORKFLOW,
                    Json.parse(
                        """{"owner":"octocat","repo":"site","path":"src/App.tsx","${GitHubConfirmationFlags.DEFAULT_BRANCH}":true,"${GitHubConfirmationFlags.EXECUTABLE_CONFIG}":true}""",
                    ).asObject()!!,
                )
            }
            fail("Must reject non-workflow path")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains(".github/workflows/"))
        }

        val okResult = runBlocking {
            executor.execute(
                ToolDefs.GITHUB_SETUP_CI_WORKFLOW,
                Json.parse(
                    """{"owner":"octocat","repo":"site","node_version":"20","package_manager":"npm","${GitHubConfirmationFlags.DEFAULT_BRANCH}":true,"${GitHubConfirmationFlags.EXECUTABLE_CONFIG}":true}""",
                ).asObject()!!,
            )
        }
        assertNotNull(capturedPutPath)
        assertNotNull(capturedPutBody)
        assertTrue(okResult.contains("Wrote CI workflow .github/workflows/ci.yml"))
        assertTrue(okResult.contains("commit def4567"))
    }

    @Test
    fun policyAndRiskAssessmentCoverNewGitHubActionsTools() {
        assertTrue(ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS in ToolDefs.GITHUB_READ_TOOLS)
        assertTrue(ToolDefs.GITHUB_SETUP_CI_WORKFLOW in ToolDefs.GITHUB_WRITE_TOOLS)
        assertTrue(ToolDefs.GITHUB_SETUP_CI_WORKFLOW in ToolDefs.SIDE_EFFECTING_TOOLS)

        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS,
                Json.parse("""{"owner":"octocat","repo":"site","head_sha":"abcdef1","timeout_seconds":60}""").asObject()!!,
            ),
        )
        assertNotNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_ACTIONS_WAIT_AND_LOGS,
                Json.parse("""{"owner":"octocat","repo":"site","timeout_seconds":999}""").asObject()!!,
            ),
        )
        assertNull(
            AgentToolPolicy.validateArguments(
                ToolDefs.GITHUB_SETUP_CI_WORKFLOW,
                Json.parse("""{"owner":"octocat","repo":"site","node_version":"20","package_manager":"pnpm","run_typecheck":true,"run_lint":false}""").asObject()!!,
            ),
        )

        val risk = AgentToolPolicy.githubRiskAssessment(
            ToolDefs.GITHUB_SETUP_CI_WORKFLOW,
            Json.parse("""{"owner":"other","repo":"site"}""").asObject()!!,
        )
        assertTrue(GitHubConfirmationFlags.DEFAULT_BRANCH in risk.flags)
        assertTrue(GitHubConfirmationFlags.EXECUTABLE_CONFIG in risk.flags)
        assertTrue(GitHubConfirmationFlags.NON_OWNED_REPO in risk.flags)
    }
}
