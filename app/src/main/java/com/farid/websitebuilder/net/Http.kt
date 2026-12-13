package com.farid.websitebuilder.net

import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * Shared OkHttp clients (R8 §3.2/§5).
 *
 * Deliberately NO HttpLoggingInterceptor: request headers carry the user's
 * API keys and a BODY/HEADERS log would leak them into logcat/crash reports.
 * Never add one, even in debug builds that get shared as APKs.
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

    private fun baseBuilder(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .dispatcher(
                Dispatcher().apply {
                    // Parallel coders are the design point (up to 4); keep
                    // headroom but do not stampede a 4 GB phone's sockets.
                    maxRequests = 16
                    maxRequestsPerHost = 8
                },
            )
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", USER_AGENT)
                        .build(),
                )
            }
}
