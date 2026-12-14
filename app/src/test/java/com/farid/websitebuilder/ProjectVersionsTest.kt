package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ProjectTreeException
import com.farid.websitebuilder.chat.ProjectVersions
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Local version snapshots: faithful restore (secrets included),
 * excluded dirs preserved, dedupe, retention pruning, tamper and
 * symlink fences.
 */
class ProjectVersionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_700_000_000_000L

    private fun store(
        maxVersions: Int = ProjectVersions.DEFAULT_MAX_VERSIONS,
    ): Pair<File, ProjectVersions> {
        val project = File(tmp.root, "project").apply { mkdirs() }
        val versions = ProjectVersions(
            projectRoot = project,
            versionsRoot = File(tmp.root, "versions"),
            clock = { now },
            maxVersions = maxVersions,
        )
        return project to versions
    }

    private fun write(root: File, rel: String, content: String) {
        val file = File(root, rel)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `snapshot and restore round trip with backup`() {
        val (project, versions) = store()
        write(project, "index.html", "<h1>v1</h1>")
        write(project, "src/app.js", "console.log(1)")
        write(project, ".env", "KEY=v1")
        write(project, "node_modules/pkg/index.js", "dep")
        write(project, "dist/bundle.js", "built")
        write(project, ".chat-workspace-owner.json", "{\"sessionId\":\"s1\"}")

        val snapshot = versions.createSnapshot("first")
        assertTrue(snapshot.createdNew)
        assertEquals(3, snapshot.version.fileCount) // index, app.js, .env
        assertTrue(snapshot.version.includesSecrets)
        assertEquals(
            setOf("node_modules", "dist"),
            snapshot.skippedDirs,
        )

        // Change everything: edit, delete, add, rotate the secret.
        write(project, "index.html", "<h1>v2</h1>")
        File(project, "src/app.js").delete()
        write(project, "new.txt", "added later")
        write(project, ".env", "KEY=v2")
        write(project, "dist/bundle.js", "rebuilt")

        now += 60_000
        val restored = versions.restore(snapshot.version.id)
        assertEquals("<h1>v1</h1>", File(project, "index.html").readText())
        assertEquals(
            "console.log(1)",
            File(project, "src/app.js").readText(),
        )
        assertEquals("KEY=v1", File(project, ".env").readText())
        assertFalse(File(project, "new.txt").exists())
        // Excluded dirs and the marker survive restore untouched.
        assertEquals(
            "dep",
            File(project, "node_modules/pkg/index.js").readText(),
        )
        assertEquals("rebuilt", File(project, "dist/bundle.js").readText())
        assertTrue(File(project, ".chat-workspace-owner.json").isFile)
        // Pre-restore state was backed up and is itself restorable.
        val backup = restored.backup
        assertTrue(backup != null)
        assertTrue(backup!!.label.startsWith("Before restore:"))
        now += 60_000
        versions.restore(backup.id)
        assertEquals("<h1>v2</h1>", File(project, "index.html").readText())
        assertEquals("KEY=v2", File(project, ".env").readText())
    }

    @Test
    fun `unchanged project dedupes and restore to current is a no-op`() {
        val (project, versions) = store()
        write(project, "index.html", "same")
        val first = versions.createSnapshot("one")
        now += 60_000
        val second = versions.createSnapshot("two")
        assertFalse(second.createdNew)
        assertEquals(first.version.id, second.version.id)
        assertEquals(1, versions.list().size)

        val restored = versions.restore(first.version.id)
        assertEquals(null, restored.backup)
        assertEquals("same", File(project, "index.html").readText())
        assertEquals(1, versions.list().size)
    }

    @Test
    fun `retention prunes oldest but never the restore target`() {
        val (project, versions) = store(maxVersions = 2)
        write(project, "index.html", "v1")
        val v1 = versions.createSnapshot("v1").version
        now += 1_000
        write(project, "index.html", "v2")
        versions.createSnapshot("v2")
        now += 1_000
        write(project, "index.html", "v3")
        val third = versions.createSnapshot("v3")
        assertEquals(1, third.prunedCount)
        assertEquals(listOf("v3", "v2"), versions.list().map { it.label })
        assertEquals(null, versions.get(v1.id))

        // Restoring the oldest kept version takes a backup first;
        // pruning during that backup must not delete the target.
        val oldest = versions.list().last()
        now += 1_000
        write(project, "index.html", "v4")
        val restored = versions.restore(oldest.id)
        assertEquals("v2", File(project, "index.html").readText())
        assertTrue(restored.backup != null)
        assertTrue(versions.get(oldest.id) != null)
    }

    @Test
    fun `symlinks are skipped and unlinked on restore, target untouched`() {
        val (project, versions) = store()
        val outside = File(tmp.root, "outside.txt").apply {
            writeText("outside")
        }
        write(project, "index.html", "ok")
        Files.createSymbolicLink(
            File(project, "link.txt").toPath(),
            outside.toPath(),
        )
        val snapshot = versions.createSnapshot("with link")
        assertEquals(1, snapshot.skippedSymlinks)
        assertEquals(1, snapshot.version.fileCount)

        write(project, "index.html", "changed")
        versions.restore(snapshot.version.id)
        assertFalse(
            Files.exists(
                File(project, "link.txt").toPath(),
                java.nio.file.LinkOption.NOFOLLOW_LINKS,
            ),
        )
        assertEquals("outside", outside.readText())
    }

    @Test
    fun `tampered snapshot and bad ids are refused`() {
        val (project, versions) = store()
        write(project, "index.html", "good")
        val snapshot = versions.createSnapshot("good").version
        // Tamper with the stored copy: hash no longer matches meta.
        val stored = File(
            tmp.root,
            "versions/${snapshot.id}/files/index.html",
        )
        assertTrue(stored.isFile)
        stored.writeText("evil")
        write(project, "index.html", "current")
        try {
            versions.restore(snapshot.id)
            fail("tampered snapshot must be refused")
        } catch (expected: ProjectTreeException) {
            assertTrue(expected.message!!.contains("damaged"))
        }
        assertEquals("current", File(project, "index.html").readText())

        for (bad in listOf("../etc", "v1", "", "v1700000000000-zzzzzzzz")) {
            try {
                versions.restore(bad)
                fail("bad id must be refused: $bad")
            } catch (expected: ProjectTreeException) {
                // expected
            }
            assertFalse(versions.delete(bad))
            assertEquals(null, versions.get(bad))
        }
    }

    @Test
    fun `versions inside project refused and delete works`() {
        val project = File(tmp.root, "project").apply { mkdirs() }
        try {
            ProjectVersions(project, File(project, "versions"))
            fail("nested versions root must be refused")
        } catch (expected: ProjectTreeException) {
            // expected
        }
        val (_, versions) = store()
        write(project, "index.html", "x")
        val snapshot = versions.createSnapshot("x").version
        assertTrue(versions.totalStoredBytes() > 0)
        assertTrue(versions.delete(snapshot.id))
        assertFalse(versions.delete(snapshot.id))
        assertTrue(versions.list().isEmpty())
    }

    @Test
    fun `label is sanitised and capped`() {
        val (project, versions) = store()
        write(project, "index.html", "x")
        val snapshot = versions.createSnapshot(
            "  line1\nline2\t" + "y".repeat(300),
        ).version
        assertFalse(snapshot.label.contains('\n'))
        assertTrue(
            snapshot.label.length <= ProjectVersions.MAX_LABEL_CHARS,
        )
    }
}
