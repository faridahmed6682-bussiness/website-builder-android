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

    /** Custom-scheme redirect the OAuth provider sends the user back to. */
    val redirectUri: String get() = "websitebuilder://oauth/$id"
}

object Connectors {

    val GITHUB = ConnectorDef(
        id = "github",
        name = "GitHub",
        descriptionBn = "রিপোজিটরি দেখা, ব্রাঞ্চ তৈরি, ফাইল পুশ ও ড্রাফট PR খোলা",
        authType = ConnectorAuthType.PAT,
        // Fine-grained PAT: Contents + Pull requests (read/write),
        // Metadata (read). Classic PAT equivalent: "repo".
        scopes = listOf("repo", "read:user"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://github.com/settings/tokens",
        tokenHelpBn = "GitHub → Settings → Developer settings → Personal access tokens থেকে টোকেন বানান। " +
            "Fine-grained টোকেনে Contents ও Pull requests-এ Read and write দিন।",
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
        tokenHelpBn = "Google Cloud Console-এ Android OAuth client বানিয়ে তার Client ID এখানে বসান।",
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
        tokenHelpBn = "Google Cloud Console-এ Android OAuth client বানিয়ে তার Client ID এখানে বসান।",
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
        tokenHelpBn = "Google Cloud Console-এ Android OAuth client বানিয়ে তার Client ID এখানে বসান।",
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
