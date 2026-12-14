package com.farid.websitebuilder.browser

import android.content.Context
import java.net.IDN
import java.net.URI

/**
 * "Always allow this site" list for agent browsing, per signed-in uid.
 *
 * An entry is one exact origin (`https://host` or `https://host:443`,
 * stored normalised without the default port). Only public https
 * origins on the standard port can ever be always-allowed: cleartext,
 * private/LAN, single-label and nonstandard-port origins keep needing
 * the per-action confirmation in [BrowserController] and are refused
 * here, so a stored entry can never become a standing LAN allowance.
 * Subdomains are NOT covered by a parent entry (`www.example.com`
 * needs its own approval) — the approval dialog names the exact site.
 *
 * This list only skips the *site* approval prompt. It never skips the
 * consequential-action confirmations (submit / pay / delete / sign-in
 * clicks, uploads, downloads) or the sensitive-field refusals.
 */
class AllowedSites(context: Context, uid: String) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val key = KEY_PREFIX + uid.ifBlank { "local" }

    /** All always-allowed origins, sorted for display. */
    fun list(): List<String> =
        (prefs.getStringSet(key, emptySet()) ?: emptySet())
            .mapNotNull { normaliseOrigin(it) }
            .distinct()
            .sorted()

    fun isAllowed(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        return origin in list()
    }

    /** Add [urlOrOrigin]; false when it is not always-allowable. */
    fun allow(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        val next = (list() + origin).distinct().take(MAX_SITES)
        if (origin !in next) return false
        // commit(): the user just tapped "Always allow"; a process kill
        // right after must not silently un-allow (and re-prompt).
        return prefs.edit().putStringSet(key, next.toSet()).commit()
    }

    fun revoke(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        val current = list()
        if (origin !in current) return false
        return prefs.edit()
            .putStringSet(key, (current - origin).toSet()).commit()
    }

    fun clear(): Boolean = prefs.edit().remove(key).commit()

    companion object {
        private const val PREFS = "browser_allowed_sites"
        private const val KEY_PREFIX = "sites_"
        const val MAX_SITES = 200

        /**
         * Normalise a URL/origin to its always-allowable origin, or
         * null when it must never be always-allowed (non-https,
         * embedded credentials, private/LAN/single-label host,
         * nonstandard port, encoded host, malformed).
         * Pure (java.net only) so it is unit-testable off-device.
         */
        internal fun normaliseOrigin(urlOrOrigin: String?): String? {
            val raw = urlOrOrigin?.trim().orEmpty()
            if (raw.isEmpty() || raw.any { it <= ' ' || it == '\\' || it.code == 0x7F }) {
                return null
            }
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.userInfo != null || '@' in (uri.rawAuthority ?: "")) return null
            if (uri.port != -1 && uri.port != 443) return null
            // java.net.URI leaves host null for a unicode (IDN) name;
            // fall back to the raw authority so it can be punycoded
            // below instead of becoming un-allowable.
            val authorityHost = uri.rawAuthority
                ?.substringAfterLast('@')
                ?.let { auth ->
                    if (auth.startsWith("[")) {
                        auth.substringBefore(']') + "]"
                    } else {
                        auth.substringBefore(':')
                    }
                }
                ?.trim('[', ']')
            val rawHost = (uri.host ?: authorityHost)
                ?.lowercase()?.trimEnd('.') ?: return null
            if ('%' in rawHost || '_' in rawHost) return null
            // IDN to ASCII so a unicode look-alike and its punycode
            // form are one entry, and the dialog shows the real host.
            val host = runCatching { IDN.toASCII(rawHost) }.getOrNull()
                ?.lowercase() ?: return null
            if (host.isEmpty() || BrowserController.isPrivateHost(host)) return null
            val shown = if (':' in host) "[$host]" else host
            return "https://$shown"
        }

        /** True when the agent may use [origin] without asking again. */
        internal fun approvalSatisfied(
            origin: String?,
            alwaysAllowed: Collection<String>,
            sessionAllowed: Collection<String>,
        ): Boolean {
            val normalised = normaliseOrigin(origin) ?: return false
            return normalised in alwaysAllowed || normalised in sessionAllowed
        }
    }
}
