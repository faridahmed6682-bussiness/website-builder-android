package com.farid.websitebuilder

import com.farid.websitebuilder.chat.AgentToolPolicy
import com.farid.websitebuilder.connectors.containsSecretMaterial
import com.farid.websitebuilder.connectors.redactSecrets
import com.farid.websitebuilder.ui.PreviewConsoleLog
import com.farid.websitebuilder.ui.scrubActivityText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Console/activity scrub parity: [scrubActivityText] (the preview
 * console + activity feed scrub) must fence every shape the
 * engine/GitHub redactors fence — the shared union hoisted into
 * SecretShapes — including the value after an
 * `Authorization: Token …` scheme, which the assignment pass used
 * to leave behind. All fixtures are fake, built by concatenation.
 */
class ConsoleScrubRedactionTest {

    private val tail = "a1B2c3D4e5F6g7H8i9J0k1L2"

    /** Bare provider shapes the scrub used to leak. */
    private val bareShapes: List<String> = listOf(
        "sbp_" + tail, // Supabase PAT
        "rnd_" + tail, // Render
        "ya29." + tail + ".extraSegment", // Google OAuth
        "sk_live_" + tail, // Stripe secret
        "rk_test_" + tail, // Stripe restricted
        "whsec_" + tail, // Stripe webhook
        "SG." + tail + "." + tail, // SendGrid
        "123456789:AA" + "a1_-".repeat(9), // Telegram bot
        "https://hooks.slack.com/services/T00000000/B00000000/" + tail,
        "xapp-1-" + tail, // Slack app token
        "https://discord.com/api/webhooks/123456789012345678/" + tail,
        "dckr_pat_" + tail, // Docker
        "sq0atp-" + tail, // Square
        "sq0csp-" + tail, // Square
        "shpat_" + tail, // Shopify
        "lin_api_" + tail, // Linear
        "AccountKey=" + tail + tail + "==", // Azure
        "nvapi-" + tail + "m3N4", // NVIDIA
        "pplx-" + tail + "m3N4", // Perplexity
        "r8_" + tail + "m3N4", // Replicate
        "csk-" + tail, // Cerebras
        "dop_v1_" + tail + "m3N4o5P6q7R8", // DigitalOcean
    )

    @Test
    fun scrubMasksEveryBareProviderShape() {
        for (shape in bareShapes) {
            val out = scrubActivityText("console: key $shape end")
            assertFalse("scrub leaked $shape: $out", out.contains(shape))
            assertFalse(
                "scrub leaked secret tail for $shape: $out",
                out.contains(tail),
            )
            assertTrue(out.startsWith("console: key "))
            assertTrue(out.endsWith(" end"))
        }
    }

    @Test
    fun previewConsoleLogMasksEveryBareProviderShape() {
        PreviewConsoleLog.clear()
        try {
            for (shape in bareShapes) {
                val entry = PreviewConsoleLog.add(
                    "error",
                    "boom $shape",
                    projectKey = "/p/console-scrub",
                )
                assertFalse(entry.message.contains(shape))
                assertFalse(entry.message.contains(tail))
                assertFalse(entry.format().contains(tail))
            }
            assertFalse(PreviewConsoleLog.recentText().contains(tail))
        } finally {
            PreviewConsoleLog.clear()
        }
    }

    @Test
    fun sharedShapesReachEveryRedactor() {
        // Hoisted to SecretShapes.ALL, so the engine and GitHub
        // surfaces fence the same union the scrub now does.
        for (shape in bareShapes) {
            assertFalse(
                "AgentToolPolicy leaked $shape",
                AgentToolPolicy.redactSecrets("k $shape").contains(tail),
            )
            assertFalse(
                "GitHubFence leaked $shape",
                redactSecrets("k $shape").contains(tail),
            )
            assertTrue(
                "containsSecretMaterial missed $shape",
                containsSecretMaterial("k $shape"),
            )
        }
    }

    @Test
    fun scrubMasksAuthorizationSchemeValues() {
        val secret = "RealSecretValue123456"
        for (scheme in listOf(
            "Token", "Bearer", "Basic", "OAuth", "ApiKey",
            "API-Key", "Hawk", "Signature", "Negotiate", "NTLM",
        )) {
            val out = scrubActivityText(
                "Authorization: $scheme $secret done",
            )
            assertFalse("$scheme value leaked: $out", out.contains(secret))
            // Label kept, value masked once — no double mask from
            // the assignment pass eating the scheme word.
            assertEquals("Authorization: $scheme ••• done", out)
        }
        // Lowercase header/scheme and `=` separator (env style).
        val lower = scrubActivityText("authorization=token $secret")
        assertFalse(lower.contains(secret))
        // Scheme-less long value.
        val bare = scrubActivityText("Authorization: $secret done")
        assertFalse(bare.contains(secret))
        // Quoted JSON value carrying a scheme.
        val json = scrubActivityText(
            "{\"Authorization\": \"Token $secret\"}",
        )
        assertFalse(json.contains(secret))
        // Bare Bearer with no Authorization label still masks.
        val bearer = scrubActivityText("sent Bearer $secret ok")
        assertFalse(bearer.contains(secret))
        assertTrue(bearer.contains("Bearer •••"))
    }

    @Test
    fun scrubMasksDigestParameterValues() {
        val out = scrubActivityText(
            "Authorization: Digest username=\"admin\", " +
                "response=\"0123abcd5678efgh\", nonce=\"noncevalue99\" x",
        )
        assertFalse(out.contains("0123abcd5678efgh"))
        assertFalse(out.contains("noncevalue99"))
        assertFalse(out.contains("admin"))
        assertEquals("Authorization: Digest ••• x", out)
    }

    @Test
    fun scrubMasksSessionCookieHeader() {
        val secret = "sessionvalue123456"
        val out = scrubActivityText(
            "Cookie: theme=dark; session=$secret; lang=bn",
        )
        assertFalse(out.contains(secret))
    }

    @Test
    fun scrubLeavesOrdinaryTextAndShortLookalikes() {
        val plain = "build finished in 3s, 12 files changed"
        assertEquals(plain, scrubActivityText(plain))
        // Below the shared length floors: not keys.
        val short = "sbp_short rnd_tiny whsec_small"
        assertEquals(short, scrubActivityText(short))
    }
}
