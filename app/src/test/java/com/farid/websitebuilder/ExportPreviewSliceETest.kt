package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ProjectTreeException
import com.farid.websitebuilder.ui.DeployHttpResponse
import com.farid.websitebuilder.ui.DeployHttpTransport
import com.farid.websitebuilder.ui.DeployResult
import com.farid.websitebuilder.ui.PreviewConsoleLog
import com.farid.websitebuilder.ui.PreviewFilesJsonCollector
import com.farid.websitebuilder.ui.PreviewReactPolicy
import com.farid.websitebuilder.ui.ProjectDeployer
import com.farid.websitebuilder.ui.ProjectShare
import com.farid.websitebuilder.ui.secretMaterialInBytes
import com.farid.websitebuilder.ui.secretMaterialInStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Slice E audit fixes: deploy secret scan (all sizes, streaming,
 * raw/undecodable, exact uploaded bytes), SAF ZIP temp-first,
 * files.json bounded/revalidated reads + global walk cap, and
 * console downgrade exact-host-shape + payload caps.
 * All tokens below are obviously fake fixtures.
 */
class ExportPreviewSliceETest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fakeToken = "ghp_" + "A1b2C3d4".repeat(5)

    private fun rootWith(vararg files: Pair<String, ByteArray>): File {
        val root = File(tmp.root, "project-${System.nanoTime()}")
            .apply { mkdirs() }
        for ((rel, bytes) in files) {
            val file = File(root, rel)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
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

    private fun okTransport(
        onRepoCheck: () -> Unit = {},
    ): FakeTransport {
        var blobs = 0
        return FakeTransport { method, url, _ ->
            when {
                method == "GET" && url.endsWith("/repos/someone/site") -> {
                    onRepoCheck()
                    DeployHttpResponse(
                        200,
                        """{"default_branch":"main","private":false}""",
                    )
                }
                method == "GET" && url.contains("/git/ref/heads/") ->
                    DeployHttpResponse(404, """{"message":"Not Found"}""")
                method == "POST" && url.endsWith("/git/blobs") ->
                    DeployHttpResponse(201, """{"sha":"blob${blobs++}"}""")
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
                else -> DeployHttpResponse(500, """{"message":"unexpected"}""")
            }
        }
    }

    private fun deploy(root: File, transport: FakeTransport): DeployResult =
        ProjectDeployer(
            projectRoot = root,
            tokenProvider = { "fake-token-for-tests" },
            transport = transport,
        ).deployToGitHubPages(owner = "someone", repo = "site")

    // ------------------------------------------------- secret scanning

    @Test
    fun `secret scan catches token past one megabyte and across chunks`() {
        val big = ByteArray(1_500_000) { 'a'.code.toByte() } +
            fakeToken.toByteArray()
        assertTrue(secretMaterialInBytes(big, isEnvTemplate = false))
        // Boundary-spanning: tiny chunks force the overlap path.
        val spanning = ("x".repeat(100) + fakeToken + "y".repeat(100))
            .toByteArray()
        assertTrue(
            secretMaterialInStream(
                ByteArrayInputStream(spanning),
                isEnvTemplate = false,
                chunkBytes = 64,
            ),
        )
        assertFalse(
            secretMaterialInBytes(
                "console.log('clean')".toByteArray(),
                isEnvTemplate = false,
            ),
        )
        // Token buried inside one long unbroken run, and a clean
        // long run (the scan transform must neither drop the
        // token nor backtrack quadratically on the run).
        val buried = ByteArray(300_000) { 'a'.code.toByte() } +
            fakeToken.toByteArray() +
            ByteArray(300_000) { 'a'.code.toByte() }
        assertTrue(secretMaterialInBytes(buried, isEnvTemplate = false))
        assertFalse(
            secretMaterialInBytes(
                ByteArray(300_000) { 'a'.code.toByte() },
                isEnvTemplate = false,
            ),
        )
    }

    @Test
    fun `secret scan reads raw undecodable and utf16 bytes`() {
        // Invalid UTF-8 + NULs around an ASCII token: previously
        // "undecodable" meant clean.
        val binary = byteArrayOf(0, -1, -2, 0, 1, 2) +
            fakeToken.toByteArray() + byteArrayOf(0, -3, -4)
        assertTrue(secretMaterialInBytes(binary, isEnvTemplate = false))
        // UTF-16LE-encoded token (ASCII interleaved with NULs).
        val utf16 = fakeToken.toByteArray(Charsets.UTF_16LE)
        assertTrue(secretMaterialInBytes(utf16, isEnvTemplate = false))
        // Clean binary passes: images/wasm must still deploy.
        val cleanBinary = ByteArray(4096) { (it % 256).toByte() }
        assertFalse(secretMaterialInBytes(cleanBinary, isEnvTemplate = false))
    }

    @Test
    fun `deploy refuses secret in oversize and binary files pre-network`() {
        val bigRoot = rootWith(
            "index.html" to "<h1>x</h1>".toByteArray(),
            "bundle.js" to (
                ByteArray(1_200_000) { 'a'.code.toByte() } +
                    fakeToken.toByteArray()
                ),
        )
        val bigTransport = okTransport()
        val big = deploy(bigRoot, bigTransport)
        assertTrue(big is DeployResult.Failed)
        assertTrue(big.message.contains("bundle.js"))
        assertTrue(bigTransport.calls.isEmpty())

        val binRoot = rootWith(
            "index.html" to "<h1>x</h1>".toByteArray(),
            "asset.bin" to (
                byteArrayOf(0, -1, -2) + fakeToken.toByteArray()
                ),
        )
        val binTransport = okTransport()
        val bin = deploy(binRoot, binTransport)
        assertTrue(bin is DeployResult.Failed)
        assertTrue(bin.message.contains("asset.bin"))
        assertTrue(binTransport.calls.isEmpty())
    }

    @Test
    fun `deploy rescans exact uploaded bytes after swap`() {
        val clean = "a".repeat(200)
        val root = rootWith("index.html" to clean.toByteArray())
        // Same size, secret content, swapped in after the pre-scan
        // (during the repo check): the exact-bytes rescan must
        // refuse before any blob upload.
        val swapped = (fakeToken + "b".repeat(200)).take(200)
        val transport = okTransport(
            onRepoCheck = {
                File(root, "index.html").writeText(swapped)
            },
        )
        val result = deploy(root, transport)
        assertTrue(result.toString(), result is DeployResult.Failed)
        assertTrue(result.message.contains("index.html"))
        assertFalse(transport.calls.any { it.second.endsWith("/git/blobs") })
        assertFalse(
            transport.calls.mapNotNull { it.third }
                .any { it.contains(fakeToken) },
        )
    }

    @Test
    fun `deploy clean binary asset still publishes`() {
        val root = rootWith(
            "index.html" to "<h1>x</h1>".toByteArray(),
            "logo.png" to ByteArray(8192) { (it % 256).toByte() },
        )
        val result = deploy(root, okTransport())
        assertTrue(result.toString(), result is DeployResult.GitHubPagesDeployed)
    }

    // ------------------------------------------------------- SAF ZIP

    @Test
    fun `saf zip builds in temp before opening destination`() {
        val root = rootWith("index.html" to "<h1>x</h1>".toByteArray())
        val tempDir = File(tmp.root, "cache").apply { mkdirs() }
        val destination = ByteArrayOutputStream()
        var opened = false
        val result = ProjectShare.writeZipViaTemp(tempDir, root) {
            opened = true
            // ZIP must already be complete in temp at open time,
            // and the temp folder holds exactly that one file.
            assertEquals(1, tempDir.listFiles()?.size)
            destination
        }
        assertTrue(opened)
        assertEquals(1, result.fileCount)
        // Temp cleaned up after the copy.
        assertTrue(tempDir.listFiles().isNullOrEmpty())
        val names = ZipInputStream(
            ByteArrayInputStream(destination.toByteArray()),
        ).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.toList()
        }
        assertEquals(listOf("index.html"), names)
    }

    @Test
    fun `saf zip failure never opens destination`() {
        val empty = File(tmp.root, "empty").apply { mkdirs() }
        val tempDir = File(tmp.root, "cache2").apply { mkdirs() }
        var opened = false
        try {
            ProjectShare.writeZipViaTemp(tempDir, empty) {
                opened = true
                ByteArrayOutputStream()
            }
            fail("empty project must fail")
        } catch (expected: ProjectTreeException) {
            // expected
        }
        // The picked SAF document would have been truncated by
        // opening it; temp-first means it is never touched.
        assertFalse(opened)
        assertTrue(tempDir.listFiles().isNullOrEmpty())
    }

    // ------------------------------------------------------ files.json

    @Test
    fun `files json entry read is bounded and flagged truncated`() {
        val entryText = "x".repeat(
            PreviewReactPolicy.MAX_TOTAL_CHARS + 500_000,
        )
        val root = rootWith(
            "src/main.tsx" to entryText.toByteArray(),
            "index.html" to "<div id=root></div>".toByteArray(),
        )
        val collected = PreviewFilesJsonCollector.collect(
            root, "src/main.tsx",
        )
        assertTrue(collected.truncated)
        val entry = collected.files["src/main.tsx"]
        assertTrue(entry != null)
        assertTrue(
            entry!!.length <= PreviewReactPolicy.MAX_TOTAL_CHARS,
        )
    }

    @Test
    fun `files json refuses protected and escaping symlinks at read`() {
        val root = rootWith(
            "src/main.tsx" to "export {}".toByteArray(),
            ".env" to "API_KEY=do-not-share".toByteArray(),
            "src/real.js" to "real".toByteArray(),
        )
        val outside = File(tmp.root, "outside.js")
            .apply { writeText("outside-secret") }
        Files.createSymbolicLink(
            File(root, "src/leak.js").toPath(),
            File(root, ".env").toPath(),
        )
        Files.createSymbolicLink(
            File(root, "src/escape.js").toPath(),
            outside.toPath(),
        )
        Files.createSymbolicLink(
            File(root, "src/alias.js").toPath(),
            File(root, "src/real.js").toPath(),
        )
        val collected = PreviewFilesJsonCollector.collect(
            root, "src/main.tsx",
        )
        val all = collected.files.values.joinToString("\n")
        assertFalse(all.contains("do-not-share"))
        assertFalse(all.contains("outside-secret"))
        assertFalse(collected.files.keys.any { it.contains(".env") })
        assertEquals("export {}", collected.files["src/main.tsx"])
        assertEquals("real", collected.files["src/real.js"])
    }

    @Test
    fun `files json walk has a global node cap`() {
        val root = File(tmp.root, "wide").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/main.tsx").writeText("export {}")
        // Many directories with non-text files: the old
        // candidate-only cap never stopped this walk.
        repeat(60) { d ->
            val dir = File(root, "dir$d").apply { mkdirs() }
            repeat(10) { f ->
                File(dir, "blob$f.bin").writeBytes(byteArrayOf(1, 2, 3))
            }
        }
        val collected = PreviewFilesJsonCollector.collect(
            root, "src/main.tsx", maxWalkNodes = 100,
        )
        assertTrue(collected.truncated)
        assertTrue(collected.files.size <= PreviewReactPolicy.MAX_FILES)
    }

    @Test
    fun `files json oversize non-entry is skipped bounded`() {
        val root = rootWith(
            "src/main.tsx" to "export {}".toByteArray(),
            "src/huge.js" to ByteArray(
                PreviewReactPolicy.MAX_FILE_CHARS + 10,
            ) { 'y'.code.toByte() },
        )
        val collected = PreviewFilesJsonCollector.collect(
            root, "src/main.tsx",
        )
        assertTrue(collected.truncated)
        assertFalse(collected.files.containsKey("src/huge.js"))
        assertEquals("export {}", collected.files["src/main.tsx"])
    }

    // --------------------------------------------------------- console

    @Test
    fun `console downgrade only for exact host shape`() {
        PreviewConsoleLog.clear()
        try {
            val host = PreviewConsoleLog.add(
                "error",
                "unsupported imports in phone preview " +
                    "(stubbed so the site still renders): " +
                    "lucide-react, @scope/pkg/sub",
                projectKey = "/p/e",
            )
            assertEquals("info", host.level)

            // Arbitrary error text behind the prefix stays error.
            val smuggled = PreviewConsoleLog.add(
                "error",
                "unsupported imports in phone preview: " +
                    "TypeError cannot read properties of undefined",
                projectKey = "/p/e",
            )
            assertEquals("error", smuggled.level)
            // Case / leading-space variants are not the host shape.
            assertEquals(
                "error",
                PreviewConsoleLog.add(
                    "error",
                    "Unsupported imports in phone preview " +
                        "(stubbed so the site still renders): x",
                    projectKey = "/p/e",
                ).level,
            )
            assertEquals(
                "error",
                PreviewConsoleLog.add(
                    "error",
                    " unsupported imports in phone preview " +
                        "(stubbed so the site still renders): x",
                    projectKey = "/p/e",
                ).level,
            )
            val verify = PreviewConsoleLog.verifyEntries("/p/e")
            assertTrue(verify.any { it.contains("TypeError") })
            assertFalse(verify.any { it.contains("lucide-react") })
        } finally {
            PreviewConsoleLog.clear()
        }
    }

    @Test
    fun `console structured payload parse is capped`() {
        val huge = PreviewConsoleLog.STRUCTURED_PREFIX +
            """{"level":"error","message":"""" +
            "z".repeat(PreviewConsoleLog.MAX_STRUCTURED_CHARS) + "\"}"
        assertNull(PreviewConsoleLog.parseStructured(huge))
        PreviewConsoleLog.clear()
        try {
            val entry = PreviewConsoleLog.add(
                "log", "q".repeat(1_000_000), projectKey = "/p/e",
            )
            assertTrue(
                entry.message.length <=
                    PreviewConsoleLog.MAX_MESSAGE_CHARS,
            )
            // Hook lines are capped before parse too.
            val added = PreviewConsoleLog.addHookEntries(
                listOf("error: " + "w".repeat(1_000_000)),
                projectKey = "/p/e",
            )
            assertEquals(1, added)
            assertTrue(
                PreviewConsoleLog.recent(1)[0].message.length <=
                    PreviewConsoleLog.MAX_MESSAGE_CHARS,
            )
        } finally {
            PreviewConsoleLog.clear()
        }
    }
}
