package com.farid.websitebuilder

import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.auth.SiteFreeAuthInterceptor
import com.farid.websitebuilder.auth.isSiteFreeUrl
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthGate
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthClassifier
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.healthLaneStatus
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.RoutedResult
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.net.ToolDef
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 18-provider fix round: site-free health-probe auth (401 is
 * not DEAD, no 1 h skip deferring all 23 server lanes behind
 * direct Kilo), Firebase Bearer fallback when signed in
 * without a pairing (pairing preferred, site-host scoped,
 * expectedUid account-switch guard), selector honesty
 * (caution-pin clean-lane note, LongCat may-be-unconfigured),
 * and per-lane trains deferral (clean server lanes not
 * deferred when preferFree=false; caution lanes defer).
 *
 * No network: fake interceptor chain + scripted transport.
 */

private val FIX_NOW: Long =
    Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()

private const val SITE_FREE_CHAT =
    "https://website-builder-agent-1vp3.onrender.com" +
        "/api/free/chat/completions"
private const val SITE_FREE_MODELS =
    "https://website-builder-agent-1vp3.onrender.com/api/free/models"

/** Records the request the interceptor finally proceeds with. */
private class FakeChain(
    private val original: Request,
) : Interceptor.Chain {
    var proceeded: Request? = null
    override fun request(): Request = original
    override fun proceed(request: Request): Response {
        proceeded = request
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .build()
    }
    override fun connection(): Connection? = null
    override fun call(): Call = throw UnsupportedOperationException()
    override fun connectTimeoutMillis(): Int = 0
    override fun withConnectTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
    override fun readTimeoutMillis(): Int = 0
    override fun withReadTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
    override fun writeTimeoutMillis(): Int = 0
    override fun withWriteTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
}

/** Scripted chain: queued status codes, records every proceed. */
private class ScriptedChain(
    private val original: Request,
    private val codes: ArrayDeque<Int>,
) : Interceptor.Chain {
    val proceeded = mutableListOf<Request>()
    override fun request(): Request = original
    override fun proceed(request: Request): Response {
        proceeded += request
        val code = if (codes.isEmpty()) 200 else codes.removeFirst()
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("scripted")
            .body("".toResponseBody(null))
            .build()
    }
    override fun connection(): Connection? = null
    override fun call(): Call = throw UnsupportedOperationException()
    override fun connectTimeoutMillis(): Int = 0
    override fun withConnectTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
    override fun readTimeoutMillis(): Int = 0
    override fun withReadTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
    override fun writeTimeoutMillis(): Int = 0
    override fun withWriteTimeout(
        timeout: Int,
        unit: TimeUnit,
    ): Interceptor.Chain = this
}

class SiteFreeBearerFallbackTest {

    private fun run(
        url: String,
        uid: () -> String?,
        token: suspend (String) -> String?,
        headers: Map<String, String> = emptyMap(),
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val chain = FakeChain(builder.build())
        SiteFreeAuthInterceptor(uid, token).intercept(chain)
        return chain.proceeded!!
    }

    @Test
    fun bearerAttachedForSignedInWithoutPairing() {
        var fetchedFor: String? = null
        for (url in listOf(SITE_FREE_CHAT, SITE_FREE_MODELS)) {
            val request = run(url, uid = { "uid-1" }, token = { expected ->
                fetchedFor = expected
                "fake-id-token"
            })
            assertEquals(
                "Bearer fake-id-token",
                request.header("Authorization"),
            )
            assertEquals("uid-1", fetchedFor)
            assertNull(request.header(SiteClient.PAIRING_HEADER))
        }
    }

    @Test
    fun pairingIsPreferredAndTokenNeverFetched() {
        var fetches = 0
        val request = run(
            SITE_FREE_CHAT,
            uid = { "uid-1" },
            token = { fetches++; "fake-id-token" },
            headers = mapOf(SiteClient.PAIRING_HEADER to "pairing-id"),
        )
        assertEquals(0, fetches)
        assertNull(request.header("Authorization"))
        assertEquals(
            "pairing-id", request.header(SiteClient.PAIRING_HEADER),
        )
    }

    @Test
    fun tokenScopedToSiteFreeHostAndPathOnly() {
        var fetches = 0
        val token: suspend (String) -> String? =
            { fetches++; "fake-id-token" }
        for (url in listOf(
            // Direct lane host: never.
            "https://ai-gateway.kilo.ai/api/v1/chat/completions",
            // Own-key provider host: never.
            "https://generativelanguage.googleapis.com/v1beta/openai" +
                "/chat/completions",
            // Site host but not /api/free: never.
            "https://website-builder-agent-1vp3.onrender.com/api/chat",
            "https://website-builder-agent-1vp3.onrender.com/",
            // Look-alike host / plain http: never.
            "https://website-builder-agent-1vp3.onrender.com.evil.example" +
                "/api/free/chat/completions",
            "http://website-builder-agent-1vp3.onrender.com" +
                "/api/free/chat/completions",
        )) {
            val request = run(url, uid = { "uid-1" }, token = token)
            assertNull(url, request.header("Authorization"))
        }
        assertEquals(0, fetches)
        assertTrue(isSiteFreeUrl(SITE_FREE_CHAT.toHttpUrl()))
        assertTrue(isSiteFreeUrl(SITE_FREE_MODELS.toHttpUrl()))
    }

    @Test
    fun signedOutOrTokenFailureProceedsUnauthenticated() {
        var fetches = 0
        val signedOut = run(
            SITE_FREE_CHAT,
            uid = { null },
            token = { fetches++; "fake-id-token" },
        )
        assertEquals(0, fetches)
        assertNull(signedOut.header("Authorization"))

        val failed = run(
            SITE_FREE_CHAT, uid = { "uid-1" }, token = { null },
        )
        assertNull(failed.header("Authorization"))
        val blank = run(
            SITE_FREE_CHAT, uid = { "uid-1" }, token = { "  " },
        )
        assertNull(blank.header("Authorization"))
        val threw = run(
            SITE_FREE_CHAT,
            uid = { "uid-1" },
            token = { throw IOException("refresh failed") },
        )
        assertNull(threw.header("Authorization"))
    }

    @Test
    fun pairing401RetriesOnceBearerOnly() {
        // Audit pass-2: stale/revoked pairing 401s; the retry
        // drops the pairing and carries the Bearer token.
        var fetches = 0
        val request = Request.Builder().url(SITE_FREE_CHAT)
            .header(SiteClient.PAIRING_HEADER, "stale-pairing")
            .build()
        val chain = ScriptedChain(request, ArrayDeque(listOf(401, 200)))
        val response = SiteFreeAuthInterceptor(
            currentUid = { "uid-1" },
            idToken = { fetches++; "fake-id-token" },
        ).intercept(chain)
        assertEquals(200, response.code)
        assertEquals(1, fetches)
        assertEquals(2, chain.proceeded.size)
        assertEquals(
            "stale-pairing",
            chain.proceeded[0].header(SiteClient.PAIRING_HEADER),
        )
        assertNull(chain.proceeded[0].header("Authorization"))
        assertNull(
            chain.proceeded[1].header(SiteClient.PAIRING_HEADER),
        )
        assertEquals(
            "Bearer fake-id-token",
            chain.proceeded[1].header("Authorization"),
        )
    }

    @Test
    fun pairingNon401AndSecond401AreNotRetriedFurther() {
        var fetches = 0
        val token: suspend (String) -> String? =
            { fetches++; "fake-id-token" }
        fun pairingRequest() = Request.Builder().url(SITE_FREE_CHAT)
            .header(SiteClient.PAIRING_HEADER, "pairing-id")
            .build()
        // 200 with pairing: no token fetch, one proceed.
        val ok = ScriptedChain(pairingRequest(), ArrayDeque(listOf(200)))
        assertEquals(
            200,
            SiteFreeAuthInterceptor({ "uid-1" }, token)
                .intercept(ok).code,
        )
        assertEquals(1, ok.proceeded.size)
        assertEquals(0, fetches)
        // 500 is not an auth verdict: returned as-is.
        val err = ScriptedChain(pairingRequest(), ArrayDeque(listOf(500)))
        assertEquals(
            500,
            SiteFreeAuthInterceptor({ "uid-1" }, token)
                .intercept(err).code,
        )
        assertEquals(1, err.proceeded.size)
        assertEquals(0, fetches)
        // Bearer retry also 401: returned, exactly two proceeds.
        val both = ScriptedChain(
            pairingRequest(), ArrayDeque(listOf(401, 401, 200)),
        )
        assertEquals(
            401,
            SiteFreeAuthInterceptor({ "uid-1" }, token)
                .intercept(both).code,
        )
        assertEquals(2, both.proceeded.size)
        assertEquals(1, fetches)
        // No token available: original 401 stands, one proceed.
        val noToken = ScriptedChain(
            pairingRequest(), ArrayDeque(listOf(401, 200)),
        )
        assertEquals(
            401,
            SiteFreeAuthInterceptor({ "uid-1" }, { null })
                .intercept(noToken).code,
        )
        assertEquals(1, noToken.proceeded.size)
        // Signed out: no fetch, original 401 stands.
        val signedOut = ScriptedChain(
            pairingRequest(), ArrayDeque(listOf(401, 200)),
        )
        assertEquals(
            401,
            SiteFreeAuthInterceptor({ null }, token)
                .intercept(signedOut).code,
        )
        assertEquals(1, signedOut.proceeded.size)
        assertEquals(1, fetches)
    }

    @Test
    fun accountSwitchDuringFetchDropsToken() {
        var uid: String? = "uid-1"
        val request = run(
            SITE_FREE_CHAT,
            uid = { uid },
            token = { expected ->
                // Account switches while the async fetch runs:
                // the fetched token is uid-1's and must not be
                // sent as the new account's credential.
                assertEquals("uid-1", expected)
                uid = "uid-2"
                "fake-id-token"
            },
        )
        assertNull(request.header("Authorization"))

        // Sign-out during the fetch drops it too.
        uid = "uid-1"
        val signedOut = run(
            SITE_FREE_CHAT,
            uid = { uid },
            token = { uid = null; "fake-id-token" },
        )
        assertNull(signedOut.header("Authorization"))
    }
}

class SiteFreeHealthProbeTest {

    @Test
    fun siteFree401IsNotDeadAndCarriesNoSkip() {
        // The original bug: unauthenticated GET /api/free/models
        // 401 -> DEAD_401 -> 1 h health-skip deferring all 23
        // server lanes behind direct Kilo.
        val classified = HealthClassifier.classify(httpStatus = 401)
        assertEquals(HealthStatus.DEAD_401, classified)
        val status = healthLaneStatus(
            isSiteFree = true, classified = classified,
        )
        assertEquals(HealthStatus.UNKNOWN, status)
        assertEquals(
            0L,
            HealthClassifier.skipUntilMs(
                status, HealthKind.LANE, FIX_NOW,
            ),
        )
        // Other lanes keep the DEAD verdict + skip; other
        // site-free verdicts pass through unchanged.
        assertEquals(
            HealthStatus.DEAD_401,
            healthLaneStatus(isSiteFree = false, classified = classified),
        )
        assertEquals(
            HealthStatus.OK,
            healthLaneStatus(
                isSiteFree = true, classified = HealthStatus.OK,
            ),
        )
        assertEquals(
            HealthStatus.QUOTA_429,
            healthLaneStatus(
                isSiteFree = true, classified = HealthStatus.QUOTA_429,
            ),
        )
    }

    @Test
    fun healthGateNeverSkipsSiteFreeEvenWithStoredSkip() {
        HealthGate.clearForTest()
        try {
            HealthGate.update(
                HealthSnapshot(
                    entries = listOf(
                        HealthEntry(
                            id = HealthEntry.laneId(Providers.SITE_FREE.id),
                            kind = HealthKind.LANE,
                            providerId = Providers.SITE_FREE.id,
                            providerName = "Server free lanes",
                            maskedLabel = "Server free lanes",
                            status = HealthStatus.DEAD_401,
                            checkedAtMs = FIX_NOW,
                            // Skip window stored by the old bug.
                            skipUntilMs = FIX_NOW + 3_600_000L,
                        ),
                        HealthEntry(
                            id = HealthEntry.laneId(Providers.KILO.id),
                            kind = HealthKind.LANE,
                            providerId = Providers.KILO.id,
                            providerName = "Kilo",
                            maskedLabel = "Kilo",
                            status = HealthStatus.DEAD_401,
                            checkedAtMs = FIX_NOW,
                            skipUntilMs = FIX_NOW + 3_600_000L,
                        ),
                    ),
                    checkedAtMs = FIX_NOW,
                    lastRunAtMs = FIX_NOW,
                ),
            )
            assertFalse(
                HealthGate.isLaneSkipped(Providers.SITE_FREE.id, FIX_NOW),
            )
            assertTrue(
                HealthGate.isLaneSkipped(Providers.KILO.id, FIX_NOW),
            )
        } finally {
            HealthGate.clearForTest()
        }
    }
}

private class FixTransport {
    val urls = CopyOnWriteArrayList<String>()
    private val script = ConcurrentLinkedQueue<Pair<Int, String>>()
    fun enqueue(status: Int, body: String) {
        script.add(status to body)
    }
    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            urls.add(request.url.toString())
            val (status, body) = script.poll()
                ?: throw IOException(
                    "unexpected request in test: ${request.url}",
                )
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("scripted $status")
                .body(
                    body.toResponseBody(
                        if (status in 200..299) {
                            "text/event-stream".toMediaType()
                        } else {
                            "application/json".toMediaType()
                        },
                    ),
                )
                .build()
        }
        .build()
}

private fun fixSse(content: String): String =
    """data: {"choices":[{"delta":{"content":"$content"}}]}""" +
        "\n\ndata: [DONE]\n\n"

private class FixHarness(
    keys: Map<String, List<KeyEntry>> = emptyMap(),
) {
    val transport = FixTransport()
    val cooldowns = CooldownStore()
    val router = Router(
        siteFreeProxyLive = true,
        keySource = KeySource { keys[it].orEmpty() },
        cooldowns = cooldowns,
        clientFor = { provider ->
            OpenAiCompatClient(provider, transport.client, transport.client)
        },
        clock = { FIX_NOW },
    )

    fun chat(maxAttempts: Int = 120): RoutedResult = runBlocking {
        router.chat(
            task = TaskClass.CHEAP,
            messages = listOf(ChatMessage.user("hi")),
            tools = listOf(ToolDef("write_file", "write a file")),
            preferFree = false,
            allowKeyless = true,
            maxAttempts = maxAttempts,
            deadlineMs = 180_000L,
            idleDeadlineMs = 180_000L,
        )
    }

    /** Park every server lane except [keepLane]. */
    fun parkServerLanesExcept(keepLane: String) {
        for ((lane, _) in Providers.serverFreeLanes) {
            if (lane != keepLane) {
                cooldowns.entry("lane:site-free:$lane")
                    .cooldownUntilMs = FIX_NOW + 3_600_000L
            }
        }
    }
}

class PerLaneTrainsDeferralTest {

    @Test
    fun trainsVerdictIsPerLane() {
        for ((lane, _) in Providers.serverFreeLanes) {
            assertEquals(
                lane,
                lane in Providers.cautionServerLanes,
                Providers.trainsOnPromptsFor(
                    Providers.SITE_FREE.id, "free:$lane",
                ),
            )
        }
        // Unqualified proxy walk: blanket caution stays.
        assertTrue(
            Providers.trainsOnPromptsFor(
                Providers.SITE_FREE.id, "free:auto",
            ),
        )
        assertTrue(
            Providers.trainsOnPromptsFor(Providers.SITE_FREE.id, ""),
        )
        // Direct Kilo trains; own-key providers do not.
        assertTrue(
            Providers.trainsOnPromptsFor(
                Providers.KILO.id, "kilo-auto/free",
            ),
        )
        assertFalse(
            Providers.trainsOnPromptsFor(
                Providers.GEMINI.id, "gemini-3.5-flash-lite",
            ),
        )
    }

    /**
     * Deferral is observable against the health-skip pass
     * (pass 1) with a 1-attempt budget: a trains-deferred
     * candidate (pass 2) loses to a health-skipped one
     * (pass 1), a pass-0 candidate wins. The health-skipped
     * candidate is own-key Gemini (direct Kilo is itself
     * trains-deferred, so it cannot mark pass 1).
     */
    @Test
    fun cleanServerLaneNotDeferredButCautionLaneDefers() {
        HealthGate.clearForTest()
        try {
            HealthGate.update(
                HealthSnapshot(
                    entries = listOf(
                        HealthEntry(
                            id = HealthEntry.laneId(Providers.GEMINI.id),
                            kind = HealthKind.LANE,
                            providerId = Providers.GEMINI.id,
                            providerName = "Gemini",
                            maskedLabel = "Gemini",
                            checkedAtMs = FIX_NOW,
                            skipUntilMs = FIX_NOW + 3_600_000L,
                        ),
                    ),
                    checkedAtMs = FIX_NOW,
                    lastRunAtMs = FIX_NOW,
                ),
            )
            val keys = mapOf(
                Providers.GEMINI.id to listOf(
                    KeyEntry(Providers.GEMINI.id, "fake-gemini-key"),
                ),
            )
            // Clean lane (free:zai), preferFree=false, private
            // tool: pass 0, serves before health-skipped
            // Gemini, no trains label.
            val clean = FixHarness(keys)
            clean.parkServerLanesExcept("zai")
            clean.transport.enqueue(200, fixSse("clean lane"))
            val cleanResult = clean.chat(maxAttempts = 1)
            assertEquals(Providers.SITE_FREE.id, cleanResult.providerId)
            assertEquals("free:zai", cleanResult.model)
            assertFalse(cleanResult.trainsOnPrompts)
            assertEquals(1, clean.transport.urls.size)

            // Caution lane (free:agnes) in the same setup:
            // deferred to pass 2, so the health-skipped Gemini
            // (pass 1) spends the single attempt instead.
            val caution = FixHarness(keys)
            caution.parkServerLanesExcept("agnes")
            caution.transport.enqueue(200, fixSse("own key"))
            val cautionResult = caution.chat(maxAttempts = 1)
            assertEquals(Providers.GEMINI.id, cautionResult.providerId)
            assertFalse(cautionResult.trainsOnPrompts)
            assertEquals(1, caution.transport.urls.size)
            assertTrue(
                caution.transport.urls.single()
                    .contains("generativelanguage"),
            )
        } finally {
            HealthGate.clearForTest()
        }
    }
}

class SelectorHonestyFixTest {

    @Test
    fun cautionPinAndLongcatNotesAreHonest() {
        val free = ModelCatalog.choices()
            .filter { it.ref?.providerId == Providers.SITE_FREE.id }
        // Every caution row says a pin may be served clean for
        // owner/admin accounts; the selector note says it too,
        // naming all five caution lanes.
        for (lane in Providers.cautionServerLanes) {
            val row = free.first { it.ref?.model == "free:$lane" }
            assertTrue(lane, row.detail.contains("caution lane"))
            assertTrue(
                lane,
                row.detail.contains(
                    "may be served by a clean lane instead " +
                        "for owner/admin accounts",
                ),
            )
        }
        val note = ModelCatalog.SELECTOR_NOTE
        for (name in listOf(
            "Agnes", "Kilo", "TokenHarbor", "xKiro", "Nara",
        )) {
            assertTrue(name, note.contains(name))
        }
        assertTrue(
            note.contains(
                "may be served by a clean lane instead for " +
                    "owner/admin accounts",
            ),
        )
        assertTrue(
            note.contains("does not guarantee the caution lane"),
        )
        // Clean rows carry no caution note.
        val zai = free.first { it.ref?.model == "free:zai" }
        assertFalse(zai.detail.contains("caution"))
        // LongCat row stays listed, honestly flagged.
        val longcat = free.first { it.ref?.model == "free:longcat" }
        assertTrue(
            longcat.detail.contains("may be unconfigured server-side"),
        )
        // BazaarLink: tool-capable, no chat-only label.
        val bazaar = free.first { it.ref?.model == "free:bazaarlink" }
        assertTrue(bazaar.ref!!.supportsTools)
        assertFalse(bazaar.detail.contains("chat only"))
    }
}
