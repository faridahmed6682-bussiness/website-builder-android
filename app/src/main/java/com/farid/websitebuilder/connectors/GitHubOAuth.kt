package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.net.Http
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        config.setClientId(Connectors.GITHUB.id, clientId)
        if (!store.isConnected(Connectors.GITHUB.id)) {
            _state.value =
                if (clientId.isNullOrBlank()) GitHubAuthState.NeedsClientId
                else GitHubAuthState.Idle
        }
    }

    fun status(): ConnectorStatus = store.status(Connectors.GITHUB.id)

    fun isConnected(): Boolean = store.isConnected(Connectors.GITHUB.id)

    /** Erase the stored token and return to the disconnected state. */
    fun disconnect() {
        store.disconnect(Connectors.GITHUB.id)
        _state.value =
            if (clientId() == null) GitHubAuthState.NeedsClientId else GitHubAuthState.Idle
    }

    /** UI calls this when the user abandons a waiting dialog. */
    fun markCancelled() {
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
        val json = postForm(
            DEVICE_CODE_URL,
            mapOf("client_id" to clientId, "scope" to scopes.joinToString(" ")),
        )
        json.str("error")?.let { error ->
            throw fail(error, deviceCodeErrorBn(error))
        }
        val deviceCode = json.str("device_code")
        val userCode = json.str("user_code")
        if (deviceCode.isNullOrBlank() || userCode.isNullOrBlank()) {
            throw fail("bad_response", "GitHub থেকে কোড পাওয়া যায়নি। আবার চেষ্টা করুন।")
        }
        val expiresInSec = json.long("expires_in") ?: DEFAULT_EXPIRES_IN_SEC
        val device = GitHubDeviceCode(
            userCode = userCode,
            verificationUri = json.str("verification_uri") ?: DEFAULT_VERIFICATION_URI,
            verificationUriComplete = json.str("verification_uri_complete"),
            expiresAtMs = System.currentTimeMillis() + expiresInSec * 1_000L,
            intervalSec = (json.long("interval") ?: DEFAULT_INTERVAL_SEC).coerceAtLeast(1L),
            deviceCode = deviceCode,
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
        val clientId = clientId()
            ?: throw GitHubOAuthException("no_client_id", "GitHub OAuth Client ID সেট করা নেই।")
        var intervalSec = device.intervalSec
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (device.isExpired) {
                    throw fail(
                        "expired_token",
                        "কোডটির মেয়াদ শেষ হয়ে গেছে। নতুন কোড নিয়ে আবার চেষ্টা করুন।",
                    )
                }
                delay(intervalSec * 1_000L)
                val json = postForm(
                    TOKEN_URL,
                    mapOf(
                        "client_id" to clientId,
                        "device_code" to device.deviceCode,
                        "grant_type" to DEVICE_GRANT_TYPE,
                    ),
                )
                val accessToken = json.str("access_token")
                if (!accessToken.isNullOrBlank()) {
                    return saveAndVerify(
                        accessToken = accessToken,
                        refreshToken = json.str("refresh_token"),
                        expiresInSec = json.long("expires_in"),
                    )
                }
                when (val error = json.str("error")) {
                    "authorization_pending" -> Unit // keep polling
                    "slow_down" -> intervalSec += SLOW_DOWN_EXTRA_SEC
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
                        "GitHub যুক্ত হতে পারেনি। আবার চেষ্টা করুন।",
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
        store.saveToken(
            connectorId = Connectors.GITHUB.id,
            token = token,
            accountLabel = user.login,
            verified = true,
        )
        _state.value = GitHubAuthState.Connected(user.login)
        return store.status(Connectors.GITHUB.id)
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
    ): ConnectorStatus {
        val login = try {
            GitHubClient(tokenProvider = { accessToken }, http = http).me().login
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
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

    private fun fail(code: String, messageBn: String): GitHubOAuthException {
        _state.value = GitHubAuthState.Failed(messageBn)
        return GitHubOAuthException(code, messageBn)
    }

    private fun deviceCodeErrorBn(error: String): String = when (error) {
        "incorrect_client_credentials", "unauthorized_client" ->
            "Client ID ঠিক নেই, অথবা OAuth App-এ Device Flow চালু করা নেই। " +
                "GitHub OAuth App সেটিংসে “Enable Device Flow” চালু করে আবার চেষ্টা করুন।"
        else -> "GitHub থেকে কোড পাওয়া যায়নি। আবার চেষ্টা করুন।"
    }

    /** Form POST to the github.com/login endpoints, JSON response. Never logs the body. */
    private suspend fun postForm(url: String, fields: Map<String, String>): Map<String, Any?> =
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder().apply {
                fields.forEach { (name, value) -> add(name, value) }
            }.build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", Http.USER_AGENT)
                .post(body)
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val json = runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
                    // GitHub reports device-flow errors as JSON (often HTTP 200
                    // with an "error" field); hand those to the caller. Only a
                    // non-JSON failure is a transport-level error here.
                    json ?: throw GitHubOAuthException(
                        "http_${response.code}",
                        "GitHub-এর সঙ্গে যোগাযোগ করা যায়নি (HTTP ${response.code})। আবার চেষ্টা করুন।",
                    )
                }
            } catch (e: GitHubOAuthException) {
                _state.value = GitHubAuthState.Failed(e.message ?: "GitHub যুক্ত হতে পারেনি।")
                throw e
            } catch (e: IOException) {
                val wrapped = GitHubOAuthException(
                    "network",
                    "ইন্টারনেট সংযোগ পাওয়া যাচ্ছে না। সংযোগ ঠিক করে আবার চেষ্টা করুন।",
                )
                _state.value = GitHubAuthState.Failed(wrapped.message!!)
                throw wrapped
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
         * Scopes for repo work (contents, issues, PRs, Actions reads on
         * private repos) plus the login label. Matches [Connectors.GITHUB];
         * callers may pass a narrower/wider set (e.g. add "workflow" only
         * if the app must push workflow files).
         */
        val DEFAULT_SCOPES: List<String> = Connectors.GITHUB.scopes

        /** Where the user creates a PAT for the fallback path. */
        val PAT_HELP_URL: String = Connectors.GITHUB.tokenHelpUrl
            ?: "https://github.com/settings/tokens"

        /** Bengali hint for the PAT fallback dialog. */
        val PAT_HELP_BN: String = Connectors.GITHUB.tokenHelpBn
    }
}
