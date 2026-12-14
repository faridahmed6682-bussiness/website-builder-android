package com.farid.websitebuilder

import com.farid.websitebuilder.chat.ToolDefs
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyProvider
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Jina AI reader fallback for web_fetch: reader-URL building, the
 * SSRF/private-URL guards (identical to web_fetch — a refused URL
 * must never be handed to r.jina.ai), the optional Jina key provider
 * entry, and the unchanged confirmation policy (same tool, same
 * gate; the fallback is internal to web_fetch).
 */
class JinaReaderTest {

    // -- URL building ---------------------------------------------------

    @Test
    fun readerUrlWrapsPublicHttpsUrl() {
        assertEquals(
            "https://r.jina.ai/https://example.com/article",
            Wiring.jinaReaderUrl("https://example.com/article"),
        )
        // Path, query and port are preserved exactly.
        assertEquals(
            "https://r.jina.ai/https://example.com:8443/a/b?x=1&y=2",
            Wiring.jinaReaderUrl("https://example.com:8443/a/b?x=1&y=2"),
        )
        // Surrounding whitespace is trimmed, like the direct fetch.
        assertEquals(
            "https://r.jina.ai/https://example.com/",
            Wiring.jinaReaderUrl("  https://example.com/  "),
        )
    }

    @Test
    fun readerUrlStripsFragment() {
        // A fragment would bind to the r.jina.ai URL, not the target.
        assertEquals(
            "https://r.jina.ai/https://example.com/page?a=1",
            Wiring.jinaReaderUrl("https://example.com/page?a=1#section"),
        )
        // An encoded '#' is path data, not a fragment, and stays.
        assertEquals(
            "https://r.jina.ai/https://example.com/a%23b",
            Wiring.jinaReaderUrl("https://example.com/a%23b"),
        )
    }

    // -- Guards: same refusals as web_fetch -----------------------------

    @Test
    fun readerUrlRefusesNonHttpsAndCredentialledUrls() {
        assertNull(Wiring.jinaReaderUrl("http://example.com/"))
        assertNull(Wiring.jinaReaderUrl("file:///etc/passwd"))
        assertNull(Wiring.jinaReaderUrl("ftp://example.com/file"))
        assertNull(Wiring.jinaReaderUrl("https://user:pass@example.com/"))
        assertNull(Wiring.jinaReaderUrl("https://user@example.com/"))
        assertNull(Wiring.jinaReaderUrl("example.com/no-scheme"))
        assertNull(Wiring.jinaReaderUrl(""))
        assertNull(Wiring.jinaReaderUrl("   "))
        assertNull(Wiring.jinaReaderUrl("not a url"))
    }

    @Test
    fun readerUrlRefusesPrivateAndLocalHosts() {
        for (url in listOf(
            "https://127.0.0.1/admin",
            "https://127.1/admin",
            "https://0x7f000001/admin",
            "https://2130706433/admin",
            "https://10.0.0.5/",
            "https://172.16.0.5/",
            "https://192.168.1.1/router",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/",
            "https://localhost:8443/",
            "https://printer.local/",
            "https://service.internal/",
            "https://intranet/",
        )) {
            assertNull("$url must never reach the reader", Wiring.jinaReaderUrl(url))
        }
    }

    @Test
    fun readerUrlGuardMatchesFetchGuard() {
        // Parity: every URL web_fetch refuses is refused for the
        // reader too, and every fetchable public URL wraps. The one
        // deliberate exception is r.jina.ai itself (no double wrap).
        for (url in listOf(
            "https://example.com/page",
            "https://sub.example.co.uk/a?b=c",
            "http://example.com/",
            "https://user:pass@example.com/",
            "https://127.0.0.1/",
            "https://192.168.0.1/",
            "https://localhost/",
            "file:///etc/passwd",
        )) {
            val guardRefuses =
                Wiring.fetchGuardError(URI(url), "web_fetch") != null
            assertEquals(
                "$url guard parity",
                guardRefuses,
                Wiring.jinaReaderUrl(url) == null,
            )
        }
    }

    @Test
    fun readerUrlRefusesAlreadyReaderAndOverlongUrls() {
        assertNull(
            Wiring.jinaReaderUrl("https://r.jina.ai/https://example.com/"),
        )
        assertNull(Wiring.jinaReaderUrl("https://R.JINA.AI/https://example.com/"))
        // Over the web_fetch schema's 2048-char url cap.
        val overlong = "https://example.com/" + "a".repeat(2_048)
        assertNull(Wiring.jinaReaderUrl(overlong))
    }

    // -- Optional Jina key in Keys --------------------------------------

    @Test
    fun jinaKeyProviderDetectionAndShape() {
        val fakeKey = "jina_" + "A".repeat(40)
        assertEquals(KeyProvider.JINA, KeyCodec.detectProvider(fakeKey))
        assertEquals(KeyProvider.JINA, KeyProvider.fromId("jina"))
        assertEquals(KeyProvider.JINA, KeyProvider.fromId(" Jina "))
        assertEquals("Jina AI", KeyProvider.JINA.displayName)
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.JINA, fakeKey))
        // A model key is not a Jina key and vice versa.
        assertFalse(
            KeyCodec.looksWellFormed(KeyProvider.JINA, "gsk_" + "A".repeat(40)),
        )
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.JINA, "jina_short"))
        // Hint is the provider prefix only, never secret characters.
        assertEquals("jina_", KeyCodec.hintFor(KeyProvider.JINA, fakeKey))
    }

    // -- Confirmation policy unchanged ----------------------------------

    @Test
    fun webFetchConfirmationPolicyUnchangedByFallback() {
        fun args(json: String) = Json.parse(json).asObject()!!
        // Ordinary page fetch: no confirmation, reader fallback or not.
        assertFalse(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args("""{"url":"https://example.com/article"}"""),
            ),
        )
        // Long query string still gates as an exfiltration channel —
        // it would also be the URL handed to the reader on fallback.
        val longQuery = "https://example.com/?q=" + "a".repeat(100)
        assertTrue(
            ToolDefs.requiresConfirmation(
                ToolDefs.WEB_FETCH,
                args("""{"url":"$longQuery"}"""),
            ),
        )
    }
}
