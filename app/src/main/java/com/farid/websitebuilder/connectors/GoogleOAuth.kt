package com.farid.websitebuilder.connectors

import android.content.Context
import com.farid.websitebuilder.net.Http
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Google (Gmail / Calendar / Drive) access-token lifecycle.
 *
 * The initial sign-in is authorization-code + PKCE in the system browser
 * ([ConnectorOAuth.launch] / [ConnectorOAuth.handleCallback]) with
 * `access_type=offline` + `prompt=consent`, so Google issues a refresh
 * token alongside the ~1-hour access token. Both live only in
 * [ConnectorStore]'s EncryptedSharedPreferences (AES-256-GCM, Android
 * Keystore master key, no plaintext fallback, excluded from backup).
 *
 * Before this file existed the refresh token was stored and then never
 * used: every Google connection silently died at first expiry (~1 hour)
 * and the only recovery was a full reconnect. Now:
 *  - [freshAccessToken] refreshes proactively when the stored token is
 *    expired or within [EXPIRY_SKEW_MS] of expiry;
 *  - [execute] additionally refreshes and retries ONCE on HTTP 401 (the
 *    token can be revoked/expired server-side before its stated expiry);
 *  - a refresh response without a new refresh_token (Google's normal
 *    behaviour) preserves the stored one — see
 *    [ConnectorStore.updateOAuthAccessToken];
 *  - `invalid_grant` (revoked, expired-in-Testing after 7 days, unused
 *    6 months, password change, …) erases the dead credential and throws
 *    [GoogleAuthException] with `needsReconnect = true`, so the UI offers
 *    reconnect instead of retrying a dead token forever;
 *  - transient failures (network, 5xx, `invalid_client` config errors)
 *    keep the stored credential: a later attempt may succeed.
 *
 * No client secret is sent: an Android-type OAuth client is a public
 * client (package + SHA-1 identify it), PKCE protects the code exchange,
 * and the refresh grant needs only client_id + refresh_token.
 *
 * GAP (outside this file): the browser redirect
 * `com.googleusercontent.apps.<prefix>:/oauth2redirect/<connectorId>`
 * (see [googleRedirectUri]) can only reach the app if AndroidManifest
 * declares an intent-filter for that exact scheme and MainActivity
 * forwards it to [ConnectorOAuth.handleCallback]. A scheme derived from
 * a runtime-pasted client id cannot be declared statically, so the
 * client id must become a build-time value (it is public, not a secret)
 * with the scheme as a manifest placeholder — or sign-in must move to
 * Play Services AuthorizationClient, which needs no redirect at all.
 * Until then the token exchange/refresh below is correct but the
 * browser round-trip cannot land back in the app.
 *
 * Tokens are never logged, never put in exception messages, and never
 * returned to the UI — only to API callers via [freshAccessToken] /
 * [execute].
 */

class GoogleAuthException(
    /** Google's error code (e.g. "invalid_grant") or a local code. */
    val code: String,
    /** True when only a fresh user sign-in can fix this. */
    val needsReconnect: Boolean,
    messageBn: String,
) : IOException(messageBn)

/** How a failed refresh must be handled. Pure; unit-tested. */
internal enum class RefreshFailure { RECONNECT, CONFIG, TRANSIENT }

internal fun classifyRefreshFailure(httpCode: Int, errorCode: String?): RefreshFailure =
    when {
        // The grant itself is dead: revoked/expired. Reconnect is the
        // only fix, and keeping the token only repeats the failure.
        errorCode == "invalid_grant" -> RefreshFailure.RECONNECT
        // Wrong/changed client id or client type: fixable in config,
        // and the refresh token may work again once it is corrected —
        // never erase it for this.
        errorCode == "invalid_client" || errorCode == "unauthorized_client" ->
            RefreshFailure.CONFIG
        httpCode >= 500 || httpCode == 429 -> RefreshFailure.TRANSIENT
        httpCode == 400 || httpCode == 401 -> RefreshFailure.RECONNECT
        else -> RefreshFailure.TRANSIENT
    }

/**
 * True when the access token must be refreshed before use. An unknown
 * expiry (0) is NOT treated as expired: the 401-retry in
 * [GoogleOAuth.execute] is the backstop, and refreshing on every call
 * would burn quota and could mask a broken clock. Pure; unit-tested.
 */
internal fun accessTokenNeedsRefresh(
    expiresAtEpochMs: Long,
    nowEpochMs: Long,
    skewMs: Long = GoogleOAuth.EXPIRY_SKEW_MS,
): Boolean = expiresAtEpochMs > 0L && nowEpochMs + skewMs >= expiresAtEpochMs

class GoogleOAuth(
    context: Context,
    private val store: ConnectorStore = ConnectorStore(context),
    private val config: ConnectorConfig = ConnectorConfig(context),
    private val http: OkHttpClient = Http.standard,
) {

    /**
     * A usable access token for [def]: the stored one if it is still
     * valid, otherwise a freshly refreshed one (stored encrypted before
     * returning). Throws [GoogleAuthException] when not connected, when
     * no refresh token exists, or when refresh fails.
     */
    suspend fun freshAccessToken(def: ConnectorDef): String {
        requireGoogle(def)
        val status = store.status(def.id)
        val stored = store.tokenFor(def.id)
        if (stored != null &&
            !accessTokenNeedsRefresh(status.expiresAtEpochMs, System.currentTimeMillis())
        ) {
            return stored
        }
        return refreshAccessToken(def)
    }

    /**
     * Run one Google API request with a fresh token; on HTTP 401 refresh
     * once and retry once. [buildRequest] is called again for the retry,
     * so it must build a new [Request] each time (request bodies are
     * one-shot). The caller owns and must close the returned [Response];
     * a 401 that survives the retry is returned as-is for the caller to
     * surface. Never retries more than once — a second 401 means the
     * grant/scopes are wrong, not that the token is stale.
     */
    suspend fun execute(
        def: ConnectorDef,
        buildRequest: (accessToken: String) -> Request,
    ): Response {
        val first = call(buildRequest(freshAccessToken(def)))
        if (first.code != 401) return first
        // Consume/close before retrying so the connection is released.
        first.close()
        val refreshed = refreshAccessToken(def, force = true)
        return call(buildRequest(refreshed))
    }

    /**
     * Exchange the stored refresh token for a new access token and store
     * it encrypted. Concurrent callers for the same connector share one
     * refresh (mutex + re-check), so parallel Gmail/Drive calls at
     * expiry cannot stampede the token endpoint or race the store.
     * [force] skips the still-valid re-check (the 401 path, where the
     * server already rejected a nominally unexpired token).
     */
    suspend fun refreshAccessToken(def: ConnectorDef, force: Boolean = false): String {
        requireGoogle(def)
        return refreshMutex(def.id).withLock {
            if (!force) {
                val status = store.status(def.id)
                val stored = store.tokenFor(def.id)
                if (stored != null &&
                    !accessTokenNeedsRefresh(status.expiresAtEpochMs, System.currentTimeMillis())
                ) {
                    return@withLock stored
                }
            }
            doRefresh(def)
        }
    }

    private suspend fun doRefresh(def: ConnectorDef): String {
        val clientId = config.clientId(def.id)
            ?: throw GoogleAuthException(
                "no_client_id", needsReconnect = false,
                "${def.name}-এর Client ID কনফিগ করা নেই।",
            )
        if (googleRedirectUri(clientId, def.id) == null) {
            throw GoogleAuthException(
                "bad_client_id", needsReconnect = false,
                "${def.name}-এর Client ID ঠিক ফরম্যাটে নেই " +
                    "(.apps.googleusercontent.com দিয়ে শেষ হওয়া Android client ID লাগবে)।",
            )
        }
        val refreshToken = store.refreshTokenFor(def.id)
            ?: throw GoogleAuthException(
                "no_refresh_token", needsReconnect = true,
                "${def.name} আবার যুক্ত করুন — সংরক্ষিত refresh token নেই, " +
                    "তাই মেয়াদ শেষ হলে নিজে থেকে নবায়ন করা যাচ্ছে না।",
            )
        val tokenEndpoint = def.tokenEndpoint
            ?.takeIf { Http.isAllowedUrl(it) }
            ?: throw GoogleAuthException(
                "no_token_endpoint", needsReconnect = false,
                "${def.name}-এর token endpoint নেই।",
            )

        // Refresh grant only: no redirect_uri, no scope, no secret.
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .add("grant_type", "refresh_token")
            .build()
        val request = Request.Builder().url(tokenEndpoint).post(form).build()

        val (httpCode, json) = try {
            withContext(Dispatchers.IO) {
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    response.code to
                        runCatching { MiniJson.parse(text).asObjectOrNull() }.getOrNull()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Network failure: keep the credential, retry later.
            throw GoogleAuthException(
                "network", needsReconnect = false,
                "ইন্টারনেট সংযোগ পাওয়া যাচ্ছে না — ${def.name}-এর টোকেন নবায়ন করা যায়নি।",
            )
        }

        val accessToken = json?.str("access_token")?.takeIf { it.isNotBlank() }
        if (httpCode in 200..299 && accessToken != null) {
            val expiresInSec = json?.long("expires_in") ?: 0L
            store.updateOAuthAccessToken(
                connectorId = def.id,
                accessToken = accessToken,
                expiresAtEpochMs = System.currentTimeMillis() +
                    if (expiresInSec > 0) expiresInSec * 1_000L else FALLBACK_EXPIRES_IN_MS,
                // Usually absent: null preserves the stored refresh token.
                rotatedRefreshToken = json?.str("refresh_token"),
            )
            return accessToken
        }

        val errorCode = json?.str("error")
        when (classifyRefreshFailure(httpCode, errorCode)) {
            RefreshFailure.RECONNECT -> {
                // Dead grant: erase it so status/UI honestly show
                // "not connected" and offer reconnect.
                store.disconnect(def.id)
                throw GoogleAuthException(
                    errorCode ?: "invalid_grant", needsReconnect = true,
                    "${def.name}-এর অনুমতির মেয়াদ শেষ বা বাতিল হয়েছে — আবার যুক্ত করুন।",
                )
            }
            RefreshFailure.CONFIG -> throw GoogleAuthException(
                errorCode ?: "invalid_client", needsReconnect = false,
                "${def.name}-এর Client ID Google গ্রহণ করেনি — কনফিগ ঠিক করুন।",
            )
            RefreshFailure.TRANSIENT -> throw GoogleAuthException(
                errorCode ?: "http_$httpCode", needsReconnect = false,
                "${def.name}-এর টোকেন নবায়ন করা যায়নি (HTTP $httpCode) — পরে আবার চেষ্টা করুন।",
            )
        }
    }

    private suspend fun call(request: Request): Response =
        withContext(Dispatchers.IO) { http.newCall(request).execute() }

    private fun requireGoogle(def: ConnectorDef) {
        require(def.isGoogle) { "${def.id} is not a Google connector" }
    }

    companion object {
        /** Refresh this long before stated expiry (clock skew + latency). */
        const val EXPIRY_SKEW_MS = 60_000L

        /** Only if Google omits expires_in: re-refresh soon, don't assume 1 h. */
        private const val FALLBACK_EXPIRES_IN_MS = 5 * 60 * 1_000L

        // Process-wide: short-lived GoogleOAuth instances (UI, workers)
        // must still serialise refreshes for the same connector.
        private val mutexes = ConcurrentHashMap<String, Mutex>()
        private fun refreshMutex(connectorId: String): Mutex =
            mutexes.computeIfAbsent(connectorId) { Mutex() }
    }
}
