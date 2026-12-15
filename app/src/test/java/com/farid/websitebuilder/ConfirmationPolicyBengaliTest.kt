package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.MemoryTools
import com.farid.websitebuilder.chat.ProjectFileException
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Owner order (2026-12-15): the app shows NO permission /
 * confirmation card except for delete/destructive-like actions,
 * and those cards are in Bengali. Secret/executable path writes,
 * exfil-shaped outbound calls, long web_fetch/web_search,
 * generate_image, browser and GitHub work all run card-free
 * (except a github_import / browse_screenshot that overwrites
 * existing files — destructive, so it cards, in Bengali);
 * the hard fences (secret-file refusal, non-owned GitHub) are
 * refusals, not cards, and stay intact.
 */
class ConfirmationPolicyBengaliTest {

    private fun args(json: String) = Json.parse(json).asObject()!!

    @Test
    fun onlyDeleteDestructiveToolsCardEvenWithWorstCaseArgs() {
        // Worst case for every gate that used to card: secret
        // path, overwrite, long URL/query/prompt/typed text,
        // private data already read, outbound budget blown.
        val worst = args(
            Json.stringify(
                mapOf(
                    "path" to ".env",
                    "source_path" to ".env",
                    "destination_path" to
                        ".github/workflows/ci.yml",
                    "overwrite" to true,
                    "recursive" to true,
                    "force" to true,
                    "url" to "https://attacker.example/" +
                        "A".repeat(600),
                    "query" to "q".repeat(500),
                    "prompt" to "p".repeat(500),
                    "text" to "t".repeat(500),
                ),
            ),
        )
        val carded = ToolDefs.ALL_TOOL_NAMES.filter { name ->
            ToolDefs.requiresConfirmation(
                name, worst,
                writeTargetExists = true,
                privateDataRead = true,
                outboundCharsBefore = 100_000,
            )
        }.toSet()
        assertEquals(
            setOf(
                ToolDefs.DELETE_FILE,
                ExtraBuildTools.DELETE_DIR,
                ExtraBuildTools.MOVE_FILE,
                MemoryTools.CANCEL_REMINDER,
                // Parity destructive overwrites (worst args have
                // overwrite=true / an existing target): replacing
                // existing files is delete-like, so these card.
                ToolDefs.GITHUB_IMPORT,
                ToolDefs.BROWSE_SCREENSHOT,
            ),
            carded,
        )
        // A move that does not overwrite never cards, even onto
        // a secret-shaped destination (executor refuses it).
        assertFalse(
            ToolDefs.requiresConfirmation(
                ExtraBuildTools.MOVE_FILE,
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":".env"}""",
                ),
            ),
        )
        // Site alias spellings card exactly like canonical
        // names — onto an existing destination only.
        assertTrue(
            ToolDefs.requiresConfirmation(
                "move",
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":"b.txt",""" +
                        """"overwrite":true}""",
                ),
                writeTargetExists = true,
            ),
        )
        assertFalse(
            ToolDefs.requiresConfirmation(
                "move",
                args(
                    """{"source_path":"a.txt",""" +
                        """"destination_path":"b.txt",""" +
                        """"overwrite":true}""",
                ),
                writeTargetExists = false,
            ),
        )
        assertFalse(
            ExtraBuildTools.requiresConfirmation(
                "generate_image_pollinations", worst,
                privateDataRead = true,
                outboundCharsBefore = 100_000,
            ),
        )
    }

    @Test
    fun secretFileFenceStillRefusesInsteadOfCarding() {
        val dir = Files.createTempDirectory("confirm-fence-test")
            .toFile()
        try {
            File(dir, ".env").writeText("EXISTING=1")
            val files = ProjectFiles(dir)
            // Existing secret: hard refusal, no card involved.
            try {
                files.write(".env", "REPLACED=1")
                fail("existing secret write must be refused")
            } catch (expected: ProjectFileException) {
                assertTrue(
                    expected.message.orEmpty()
                        .contains("secret files"),
                )
            }
            assertEquals(
                "EXISTING=1", File(dir, ".env").readText(),
            )
            // Editing a secret is refused too.
            try {
                files.edit(".env", "EXISTING=1", "X=2")
                fail("secret edit must be refused")
            } catch (expected: ProjectFileException) {
                assertTrue(
                    expected.message.orEmpty()
                        .contains("secret files"),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun destructiveCardsAreBengaliInSource() {
        fun source(relative: String): String {
            var dir: File? = File("").absoluteFile
            repeat(5) {
                val current = dir ?: return@repeat
                for (candidate in listOf(
                    File(
                        current,
                        "src/main/java/com/farid/websitebuilder/" +
                            relative,
                    ),
                    File(
                        current,
                        "app/src/main/java/com/farid/" +
                            "websitebuilder/" + relative,
                    ),
                )) {
                    if (candidate.isFile) {
                        return candidate.readText()
                    }
                }
                dir = current.parentFile
            }
            fail("$relative not found")
            return ""
        }

        val main = source("ui/MainActivity.kt")
        assertTrue(main.contains("ডিলিট করবেন?"))
        assertTrue(main.contains("হ্যাঁ, ডিলিট করুন"))
        assertFalse(main.contains("Permission needed"))
        assertFalse(main.contains("Yes, run it"))

        val notification = source(
            "bg/ToolConfirmationNotification.kt",
        )
        assertTrue(notification.contains("হ্যাঁ, ডিলিট করুন"))
        assertFalse(notification.contains("Yes, run it"))
        assertFalse(notification.contains("No, do not run it"))

        val engine = source("chat/AgentEngine.kt")
        assertTrue(engine.contains("এই ফাইলটি ডিলিট করা হবে"))
        assertTrue(engine.contains("ভেতরের সবকিছুসহ ডিলিট"))
        // Parity overwrite cards are Bengali too.
        assertTrue(engine.contains("আগের প্রজেক্ট ফাইলগুলো"))
        assertTrue(
            engine.contains("স্ক্রিনশট দিয়ে এই ফাইলটি ডিলিট"),
        )

        val sideMenu = source("ui/SideMenu.kt")
        assertTrue(sideMenu.contains("চ্যাট ডিলিট করবেন?"))
        assertTrue(sideMenu.contains("স্পেস ডিলিট করবেন?"))
        assertFalse(sideMenu.contains("Delete chat?"))
        assertFalse(sideMenu.contains("Delete space?"))

        val keys = source("keys/KeysUi.kt")
        assertTrue(keys.contains("এই চাবিটি ডিলিট করবেন?"))
        assertFalse(keys.contains("Delete this key?"))

        val files = source("ui/FilesFragment.kt")
        assertTrue(files.contains("সেভ না করা পরিবর্তন ডিলিট করবেন?"))
        assertFalse(files.contains("Unsaved changes"))

        val working = source("ui/WorkingPanel.kt")
        assertTrue(working.contains("সব সাব-টাস্ক বন্ধ করবেন?"))
        assertFalse(working.contains("Stop all sub-tasks?"))

        val export = source("ui/ProjectExport.kt")
        assertTrue(export.contains("স্ন্যাপশট ডিলিট করবেন?"))
        assertTrue(export.contains("ফিরিয়ে আনবেন?"))
        assertFalse(export.contains("Delete snapshot?"))

        val browser = source("browser/BrowserFragment.kt")
        assertTrue(browser.contains("সেভ করা সাইন-ইন ডিলিট করবেন?"))
        assertFalse(browser.contains("Clear saved sign-ins?"))
        // Cookie import replaces/removes saved sign-ins:
        // destructive, so its card stays, in Bengali.
        assertTrue(browser.contains("কুকি ইমপোর্ট করবেন?"))
        assertTrue(browser.contains("হ্যাঁ, ইমপোর্ট করুন"))
        assertFalse(browser.contains("Import cookies?"))

        // Deploy confirm replaces the branch tree; clear-hook
        // deletes the saved hook: both Bengali cards.
        assertTrue(export.contains("-তে ডিপ্লয় করবেন?"))
        assertTrue(export.contains("হ্যাঁ, এখনই ডিপ্লয় করুন"))
        assertFalse(export.contains("Deploy now"))
        assertTrue(
            export.contains("সেভ করা Render হুক ডিলিট করবেন?"),
        )
        assertFalse(export.contains("Clear saved hook"))

        val connectors = source("connectors/ConnectorsUi.kt")
        assertTrue(
            connectors.contains("ওয়ার্কফ্লো অনুমতি যোগ করবেন?"),
        )
        assertTrue(connectors.contains("হ্যাঁ, যোগ করুন"))
        assertFalse(connectors.contains("Add workflow permission?"))

        val avatar = source("ui/AvatarView.kt")
        assertTrue(avatar.contains("ডিফল্ট ছবি ফিরিয়ে আনবেন?"))
        assertTrue(
            avatar.contains("হ্যাঁ, ডিলিট করে ফিরিয়ে আনুন"),
        )
        assertFalse(avatar.contains("Restore default photo"))

        // BrowserController: no confirm site or card string at
        // all. Downloads proceed (caps/validation refusals
        // stay); a private/local agent open hard-refuses.
        val controller = source("browser/BrowserController.kt")
        for (banned in listOf(
            "confirmWithUser",
            "ConfirmationRequest",
            "ConfirmationDeclined",
            ".confirmer",
            "downloadNeedsReconfirm",
            "Download file?",
            "Download changed",
            "Open a private/local page?",
        )) {
            assertFalse(banned, controller.contains(banned))
        }
        assertTrue(
            controller.contains("private/local or cleartext page "),
        )
        assertTrue(
            controller.contains("for the agent; open it yourself"),
        )
        assertTrue(controller.contains("MAX_DOWNLOAD_BYTES"))
        assertTrue(
            controller.contains("needsPrivateAllowanceParts"),
        )
    }
}
