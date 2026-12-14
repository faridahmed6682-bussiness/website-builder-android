package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.net.Http
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * S14 — GitHub one-click connect: OAuth 2.0 device flow + PAT fallback.
 *
 * Device flow (the "one-click" path, no redirect URI, no client secret —
 * the correct public-client flow for a phone app):
 *  1. [startDeviceFlow] asks GitHub for a short user code.
 *  2. The UI shows [GitHubDeviceCode.userCode] and opens
 *     [GitHubDeviceCode.verificationUri] (github.com/login/device) in the
 *     browser; the user types the code and approves.
 *  3. [pollForToken] polls until GitHub issues the access token, verifies
 *     it with `GET /user`, and stores it encrypted via [ConnectorStore].
 *
 * The OAuth client id is configurable at runtime ([setClientId], persisted
 * by [ConnectorConfig] in plain prefs — a client id is not a secret). It
 * comes from a GitHub OAuth App with "Enable Device Flow" turned on. Until
 * one is set, [state] is [GitHubAuthState.NeedsClientId] and the PAT
 * fallback ([connectWithPat]) is the working path.
 *
 * Tokens are never returned to the UI, never put in [state], never logged,
 * and never appear in exception messages or [GitHubDeviceCode.toString].
 * Callers only ever see [ConnectorStatus] (login label, no secret).
 */

/** Short-lived device-flow codes. [deviceCode] stays internal on purpose. */
class GitHubDeviceCode internal constructor(
    /** Code the user types at [verificationUri], e.g. "WDJB-MJHT". Safe to show. */
    val userCode: String,
    /** Where the user enters the code, e.g. https://github.com/login/device */
    val verificationUri: String,
    /** Pre-filled variant of [verificationUri] when GitHub provides one. */
    val verificationUriComplete: String?,
    /** Epoch ms after which the code stops working. */
    val expiresAtMs: Long,
    /** Minimum seconds between token polls (GitHub may raise it: slow_down). */
    val intervalSec: Long,
    internal val deviceCode: String,
    /** Client id that issued this code; polling must reuse it (M2). */
    internal val clientId: String = "",
    /** Scopes requested for this code, already allowlist-sanitised (L3). */
    internal val scopes: List<String> = emptyList(),
    /** Connect generation at issue time; a later disconnect/start
     *  increments it and this code may no longer save a token (M2). */
    internal val generation: Long = 0L,
) {
    val isExpired: Boolean get() = System.currentTimeMillis() >= expiresAtMs

    /** Bengali instruction line for the connect dialog. Contains no secret. */
    val instructionBn: String
        get() = "ব্রাউজারে $verificationUri খুলে এই কোডটি বসান: $userCode"

    override fun toString(): String =
        "GitHubDeviceCode(userCode=$userCode, verificationUri=$verificationUri, " +
            "expiresAtMs=$expiresAtMs, intervalSec=$intervalSec)"
}

/** Non-secret auth state, safe to render. Never carries a token. */
sealed class GitHubAuthState {
    object Idle : GitHubAuthState()

    /** No OAuth client id configured yet — device flow cannot start. */
    object NeedsClientId : GitHubAuthState()

    /** Waiting for the user to enter [userCode] in the browser. */
    data class WaitingForUser(
        val userCode: String,
        val verificationUri: String,
        val expiresAtMs: Long,
    ) : GitHubAuthState()

    /** Token stored (encrypted). [login] is the GitHub username, if verified. */
    data class Connected(val login: String?) : GitHubAuthState()

    /** [messageBn] is user-facing Bengali; it never contains a token. */
    data class Failed(val messageBn: String) : GitHubAuthState()

    object Cancelled : GitHubAuthState()
}

class GitHubOAuthException(
    /** Machine code: GitHub's error string, or a local code like "no_client_id". */
    val code: String,
    messageBn: String,
) : IOException(messageBn)

class GitHubOAuth(
    context: Context,
    private val store: ConnectorStore = ConnectorStore(context),
    private val config: ConnectorConfig = ConnectorConfig(context),
    private val http: OkHttpClient = Http.standard,
) {
    private val _state = MutableStateFlow<GitHubAuthState>(initialState())
    val state: StateFlow<GitHubAuthState> = _state.asStateFlow()

    private fun initialState(): GitHubAuthState {
        val status = store.status(Connectors.GITHUB.id)
        return when {
            status.connected -> GitHubAuthState.Connected(status.accountLabel)
            config.clientId(Connectors.GITHUB.id) == null -> GitHubAuthState.NeedsClientId
            else -> GitHubAuthState.Idle
        }
    }

    // --- configuration ----------------------------------------------------

    /** Configured OAuth client id, or null (device flow unavailable). */
    fun clientId(): String? = config.clientId(Connectors.GITHUB.id)

    /** Set/clear the OAuth client id (from a GitHub OAuth App, device flow on). */
    fun setClientId(clientId: String?) {
        // A device code issued under the old client id must not complete.
        bumpGeneration()
        config.setClientId(Connectors.GITHUB.id, clientId)
        if (!store.isConnected(Connectors.GITHUB.id)) {
            _state.value =
                if (clientId.isNullOrBlank()) GitHubAuthState.NeedsClientId
                else GitHubAuthState.Idle
        }
    }

    fun status(): ConnectorStatus = store.status(Connectors.GITHUB.id)

    fun isConnected(): Boolean = store.isConnected(Connectors.GITHUB.id)

    /**
     * Erase the stored token and return to the disconnected state.
     * Authoritative (M2): bumping the generation first means an
     * in-flight poll/PAT connect — possibly on another GitHubOAuth
     * instance — can no longer save a token afterwards.
     */
    fun disconnect() {
        bumpGeneration()
        store.disconnect(Connectors.GITHUB.id)
        _state.value =
            if (clientId() == null) GitHubAuthState.NeedsClientId else GitHubAuthState.Idle
    }

    /** UI calls this when the user abandons a waiting dialog. */
    fun markCancelled() {
        bumpGeneration()
        if (_state.value is GitHubAuthState.WaitingForUser) {
            _state.value = GitHubAuthState.Cancelled
        }
    }

    // --- device flow --------------------------------------------------------

    /**
     * Step 1: request a user code. Show [GitHubDeviceCode.userCode] and open
     * the verification URI, then call [pollForToken] (or just use the
     * one-call [connectWithDeviceFlow]).
     *
     * @throws GitHubOAuthException `no_client_id` when no client id is set.
     */
    suspend fun startDeviceFlow(
        scopes: List<String> = DEFAULT_SCOPES,
    ): GitHubDeviceCode {
        val clientId = clientId() ?: run {
            _state.value = GitHubAuthState.NeedsClientId
            throw GitHubOAuthException(
                "no_client_id",
                "GitHub OAuth Client ID সেট করা নেই। সেটিংসে Client ID বসান, " +
                    "অথবা Personal Access Token দিয়ে যুক্ত হোন।",
            )
        }
        // Starting a flow supersedes any earlier in-flight one (M2), and
        // requested scopes are intersected with the allowlist so no
        // caller can widen the grant (L3).
        val generation = bumpGeneration()
        val safeScopes = sanitizeGitHubScopes(scopes)
        val json = postForm(
            DEVICE_CODE_URL,
            mapOf("client_id" to clientId, "scope" to safeScopes.joinToString(" ")),
        )
        json.str("error")?.let { error ->
            throw fail(error, deviceCodeErrorBn(error, json.str("error_description")))
        }
        val deviceCode = json.str("device_code")
        val userCode = json.str("user_code")
        if (deviceCode.isNullOrBlank() || userCode.isNullOrBlank()) {
            throw fail("bad_response", "GitHub থেকে কোড পাওয়া যায়নি। আবার চেষ্টা করুন।")
        }
        val expiresInSec = (json.long("expires_in") ?: DEFAULT_EXPIRES_IN_SEC)
            .coerceIn(60L, 1_800L)
        val device = GitHubDeviceCode(
            userCode = userCode,
            // Server-supplied URIs are auto-opened by the UI: only
            // https://github.com may ever be opened (L1).
            verificationUri = validGitHubUri(json.str("verification_uri"))
                ?: DEFAULT_VERIFICATION_URI,
            verificationUriComplete =
                validGitHubUri(json.str("verification_uri_complete")),
            expiresAtMs = System.currentTimeMillis() + expiresInSec * 1_000L,
            intervalSec = (json.long("interval") ?: DEFAULT_INTERVAL_SEC)
                .coerceIn(1L, 60L),
            deviceCode = deviceCode,
            clientId = clientId,
            scopes = safeScopes,
            generation = generation,
        )
        _state.value = GitHubAuthState.WaitingForUser(
            userCode = device.userCode,
            verificationUri = device.verificationUri,
            expiresAtMs = device.expiresAtMs,
        )
        return device
    }

    /**
     * Step 2: poll until the user approves, the code expires, or the calling
     * coroutine is cancelled. Honours GitHub's `slow_down` (+5 s each time).
     * On success the token is verified and stored encrypted; only the
     * non-secret [ConnectorStatus] is returned.
     */
    suspend fun pollForToken(device: GitHubDeviceCode): ConnectorStatus {
        // Poll with the client id that issued the code, not whatever is
        // configured now (M2).
        val clientId = device.clientId.ifBlank { clientId() }
            ?: throw GitHubOAuthException("no_client_id", "GitHub OAuth Client ID সেট করা নেই।")
        var intervalSec = device.intervalSec.coerceIn(1L, 60L)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                requireGenerationCurrent(device.generation)
                val remainingMs = device.expiresAtMs - System.currentTimeMillis()
                if (remainingMs <= 0) {
                    throw fail(
                        "expired_token",
                        "কোডটির মেয়াদ শেষ হয়ে গেছে। নতুন কোড নিয়ে আবার চেষ্টা করুন।",
                    )
                }
                // Never sleep past the code's expiry (L3).
                delay(minOf(intervalSec * 1_000L, remainingMs))
                val json = try {
                    postForm(
                        TOKEN_URL,
                        mapOf(
                            "client_id" to clientId,
                            "device_code" to device.deviceCode,
                            "grant_type" to DEVICE_GRANT_TYPE,
                        ),
                        reportFailure = false,
                    )
                } catch (e: GitHubOAuthException) {
                    // Transient network/5xx during polling must not kill
                    // the flow: retry until the code itself expires (M8).
                    if (e.code == "network" || e.code.startsWith("http_5")) {
                        continue
                    }
                    throw e
                }
                val accessToken = json.str("access_token")
                if (!accessToken.isNullOrBlank()) {
                    val tokenType = json.str("token_type")
                    if (!tokenType.isNullOrBlank() &&
                        !tokenType.equals("bearer", ignoreCase = true)
                    ) {
                        throw fail(
                            "bad_response",
                            "GitHub অপ্রত্যাশিত টোকেন দিয়েছে। আবার চেষ্টা করুন।",
                        )
                    }
                    // Granted scopes may be narrower than requested if
                    // the user unchecked boxes on GitHub (M1).
                    json.str("scope")?.takeIf { it.isNotBlank() }?.let { scope ->
                        requireRepoWriteScope(
                            scope.split(' ', ',').map { it.trim() }
                                .filter { it.isNotEmpty() },
                        )
                    }
                    return saveAndVerify(
                        accessToken = accessToken,
                        refreshToken = json.str("refresh_token"),
                        expiresInSec = json.long("expires_in"),
                        generation = device.generation,
                    )
                }
                when (val error = json.str("error")) {
                    "authorization_pending" -> Unit // keep polling
                    "slow_down" -> {
                        // Adopt the server-sent interval when present (L3).
                        val serverInterval = json.long("interval")
                        intervalSec = if (serverInterval != null) {
                            serverInterval.coerceIn(1L, 60L)
                        } else {
                            (intervalSec + SLOW_DOWN_EXTRA_SEC).coerceAtMost(60L)
                        }
                    }
                    "expired_token" -> throw fail(
                        error,
                        "কোডটির মেয়াদ শেষ হয়ে গেছে। নতুন কোড নিয়ে আবার চেষ্টা করুন।",
                    )
                    "access_denied" -> throw fail(
                        error,
                        "GitHub-এ অনুমতি দেওয়া হয়নি, তাই যুক্ত হওয়া যায়নি।",
                    )
                    else -> throw fail(
                        error ?: "bad_response",
                        "GitHub যুক্ত হতে পারেনি। আবার চেষ্টা করুন।" +
                            errorDescriptionSuffix(json.str("error_description")),
                    )
                }
            }
        } catch (e: CancellationException) {
            _state.value = GitHubAuthState.Cancelled
            throw e
        }
    }

    /**
     * One-call connect: request a code, hand it to [onUserCode] for display
     * (show the code + open the verification URI), then poll to completion.
     */
    suspend fun connectWithDeviceFlow(
        scopes: List<String> = DEFAULT_SCOPES,
        onUserCode: (GitHubDeviceCode) -> Unit,
    ): ConnectorStatus {
        val device = startDeviceFlow(scopes)
        onUserCode(device)
        return pollForToken(device)
    }

    // --- PAT fallback -------------------------------------------------------

    /**
     * Fallback when no OAuth app/client id exists: the user pastes a
     * Personal Access Token. It is verified against `GET /user` BEFORE
     * saving (a mistyped token is never stored), then kept encrypted.
     * The token itself is never echoed back, logged, or put in [state].
     */
    suspend fun connectWithPat(personalAccessToken: String): ConnectorStatus {
        val generation = bumpGeneration()
        val token = personalAccessToken.trim()
        if (token.isBlank()) {
            throw fail("empty_token", "টোকেন খালি — GitHub থেকে বানানো টোকেনটি বসান।")
        }
        val user = try {
            GitHubClient(tokenProvider = { token }, http = http).me()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubException) {
            throw fail(
                if (e.isAuthError) "pat_invalid" else "pat_check_failed",
                if (e.isAuthError) {
                    "টোকেনটি GitHub গ্রহণ করেনি। টোকেন ঠিক আছে কিনা ও মেয়াদ শেষ হয়েছে কিনা দেখুন।"
                } else {
                    "টোকেন যাচাই করা যায়নি (ইন্টারনেট বা GitHub-এর সমস্যা হতে পারে)। আবার চেষ্টা করুন।"
                },
            )
        } catch (e: IOException) {
            throw fail(
                "network",
                "ইন্টারনেট সংযোগ পাওয়া যাচ্ছে না। সংযোগ ঠিক করে আবার চেষ্টা করুন।",
            )
        }
        // A classic PAT without repo scope connects but every write
        // would fail 403: refuse it up front with the reason (M1).
        // Fine-grained PATs send no scope header (null = unknown) and
        // are accepted; their per-repo permissions surface on first use.
        requireRepoWriteScope(user.oauthScopes)
        requireGenerationCurrent(generation)
        store.saveToken(
            connectorId = Connectors.GITHUB.id,
            token = token,
            accountLabel = user.login,
            verified = true,
        )
        _state.value = GitHubAuthState.Connected(user.login)
        return store.status(Connectors.GITHUB.id)
    }

    /**
     * Mint a fresh access token from the stored refresh token (M3).
     * Classic OAuth App tokens do not expire, so this only matters when
     * the configured app issues expiring tokens; without it such a
     * connection dead-ended at expiry while the UI implied it was
     * recoverable. On `invalid_grant` the dead credential is erased and
     * the user is told to reconnect.
     */
    suspend fun refreshAccessToken(): ConnectorStatus {
        val generation = connectGeneration.get()
        val clientId = clientId() ?: throw fail(
            "no_client_id",
            "GitHub OAuth Client ID সেট করা নেই। আবার যুক্ত হোন।",
        )
        val refreshToken = store.refreshTokenFor(Connectors.GITHUB.id)
            ?: throw fail(
                "no_refresh_token",
                "GitHub সংযোগের মেয়াদ শেষ। আবার যুক্ত হোন।",
            )
        val json = postForm(
            TOKEN_URL,
            mapOf(
                "client_id" to clientId,
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
            ),
        )
        json.str("error")?.let { error ->
            if (error == "invalid_grant") {
                disconnect()
                throw fail(
                    error,
                    "GitHub সংযোগের মেয়াদ শেষ হয়ে গেছে। আবার যুক্ত হোন।",
                )
            }
            throw fail(
                error,
                "GitHub সংযোগ নবায়ন করা যায়নি। আবার যুক্ত হোন।" +
                    errorDescriptionSuffix(json.str("error_description")),
            )
        }
        val accessToken = json.str("access_token")?.takeIf { it.isNotBlank() }
            ?: throw fail(
                "bad_response",
                "GitHub সংযোগ নবায়ন করা যায়নি। আবার যুক্ত হোন।",
            )
        requireGenerationCurrent(generation)
        store.updateOAuthAccessToken(
            connectorId = Connectors.GITHUB.id,
            accessToken = accessToken,
            expiresAtEpochMs = json.long("expires_in")
                ?.takeIf { it > 0 }
                ?.let { System.currentTimeMillis() + it * 1_000L }
                ?: 0L,
            rotatedRefreshToken = json.str("refresh_token"),
        )
        val status = store.status(Connectors.GITHUB.id)
        _state.value = GitHubAuthState.Connected(status.accountLabel)
        return status
    }

    // --- internals ----------------------------------------------------------

    /**
     * Store a freshly issued OAuth token. Verification is best-effort here
     * (unlike the PAT path): the token just came from GitHub, so a transient
     * `GET /user` failure must not throw away a good connection — it is
     * saved unverified and the login label fills in on the next check.
     */
    private suspend fun saveAndVerify(
        accessToken: String,
        refreshToken: String?,
        expiresInSec: Long?,
        generation: Long,
    ): ConnectorStatus {
        val user = try {
            GitHubClient(tokenProvider = { accessToken }, http = http).me()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubException) {
            // A definitive 401 means the token is dead: never store it
            // as Connected (M1). Transient failures still save
            // unverified, as documented above.
            if (e.isAuthError) {
                throw fail(
                    "token_rejected",
                    "GitHub টোকেনটি গ্রহণ করেনি। আবার যুক্ত হওয়ার চেষ্টা করুন।",
                )
            }
            null
        } catch (e: Exception) {
            null
        }
        if (user != null) requireRepoWriteScope(user.oauthScopes)
        val login = user?.login
        // Disconnect/new flow during verification wins (M2).
        requireGenerationCurrent(generation)
        store.saveToken(
            connectorId = Connectors.GITHUB.id,
            token = accessToken,
            accountLabel = login,
            verified = login != null,
            expiresAtEpochMs = expiresInSec
                ?.takeIf { it > 0 }
                ?.let { System.currentTimeMillis() + it * 1_000L }
                ?: 0L,
            refreshToken = refreshToken,
        )
        _state.value = GitHubAuthState.Connected(login)
        return store.status(Connectors.GITHUB.id)
    }

    private fun bumpGeneration(): Long = connectGeneration.incrementAndGet()

    /**
     * Refuse to save when a disconnect / new flow / client-id change
     * superseded this attempt (M2). State is left untouched: whoever
     * superseded us already set it.
     */
    private fun requireGenerationCurrent(generation: Long) {
        if (connectGeneration.get() != generation) {
            throw GitHubOAuthException(
                "superseded",
                "যুক্ত হওয়ার চেষ্টাটি বাতিল করা হয়েছে।",
            )
        }
    }

    /** Block a credential GitHub says has no repo write scope (M1). */
    private fun requireRepoWriteScope(scopes: List<String>?) {
        if (gitHubScopesAllowRepoWrite(scopes) == false) {
            throw fail(
                "insufficient_scope",
                "এই টোকেনে রিপোজিটরিতে লেখার অনুমতি (repo scope) নেই। " +
                    "repo অনুমতিসহ নতুন টোকেন বানিয়ে আবার চেষ্টা করুন।",
            )
        }
    }

    /** Only https://github.com URIs may be handed to the UI to open (L1). */
    private fun validGitHubUri(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        val parsed = runCatching { java.net.URI(uri.trim()) }.getOrNull()
            ?: return null
        return uri.trim().takeIf {
            parsed.scheme.equals("https", ignoreCase = true) &&
                parsed.host.equals("github.com", ignoreCase = true) &&
                parsed.userInfo == null
        }
    }

    /** Redacted, capped server error_description suffix (M8). */
    private fun errorDescriptionSuffix(description: String?): String {
        val clean = description?.let { redactSecrets(it).trim() }
            ?.takeIf { it.isNotBlank() } ?: return ""
        return " (" + clean.take(200) + ")"
    }

    private fun fail(code: String, messageBn: String): GitHubOAuthException {
        _state.value = GitHubAuthState.Failed(messageBn)
        return GitHubOAuthException(code, messageBn)
    }

    private fun deviceCodeErrorBn(
        error: String,
        description: String? = null,
    ): String = when (error) {
        "incorrect_client_credentials", "unauthorized_client" ->
            "Client ID ঠিক নেই, অথবা OAuth App-এ Device Flow চালু করা নেই। " +
                "GitHub OAuth App সেটিংসে “Enable Device Flow” চালু করে আবার চেষ্টা করুন।"
        else -> "GitHub থেকে কোড পাওয়া যায়নি। আবার চেষ্টা করুন।" +
            errorDescriptionSuffix(description)
    }

    /**
     * Form POST to the github.com/login endpoints, JSON response. Never
     * logs the body. Cancellation cancels the wire call (M9); the body
     * is size-capped (L4). [reportFailure] false lets the poll loop
     * retry transient failures without flickering state to Failed (M8).
     */
    private suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        reportFailure: Boolean = true,
    ): Map<String, Any?> = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().apply {
            fields.forEach { (name, value) -> add(name, value) }
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", Http.USER_AGENT)
            .post(body)
            .build()
        val call = http.newCall(request)
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion {
            cause -> if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { response ->
                val text = readBodyCapped(response)
                val json = runCatching {
                    MiniJson.parse(text).asObjectOrNull()
                }.getOrNull()
                // GitHub reports device-flow errors as JSON (often HTTP
                // 200 with an "error" field); hand those to the caller.
                // A token in an error-status response is not trusted.
                if (json != null &&
                    (response.isSuccessful || json.str("error") != null)
                ) {
                    json
                } else {
                    throw GitHubOAuthException(
                        "http_${response.code}",
                        "GitHub-এর সঙ্গে যোগাযোগ করা যায়নি (HTTP ${response.code})। আবার চেষ্টা করুন।",
                    )
                }
            }
        } catch (e: GitHubOAuthException) {
            if (reportFailure) {
                _state.value =
                    GitHubAuthState.Failed(e.message ?: "GitHub যুক্ত হতে পারেনি।")
            }
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().job.isActive) {
                throw CancellationException("GitHub sign-in cancelled")
            }
            val wrapped = GitHubOAuthException(
                "network",
                "ইন্টারনেট সংযোগ পাওয়া যাচ্ছে না। সংযোগ ঠিক করে আবার চেষ্টা করুন।",
            )
            if (reportFailure) {
                _state.value = GitHubAuthState.Failed(wrapped.message!!)
            }
            throw wrapped
        } finally {
            cancelHandle.dispose()
        }
    }

    companion object {
        const val DEVICE_CODE_URL = "https://github.com/login/device/code"
        const val TOKEN_URL = "https://github.com/login/oauth/access_token"
        const val DEFAULT_VERIFICATION_URI = "https://github.com/login/device"
        private const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        private const val DEFAULT_EXPIRES_IN_SEC = 900L
        private const val DEFAULT_INTERVAL_SEC = 5L
        private const val SLOW_DOWN_EXTRA_SEC = 5L

        /**
         * Default scopes for repo work (contents, issues, PRs, Actions
         * reads on private repos) plus the login label. `workflow` is
         * deliberately NOT requested by default (H2/M1): it lets the
         * token push CI config that runs with Actions secrets, so it is
         * an explicit opt-in via startDeviceFlow(scopes = ... + "workflow")
         * only when the user actually wants workflow pushes.
         * NOTE: Connectors.GITHUB.scopes still lists workflow for the
         * PAT help text; that file is outside this slice.
         */
        val DEFAULT_SCOPES: List<String> = listOf("repo", "read:user")

        /**
         * Process-wide connect generation (M2). Static because the UI
         * creates short-lived GitHubOAuth instances: a disconnect on one
         * instance must invalidate a poll running on another.
         */
        private val connectGeneration = AtomicLong(0L)

        /** Where the user creates a PAT for the fallback path. */
        val PAT_HELP_URL: String = Connectors.GITHUB.tokenHelpUrl
            ?: "https://github.com/settings/tokens"

        /** Bengali hint for the PAT fallback dialog. */
        val PAT_HELP_BN: String = Connectors.GITHUB.tokenHelpBn
    }
}
