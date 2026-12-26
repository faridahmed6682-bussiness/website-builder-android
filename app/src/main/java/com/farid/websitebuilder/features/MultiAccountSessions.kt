package com.farid.websitebuilder.features

/**
 * Multi-account client sessions: pure, testable logic only (stdlib).
 *
 * What this is for
 * ----------------
 * The user may keep several separate account *sessions* for separate
 * purposes (for example one for shop work, one for personal work) and
 * switch between them MANUALLY. Each [AccountSession] is only a
 * reference/metadata record: it deliberately has NO credential, cookie,
 * token, password or API-key field. Real authentication stays wherever
 * it already lives (the existing AuthManager / KeyStore); this file
 * never sees or stores a secret.
 *
 * Hard rules (by design, and covered by tests)
 * --------------------------------------------
 * 1. NO automatic rotation: nothing here ever moves work from one
 *    account to another account. The active account changes only via
 *    [MultiAccountRegistry.switchManually] — an explicit user action.
 *    Adding an account does not activate it, and removing the active
 *    account clears the active slot instead of picking a replacement.
 * 2. NO proxy support and no quota evasion: when the ACTIVE account
 *    hits its limit, the fallback is the user's own API-key lane, then
 *    a free lane, then stop and ask the user. [decideRoute] takes only
 *    the active session (never a list of accounts), so returning
 *    "another account" is structurally impossible.
 * 3. Account count is capped ([MultiAccountRegistry.MAX_ACCOUNTS]).
 */

// ---------------------------------------------------------------------------
// Model
// ---------------------------------------------------------------------------

enum class LimitState { OK, LIMIT_REACHED, UNKNOWN }

/**
 * Metadata for one manually-chosen account session.
 *
 * [id] is an opaque local identifier chosen by the caller (not an
 * email, not a token). [label] is the user-visible name, [provider]
 * names the service the session belongs to, and [purpose] records what
 * the user uses this session for. Timestamps are epoch millis.
 */
data class AccountSession(
    val id: String,
    val label: String,
    val provider: String,
    val purpose: String,
    val createdAt: Long,
    val lastUsedAt: Long,
    val limitState: LimitState = LimitState.UNKNOWN,
    val limitResetAt: Long? = null,
) {
    init {
        require(MultiAccountValidation.isValidId(id)) { "invalid session id" }
        require(MultiAccountValidation.isValidLabel(label)) { "invalid session label" }
        require(MultiAccountValidation.isValidProvider(provider)) { "invalid provider" }
        require(MultiAccountValidation.isValidPurpose(purpose)) { "invalid purpose" }
        require(createdAt >= 0L) { "createdAt must be >= 0" }
        require(lastUsedAt >= 0L) { "lastUsedAt must be >= 0" }
        require(limitResetAt == null || limitResetAt >= 0L) { "limitResetAt must be >= 0" }
    }
}

// ---------------------------------------------------------------------------
// Validation / normalisation
// ---------------------------------------------------------------------------

object MultiAccountValidation {
    const val MAX_LABEL_LENGTH = 40
    const val MAX_PROVIDER_LENGTH = 40
    const val MAX_PURPOSE_LENGTH = 120
    const val MAX_ID_LENGTH = 64

    private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /** Trims and collapses runs of whitespace to single spaces. */
    fun normalizeLabel(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ")

    fun normalizeProvider(raw: String): String = normalizeLabel(raw)

    /** Trims outer whitespace; internal newlines are kept (codec escapes them). */
    fun normalizePurpose(raw: String): String = raw.trim()

    fun isValidId(id: String): Boolean =
        id.length in 1..MAX_ID_LENGTH && ID_PATTERN.matches(id)

    /**
     * A stored label must already be normalised: non-blank, within the
     * length cap, no control characters (so no newline/tab in a label),
     * and equal to its normalised form.
     */
    fun isValidLabel(label: String): Boolean =
        label.isNotEmpty() &&
            label.length <= MAX_LABEL_LENGTH &&
            label.none { it.isISOControl() } &&
            label == normalizeLabel(label)

    fun isValidProvider(provider: String): Boolean =
        provider.isNotEmpty() &&
            provider.length <= MAX_PROVIDER_LENGTH &&
            provider.none { it.isISOControl() } &&
            provider == normalizeProvider(provider)

    /** Purpose may be empty and may contain newline/tab, nothing else control-like. */
    fun isValidPurpose(purpose: String): Boolean =
        purpose.length <= MAX_PURPOSE_LENGTH &&
            purpose == normalizePurpose(purpose) &&
            purpose.none { it.isISOControl() && it != '\n' && it != '\t' }
}

// ---------------------------------------------------------------------------
// Registry
// ---------------------------------------------------------------------------

enum class AddSessionResult { ADDED, DUPLICATE_ID, ACCOUNT_CAP_REACHED, INVALID }
enum class RenameSessionResult { RENAMED, NOT_FOUND, INVALID_LABEL }
enum class SwitchSessionResult { SWITCHED, NOT_FOUND }

/**
 * Holds the user's account sessions and which one is active.
 *
 * The active session changes ONLY through [switchManually]. There is
 * intentionally no "next account", "rotate" or "pick a fresh account"
 * operation in this class.
 */
class MultiAccountRegistry(
    initialSessions: List<AccountSession> = emptyList(),
    initialActiveId: String? = null,
) {
    private val sessions = LinkedHashMap<String, AccountSession>()

    var activeId: String? = null
        private set

    init {
        require(initialSessions.size <= MAX_ACCOUNTS) { "too many account sessions" }
        for (session in initialSessions) {
            require(sessions.put(session.id, session) == null) {
                "duplicate session id: ${session.id}"
            }
        }
        if (initialActiveId != null) {
            require(sessions.containsKey(initialActiveId)) { "active session not found" }
            activeId = initialActiveId
        }
    }

    val size: Int get() = sessions.size

    fun contains(id: String): Boolean = sessions.containsKey(id)

    fun get(id: String): AccountSession? = sessions[id]

    fun active(): AccountSession? = activeId?.let { sessions[it] }

    /**
     * Most recently used first; ties broken by label (case-insensitive)
     * then id, so the order is fully deterministic.
     */
    fun listSorted(): List<AccountSession> =
        sessions.values.sortedWith(
            compareByDescending<AccountSession> { it.lastUsedAt }
                .thenBy { it.label.lowercase() }
                .thenBy { it.id }
        )

    /** Adds a session. Never activates it — activation is manual only. */
    fun add(session: AccountSession): AddSessionResult {
        if (sessions.containsKey(session.id)) return AddSessionResult.DUPLICATE_ID
        if (sessions.size >= MAX_ACCOUNTS) return AddSessionResult.ACCOUNT_CAP_REACHED
        sessions[session.id] = session
        return AddSessionResult.ADDED
    }

    /** Convenience factory that normalises label/provider/purpose first. */
    fun createAndAdd(
        id: String,
        label: String,
        provider: String,
        purpose: String,
        now: Long,
    ): AddSessionResult {
        val session = try {
            AccountSession(
                id = id.trim(),
                label = MultiAccountValidation.normalizeLabel(label),
                provider = MultiAccountValidation.normalizeProvider(provider),
                purpose = MultiAccountValidation.normalizePurpose(purpose),
                createdAt = now,
                lastUsedAt = now,
            )
        } catch (e: IllegalArgumentException) {
            return AddSessionResult.INVALID
        }
        return add(session)
    }

    /**
     * Removes a session. If it was active, the active slot becomes
     * empty — another account is NOT selected automatically.
     */
    fun remove(id: String): Boolean {
        val removed = sessions.remove(id) != null
        if (removed && activeId == id) activeId = null
        return removed
    }

    fun rename(id: String, newLabel: String): RenameSessionResult {
        val existing = sessions[id] ?: return RenameSessionResult.NOT_FOUND
        val normalized = MultiAccountValidation.normalizeLabel(newLabel)
        if (!MultiAccountValidation.isValidLabel(normalized)) {
            return RenameSessionResult.INVALID_LABEL
        }
        sessions[id] = existing.copy(label = normalized)
        return RenameSessionResult.RENAMED
    }

    /**
     * The ONLY way the active account changes: the user explicitly
     * picks a session. Also stamps [AccountSession.lastUsedAt].
     */
    fun switchManually(id: String, now: Long): SwitchSessionResult {
        val existing = sessions[id] ?: return SwitchSessionResult.NOT_FOUND
        sessions[id] = existing.copy(lastUsedAt = maxOf(now, existing.lastUsedAt))
        activeId = id
        return SwitchSessionResult.SWITCHED
    }

    /** Records that a session hit its limit. Does not switch accounts. */
    fun markLimitReached(id: String, limitResetAt: Long? = null): Boolean {
        val existing = sessions[id] ?: return false
        if (limitResetAt != null && limitResetAt < 0L) return false
        sessions[id] = existing.copy(
            limitState = LimitState.LIMIT_REACHED,
            limitResetAt = limitResetAt,
        )
        return true
    }

    /** Records that a session is usable again. Does not switch accounts. */
    fun markOk(id: String): Boolean {
        val existing = sessions[id] ?: return false
        sessions[id] = existing.copy(limitState = LimitState.OK, limitResetAt = null)
        return true
    }

    fun markUnknown(id: String): Boolean {
        val existing = sessions[id] ?: return false
        sessions[id] = existing.copy(limitState = LimitState.UNKNOWN, limitResetAt = null)
        return true
    }

    companion object {
        const val MAX_ACCOUNTS = 32
    }
}

// ---------------------------------------------------------------------------
// Provider presets (UI + isolated WebView profile mapping; no quota rotation)
// ---------------------------------------------------------------------------

/**
 * Built-in AI web service preset for provider-wise multi-account login.
 * Each account created from a preset opens in its own isolated WebView
 * profile ([MultiAccountPresets.profileNameFor]) at [startUrl].
 *
 * [usesGoogleSso] marks services where users commonly hit Google's WebView
 * `disallowed_useragent` block and may prefer importing `cookies.txt` into
 * that account's own profile.
 */
data class MultiAccountProviderPreset(
    val id: String,
    val displayName: String,
    val startUrl: String,
    val usesGoogleSso: Boolean = false,
)

object MultiAccountPresets {
    const val PROFILE_PREFIX = "acct_"
    const val APP_GOOGLE_PROVIDER = "Google"
    const val APP_GOOGLE_PURPOSE = "Current signed-in account"

    val MUSE = MultiAccountProviderPreset(
        id = "muse",
        displayName = "Muse",
        startUrl = "https://muse.ai",
        usesGoogleSso = false,
    )
    val CHATGPT = MultiAccountProviderPreset(
        id = "chatgpt",
        displayName = "ChatGPT",
        startUrl = "https://chatgpt.com",
        usesGoogleSso = true,
    )
    val CLAUDE = MultiAccountProviderPreset(
        id = "claude",
        displayName = "Claude",
        startUrl = "https://claude.ai",
        usesGoogleSso = true,
    )
    val GEMINI = MultiAccountProviderPreset(
        id = "gemini",
        displayName = "Gemini",
        startUrl = "https://gemini.google.com",
        usesGoogleSso = true,
    )
    val DEEPSEEK = MultiAccountProviderPreset(
        id = "deepseek",
        displayName = "DeepSeek",
        startUrl = "https://chat.deepseek.com",
        usesGoogleSso = true,
    )
    val GROK = MultiAccountProviderPreset(
        id = "grok",
        displayName = "Grok",
        startUrl = "https://grok.com",
        usesGoogleSso = true,
    )
    val PERPLEXITY = MultiAccountProviderPreset(
        id = "perplexity",
        displayName = "Perplexity",
        startUrl = "https://www.perplexity.ai",
        usesGoogleSso = true,
    )

    val all: List<MultiAccountProviderPreset> = listOf(
        MUSE,
        CHATGPT,
        CLAUDE,
        GEMINI,
        DEEPSEEK,
        GROK,
        PERPLEXITY,
    )

    fun findById(id: String?): MultiAccountProviderPreset? {
        val needle = id?.trim()?.lowercase().orEmpty()
        if (needle.isEmpty()) return null
        return all.firstOrNull { it.id == needle }
    }

    fun findByProvider(provider: String?): MultiAccountProviderPreset? {
        val needle = MultiAccountValidation.normalizeProvider(provider.orEmpty()).lowercase()
        if (needle.isEmpty()) return null
        return all.firstOrNull {
            it.id == needle || it.displayName.lowercase() == needle
        }
    }

    fun startUrlFor(provider: String?): String? =
        findByProvider(provider)?.startUrl

    /**
     * True when [session] represents the app's own Firebase/Google identity
     * row rather than an isolated AI-web-provider browser session.
     */
    fun isAppGoogleSession(session: AccountSession): Boolean =
        session.provider.equals(APP_GOOGLE_PROVIDER, ignoreCase = true) &&
            findByProvider(session.provider) == null

    /**
     * Deterministic, ASCII-safe, non-default Chromium WebView profile name
     * for [session]. Guaranteed unique per [AccountSession.id].
     */
    fun profileNameFor(session: AccountSession): String =
        profileNameForId(session.id)

    fun profileNameForId(sessionId: String): String {
        val cleaned = sessionId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trimStart('.', '-', '_')
            .ifEmpty { "session" }
        val maxBody = 64 - PROFILE_PREFIX.length
        return PROFILE_PREFIX + cleaned.take(maxBody)
    }

    /**
     * Unique [CookieVault] key for an isolated browser profile session.
     * Prefixed with `profile:` so it never collides with a Firebase uid.
     */
    fun vaultUidForProfile(profileName: String): String =
        "profile:$profileName"

    /**
     * Groups sessions in preset order (Muse -> ChatGPT -> Claude -> Gemini ->
     * DeepSeek -> Grok -> Perplexity), followed by custom providers, then
     * the app's own Google identity rows.
     */
    fun sortForDisplay(sessions: List<AccountSession>): List<AccountSession> =
        sessions.sortedWith(
            compareBy<AccountSession>(
                { displayRank(it) },
                { it.provider.lowercase() },
            )
                .thenByDescending { it.lastUsedAt }
                .thenBy { it.label.lowercase() }
                .thenBy { it.id }
        )

    private fun displayRank(session: AccountSession): Int {
        val presetIdx = all.indexOfFirst {
            it.id == session.provider.lowercase() ||
                it.displayName.equals(session.provider, ignoreCase = true)
        }
        return when {
            presetIdx >= 0 -> presetIdx
            isAppGoogleSession(session) -> all.size + 2
            else -> all.size + 1
        }
    }

    /** Generates a clean default label like "ChatGPT #2" for a preset. */
    fun nextPresetLabel(
        preset: MultiAccountProviderPreset,
        existingSessions: List<AccountSession>,
    ): String {
        val count = existingSessions.count {
            findByProvider(it.provider)?.id == preset.id
        }
        return if (count == 0) preset.displayName else "${preset.displayName} #${count + 1}"
    }
}

// ---------------------------------------------------------------------------
// Fallback routing
// ---------------------------------------------------------------------------

/**
 * Where one request should go. There is deliberately no
 * "another account" value: fallback from a limited active account is
 * the user's own API key, then a free lane, then stop and ask.
 */
enum class Route { ACCOUNT, API_KEY, FREE_LANE, STOP_ASK_USER }

data class RouteDecision(
    val route: Route,
    /** Bengali explanation safe to show the user. */
    val explanationBn: String,
)

/** Bengali user-facing explanation for each route. */
fun routeExplanationBn(route: Route): String = when (route) {
    Route.ACCOUNT ->
        "সক্রিয় অ্যাকাউন্ট দিয়েই কাজ চলবে।"
    Route.API_KEY ->
        "সক্রিয় অ্যাকাউন্টের লিমিট শেষ, তাই আপনার নিজের API key দিয়ে কাজ চলবে। " +
            "অন্য অ্যাকাউন্টে নিজে থেকে যাওয়া হবে না।"
    Route.FREE_LANE ->
        "সক্রিয় অ্যাকাউন্টের লিমিট শেষ এবং API key নেই, তাই ফ্রি লেন দিয়ে কাজ চলবে। " +
            "অন্য অ্যাকাউন্টে নিজে থেকে যাওয়া হবে না।"
    Route.STOP_ASK_USER ->
        "সক্রিয় অ্যাকাউন্টের লিমিট শেষ, আর API key বা ফ্রি লেনও নেই। " +
            "কাজ থামিয়ে আপনার সিদ্ধান্তের জন্য অপেক্ষা করা হবে — " +
            "অন্য অ্যাকাউন্টে নিজে থেকে যাওয়া হবে না।"
}

/**
 * Decides the route for the ACTIVE session only.
 *
 * Rules:
 * - active session OK (or limit state UNKNOWN — not proven limited)
 *   -> [Route.ACCOUNT]
 * - active session LIMIT_REACHED, or no active session
 *   -> [Route.API_KEY] if the user's own API key lane is available,
 *      else [Route.FREE_LANE] if a free lane is available,
 *      else [Route.STOP_ASK_USER]
 *
 * This function receives no list of other accounts and can therefore
 * never route work to another account.
 */
fun decideRoute(
    activeSession: AccountSession?,
    apiKeyAvailable: Boolean,
    freeLaneAvailable: Boolean,
): RouteDecision {
    if (activeSession != null && activeSession.limitState != LimitState.LIMIT_REACHED) {
        val explanation = if (activeSession.limitState == LimitState.UNKNOWN) {
            "সক্রিয় অ্যাকাউন্টের লিমিটের অবস্থা জানা নেই, তাই সেটি দিয়েই চেষ্টা হবে। " +
                "লিমিটের error এলে আপনার নিজের API key-তে যাওয়া হবে, অন্য অ্যাকাউন্টে নয়।"
        } else {
            routeExplanationBn(Route.ACCOUNT)
        }
        return RouteDecision(Route.ACCOUNT, explanation)
    }
    val route = when {
        apiKeyAvailable -> Route.API_KEY
        freeLaneAvailable -> Route.FREE_LANE
        else -> Route.STOP_ASK_USER
    }
    val explanation = if (activeSession == null) {
        when (route) {
            Route.API_KEY ->
                "কোনো অ্যাকাউন্ট সক্রিয় নেই, তাই আপনার নিজের API key দিয়ে কাজ চলবে।"
            Route.FREE_LANE ->
                "কোনো অ্যাকাউন্ট সক্রিয় নেই এবং API key নেই, তাই ফ্রি লেন দিয়ে কাজ চলবে।"
            Route.STOP_ASK_USER ->
                "কোনো অ্যাকাউন্ট সক্রিয় নেই, আর API key বা ফ্রি লেনও নেই। " +
                    "আপনি নিজে একটি অ্যাকাউন্ট বেছে নিন বা API key যোগ করুন।"
            Route.ACCOUNT -> routeExplanationBn(Route.ACCOUNT) // unreachable
        }
    } else {
        routeExplanationBn(route)
    }
    return RouteDecision(route, explanation)
}

/**
 * Effective limit state at [now]: a LIMIT_REACHED session whose reset
 * time has passed becomes UNKNOWN (worth one try on the same account),
 * never silently OK and never a different account.
 */
fun effectiveLimitState(session: AccountSession, now: Long): LimitState =
    if (session.limitState == LimitState.LIMIT_REACHED &&
        session.limitResetAt != null &&
        now >= session.limitResetAt
    ) {
        LimitState.UNKNOWN
    } else {
        session.limitState
    }

/** [decideRoute] with the reset-time check applied to the active session. */
fun decideRoute(
    activeSession: AccountSession?,
    apiKeyAvailable: Boolean,
    freeLaneAvailable: Boolean,
    now: Long,
): RouteDecision {
    val effective = activeSession?.copy(
        limitState = effectiveLimitState(activeSession, now)
    )
    return decideRoute(effective, apiKeyAvailable, freeLaneAvailable)
}

// ---------------------------------------------------------------------------
// Limit-error detection
// ---------------------------------------------------------------------------

private val LIMIT_PHRASES = listOf(
    // English
    "quota",
    "rate limit",
    "too many requests",
    "limit reached",
    "limit exceeded",
    "exceeded the limit",
    "reached your limit",
    "hit your limit",
    "usage limit",
    "daily limit",
    "monthly limit",
    "resource exhausted",
    "throttled",
    "throttling",
    // Bengali
    "লিমিট শেষ",
    "কোটা শেষ",
    "ব্যবহারের সীমা",
    "সীমা শেষ",
    "অনেক বেশি অনুরোধ",
    "রেট লিমিট",
)

/**
 * True when an error looks like a usage/rate limit on the active
 * account. Auth errors (401/403) and server errors (5xx) are NOT
 * limit errors, even if their message happens to mention a quota —
 * those need re-login or a retry later, not an API-key fallback
 * decision based on a guessed limit.
 *
 * A bare mention such as "limit: 100" or "unlimited" does not match:
 * only explicit limit phrases (EN + BN) count.
 */
fun isLimitError(statusCode: Int?, message: String?): Boolean {
    if (statusCode == 401 || statusCode == 403) return false
    if (statusCode != null && statusCode in 500..599) return false
    if (statusCode == 429) return true
    val text = message?.lowercase()?.replace('_', ' ')?.replace('-', ' ')?.trim()
        ?: return false
    if (text.isEmpty()) return false
    return LIMIT_PHRASES.any { text.contains(it) }
}

// ---------------------------------------------------------------------------
// Serialization (pure, ASCII-only, round-trips Bengali/quotes/newlines)
// ---------------------------------------------------------------------------

/**
 * Line-based codec for persisting the registry (metadata only — there
 * are no secrets to store). Every field is escaped to plain ASCII:
 * backslash, quote, tab, newline and carriage return get short
 * escapes, and every non-ASCII character (Bengali, emoji, ...) becomes
 * a \uXXXX escape per UTF-16 code unit, so the stored text survives
 * any storage that mangles UTF-8.
 *
 * Format:
 * ```
 * MAS1
 * active=<escaped id or empty>
 * count=<n>
 * <id>\t<label>\t<provider>\t<purpose>\t<createdAt>\t<lastUsedAt>\t<limitState>\t<limitResetAt or empty>
 * ... (n lines)
 * ```
 */
object MultiAccountCodec {
    private const val HEADER = "MAS1"

    /** Largest stored text [decode] will parse, in characters. */
    const val MAX_ENCODED_CHARS = 64_000

    fun encode(registry: MultiAccountRegistry): String =
        encode(registry.listSorted(), registry.activeId)

    fun encode(sessions: List<AccountSession>, activeId: String?): String {
        require(sessions.size <= MultiAccountRegistry.MAX_ACCOUNTS) {
            "too many account sessions"
        }
        require(sessions.map { it.id }.toSet().size == sessions.size) {
            "duplicate session id"
        }
        require(activeId == null || sessions.any { it.id == activeId }) {
            "active session not in list"
        }
        val out = StringBuilder()
        out.append(HEADER).append('\n')
        out.append("active=").append(escape(activeId ?: "")).append('\n')
        out.append("count=").append(sessions.size)
        for (s in sessions) {
            out.append('\n')
            out.append(escape(s.id)).append('\t')
            out.append(escape(s.label)).append('\t')
            out.append(escape(s.provider)).append('\t')
            out.append(escape(s.purpose)).append('\t')
            out.append(s.createdAt).append('\t')
            out.append(s.lastUsedAt).append('\t')
            out.append(s.limitState.name).append('\t')
            out.append(s.limitResetAt?.toString() ?: "")
        }
        return out.toString()
    }

    /**
     * Returns null on any malformed input instead of guessing.
     * A trailing newline / CRLF (as text files and editors add) and
     * CRLF line endings throughout are tolerated; the escaped field
     * content itself never contains a raw CR, so this is unambiguous.
     */
    fun decode(text: String): MultiAccountRegistry? {
        if (text.length > MAX_ENCODED_CHARS) return null
        val normalised = text.replace("\r\n", "\n")
            .trimEnd('\n', '\r')
        val lines = normalised.split('\n')
        if (lines.size < 3) return null
        if (lines[0] != HEADER) return null
        if (!lines[1].startsWith("active=")) return null
        val activeRaw = unescape(lines[1].removePrefix("active=")) ?: return null
        if (!lines[2].startsWith("count=")) return null
        val count = lines[2].removePrefix("count=").toIntOrNull() ?: return null
        if (count < 0 || count > MultiAccountRegistry.MAX_ACCOUNTS) return null
        if (lines.size != 3 + count) return null

        val sessions = ArrayList<AccountSession>(count)
        val seenIds = HashSet<String>()
        for (i in 0 until count) {
            val fields = lines[3 + i].split('\t')
            if (fields.size != 8) return null
            val id = unescape(fields[0]) ?: return null
            val label = unescape(fields[1]) ?: return null
            val provider = unescape(fields[2]) ?: return null
            val purpose = unescape(fields[3]) ?: return null
            val createdAt = fields[4].toLongOrNull() ?: return null
            val lastUsedAt = fields[5].toLongOrNull() ?: return null
            val limitState = try {
                LimitState.valueOf(fields[6])
            } catch (e: IllegalArgumentException) {
                return null
            }
            val limitResetAt = if (fields[7].isEmpty()) {
                null
            } else {
                fields[7].toLongOrNull() ?: return null
            }
            if (!seenIds.add(id)) return null
            val session = try {
                AccountSession(
                    id = id,
                    label = label,
                    provider = provider,
                    purpose = purpose,
                    createdAt = createdAt,
                    lastUsedAt = lastUsedAt,
                    limitState = limitState,
                    limitResetAt = limitResetAt,
                )
            } catch (e: IllegalArgumentException) {
                return null
            }
            sessions.add(session)
        }
        val activeId = activeRaw.ifEmpty { null }
        if (activeId != null && sessions.none { it.id == activeId }) return null
        return try {
            MultiAccountRegistry(sessions, activeId)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    internal fun escape(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch == '\\' -> out.append("\\\\")
                ch == '"' -> out.append("\\\"")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch.code < 0x20 || ch.code > 0x7E ->
                    out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    internal fun unescape(text: String): String? {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch != '\\') {
                // Stored form is ASCII-only; a raw non-ASCII/control char
                // means the text was not produced by encode().
                if (ch.code < 0x20 || ch.code > 0x7E) return null
                out.append(ch)
                i++
                continue
            }
            if (i + 1 >= text.length) return null
            when (text[i + 1]) {
                '\\' -> { out.append('\\'); i += 2 }
                '"' -> { out.append('"'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'u' -> {
                    if (i + 5 >= text.length) return null
                    val hex = text.substring(i + 2, i + 6)
                    val code = hex.toIntOrNull(16) ?: return null
                    out.append(code.toChar())
                    i += 6
                }
                else -> return null
            }
        }
        return out.toString()
    }
}
