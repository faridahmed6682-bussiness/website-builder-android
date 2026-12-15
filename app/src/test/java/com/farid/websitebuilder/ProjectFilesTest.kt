package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ProjectFileException
import com.farid.websitebuilder.chat.ProjectFiles
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ProjectFiles traversal/secret/symlink regressions (audit pass 2
 * H8/M8/M9): symlink cycles must terminate, secret existence must
 * not leak, and edits must never mangle non-UTF-8 files.
 */
class ProjectFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): ProjectFiles = ProjectFiles(File(tmp.root, "project"))

    private fun symlink(link: File, target: File) {
        Files.createSymbolicLink(link.toPath(), target.toPath())
    }

    @Test
    fun `symlink cycle does not hang list or search`() {
        val files = project()
        files.write("a/index.html", "<h1>needle</h1>")
        files.write("top.txt", "needle here")
        // a/link -> project root: a cycle if descended into.
        symlink(File(files.root, "a/link"), files.root)
        val listed = files.list()
        assertEquals(
            listed.map { it.path }.distinct().size,
            listed.size,
        )
        val matches = files.search("needle")
        assertEquals(2, matches.size)
    }

    @Test
    fun `secret existence and info do not leak`() {
        val files = project()
        File(files.root, ".env").writeText("KEY=secret")
        File(files.root, "google-services.json").writeText("{}")
        File(files.root, "wp-config.php").writeText("<?php")
        File(files.root, "auth.p8").writeText("key")
        File(files.root, "app.credentials").writeText("x")
        File(files.root, "index.html").writeText("<h1>ok</h1>")
        for (secret in listOf(
            ".env", "google-services.json", "wp-config.php",
            "auth.p8", "app.credentials", ".pgpass", "access_key.json",
        )) {
            assertFalse(secret, files.exists(secret))
            assertNull(secret, files.info(secret))
            assertTrue(secret, ProjectFiles.isSecretPath(secret))
        }
        assertTrue(files.exists("index.html"))
        assertEquals("index.html", files.info("index.html")?.path)
        val listed = files.list().map { it.path }
        assertFalse(".env" in listed)
        assertFalse("google-services.json" in listed)
    }

    @Test
    fun `traversal and secret reads are refused`() {
        val files = project()
        files.write("index.html", "ok")
        for (bad in listOf("../outside.txt", "/etc/passwd", "a/../../x")) {
            try {
                files.read(bad)
                fail("must refuse $bad")
            } catch (expected: ProjectFileException) {
                // expected
            }
        }
        File(files.root, ".env").writeText("KEY=secret")
        symlink(File(files.root, "innocent.txt"), File(files.root, ".env"))
        try {
            files.read("innocent.txt")
            fail("symlink to secret must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
    }

    @Test
    fun `edit refuses non-utf8 instead of mangling it`() {
        val files = project()
        val file = File(files.root, "latin.txt")
        // 0xE9 alone is invalid UTF-8, and there is no NUL byte.
        file.writeBytes(byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte()))
        try {
            files.edit("latin.txt", "caf", "tea")
            fail("non-UTF-8 edit must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
        assertEquals(4, file.readBytes().size)
    }

    @Test
    fun `read refuses non-utf8 and search skips it`() {
        val files = project()
        File(files.root, "latin.txt")
            .writeBytes(byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte()))
        files.write("ok.txt", "needle")
        try {
            files.read("latin.txt")
            fail("non-UTF-8 read must be refused, not mangled")
        } catch (expected: ProjectFileException) {
            // expected
        }
        assertEquals(1, files.search("needle").size)
    }

    @Test
    fun `catastrophic regex does not hang`() {
        val files = project()
        files.write("evil.txt", "a".repeat(500) + "b")
        val started = System.currentTimeMillis()
        try {
            // Some engines (JDK 21) optimise this pattern away and
            // finish fast; others (Android ICU) backtrack until the
            // deadline interrupts them. Either outcome is correct —
            // hanging is not.
            assertTrue(files.search("(a+)+$", isRegex = true).isEmpty())
        } catch (expected: ProjectFileException) {
            assertTrue(expected.message!!.contains("timed out"))
        }
        assertTrue(System.currentTimeMillis() - started < 20_000)
        // Over-long regex refused up front.
        try {
            files.search("a".repeat(201), isRegex = true)
            fail("over-long regex must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
    }

    @Test
    fun `deep tree deletes iteratively and symlinked root is refused`() {
        val files = project()
        var dir = File(files.root, "deep")
        repeat(150) { dir = File(dir, "d$it") }
        dir.mkdirs()
        File(dir, "leaf.txt").writeText("x")
        assertEquals("deep", files.delete("deep", recursive = true))
        assertFalse(File(files.root, "deep").exists())
        val target = File(tmp.root, "elsewhere").apply { mkdirs() }
        val link = File(tmp.root, "linked-project")
        symlink(link, target)
        try {
            ProjectFiles(link)
            fail("symlinked project root must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
    }

    @Test
    fun `write after root deleted does not recreate it`() {
        val root = File(tmp.root, "gone")
        val files = ProjectFiles(root)
        files.write("a.txt", "hi")
        root.deleteRecursively()
        try {
            files.write("b.txt", "back?")
            fail("write into deleted root must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
        assertFalse(root.exists())
        // Read-only construction does not create the folder either.
        ProjectFiles(root, createRoot = false)
        assertFalse(root.exists())
    }

    @Test
    fun `write through dangling symlink to secret is refused`() {
        val files = project()
        symlink(File(files.root, "innocent.txt"), File(files.root, ".env"))
        try {
            files.write("innocent.txt", "KEY=planted")
            fail("dangling symlink to .env must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
        assertFalse(File(files.root, ".env").exists())
        // Creating a brand-new .env at its own literal path stays allowed.
        files.write(".env", "KEY=mine")
        assertTrue(File(files.root, ".env").isFile)
        // But overwriting it afterwards is refused.
        try {
            files.write(".env", "KEY=other")
            fail("overwriting a secret must be refused")
        } catch (expected: ProjectFileException) {
            // expected
        }
    }

    @Test
    fun `new secret only env at root and read past eof header`() {
        val files = project()
        for (bad in listOf(
            ".ssh/authorized_keys", "credentials/token.txt",
            ".aws/credentials", "sub/.env", "private.key",
        )) {
            try {
                files.write(bad, "planted")
                fail("must refuse new secret $bad")
            } catch (expected: ProjectFileException) {
            }
            assertFalse(File(files.root, bad).exists())
        }
        files.write(".env.local", "KEY=mine")
        assertTrue(File(files.root, ".env.local").isFile)
        files.write("a.txt", "one\ntwo")
        val past = files.read("a.txt", offset = 100)
        assertTrue(past.contains("offset past end"))
        assertFalse(past.contains("101-"))
    }

    @Test
    fun `quota counts skipped dirs`() {
        val files = project()
        val dist = File(files.root, "dist").apply { mkdirs() }
        File(dist, "big.bin").writeBytes(ByteArray(1024 * 1024))
        assertTrue(files.totalBytes() >= 1024 * 1024)
        // dist is still hidden from listing.
        assertFalse(files.list().any { it.path.startsWith("dist") })
    }

    @Test
    fun `list and search report truncation`() {
        val files = project()
        for (i in 1..5) files.write("f$i.txt", "needle $i")
        val listed = files.listWithTruncation(maxEntries = 2)
        assertEquals(2, listed.entries.size)
        assertTrue(listed.truncated)
        val searched = files.searchWithTruncation("needle", maxResults = 2)
        assertEquals(2, searched.matches.size)
        assertTrue(searched.truncated)
        assertFalse(files.listWithTruncation().truncated)
    }
}

/** Website-build fixes: symlink write, CRLF edit, exact-cap flags. */
class ProjectFilesBuildFixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): ProjectFiles =
        ProjectFiles(File(tmp.root, "project"))

    private fun symlink(link: File, target: File) {
        Files.createSymbolicLink(link.toPath(), target.toPath())
    }

    @Test
    fun `write through in-project symlink does not destroy target`() {
        val files = project()
        files.write("src/App.tsx", "export default function App() {}")
        val link = File(files.root, "PLAN.md")
        try {
            Files.createSymbolicLink(
                link.toPath(),
                File(files.root, "src/App.tsx").toPath(),
            )
        } catch (e: Exception) {
            return // filesystem without symlinks
        }
        try {
            files.write("PLAN.md", "# Plan\n")
            fail("write through symlink must be refused")
        } catch (e: ProjectFileException) {
            assertTrue(e.message!!.contains("symlink"))
        }
        assertEquals(
            "export default function App() {}",
            File(files.root, "src/App.tsx").readText(),
        )
    }

    @Test
    fun `edit matches lf snippet in crlf file and keeps crlf`() {
        val files = project()
        File(files.root, "src").mkdirs()
        File(files.root, "src/App.tsx").writeText(
            "line one\r\nline two\r\nline three\r\n",
        )
        files.edit(
            "src/App.tsx",
            "line one\nline two",
            "line one\nline 2",
        )
        assertEquals(
            "line one\r\nline 2\r\nline three\r\n",
            File(files.root, "src/App.tsx").readText(),
        )
    }

    @Test
    fun `exact cap search is not truncated`() {
        val files = project()
        files.write("a.txt", "needle one\nneedle two\n")
        val exact = files.searchWithTruncation(
            "needle", maxResults = 2,
        )
        assertEquals(2, exact.matches.size)
        assertFalse(exact.truncated)
        val capped = files.searchWithTruncation(
            "needle", maxResults = 1,
        )
        assertEquals(1, capped.matches.size)
        assertTrue(capped.truncated)
    }

    @Test
    fun `planted temp symlink is never written through`() {
        val files = project()
        val victim = File(tmp.root, "victim.txt")
        victim.writeText("victim")
        // Old predictable temp name, pre-planted as a symlink.
        symlink(
            File(files.root, ".index.html.tmp-12345"), victim,
        )
        files.write("index.html", "<h1>new</h1>")
        assertEquals("victim", victim.readText())
        assertEquals(
            "<h1>new</h1>", File(files.root, "index.html").readText(),
        )
    }

}
