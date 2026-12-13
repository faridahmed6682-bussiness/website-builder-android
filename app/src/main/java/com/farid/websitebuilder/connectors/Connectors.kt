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
 */

enum class ConnectorAuthType { OAUTH, PAT }

/**
 * @property id stable machine id, used as the storage key. Never rename.
 * @property name display name.
 * @property descriptionBn one-line Bengali description for the list UI.
 * @property authType how the user connects.
 * @property scopes OAuth scopes requested, or — for PAT connectors — the
 *   token scopes/permissions the user should grant when creating the token.
 * @property configNeededByDefault true when the connector cannot work until
 *   extra configuration exists (for OAuth: a client id in preferences).
 *   PAT connectors need no app-side config, only the user's own token.
 * @property authorizationEndpoint OAuth authorize URL (null for PAT).
 * @property tokenEndpoint OAuth token URL (null for PAT).
 * @property tokenHelpUrl where the user creates a PAT / OAuth app.
 * @property tokenHelpBn short Bengali hint shown in the connect dialog.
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
) {
    val isOAuth: Boolean get() = authType == ConnectorAuthType.OAUTH

    /** Gmail / Calendar / Drive: Google installed-app OAuth rules apply. */
    val isGoogle: Boolean get() = id in GOOGLE_IDS

    /**
     * Custom-scheme redirect for non-Google OAuth providers.
     *
     * NOT valid for Google: a Google custom scheme must contain a period
     * (reverse-DNS), and for an Android-type OAuth client Google only
     * accepts the reversed client ID as the scheme (see [redirectUriFor]).
     * `websitebuilder://oauth/<id>` therefore always failed at Google with
     * `redirect_uri_mismatch`. Kept for providers that accept any scheme
     * the app registers in the manifest (e.g. Facebook).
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
     * finished. NOTE: Android can only deliver this redirect if the
     * manifest declares an intent-filter for that exact scheme, which is
     * only known once a client id exists — see GoogleOAuth doc.
     */
    fun redirectUriFor(clientId: String?): String? =
        if (isGoogle) googleRedirectUri(clientId, id) else redirectUri

    companion object {
        val GOOGLE_IDS: Set<String> = setOf("gmail", "google_calendar", "google_drive")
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
    if (connectorId.isBlank() || !connectorId.all { it in 'a'..'z' || it == '_' }) return null
    return "com.googleusercontent.apps.$prefix:/oauth2redirect/$connectorId"
}

object Connectors {

    val GITHUB = ConnectorDef(
        id = "github",
        name = "GitHub",
        descriptionBn = "রিপোজিটরি, ফাইল পুশ, ইস্যু, ড্রাফট PR ও Actions — এজেন্ট সরাসরি কাজ করতে পারবে",
        // PAT here only means "no redirect OAuth": the primary path is
        // the one-click device flow (GitHubOAuth), PAT is the fallback.
        // Both store the same encrypted credential.
        authType = ConnectorAuthType.PAT,
        // Device-flow / classic-PAT scopes. "workflow" is required to
        // push .github/workflows files (CI/APK builds); without it
        // GitHub rejects those pushes.
        scopes = listOf("repo", "workflow", "read:user"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://github.com/settings/tokens",
        tokenHelpBn = "GitHub → Settings → Developer settings → Personal access tokens থেকে টোকেন বানান। " +
            "Fine-grained টোকেনে Contents, Pull requests ও Workflows-এ Read and write দিন।",
    )

    val GMAIL = ConnectorDef(
        id = "gmail",
        name = "Gmail",
        descriptionBn = "ইমেইল পড়া ও পাঠানো",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "https://www.googleapis.com/auth/gmail.readonly",
            "https://www.googleapis.com/auth/gmail.send",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = "Google Cloud Console-এ Android ধরনের OAuth client বানান " +
            "(package: com.farid.websitebuilder, অ্যাপের SHA-1 fingerprint দিয়ে), তার Client ID এখানে বসান। " +
            "একই Client ID Gmail/Calendar/Drive তিনটিতেই চলবে। Redirect URI আলাদা করে বসাতে হয় না — " +
            "তা Client ID থেকেই তৈরি হয়।",
    )

    val GOOGLE_CALENDAR = ConnectorDef(
        id = "google_calendar",
        name = "Google Calendar",
        descriptionBn = "ক্যালেন্ডারের ইভেন্ট দেখা ও তৈরি করা",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            "https://www.googleapis.com/auth/calendar.readonly",
            "https://www.googleapis.com/auth/calendar.events",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = "Google Cloud Console-এ Android ধরনের OAuth client বানান " +
            "(package: com.farid.websitebuilder, অ্যাপের SHA-1 fingerprint দিয়ে), তার Client ID এখানে বসান। " +
            "একই Client ID Gmail/Calendar/Drive তিনটিতেই চলবে। Redirect URI আলাদা করে বসাতে হয় না — " +
            "তা Client ID থেকেই তৈরি হয়।",
    )

    val GOOGLE_DRIVE = ConnectorDef(
        id = "google_drive",
        name = "Google Drive",
        descriptionBn = "Drive-এর ফাইল দেখা ও আপলোড করা",
        authType = ConnectorAuthType.OAUTH,
        scopes = listOf(
            // drive.file = only files this app creates/opens (least privilege).
            "https://www.googleapis.com/auth/drive.file",
            "https://www.googleapis.com/auth/drive.readonly",
        ),
        configNeededByDefault = true,
        authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
        tokenEndpoint = "https://oauth2.googleapis.com/token",
        tokenHelpUrl = "https://console.cloud.google.com/apis/credentials",
        tokenHelpBn = "Google Cloud Console-এ Android ধরনের OAuth client বানান " +
            "(package: com.farid.websitebuilder, অ্যাপের SHA-1 fingerprint দিয়ে), তার Client ID এখানে বসান। " +
            "একই Client ID Gmail/Calendar/Drive তিনটিতেই চলবে। Redirect URI আলাদা করে বসাতে হয় না — " +
            "তা Client ID থেকেই তৈরি হয়।",
    )

    val FACEBOOK_PAGE = ConnectorDef(
        id = "facebook_page",
        name = "Facebook Page",
        descriptionBn = "আপনার Facebook Page-এ পোস্ট ও মেসেজ পরিচালনা",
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
        tokenHelpBn = "Meta for Developers-এ অ্যাপ বানিয়ে তার App ID (Client ID) এখানে বসান। " +
            "Page অনুমতিগুলোর জন্য Meta App Review লাগতে পারে।",
    )

    val SUPABASE = ConnectorDef(
        id = "supabase",
        name = "Supabase",
        descriptionBn = "Supabase প্রজেক্ট ও ডেটাবেস পরিচালনা",
        authType = ConnectorAuthType.PAT,
        // Management API personal access token; no OAuth scopes.
        scopes = listOf("management-api"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://supabase.com/dashboard/account/tokens",
        tokenHelpBn = "Supabase Dashboard → Account → Access Tokens থেকে টোকেন বানান।",
    )

    val RAILWAY = ConnectorDef(
        id = "railway",
        name = "Railway",
        descriptionBn = "Railway প্রজেক্ট ও ডিপ্লয়মেন্ট দেখা",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("account-token"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://railway.app/account/tokens",
        tokenHelpBn = "Railway → Account Settings → Tokens থেকে টোকেন বানান।",
    )

    val STRIPE = ConnectorDef(
        id = "stripe",
        name = "Stripe",
        descriptionBn = "Stripe পেমেন্ট, কাস্টমার ও অর্ডার দেখা",
        authType = ConnectorAuthType.PAT,
        // Restricted key recommended over a full secret key.
        scopes = listOf("restricted-key:read", "restricted-key:write"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://dashboard.stripe.com/apikeys",
        tokenHelpBn = "Stripe Dashboard → Developers → API keys থেকে Restricted key বানানোই নিরাপদ; " +
            "পুরো Secret key দেবেন না।",
    )

    val SENTRY = ConnectorDef(
        id = "sentry",
        name = "Sentry",
        descriptionBn = "অ্যাপের এরর ও ক্র্যাশ রিপোর্ট দেখা",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("org:read", "project:read", "event:read"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://sentry.io/settings/account/api/auth-tokens/",
        tokenHelpBn = "Sentry → Settings → Auth Tokens থেকে org:read, project:read, event:read সহ টোকেন বানান।",
    )

    val FIGMA = ConnectorDef(
        id = "figma",
        name = "Figma",
        descriptionBn = "Figma ডিজাইন ফাইল পড়া",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("current_user:read", "file_content:read", "file_metadata:read"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://www.figma.com/settings",
        tokenHelpBn = "Figma → Settings → Security → Personal access tokens থেকে টোকেন বানান।",
    )

    /** All connectors, in display order. */
    val ALL: List<ConnectorDef> = listOf(
        GITHUB,
        GMAIL,
        GOOGLE_CALENDAR,
        GOOGLE_DRIVE,
        FACEBOOK_PAGE,
        SUPABASE,
        RAILWAY,
        STRIPE,
        SENTRY,
        FIGMA,
    )

    fun byId(id: String): ConnectorDef? = ALL.firstOrNull { it.id == id }
}
