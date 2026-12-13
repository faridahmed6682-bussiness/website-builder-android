package com.farid.websitebuilder.net

import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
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
 * Transport guards (audit A5):
 * - cleartext http is refused except to loopback (local dev server), so a
 *   misconfigured base URL can never send a key/token in plain text;
 * - HTTPS->HTTP redirect downgrades are not followed;
 * - on a cross-host redirect, credential headers are stripped. OkHttp
 *   already strips Authorization itself, but NOT custom headers such as
 *   x-goog-api-key / x-nexus-pairing, which would otherwise leak to the
 *   redirect target.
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
            .readTimeout(60, TimeUnit.SECONDS) // idle gap, not total stream time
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

    /** First host seen per call, to spot cross-host redirect hops. */
    private val firstHostByCall: MutableMap<Call, String> =
        Collections.synchronizedMap(WeakHashMap())

    private val SENSITIVE_HEADERS = listOf(
        "Authorization", "x-goog-api-key", "x-api-key", "x-nexus-pairing", "Cookie",
    )

    fun isLoopbackHost(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        return h == "localhost" || h.endsWith(".localhost") || h == "::1" ||
            h.startsWith("127.")
    }

    /** True for https anywhere, or http to loopback only. */
    fun isAllowedUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull()
            ?: return false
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
                chain.proceed(
                    request.newBuilder()
                        .header("User-Agent", USER_AGENT)
                        .build(),
                )
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val call = chain.call()
                val firstHost = firstHostByCall.getOrPut(call) { request.url.host }
                val guarded = if (firstHost != request.url.host) {
                    request.newBuilder().apply {
                        SENSITIVE_HEADERS.forEach { removeHeader(it) }
                    }.build()
                } else {
                    request
                }
                chain.proceed(guarded)
            }
            .dispatcher(
                Dispatcher().apply {
                    // Parallel coders are the design point (up to 4); keep
                    // headroom but do not stampede a 4 GB phone's sockets.
                    maxRequests = 16
                    maxRequestsPerHost = 8
                },
            )
            .retryOnConnectionFailure(true)
}
