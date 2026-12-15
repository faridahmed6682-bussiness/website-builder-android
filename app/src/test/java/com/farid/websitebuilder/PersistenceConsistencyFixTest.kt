package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ProjectTreeException
import com.farid.websitebuilder.ui.ProjectExporter
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Persistence consistency: rename-failure fallbacks must never
 * truncate the live file (editor save / ZIP destination), and the
 * MediaStore IS_PENDING publish must be checked, not assumed.
 */
class PersistenceConsistencyFixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun project(): File {
        val root = File(tmp.root, "project").apply { mkdirs() }
        File(root, "index.html").writeText("<h1>shop</h1>")
        return root
    }

    @Test
    fun `zip export replaces existing destination by rename`() {
        val dest = File(tmp.root, "site.zip").apply {
            writeText("previous export, not a zip")
        }
        val result = ProjectExporter(project()).exportZip(dest)
        assertTrue((result.zipBytes ?: 0) > 0)
        ZipFile(dest).use { zip ->
            assertEquals(
                "<h1>shop</h1>",
                zip.getInputStream(zip.getEntry("index.html"))
                    .readBytes().toString(Charsets.UTF_8),
            )
        }
        // No temp residue beside the destination.
        val leftovers = tmp.root.listFiles()
            ?.filter { it.name.contains(".tmp-") } ?: emptyList()
        assertTrue(leftovers.isEmpty())
    }

    @Test
    fun `zip export failure leaves destination untouched`() {
        // Destination is a non-empty directory: the publish rename
        // must fail honestly instead of truncating/copying over it,
        // and its contents stay byte-for-byte intact.
        val dest = File(tmp.root, "site.zip").apply { mkdirs() }
        val keep = File(dest, "keep.txt").apply { writeText("keep me") }
        try {
            ProjectExporter(project()).exportZip(dest)
            fail("export onto a directory must fail")
        } catch (expected: ProjectTreeException) {
            // expected
        }
        assertTrue(dest.isDirectory)
        assertEquals("keep me", keep.readText())
        val leftovers = tmp.root.listFiles()
            ?.filter { it.name.contains(".tmp-") } ?: emptyList()
        assertTrue(leftovers.isEmpty())
    }

    @Test
    fun `editor save publishes by move and never truncates target`() {
        val source = source("ui/FilesFragment.kt")
        val write = source.substringAfter("private fun writeAtomically(")
            .substringBefore("private fun stashDraftAndCloseEditor")
        assertTrue(write.contains("Files.move("))
        assertTrue(write.contains("StandardCopyOption.REPLACE_EXISTING"))
        // The truncating fallback is gone from the save path.
        assertFalse(write.contains("target.writeText"))
        assertFalse(write.contains("renameTo"))
    }

    @Test
    fun `zip publish by move and pending update is checked`() {
        val source = source("ui/ProjectExport.kt")
        val export = source.substringAfter("fun exportZip(")
            .substringBefore("fun exportZipTo(")
        assertTrue(export.contains("Files.move("))
        assertTrue(export.contains("StandardCopyOption.REPLACE_EXISTING"))
        assertFalse(export.contains("copyTo(dest"))
        assertFalse(export.contains("renameTo"))
        val publish = source.substringAfter("private fun publishToDownloads(")
            .substringBefore("private fun pruneOldExports")
        assertTrue(
            publish.contains("resolver.update(uri, values, null, null) == 0"),
        )
    }

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            val current = dir ?: return@repeat
            for (candidate in listOf(
                File(
                    current,
                    "src/main/java/com/farid/websitebuilder/" + relative,
                ),
                File(
                    current,
                    "app/src/main/java/com/farid/websitebuilder/" + relative,
                ),
            )) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = current.parentFile
        }
        error("source not found: $relative")
    }
}
