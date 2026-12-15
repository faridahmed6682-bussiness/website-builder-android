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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /**
     * ConnectorStore credential generation at issue time (pass-4
     * M5). The store bumps it on every save/disconnect and checks
     * it atomically with the write, so a disconnect/reconnect —
     * even disconnect → reconnect → disconnect, which the old
     * connected/connected-at snapshot could not tell apart (ABA) —
     * supersedes this code and it cannot resurrect a token.
     */
    internal val snapshotGeneration: Long = 0L,
) {
    val isExpired: Boolean get() = System.currentTimeMillis() >= expiresAtMs

    /** Bengali instruction line for the connect dialog. Contains no secret. */
    val instructionBn: String
        get() = "Open $verificationUri in your browser and enter this code: $userCode"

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
            else -> GitHubAuthState.Idle
        }
    }

    // --- configuration ----------------------------------------------------

    /**
     * Configured OAuth client id, or the built-in Nexus Agent 6682
     * GitHub App client id (public identifier, not a secret) so
     * one-click connect works with no setup. Installing the app
     * ([INSTALL_URL]) grants it repo access; the device flow then
     * issues a user token bounded by that installation. No app
     * private key / client secret is ever in the APK.
     */
    fun clientId(): String? =
        config.clientId(Connectors.GITHUB.id) ?: DEFAULT_CLIENT_ID

    /** Set/clear the OAuth client id (from a GitHub OAuth App, device flow on). */
    fun setClientId(clientId: String?) {
        // A device code issued under the old client id must not complete.
        bumpGeneration()
        config.setClientId(Connectors.GITHUB.id, clientId)
        if (!store.isConnected(Connectors.GITHUB.id)) {
            _state.value =
                GitHubAuthState.Idle
        }
    }

    fun status(): ConnectorStatus = store.status(Connectors.GITHUB.id)

    fun isConnected(): Boolean = store.isConnected(Connectors.GITHUB.id)

    /**
     * Erase the stored token and return to the disconnected state.
     * Authoritative (M2): bumping the generation first means an
     * in-flight poll/PAT connect — possibly on another GitHubOAuth
     * instance — can no longer save a token afterwards.
     *
     * NOTE for the UI slice (pass-3 M3): disconnect and client-id
     * edits MUST route through [disconnect]/[setClientId] here, not
     * ConnectorStore/ConnectorConfig directly. Direct store/config
     * writes are mitigated by snapshot checks in the poll/PAT/refresh
     * paths, but only this route also cancels state immediately.
     */
    /** Returns true when the stored credential was actually erased. */
    fun disconnect(): Boolean {
        bumpGeneration()
        val erased = store.disconnect(Connectors.GITHUB.id)
        val status = store.status(Connectors.GITHUB.id)
        _state.value = when {
            // Erase failed and the credential is still stored:
            // showing Idle/NeedsClientId would claim disconnected
            // while the token remains usable.
            !erased && status.connected ->
                GitHubAuthState.Connected(status.accountLabel)
            else -> GitHubAuthState.Idle
        }
        return erased
    }

    /** UI calls this when the user abandons a waiting dialog. */
    fun markCancelled() {
        bumpGeneration()
        if (_state.value is GitHubAuthState.WaitingForUser) {
            // Cancelling a RE-connect attempt does not disconnect
            // the credential that was already stored.
            val status = store.status(Connectors.GITHUB.id)
            _state.value = if (status.connected) {
                GitHubAuthState.Connected(status.accountLabel)
            } else {
                GitHubAuthState.Cancelled
            }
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
            // Pass-4 L3: a failed connect attempt must not flip a
            // still-connected credential's state to NeedsClientId.
            if (!store.isConnected(Connectors.GITHUB.id)) {
                _state.value = GitHubAuthState.NeedsClientId
            }
            throw GitHubOAuthException(
                "no_client_id",
                "GitHub OAuth Client ID is not set. Enter a Client ID in Settings, " +
                    "or connect with a Personal Access Token.",
            )
        }
        // Starting a flow supersedes any earlier in-flight one (M2), and
        // requested scopes are intersected with the allowlist so no
        // caller can widen the grant (L3).
        val generation = bumpGeneration()
        val snapshotGeneration = store.generation(Connectors.GITHUB.id)
        val safeScopes = sanitizeGitHubScopes(scopes)
        val json = postForm(
            DEVICE_CODE_URL,
            mapOf(
                "client_id" to clientId,
                "scope" to if (isGitHubAppClientId(clientId)) ""
                else safeScopes.joinToString(" "),
            ),
            generation = generation,
        )
        json.str("error")?.let { error ->
            throw fail(
                error,
                deviceCodeErrorBn(error, json.str("error_description")),
                generation,
            )
        }
        val deviceCode = json.str("device_code")
        val userCode = json.str("user_code")
        // Pass-4 L4: the user code is rendered/clipboarded by the
        // UI; only the documented shape may reach it.
        if (deviceCode.isNullOrBlank() || userCode.isNullOrBlank() ||
            userCode.length !in 4..16 ||
            !Regex("""[A-Za-z0-9]+(?:-[A-Za-z0-9]+)+""").matches(userCode)
        ) {
            throw fail(
                "bad_response",
                "Could not get a code from GitHub. Please try again.",
                generation,
            )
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
                .coerceIn(1L, MAX_INTERVAL_SEC),
            deviceCode = deviceCode,
            clientId = clientId,
            scopes = safeScopes,
            generation = generation,
            snapshotGeneration = snapshotGeneration,
        )
        requireGenerationCurrent(generation)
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
            ?: throw GitHubOAuthException("no_client_id", "GitHub OAuth Client ID is not set.")
        var intervalSec = device.intervalSec.coerceIn(1L, MAX_INTERVAL_SEC)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                requireGenerationCurrent(device.generation)
                requireDeviceSnapshotCurrent(device)
                val remainingMs = device.expiresAtMs - System.currentTimeMillis()
                if (remainingMs <= 0) {
                    throw fail(
                        "expired_token",
                        "The code has expired. Get a new code and try again.",
                        device.generation,
                    )
                }
                // Never sleep past the code's expiry, and never poll
                // once after it either (pass-4 L3).
                delay(minOf(intervalSec * 1_000L, remainingMs))
                if (System.currentTimeMillis() >= device.expiresAtMs) {
                    throw fail(
                        "expired_token",
                        "The code has expired. Get a new code and try again.",
                        device.generation,
                    )
                }
                val json = try {
                    postForm(
                        TOKEN_URL,
                        mapOf(
                            "client_id" to clientId,
                            "device_code" to device.deviceCode,
                            "grant_type" to DEVICE_GRANT_TYPE,
                        ),
                        reportFailure = false,
                        generation = device.generation,
                    )
                } catch (e: GitHubOAuthException) {
                    // Transient network/5xx during polling must not kill
                    // the flow: retry until the code itself expires (M8).
                    // Pass-4 L3: a 429 during polling is transient
                    // too — retry until the code itself expires.
                    if (e.code == "network" || e.code.startsWith("http_5") ||
                        e.code == "http_429"
                    ) {
                        continue
                    }
                    throw e
                }
                // Pass-5 M7: an `error` field wins over any token
                // riding in the same body.
                val accessToken = json.str("access_token")
                    ?.takeIf { json.str("error") == null }
                if (!accessToken.isNullOrBlank()) {
                    val tokenType = json.str("token_type")
                    if (!tokenType.isNullOrBlank() &&
                        !tokenType.equals("bearer", ignoreCase = true)
                    ) {
                        throw fail(
                            "bad_response",
                            "GitHub returned an unexpected token. Please try again.",
                            device.generation,
                        )
                    }
                    // Granted scopes may be narrower than requested if
                    // the user unchecked boxes on GitHub (M1). A scope
                    // field present but blank means NO scopes granted.
                    // Pass-4 M6: persist the scopes GitHub actually
                    // granted, so excess-scope warnings can fire.
                    val grantedScopes = if (isGitHubAppClientId(clientId)) {
                        // GitHub App user token: permissions come
                        // from the app installation, not OAuth
                        // scopes (scope field is empty) — unknown.
                        null
                    } else if (json.containsKey("scope")) {
                        sanitizeGitHubGrantedScopes(
                            (json.str("scope") ?: "")
                                .split(' ', ',').map { it.trim() }
                                .filter { it.isNotEmpty() },
                        )
                            .also {
                                requireRepoWriteScope(it, device.generation)
                            }
                    } else {
                        null
                    }
                    return saveAndVerify(
                        accessToken = accessToken,
                        refreshToken = json.str("refresh_token"),
                        expiresInSec = json.long("expires_in"),
                        generation = device.generation,
                        device = device,
                        grantedScopes = grantedScopes,
                    )
                }
                when (val error = json.str("error")) {
                    "authorization_pending" -> Unit // keep polling
                    "slow_down" -> {
                        // Pass-5 L6: slow_down only ever RAISES the
                        // interval — a server-sent interval lower
                        // than the current one must not make the
                        // poll hammer the token endpoint.
                        val serverInterval = json.long("interval") ?: 0L
                        // Honour a server interval above the old
                        // 60s cap instead of polling faster than
                        // GitHub instructed and earning slow_down
                        // forever; the code expiry still bounds it.
                        intervalSec = maxOf(
                            intervalSec + SLOW_DOWN_EXTRA_SEC,
                            serverInterval,
                        ).coerceAtMost(MAX_INTERVAL_SEC)
                    }
                    "expired_token" -> throw fail(
                        error,
                        "The code has expired. Get a new code and try again.",
                        device.generation,
                    )
                    "access_denied" -> throw fail(
                        error,
                        "Permission was not granted on GitHub, so connecting failed.",
                        device.generation,
                    )
                    else -> throw fail(
                        error ?: "bad_response",
                        "Could not connect to GitHub. Please try again." +
                            errorDescriptionSuffix(json.str("error_description")),
                        device.generation,
                    )
                }
            }
        } catch (e: CancellationException) {
            // A superseded attempt must not overwrite the state of
            // whoever superseded it (pass-3 M3).
            if (connectGeneration.get() == device.generation) {
                _state.value = GitHubAuthState.Cancelled
            }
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
        val snapshotGeneration = store.generation(Connectors.GITHUB.id)
        val token = personalAccessToken.trim()
        if (token.isBlank()) {
            throw fail(
                "empty_token",
                "Token is empty — paste the token created on GitHub.",
                generation,
            )
        }
        // Pass-4 M4: refuse a malformed paste (smart quote, Bengali
        // character, embedded space) BEFORE it reaches an
        // Authorization header, whose validation exception embeds
        // the full token in its message.
        if (!isValidGitHubCredentialFormat(token)) {
            throw fail(
                "pat_malformed",
                "The token format does not look right — copy it exactly from GitHub, " +
                    "with no spaces or other characters in between.",
                generation,
            )
        }
        val user = try {
            GitHubClient(tokenProvider = { token }, http = http).me()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubException) {
            throw fail(
                if (e.isAuthError) "pat_invalid" else "pat_check_failed",
                if (e.isAuthError) {
                    "GitHub did not accept the token. Check that the token is correct and has not expired."
                } else {
                    "The token could not be verified (it may be an internet or GitHub problem). Please try again."
                },
                generation,
            )
        } catch (e: IOException) {
            throw fail(
                "network",
                "No internet connection. Fix the connection and try again.",
                generation,
            )
        } catch (e: IllegalArgumentException) {
            // Pass-4 M4: never surface e.message here — header
            // validation errors embed the credential itself.
            throw fail(
                "pat_malformed",
                "The token format does not look right — copy it exactly from GitHub.",
                generation,
            )
        }
        // A classic PAT without repo scope connects but every write
        // would fail 403: refuse it up front with the reason (M1).
        // Fine-grained PATs send no scope header (null = unknown) and
        // are accepted; their per-repo permissions surface on first use.
        requireRepoWriteScope(user.oauthScopes, generation)
        requireGenerationCurrent(generation)
        // Atomic check+save against the store generation (pass-4
        // M5): a disconnect landing between the checks above and
        // this write makes the save refuse instead of resurrecting.
        // Granted scopes persist too (pass-4 M6); fine-grained PATs
        // report none (unknown = empty). A pasted App user token
        // (ghu_) gets the same installation check as the device
        // flow: no installation saves unverified with the install
        // reason instead of advertising tools that cannot work.
        val appCredential = isGitHubAppCredential(token, emptyList())
        val verifyError = if (appCredential) {
            gitHubAppVerifyError(installationState(token))
        } else {
            null
        }
        val saved = store.saveToken(
            connectorId = Connectors.GITHUB.id,
            token = token,
            accountLabel = user.login,
            verified = verifyError == null,
            grantedScopes = user.oauthScopes
                ?: if (appCredential) {
                    listOf(APP_PERMISSION_MARKER)
                } else {
                    emptyList()
                },
            // Pass-5 M1: pasting a workflow-scoped PAT is itself
            // the explicit opt-in (help text says so); scopes are
            // still displayed on the card.
            workflowOptIn = user.oauthScopes?.contains("workflow") == true,
            expectedGeneration = snapshotGeneration,
            verifyErrorBn = verifyError,
        )
        if (!saved) throw superseded()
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
        // Single-flight (pass-3 M8): two concurrent executes on an
        // expired-but-refreshable connection must not both spend the
        // same refresh token — with rotation the second would get
        // invalid_grant and erase the credential the first saved.
        val expiredAtEntry = store.status(Connectors.GITHUB.id)
            .expiredButRefreshable
        return refreshMutex.withLock {
            if (expiredAtEntry &&
                !store.status(Connectors.GITHUB.id).expiredButRefreshable &&
                store.status(Connectors.GITHUB.id).connected
            ) {
                // A concurrent refresh already renewed it while we
                // waited for the lock.
                val status = store.status(Connectors.GITHUB.id)
                _state.value = GitHubAuthState.Connected(status.accountLabel)
                return@withLock status
            }
            refreshAccessTokenLocked()
        }
    }

    private suspend fun refreshAccessTokenLocked(): ConnectorStatus {
        val generation = connectGeneration.get()
        val snapshotGeneration = store.generation(Connectors.GITHUB.id)
        val clientId = clientId() ?: throw fail(
            "no_client_id",
            "GitHub OAuth Client ID is not set. Please reconnect.",
            generation,
        )
        val refreshToken = store.refreshTokenFor(Connectors.GITHUB.id)
            ?: throw fail(
                "no_refresh_token",
                "The GitHub connection expired. Please reconnect.",
                generation,
            )
        val json = postForm(
            TOKEN_URL,
            mapOf(
                "client_id" to clientId,
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
            ),
            generation = generation,
        )
        json.str("error")?.let { error ->
            if (error == "invalid_grant") {
                // Erase ONLY the credential this refresh spent
                // (pass-3 M3, pass-4 L3/M5): a reconnect meanwhile
                // (store generation moved), a changed client id, or
                // a different stored refresh token all mean the new
                // credential must survive. The erase itself is
                // generation-conditional and atomic in the store.
                if (connectGeneration.get() == generation &&
                    clientId() == clientId &&
                    store.refreshTokenFor(Connectors.GITHUB.id) == refreshToken &&
                    store.disconnectIfGeneration(
                        Connectors.GITHUB.id,
                        snapshotGeneration,
                    )
                ) {
                    bumpGeneration()
                    _state.value = GitHubAuthState.Idle
                }
                throw fail(
                    error,
                    "The GitHub connection has expired. Please reconnect.",
                    generation,
                )
            }
            throw fail(
                error,
                "The GitHub connection could not be renewed. Please reconnect." +
                    errorDescriptionSuffix(json.str("error_description")),
                generation,
            )
        }
        val accessToken = json.str("access_token")?.takeIf { it.isNotBlank() }
            ?: throw fail(
                "bad_response",
                "The GitHub connection could not be renewed. Please reconnect.",
                generation,
            )
        if (!isValidGitHubCredentialFormat(accessToken)) {
            throw fail(
                "bad_response",
                "GitHub returned an unexpected token. Please reconnect.",
                generation,
            )
        }
        // Re-verify token_type/scope exactly as in the poll path: a
        // narrowed grant must not be stored silently (pass-3 M8).
        val tokenType = json.str("token_type")
        if (!tokenType.isNullOrBlank() &&
            !tokenType.equals("bearer", ignoreCase = true)
        ) {
            throw fail(
                "bad_response",
                "GitHub returned an unexpected token. Please reconnect.",
                generation,
            )
        }
        val grantedScopes = if (isGitHubAppClientId(clientId)) {
            null
        } else if (json.containsKey("scope")) {
            sanitizeGitHubGrantedScopes(
                (json.str("scope") ?: "")
                    .split(' ', ',').map { it.trim() }
                    .filter { it.isNotEmpty() },
            )
                .also { requireRepoWriteScope(it, generation) }
        } else {
            null
        }
        val rotatedRefreshToken = json.str("refresh_token")
            ?.takeIf { it.isNotBlank() }
        if (rotatedRefreshToken != null &&
            !isValidGitHubCredentialFormat(rotatedRefreshToken)
        ) {
            throw fail(
                "bad_response",
                "GitHub returned an unexpected token. Please reconnect.",
                generation,
            )
        }
        requireGenerationCurrent(generation)
        if (clientId() != clientId) throw superseded()
        // Atomic check+write in the store (pass-4 M5): generation
        // and refresh token must still match the ones captured
        // before the network call, or nothing is written.
        val stored = store.updateOAuthAccessToken(
            connectorId = Connectors.GITHUB.id,
            accessToken = accessToken,
            expiresAtEpochMs = gitHubTokenExpiryEpochMs(
                json.long("expires_in"),
                System.currentTimeMillis(),
            ),
            rotatedRefreshToken = rotatedRefreshToken,
            grantedScopes = grantedScopes,
            expectedGeneration = snapshotGeneration,
            expectedRefreshToken = refreshToken,
        )
        if (!stored) throw superseded()
        // The App may have been uninstalled since verification:
        // a definitive no-installation answer downgrades to
        // unverified (install reason, tools unadvertised) instead
        // of refreshing into a verified-but-useless credential.
        // UNKNOWN (transient) preserves the prior verified state,
        // matching reverify's transient-failure rule; the
        // generation captured here, before the network check,
        // keeps a mid-check reconnect from being downgraded.
        if (isGitHubAppCredential(
                accessToken,
                store.status(Connectors.GITHUB.id).grantedScopes,
            )
        ) {
            val generationAfterStore =
                store.generation(Connectors.GITHUB.id)
            if (installationState(accessToken) ==
                GitHubInstallationState.NOT_INSTALLED
            ) {
                store.markUnverified(
                    Connectors.GITHUB.id,
                    APP_NOT_INSTALLED_REASON,
                    expectedGeneration = generationAfterStore,
                )
            }
        }
        val status = store.status(Connectors.GITHUB.id)
        _state.value = GitHubAuthState.Connected(status.accountLabel)
        return status
    }

    /**
     * Re-verify a stored-but-unverified credential (pass-4 M7):
     * tools are not advertised while unverified, so there must be a
     * way back that does not require disconnecting. Refreshes first
     * when expired-but-refreshable, then `GET /user` (plus
     * `GET /user/installations` for App credentials — authorized
     * but not installed stays unverified with the install reason);
     * success marks verified (with label + granted scopes), a
     * definitive auth / scope / no-installation failure marks
     * unverified with the reason.
     */
    suspend fun reverify(): ConnectorStatus {
        val before = store.status(Connectors.GITHUB.id)
        if (!before.connected) {
            throw fail(
                "not_connected",
                "GitHub is not connected — connect it first.",
            )
        }
        if (before.expiredButRefreshable) refreshAccessToken()
        val generation = store.generation(Connectors.GITHUB.id)
        val token = store.tokenFor(Connectors.GITHUB.id)
            ?: throw fail("not_connected", "GitHub is not connected — connect it first.")
        val user = try {
            GitHubClient(tokenProvider = { token }, http = http).me()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitHubException) {
            if (e.isAuthError) {
                store.markUnverified(
                    Connectors.GITHUB.id,
                    "GitHub did not accept the token — please reconnect",
                    expectedGeneration = generation,
                )
                throw fail(
                    "token_rejected",
                    "GitHub did not accept the token. Please reconnect.",
                )
            }
            throw fail(
                "verify_failed",
                "Could not verify (it may be an internet or GitHub problem). Please try again.",
            )
        } catch (e: Exception) {
            throw fail(
                "verify_failed",
                "Could not verify. Please try again.",
            )
        }
        if (gitHubScopesAllowRepoWrite(user.oauthScopes) == false) {
            store.markUnverified(
                Connectors.GITHUB.id,
                "The token has no repo permission — reconnect with repo permission",
                expectedGeneration = generation,
            )
            throw fail(
                "insufficient_scope",
                "This token does not have permission to write to repositories (repo scope). " +
                    "Create a new token with repo permission and reconnect.",
            )
        }
        // App credentials verify only with a real installation:
        // /user alone proves authorization, not repo access. A
        // definitive no-installation answer marks unverified with
        // the install reason (tools stay unadvertised); a transient
        // check failure leaves the prior state untouched, like a
        // transient /user failure above.
        val appCredential = isGitHubAppCredential(
            token,
            store.status(Connectors.GITHUB.id).grantedScopes,
        )
        if (appCredential) {
            when (installationState(token)) {
                GitHubInstallationState.INSTALLED -> Unit
                GitHubInstallationState.NOT_INSTALLED -> {
                    store.markUnverified(
                        Connectors.GITHUB.id,
                        APP_NOT_INSTALLED_REASON,
                        expectedGeneration = generation,
                    )
                    throw fail(
                        "app_not_installed",
                        APP_NOT_INSTALLED_REASON + ".",
                    )
                }
                GitHubInstallationState.UNKNOWN -> throw fail(
                    "verify_failed",
                    APP_INSTALL_CHECK_FAILED_REASON + ".",
                )
            }
        }
        val marked = store.markVerified(
            Connectors.GITHUB.id,
            accountLabel = user.login,
            expectedGeneration = generation,
            grantedScopes = user.oauthScopes
                ?: if (appCredential) {
                    listOf(APP_PERMISSION_MARKER)
                } else {
                    null
                },
        )
        if (!marked) throw superseded()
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
        generation: Long,
        device: GitHubDeviceCode? = null,
        grantedScopes: List<String>? = null,
    ): ConnectorStatus {
        if (!isValidGitHubCredentialFormat(accessToken) ||
            (!refreshToken.isNullOrBlank() &&
                !isValidGitHubCredentialFormat(refreshToken))
        ) {
            throw fail(
                "bad_response",
                "GitHub returned an unexpected token. Please try connecting again.",
                generation,
            )
        }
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
                    "GitHub did not accept the token. Please try connecting again.",
                    generation,
                )
            }
            null
        } catch (e: Exception) {
            null
        }
        if (user != null) requireRepoWriteScope(user.oauthScopes, generation)
        val login = user?.login
        // App user tokens are issued on authorization alone: with
        // no installation they read /user but no repository, so
        // /user success must NOT verify them. Check
        // /user/installations; no installation (or an unreadable
        // answer) saves UNVERIFIED with the install reason — tools
        // stay unadvertised and Install + Verify again completes
        // the connection without redoing the device flow.
        val appCredential = isGitHubAppCredential(
            accessToken,
            grantedScopes ?: emptyList(),
        ) || device?.clientId?.let { isGitHubAppClientId(it) } == true
        var verified = login != null
        var verifyError: String? = if (verified) {
            null
        } else {
            "Verification did not complete — tap Verify again"
        }
        if (verified && appCredential) {
            verifyError = gitHubAppVerifyError(
                installationState(accessToken),
            )
            verified = verifyError == null
        }
        // Disconnect/new flow during verification wins (M2); the
        // store write itself is generation-conditional and atomic
        // (pass-4 M5), so a disconnect landing after these checks
        // still cannot be resurrected. Granted scopes persist
        // (pass-4 M6): token-response scope first, then the
        // X-OAuth-Scopes header, else unknown (empty).
        requireGenerationCurrent(generation)
        if (device != null) requireDeviceSnapshotCurrent(device)
        val saved = store.saveToken(
            connectorId = Connectors.GITHUB.id,
            token = accessToken,
            accountLabel = login,
            verified = verified,
            expiresAtEpochMs = gitHubTokenExpiryEpochMs(
                expiresInSec,
                System.currentTimeMillis(),
            ),
            refreshToken = refreshToken?.takeIf { it.isNotBlank() },
            grantedScopes = grantedScopes ?: user?.oauthScopes
                ?: if (appCredential) {
                    listOf(APP_PERMISSION_MARKER)
                } else {
                    emptyList()
                },
            // Pass-5 M1: opt-in is recorded only when THIS flow
            // requested workflow (the explicit opt-in button) AND
            // GitHub actually granted it — recording opt-in for a
            // grant the user unchecked would silence the excess
            // warning if workflow appears on a later credential.
            // A workflow grant on a default-scope flow (legacy
            // grant) warns as excess instead.
            workflowOptIn = device?.scopes?.contains("workflow") == true &&
                (grantedScopes ?: user?.oauthScopes)
                    ?.contains("workflow") == true,
            expectedGeneration = device?.snapshotGeneration,
            verifyErrorBn = verifyError,
        )
        if (!saved) throw superseded()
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
        if (connectGeneration.get() != generation) throw superseded()
    }

    /**
     * Refuse when the stored credential changed since [device] was
     * issued, or the configured client id no longer matches the one
     * that issued it (pass-3 M3). This covers UI disconnect/client-id
     * paths that erase the store/config directly without bumping the
     * generation: a disconnect flips the snapshot, a reconnect
     * changes connected-at, a client-id edit mismatches.
     */
    private fun requireDeviceSnapshotCurrent(device: GitHubDeviceCode) {
        if (device.clientId.isNotBlank() && clientId() != device.clientId) {
            throw superseded()
        }
        // Store generation moved = save/disconnect since issue
        // (pass-4 M5; monotonic, so no ABA false match).
        if (store.generation(Connectors.GITHUB.id) !=
            device.snapshotGeneration
        ) {
            throw superseded()
        }
    }

    private fun superseded(): GitHubOAuthException =
        GitHubOAuthException(
            "superseded",
            "The connection attempt was cancelled.",
        )

    /**
     * Installation check for an App user token. Any failure to get
     * a definitive answer (network, HTTP, malformed body) is
     * [GitHubInstallationState.UNKNOWN], never "not installed" —
     * callers decide fail-closed (initial connect: save unverified)
     * vs preserve-prior-state (refresh/reverify transient failure).
     */
    private suspend fun installationState(
        token: String,
    ): GitHubInstallationState = try {
        GitHubClient(tokenProvider = { token }, http = http)
            .appInstallationState()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        GitHubInstallationState.UNKNOWN
    }

    /** Block a credential GitHub says has no repo write scope (M1). */
    private fun requireRepoWriteScope(
        scopes: List<String>?,
        generation: Long? = null,
    ) {
        if (gitHubScopesAllowRepoWrite(scopes) == false) {
            throw fail(
                "insufficient_scope",
                "This token does not have permission to write to repositories (repo scope). " +
                    "With only public_repo, private repositories will not work; " +
                    "create a new token with repo permission and try again.",
                generation,
            )
        }
    }

    /**
     * Only https://github.com/login/device on the standard port may
     * be handed to the UI to auto-open (pass-3 L1).
     */
    private fun validGitHubUri(uri: String?): String? =
        uri?.trim()?.takeIf { isValidGitHubVerificationUri(it) }

    /** Redacted, capped server error_description suffix (M8). */
    private fun errorDescriptionSuffix(description: String?): String {
        // One-line + fence-neutralised as well as redacted: server
        // text with newlines must not forge UI/history lines (L4).
        val clean = description?.let { oneLineGitHubText(it, 200) }
            ?.takeIf { it.isNotBlank() } ?: return ""
        return " (" + clean + ")"
    }

    /**
     * Build a failure exception, writing [state] only when this
     * attempt is still current: a superseded attempt must not flip
     * the state of whoever superseded it to Failed (pass-3 M3).
     */
    private fun fail(
        code: String,
        messageBn: String,
        generation: Long? = null,
    ): GitHubOAuthException {
        if (generation == null || connectGeneration.get() == generation) {
            setFailedState(messageBn)
        }
        return GitHubOAuthException(code, messageBn)
    }

    /**
     * Pass-4 L3: a failed connect/refresh attempt must not flip a
     * still-connected credential's state to Failed — the exception
     * already tells the user; the card keeps showing Connected.
     */
    private fun setFailedState(messageBn: String) {
        val status = store.status(Connectors.GITHUB.id)
        _state.value = if (status.connected) {
            GitHubAuthState.Connected(status.accountLabel)
        } else {
            GitHubAuthState.Failed(messageBn)
        }
    }

    private fun deviceCodeErrorBn(
        error: String,
        description: String? = null,
    ): String = when (error) {
        "incorrect_client_credentials", "unauthorized_client" ->
            "Device Flow is not enabled on the Nexus Agent 6682 GitHub App. " +
                "Enable “Enable Device Flow” in the app settings on GitHub, " +
                "install the app on your repositories, and try again."
        else -> "Could not get a code from GitHub. Please try again." +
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
        generation: Long? = null,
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
        // Pass-5 (google-audit pattern): the old
        // invokeOnCompletion handler (onCancelling=false by
        // default) fired only on job completion, after the
        // finally-dispose — cancellation never cancelled the
        // call. withCallCancellation's watcher child does.
        withCallCancellation({ call.cancel() }) {
        try {
            call.execute().use { response ->
                val text = readBodyCapped(response)
                val json = runCatching {
                    MiniJson.parse(text).asObjectOrNull()
                }.getOrNull()
                // GitHub reports device-flow errors as JSON (often HTTP
                // 200 with an "error" field); hand those to the caller.
                // Pass-5 M7: a token/device code in an ERROR-status
                // response is stripped, never honoured — only the
                // error survives (sanitizeGitHubOAuthResponse).
                val sanitized = sanitizeGitHubOAuthResponse(
                    response.isSuccessful,
                    json,
                )
                if (sanitized != null) {
                    sanitized
                } else {
                    throw GitHubOAuthException(
                        "http_${response.code}",
                        "Could not reach GitHub (HTTP ${response.code}). Please try again.",
                    )
                }
            }
        } catch (e: GitHubOAuthException) {
            if (reportFailure &&
                (generation == null ||
                    connectGeneration.get() == generation)
            ) {
                setFailedState(e.message ?: "Could not connect to GitHub.")
            }
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().job.isActive) {
                throw CancellationException("GitHub sign-in cancelled")
            }
            val wrapped = GitHubOAuthException(
                "network",
                "No internet connection. Fix the connection and try again.",
            )
            if (reportFailure &&
                (generation == null ||
                    connectGeneration.get() == generation)
            ) {
                setFailedState(wrapped.message!!)
            }
            throw wrapped
        }
        }
    }

    companion object {
        /** Nexus Agent 6682 GitHub App (id 5883196) install page. */
        const val INSTALL_URL =
            "https://github.com/apps/nexus-agent-6682/installations/new"

        /**
         * Public client id of Nexus Agent 6682 (verified via
         * api.github.com/apps/nexus-agent-6682). A client id is
         * not a secret; the app private key stays server-side.
         */
        const val DEFAULT_CLIENT_ID = "Iv23lid1qkcWPNTlkqsU"

        /** Stored in grantedScopes for App tokens (no OAuth scopes). */
        const val APP_PERMISSION_MARKER = "nexus-agent-6682-app"

        /** Nexus Agent 6682 GitHub App id / slug (install check). */
        const val APP_ID = 5883196L
        const val APP_SLUG = "nexus-agent-6682"

        /**
         * Card reason when the App was authorized but never
         * installed: the credential is saved UNVERIFIED (tools not
         * advertised) so installing + Verify again completes the
         * connection without redoing the device flow.
         */
        const val APP_NOT_INSTALLED_REASON =
            "Nexus Agent 6682 is not installed on your account/repositories " +
                "yet — tap Install app, choose the repositories, then Verify again"

        /** Card reason when the installation check itself failed. */
        const val APP_INSTALL_CHECK_FAILED_REASON =
            "Could not check whether Nexus Agent 6682 is installed — " +
                "tap Verify again"

        const val DEVICE_CODE_URL = "https://github.com/login/device/code"
        const val TOKEN_URL = "https://github.com/login/oauth/access_token"
        const val DEFAULT_VERIFICATION_URI = "https://github.com/login/device"
        private const val DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"
        private const val DEFAULT_EXPIRES_IN_SEC = 900L
        private const val DEFAULT_INTERVAL_SEC = 5L
        private const val SLOW_DOWN_EXTRA_SEC = 5L
        private const val MAX_INTERVAL_SEC = 300L

        /**
         * Default scopes for repo work (contents, issues, PRs, Actions
         * reads on private repos) plus the login label. ONE shared
         * definition with Connectors.GITHUB.scopes (pass-4 M6), so
         * registry/help/request cannot drift. `workflow` is
         * deliberately NOT requested by default: it lets the token
         * push CI config that runs with Actions secrets, so it is an
         * explicit opt-in via [WORKFLOW_SCOPES] only when the user
         * actually wants workflow pushes.
         */
        val DEFAULT_SCOPES: List<String> = GITHUB_DEFAULT_SCOPES

        /**
         * Explicit workflow opt-in (pass-4 M6): reconnect with
         * `startDeviceFlow(scopes = WORKFLOW_SCOPES)` (or add
         * Workflows R/W to a fine-grained PAT) so a user-confirmed
         * workflow-file push is actually possible instead of 403ing.
         */
        val WORKFLOW_SCOPES: List<String> = GITHUB_WORKFLOW_SCOPES

        /**
         * Process-wide connect generation (M2). Static because the UI
         * creates short-lived GitHubOAuth instances: a disconnect on one
         * instance must invalidate a poll running on another.
         */
        private val connectGeneration = AtomicLong(0L)

        /** Process-wide refresh single-flight lock (pass-3 M8). */
        private val refreshMutex = Mutex()

        /** Where the user creates a PAT for the fallback path. */
        val PAT_HELP_URL: String = Connectors.GITHUB.tokenHelpUrl
            ?: "https://github.com/settings/tokens"

        /** Bengali hint for the PAT fallback dialog. */
        val PAT_HELP_BN: String = Connectors.GITHUB.tokenHelpBn
    }
}


/** GitHub App client ids start with `Iv`; OAuth Apps with `Ov`/hex. Pure. */
internal fun isGitHubAppClientId(clientId: String): Boolean =
    clientId.startsWith("Iv1.") || clientId.startsWith("Iv23li")

/**
 * Is this stored credential a GitHub App user token, whose access
 * depends on an app installation (so verification must check
 * `/user/installations`)? Credential-based on purpose: the
 * configured client id defaults to the Nexus Agent 6682 App even
 * for PAT connections, and `/user/installations` only answers
 * user-to-server tokens — asking it with a PAT would break PAT
 * re-verification. Pure; unit-tested.
 */
internal fun isGitHubAppCredential(
    token: String?,
    grantedScopes: List<String>,
): Boolean =
    token?.startsWith("ghu_") == true ||
        GitHubOAuth.APP_PERMISSION_MARKER in grantedScopes

/**
 * Unverified reason for an installation-check outcome, or null
 * when installed (the only outcome that may verify an App
 * credential). Pure; unit-tested.
 */
internal fun gitHubAppVerifyError(
    state: GitHubInstallationState,
): String? = when (state) {
    GitHubInstallationState.INSTALLED -> null
    GitHubInstallationState.NOT_INSTALLED ->
        GitHubOAuth.APP_NOT_INSTALLED_REASON
    GitHubInstallationState.UNKNOWN ->
        GitHubOAuth.APP_INSTALL_CHECK_FAILED_REASON
}
