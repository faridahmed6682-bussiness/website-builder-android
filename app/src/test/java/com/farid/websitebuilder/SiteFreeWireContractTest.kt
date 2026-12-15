package com.farid.websitebuilder

import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.ChatRequest
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.ProviderConfig
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.net.ToolDef
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire contract for the live site /api/free proxy (verified
 * 2026-12-15: unauthenticated POST answers 401, not 404;
 * GET /api/free-tier/status 200 freeTierAvailable=true):
 *  - POST {site}/api/free/chat/completions, model `free:<lane>`,
 *    x-nexus-pairing header (injected by Wiring) passes through;
 *  - max_tokens clamped to the site's 128000 free-lane cap;
 *  - proxy-wide 401 / 429-busy / 503 provider-park once,
 *    honouring Retry-After (no 5-minute floor, no 23-lane walk);
 *  - a plain lane 429 stays lane-scoped, Retry-After honoured
 *    exactly;
 *  - post-walk exhaustion error.codes (FREE_TIER_* /
 *    rate_limit_exceeded / upstream_error /
 *    upstream_bad_request) and 413 provider-park once — the
 *    server already walked every lane, so no per-lane repeat
 *    walk, and no tool-marker bare retry on upstream_bad_request
 *    even though its message names tool_choice;
 *  - error.code is retained on ApiException; X-Free-Lane/Model
 *    credit ONLY the served lane (requested lane park/lastUsed
 *    untouched); error.code and X-Free-Model drop credential
 *    echoes (key / anon key / pairing header value), overlong
 *    and sentence-shaped values; scrub() drops upper-cased
 *    pairing echoes from the message body and quota markers
 *    and generic x-nexus-pairing echoes; lane priorities match the
 *    site registry (agnes 66/chat 106, kilo 63, tokenharbor
 *    64, xkiro 65).
 *
 * No network: scripted OkHttp interceptor, fake clock, no keys.
 * The pairing value below is an obvious test fixture.
 */
class SiteFreeWireContractTest {

    private data class Recorded(
        val url: String,
        val pairing: String?,
        val body: String,
    )

    private class Transport {
        val requests = CopyOnWriteArrayList<Recorded>()
        private val script =
            ConcurrentLinkedQueue<Triple<Int, String, Map<String, String>>>()

        fun enqueue(
            status: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ) {
            script.add(Triple(status, body, headers))
        }

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                requests.add(
                    Recorded(
                        url = request.url.toString(),
                        pairing = request.header("x-nexus-pairing"),
                        body = buffer.readUtf8(),
                    ),
                )
                val (status, body, headers) = script.poll()
                    ?: Triple(200, SSE_OK, emptyMap())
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
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .build()
            }
            .build()
    }

    private class Harness {
        val transport = Transport()
        val cooldowns = CooldownStore()
        var now: Long = NOW
        val router = Router(
            keySource = KeySource { emptyList() },
            cooldowns = cooldowns,
            clientFor = { provider ->
                // Mirror Wiring.siteFreeAwareClient: pairing
                // header rides only on the site-free provider.
                val effective =
                    if (provider.id == Providers.SITE_FREE.id) {
                        provider.copy(
                            extraHeaders = provider.extraHeaders +
                                ("x-nexus-pairing" to PAIRING_ID),
                        )
                    } else {
                        provider
                    }
                OpenAiCompatClient(
                    effective, transport.client, transport.client,
                )
            },
            clock = { now },
        )

        fun chat(
            maxTokens: Int? = null,
            tools: List<ToolDef> = emptyList(),
        ) = runBlocking {
            router.chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                tools = tools,
                maxTokens = maxTokens,
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }

        /** Direct lanes out of the way: only site-free can serve. */
        fun parkDirectLanes() {
            for (id in listOf(
                "lane:uncloseai", "lane:pollinations",
                "lane:aihorde", "lane:kilo",
            )) {
                cooldowns.entry(id).cooldownUntilMs = NOW + HOUR
            }
        }

        fun providerParkUntil(): Long =
            cooldowns.entry("provider:site-free").cooldownUntilMs
    }

    @Test
    fun requestShapePairingHeaderAndMaxTokensClamp() {
        val harness = Harness()
        val result = harness.chat(maxTokens = 200_000)
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        val request = harness.transport.requests.single()
        assertEquals(
            "https://website-builder-agent-1vp3.onrender.com" +
                "/api/free/chat/completions",
            request.url,
        )
        assertEquals(PAIRING_ID, request.pairing)
        assertTrue(request.body.contains("\"free:zai\""))
        // Site free-lane cap, not the client 131072 ceiling and
        // not the caller's 200000.
        assertTrue(
            request.body,
            Regex("\"max_tokens\"\\s*:\\s*128000\\b")
                .containsMatchIn(request.body),
        )
        assertEquals(128_000, Providers.SITE_FREE.maxTokensCap)
    }

    @Test
    fun proxy401ProviderParksHonouringRetryAfter() {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            401,
            """{"error":{"message":"Authentication required"}}""",
            mapOf("Retry-After" to "120"),
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        // One attempt, not a 23-lane walk into the same 401.
        assertEquals(1, e.attempts)
        assertEquals(1, harness.transport.requests.size)
        assertEquals(NOW + 120_000L, harness.providerParkUntil())
        assertFalse(
            harness.cooldowns.isParked("lane:site-free:zai", NOW),
        )
        // Still parked: next turn makes no site-free attempt.
        val e2 = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(0, e2.attempts)
        assertEquals(1, harness.transport.requests.size)
        // After Retry-After the proxy is retried and serves.
        harness.now = NOW + 121_000L
        val result = harness.chat()
        assertEquals("free:zai", result.model)
    }

    @Test
    fun proxy429BusyProviderParksWithoutFiveMinuteFloor() {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            429,
            """{"error":{"message":"free tier busy, try again"}}""",
            mapOf("Retry-After" to "7"),
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(1, e.attempts)
        // Retry-After honoured: 7 s, not the 5-minute floor.
        assertEquals(NOW + 7_000L, harness.providerParkUntil())
    }

    @Test
    fun proxy503ProviderParksShortByDefault() {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            503,
            """{"error":{"message":"all free lanes unavailable"}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(1, e.attempts)
        assertEquals(NOW + 30_000L, harness.providerParkUntil())
        assertFalse(
            harness.cooldowns.isParked("model:site-free:free:zai", NOW),
        )
    }

    @Test
    fun lane429StaysLaneScopedAndHonoursRetryAfterExactly() {
        val harness = Harness()
        harness.transport.enqueue(
            429,
            """{"error":{"message":"slow down"}}""",
            mapOf("Retry-After" to "3"),
        )
        val result = harness.chat()
        // Plain lane 429: next lane serves in the same turn.
        assertEquals("free:freeai", result.model)
        assertEquals(2, harness.transport.requests.size)
        assertFalse(
            harness.cooldowns.isParked("provider:site-free", NOW),
        )
        // Lane park is exactly Retry-After, no 5-minute floor.
        assertEquals(
            NOW + 3_000L,
            harness.cooldowns.entry("lane:site-free:zai")
                .cooldownUntilMs,
        )
    }


    /**
     * One post-walk exhaustion response: exactly one attempt,
     * provider park honouring Retry-After (or the short
     * request-shaped default), error.code retained, no lane park.
     */
    private fun assertExhaustionProviderParks(
        status: Int,
        code: String,
        message: String,
        retryAfter: String?,
        expectedParkMs: Long,
        tools: List<ToolDef> = emptyList(),
    ) {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            status,
            """{"error":{"message":"$message","code":"$code"}}""",
            retryAfter?.let { mapOf("Retry-After" to it) }
                ?: emptyMap(),
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(tools = tools)
        }
        assertEquals(code, 1, e.attempts)
        assertEquals(code, 1, harness.transport.requests.size)
        assertEquals(code, code, e.lastError?.errorCode)
        assertEquals(
            code, NOW + expectedParkMs, harness.providerParkUntil(),
        )
        assertFalse(
            code,
            harness.cooldowns.isParked("lane:site-free:zai", NOW),
        )
        assertFalse(
            code,
            harness.cooldowns
                .isParked("model:site-free:free:zai", NOW),
        )
    }

    @Test
    fun postWalk429RateLimitExceededProviderParks() {
        assertExhaustionProviderParks(
            429, "rate_limit_exceeded",
            "Free lanes are rate-limited right now",
            retryAfter = "60", expectedParkMs = 60_000L,
        )
    }

    @Test
    fun postWalk502UpstreamErrorProviderParks() {
        assertExhaustionProviderParks(
            502, "upstream_error",
            "Free lanes could not complete this request right now",
            retryAfter = "45", expectedParkMs = 45_000L,
        )
    }

    @Test
    fun postWalk400UpstreamBadRequestNoBareRetry() {
        // Message names tool_choice (tool marker): with tools
        // offered, a bare retry would repeat the full server
        // walk without tools. Exactly one request must go out.
        assertExhaustionProviderParks(
            400, "upstream_bad_request",
            "Every free lane rejected this request shape - " +
                "check messages/tools/tool_choice.",
            retryAfter = null, expectedParkMs = 5_000L,
            tools = listOf(ToolDef("read_file", "read a file")),
        )
    }

    @Test
    fun freeTierCodesProviderPark() {
        assertExhaustionProviderParks(
            503, "FREE_TIER_UNAVAILABLE", "free tier unavailable",
            retryAfter = "120", expectedParkMs = 120_000L,
        )
        assertExhaustionProviderParks(
            429, "FREE_TIER_BUSY", "please retry shortly",
            retryAfter = "15", expectedParkMs = 15_000L,
        )
        assertExhaustionProviderParks(
            503, "FREE_TIER_DISABLED", "switched off",
            retryAfter = "300", expectedParkMs = 300_000L,
        )
    }

    @Test
    fun payload413ProviderParksNotModel() {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            413,
            """{"error":{"message":"Messages payload too large.",""" +
                """"code":"invalid_request","param":"messages"}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(1, e.attempts)
        assertEquals("invalid_request", e.lastError?.errorCode)
        assertEquals(NOW + 5_000L, harness.providerParkUntil())
        assertFalse(
            harness.cooldowns
                .isParked("model:site-free:free:zai", NOW),
        )
    }

    @Test
    fun midStreamUpstreamErrorCodeProviderParks() {
        val harness = Harness()
        harness.parkDirectLanes()
        harness.transport.enqueue(
            200,
            "data: {\"error\":{\"message\":" +
                "\"Upstream free lane stream failed\"," +
                "\"type\":\"server_error\"," +
                "\"code\":\"upstream_error\"}}\n\n",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(1, e.attempts)
        assertEquals("upstream_error", e.lastError?.errorCode)
        assertEquals(NOW + 30_000L, harness.providerParkUntil())
    }

    @Test
    fun codelessLane502StaysLaneScoped() {
        val harness = Harness()
        harness.transport.enqueue(
            502, """{"error":{"message":"lane down"}}""",
        )
        val result = harness.chat()
        assertEquals("free:freeai", result.model)
        assertEquals(2, harness.transport.requests.size)
        assertFalse(
            harness.cooldowns.isParked("provider:site-free", NOW),
        )
    }

    @Test
    fun lanePrioritiesMatchSiteRegistry() {
        assertEquals(63, Providers.serverLanePriority["kilo"])
        assertEquals(64, Providers.serverLanePriority["tokenharbor"])
        assertEquals(65, Providers.serverLanePriority["xkiro"])
        assertEquals(66, Providers.serverLanePriority["agnes"])
        assertEquals(85, Providers.serverLaneChatPriority["kilo"])
        assertEquals(103, Providers.serverLaneChatPriority["nara"])
        assertEquals(
            104, Providers.serverLaneChatPriority["tokenharbor"],
        )
        assertEquals(105, Providers.serverLaneChatPriority["xkiro"])
        assertEquals(106, Providers.serverLaneChatPriority["agnes"])
        val lanes = Providers.serverFreeLanes.map { it.first }
        assertEquals(
            lanes.sortedBy {
                Providers.serverLanePriority.getValue(it)
            },
            lanes,
        )
        val chat = Providers.freeChain(TaskClass.CHAT)
            .filter { it.providerId == Providers.SITE_FREE.id }
            .map { it.model }
        assertEquals(
            listOf(
                "free:nara", "free:tokenharbor", "free:xkiro",
                "free:agnes",
            ),
            chat.takeLast(4),
        )
    }

    @Test
    fun xFreeLaneCreditsServedLane() {
        val harness = Harness()
        harness.cooldowns.entry("lane:site-free:agnes")
            .cooldownUntilMs = NOW + HOUR
        harness.transport.enqueue(
            200, SSE_OK,
            mapOf(
                "X-Free-Lane" to "agnes",
                "X-Free-Model" to "agnes-2.0-flash",
                "X-Free-Train-On-Prompts" to "true",
            ),
        )
        val result = harness.chat()
        assertEquals("free:agnes", result.model)
        assertEquals("agnes", result.result.servedLane)
        assertEquals("agnes-2.0-flash", result.result.servedModel)
        assertFalse(
            harness.cooldowns.isParked("lane:site-free:agnes", NOW),
        )
        assertTrue(result.trainsOnPrompts)
    }

    @Test
    fun xFreeLaneCreditsOnlyServedLaneNotRequested() {
        val harness = Harness()
        // Served lane: a park predating the attempt is cleared
        // and lastUsedMs is stamped by the credit.
        harness.cooldowns.entry("lane:site-free:agnes")
            .cooldownUntilMs = NOW + HOUR
        // Requested lane (free:zai): expired parks are sentinels
        // (the candidate is still attempted because they have
        // expired; lastUsedMs keeps prune from evicting them).
        // Crediting the requested lane would clear all three to
        // 0 and stamp lastUsedMs = NOW for a turn zai never
        // served — none of that may happen.
        val requestedIds = listOf(
            "lane:site-free:zai",
            "quota:lane:site-free:zai:site-free:free:zai",
            "model:site-free:free:zai",
        )
        for (id in requestedIds) {
            harness.cooldowns.entry(id).apply {
                cooldownUntilMs = NOW - 1_000L
                cooldownSetMs = NOW - 2_000L
                lastUsedMs = NOW - HOUR
            }
        }
        harness.transport.enqueue(
            200, SSE_OK,
            mapOf(
                "X-Free-Lane" to "agnes",
                "X-Free-Model" to "agnes-2.0-flash",
            ),
        )
        val result = harness.chat()
        assertEquals("free:agnes", result.model)
        assertFalse(
            harness.cooldowns.isParked("lane:site-free:agnes", NOW),
        )
        assertEquals(
            NOW,
            harness.cooldowns.entry("lane:site-free:agnes")
                .lastUsedMs,
        )
        for (id in requestedIds) {
            val entry = harness.cooldowns.entry(id)
            assertEquals(id, NOW - 1_000L, entry.cooldownUntilMs)
            assertEquals(id, NOW - 2_000L, entry.cooldownSetMs)
            assertEquals(id, NOW - HOUR, entry.lastUsedMs)
        }
    }

    @Test
    fun xFreeLaneUnknownHeaderIgnored() {
        val harness = Harness()
        harness.transport.enqueue(
            200, SSE_OK, mapOf("X-Free-Lane" to "morph"),
        )
        val result = harness.chat()
        assertEquals("free:zai", result.model)
        assertEquals(null, result.result.servedLane)
    }

    /** Site-free provider as Wiring builds it: pairing header. */
    private fun siteFreeProvider(
        anonKey: String? = null,
    ): ProviderConfig = Providers.SITE_FREE.copy(
        extraHeaders = Providers.SITE_FREE.extraHeaders +
            ("x-nexus-pairing" to PAIRING_ID),
        anonKey = anonKey,
    )

    /** One direct client error carrying [code] as error.code. */
    private fun directError(
        provider: ProviderConfig,
        apiKey: String?,
        code: String,
        message: String = "lane failed",
    ): ApiException {
        val transport = Transport()
        transport.enqueue(
            502,
            """{"error":{"message":"$message","code":"$code"}}""",
        )
        val client = OpenAiCompatClient(
            provider, transport.client, transport.client,
        )
        val model = if (provider.id == Providers.SITE_FREE.id) {
            "free:zai"
        } else {
            "test-model"
        }
        return assertThrows(ApiException::class.java) {
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = model,
                        messages = listOf(ChatMessage.user("hi")),
                    ),
                    apiKey,
                )
            }
        }
    }

    /** One direct site-free success carrying [header] as X-Free-Model. */
    private fun directServedModel(
        provider: ProviderConfig,
        apiKey: String?,
        header: String,
    ): String? {
        val transport = Transport()
        transport.enqueue(
            200, SSE_OK,
            mapOf(
                "X-Free-Lane" to "agnes",
                "X-Free-Model" to header,
            ),
        )
        val client = OpenAiCompatClient(
            provider, transport.client, transport.client,
        )
        return runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "free:zai",
                    messages = listOf(ChatMessage.user("hi")),
                ),
                apiKey,
            )
        }.servedModel
    }

    @Test
    fun errorCodeDropsCredentialEchoesOverlongAndSentenceShapes() {
        // Positive control: a real exhaustion code is retained.
        assertEquals(
            "upstream_error",
            directError(siteFreeProvider(), null, "upstream_error")
                .errorCode,
        )
        // Credential echoes are token-shaped and short, so only
        // the credential check can drop them: own key, pairing
        // header value (apiKey is null on keyless site-free),
        // and anon key, exact and embedded.
        val cases = listOf(
            Triple(Providers.GEMINI, API_KEY, API_KEY),
            Triple(Providers.GEMINI, API_KEY, "err_$API_KEY"),
            Triple(siteFreeProvider(), null, PAIRING_ID),
            Triple(siteFreeProvider(), null, "err-$PAIRING_ID"),
            Triple(
                siteFreeProvider(), null, PAIRING_ID.uppercase(),
            ),
            Triple(
                siteFreeProvider(anonKey = ANON_KEY), null, ANON_KEY,
            ),
            // Overlong and sentence-shaped codes are dropped too.
            Triple(siteFreeProvider(), null, "a".repeat(65)),
            Triple(
                siteFreeProvider(), null,
                "The free lane is busy right now.",
            ),
            Triple(
                siteFreeProvider(), null,
                "rate limit exceeded, retry later!",
            ),
        )
        for ((provider, apiKey, code) in cases) {
            val e = directError(provider, apiKey, code)
            assertEquals(code, null, e.errorCode)
            assertFalse(code, e.body.contains(code))
            assertFalse(code, (e.message ?: "").contains(code))
        }
        // A pairing echo in the message itself is scrubbed, while
        // the legitimate code beside it is still retained.
        val scrubbed = directError(
            siteFreeProvider(), null, "upstream_error",
            message = "pairing $PAIRING_ID rejected",
        )
        assertEquals("upstream_error", scrubbed.errorCode)
        assertFalse(scrubbed.body.contains(PAIRING_ID))
        assertFalse((scrubbed.message ?: "").contains(PAIRING_ID))
    }

    @Test
    fun scrubDropsUppercasedPairingInMessageAndQuotaMarker() {
        // Upper-cased pairing echo in BOTH the message body and
        // a quotaId marker: containsCredential already dropped
        // it from error.code/X-Free-Model, but scrub() replaced
        // credentials case-sensitively, so the body leaked it.
        // Generic x-nexus-pairing echoes of OTHER values (bare
        // header form and quoted JSON form) must also scrub:
        // only CREDENTIAL_ECHO_REGEX can catch those. A real
        // quotaId beside the echo is the positive control.
        val transport = Transport()
        transport.enqueue(
            502,
            "{\"error\":{\"message\":\"pairing " +
                "${PAIRING_ID.uppercase()} rejected; " +
                "X-NEXUS-PAIRING: other-pairing-value-999 " +
                "rejected; \\\"x-nexus-pairing\\\": " +
                "\\\"quoted-other-value-888\\\"\",\"code\":" +
                "\"upstream_error\",\"details\":[{\"violations\":" +
                "[{\"quotaId\":\"GenerateRequestsPerDay\"}," +
                "{\"quotaId\":\"quota-" +
                "${PAIRING_ID.uppercase()}-PerDay\"}]}]}}",
        )
        val client = OpenAiCompatClient(
            siteFreeProvider(),
            transport.client, transport.client,
        )
        val e = assertThrows(ApiException::class.java) {
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = "free:zai",
                        messages = listOf(ChatMessage.user("hi")),
                    ),
                    null,
                )
            }
        }
        assertEquals("upstream_error", e.errorCode)
        for (shown in listOf(e.body, e.message ?: "")) {
            assertFalse(
                shown, shown.contains(PAIRING_ID, ignoreCase = true),
            )
            assertFalse(shown, shown.contains("other-pairing-value-999"))
            assertFalse(shown, shown.contains("quoted-other-value-888"))
        }
        // Quota marker survives, scrubbed; legit quotaId kept.
        assertTrue(
            e.body,
            e.body.contains(
                "[quotaId=GenerateRequestsPerDay,quota-***-PerDay]",
            ),
        )
    }

    @Test
    fun xFreeModelDropsCredentialEchoesOverlongAndSentenceShapes() {
        // Positive control: a model-id-shaped header is retained.
        assertEquals(
            "meta-llama/llama-3.3-70b-instruct:free",
            directServedModel(
                siteFreeProvider(), null,
                "meta-llama/llama-3.3-70b-instruct:free",
            ),
        )
        val cases = listOf(
            Triple(siteFreeProvider(), API_KEY, API_KEY),
            Triple(
                siteFreeProvider(), API_KEY, "model-$API_KEY-v1",
            ),
            Triple(siteFreeProvider(), null, PAIRING_ID),
            Triple(
                siteFreeProvider(), null, "model-$PAIRING_ID-v1",
            ),
            Triple(
                siteFreeProvider(), null, PAIRING_ID.uppercase(),
            ),
            Triple(
                siteFreeProvider(anonKey = ANON_KEY), null, ANON_KEY,
            ),
            Triple(siteFreeProvider(), null, "m".repeat(201)),
            Triple(
                siteFreeProvider(), null,
                "The upstream model is busy right now.",
            ),
        )
        for ((provider, apiKey, header) in cases) {
            assertEquals(
                header, null,
                directServedModel(provider, apiKey, header),
            )
        }
    }

    @Test
    fun explicitMorphPinIsStaleNotCallable() {
        assertFalse(
            Providers.isFreeModel(Providers.SITE_FREE.id, "free:morph"),
        )
        assertTrue(
            Providers.freeChain(TaskClass.CHAT)
                .none { it.model == "free:morph" },
        )
        // Even an explicit pin object is gated out of candidates.
        val harness = Harness()
        val result = runBlocking {
            harness.router.chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                explicit = ModelRef(Providers.SITE_FREE.id, "free:morph"),
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }
        assertEquals("free:zai", result.model)
        assertTrue(
            harness.transport.requests.none {
                it.body.contains("free:morph")
            },
        )
    }

    private companion object {
        val NOW: Long =
            Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
        const val HOUR = 60 * 60_000L
        // Obvious test-fixture credentials, never real values.
        const val PAIRING_ID = "test-pairing-id"
        const val API_KEY = "test-api-key-123"
        const val ANON_KEY = "test-anon-key-456"
        const val SSE_OK =
            "data: {\"choices\":[{\"delta\":" +
                "{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
    }
}
