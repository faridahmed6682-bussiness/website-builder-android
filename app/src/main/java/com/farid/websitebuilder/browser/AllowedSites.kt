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
            .take(MAX_SITES)

    fun isAllowed(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        return origin in list()
    }

    /** Add [urlOrOrigin]; false when it is not always-allowable. */
    fun allow(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        // Serialised read-modify-write: concurrent allow/revoke from
        // different instances (menu + controller callback) must not
        // lose each other's update; SharedPreferences only makes the
        // individual commit atomic, not the whole sequence.
        synchronized(LOCK) {
            val next = (list() + origin).distinct().take(MAX_SITES)
            if (origin !in next) return false
            // commit(): the user just tapped "Always allow"; a process
            // kill right after must not silently un-allow (and re-prompt).
            return prefs.edit().putStringSet(key, next.toSet()).commit()
        }
    }

    fun revoke(urlOrOrigin: String?): Boolean {
        val origin = normaliseOrigin(urlOrOrigin) ?: return false
        synchronized(LOCK) {
            val current = list()
            if (origin !in current) return false
            return prefs.edit()
                .putStringSet(key, (current - origin).toSet()).commit()
        }
    }

    fun clear(): Boolean = synchronized(LOCK) {
        prefs.edit().remove(key).commit()
    }

    companion object {
        private val LOCK = Any()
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
            // URI leaves port -1 (and host null) for a malformed port
            // such as :abc or :443:443; the authority fallback below
            // would strip it and accept the origin anyway. Validate
            // the raw authority's port part explicitly: absent, or
            // exactly the standard port (leading zeros allowed).
            val rawAuthority = uri.rawAuthority ?: return null
            val portPart = if (rawAuthority.startsWith("[")) {
                val close = rawAuthority.indexOf(']')
                if (close < 0) return null
                val rest = rawAuthority.substring(close + 1)
                if (rest.isNotEmpty() && !rest.startsWith(":")) return null
                rest.removePrefix(":").takeIf { rest.isNotEmpty() }
            } else {
                val colon = rawAuthority.indexOf(':')
                if (colon < 0) null else rawAuthority.substring(colon + 1)
            }
            if (portPart != null &&
                (portPart.isEmpty() || portPart.any { !it.isDigit() } ||
                    portPart.toLongOrNull() != 443L)
            ) {
                return null
            }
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
                ?.lowercase()?.trim('[', ']')?.trimEnd('.') ?: return null
            if ('%' in rawHost || '_' in rawHost) return null
            // IDN to ASCII so a unicode look-alike and its punycode
            // form are one entry, and the dialog shows the real host.
            val host = runCatching { IDN.toASCII(rawHost) }.getOrNull()
                ?.lowercase() ?: return null
            if (host.isEmpty() || BrowserController.isPrivateHost(host)) return null
            if (!isCanonicalPublicHost(host)) return null
            val shown = if (':' in host) "[$host]" else host
            return "https://$shown"
        }

        /**
         * Post-IDN host shape: a canonical dotted-quad IPv4, an IPv6
         * literal, or DNS labels of [a-z0-9-] not starting/ending with
         * a hyphen. Rejects non-canonical IP spellings browsers would
         * rewrite (0177.0.0.1, 8.8.8, 999.999.999.999, integer forms)
         * so a stored entry always matches the origin the browser
         * actually reports, and label shapes IDN.toASCII waves through.
         */
        private fun isCanonicalPublicHost(host: String): Boolean {
            if (':' in host) {
                return host.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }
            }
            if (host.length > 253) return false
            val labels = host.split('.')
            if (labels.any {
                    it.isEmpty() || it.length > 63 ||
                        it.startsWith("-") || it.endsWith("-") ||
                        it.any { c -> c !in 'a'..'z' && !c.isDigit() && c != '-' }
                }
            ) {
                return false
            }
            val numeric = labels.all { label -> label.all { it.isDigit() } }
            if (numeric) {
                return labels.size == 4 && labels.all {
                    (it.length == 1 || !it.startsWith("0")) &&
                        (it.toIntOrNull() ?: 256) <= 255
                }
            }
            // A numeric final label is an IP spelling to a browser,
            // never a DNS name (example.123 cannot resolve as one).
            if (labels.last().all { it.isDigit() }) return false
            // Hex-integer IP spelling (0x7f000001): single label, but
            // isPrivateHost's parseIpv4 can return a public verdict
            // before its single-label check.
            if (labels.size == 1 && host.startsWith("0x")) return false
            return true
        }

        /** True when the agent may use [origin] without asking again. */
        internal fun approvalSatisfied(
            origin: String?,
            alwaysAllowed: Collection<String>,
            sessionAllowed: Collection<String>,
        ): Boolean {
            val normalised = normaliseOrigin(origin) ?: return false
            // Normalise entries too: a stored/session entry in a
            // non-canonical spelling (case, :443, trailing dot) must
            // still match the origin it was approved for.
            return alwaysAllowed.any { normaliseOrigin(it) == normalised } ||
                sessionAllowed.any { normaliseOrigin(it) == normalised }
        }
    }
}
