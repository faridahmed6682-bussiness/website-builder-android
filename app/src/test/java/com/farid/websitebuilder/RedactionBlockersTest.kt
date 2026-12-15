package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.connectors.containsSecretMaterial
import com.farid.websitebuilder.connectors.redactSecrets
import com.farid.websitebuilder.core.SecretShapes
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.keys.BulkKeyEntry
import com.farid.websitebuilder.ui.PreviewConsoleLog
import com.farid.websitebuilder.ui.scrubActivityText
import com.farid.websitebuilder.ui.secretMaterialInBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Redaction blockers: slice tool results must be secret-redacted
 * before they reach the slice provider (B1), and the Gemini `AQ.…`
 * / Jina `jina_…` key shapes must be known to every redactor (B2).
 * All key fixtures are fake, built by concatenation.
 */
class RedactionBlockersTest {

    private val fakeAq = "AQ." + "Ab1_-".repeat(6)
    private val fakeJina = "jina_" + "Cd2_-".repeat(6)
    private val fakeYa29 = "ya29." + "Ef3_-".repeat(6)
    private val fakeGocspx = "GOCSPX-" + "Gh4_-".repeat(6)

    @Test
    fun sharedShapesMatchBareKeysOnly() {
        assertTrue(SecretShapes.GEMINI_AQ_KEY.containsMatchIn(fakeAq))
        assertTrue(SecretShapes.JINA_KEY.containsMatchIn(fakeJina))
        assertTrue(
            SecretShapes.GOOGLE_OAUTH_ACCESS_TOKEN
                .containsMatchIn(fakeYa29),
        )
        assertTrue(
            SecretShapes.GOOGLE_CLIENT_SECRET
                .containsMatchIn(fakeGocspx),
        )
        // Too short: not a key. Glued to a word character: still
        // caught, like the AIza patterns (no word boundary).
        assertFalse(SecretShapes.GEMINI_AQ_KEY.containsMatchIn("AQ.short"))
        assertFalse(SecretShapes.JINA_KEY.containsMatchIn("jina_short"))
        assertFalse(
            SecretShapes.GOOGLE_OAUTH_ACCESS_TOKEN
                .containsMatchIn("ya29.short"),
        )
        assertFalse(
            SecretShapes.GOOGLE_CLIENT_SECRET
                .containsMatchIn("GOCSPX-short"),
        )
        assertTrue(
            SecretShapes.GEMINI_AQ_KEY.containsMatchIn("x" + fakeAq),
        )
        assertTrue(
            SecretShapes.JINA_KEY.containsMatchIn("my" + fakeJina),
        )
        assertTrue(
            SecretShapes.GOOGLE_OAUTH_ACCESS_TOKEN
                .containsMatchIn("x" + fakeYa29),
        )
        assertTrue(
            SecretShapes.GOOGLE_CLIENT_SECRET
                .containsMatchIn("x" + fakeGocspx),
        )
    }

    @Test
    fun agentToolPolicyRedactsBareAqJinaAndGoogleShapes() {
        val out = AgentToolPolicy.redactSecrets(
            "gemini $fakeAq jina $fakeJina google $fakeYa29 $fakeGocspx end",
        )
        assertFalse(out.contains(fakeAq))
        assertFalse(out.contains(fakeJina))
        assertFalse(out.contains(fakeYa29))
        assertFalse(out.contains(fakeGocspx))
        assertTrue(out.contains("[redacted]"))
    }

    @Test
    fun gitHubFenceRefusesAndRedactsBareAqAndJina() {
        for (fake in listOf(fakeAq, fakeJina)) {
            assertTrue(containsSecretMaterial("key: $fake"))
            assertFalse(redactSecrets("key: $fake").contains(fake))
        }
    }

    @Test
    fun activityScrubMasksBareAqJinaAndGoogleShapes() {
        val out = scrubActivityText(
            "gemini $fakeAq jina $fakeJina google $fakeYa29 $fakeGocspx",
        )
        assertFalse(out.contains(fakeAq))
        assertFalse(out.contains(fakeJina))
        assertFalse(out.contains(fakeYa29))
        assertFalse(out.contains(fakeGocspx))
    }

    @Test
    fun memoryStoreRefusesBareAqAndJina() {
        for (fake in listOf(fakeAq, fakeJina)) {
            try {
                MemoryToolStore.refuseSecrets("note $fake", "memory")
                fail("secret-shaped memory must be refused")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("Refusing"))
            }
        }
        // Ordinary prose still saves.
        MemoryToolStore.refuseSecrets("keys live in the Keys tab", "memory")
    }

    @Test
    fun projectExportScanCatchesBareAqAndJina() {
        for (fake in listOf(fakeAq, fakeJina)) {
            assertTrue(
                secretMaterialInBytes(
                    "const k = \"$fake\"".toByteArray(Charsets.UTF_8),
                    isEnvTemplate = false,
                ),
            )
        }
        assertFalse(
            secretMaterialInBytes(
                "const k = \"hello\"".toByteArray(Charsets.UTF_8),
                isEnvTemplate = false,
            ),
        )
    }

    @Test
    fun sliceToolResultIsRedactedBeforeTheWire() {
        // Success text and ERROR text take the same caller path.
        val ok = Wiring.sliceToolResultForWire(
            "file contents: $fakeAq and $fakeJina",
            cap = 16_000,
        )
        assertFalse(ok.contains(fakeAq))
        assertFalse(ok.contains(fakeJina))
        val err = Wiring.sliceToolResultForWire(
            "ERROR: provider echoed $fakeAq",
            cap = 16_000,
        )
        assertFalse(err.contains(fakeAq))
        // Cap still honoured, and a secret straddling the cap is
        // matched whole instead of leaking its in-cap prefix.
        val cap = 100
        val straddle = "x".repeat(cap - 5) + fakeAq + "y".repeat(50)
        val capped = Wiring.sliceToolResultForWire(straddle, cap)
        assertTrue(capped.length <= cap)
        assertFalse(capped.contains("AQ."))
        assertFalse(capped.contains(fakeAq.take(12)))
        // Clean text is untouched apart from the cap.
        assertEquals(
            "hello",
            Wiring.sliceToolResultForWire("hello", cap = 16_000),
        )
    }

    @Test
    fun bulkKeyEntryToStringNeverShowsToken() {
        val entry = BulkKeyEntry(fakeAq, "group@example.com")
        assertFalse(entry.toString().contains(fakeAq))
        assertTrue(entry.toString().contains("[redacted]"))
    }

    @Test
    fun previewConsoleLogScrubsBeforeStorageAndLogcat() {
        PreviewConsoleLog.clear()
        try {
            val entry = PreviewConsoleLog.add(
                "error",
                "boom $fakeAq $fakeJina",
                source = "app.js?token=$fakeJina",
                line = 3,
                projectKey = "/p/redact",
            )
            assertFalse(entry.message.contains(fakeAq))
            assertFalse(entry.message.contains(fakeJina))
            assertFalse(entry.format().contains(fakeAq))
            assertFalse(entry.format().contains(fakeJina))
            assertFalse(
                PreviewConsoleLog.recentText().contains(fakeAq),
            )
            // Hook entries are scrubbed and de-duplicated too.
            val added = PreviewConsoleLog.addHookEntries(
                listOf("error: hook $fakeAq", "error: hook $fakeAq"),
                projectKey = "/p/redact",
            )
            assertEquals(1, added)
            assertFalse(
                PreviewConsoleLog.recentText().contains(fakeAq),
            )
        } finally {
            PreviewConsoleLog.clear()
        }
    }
}
