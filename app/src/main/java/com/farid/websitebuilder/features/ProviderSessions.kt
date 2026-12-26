package com.farid.websitebuilder.features

/**
 * Provider-wise login sessions (MusePrime-style presets), pure logic.
 *
 * Each preset is only a start URL for the provider's own website.
 * The actual login happens on that website inside an isolated
 * WebView profile (one profile per account session, see
 * ProviderLoginActivity). This file never sees a password, cookie
 * or token: there is deliberately NO cookie import/export, NO
 * credential field and NO automatic account rotation here or in
 * the UI. Switching accounts is always a manual tap by the user,
 * and a limited account falls back to the user's own API key /
 * free lane (see decideRoute), never to another account.
 */

data class ProviderPreset(
    /** Stable id stored in AccountSession.provider via [displayName]. */
    val id: String,
    val displayName: String,
    /** HTTPS start page where the user logs in on the provider site. */
    val startUrl: String,
    /**
     * True when the provider's login is known to be blocked inside
     * an embedded WebView (Google sign-in: disallowed_useragent).
     * The UI must warn and offer the real browser instead.
     */
    val webViewLoginBlocked: Boolean = false,
    /** Bengali note shown before opening, or null. */
    val noteBn: String? = null,
)

object ProviderPresets {
    val ALL: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "muse",
            displayName = "Muse",
            startUrl = "https://muse.ai/",
        ),
        ProviderPreset(
            id = "chatgpt",
            displayName = "ChatGPT",
            startUrl = "https://chatgpt.com/",
            noteBn = "Google দিয়ে login আটকালে email দিয়ে login করুন, " +
                "অথবা browser-এ খুলুন।",
        ),
        ProviderPreset(
            id = "claude",
            displayName = "Claude",
            startUrl = "https://claude.ai/",
            noteBn = "Google দিয়ে login আটকালে email দিয়ে login করুন, " +
                "অথবা browser-এ খুলুন।",
        ),
        ProviderPreset(
            id = "gemini",
            displayName = "Gemini",
            startUrl = "https://gemini.google.com/",
            webViewLoginBlocked = true,
            noteBn = "Google app-এর ভেতরের WebView-তে Google login " +
                "বন্ধ করে দিয়েছে, তাই Gemini এখানে login হবে না। " +
                "Browser-এ খুলে ব্যবহার করুন; app-এর chat-এ Gemini " +
                "API key দিয়েই কাজ চলবে।",
        ),
        ProviderPreset(
            id = "deepseek",
            displayName = "DeepSeek",
            startUrl = "https://chat.deepseek.com/",
        ),
        ProviderPreset(
            id = "grok",
            displayName = "Grok",
            startUrl = "https://grok.com/",
        ),
        ProviderPreset(
            id = "perplexity",
            displayName = "Perplexity",
            startUrl = "https://www.perplexity.ai/",
        ),
        ProviderPreset(
            id = "kimi",
            displayName = "Kimi",
            startUrl = "https://www.kimi.com/",
        ),
    )

    fun byId(id: String): ProviderPreset? =
        ALL.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    /**
     * Matches a stored AccountSession.provider value (free text in
     * older versions) to a preset by id or display name.
     */
    fun forProvider(provider: String): ProviderPreset? {
        val value = provider.trim()
        if (value.isEmpty()) return null
        return ALL.firstOrNull {
            it.id.equals(value, ignoreCase = true) ||
                it.displayName.equals(value, ignoreCase = true)
        }
    }

    /**
     * WebView profile name for one account session: a hash of the
     * full session id, so distinct ids can never collide after
     * sanitising/truncation, and no label/email/uid appears in it.
     * Session ids created by the UI embed the owner scope, so a
     * different app account's sessions hash to different profiles.
     */
    fun profileNameFor(sessionId: String): String {
        val id = sessionId.trim()
        require(id.isNotEmpty()) { "session id is empty" }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8))
        return "provider-" +
            digest.take(12).joinToString("") { "%02x".format(it) }
    }

    /** Owner scope embedded in a UI-created session id, or null. */
    fun ownerScopeOf(sessionId: String): String? {
        val parts = sessionId.trim().split("-")
        // acct-<scope>-<random>
        return if (parts.size >= 3 && parts[0] == "acct" &&
            parts[1].isNotEmpty() && parts[2].isNotEmpty()
        ) parts[1] else null
    }
}

/**
 * Navigation policy for the provider login WebView.
 *
 * Allowed: https pages (providers redirect through their own auth
 * domains, so hosts are not pinned; the toolbar always shows the
 * current host so the user can see where they are typing), plus
 * about:blank for popup bootstrapping. Everything else — http
 * downgrade, javascript:, data:, file:, content:, intent:,
 * blob:, URLs with embedded credentials — is blocked.
 */
object ProviderNavigation {
    fun isAllowed(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        if (value.equals("about:blank", ignoreCase = true)) return true
        val schemeEnd = value.indexOf("://")
        if (schemeEnd <= 0) return false
        val scheme = value.substring(0, schemeEnd).lowercase()
        if (scheme != "https") return false
        val rest = value.substring(schemeEnd + 3)
        if (rest.isEmpty()) return false
        // Authority is up to the first /, ? or #.
        val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty()) return false
        // Embedded credentials (user:pass@host) are a phishing shape.
        if (authority.contains('@')) return false
        val host = authority.substringBefore(':')
        if (host.isEmpty()) return false
        if (host.any { it.isWhitespace() || it.isISOControl() }) return false
        // A real provider/auth host contains a dot; bare words and
        // localhost-style names are not provider pages.
        if (!host.contains('.')) return false
        if (host.startsWith('.') || host.endsWith('.')) return false
        if (host.contains("..")) return false
        // IP-literal hosts (loopback/LAN) are never provider pages.
        val labels = host.split('.')
        if (labels.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }) {
            return false
        }
        if (labels.any { it.startsWith("0x", ignoreCase = true) }) {
            return false
        }
        if (host.startsWith('[')) return false
        // Port, when present, must be numeric and in range.
        val port = authority.substringAfter(':', "")
        if (port.isNotEmpty()) {
            val number = port.toIntOrNull() ?: return false
            if (number !in 1..65535) return false
        }
        return true
    }

    /** Host shown in the toolbar, or null when not an https URL. */
    fun hostOf(url: String?): String? {
        val value = url?.trim().orEmpty()
        if (!isAllowed(value)) return null
        if (value.equals("about:blank", ignoreCase = true)) return null
        val rest = value.substringAfter("://")
        return rest.takeWhile { it != '/' && it != '?' && it != '#' }
            .substringBefore(':')
            .lowercase()
    }
}
