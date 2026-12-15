package com.farid.websitebuilder

import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.chat.WorkerVerifyFiles
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.GoogleTools
import com.farid.websitebuilder.connectors.encodeGmailSubjectHeader
import com.farid.websitebuilder.connectors.gmailRawMessage
import com.farid.websitebuilder.connectors.isValidGmailRecipient
import com.farid.websitebuilder.connectors.parseCalendarEventTime
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import java.io.File
import java.time.ZoneId
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Audit pass 4/5 parity slice: Google writes, deploy_site,
 * worker build verify file collection, transcript cache.
 */
class Audit45ParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `google write tools use site names and are side-effecting`() {
        assertEquals(
            setOf("gmail_send", "gmail_draft", "calendar_create", "docs_create"),
            ToolDefs.GOOGLE_WRITE_TOOLS,
        )
        assertEquals(ToolDefs.GOOGLE_WRITE_TOOLS, GoogleTools.WRITE_TOOL_NAMES)
        assertTrue(ToolDefs.SIDE_EFFECTING_TOOLS.containsAll(ToolDefs.GOOGLE_WRITE_TOOLS))
        assertTrue(ToolDefs.PRIVATE_READ_TOOLS.intersect(ToolDefs.GOOGLE_WRITE_TOOLS).isEmpty())
        for (name in ToolDefs.GOOGLE_WRITE_TOOLS) {
            assertTrue(name in ToolDefs.ALL_TOOL_NAMES)
            assertTrue(name in ToolDefs.ARG_KEYS)
            assertEquals(
                GoogleTools.connectorIdFor(name),
                when (name) {
                    "gmail_send", "gmail_draft" -> Connectors.GMAIL.id
                    "calendar_create" -> Connectors.GOOGLE_CALENDAR.id
                    else -> Connectors.GOOGLE_DOCS.id
                },
            )
        }
        // Advertised only with their connector connected.
        val gmailOnly = GoogleTools.toolDefs(setOf(Connectors.GMAIL.id))
            .map { it.name }.toSet()
        assertTrue("gmail_send" in gmailOnly && "gmail_draft" in gmailOnly)
        assertFalse("calendar_create" in gmailOnly)
        assertFalse("docs_create" in gmailOnly)
        // Scopes carry the write halves (old grants must reconnect).
        assertTrue(Connectors.GMAIL.scopes.any { it.endsWith("gmail.compose") })
        assertTrue(
            Connectors.GOOGLE_CALENDAR.scopes.any {
                it.endsWith("calendar.events")
            },
        )
        assertTrue(
            Connectors.GOOGLE_DOCS.scopes.any { it.endsWith("/documents") },
        )
    }

    @Test
    fun `gmail recipient and header injection guards`() {
        assertTrue(isValidGmailRecipient("buyer@example.com"))
        assertFalse(isValidGmailRecipient("a@example.com, b@example.com"))
        assertFalse(isValidGmailRecipient("a@example.com\r\nBcc: x@y.com"))
        assertFalse(isValidGmailRecipient("not-an-email"))
        try {
            gmailRawMessage("buyer@example.com", "Hi\r\nBcc: x@y.com", "body")
            fail("subject header injection must refuse")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        val raw = gmailRawMessage(
            "buyer@example.com", "দাম জানতে চাই", "Hello\nWorld",
        )
        val decoded = String(
            Base64.getUrlDecoder().decode(raw), Charsets.UTF_8,
        )
        assertTrue(decoded.startsWith("To: buyer@example.com\r\nSubject: =?UTF-8?B?"))
        assertTrue(decoded.endsWith("\r\n\r\nHello\nWorld"))
        // ASCII subject stays readable.
        assertEquals("Price list", encodeGmailSubjectHeader("Price list"))
    }

    @Test
    fun `calendar event time parse is strict and zone-aware`() {
        val dhaka = ZoneId.of("Asia/Dhaka")
        val naive = parseCalendarEventTime("2026-12-20T10:00:00", "start", dhaka)
        assertEquals("Asia/Dhaka", naive.first["timeZone"])
        val offset = parseCalendarEventTime(
            "2026-12-20T10:00:00+06:00", "start", dhaka,
        )
        assertEquals(naive.second, offset.second)
        val dateOnly = parseCalendarEventTime("2026-12-20", "start", dhaka)
        assertTrue(dateOnly.second < naive.second)
        try {
            parseCalendarEventTime("2026-02-30T10:00:00", "start", dhaka)
            fail("overflow date must refuse")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `deploy_site is coder-general only and side-effecting`() {
        assertTrue(ToolDefs.DEPLOY_SITE in ToolDefs.ALL_TOOL_NAMES)
        assertTrue(ToolDefs.DEPLOY_SITE in ToolDefs.SIDE_EFFECTING_TOOLS)
        val coder = ToolDefs.allowedNames(
            mode = AgentMode.CODER, includeBrowser = false,
            includeDelegate = false, includeWebSearch = false,
            includeGitHub = false, includeAskQuestion = false,
            includeDeploySite = true,
        )
        assertTrue(ToolDefs.DEPLOY_SITE in coder)
        val image = ToolDefs.allowedNames(
            mode = AgentMode.IMAGE, includeBrowser = false,
            includeDelegate = false, includeWebSearch = false,
            includeGitHub = false, includeAskQuestion = false,
            includeDeploySite = true,
        )
        assertFalse(ToolDefs.DEPLOY_SITE in image)
        val unwired = ToolDefs.allowedNames(
            mode = AgentMode.CODER, includeBrowser = false,
            includeDelegate = false, includeWebSearch = false,
            includeGitHub = false, includeAskQuestion = false,
        )
        assertFalse(ToolDefs.DEPLOY_SITE in unwired)
        assertNotNull(ToolDefs.deploySiteTool())
    }

    @Test
    fun `worker verify collector skips secrets and deps, needs package json`() {
        val root = File(tmp.root, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/App.tsx").writeText("export default null")
        File(root, ".env").writeText("SECRET=1")
        File(root, "node_modules").mkdirs()
        File(root, "node_modules/x.js").writeText("x")
        assertNull(WorkerVerifyFiles.collect(root))
        File(root, "package.json").writeText("{}")
        val files = WorkerVerifyFiles.collect(root)
        assertNotNull(files)
        assertEquals(
            setOf("package.json", "src/App.tsx"),
            files!!.map { it.path }.toSet(),
        )
    }

    @Test
    fun `transcript cache never serves an externally changed file`() {
        val dir = File(tmp.root, "chat")
        val store = SessionStore(dir)
        val session = store.createSession(title = "Shop")
        fun msg(id: String, content: String) = ChatMessage(
            id = id, sessionId = session.id,
            role = MessageRole.USER, content = content,
        )
        store.appendMessage(msg("m-1", "hello"))
        store.appendMessage(msg("m-2", "world"))
        assertEquals(2, store.messages(session.id).size)
        // External rewrite (another process / repair): different
        // length + mtime + stale .gen must miss the cache.
        val messageFile = dir.listFiles()!!.first {
            it.name.startsWith("messages-") && it.name.endsWith(".json")
        }
        val external = messageFile.readText().replace("world", "there!")
        Thread.sleep(5)
        messageFile.writeText(external)
        val reread = SessionStore(dir).messages(session.id)
        assertEquals("there!", reread.last().content)
        // Append after external change keeps both messages.
        SessionStore(dir).appendMessage(msg("m-3", "again"))
        assertEquals(3, SessionStore(dir).messages(session.id).size)
    }
}
