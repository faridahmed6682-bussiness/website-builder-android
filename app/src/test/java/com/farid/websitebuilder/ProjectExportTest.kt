package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ProjectTreeException
import com.farid.websitebuilder.ui.DeployHttpResponse
import com.farid.websitebuilder.ui.DeployHttpTransport
import com.farid.websitebuilder.ui.DeployResult
import com.farid.websitebuilder.ui.ProjectDeployer
import com.farid.websitebuilder.ui.ProjectExporter
import com.farid.websitebuilder.ui.ShareRoute
import com.farid.websitebuilder.ui.formatBytes
import com.farid.websitebuilder.ui.shareRouteForSdk
import com.farid.websitebuilder.ui.zipEntryTimeMs
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ZIP export (secrets excluded by default) and deploy honesty:
 * no token/hook = NeedsSetup with zero network calls, secret content
 * and workflow files fenced, Pages flow pushes an exact tree.
 * All tokens/hooks below are obviously fake fixtures.
 */
class ProjectExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): File {
        val root = File(tmp.root, "project").apply { mkdirs() }
        fun write(rel: String, content: String) {
            val file = File(root, rel)
            file.parentFile?.mkdirs()
            file.writeText(content)
        }
        write("index.html", "<h1>shop</h1>")
        write("src/app.js", "console.log('hi')")
        write(".env", "API_KEY=do-not-share")
        write("node_modules/pkg/index.js", "dep")
        write("dist/bundle.js", "built")
        write(".git/config", "[core]")
        write(".chat-workspace-owner.json", "{}")
        return root
    }

    private class FakeTransport(
        private val handler: (method: String, url: String, body: String?) ->
            DeployHttpResponse,
    ) : DeployHttpTransport {
        val calls = ArrayList<Triple<String, String, String?>>()

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            bodyJson: String?,
        ): DeployHttpResponse {
            calls.add(Triple(method, url, bodyJson))
            return handler(method, url, bodyJson)
        }
    }

    // ------------------------------------------------------------- ZIP

    @Test
    fun `zip excludes secrets and build dirs by default`() {
        val root = project()
        val outside = File(tmp.root, "outside.txt").apply { writeText("x") }
        Files.createSymbolicLink(
            File(root, "link.txt").toPath(),
            outside.toPath(),
        )
        val dest = File(tmp.root, "out/site.zip")
        val result = ProjectExporter(root).exportZip(dest)
        assertEquals(2, result.fileCount)
        assertEquals(1, result.skippedSecretPaths) // .env
        assertEquals(1, result.skippedSymlinks)
        assertTrue(result.skippedDirs.containsAll(
            listOf("node_modules", "dist", ".git"),
        ))
        assertFalse(result.includesSecrets)
        assertTrue((result.zipBytes ?: 0) > 0)

        ZipFile(dest).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            assertEquals(listOf("index.html", "src/app.js"), names)
            val index = zip.getInputStream(zip.getEntry("index.html"))
                .readBytes().toString(Charsets.UTF_8)
            assertEquals("<h1>shop</h1>", index)
        }
    }

    @Test
    fun `zip includeSecrets is explicit opt-in and dist optional`() {
        val root = project()
        val dest = File(tmp.root, "full.zip")
        val result = ProjectExporter(root).exportZip(
            dest, includeSecrets = true, includeDist = true,
        )
        assertTrue(result.includesSecrets)
        ZipFile(dest).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertTrue(".env" in names)
            assertTrue("dist/bundle.js" in names)
            assertFalse(names.any { it.startsWith("node_modules/") })
            assertFalse(names.any { it.startsWith(".git/") })
        }
    }

    @Test
    fun `zip refuses destination inside project and empty project`() {
        val root = project()
        try {
            ProjectExporter(root).exportZip(File(root, "site.zip"))
            fail("destination inside project must be refused")
        } catch (expected: ProjectTreeException) {
            // expected
        }
        val empty = File(tmp.root, "empty").apply { mkdirs() }
        try {
            ProjectExporter(empty).exportZip(File(tmp.root, "e.zip"))
            fail("empty project must be refused")
        } catch (expected: ProjectTreeException) {
            assertTrue(expected.message!!.contains("Nothing to export"))
        }
        assertEquals(
            "My-Shop.zip",
            ProjectExporter.zipFileName("My Shop!!"),
        )
        assertEquals(
            "website-project.zip",
            ProjectExporter.zipFileName("///"),
        )
        assertTrue(zipEntryTimeMs(0L) > 0L)
        assertEquals("512 B", formatBytes(512))
        assertEquals(ShareRoute.SAVE_AS_ONLY, shareRouteForSdk(28))
        assertEquals(ShareRoute.MEDIA_STORE_DOWNLOADS, shareRouteForSdk(29))
    }

    // --------------------------------------------------- GitHub deploy

    @Test
    fun `github deploy without token is needs-setup and sends nothing`() {
        val transport = FakeTransport { _, _, _ ->
            fail("transport must not be called without a token")
            DeployHttpResponse(500, "")
        }
        val result = ProjectDeployer(
            projectRoot = project(),
            tokenProvider = { null },
            transport = transport,
        ).deployToGitHubPages(owner = "someone", repo = "site")
        assertTrue(result is DeployResult.NeedsSetup)
        assertTrue(transport.calls.isEmpty())
        assertTrue(result.message.contains("not connected"))
    }

    @Test
    fun `github pages deploy pushes exact tree and enables pages`() {
        val root = project()
        var blobCount = 0
        val transport = FakeTransport { method, url, _ ->
            when {
                method == "GET" && url.endsWith("/repos/someone/site") ->
                    DeployHttpResponse(
                        200,
                        """{"default_branch":"main","private":false}""",
                    )
                method == "GET" && url.contains("/git/ref/heads/gh-pages") ->
                    DeployHttpResponse(404, """{"message":"Not Found"}""")
                method == "POST" && url.endsWith("/git/blobs") ->
                    DeployHttpResponse(201, """{"sha":"blob${blobCount++}"}""")
                method == "POST" && url.endsWith("/git/trees") ->
                    DeployHttpResponse(201, """{"sha":"tree1"}""")
                method == "POST" && url.endsWith("/git/commits") ->
                    DeployHttpResponse(201, """{"sha":"commit1234567"}""")
                method == "POST" && url.endsWith("/git/refs") ->
                    DeployHttpResponse(201, """{"ref":"refs/heads/gh-pages"}""")
                method == "GET" && url.endsWith("/pages") ->
                    DeployHttpResponse(404, """{"message":"Not Found"}""")
                method == "POST" && url.endsWith("/pages") ->
                    DeployHttpResponse(
                        201,
                        """{"html_url":"https://someone.github.io/site/"}""",
                    )
                else -> DeployHttpResponse(500, """{"message":"unexpected $method $url"}""")
            }
        }
        val result = ProjectDeployer(
            projectRoot = root,
            tokenProvider = { "fake-token-for-tests" },
            transport = transport,
        ).deployToGitHubPages(owner = "someone", repo = "site")

        assertTrue(result.toString(), result is DeployResult.GitHubPagesDeployed)
        result as DeployResult.GitHubPagesDeployed
        assertEquals("https://someone.github.io/site/", result.url)
        assertEquals(2, result.fileCount) // index.html + src/app.js
        assertEquals(1, result.skippedSecretPaths) // .env left out
        assertTrue(result.warnings.any { it.contains("secret") })
        assertFalse(result.warnings.any { it.contains("404") })

        val bodies = transport.calls.mapNotNull { it.third }
        // The secret value never leaves the phone, in any encoding
        // the deployer uses (plain JSON / base64 blob content).
        assertFalse(bodies.any { it.contains("do-not-share") })
        assertFalse(
            bodies.any {
                it.contains(
                    java.util.Base64.getEncoder().encodeToString(
                        "API_KEY=do-not-share".toByteArray(),
                    ),
                )
            },
        )
        val treeBody = transport.calls
            .first { it.second.endsWith("/git/trees") }.third!!
        assertTrue(treeBody.contains("index.html"))
        assertTrue(treeBody.contains("src/app.js"))
        assertFalse(treeBody.contains(".env"))
        // Exact tree (no base_tree): deleted files stop publishing.
        assertFalse(treeBody.contains("base_tree"))
        val pagesBody = transport.calls
            .last { it.second.endsWith("/pages") }.third!!
        assertTrue(pagesBody.contains("gh-pages"))
    }

    @Test
    fun `github deploy fences default branch secret content and workflows`() {
        val root = project()
        val transport = FakeTransport { method, url, _ ->
            if (method == "GET" && url.endsWith("/repos/someone/site")) {
                DeployHttpResponse(
                    200, """{"default_branch":"main","private":false}""",
                )
            } else {
                DeployHttpResponse(500, """{"message":"unexpected"}""")
            }
        }
        val deployer = ProjectDeployer(
            projectRoot = root,
            tokenProvider = { "fake-token-for-tests" },
            transport = transport,
        )
        val defaultBranch = deployer.deployToGitHubPages(
            owner = "someone", repo = "site", branch = "main",
        )
        assertTrue(defaultBranch is DeployResult.Failed)
        assertTrue(defaultBranch.message.contains("default branch"))
        assertFalse(transport.calls.any { it.second.contains("/git/blobs") })

        // Secret material in a publishable file: refused pre-network.
        File(root, "src/config.js").writeText(
            "const k = \"-----BEGIN PRIVATE KEY-----\";",
        )
        val callsBefore = transport.calls.size
        val secret = deployer.deployToGitHubPages(
            owner = "someone", repo = "site",
        )
        assertTrue(secret is DeployResult.Failed)
        assertTrue(secret.message.contains("src/config.js"))
        assertEquals(callsBefore, transport.calls.size)
        File(root, "src/config.js").delete()

        // Workflow files need explicit confirmation.
        val workflow = File(root, ".github/workflows/deploy.yml")
        workflow.parentFile?.mkdirs()
        workflow.writeText("name: deploy\non: push\n")
        val fenced = deployer.deployToGitHubPages(
            owner = "someone", repo = "site",
        )
        assertTrue(fenced is DeployResult.Failed)
        assertTrue(fenced.message.contains("executable CI config"))
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `github deploy missing repo needs setup decisions`() {
        val transport = FakeTransport { method, url, _ ->
            when {
                method == "GET" && url.endsWith("/repos/someone/site") ->
                    DeployHttpResponse(404, """{"message":"Not Found"}""")
                else -> DeployHttpResponse(500, """{"message":"unexpected"}""")
            }
        }
        val deployer = ProjectDeployer(
            projectRoot = project(),
            tokenProvider = { "fake-token-for-tests" },
            transport = transport,
        )
        val noCreate = deployer.deployToGitHubPages(
            owner = "someone", repo = "site",
        )
        assertTrue(noCreate is DeployResult.NeedsSetup)
        val noPublicConfirm = deployer.deployToGitHubPages(
            owner = "someone", repo = "site",
            createRepoIfMissing = true,
        )
        assertTrue(noPublicConfirm is DeployResult.NeedsSetup)
        assertTrue(noPublicConfirm.message.contains("PUBLIC"))
        // No repo was created behind the user's back.
        assertFalse(transport.calls.any { it.second.endsWith("/user/repos") })
    }

    @Test
    fun `pages url for user site and project site`() {
        assertEquals(
            "https://someone.github.io/",
            ProjectDeployer.pagesUrl("Someone", "someone.github.io"),
        )
        assertEquals(
            "https://someone.github.io/shop/",
            ProjectDeployer.pagesUrl("Someone", "shop"),
        )
    }

    // --------------------------------------------------- Render deploy

    @Test
    fun `render hook absent or invalid sends nothing`() {
        val transport = FakeTransport { _, _, _ ->
            fail("transport must not be called")
            DeployHttpResponse(500, "")
        }
        val deployer = ProjectDeployer(
            projectRoot = project(),
            tokenProvider = { null },
            transport = transport,
        )
        val absent = deployer.triggerRenderDeployHook(null)
        assertTrue(absent is DeployResult.NeedsSetup)
        assertTrue(
            (absent as DeployResult.NeedsSetup).setupHint
                .contains("does not upload"),
        )
        val invalid = deployer.triggerRenderDeployHook(
            "https://example.com/deploy/srv-abc?key=fakehookkey",
        )
        assertTrue(invalid is DeployResult.Failed)
        assertFalse(invalid.message.contains("fakehookkey"))
        assertTrue(transport.calls.isEmpty())
        assertTrue(
            ProjectDeployer.validateRenderHookUrl(
                "https://api.render.com/deploy/srv-abc123",
            )!!.contains("missing its key"),
        )
        assertEquals(
            null,
            ProjectDeployer.validateRenderHookUrl(
                "https://api.render.com/deploy/srv-abc123?key=fake",
            ),
        )
    }

    @Test
    fun `render hook accepted is honest and never echoes the key`() {
        val hook = "https://api.render.com/deploy/srv-abc123?key=fakehookkey"
        val ok = FakeTransport { _, _, _ -> DeployHttpResponse(200, "ok") }
        val accepted = ProjectDeployer(
            projectRoot = project(),
            tokenProvider = { null },
            transport = ok,
        ).triggerRenderDeployHook(hook)
        assertTrue(accepted is DeployResult.RenderHookAccepted)
        assertTrue(accepted.message.contains("does not upload"))
        assertFalse(accepted.message.contains("fakehookkey"))
        assertEquals(1, ok.calls.size)
        assertEquals(hook, ok.calls[0].second)

        val refused = FakeTransport { _, _, _ ->
            DeployHttpResponse(403, "bad key fakehookkey")
        }
        val failed = ProjectDeployer(
            projectRoot = project(),
            tokenProvider = { null },
            transport = refused,
        ).triggerRenderDeployHook(hook)
        assertTrue(failed is DeployResult.Failed)
        assertFalse(failed.message.contains("fakehookkey"))
    }
}
