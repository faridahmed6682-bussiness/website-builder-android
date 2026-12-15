package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentEngine
import com.farid.websitebuilder.chat.AgentEngineConfig
import com.farid.websitebuilder.chat.ConfirmationOutcome
import com.farid.websitebuilder.chat.DetailedConfirmationHandler
import com.farid.websitebuilder.chat.ExtraBuildTools
import com.farid.websitebuilder.chat.MemoryTools
import com.farid.websitebuilder.chat.ProjectFileException
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ToolConfirmationRequest
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.TurnRequest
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

    /** Read a main-source file (unit tests run from app/ or root). */
    private fun source(relative: String): String {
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

    @Test
    fun destructiveCardsAreBengaliInSource() {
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
        // Save-conflict overwrite/recreate is destructive: it is
        // decided on a Bengali card, never an English toast
        // arming a repeat Save tap.
        assertTrue(files.contains("ফাইলটি ডিস্কে বদলে গেছে"))
        assertTrue(files.contains("হ্যাঁ, ওভাররাইট করুন"))
        assertTrue(files.contains("হ্যাঁ, আবার তৈরি করুন"))
        assertTrue(files.contains("না, বাতিল করুন"))
        assertFalse(files.contains("Tap Save again"))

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
        // The English import-success toast must not carry the
        // Bengali "+N more" tail; the Bengali card keeps it.
        assertTrue(
            browser.contains("cappedDomainList(imported.domains, bengali = false)"),
        )
        assertTrue(browser.contains("and \$extra more"))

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
        // Nested reset confirmation deletes the chosen photo:
        // destructive, so it stays Bengali.
        assertTrue(avatar.contains("ডিফল্ট ছবি ফিরিয়ে আনবেন?"))
        assertTrue(
            avatar.contains("হ্যাঁ, ডিলিট করে ফিরিয়ে আনুন"),
        )
        // Parent dialog, description and toast are non-destructive
        // chrome: English only.
        assertTrue(avatar.contains("Assistant photo"))
        assertTrue(avatar.contains("Choose a photo"))
        assertTrue(avatar.contains("Restore default photo"))
        assertTrue(avatar.contains("Default photo restored"))
        assertFalse(avatar.contains("সহকারীর ছবি"))
        assertFalse(avatar.contains("ছবি বেছে নিন"))
        assertFalse(avatar.contains("ডিফল্ট ছবি ফিরিয়ে আনা হয়েছে"))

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

    // -- Card title / approve label for every carded type ---------------

    @Test
    fun cardTitleAndApproveLabelForEveryCardedType() {
        // Pure pin of both card sites (in-app dialog in
        // MainActivity, spoken-turn notification via Wiring):
        // every tool that can card, its exact Bengali title and
        // approve label. A new carded type must extend this table
        // (and the carded-set pin above) deliberately.
        val table = listOf(
            Triple(
                ToolDefs.DELETE_FILE,
                "ডিলিট করবেন?", "হ্যাঁ, ডিলিট করুন",
            ),
            Triple(
                ExtraBuildTools.DELETE_DIR,
                "ডিলিট করবেন?", "হ্যাঁ, ডিলিট করুন",
            ),
            Triple(
                ExtraBuildTools.MOVE_FILE,
                "আগের ফাইলটি ডিলিট করে বদলে দেবেন?",
                "হ্যাঁ, বদলে দিন",
            ),
            Triple(
                MemoryTools.CANCEL_REMINDER,
                "রিমাইন্ডার বাতিল করবেন?", "হ্যাঁ, বাতিল করুন",
            ),
            Triple(
                ToolDefs.GITHUB_IMPORT,
                "আগের ফাইল ডিলিট করে ইমপোর্ট করবেন?",
                "হ্যাঁ, বদলে দিন",
            ),
            Triple(
                ToolDefs.BROWSE_SCREENSHOT,
                "আগের ফাইল ডিলিট করে স্ক্রিনশট বসাবেন?",
                "হ্যাঁ, বদলে দিন",
            ),
        )
        assertEquals(
            setOf(
                ToolDefs.DELETE_FILE,
                ExtraBuildTools.DELETE_DIR,
                ExtraBuildTools.MOVE_FILE,
                MemoryTools.CANCEL_REMINDER,
                ToolDefs.GITHUB_IMPORT,
                ToolDefs.BROWSE_SCREENSHOT,
            ),
            table.map { it.first }.toSet(),
        )
        fun flat(text: String): String =
            text.replace(Regex("\\s+"), " ")
        val main = flat(source("ui/MainActivity.kt"))
        val wiring = flat(source("core/Wiring.kt"))
        for ((tool, title, approve) in table) {
            assertTrue("$tool title in dialog", main.contains(title))
            assertTrue("$tool title in notification", wiring.contains(title))
            assertTrue("$tool label in dialog", main.contains(approve))
            assertTrue(
                "$tool label in notification",
                wiring.contains(approve),
            )
        }
        // Branch mapping, not just string presence: dialog site.
        for (branch in listOf(
            "setOf( \"delete_file\", \"delete_dir\", )",
            "isDelete -> \"ডিলিট করবেন?\"",
            "isMoveOverwrite -> " +
                "\"আগের ফাইলটি ডিলিট করে বদলে দেবেন?\"",
            "isCancelReminder -> \"রিমাইন্ডার বাতিল করবেন?\"",
            "isImportOverwrite -> " +
                "\"আগের ফাইল ডিলিট করে ইমপোর্ট করবেন?\"",
            "isScreenshotOverwrite -> " +
                "\"আগের ফাইল ডিলিট করে স্ক্রিনশট বসাবেন?\"",
            "isMoveOverwrite || isImportOverwrite || " +
                "isScreenshotOverwrite -> \"হ্যাঁ, বদলে দিন\"",
            "isCancelReminder -> \"হ্যাঁ, বাতিল করুন\"",
            "else -> \"হ্যাঁ, ডিলিট করুন\"",
            ".setNegativeButton(\"না\")",
        )) {
            assertTrue(branch, main.contains(branch))
        }
        // Branch mapping: notification site (spoken turns).
        for (branch in listOf(
            "\"move_file\" -> " +
                "\"আগের ফাইলটি ডিলিট করে বদলে দেবেন?\"",
            "\"cancel_reminder\" -> \"রিমাইন্ডার বাতিল করবেন?\"",
            "\"github_import\" -> " +
                "\"আগের ফাইল ডিলিট করে ইমপোর্ট করবেন?\"",
            "\"browse_screenshot\" -> " +
                "\"আগের ফাইল ডিলিট করে স্ক্রিনশট বসাবেন?\"",
            "else -> \"ডিলিট করবেন?\"",
            "\"move_file\", \"github_import\", " +
                "\"browse_screenshot\" -> \"হ্যাঁ, বদলে দিন\"",
            "\"cancel_reminder\" -> \"হ্যাঁ, বাতিল করুন\"",
            "else -> \"হ্যাঁ, ডিলিট করুন\"",
            "denyLabel = \"না\"",
        )) {
            assertTrue(branch, wiring.contains(branch))
        }
        // Notification defaults agree with the delete row.
        val notification = flat(
            source("bg/ToolConfirmationNotification.kt"),
        )
        assertTrue(
            notification.contains(
                "approveLabel: String = \"হ্যাঁ, ডিলিট করুন\"",
            ),
        )
        assertTrue(
            notification.contains("denyLabel: String = \"না\""),
        )
    }

    // -- Delete card end to end through a scripted engine ----------------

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
    ): Router {
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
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

    private data class DeleteRun(
        val fileExists: Boolean,
        val status: ToolCallStatus,
        val resultJson: String,
        val requests: List<ToolConfirmationRequest>,
    )

    /**
     * One scripted turn whose model calls delete_file on
     * victim.txt. [outcome] is what the wired card handler
     * answers; null wires no handler at all (background turn).
     */
    private fun runDeleteCard(
        outcome: ConfirmationOutcome?,
    ): DeleteRun {
        val dir = Files.createTempDirectory("delete-card-e2e")
            .toFile()
        try {
            File(dir, "victim.txt").writeText("keep or delete")
            val script = ConcurrentLinkedQueue<String>()
            script.add(
                sseTool(
                    "c1", ToolDefs.DELETE_FILE,
                    "{\"path\":\"victim.txt\"}",
                ),
            )
            script.add(sseText("done"))
            val requests = mutableListOf<ToolConfirmationRequest>()
            val engine = AgentEngine(
                router = scriptedRouter(script),
                files = ProjectFiles(dir),
                config = AgentEngineConfig(allowKeyless = false),
                confirmation = outcome?.let { answer ->
                    object : DetailedConfirmationHandler {
                        override suspend fun confirmDetailed(
                            request: ToolConfirmationRequest,
                        ): ConfirmationOutcome {
                            requests.add(request)
                            return answer
                        }
                    }
                },
            )
            val result = runBlocking {
                engine.runTurn(
                    TurnRequest(
                        sessionId = "s-delete-card",
                        userText = "delete victim.txt",
                        persist = false,
                    ),
                )
            }
            assertEquals("stop", result.finishReason)
            assertTrue(script.isEmpty())
            val call = result.toolCalls.single {
                it.name == ToolDefs.DELETE_FILE
            }
            return DeleteRun(
                fileExists = File(dir, "victim.txt").exists(),
                status = call.status,
                resultJson = call.resultJson.orEmpty(),
                requests = requests.toList(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteCardApproveDeclineUnavailableEndToEnd() {
        // Approved on the card: the delete actually runs.
        val approved = runDeleteCard(ConfirmationOutcome.APPROVED)
        assertFalse(approved.fileExists)
        assertEquals(ToolCallStatus.SUCCEEDED, approved.status)
        assertEquals(1, approved.requests.size)
        val request = approved.requests.single()
        assertEquals(ToolDefs.DELETE_FILE, request.toolName)
        assertEquals("s-delete-card", request.sessionId)
        // The card detail the user reads is Bengali and names
        // the file.
        assertTrue(request.detail, request.detail.contains(
            "এই ফাইলটি ডিলিট করা হবে",
        ))
        assertTrue(request.detail, request.detail.contains(
            "victim.txt",
        ))

        // Declined on the card: file survives, model is told the
        // user declined (and must not retry).
        val declined = runDeleteCard(ConfirmationOutcome.DECLINED)
        assertTrue(declined.fileExists)
        assertEquals(ToolCallStatus.CANCELLED, declined.status)
        assertEquals(1, declined.requests.size)
        assertTrue(declined.resultJson, declined.resultJson.contains(
            "user declined",
        ))
        assertFalse(declined.resultJson, declined.resultJson.contains(
            "confirmation unavailable",
        ))

        // Card unavailable (app backgrounded): file survives and
        // the model must NOT be told the user declined.
        val unavailable = runDeleteCard(
            ConfirmationOutcome.UNAVAILABLE,
        )
        assertTrue(unavailable.fileExists)
        assertEquals(ToolCallStatus.CANCELLED, unavailable.status)
        assertEquals(1, unavailable.requests.size)
        assertTrue(
            unavailable.resultJson,
            unavailable.resultJson.contains(
                "confirmation unavailable",
            ),
        )
        assertTrue(
            unavailable.resultJson,
            unavailable.resultJson.contains("Nobody declined"),
        )
        assertFalse(
            unavailable.resultJson,
            unavailable.resultJson.contains("user declined"),
        )

        // No confirmer wired at all: same honest unavailable
        // denial, never a silent delete.
        val unwired = runDeleteCard(null)
        assertTrue(unwired.fileExists)
        assertEquals(ToolCallStatus.CANCELLED, unwired.status)
        assertTrue(unwired.requests.isEmpty())
        assertTrue(
            unwired.resultJson,
            unwired.resultJson.contains(
                "confirmation unavailable",
            ),
        )
    }
}
