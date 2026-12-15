package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.connectors.ConnectorDef
import com.farid.websitebuilder.connectors.ConnectorStatus
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.GoogleAuthException
import com.farid.websitebuilder.connectors.GoogleTools
import com.farid.websitebuilder.connectors.excessGrantedScopes
import com.farid.websitebuilder.connectors.extractGoogleDocText
import com.farid.websitebuilder.connectors.formatSheetValues
import com.farid.websitebuilder.connectors.googleDocProbeUrl
import com.farid.websitebuilder.connectors.googleExcessGrantedScopes
import com.farid.websitebuilder.connectors.googleSheetProbeUrl
import com.farid.websitebuilder.connectors.googleToolConnectorIds
import com.farid.websitebuilder.connectors.isGoogleProbeNotFound
import com.farid.websitebuilder.connectors.isValidGoogleFileId
import com.farid.websitebuilder.connectors.isValidSheetRange
import com.farid.websitebuilder.connectors.parseGoogleDocId
import com.farid.websitebuilder.connectors.parseGoogleSheetId
import com.farid.websitebuilder.connectors.quoteSheetTitle
import com.farid.websitebuilder.connectors.resolveGoogleClientId
import com.farid.websitebuilder.connectors.sheetCellText
import com.farid.websitebuilder.core.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S9: Google Docs/Sheets read-only connectors (by ID/URL only,
 * no Drive widening), excess-scope fence for them, the
 * BuildConfig client-id default (paste override kept), and the
 * google_docs_read / google_sheets_read tool wiring.
 */
class SliceS9DocsSheetsTest {

    private val docId = "1AbC_dEf-0123456789AbC_dEf-0123456789AbCd"
    private val sheetId = "1XyZ_abc-9876543210XyZ_abc-9876543210XyZa"

    @Test
    fun `docs connector is google read-write and sheets readonly only`() {
        assertTrue(Connectors.GOOGLE_DOCS.isGoogle)
        assertTrue(Connectors.GOOGLE_SHEETS.isGoogle)
        assertTrue("google_docs" in ConnectorDef.GOOGLE_IDS)
        assertTrue("google_sheets" in ConnectorDef.GOOGLE_IDS)
        // docs_create needs the write half; documents supersedes
        // documents.readonly (old grants need reconnect).
        assertEquals(
            listOf("https://www.googleapis.com/auth/documents"),
            Connectors.GOOGLE_DOCS.scopes,
        )
        assertEquals(
            listOf("https://www.googleapis.com/auth/spreadsheets.readonly"),
            Connectors.GOOGLE_SHEETS.scopes,
        )
        // No Drive scope sneaks in to fake list/search.
        for (def in listOf(Connectors.GOOGLE_DOCS, Connectors.GOOGLE_SHEETS)) {
            assertTrue(def.scopes.none { "drive" in it })
            assertTrue(def.available)
            assertTrue(def in Connectors.ALL)
            assertEquals(def, Connectors.byId(def.id))
            // Same redirect derivation as every Google connector.
            assertTrue(
                def.redirectUriFor(
                    "123456789012-abc123.apps.googleusercontent.com",
                )!!.endsWith("/oauth2redirect/" + def.id),
            )
        }
    }

    @Test
    fun `excess scope fence covers docs and sheets write and drive`() {
        val docsWrite =
            "https://www.googleapis.com/auth/documents"
        assertTrue(
            googleExcessGrantedScopes(Connectors.GOOGLE_DOCS, docsWrite)
                .isEmpty(),
        )
        // Short-form echo is not excess.
        assertTrue(
            googleExcessGrantedScopes(
                Connectors.GOOGLE_DOCS, "documents",
            ).isEmpty(),
        )
        for (excess in listOf(
            "https://www.googleapis.com/auth/documents.readonly",
            "https://www.googleapis.com/auth/drive.readonly",
            "https://www.googleapis.com/auth/drive.file",
            "https://www.googleapis.com/auth/spreadsheets.readonly",
        )) {
            assertEquals(
                listOf(excess),
                googleExcessGrantedScopes(
                    Connectors.GOOGLE_DOCS, "$docsWrite $excess",
                ),
            )
        }
        val sheetsReadonly =
            "https://www.googleapis.com/auth/spreadsheets.readonly"
        assertTrue(
            googleExcessGrantedScopes(
                Connectors.GOOGLE_SHEETS, sheetsReadonly,
            ).isEmpty(),
        )
        for (excess in listOf(
            "https://www.googleapis.com/auth/spreadsheets",
            "https://www.googleapis.com/auth/drive",
            "https://www.googleapis.com/auth/documents.readonly",
        )) {
            assertEquals(
                listOf(excess),
                excessGrantedScopes(
                    Connectors.GOOGLE_SHEETS,
                    listOf(sheetsReadonly, excess),
                ),
            )
        }
    }

    @Test
    fun `doc and sheet ids parse from bare id and links only`() {
        assertEquals(docId, parseGoogleDocId(docId))
        assertEquals(docId, parseGoogleDocId("  $docId  "))
        assertEquals(
            docId,
            parseGoogleDocId(
                "https://docs.google.com/document/d/$docId/edit?usp=sharing",
            ),
        )
        assertEquals(
            docId,
            parseGoogleDocId(
                "https://docs.google.com/document/u/0/d/$docId/edit",
            ),
        )
        assertEquals(
            docId,
            parseGoogleDocId(
                "https://drive.google.com/file/d/$docId/view",
            ),
        )
        assertEquals(sheetId, parseGoogleSheetId(sheetId))
        assertEquals(
            sheetId,
            parseGoogleSheetId(
                "https://docs.google.com/spreadsheets/d/$sheetId/edit#gid=0",
            ),
        )
        // Wrong kind, wrong host, cleartext, junk: never guessed.
        assertNull(
            parseGoogleDocId(
                "https://docs.google.com/spreadsheets/d/$sheetId/edit",
            ),
        )
        assertNull(
            parseGoogleSheetId(
                "https://docs.google.com/document/d/$docId/edit",
            ),
        )
        assertNull(
            parseGoogleDocId(
                "https://docs.google.com.evil.example/document/d/$docId/edit",
            ),
        )
        assertNull(
            parseGoogleDocId("http://docs.google.com/document/d/$docId/edit"),
        )
        assertNull(parseGoogleDocId("not a doc"))
        assertNull(parseGoogleDocId(""))
        assertNull(parseGoogleSheetId("Sheet1"))
        assertFalse(isValidGoogleFileId("short"))
        assertFalse(isValidGoogleFileId("has/slash/0123456789"))
        assertTrue(isValidGoogleFileId(docId))
    }

    @Test
    fun `doc text extraction walks paragraphs and tables`() {
        val document = mapOf(
            "title" to "Notes",
            "body" to mapOf(
                "content" to listOf(
                    mapOf(
                        "paragraph" to mapOf(
                            "elements" to listOf(
                                mapOf(
                                    "textRun" to mapOf(
                                        "content" to "Hello ",
                                    ),
                                ),
                                mapOf(
                                    "textRun" to mapOf(
                                        "content" to "world\n",
                                    ),
                                ),
                            ),
                        ),
                    ),
                    mapOf(
                        "table" to mapOf(
                            "tableRows" to listOf(
                                mapOf(
                                    "tableCells" to listOf(
                                        mapOf(
                                            "content" to listOf(
                                                mapOf(
                                                    "paragraph" to mapOf(
                                                        "elements" to listOf(
                                                            mapOf(
                                                                "textRun" to mapOf(
                                                                    "content" to "A1\n",
                                                                ),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        ),
                                        mapOf(
                                            "content" to listOf(
                                                mapOf(
                                                    "paragraph" to mapOf(
                                                        "elements" to listOf(
                                                            mapOf(
                                                                "textRun" to mapOf(
                                                                    "content" to "B1\n",
                                                                ),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val text = extractGoogleDocText(document)
        assertTrue(text.startsWith("Hello world"))
        assertTrue("A1" in text)
        assertTrue("B1" in text)
        assertEquals("", extractGoogleDocText(emptyMap()))
    }

    @Test
    fun `sheet values format capped and cell text is safe`() {
        val rows = listOf(
            listOf("Name", "Qty"),
            listOf("Guard\tblade", "12\npcs"),
            listOf("Crochet", "3"),
        )
        val (text, truncated) = formatSheetValues(rows, 100, 20_000)
        assertFalse(truncated)
        assertEquals(
            "Name\tQty\nGuard blade\t12 pcs\nCrochet\t3",
            text,
        )
        val (capped, cappedTruncated) = formatSheetValues(rows, 2, 20_000)
        assertTrue(cappedTruncated)
        assertEquals(2, capped.lines().size)
        val (charCapped, charTruncated) =
            formatSheetValues(rows, 100, 10)
        assertTrue(charTruncated)
        assertTrue(charCapped.length <= 10)
        assertEquals("12", sheetCellText(12.0))
        assertEquals("1.5", sheetCellText(1.5))
        assertEquals("true", sheetCellText(true))
        assertEquals("", sheetCellText(null))
        assertEquals("'O''Brien'", quoteSheetTitle("O'Brien"))
        assertTrue(isValidSheetRange("Sheet1!A1:D50"))
        assertFalse(isValidSheetRange(""))
        assertFalse(isValidSheetRange("A1\nB2"))
    }

    @Test
    fun `verify probe urls are well formed and only 404 passes`() {
        assertTrue(googleDocProbeUrl().startsWith(
            "https://docs.googleapis.com/v1/documents/",
        ))
        assertTrue(googleSheetProbeUrl().startsWith(
            "https://sheets.googleapis.com/v4/spreadsheets/",
        ))
        assertTrue(
            isGoogleProbeNotFound(
                GoogleAuthException("not_found", false, "x"),
            ),
        )
        assertFalse(
            isGoogleProbeNotFound(
                GoogleAuthException("api_not_enabled", false, "x"),
            ),
        )
        assertFalse(
            isGoogleProbeNotFound(
                GoogleAuthException("insufficient_scope", true, "x"),
            ),
        )
    }

    @Test
    fun `built in client id is default and paste overrides`() {
        val builtIn = "123456789012-abc123.apps.googleusercontent.com"
        val pasted = "999999999999-xyz789.apps.googleusercontent.com"
        // No paste: built-in, so no double paste.
        assertEquals(builtIn, resolveGoogleClientId(null, builtIn))
        assertEquals(builtIn, resolveGoogleClientId("", builtIn))
        assertEquals(builtIn, resolveGoogleClientId("  ", builtIn))
        // Paste wins, normalised.
        assertEquals(
            pasted,
            resolveGoogleClientId(pasted.uppercase(), builtIn),
        )
        // No built-in (placeholder build): paste path as before.
        assertEquals(pasted, resolveGoogleClientId(pasted, ""))
        assertEquals(pasted, resolveGoogleClientId(pasted, null))
        assertNull(resolveGoogleClientId(null, ""))
        assertNull(resolveGoogleClientId(null, null))
        assertNull(resolveGoogleClientId(" ", " "))
    }

    @Test
    fun `docs sheets tools advertised only when connected`() {
        assertEquals(
            setOf(GoogleTools.GOOGLE_DOCS_READ, GoogleTools.DOCS_CREATE),
            GoogleTools.toolDefs(setOf("google_docs"))
                .map { it.name }.toSet(),
        )
        assertEquals(
            setOf(GoogleTools.GOOGLE_SHEETS_READ),
            GoogleTools.toolDefs(setOf("google_sheets"))
                .map { it.name }.toSet(),
        )
        assertEquals(
            "google_docs",
            GoogleTools.connectorIdFor(GoogleTools.GOOGLE_DOCS_READ),
        )
        assertEquals(
            "google_sheets",
            GoogleTools.connectorIdFor(GoogleTools.GOOGLE_SHEETS_READ),
        )
        assertTrue(GoogleTools.GOOGLE_DOCS_READ in GoogleTools.TOOL_NAMES)
        assertTrue(GoogleTools.GOOGLE_SHEETS_READ in GoogleTools.TOOL_NAMES)
        // ToolDefs mirror: advertised == dispatchable == private read.
        assertTrue(ToolDefs.GOOGLE_DOCS_READ in ToolDefs.GOOGLE_TOOLS)
        assertTrue(ToolDefs.GOOGLE_SHEETS_READ in ToolDefs.GOOGLE_TOOLS)
        assertTrue(ToolDefs.GOOGLE_DOCS_READ in ToolDefs.PRIVATE_READ_TOOLS)
        assertTrue(ToolDefs.GOOGLE_SHEETS_READ in ToolDefs.PRIVATE_READ_TOOLS)
        assertFalse(ToolDefs.GOOGLE_DOCS_READ in ToolDefs.SIDE_EFFECTING_TOOLS)
        assertFalse(ToolDefs.GOOGLE_SHEETS_READ in ToolDefs.SIDE_EFFECTING_TOOLS)
        assertEquals(
            setOf("document_id_or_url", "max_chars"),
            ToolDefs.ARG_KEYS[ToolDefs.GOOGLE_DOCS_READ],
        )
        assertEquals(
            setOf("spreadsheet_id_or_url", "range", "max_rows"),
            ToolDefs.ARG_KEYS[ToolDefs.GOOGLE_SHEETS_READ],
        )
        // Verified-only advertisement, like every Google tool.
        fun status(id: String, verified: Boolean) = ConnectorStatus(
            connectorId = id, connected = true, verified = verified,
        )
        assertEquals(
            setOf("google_docs"),
            googleToolConnectorIds(
                mapOf(
                    "google_docs" to status("google_docs", true),
                    "google_sheets" to status("google_sheets", false),
                ),
            ),
        )
    }

    @Test
    fun `tool argument validation covers docs and sheets`() {
        fun valid(name: String, json: String) =
            AgentToolPolicy.validateArguments(
                name,
                Json.parse(json).asObject()!!,
            )
        assertNull(valid(
            ToolDefs.GOOGLE_DOCS_READ,
            """{"document_id_or_url":"$docId","max_chars":8000}""",
        ))
        assertNotNull(valid(ToolDefs.GOOGLE_DOCS_READ, """{}"""))
        assertNotNull(valid(
            ToolDefs.GOOGLE_DOCS_READ,
            """{"document_id_or_url":"$docId","max_chars":10}""",
        ))
        assertNotNull(valid(
            ToolDefs.GOOGLE_DOCS_READ,
            """{"document_id_or_url":"$docId","bogus":1}""",
        ))
        assertNull(valid(
            ToolDefs.GOOGLE_SHEETS_READ,
            """{"spreadsheet_id_or_url":"$sheetId",""" +
                """"range":"Sheet1!A1:D50","max_rows":100}""",
        ))
        assertNotNull(valid(ToolDefs.GOOGLE_SHEETS_READ, """{}"""))
        assertNotNull(valid(
            ToolDefs.GOOGLE_SHEETS_READ,
            """{"spreadsheet_id_or_url":"$sheetId","max_rows":9999}""",
        ))
        assertNotNull(valid(
            ToolDefs.GOOGLE_SHEETS_READ,
            """{"spreadsheet_id_or_url":"$sheetId","range":42}""",
        ))
    }
}
