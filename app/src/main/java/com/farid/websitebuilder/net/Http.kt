package com.farid.websitebuilder.net

import java.io.IOException
import java.net.ProtocolException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Shared OkHttp clients (R8 §3.2/§5).
 *
 * Deliberately NO HttpLoggingInterceptor: request headers carry the user's
 * API keys and a BODY/HEADERS log would leak them into logcat/crash reports.
 * Never add one, even in debug builds that get shared as APKs.
 *
 * Transport guards (audit A5 + redirect HIGH):
 * - cleartext http is refused except to loopback (local dev server), so a
 *   misconfigured base URL can never send a key/token in plain text.
 *   The check runs in a network interceptor, i.e. on EVERY hop: an
 *   application interceptor only sees the original request, so a
 *   same-scheme redirect (http loopback -> http LAN/remote) would
 *   otherwise sail past it;
 * - HTTPS->HTTP redirect downgrades are not followed;
 * - on a cross-origin redirect, credential headers are stripped. OkHttp
 *   already strips Authorization itself, but NOT custom headers such as
 *   x-goog-api-key / x-nexus-pairing, which would otherwise leak to the
 *   redirect target;
 * - a cross-origin redirect that would resend a request BODY (307/308)
 *   is refused outright: the body carries the prompt/tool results (and
 *   on some calls a token), and header stripping does not protect it.
 *   301/302/303 turn POST into a bodyless GET before this point, so
 *   ordinary cross-host GET redirects still work.
 */
object Http {

    /** Sent on every request; some free lanes (e.g. PublicAI) reject default UAs. */
    const val USER_AGENT = "WebsiteBuilderAgent-Android/1.0.0"

    /**
     * Streaming client: generous read-idle timeout (time *between* bytes),
     * no overall call timeout — a long coding stream may legitimately run
     * for minutes. Cancellation is explicit via Call.cancel() (Stop button).
     */
    val streaming: OkHttpClient by lazy {
        baseBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            // Idle gap, not total stream time. Must exceed Router's
            // 180 s idle deadline (pass-3 M3), or the socket dies as
            // a transport failure before the idle deadline can fire
            // as a local deadline. Queued lanes (AI Horde) override
            // this per provider (240 s).
            .readTimeout(200, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS) // unbounded; caller cancels
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    /** Non-streaming calls (site parity: 120 s per call, R8 §3.2). */
    val standard: OkHttpClient by lazy {
        baseBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(130, TimeUnit.SECONDS)
            .build()
    }

    /** Model discovery (`GET {base}/models`): 8 s, fail fast (R8 §4). */
    val discovery: OkHttpClient by lazy {
        baseBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val sharedDispatcher = Dispatcher().apply {
        // Parallel coders are the design point (up to 4); keep
        // headroom but do not stampede a 4 GB phone's sockets.
        maxRequests = 16
        // Pass-4 L6: per-host == global, or parallel coders to one
        // provider queue in the dispatcher while Router's idle
        // deadline (started before enqueue) kills them unsent.
        maxRequestsPerHost = 16
    }

    private val sharedConnectionPool = ConnectionPool()

    /** First origin (scheme://host:port) seen per call, to spot redirect hops. */
    private val firstOriginByCall: MutableMap<Call, String> =
        Collections.synchronizedMap(WeakHashMap())

    private val SENSITIVE_HEADERS = listOf(
        "Authorization", "x-goog-api-key", "x-api-key", "x-nexus-pairing", "Cookie",
    )

    /**
     * Headers allowed to survive a cross-origin redirect (pass-4
     * L6): everything else — provider extraHeaders included — is
     * stripped, so a future auth-bearing extra header cannot leak
     * to a redirect target by omission from [SENSITIVE_HEADERS].
     */
    private val SAFE_REDIRECT_HEADERS = setOf(
        "user-agent", "accept", "accept-language", "accept-encoding",
    )

    fun isLoopbackHost(host: String): Boolean {
        // One trailing dot is the DNS root label: "localhost." is the
        // same host as "localhost" (L11). Strip exactly one.
        var h = host.trim().lowercase().removeSuffix(".")
        // Strip one matching pair of brackets around an IPv6 literal
        // only; a bracketed IPv4/name is not a valid host and must
        // fail closed.
        if (h.length >= 2 && h.first() == '[' && h.last() == ']' &&
            h.substring(1, h.length - 1).contains(':')
        ) {
            h = h.substring(1, h.length - 1)
        }
        return h == "localhost" || h.endsWith(".localhost") || h == "::1" ||
            isIpv4Loopback(h)
    }

    /**
     * True only for a real dotted-quad IPv4 address in 127.0.0.0/8.
     * A prefix check (`startsWith("127.")`) would also accept DNS names
     * such as `127.0.0.1.evil.com`, letting cleartext (and credentials)
     * go to a remote host. Shorthand/encoded forms (`127.1`, `0x7f.0.0.1`,
     * leading-zero octets) are refused here; OkHttp canonicalises genuine
     * IP hosts to dotted-quad before this is consulted on a request.
     */
    private fun isIpv4Loopback(host: String): Boolean {
        val octets = host.split('.')
        if (octets.size != 4) return false
        val values = IntArray(4)
        for ((index, octet) in octets.withIndex()) {
            if (octet.isEmpty() || octet.length > 3) return false
            if (!octet.all { it in '0'..'9' }) return false
            // Reject leading zeros ("0127"): some resolvers read them as
            // octal, so the address this names is ambiguous.
            if (octet.length > 1 && octet.first() == '0') return false
            val value = octet.toInt()
            if (value > 255) return false
            values[index] = value
        }
        return values[0] == 127
    }

    /** True for https anywhere, or http to loopback only. */
    fun isAllowedUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull()
            ?: return false
        // Embedded credentials persist in prefs/logs and leak (L11).
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        return parsed.isHttps || isLoopbackHost(parsed.host)
    }

    private fun baseBuilder(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                if (!request.url.isHttps && !isLoopbackHost(request.url.host)) {
                    throw IOException(
                        "Refusing cleartext http request to ${request.url.host}; https is required.",
                    )
                }
                // Only fill in our UA when the caller set none (L9):
                // some callers must present their own.
                chain.proceed(
                    if (request.header("User-Agent") == null) {
                        request.newBuilder()
                            .header("User-Agent", USER_AGENT)
                            .build()
                    } else {
                        request
                    },
                )
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                // Cleartext recheck on every hop, not just the first
                // request: redirects are built below the application
                // interceptors, so only a network interceptor sees the
                // redirect target before anything is sent to it.
                // ProtocolException (not plain IOException) so OkHttp's
                // retry logic treats the refusal as final instead of
                // resending the original request and looping.
                if (!request.url.isHttps && !isLoopbackHost(request.url.host)) {
                    throw ProtocolException(
                        "Refusing cleartext http request to " +
                            "${request.url.host}; https is required.",
                    )
                }
                val call = chain.call()
                val origin = "${request.url.scheme}://${request.url.host}" +
                    ":${request.url.port}"
                // getOrPut on a synchronizedMap is not atomic; guard it
                // so concurrent hops of one call cannot race the record.
                val firstOrigin = synchronized(firstOriginByCall) {
                    firstOriginByCall.getOrPut(call) { origin }
                }
                val guarded = if (firstOrigin != origin) {
                    if (request.body != null) {
                        // 307/308 would replay the body (prompt, tool
                        // results, sometimes a token) to a different
                        // origin. Refuse before sending anything there.
                        throw ProtocolException(
                            "Refusing cross-origin redirect with a " +
                                "request body to ${request.url.host}.",
                        )
                    }
                    request.newBuilder().apply {
                        SENSITIVE_HEADERS.forEach { removeHeader(it) }
                        // Pass-4 L6: strip every non-safe header
                        // (extraHeaders ride here too).
                        request.headers.names()
                            .filter { it.lowercase() !in SAFE_REDIRECT_HEADERS }
                            .forEach { removeHeader(it) }
                    }.build()
                } else {
                    request
                }
                chain.proceed(guarded)
            }
            // One dispatcher + connection pool shared by all three
            // clients (L9): per-host limits and TLS reuse compose, and
            // a small phone does not carry three thread pools.
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedConnectionPool)
            // No silent resend (M5): chat/GitHub POST bodies here are
            // repeatable, so OkHttp's connection-failure retry could
            // submit the same non-idempotent request twice. Router
            // fallback handles transient failures at a higher level.
            .retryOnConnectionFailure(false)
}
