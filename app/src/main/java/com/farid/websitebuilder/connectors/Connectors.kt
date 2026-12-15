package com.farid.websitebuilder.connectors

/**
 * S10 — Connector registry.
 *
 * Static catalogue of every third-party service the app can connect to.
 * No real tokens, client ids or client secrets live here (or anywhere in
 * source): PATs are entered by the user at runtime and OAuth client ids are
 * read from preferences (see [ConnectorConfig]). OAuth client *secrets* are
 * never used on-device — the OAuth flow is authorization-code + PKCE, which
 * is the correct public-client flow for a mobile app.
 *
 * Honesty rules (pass-2 audit H1/H3): a connector is only presented as
 * connectable when a real consumer exists for its token. Google
 * Gmail/Calendar/Drive/Docs/Sheets have read-only consumers + agent tools
 * (GoogleOAuth.kt) and request only the read scopes those consumers use.
 * Facebook (token exchange needs a client secret, which must never ship
 * in the APK) and the PAT services with no consumer yet are marked
 * [ConnectorDef.available] = false with a plain-language reason instead of
 * launching a flow that can never succeed or storing a dead token.
 * WhatsApp ([ConnectorAuthType.SHARE]) connects one-click through
 * server pairing when the server offers it (WhatsAppPairing.kt);
 * until then it is an honest wa.me hand-off only — no receiving, no
 * agent channel, and never shown as connected.
 */

enum class ConnectorAuthType { OAUTH, PAT, SHARE }

/**
 * @property id stable machine id, used as the storage key. Never rename.
 * @property name display name.
 * @property descriptionBn one-line English description for the list UI.
 * @property authType how the user connects.
 * @property scopes OAuth scopes requested, or — for PAT connectors —
 *   guidance on the token to create (not necessarily real provider
 *   scope names; the dialog labels them as guidance).
 * @property configNeededByDefault true when the connector cannot work until
 *   extra configuration exists (for OAuth: a client id in preferences).
 *   PAT connectors need no app-side config, only the user's own token.
 * @property authorizationEndpoint OAuth authorize URL (null for PAT).
 * @property tokenEndpoint OAuth token URL (null for PAT).
 * @property tokenHelpUrl where the user creates a PAT / OAuth app.
 * @property tokenHelpBn short English hint shown in the connect dialog.
 * @property available false when no working consumer/exchange exists yet;
 *   the card shows [unavailableReasonBn] and never starts a doomed flow.
 * @property unavailableReasonBn English explanation shown when unavailable.
 */
data class ConnectorDef(
    val id: String,
    val name: String,
    val descriptionBn: String,
    val authType: ConnectorAuthType,
    val scopes: List<String>,
    val configNeededByDefault: Boolean,
    val authorizationEndpoint: String? = null,
    val tokenEndpoint: String? = null,
    val tokenHelpUrl: String? = null,
    val tokenHelpBn: String = "",
    val available: Boolean = true,
    val unavailableReasonBn: String = "",
) {
    val isOAuth: Boolean get() = authType == ConnectorAuthType.OAUTH

    /** WhatsApp stopgap: share intent only, never a stored credential. */
    val isShareOnly: Boolean get() = authType == ConnectorAuthType.SHARE

    /** Google connectors: Google installed-app OAuth rules apply. */
    val isGoogle: Boolean get() = id in GOOGLE_IDS

    /**
     * Custom-scheme redirect for non-Google OAuth providers.
     *
     * NOT valid for Google: a Google custom scheme must contain a period
     * (reverse-DNS), and for an Android-type OAuth client Google only
     * accepts the reversed client ID as the scheme (see [redirectUriFor]).
     * `websitebuilder://oauth/<id>` therefore always failed at Google with
     * `redirect_uri_mismatch`. Kept for providers that accept any scheme
     * the app registers in the manifest (e.g. Facebook, once its
     * server-side exchange exists).
     */
    val redirectUri: String get() = "websitebuilder://oauth/$id"

    /**
     * The redirect URI to send in BOTH the authorization request and the
     * code exchange (Google requires them to match exactly), or null when
     * it cannot be derived yet (Google connector with a missing/malformed
     * client id — the caller must surface "config needed", not guess).
     *
     * Google (Android-type client, package name + SHA-1 registered in
     * Cloud Console; there is no redirect URI to register there):
     * `com.googleusercontent.apps.<client-id-prefix>:/oauth2redirect/<id>`
     * — the reversed client ID as scheme, single slash, connector id as
     * the last path segment so the callback knows which connector
     * finished. Android can only deliver this redirect if the manifest
     * declares an intent-filter for that exact scheme, which is baked in
     * at build time from GOOGLE_OAUTH_CLIENT_ID; the launch path checks
     * that the runtime client id resolves to this app before opening the
     * browser (see ConnectorOAuth.launch).
     */
    fun redirectUriFor(clientId: String?): String? =
        if (isGoogle) googleRedirectUri(clientId, id) else redirectUri

    companion object {
        val GOOGLE_IDS: Set<String> = setOf(
            "gmail", "google_calendar", "google_drive",
            "google_docs", "google_sheets", "firebase",
        )
    }
}

/**
 * Reversed-client-ID redirect for a Google Android/installed-app client.
 * Pure (no Android types) so it is unit-testable. Returns null for any
 * client id that is not a well-formed `*.apps.googleusercontent.com` id:
 * sending a guessed redirect to Google only produces a mismatch error in
 * the browser, far from the actual mistake (a wrong/pasted-truncated id).
 */
internal fun googleRedirectUri(clientId: String?, connectorId: String): String? {
    val scheme = googleRedirectScheme(clientId) ?: return null
    if (connectorId.isBlank() || !connectorId.all { it in 'a'..'z' || it == '_' }) return null
    return "$scheme:/oauth2redirect/$connectorId"
}

/** The manifest intent-filter scheme for a Google client id, or null. Pure. */
internal fun googleRedirectScheme(clientId: String?): String? {
    val id = clientId?.trim()?.lowercase() ?: return null
    val suffix = ".apps.googleusercontent.com"
    if (!id.endsWith(suffix)) return null
    val prefix = id.removeSuffix(suffix)
    // Real prefixes look like "123456789012-abc123...": digits, a hyphen,
    // then lowercase alphanumerics. Anything else (spaces, slashes, a
    // second dot) would build a scheme Android/Google cannot match.
    if (prefix.isEmpty() || !prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) {
        return null
    }
    // A scheme segment cannot start/end with a hyphen or carry a
    // doubled one; such an id is a truncated/mangled paste.
    if (prefix.startsWith("-") || prefix.endsWith("-") || "--" in prefix) {
        return null
    }
    // Pass-3 L8: the build-time placeholder must never pass as a real
    // client id (it previously passed validation + the resolve check
    // and launched to Google with a bogus client). Any
    // placeholder-shaped prefix is the same mistake, not only the
    // one exact build-time string.
    // Token-wise, so a real random suffix that merely contains
    // e.g. "todo" as a substring is not rejected.
    if (prefix.split('-').any {
            it in setOf(
                "replace", "placeholder", "your", "example",
                "todo", "xxx", "client",
            )
        }
    ) {
        return null
    }
    return "com.googleusercontent.apps.$prefix"
}

/**
 * Canonical form of a client id as stored/sent. Google ids are
 * case-insensitive in the redirect scheme but were previously sent
 * verbatim, so an upper-case paste produced a lowercase scheme with an
 * upper-case client_id (pass-2 L3). Normalise once, here. Pure.
 */
internal fun normalizeClientId(def: ConnectorDef, raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (def.isGoogle) trimmed.lowercase() else trimmed
}

/**
 * Effective shared Google client id (S9): a pasted override wins;
 * otherwise the id baked into this build at build time
 * (BuildConfig.GOOGLE_OAUTH_CLIENT_ID, from the same
 * GOOGLE_OAUTH_CLIENT_ID that derives the manifest redirect
 * scheme) is used, so the user never has to paste the same id a
 * second time. Blank/blank is null (config still needed). Pure;
 * unit-tested. Shape validation stays with the caller
 * ([clientIdValidationErrorBn] / [googleRedirectUri]), so a
 * malformed build-time value is never sent to Google.
 */
internal fun resolveGoogleClientId(
    pasted: String?,
    buildDefault: String?,
): String? = pasted?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
    ?: buildDefault?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

/**
 * One built-in Android OAuth client baked into the build: the public
 * client id plus the signing-certificate SHA-1 it was registered
 * for in Firebase/Google Cloud (both public identifiers, neither a
 * secret). Derived at build time from app/google-services.json
 * oauth_client entries (client_type 1 = Android) — see
 * app/build.gradle.kts — so Gmail/Calendar/Drive connect with no
 * manual Client ID entry and no CI repo variable.
 */
internal data class BuiltInGoogleClient(
    val clientId: String,
    val certSha1: String,
)

/**
 * Pick the built-in client registered for THIS APK's signing
 * certificate. Firebase holds one Android client per registered
 * SHA-1 (pinned release + older key), and each has a different
 * reversed-id redirect scheme — the manifest declares both schemes
 * and this selector chooses the one Google will accept for the
 * installed build. Unknown signing cert (ephemeral debug key):
 * fall back to the first candidate so Connect still attempts the
 * real PKCE flow and Google's own error surfaces honestly, instead
 * of a dead-end "enter a Client ID" card. Malformed candidates are
 * skipped. Pure; unit-tested.
 */
internal fun selectBuiltInGoogleClientId(
    candidates: List<BuiltInGoogleClient>,
    signingCertSha1: String?,
): String? {
    val usable = candidates.filter {
        googleRedirectScheme(it.clientId) != null
    }
    if (usable.isEmpty()) return null
    val wanted = signingCertSha1
        ?.replace(":", "")?.trim()?.lowercase()
        ?.takeIf { it.isNotEmpty() }
    if (wanted != null) {
        usable.firstOrNull {
            it.certSha1.replace(":", "").trim().lowercase() == wanted
        }?.let { return it.clientId.trim().lowercase() }
    }
    return usable.first().clientId.trim().lowercase()
}

/**
 * Validate a client id BEFORE it is stored (pass-2 M5): a pasted client
 * *secret* must never land in plaintext prefs or a browser URL. Returns
 * an English error, or null when acceptable. Blank means "clear it" and
 * is allowed. Pure; unit-tested.
 */
internal fun clientIdValidationErrorBn(def: ConnectorDef, raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    // Google client secrets start with GOCSPX-; no client id of any
    // provider here contains whitespace.
    if (value.startsWith("GOCSPX-", ignoreCase = true) || value.any { it.isWhitespace() }) {
        return "This looks like a Client Secret — do not enter the Secret here; enter only the Client ID."
    }
    // Pass-5 M3: a pasted GitHub PAT / client secret must never
    // land in plaintext prefs as a "client id" (it was stored,
    // pre-filled back into the dialog, and sent as client_id).
    // That holds for EVERY connector's client-id field, not only
    // GitHub's: the generic shape check below happily accepted a
    // ghp_… token as some other provider's "client id".
    if (listOf(
            "ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pat_",
        ).any { value.startsWith(it, ignoreCase = true) }
    ) {
        return "This looks like a GitHub token — do not enter a token here; " +
            "enter only the OAuth App's Client ID."
    }
    // No client id here contains '='; a base64-padded value is a
    // pasted secret/key, whatever field it was pasted into.
    if ('=' in value) {
        return "This looks like a Secret — do not enter the Secret here; " +
            "enter only the Client ID."
    }
    return when {
        def.isGoogle ->
            if (googleRedirectUri(value, def.id) == null) {
                "Client ID format is incorrect — enter an Android client ID " +
                    "(ending in .apps.googleusercontent.com)."
            } else {
                null
            }
        def.id == Connectors.GITHUB.id ->
            // Pass-5 M3: known GitHub client-id shapes only —
            // legacy OAuth App (20 hex), GitHub App
            // (`Iv1.` + 16 hex), new OAuth/GitHub App
            // (`Ov23li…` / `Iv23li…`). A 40-hex client secret or
            // any other pasted credential is rejected.
            if (!isValidGitHubClientId(value)) {
                "GitHub Client ID format is incorrect — enter the OAuth App's " +
                    "Client ID; do not enter a Client Secret or token."
            } else {
                null
            }
        def.id == Connectors.FACEBOOK_PAGE.id ->
            if (!value.all { it in '0'..'9' }) {
                "A Facebook App ID is only numbers — do not enter the App Secret."
            } else {
                null
            }
        else ->
            if (value.length < 8 || !value.all {
                    it.isLetterOrDigit() || it == '.' || it == '_' || it == '-'
                }
            ) {
                "Client ID format is incorrect — check it and enter it again; do not enter a Secret."
            } else {
                null
            }
    }
}

/**
 * Requested scopes missing from the provider's granted-scope string
 * (pass-2 M2: Google granular consent lets the user uncheck scopes).
 * An absent/blank granted string returns empty — some providers omit
 * the field, and the verify call then decides. Pure; unit-tested.
 */
internal fun missingGrantedScopes(requested: List<String>, granted: String?): List<String> {
    if (granted.isNullOrBlank()) return emptyList()
    val grantedSet = granted.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return requested.distinct().filter { scope ->
        scope !in grantedSet &&
            // Google sometimes echoes the short form of its own scopes.
            scope.removePrefix("https://www.googleapis.com/auth/") !in grantedSet
    }
}

/**
 * Granted scopes beyond what [def] currently requests (pass-3 L6):
 * pre-narrowing legacy tokens (gmail send, calendar events,
 * drive.readonly, …) still sitting in the store. Short-form echoes of
 * a requested scope are not excess. Pure; unit-tested.
 */
internal fun excessGrantedScopes(def: ConnectorDef, granted: List<String>): List<String> {
    val requested = def.scopes.toSet()
    val requestedShort = requested.map {
        it.removePrefix("https://www.googleapis.com/auth/")
    }.toSet()
    // Stored granted scopes are space-joined and re-split by
    // callers; blank/whitespace/duplicate fragments are storage
    // artefacts, not excess permissions to warn about.
    return granted.map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .filter { scope ->
            scope !in requested &&
                scope.removePrefix("https://www.googleapis.com/auth/") !in requestedShort
        }
}

/**
 * Slice I: excess scopes on a GOOGLE grant, from the provider's
 * granted-scope string. An absent/blank string is Google omitting
 * the field (not excess); a present string granting anything
 * beyond the read-only scopes requested (gmail.send,
 * calendar.events, drive.readonly, documents, spreadsheets,
 * any drive.* on a Docs/Sheets grant, …) is excess, and such a
 * connection must stay UNVERIFIED — tools unadvertised — until
 * the user disconnects and reconnects with only the requested
 * permissions. Non-Google defs never report excess here (GitHub
 * has its own opt-in-aware warning). Pure; unit-tested.
 */
internal fun googleExcessGrantedScopes(
    def: ConnectorDef,
    granted: String?,
): List<String> {
    if (!def.isGoogle || granted.isNullOrBlank()) return emptyList()
    return excessGrantedScopes(
        def,
        granted.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() },
    )
}

/** Card/status reason for an excess-scope Google grant (slice I). */
internal const val GOOGLE_EXCESS_SCOPE_ERROR: String =
    "Google granted more permissions than this app asked for " +
        "(read-only) — for safety this connection is not verified. " +
        "Disconnect and reconnect, allowing only the read permission."

/** Known GitHub OAuth/GitHub App client-id shapes (pass-5 M3). Pure. */
internal fun isValidGitHubClientId(value: String): Boolean =
    Regex("""^[0-9a-fA-F]{20}$""").matches(value) ||
        Regex("""^Iv1\.[0-9a-fA-F]{16}$""").matches(value) ||
        Regex("""^(Ov23li|Iv23li)[A-Za-z0-9]{10,18}$""").matches(value)

/**
 * Pass-5 M1: excess GitHub scopes for the card warning. A
 * `workflow` grant warns UNLESS the user explicitly opted in
 * through the workflow opt-in flow ([workflowOptIn] persisted at
 * opt-in time) — a legacy pre-opt-in grant is otherwise
 * indistinguishable from a deliberate one and was invisible.
 * Pure; unit-tested.
 */
internal fun gitHubLegacyExcessScopes(
    granted: List<String>,
    workflowOptIn: Boolean,
): List<String> =
    excessGrantedScopes(Connectors.GITHUB, granted)
        .filter { it != GitHubOAuth.APP_PERMISSION_MARKER }
        .filter { workflowOptIn.not() || it != "workflow" }

/**
 * wa.me share URL for the WhatsApp stopgap, or null for an unusable
 * number. [phone] may be blank (WhatsApp then asks whom to send to);
 * otherwise a country-code number: a leading 00 is stripped, a
 * leading 0 (local format, no country code) and any letters are
 * rejected, 7–15 digits (ITU E.164 bounds). At least one of number /
 * message must be non-empty. Message is percent-encoded. Pure.
 */
internal fun whatsAppShareUrl(phone: String?, message: String): String? {
    // Shared validation with the pairing flow (WhatsAppPairing.kt):
    // pass-3 L2 letters rejected, 00 prefix stripped, local-format
    // leading 0 refused, 7–15 digits. "" = blank, null = unusable.
    val digits = normalizeWhatsAppPhone(phone) ?: return null
    val text = message.trim()
    // Bare https://wa.me/ with neither number nor message goes nowhere.
    if (digits.isEmpty() && text.isEmpty()) return null
    val base = if (digits.isEmpty()) "https://wa.me/" else "https://wa.me/$digits"
    return if (text.isEmpty()) base else base + "?text=" + percentEncode(text)
}

private fun percentEncode(value: String): String {
    val out = StringBuilder()
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '-' || c == '_' || c == '.' || c == '~'
        ) {
            out.append(c)
        } else {
            out.append('%')
            out.append("%02X".format(byte.toInt() and 0xFF))
        }
    }
    return out.toString()
}

/**
 * Pass-3 M4: the material privacy fact of connecting Google — content
 * the agent reads leaves the phone to whichever AI model provider
 * (including free third-party lanes) runs the turn. Shown on every
 * Google card and in the connect dialog; tokens staying on-phone is
 * only half the story.
 */
internal const val GOOGLE_CONTENT_DISCLOSURE_BN: String =
    "Privacy: if the agent reads email/calendar/Drive/Docs/Sheets, that text will go to the AI model's " +
        "server (it may be a free third-party model). The token stays on the phone."

/** Numbered Google setup checklist (pass-2 M4), shared by the Google cards. */
private fun googleHelpBn(apiName: String): String =
    "Follow these steps:\n" +
        "1) In Google Cloud Console, choose or create a project, then enable " + apiName +
        " (Enable) — if the API is not enabled, it will not work even if connected.\n" +
        "2) Set up the OAuth consent screen (External). If it is in Testing, add your own " +
        "Gmail as a Test user; note that in Testing the refresh token " +
        "expires in 7 days, and you will then need to reconnect.\n" +
        "3) Create an Android-type OAuth client (package: com.farid.websitebuilder, " +
        "using the app's pinned release SHA-1 fingerprint — you will find it in the CI run summary).\n" +
        "4) If this app build already has the Client ID built in, leave the field blank and " +
        "tap Connect — no paste is needed. Paste only to override it. The same Client ID " +
        "works for every Google connector here, and it must exactly match the " +
        "GOOGLE_OAUTH_CLIENT_ID used when building the app " +
        "— otherwise sign-in will not be able to return to the app.\n" +
        "5) During sign-in, Google may show an ‘unverified app’ warning " +
        "(Advanced → Go to … (unsafe)) — as your own Test user, continue only with your own " +
        "account. Some read permissions (for example gmail.readonly) are restricted " +
        "scopes: publishing them for everyone requires Google verification and a security " +
        "assessment; in Testing, only added Test users can connect.\n" +
        "You do not need to enter a Redirect URI separately — it is derived from the Client ID.\n" +
        GOOGLE_CONTENT_DISCLOSURE_BN

object Connectors {

    val GITHUB = ConnectorDef(
        id = "github",
        name = "GitHub",
        descriptionBn = "Repositories, file pushes, issues, draft PRs, and Actions — the agent can work directly",
        // PAT here only means "no redirect OAuth": the primary path is
        // the one-click device flow (GitHubOAuth), PAT is the fallback.
        // Both store the same encrypted credential.
        authType = ConnectorAuthType.PAT,
        // Pass-4 M6: ONE scope definition shared with the device
        // flow (GitHubFence.GITHUB_DEFAULT_SCOPES). "workflow" is
        // NOT a default: it is an explicit opt-in only for pushing
        // .github/workflows files. Pass-5 M1: a workflow grant
        // shows as excess on the card unless the persisted
        // workflow-opt-in flag says it was deliberate.
        scopes = GITHUB_DEFAULT_SCOPES,
        configNeededByDefault = false,
        tokenHelpUrl = "https://github.com/settings/tokens",
        tokenHelpBn = "Create a token at GitHub → Settings → Developer settings → Personal access tokens. " +
            "For a fine-grained token, grant Read and write for Contents, Pull requests, and Issues, " +
            "and Read-only for Actions and Metadata. For a classic token, grant repo and read:user. " +
            "Grant the Workflows permission only when you want to push workflow files — " +
            "it is not needed for normal work.",
    )

    val GMAIL = ConnectorDef(
        id = "gmail",
        name = "Gmail",
        // Read-only consumer + tools exist (GoogleOAuth.kt); no send
        // scope is requested until a send feature actually ships.
        descriptionBn = "Read email (read-only — cannot send)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "https://www.googleapis.com/auth/gmail.readonly",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Gmail API"),
    )

    val GOOGLE_CALENDAR = ConnectorDef(
        id = "google_calendar",
        name = "Google Calendar",
        descriptionBn = "View calendar events (read-only)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            // Read-only consumer only; calendar.events (write) is not
            // requested until event creation ships.
            "https://www.googleapis.com/auth/calendar.readonly",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Google Calendar API"),
    )

    val GOOGLE_DRIVE = ConnectorDef(
        id = "google_drive",
        name = "Google Drive",
        descriptionBn = "View Drive files created/opened by this app (read-only)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            // drive.file only: files this app creates/opens. The old
            // drive.readonly grant read over ALL Drive files and
            // defeated the least-privilege intent (pass-2 M1).
            "https://www.googleapis.com/auth/drive.file",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Google Drive API"),
    )

    val GOOGLE_DOCS = ConnectorDef(
        id = "google_docs",
        name = "Google Docs",
        // Read-only consumer + tool exist (GoogleOAuth.kt). By
        // ID/URL only: documents.readonly cannot list or search
        // Docs, and no Drive scope is widened to fake that.
        descriptionBn = "Read a Google Doc by link or ID (read-only — cannot edit or list Docs)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "https://www.googleapis.com/auth/documents.readonly",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Google Docs API"),
    )

    val GOOGLE_SHEETS = ConnectorDef(
        id = "google_sheets",
        name = "Google Sheets",
        // Read-only consumer + tool exist (GoogleOAuth.kt). By
        // ID/URL only: spreadsheets.readonly cannot list or
        // search Sheets, and no Drive scope is widened for that.
        descriptionBn = "Read a Google Sheet by link or ID (read-only — cannot edit or list Sheets)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "https://www.googleapis.com/auth/spreadsheets.readonly",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Google Sheets API"),
    )

    val FACEBOOK_PAGE = ConnectorDef(
        id = "facebook_page",
        name = "Facebook Page",
        descriptionBn = "Manage posts and messages on your Facebook Page",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "pages_show_list",
            "pages_read_engagement",
            "pages_manage_posts",
            "pages_messaging",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://www.facebook.com/v21.0/dialog/oauth",
        tokenEndpoint = "https://graph.facebook.com/v21.0/oauth/access_token",
        tokenHelpUrl = "https://developers.facebook.com/apps/",
        tokenHelpBn = "Create an app in Meta for Developers and enter its App ID (Client ID) here. " +
            "Page permissions require Meta App Review and business verification.",
        // Meta's code exchange requires the app secret; a secret must
        // never ship in the APK, so this needs the official SDK or a
        // server-side exchange. Until then: honestly unavailable
        // instead of a flow that always fails (pass-2 H3).
        available = false,
        unavailableReasonBn = "Coming soon — connecting Facebook requires a secure server-side " +
            "setup and Meta App Review, so it cannot be connected yet.",
    )

    val WHATSAPP = ConnectorDef(
        id = "whatsapp",
        name = "WhatsApp",
        // One-click pairing via the server when it offers a pairing
        // endpoint (WhatsAppPairing.kt); until then an honest wa.me
        // hand-off. No credential is ever stored on the phone.
        descriptionBn = "Connect WhatsApp with a pairing code, or open WhatsApp via wa.me",
        authType = ConnectorAuthType.SHARE,
        scopes = emptyList(),
        configNeededByDefault = false,
        tokenHelpBn = "Tap Connect WhatsApp and enter the pairing code in WhatsApp " +
            "(Linked devices → Link with phone number). If server pairing is not " +
            "set up yet, the dialog says so plainly and offers the wa.me shortcut " +
            "instead — you send yourself from WhatsApp, and no messages are received.",
    )

    val SUPABASE = ConnectorDef(
        id = "supabase",
        name = "Supabase",
        descriptionBn = "List Supabase projects (read-only tool)",
        authType = ConnectorAuthType.PAT,
        // Guidance, not a provider scope name. Supabase offers no
        // read-scoped Management API token: the token itself is
        // full-access, only this app's tool is read-only — the
        // label/help must never imply otherwise.
        scopes = listOf(
            "Management API personal access token (full account access — " +
                "Supabase has no read-only scope for it)",
        ),
        configNeededByDefault = false,
        tokenHelpUrl = "https://supabase.com/dashboard/account/tokens",
        tokenHelpBn = "One tap opens the token page. Warning: a Supabase " +
            "Management API token has full access to your Supabase account " +
            "(Supabase offers no read-scoped version — if it leaks, it can " +
            "create or delete projects). This app only uses it to list " +
            "projects (read-only tool), but keep the token itself safe. " +
            "Paste it here — it is verified immediately and stored " +
            "encrypted. Supabase OAuth needs a client secret, which must " +
            "never ship in the APK, so this is the safe path.",
    )

    val RAILWAY = ConnectorDef(
        id = "railway",
        name = "Railway",
        descriptionBn = "View Railway projects and deployments",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("Account token (no separate scopes)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://railway.app/account/tokens",
        tokenHelpBn = "Create a token at Railway → Account Settings → Tokens.",
        available = false,
        unavailableReasonBn = "Coming soon — you will be able to connect once the agent's Railway tools are ready.",
    )

    val STRIPE = ConnectorDef(
        id = "stripe",
        name = "Stripe",
        descriptionBn = "View Stripe payments, customers, and orders",
        authType = ConnectorAuthType.PAT,
        // Guidance: restricted key, never the full secret key.
        scopes = listOf("Restricted key (grant only the read permissions needed)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://dashboard.stripe.com/apikeys",
        tokenHelpBn = "It is safest to create a Restricted key at Stripe Dashboard → Developers → API keys; " +
            "do not enter the full Secret key.",
        available = false,
        unavailableReasonBn = "Coming soon — you will be able to connect once the agent's Stripe tools are ready.",
    )

    val SENTRY = ConnectorDef(
        id = "sentry",
        name = "Sentry",
        descriptionBn = "View app error and crash reports",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("org:read", "project:read", "event:read"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://sentry.io/settings/account/api/auth-tokens/",
        tokenHelpBn = "Create a token with org:read, project:read, and event:read at Sentry → Settings → Auth Tokens.",
        available = false,
        unavailableReasonBn = "Coming soon — you will be able to connect once the agent's Sentry tools are ready.",
    )

    val FIGMA = ConnectorDef(
        id = "figma",
        name = "Figma",
        descriptionBn = "Read Figma design files",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("current_user:read", "file_content:read", "file_metadata:read"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://www.figma.com/settings",
        tokenHelpBn = "Create a token at Figma → Settings → Security → Personal access tokens.",
        available = false,
        unavailableReasonBn = "Coming soon — you will be able to connect once the agent's Figma tools are ready.",
    )


    val RENDER = ConnectorDef(
        id = "render", name = "Render",
        descriptionBn = "List Render services (read-only tool)",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("API key (full workspace)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://dashboard.render.com/u/settings#api-keys",
        tokenHelpBn = "One tap opens Render API Keys. Create a key, paste it " +
            "here — verified immediately, stored encrypted. Render has no " +
            "OAuth install for third-party apps; the key is full-workspace.",
    )
    val VERCEL = ConnectorDef(
        id = "vercel", name = "Vercel",
        descriptionBn = "List Vercel projects (read-only tool)",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("Token (full account/team scope)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://vercel.com/account/settings/tokens",
        tokenHelpBn = "One tap opens Vercel Tokens. Create a token (it can change/delete " +
            "projects if leaked — keep it safe), paste it here — verified, " +
            "stored encrypted.",
    )
    val NETLIFY = ConnectorDef(
        id = "netlify", name = "Netlify",
        descriptionBn = "List Netlify sites (read-only tool)",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("Personal access token (full user)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://app.netlify.com/user/applications#personal-access-tokens",
        tokenHelpBn = "One tap opens Netlify applications. Create a personal " +
            "access token, paste it here — verified immediately, stored encrypted.",
    )
    val FIREBASE = ConnectorDef(
        id = "firebase", name = "Firebase",
        descriptionBn = "Firebase projects (Google sign-in, read-only)",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf("https://www.googleapis.com/auth/firebase.readonly"),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = googleHelpBn("Firebase Management API"),
    )

    /** All connectors, in display order. */
    val ALL: List<ConnectorDef> = listOf(
        GITHUB,
        GMAIL,
        GOOGLE_CALENDAR,
        GOOGLE_DRIVE,
        GOOGLE_DOCS,
        GOOGLE_SHEETS,
        FACEBOOK_PAGE,
        WHATSAPP,
        SUPABASE,
        RENDER,
        VERCEL,
        NETLIFY,
        FIREBASE,
        RAILWAY,
        STRIPE,
        SENTRY,
        FIGMA,
    )

    fun byId(id: String): ConnectorDef? = ALL.firstOrNull { it.id == id }
}
