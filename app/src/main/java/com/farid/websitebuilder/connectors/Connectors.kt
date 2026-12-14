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
 * Gmail/Calendar/Drive have read-only consumers + agent tools
 * (GoogleOAuth.kt) and request only the read scopes those consumers use.
 * Facebook (token exchange needs a client secret, which must never ship
 * in the APK) and the PAT services with no consumer yet are marked
 * [ConnectorDef.available] = false with a Bengali reason instead of
 * launching a flow that can never succeed or storing a dead token.
 * WhatsApp is a share-intent stopgap only ([ConnectorAuthType.SHARE]):
 * outbound hand-off to the WhatsApp app, no receiving, no agent channel.
 */

enum class ConnectorAuthType { OAUTH, PAT, SHARE }

/**
 * @property id stable machine id, used as the storage key. Never rename.
 * @property name display name.
 * @property descriptionBn one-line Bengali description for the list UI.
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
 * @property tokenHelpBn short Bengali hint shown in the connect dialog.
 * @property available false when no working consumer/exchange exists yet;
 *   the card shows [unavailableReasonBn] and never starts a doomed flow.
 * @property unavailableReasonBn Bengali explanation shown when unavailable.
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
    // Pass-3 L8: the build-time placeholder must never pass as a real
    // client id (it previously passed validation + the resolve check
    // and launched to Google with a bogus client).
    if (prefix == "replace-with-client-id-prefix") return null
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
 * Validate a client id BEFORE it is stored (pass-2 M5): a pasted client
 * *secret* must never land in plaintext prefs or a browser URL. Returns
 * a Bengali error, or null when acceptable. Blank means "clear it" and
 * is allowed. Pure; unit-tested.
 */
internal fun clientIdValidationErrorBn(def: ConnectorDef, raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    // Google client secrets start with GOCSPX-; no client id of any
    // provider here contains whitespace.
    if (value.startsWith("GOCSPX-", ignoreCase = true) || value.any { it.isWhitespace() }) {
        return "এটা Client Secret মনে হচ্ছে — Secret এখানে দেবেন না, শুধু Client ID দিন।"
    }
    // Pass-5 M3: a pasted GitHub PAT / client secret must never
    // land in plaintext prefs as a "client id" (it was stored,
    // pre-filled back into the dialog, and sent as client_id).
    if (def.id == Connectors.GITHUB.id &&
        listOf(
            "ghp_", "gho_", "ghu_", "ghs_", "ghr_", "github_pat_",
        ).any { value.startsWith(it, ignoreCase = true) }
    ) {
        return "এটা GitHub টোকেন মনে হচ্ছে — টোকেন এখানে দেবেন না, " +
            "শুধু OAuth App-এর Client ID দিন।"
    }
    return when {
        def.isGoogle ->
            if (googleRedirectUri(value, def.id) == null) {
                "Client ID ঠিক ফরম্যাটে নেই — Android client ID " +
                    "(.apps.googleusercontent.com দিয়ে শেষ) বসান।"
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
                "GitHub Client ID ঠিক ফরম্যাটে নেই — OAuth App-এর " +
                    "Client ID বসান, Client Secret বা টোকেন দেবেন না।"
            } else {
                null
            }
        def.id == Connectors.FACEBOOK_PAGE.id ->
            if (!value.all { it in '0'..'9' }) {
                "Facebook App ID শুধু সংখ্যা হয় — App Secret দেবেন না।"
            } else {
                null
            }
        else ->
            if (value.length < 8 || !value.all {
                    it.isLetterOrDigit() || it == '.' || it == '_' || it == '-'
                }
            ) {
                "Client ID ঠিক ফরম্যাটে নেই — আবার দেখে বসান, Secret দেবেন না।"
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
    return requested.filter { scope ->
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
    return granted.filter { scope ->
        scope !in requested &&
            scope.removePrefix("https://www.googleapis.com/auth/") !in requestedShort
    }
}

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
    val rawPhone = phone.orEmpty().trim()
    // Pass-3 L2: letters must not be silently dropped into a different
    // number; only digits and ordinary phone punctuation are accepted.
    if (rawPhone.any { it !in '0'..'9' && it !in "+ -()." }) return null
    var digits = rawPhone.filter { it in '0'..'9' }
    // International call prefix: 00880… is +880…; wa.me wants the bare
    // country code with no leading 00.
    if (digits.startsWith("00")) digits = digits.removePrefix("00")
    // A remaining leading 0 is a local-format number with no country
    // code (01…), which wa.me rejects — refuse instead of dead-ending.
    if (digits.startsWith("0")) return null
    if (digits.isNotEmpty() && digits.length !in 7..15) return null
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
    "গোপনীয়তা: এজেন্ট ইমেইল/ক্যালেন্ডার/Drive পড়লে সেই লেখা AI মডেলের " +
        "সার্ভারে যাবে (বিনামূল্যের তৃতীয়-পক্ষ মডেলও হতে পারে)। টোকেন ফোনেই থাকে।"

/** Numbered Google setup checklist (pass-2 M4), shared by the three cards. */
private fun googleHelpBn(apiName: String): String =
    "ধাপে ধাপে করুন:\n" +
        "১) Google Cloud Console-এ একটি প্রজেক্ট বেছে নিন/বানান, তারপর " + apiName +
        " চালু (Enable) করুন — API চালু না থাকলে সংযোগ হলেও কাজ করবে না।\n" +
        "২) OAuth consent screen সেট করুন (External)। Testing অবস্থায় থাকলে নিজের " +
        "Gmail-কে Test user হিসেবে যোগ করুন; মনে রাখবেন Testing-এ refresh token " +
        "৭ দিনে মেয়াদ শেষ হয়, তখন আবার যুক্ত করতে হবে।\n" +
        "৩) Android ধরনের OAuth client বানান (package: com.farid.websitebuilder, " +
        "অ্যাপের pinned release SHA-1 fingerprint দিয়ে — CI রানের summary-তে পাবেন)।\n" +
        "৪) সেই Client ID এখানে বসান। একই Client ID Gmail/Calendar/Drive তিনটিতেই " +
        "চলবে, আর তা অ্যাপ বানানোর সময় দেওয়া GOOGLE_OAUTH_CLIENT_ID-এর সঙ্গে " +
        "হুবহু মিলতে হবে — না মিললে সাইন-ইন শেষে অ্যাপে ফিরতে পারবে না।\n" +
        "৫) সাইন-ইনের সময় Google ‘unverified app’ সতর্কতা দেখাতে পারে " +
        "(Advanced → Go to … (unsafe)) — নিজের Test user হিসেবে শুধু নিজের " +
        "অ্যাকাউন্টেই এগিয়ে যান। Gmail পড়ার অনুমতি (gmail.readonly) restricted " +
        "scope: সবার জন্য প্রকাশ করতে Google-এর যাচাই (verification) ও নিরাপত্তা " +
        "মূল্যায়ন লাগবে; Testing অবস্থায় শুধু যোগ করা Test user-রাই যুক্ত হতে পারবে।\n" +
        "Redirect URI আলাদা করে বসাতে হয় না — তা Client ID থেকেই তৈরি হয়।\n" +
        GOOGLE_CONTENT_DISCLOSURE_BN

object Connectors {

    val GITHUB = ConnectorDef(
        id = "github",
        name = "GitHub",
        descriptionBn = "রিপোজিটরি, ফাইল পুশ, ইস্যু, ড্রাফট PR ও Actions — এজেন্ট সরাসরি কাজ করতে পারবে",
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
        tokenHelpBn = "GitHub → Settings → Developer settings → Personal access tokens থেকে টোকেন বানান। " +
            "Fine-grained টোকেনে Contents, Pull requests ও Issues-এ Read and write, " +
            "Actions ও Metadata-তে Read-only দিন। Classic টোকেনে repo ও read:user দিন। " +
            "Workflows অনুমতি শুধু তখনই দিন, যখন workflow ফাইল পুশ করতে চান — " +
            "সাধারণ কাজে তা লাগে না।",
    )

    val GMAIL = ConnectorDef(
        id = "gmail",
        name = "Gmail",
        // Read-only consumer + tools exist (GoogleOAuth.kt); no send
        // scope is requested until a send feature actually ships.
        descriptionBn = "ইমেইল পড়া (শুধু পড়া — পাঠানো যাবে না)",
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
        descriptionBn = "ক্যালেন্ডারের ইভেন্ট দেখা (শুধু পড়া)",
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
        descriptionBn = "এই অ্যাপের তৈরি/খোলা Drive ফাইল দেখা (শুধু পড়া)",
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
            "Page অনুমতিগুলোর জন্য Meta App Review ও business verification লাগবে।",
        // Meta's code exchange requires the app secret; a secret must
        // never ship in the APK, so this needs the official SDK or a
        // server-side exchange. Until then: honestly unavailable
        // instead of a flow that always fails (pass-2 H3).
        available = false,
        unavailableReasonBn = "এখনো আসছে — Facebook সংযোগে সার্ভার-পক্ষের নিরাপদ " +
            "ব্যবস্থা ও Meta App Review লাগবে, তাই এখন যুক্ত করা যাবে না।",
    )

    val WHATSAPP = ConnectorDef(
        id = "whatsapp",
        name = "WhatsApp",
        // Stopgap only: hand a message to the WhatsApp app via wa.me.
        // No receiving, no agent channel, no credential is stored.
        descriptionBn = "WhatsApp-এ বার্তা পাঠানোর শর্টকাট (শুধু পাঠানো — বার্তা আসবে না, এজেন্ট চ্যানেল নয়)",
        authType = ConnectorAuthType.SHARE,
        scopes = emptyList(),
        configNeededByDefault = false,
        tokenHelpBn = "নম্বর ও বার্তা লিখলে WhatsApp খুলবে, সেখান থেকে নিজে পাঠাতে হবে। " +
            "WhatsApp থেকে বার্তা গ্রহণ বা এজেন্টের উত্তর দেওয়ার ব্যবস্থা এখনো নেই — " +
            "তার জন্য সার্ভারে WhatsApp Business (Cloud API) বসাতে হবে।",
    )

    val SUPABASE = ConnectorDef(
        id = "supabase",
        name = "Supabase",
        descriptionBn = "Supabase প্রজেক্ট ও ডেটাবেস পরিচালনা",
        authType = ConnectorAuthType.PAT,
        // Guidance, not a provider scope name.
        scopes = listOf("Management API personal access token (আলাদা scope নেই)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://supabase.com/dashboard/account/tokens",
        tokenHelpBn = "Supabase Dashboard → Account → Access Tokens থেকে টোকেন বানান।",
        available = false,
        unavailableReasonBn = "এখনো আসছে — এজেন্টের Supabase টুল তৈরি হলে যুক্ত করা যাবে।",
    )

    val RAILWAY = ConnectorDef(
        id = "railway",
        name = "Railway",
        descriptionBn = "Railway প্রজেক্ট ও ডিপ্লয়মেন্ট দেখা",
        authType = ConnectorAuthType.PAT,
        scopes = listOf("Account token (আলাদা scope নেই)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://railway.app/account/tokens",
        tokenHelpBn = "Railway → Account Settings → Tokens থেকে টোকেন বানান।",
        available = false,
        unavailableReasonBn = "এখনো আসছে — এজেন্টের Railway টুল তৈরি হলে যুক্ত করা যাবে।",
    )

    val STRIPE = ConnectorDef(
        id = "stripe",
        name = "Stripe",
        descriptionBn = "Stripe পেমেন্ট, কাস্টমার ও অর্ডার দেখা",
        authType = ConnectorAuthType.PAT,
        // Guidance: restricted key, never the full secret key.
        scopes = listOf("Restricted key (শুধু দরকারি read অনুমতি দিন)"),
        configNeededByDefault = false,
        tokenHelpUrl = "https://dashboard.stripe.com/apikeys",
        tokenHelpBn = "Stripe Dashboard → Developers → API keys থেকে Restricted key বানানোই নিরাপদ; " +
            "পুরো Secret key দেবেন না।",
        available = false,
        unavailableReasonBn = "এখনো আসছে — এজেন্টের Stripe টুল তৈরি হলে যুক্ত করা যাবে।",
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
        available = false,
        unavailableReasonBn = "এখনো আসছে — এজেন্টের Sentry টুল তৈরি হলে যুক্ত করা যাবে।",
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
        available = false,
        unavailableReasonBn = "এখনো আসছে — এজেন্টের Figma টুল তৈরি হলে যুক্ত করা যাবে।",
    )

    /** All connectors, in display order. */
    val ALL: List<ConnectorDef> = listOf(
        GITHUB,
        GMAIL,
        GOOGLE_CALENDAR,
        GOOGLE_DRIVE,
        FACEBOOK_PAGE,
        WHATSAPP,
        SUPABASE,
        RAILWAY,
        STRIPE,
        SENTRY,
        FIGMA,
    )

    fun byId(id: String): ConnectorDef? = ALL.firstOrNull { it.id == id }
}
