package com.farid.websitebuilder

import com.farid.websitebuilder.features.ProviderNavigation
import com.farid.websitebuilder.features.ProviderPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProviderSessionsTest {

    @Test
    fun presetsAreUniqueHttpsAndNamed() {
        val ids = ProviderPresets.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val names = ProviderPresets.ALL.map { it.displayName.lowercase() }
        assertEquals(names.size, names.toSet().size)
        for (preset in ProviderPresets.ALL) {
            assertTrue(preset.id, ProviderNavigation.isAllowed(preset.startUrl))
            assertTrue(preset.displayName.isNotBlank())
            assertNotNull(ProviderNavigation.hostOf(preset.startUrl))
        }
        // The providers the user asked for are all present.
        for (id in listOf(
            "muse", "chatgpt", "claude", "gemini",
            "deepseek", "grok", "perplexity", "kimi",
        )) {
            assertNotNull(id, ProviderPresets.byId(id))
        }
    }

    @Test
    fun geminiIsMarkedWebViewLoginBlocked() {
        val gemini = ProviderPresets.byId("gemini")
        assertNotNull(gemini)
        assertTrue(gemini!!.webViewLoginBlocked)
        assertNotNull(gemini.noteBn)
    }

    @Test
    fun forProviderMatchesIdAndDisplayName() {
        assertEquals("chatgpt", ProviderPresets.forProvider("ChatGPT")?.id)
        assertEquals("chatgpt", ProviderPresets.forProvider(" chatgpt ")?.id)
        assertEquals("muse", ProviderPresets.forProvider("MUSE")?.id)
        assertNull(ProviderPresets.forProvider("Google"))
        assertNull(ProviderPresets.forProvider(""))
        assertNull(ProviderPresets.forProvider("   "))
    }

    @Test
    fun profileNameIsDeterministicAndIsolatedPerSession() {
        assertTrue(
            ProviderPresets.profileNameFor("acct-abc123")
                .startsWith("provider-"),
        )
        // Sanitise-colliding ids must not share a profile.
        assertFalse(
            ProviderPresets.profileNameFor("a/b") ==
                ProviderPresets.profileNameFor("a-b"),
        )
        // Owner scope embedded in the id is recoverable.
        assertEquals(
            "abc123",
            ProviderPresets.ownerScopeOf("acct-abc123-xyz789"),
        )
        assertNull(ProviderPresets.ownerScopeOf("acct-xyz789"))
        assertEquals(
            ProviderPresets.profileNameFor("acct-abc123"),
            ProviderPresets.profileNameFor("acct-abc123"),
        )
        assertFalse(
            ProviderPresets.profileNameFor("acct-one") ==
                ProviderPresets.profileNameFor("acct-two"),
        )
        // Unsafe characters never reach the profile store.
        val name = ProviderPresets.profileNameFor("a/b c:d")
        assertTrue(name.all { it.isLetterOrDigit() || it in "._-" })
        try {
            ProviderPresets.profileNameFor("  ")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        // Generated id shape: acct-<scope>-<12 hex, no hyphen>
        assertEquals(
            "abc123def456",
            ProviderPresets.ownerScopeOf(
                "acct-abc123def456-0123456789ab",
            ),
        )
    }

    @Test
    fun navigationAllowsHttpsProviderAndAuthHosts() {
        assertTrue(ProviderNavigation.isAllowed("https://chatgpt.com/"))
        assertTrue(
            ProviderNavigation.isAllowed(
                "https://auth.openai.com/authorize?x=1",
            ),
        )
        assertTrue(
            ProviderNavigation.isAllowed(
                "https://accounts.google.com/signin",
            ),
        )
        assertTrue(ProviderNavigation.isAllowed("about:blank"))
        assertEquals(
            "chatgpt.com",
            ProviderNavigation.hostOf("https://ChatGPT.com/c/123"),
        )
    }

    @Test
    fun navigationBlocksDangerousSchemesAndShapes() {
        for (url in listOf(
            "http://chatgpt.com/",
            "javascript:alert(1)",
            "data:text/html,<script>1</script>",
            "file:///etc/passwd",
            "content://com.example/1",
            "intent://scan#Intent;scheme=zxing;end",
            "blob:https://chatgpt.com/123",
            "https://user:pass@chatgpt.com/",
            "https://localhost/admin",
            "https://127.0.0.1/admin",
            "https://192.168.1.1/",
            "https://chatgpt.com:bad/",
            "https://chatgpt..com/",
            "https://0x7f.0.0.1/",
            "https://",
            "",
            "chatgpt.com",
        )) {
            assertFalse(url, ProviderNavigation.isAllowed(url))
        }
        assertNull(ProviderNavigation.hostOf("http://chatgpt.com/"))
        assertNull(ProviderNavigation.hostOf(null))
    }
}
