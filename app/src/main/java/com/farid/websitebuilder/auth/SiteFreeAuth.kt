package com.farid.websitebuilder.auth

import android.content.Context
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.ProviderConfig
import com.farid.websitebuilder.net.Providers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Auth for the site's `/api/free` proxy, shared by the Router
 * client factory (core/Wiring) and the health probe
 * (health/ApiHealthChecker) so both present the same credential.
 *
 * Credential order, per request:
 *  1. the registered pairing header (`x-nexus-pairing`), baked
 *     into the provider's extraHeaders by [siteFreeAwareClient]
 *     for the account signed in at client-build time — preferred,
 *     and it keeps the pairing value inside the client's
 *     credential-scrub set;
 *  2. otherwise, for a signed-in account with no pairing, a
 *     Firebase ID token fetched at request time and sent as
 *     `Authorization: Bearer …` — the site accepts either
 *     credential, so a signed-in account whose pairing was never
 *     minted (or was cleared) no longer 401s on every server lane
 *     while direct lanes serve;
 *  3. audit pass-2: if a request WITH a pairing still answers
 *     401 (stale/revoked pairing — previously that 401 was final
 *     and every server lane stayed dead until re-pairing), retry
 *     ONCE with the pairing dropped and a Bearer token attached.
 *     A 401 means the proxy did not process the request, so the
 *     retry cannot duplicate a chat completion; a one-shot body
 *     is never replayed, and a second 401 is returned as-is.
 *
 * The Bearer fallback is scoped hard: [SiteFreeAuthInterceptor]
 * only ever fetches/attaches a token for an https request to the
 * site host under `/api/free`, never when a pairing or an
 * Authorization header is already present, and only for the
 * account that was current when the request started
 * ([expectedUid] guard: the uid is captured before the async
 * token fetch and re-checked after it, so an account switch
 * mid-fetch can never send the previous account's token — the
 * request then goes out unauthenticated and the proxy's 401
 * parks briefly in the Router, the safe side). The token is
 * held only in a local for the one request: never logged,
 * never stored, never put in an exception.
 */

/** Site host the `/api/free` proxy lives on (from the provider). */
internal val SITE_FREE_HOST: String =
    Providers.SITE_FREE.baseUrl
        .removePrefix("https://").substringBefore('/')

/**
 * True only for the site proxy itself: https, the site host, and
 * a path under `/api/free`. This is the ONLY destination a
 * Firebase ID token may be attached to by the fallback below.
 */
internal fun isSiteFreeUrl(url: HttpUrl): Boolean =
    url.isHttps && url.host == SITE_FREE_HOST &&
        (url.encodedPath == "/api/free" ||
            url.encodedPath.startsWith("/api/free/"))

/**
 * Per-request Bearer fallback. [currentUid] reads the signed-in
 * Firebase uid (null = signed out); [idToken] fetches a fresh ID
 * token for exactly [expectedUid] (null on failure / account
 * change). Runs on OkHttp dispatcher / IO threads only — the
 * token fetch is async (suspending) and is awaited here with a
 * hard cap so a stuck refresh cannot stall the call past
 * [fetchTimeoutMs]; on timeout/failure the request proceeds
 * unauthenticated (proxy 401, short Router park) rather than
 * failing locally.
 */
internal class SiteFreeAuthInterceptor(
    private val currentUid: () -> String?,
    private val idToken: suspend (expectedUid: String) -> String?,
    private val fetchTimeoutMs: Long = DEFAULT_FETCH_TIMEOUT_MS,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // Scope first: any other host/path never triggers a token
        // fetch, so the token cannot leak to a direct lane or an
        // own-key provider sharing this HTTP stack.
        if (!isSiteFreeUrl(request.url)) return chain.proceed(request)
        // An existing Authorization (anon key shape) is never
        // overwritten and never retried around.
        if (request.header("Authorization") != null) {
            return chain.proceed(request)
        }
        if (request.header(SiteClient.PAIRING_HEADER) != null) {
            // Pairing is preferred — but a stale/revoked pairing
            // must not 401 every server lane forever (audit
            // pass-2). On 401 only, retry once Bearer-only.
            val response = chain.proceed(request)
            if (response.code != 401 ||
                request.body?.isOneShot() == true
            ) {
                return response
            }
            val token = fetchTokenForCurrentUid()
                ?: return response
            response.close()
            return chain.proceed(
                request.newBuilder()
                    .removeHeader(SiteClient.PAIRING_HEADER)
                    .header("Authorization", "Bearer $token")
                    .build(),
            )
        }
        val token = fetchTokenForCurrentUid()
            ?: return chain.proceed(request)
        return chain.proceed(
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build(),
        )
    }

    /**
     * Bearer token for the account current at fetch start, or
     * null (signed out / fetch failed / account switched during
     * the async fetch — the fetched token would belong to the
     * previous account and must not be sent).
     */
    private fun fetchTokenForCurrentUid(): String? {
        val expectedUid = runCatching { currentUid() }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        val token = try {
            runBlocking {
                withTimeoutOrNull(fetchTimeoutMs) {
                    idToken(expectedUid)
                }
            }
        } catch (e: CancellationException) {
            null
        } catch (e: Exception) {
            null
        }?.takeIf { it.isNotBlank() }
        if (token == null ||
            runCatching { currentUid() }.getOrNull() != expectedUid
        ) {
            return null
        }
        return token
    }

    companion object {
        /**
         * Cap on the per-request token fetch. A cached Firebase
         * token returns in ms; a network refresh that takes
         * longer than this is not worth stalling the turn (or
         * the health probe's ~8 s discovery budget) for.
         */
        const val DEFAULT_FETCH_TIMEOUT_MS = 5_000L
    }
}

/**
 * Client for [provider] with site-free auth attached. Non
 * site-free providers are returned exactly as before (no
 * interceptor, no header changes). For SITE_FREE: the pairing
 * header for the currently signed-in account rides in
 * extraHeaders (preferred credential, inside the client's
 * scrub set), and [SiteFreeAuthInterceptor] is appended to both
 * the streaming and discovery HTTP stacks for the Bearer
 * fallback — appended AFTER any caller interceptor (the
 * Router's recording interceptor must never see the Bearer
 * token and try to lease it as an own key), and on the
 * discovery stack too, so `GET /api/free/models` (health probe,
 * discovery) is authenticated exactly like chat. Before this,
 * the health probe built a bare client, probed
 * `/api/free/models` unauthenticated, read the proxy's 401 as
 * DEAD and health-skipped all 23 server lanes for an hour
 * behind direct Kilo.
 */
fun siteFreeAwareClient(
    context: Context,
    provider: ProviderConfig,
    http: OkHttpClient,
    discoveryHttp: OkHttpClient = Http.discovery,
): OpenAiCompatClient {
    if (provider.id != Providers.SITE_FREE.id) {
        return OpenAiCompatClient(provider, http = http)
    }
    val appContext = context.applicationContext
    // Shared instance only: constructing an AuthManager here
    // leaked a Firebase listener + IO executor on every
    // site-free client build (never closed).
    val auth = AuthManager.shared(appContext)
    val pairing = runCatching {
        val uid = auth.currentUser()?.uid
        if (uid == null) null else SiteClient(appContext).pairingIdFor(uid)
    }.getOrNull()
    val effective = if (pairing != null) {
        provider.copy(
            extraHeaders = provider.extraHeaders +
                (SiteClient.PAIRING_HEADER to pairing),
        )
    } else {
        provider
    }
    val interceptor = SiteFreeAuthInterceptor(
        currentUid = {
            runCatching { auth.currentUser()?.uid }.getOrNull()
        },
        idToken = { expectedUid -> auth.idTokenForUid(expectedUid) },
    )
    return OpenAiCompatClient(
        effective,
        http = http.newBuilder().addInterceptor(interceptor).build(),
        discoveryHttp = discoveryHttp.newBuilder()
            .addInterceptor(interceptor).build(),
    )
}
