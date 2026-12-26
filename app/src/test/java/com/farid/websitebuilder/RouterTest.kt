package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthGate
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.ChatRequest
import com.farid.websitebuilder.net.FREE_LANE_FIRST_BYTE_CAP_MS
import com.farid.websitebuilder.net.firstByteIdleMs
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.Http
import com.farid.websitebuilder.net.LocalKeyRefusalException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.PartialStreamException
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.RoutedResult
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.net.StreamCallback
import com.farid.websitebuilder.net.ToolCall
import com.farid.websitebuilder.net.ToolDef
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for provider/model/key routing (net/Router.kt).
 *
 * No network: [Router] is given a fake [KeySource], a fake clock, and a
 * client factory whose [OpenAiCompatClient] talks to an OkHttp
 * interceptor that answers from a script and records every request.
 * An unscripted request fails the attempt loudly (transport error), and
 * tests assert the recorded requests, so an unexpected call cannot pass
 * unnoticed. All key values are obviously fake fixtures.
 */

// 2026-01-15T12:00Z == 04:00 PST on 2026-01-15.
private val NOW: Long = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()
private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE

private data class RecordedRequest(
    val method: String,
    val url: String,
    val authorization: String?,
    val body: String,
)

private class FakeTransport {
    private class Scripted(
        val status: Int,
        val body: String,
        val headers: Map<String, String>,
        val failure: IOException?,
        val beforeRespond: () -> Unit,
    )

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val script = ConcurrentLinkedQueue<Scripted>()

    fun enqueue(
        status: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
        beforeRespond: () -> Unit = {},
    ) {
        script.add(Scripted(status, body, headers, null, beforeRespond))
    }

    fun enqueueFailure(failure: IOException) {
        script.add(Scripted(0, "", emptyMap(), failure, {}))
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val requestBody = request.body?.let { body ->
                val buffer = Buffer()
                body.writeTo(buffer)
                buffer.readUtf8()
            } ?: ""
            requests.add(
                RecordedRequest(
                    method = request.method,
                    url = request.url.toString(),
                    authorization = request.header("Authorization"),
                    body = requestBody,
                ),
            )
            val next = script.poll()
                ?: throw IOException("unexpected request in test: ${request.url}")
            next.beforeRespond()
            next.failure?.let { throw it }
            val mediaType = if (next.status in 200..299) {
                "text/event-stream".toMediaType()
            } else {
                "application/json".toMediaType()
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(next.status)
                .message("scripted ${next.status}")
                .body(next.body.toResponseBody(mediaType))
                .apply { next.headers.forEach { (name, value) -> header(name, value) } }
                .build()
        }
        .build()
}

/** One content delta (plus optional reasoning delta), then [DONE]. */
private fun sseReply(content: String, reasoning: String? = null): String {
    val reasoningField = reasoning?.let { """"reasoning_content":"$it",""" } ?: ""
    return """data: {"choices":[{"delta":{$reasoningField"content":"$content"}}]}""" +
        "\n\ndata: [DONE]\n\n"
}

private fun errorJson(message: String): String =
    """{"error":{"message":"$message"}}"""

private fun key(
    providerId: String,
    secret: String,
    group: String? = null,
    projectId: String? = null,
): KeyEntry = KeyEntry(providerId, secret, group = group, projectId = projectId)

private fun geminiKey(n: Int, group: String? = null, projectId: String? = null): KeyEntry =
    key(Providers.GEMINI.id, "fake-gemini-key-$n", group, projectId)

private class Harness(
    keys: Map<String, List<KeyEntry>> = emptyMap(),
    val cooldowns: CooldownStore = CooldownStore(),
    var now: Long = NOW,
) {
    val transport = FakeTransport()
    val router = Router(
        // Lane-logic tests simulate the live /api/free proxy;
        // production Auto skips site-free until it is live.
        siteFreeProxyLive = true,
        keySource = KeySource { providerId -> keys[providerId].orEmpty() },
        cooldowns = cooldowns,
        clientFor = { provider ->
            OpenAiCompatClient(provider, transport.client, transport.client)
        },
        clock = { now },
    )

    fun chat(
        task: TaskClass = TaskClass.CHEAP,
        tools: List<ToolDef> = emptyList(),
        explicit: ModelRef? = null,
        preferFree: Boolean = false,
        allowKeyless: Boolean = false,
        maxAttempts: Int = 24,
        deadlineMs: Long? = 180_000L,
        idleDeadlineMs: Long = 180_000L,
        totalDeadlineMs: Long? = null,
        reasoningEffort: String? = null,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: ((String) -> Unit)? = null,
        explicitOnly: Boolean = false,
    ): RoutedResult = runBlocking {
        router.chat(
            task = task,
            messages = listOf(ChatMessage.user("hi")),
            tools = tools,
            explicit = explicit,
            preferFree = preferFree,
            allowKeyless = allowKeyless,
            maxAttempts = maxAttempts,
            deadlineMs = deadlineMs,
            idleDeadlineMs = idleDeadlineMs,
            totalDeadlineMs = totalDeadlineMs,
            reasoningEffort = reasoningEffort,
            explicitOnly = explicitOnly,
            onDelta = onDelta,
            onReasoningDelta = onReasoningDelta,
        )
    }
}

/**
 * Park the site-free proxy provider (all 23 server free lanes)
 * so a test about local Kilo's own parking/pacing reaches Kilo,
 * which is now demoted behind the server lanes in the free
 * chain. Lane parks are per free:<lane> now; only the provider
 * park (proxy fault) blocks every server lane at once.
 */
private fun parkSiteFree(harness: Harness) {
    harness.cooldowns.entry("provider:${Providers.SITE_FREE.id}")
        .cooldownUntilMs = NOW + HOUR
}

// ------------------------------------------------------------ key entries

class RouterKeyEntryTest {

    @Test
    fun `fingerprint is stable, provider-scoped and secret-scoped`() {
        val a = geminiKey(1)
        assertEquals(a.id, geminiKey(1).id)
        assertEquals(16, a.id.length)
        assertTrue(a.id.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(a.id, geminiKey(2).id)
        assertNotEquals(
            a.id,
            key(Providers.GROQ.id, "fake-gemini-key-1").id,
        )
        assertEquals(
            a.id,
            KeyEntry.fingerprint(Providers.GEMINI.id, "fake-gemini-key-1"),
        )
    }

    @Test
    fun `toString never leaks the secret`() {
        val entry = geminiKey(1)
        assertFalse(entry.toString().contains("fake-gemini-key-1"))
        assertTrue(entry.toString().contains(Providers.GEMINI.id))
        assertTrue(entry.toString().contains(entry.id))
    }
}

// ----------------------------------------------------------- cooldown store

class RouterCooldownStoreTest {

    @Test
    fun `unknown ids are not parked`() {
        val store = CooldownStore()
        assertFalse(store.isParked("nope", NOW))
    }

    @Test
    fun `cooldown parks strictly until its deadline`() {
        val store = CooldownStore()
        store.entry("k").cooldownUntilMs = NOW + MINUTE
        assertTrue(store.isParked("k", NOW))
        assertTrue(store.isParked("k", NOW + MINUTE - 1))
        assertFalse(store.isParked("k", NOW + MINUTE))
        assertFalse(store.isParked("k", NOW + HOUR))
    }

    @Test
    fun `disabled parks forever until re-enabled`() {
        val store = CooldownStore()
        store.entry("k").disabled = true
        store.entry("k").cooldownUntilMs = NOW + MINUTE
        assertTrue(store.isParked("k", NOW + 365 * 24 * HOUR))
        store.reEnable("k")
        assertFalse(store.isParked("k", NOW))
        assertEquals(0L, store.entry("k").cooldownUntilMs)
        // Re-enabling an unknown id is a no-op, not a crash.
        store.reEnable("missing")
    }

    @Test
    fun `snapshot and restore round-trip plain data`() {
        val store = CooldownStore()
        store.entry("k").apply {
            disabled = true
            cooldownUntilMs = NOW + MINUTE
            usesToday = 7
            dayBucket = "2026-01-15"
            lastUsedMs = NOW
        }
        val snapshot = store.snapshot()
        assertEquals(
            setOf(
                "disabled", "cooldownUntilMs", "usesToday", "dayBucket",
                "lastUsedMs", "cooldownSetMs", "recentUsesMs",
            ),
            snapshot.getValue("k").keys,
        )

        val restored = CooldownStore()
        restored.restore(snapshot)
        assertTrue(restored.isParked("k", NOW))
        assertEquals(7, restored.entry("k").usesToday)
        assertEquals("2026-01-15", restored.entry("k").dayBucket)
        assertEquals(NOW, restored.entry("k").lastUsedMs)
    }

    @Test
    fun `restore tolerates JSON-style numbers and missing fields`() {
        val store = CooldownStore()
        store.restore(
            mapOf(
                "a" to mapOf(
                    "disabled" to false,
                    "cooldownUntilMs" to (NOW + MINUTE).toDouble(),
                    "usesToday" to 3.0,
                    "dayBucket" to "2026-01-15",
                    "lastUsedMs" to 123, // Int, as a JSON parser might produce
                ),
                "b" to emptyMap(),
            ),
        )
        assertTrue(store.isParked("a", NOW))
        assertEquals(3, store.entry("a").usesToday)
        assertEquals(123L, store.entry("a").lastUsedMs)
        assertFalse(store.isParked("b", NOW))
        assertEquals(0, store.entry("b").usesToday)
        assertEquals("", store.entry("b").dayBucket)
    }
}

// -------------------------------------------------------------- Pacific day

class RouterPacificTimeTest {

    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    @Test
    fun `pacific day is not the UTC day`() {
        // 12:00Z is 04:00 PST the same day; 04:00Z is still yesterday PST.
        assertEquals("2026-01-15", Router.pacificDay(ms("2026-01-15T12:00:00Z")))
        assertEquals("2026-01-14", Router.pacificDay(ms("2026-01-15T04:00:00Z")))
        // Summer (PDT, UTC-7).
        assertEquals("2026-07-15", Router.pacificDay(ms("2026-07-15T12:00:00Z")))
        assertEquals("2026-07-14", Router.pacificDay(ms("2026-07-15T06:00:00Z")))
    }

    @Test
    fun `next pacific midnight in winter and summer`() {
        // PST is UTC-8: midnight Pacific == 08:00Z.
        assertEquals(
            ms("2026-01-16T08:00:00Z"),
            Router.nextPacificMidnightMs(ms("2026-01-15T12:00:00Z")),
        )
        // PDT is UTC-7: midnight Pacific == 07:00Z.
        assertEquals(
            ms("2026-07-16T07:00:00Z"),
            Router.nextPacificMidnightMs(ms("2026-07-15T12:00:00Z")),
        )
    }

    @Test
    fun `just before and exactly at pacific midnight`() {
        assertEquals(
            ms("2026-01-16T08:00:00Z"),
            Router.nextPacificMidnightMs(ms("2026-01-16T07:59:59Z")),
        )
        assertEquals(
            ms("2026-01-17T08:00:00Z"),
            Router.nextPacificMidnightMs(ms("2026-01-16T08:00:00Z")),
        )
    }

    @Test
    fun `spring-forward day is 23 hours to the next midnight`() {
        // 2026-03-08: clocks jump 02:00 PST -> 03:00 PDT.
        val startOfDay = ms("2026-03-08T08:00:00Z") // midnight PST
        assertEquals("2026-03-08", Router.pacificDay(startOfDay))
        assertEquals(
            ms("2026-03-09T07:00:00Z"), // midnight PDT, 23 h later
            Router.nextPacificMidnightMs(startOfDay),
        )
    }
}

// ------------------------------------------------------- error classification

class RouterApiExceptionTest {

    private fun error(status: Int?, body: String): ApiException =
        ApiException("gemini", "some-model", status, body)

    @Test
    fun `daily quota markers are recognised case-insensitively`() {
        assertTrue(error(429, "Quota exceeded per_day").isDailyQuota)
        assertTrue(error(429, "requests per day limit").isDailyQuota)
        assertTrue(error(429, "DAILY limit reached").isDailyQuota)
        assertTrue(error(429, "RPD exceeded").isDailyQuota)
        assertFalse(error(429, "too many requests, slow down").isDailyQuota)
        // H1: Gemini uses this phrase for per-minute AND per-day.
        assertFalse(
            error(
                429,
                "Quota exceeded for metric: " +
                    "generativelanguage.googleapis.com/generate_content_free_tier_requests, " +
                    "limit: 15 [quotaId=GenerateRequestsPerMinutePerProjectPerModel-FreeTier]",
            ).isDailyQuota,
        )
        assertTrue(
            error(
                429,
                "Quota exceeded for metric: x " +
                    "[quotaId=GenerateRequestsPerDayPerProjectPerModel-FreeTier]",
            ).isDailyQuota,
        )
        assertFalse(error(429, "quota exceeded for metric: x, per minute").isDailyQuota)
        // The marker alone is not enough: it must be a 429.
        assertFalse(error(500, "daily quota").isDailyQuota)
    }

    @Test
    fun `model fault vs request fault 400s`() {
        assertTrue(error(404, "whatever").isModelFault)
        assertTrue(error(400, "model not found: x").isModelFault)
        assertTrue(error(400, "INVALID MODEL").isModelFault)
        assertFalse(error(400, "messages must not be empty").isModelFault)
        // L3: bare "does not exist" is not model-shaped.
        assertFalse(error(400, "tool write_file does not exist").isModelFault)
        assertTrue(error(400, "model does not exist").isModelFault)
        assertFalse(error(500, "model not found").isModelFault)
    }

    @Test
    fun `mentionsTools only for tool-shaped 400s`() {
        assertTrue(error(400, "tools are not supported").mentionsTools)
        assertTrue(error(400, "unknown field: tool_choice").mentionsTools)
        assertFalse(error(400, "bad request").mentionsTools)
        // M10: a bare "tool" mention is not a tool-support fault.
        assertFalse(
            error(400, "context length exceeded; tool results too long")
                .mentionsTools,
        )
        assertFalse(error(500, "tool exploded").mentionsTools)
    }

    @Test
    fun `invalid key 400 is recognised`() {
        assertTrue(error(400, "API_KEY_INVALID").isInvalidKey)
        assertTrue(error(400, "API key not valid. Please pass a valid API key.").isInvalidKey)
        assertFalse(error(400, "messages must not be empty").isInvalidKey)
        assertFalse(error(500, "API_KEY_INVALID").isInvalidKey)
    }

    @Test
    fun `status flags`() {
        assertTrue(error(429, "").isRateLimited)
        assertTrue(error(401, "").isAuthFailure)
        assertTrue(error(403, "").isAuthFailure)
        assertFalse(error(429, "").isAuthFailure)
        assertTrue(error(503, "").isServerError)
        assertFalse(error(429, "").isServerError)
        assertTrue(error(null, "socket closed").isTransport)
        assertFalse(error(500, "").isTransport)
    }
}

// ------------------------------------------------------------ gating / none

class RouterGatingTest {

    @Test
    fun `no keys and keyless disallowed fails without any request`() {
        val harness = Harness()
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(allowKeyless = false)
        }
        assertEquals(0, e.attempts)
        assertNull(e.lastError)
        assertTrue(e.message!!.contains("all keys/lanes parked or none configured"))
        assertTrue(harness.transport.requests.isEmpty())
    }

    @Test
    fun `unknown explicit provider is skipped, not called`() {
        val harness = Harness()
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(explicit = ModelRef("no-such-provider", "m"))
        }
        assertEquals(0, e.attempts)
        assertTrue(harness.transport.requests.isEmpty())
    }

    @Test
    fun `maxAttempts zero and an expired deadline make no request`() {
        val keys = mapOf(Providers.GEMINI.id to listOf(geminiKey(1)))
        val capped = Harness(keys)
        val e1 = assertThrows(NoProviderAvailableException::class.java) {
            capped.chat(maxAttempts = 0)
        }
        assertEquals(0, e1.attempts)
        assertTrue(capped.transport.requests.isEmpty())

        val late = Harness(keys)
        val e2 = assertThrows(NoProviderAvailableException::class.java) {
            late.chat(deadlineMs = -1)
        }
        assertEquals(0, e2.attempts)
        assertTrue(late.transport.requests.isEmpty())
    }

    @Test
    fun `disabled and parked keys are skipped until the park expires`() {
        val disabled = geminiKey(1)
        val parked = geminiKey(2)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(disabled, parked)),
        )
        harness.cooldowns.entry(disabled.id).disabled = true
        harness.cooldowns.entry(parked.id).cooldownUntilMs = NOW + MINUTE

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(0, e.attempts)
        assertTrue(harness.transport.requests.isEmpty())

        // Once the timed park expires that key serves; the disabled one
        // still never does.
        harness.now = NOW + MINUTE
        harness.transport.enqueue(200, sseReply("back"))
        val result = harness.chat()
        assertEquals(parked.id, result.keyId)
        assertEquals(
            listOf("Bearer fake-gemini-key-2"),
            harness.transport.requests.map { it.authorization },
        )
    }

    @Test
    fun `tool turns never land on chat-only lanes or models`() {
        // Browsing tool: the server free lanes (native tools on
        // the tool-capable ones, trains on prompts) may serve it.
        // A private tool (write_file) defers trains lanes behind
        // own keys, last resort only — asserted at the end.
        val tools = listOf(ToolDef("browse_navigate", "browse"))
        // Explicit pick is a chat-only lane: skipped, the first
        // tool-capable server lane serves instead; chat-only
        // lanes (local and server) are never called.
        val harness = Harness()
        harness.transport.enqueue(200, sseReply("server free"))
        val result = harness.chat(
            tools = tools,
            explicit = ModelRef(Providers.POLLINATIONS.id, "openai-fast"),
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(1, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.single().url
                .contains("onrender.com/api/free"),
        )

        // A model flagged chat-only on a tool-capable lane is also
        // skipped (server lanes parked so Kilo's own second model
        // is the fallback under test).
        val modelFlagged = Harness()
        parkSiteFree(modelFlagged)
        modelFlagged.transport.enqueue(200, sseReply("kilo2"))
        val result2 = modelFlagged.chat(
            tools = tools,
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free", supportsTools = false),
            allowKeyless = true,
        )
        assertEquals("openrouter/free", result2.model)
        assertEquals(1, modelFlagged.transport.requests.size)

        // Private tool turn with no own keys: the first server
        // lane is a CLEAN lane (free:zai) — per-lane trains
        // verdict, so it is not deferred as a trains lane and
        // not labelled. Chat-only lanes (local and server)
        // stay gated.
        val privateTool = Harness()
        privateTool.transport.enqueue(200, sseReply("server builds"))
        val r3 = privateTool.chat(
            tools = listOf(ToolDef("write_file", "write a file")),
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, r3.providerId)
        assertEquals("free:zai", r3.model)
        assertFalse(r3.trainsOnPrompts)
        assertEquals(1, privateTool.transport.requests.size)
    }

    @Test
    fun `free-first tool turn runs on server free lanes before own keys`() {
        // Owner order: free lanes first for tool calling, server
        // lanes (site order) ahead of demoted local Kilo. Every
        // coder turn offers file tools, so the trains gate must
        // not defer the server lanes when preferFree is on.
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(200, sseReply("server free first"))
        val result = harness.chat(
            tools = listOf(
                ToolDef("write_file", "write"),
                ToolDef("read_skill", "skill"),
            ),
            preferFree = true,
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        // Clean lane: no trains label (per-lane verdict).
        assertFalse(result.trainsOnPrompts)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `private tool turn prefers own keys then falls back to server free`() {
        // preferFree off: own cheap chain first; when it fails,
        // the deferred trains lanes are the last resort, not a
        // hard skip — server lanes first, Kilo demoted behind.
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        // All four Gemini cheap models 500 (both Flash-Lites,
        // then the 3.8/3.6 Flash overflow), then the server lane.
        repeat(4) { harness.transport.enqueue(500, errorJson("boom")) }
        harness.transport.enqueue(200, sseReply("server free fallback"))
        val result = harness.chat(
            tools = listOf(ToolDef("write_file", "write")),
            preferFree = false,
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertTrue(
            harness.transport.requests.first().url
                .contains("generativelanguage"),
        )
        assertTrue(
            harness.transport.requests.last().url
                .contains("onrender.com/api/free"),
        )
    }

    @Test
    fun `coding turn with no own keys falls back to server free lanes`() {
        // Round 1 of a build is CODING: freeChain used to be
        // empty there, so a keyless build died before planning.
        // Now the tool-capable server lanes lead it (chat-only
        // server lanes excluded), local Kilo demoted last.
        val harness = Harness()
        harness.transport.enqueue(200, sseReply("server free plan"))
        val result = harness.chat(
            task = TaskClass.CODING,
            tools = listOf(ToolDef("write_file", "write")),
            preferFree = true,
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
    }

    @Test
    fun `explicit kilo pin applies to coding turns`() {
        // Header pin is the owner's choice; it used to be silently
        // dropped for CODING, running the build on own keys (or
        // failing with none).
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(200, sseReply("pinned kilo"))
        val result = harness.chat(
            task = TaskClass.CODING,
            tools = listOf(ToolDef("write_file", "write")),
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
            preferFree = false,
            allowKeyless = true,
        )
        assertEquals(Providers.KILO.id, result.providerId)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `gemini daily budget is per project`() {
        val exhausted = geminiKey(1, projectId = "proj-a")
        val fresh = geminiKey(2, projectId = "proj-b")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(exhausted, fresh)),
        )
        harness.cooldowns.entry("budget:gemini:proj-a").apply {
            usesToday = 500
            dayBucket = Router.pacificDay(NOW)
        }
        harness.transport.enqueue(200, sseReply("ok"))
        val result = harness.chat()
        assertEquals(fresh.id, result.keyId)
        assertEquals(1, result.attempts)
    }

    @Test
    fun `groq and openrouter daily budgets are shared across keys`() {
        val groq = Harness(
            mapOf(
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                    key(Providers.GROQ.id, "fake-groq-key-2"),
                ),
            ),
        )
        groq.cooldowns.entry("budget:groq").apply {
            usesToday = 1000
            dayBucket = Router.pacificDay(NOW)
        }
        val e1 = assertThrows(NoProviderAvailableException::class.java) { groq.chat() }
        assertEquals(0, e1.attempts)
        assertTrue(groq.transport.requests.isEmpty())

        val openRouter = Harness(
            mapOf(
                Providers.OPENROUTER.id to listOf(
                    key(Providers.OPENROUTER.id, "fake-openrouter-key-1"),
                    key(Providers.OPENROUTER.id, "fake-openrouter-key-2"),
                ),
            ),
        )
        openRouter.cooldowns.entry("budget:openrouter").apply {
            usesToday = 50
            dayBucket = Router.pacificDay(NOW)
        }
        val e2 = assertThrows(NoProviderAvailableException::class.java) {
            openRouter.chat()
        }
        assertEquals(0, e2.attempts)
        assertTrue(openRouter.transport.requests.isEmpty())
    }

    @Test
    fun `daily budget rolls over on the pacific day`() {
        val only = geminiKey(1, projectId = "proj-a")
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.cooldowns.entry("budget:gemini:proj-a").apply {
            usesToday = 500
            dayBucket = Router.pacificDay(NOW - 24 * HOUR) // yesterday Pacific
        }
        harness.transport.enqueue(200, sseReply("new day"))
        val result = harness.chat()
        assertEquals("new day", result.result.content)
        val budget = harness.cooldowns.entry("budget:gemini:proj-a")
        assertEquals(Router.pacificDay(NOW), budget.dayBucket)
        assertEquals(1, budget.usesToday)
    }

    @Test
    fun `per-key rpm window blocks, then expires`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        val entry = harness.cooldowns.entry(only.id)
        repeat(15) { entry.recentUsesMs.addLast(NOW - 1_000) }

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(0, e.attempts)
        assertTrue(harness.transport.requests.isEmpty())

        // Same 15 uses, all older than the 60 s window: allowed again,
        // and the stale entries are pruned.
        entry.recentUsesMs.clear()
        repeat(15) { entry.recentUsesMs.addLast(NOW - 61_000) }
        harness.transport.enqueue(200, sseReply("paced"))
        assertEquals("paced", harness.chat().result.content)
        assertEquals(1, entry.recentUsesMs.size)
    }
}

// -------------------------------------------------------- success / fallback

class RouterFallbackTest {

    @Test
    fun `success on the first key records use and streams deltas`() {
        val only = geminiKey(1, projectId = "proj-a")
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(200, sseReply("hello", reasoning = "thinking"))
        val deltas = mutableListOf<String>()
        val reasoning = mutableListOf<String>()

        val result = harness.chat(
            onDelta = { deltas.add(it) },
            onReasoningDelta = { reasoning.add(it) },
        )

        assertEquals("hello", result.result.content)
        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertEquals(only.id, result.keyId)
        assertEquals(1, result.attempts)
        assertFalse(result.usedKeylessLane)
        assertFalse(result.trainsOnPrompts)
        assertEquals(listOf("hello"), deltas)
        assertEquals(listOf("thinking"), reasoning)

        val request = harness.transport.requests.single()
        assertEquals("POST", request.method)
        assertTrue(request.url.startsWith("https://generativelanguage.googleapis.com/"))
        assertEquals("Bearer fake-gemini-key-1", request.authorization)
        assertTrue(request.body.contains("gemini-3.5-flash-lite"))

        val entry = harness.cooldowns.entry(only.id)
        assertEquals(1, entry.usesToday)
        assertEquals(NOW, entry.lastUsedMs)
        assertEquals(0L, entry.cooldownUntilMs)
        assertEquals(1, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `server error skips other keys and falls to the next model`() {
        val first = geminiKey(1, projectId = "proj-a")
        val second = geminiKey(2, projectId = "proj-a")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, second)),
        )
        harness.transport.enqueue(500, errorJson("boom"))
        harness.transport.enqueue(200, sseReply("next model"))

        val result = harness.chat()

        assertEquals("next model", result.result.content)
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(2, result.attempts)
        // Pass-3 H1: a 5xx is model/provider-shaped; the candidate's
        // other keys are NOT walked on the doomed model.
        assertTrue(
            harness.transport.requests[0].body
                .contains("gemini-3.5-flash-lite"),
        )
        assertTrue(
            harness.transport.requests[1].body
                .contains("gemini-3.1-flash-lite"),
        )
        // M1: a 5xx does not park the key; the model is parked 30 s.
        // The HTTP failure still counts against the daily budget.
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
        assertEquals(
            NOW + 30_000L,
            harness.cooldowns
                .entry("model:gemini:gemini-3.5-flash-lite").cooldownUntilMs,
        )
        assertEquals(2, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `transport failure falls back but does not count against the budget`() {
        val first = geminiKey(1, projectId = "proj-a")
        val groq = key(Providers.GROQ.id, "fake-groq-key-1")
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(first, geminiKey(2)),
                Providers.GROQ.id to listOf(groq),
            ),
        )
        harness.transport.enqueueFailure(IOException("socket closed"))
        harness.transport.enqueue(200, sseReply("recovered"))

        val result = harness.chat()

        // Pass-3 M4: one transport failure skips the whole provider
        // this turn (no key walk); the next provider serves.
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals(2, result.attempts)
        // M1: transport failure parks neither key nor model.
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
        // L12: per-key use refunded too, not just the shared budget.
        assertEquals(0, harness.cooldowns.entry(first.id).usesToday)
        // The transport reservation was refunded in full.
        assertEquals(0, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `local key refusal skips only that key, provider stays`() {
        // Net H1: the pool refused key 1 locally (parked between
        // snapshot and send). That is not transport: the same
        // provider's next key on the SAME model must serve, with
        // no park and the reservation/attempt refunded.
        val first = geminiKey(1, projectId = "proj-a")
        val second = geminiKey(2, projectId = "proj-a")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, second)),
        )
        harness.transport.enqueueFailure(
            LocalKeyRefusalException("parked or over budget"),
        )
        harness.transport.enqueue(200, sseReply("second key served"))

        val result = harness.chat()

        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertEquals(second.id, result.keyId)
        // The refused send made no provider call: not counted.
        assertEquals(1, result.attempts)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.all {
                it.body.contains("gemini-3.5-flash-lite")
            },
        )
        // No park/disable for the refused key; budget spent once
        // (the served key), not twice.
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
        assertFalse(harness.cooldowns.entry(first.id).disabled)
        assertEquals(0, harness.cooldowns.entry(first.id).usesToday)
        assertEquals(1, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `all keys failing on a model exhausts without touching keyless lanes`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        // Pass-3 H1: 5xx parks the model and skips its other keys.
        // The cheap chain's Gemini tier is the two Flash-Lites,
        // then the 3.8/3.6 Flash overflow, and no Groq/OpenRouter
        // keys are configured, so exhaustion is 4 sends — not
        // 2 keys x 4 models, and no keyless lane is touched with
        // allowKeyless = false.
        repeat(4) { harness.transport.enqueue(503, errorJson("still boom")) }

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(allowKeyless = false)
        }
        assertEquals(4, e.attempts)
        assertEquals(503, e.lastError?.httpStatus)
        assertTrue(e.message!!.contains("HTTP 503"))
        assertEquals(4, harness.transport.requests.size)
        val sentModels = listOf(
            "gemini-3.5-flash-lite", "gemini-3.1-flash-lite",
            "gemini-3.8-flash", "gemini-3.6-flash",
        )
        for ((request, model) in harness.transport.requests.zip(sentModels)) {
            assertTrue(model, request.body.contains(model))
        }
        assertTrue(
            harness.transport.requests.all {
                it.url.contains("generativelanguage.googleapis.com")
            },
        )
    }

    @Test
    fun `model fault parks the model for an hour, not the key`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(404, errorJson("model not found"))
        harness.transport.enqueue(200, sseReply("next model"))

        val result = harness.chat()

        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(only.id, result.keyId)
        assertEquals(2, result.attempts)
        assertEquals(
            NOW + HOUR,
            harness.cooldowns
                .entry("model:gemini:gemini-3.5-flash-lite").cooldownUntilMs,
        )
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
    }

    @Test
    fun `401 disables the key permanently until the user re-enables it`() {
        val bad = geminiKey(1)
        val good = geminiKey(2)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(bad, good)),
        )
        harness.transport.enqueue(401, errorJson("invalid api key"))
        harness.transport.enqueue(200, sseReply("good key"))
        assertEquals(good.id, harness.chat().keyId)
        assertTrue(harness.cooldowns.entry(bad.id).disabled)

        // A day later the disabled key is still never tried.
        harness.now = NOW + 24 * HOUR
        harness.transport.enqueue(200, sseReply("still good"))
        assertEquals(good.id, harness.chat().keyId)
        assertEquals(
            "Bearer fake-gemini-key-2",
            harness.transport.requests.last().authorization,
        )

        // After re-enable it is least-used, so it serves first again.
        harness.cooldowns.reEnable(bad.id)
        harness.transport.enqueue(200, sseReply("rehabilitated"))
        assertEquals(bad.id, harness.chat().keyId)
    }

    @Test
    fun `daily 429 parks key and model until pacific midnight`() {
        val first = geminiKey(1)
        val second = geminiKey(2)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, second)),
        )
        harness.transport.enqueue(
            429,
            errorJson("quota exceeded for metric: requests per day"),
        )
        harness.transport.enqueue(200, sseReply("other key"))

        assertEquals(second.id, harness.chat().keyId)
        // H2: park is per key+model, not key-wide.
        assertEquals(
            Router.nextPacificMidnightMs(NOW),
            harness.cooldowns.entry(
                "quota:${first.id}:gemini:gemini-3.5-flash-lite",
            ).cooldownUntilMs,
        )
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
        assertFalse(harness.cooldowns.entry(first.id).disabled)
    }

    @Test
    fun `per-minute 429 parks max of 65s and Retry-After`() {
        val noHeader = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        noHeader.transport.enqueue(429, errorJson("slow down"))
        noHeader.transport.enqueue(200, sseReply("ok"))
        noHeader.chat()
        assertEquals(
            NOW + 65_000L,
            noHeader.cooldowns.entry(
                "quota:${geminiKey(1).id}:gemini:gemini-3.5-flash-lite",
            ).cooldownUntilMs,
        )
        assertFalse(noHeader.cooldowns.isParked(geminiKey(1).id, NOW))

        val withHeader = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        withHeader.transport.enqueue(
            429,
            errorJson("slow down"),
            headers = mapOf("Retry-After" to "120"),
        )
        withHeader.transport.enqueue(200, sseReply("ok"))
        withHeader.chat()
        assertEquals(
            NOW + 120_000L,
            withHeader.cooldowns.entry(
                "quota:${geminiKey(1).id}:gemini:gemini-3.5-flash-lite",
            ).cooldownUntilMs,
        )
    }

    @Test
    fun `403 parks an own key for an hour without disabling it`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(403, errorJson("nope"))
        harness.transport.enqueue(200, sseReply("ok"))
        harness.chat()
        val entry = harness.cooldowns.entry(first.id)
        assertEquals(NOW + HOUR, entry.cooldownUntilMs)
        assertFalse(entry.disabled)
    }

    @Test
    fun `402 parks the provider once, not every key`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(402, errorJson("insufficient credits"))
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        // M2: one send total; other keys/models of the provider are
        // skipped via the provider park, keys themselves unparked.
        assertEquals(1, e.attempts)
        assertEquals(1, harness.transport.requests.size)
        assertEquals(
            NOW + HOUR,
            harness.cooldowns.entry("provider:gemini").cooldownUntilMs,
        )
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
    }

    @Test
    fun `empty reply is a failure and falls to the next model`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("real answer"))

        val result = harness.chat()
        assertEquals("real answer", result.result.content)
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(2, result.attempts)
        // Synthetic 502 is model-shaped (H1): key stays usable,
        // other keys on the empty model are skipped.
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
    }

    @Test
    fun `tool-call-only reply counts as success`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",""" +
                """"type":"function","function":{"name":"write_file",""" +
                """"arguments":"{\"path\":\"a.txt\"}"}}]},"finish_reason":"tool_calls"}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val result = harness.chat(tools = listOf(ToolDef("write_file", "write")))
        assertEquals(1, result.attempts)
        assertEquals(1, result.result.toolCalls.size)
        assertEquals("write_file", result.result.toolCalls.single().name)
        assertEquals("""{"path":"a.txt"}""", result.result.toolCalls.single().argumentsJson)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `request-fault 400 skips candidate other keys and tries next candidate`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(400, errorJson("messages must not be empty"))
        harness.transport.enqueue(200, sseReply("next model answer"))

        val result = harness.chat()

        // A non-model 400 is often lane/model-shaped, so the router does
        // not abort the chain: it skips this candidate's other keys (the
        // same model would reject identically) and tries the next model.
        assertEquals("next model answer", result.result.content)
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(2, result.attempts)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests[0].body.contains("gemini-3.5-flash-lite"),
        )
        assertTrue(
            harness.transport.requests[1].body.contains("gemini-3.1-flash-lite"),
        )
        // Pass-3 M11: generic 400 parks nothing; the key is innocent.
        assertEquals(0L, harness.cooldowns.entry(first.id).cooldownUntilMs)
    }

    @Test
    fun `tool-shaped 400 retries bare on the same key exactly once`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(400, errorJson("tools are not supported here"))
        harness.transport.enqueue(200, sseReply("bare answer"))

        val result = harness.chat(tools = listOf(ToolDef("write_file", "write")))

        assertEquals("bare answer", result.result.content)
        // Two sends count as two attempts (L12), same key; the retry
        // carries no tools and the result says so (M10).
        assertEquals(2, result.attempts)
        assertTrue(result.toolsDropped)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(harness.transport.requests.all {
            it.authorization == "Bearer fake-gemini-key-1"
        })
        assertTrue(harness.transport.requests[0].body.contains("\"tools\""))
        assertFalse(harness.transport.requests[1].body.contains("\"tools\""))
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
    }

    @Test
    fun `second tool-shaped 400 gives up bare retry and tries next candidate`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(400, errorJson("tools are not supported here"))
        harness.transport.enqueue(400, errorJson("tools are still not supported"))
        harness.transport.enqueue(200, sseReply("next model answer"))

        val result = harness.chat(tools = listOf(ToolDef("write_file", "write")))

        // Exactly one bare retry on the first candidate, then the chain
        // moves on (with tools again) instead of retrying bare forever.
        assertEquals("next model answer", result.result.content)
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(3, result.attempts)
        assertFalse(result.toolsDropped)
        assertEquals(3, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests[0].body.contains("gemini-3.5-flash-lite"),
        )
        assertTrue(harness.transport.requests[0].body.contains("\"tools\""))
        assertTrue(
            harness.transport.requests[1].body.contains("gemini-3.5-flash-lite"),
        )
        assertFalse(harness.transport.requests[1].body.contains("\"tools\""))
        assertTrue(
            harness.transport.requests[2].body.contains("gemini-3.1-flash-lite"),
        )
        assertTrue(harness.transport.requests[2].body.contains("\"tools\""))
    }

    @Test
    fun `mid-stream failure after visible content recovers on next candidate`() {
        // Stream-end recovery: a 500 after plan text used to kill
        // the build turn (PartialStreamException) even with more
        // keys/models left. The engine rolls the partial round
        // text back on onAttempt, so fallback is safe.
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"Hel"}}]}""" + "\n\n" +
                """data: {"error":{"code":500,"message":"boom mid-stream"}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("recovered"))
        val deltas = mutableListOf<String>()

        val result = harness.chat(onDelta = { deltas.add(it) })
        assertEquals("recovered", result.result.content)
        assertEquals(listOf("Hel", "recovered"), deltas)
        assertEquals(2, harness.transport.requests.size)
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
        assertEquals(
            NOW + 30_000L,
            harness.cooldowns
                .entry("model:gemini:gemini-3.5-flash-lite").cooldownUntilMs,
        )
    }

    @Test
    fun `429 after visible content rotates to next gmail key same model`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(
                    geminiKey(1, group = "gmail-1"),
                    geminiKey(2, group = "gmail-2"),
                ),
            ),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"Plan"}}]}""" + "\n\n" +
                """data: {"error":{"code":429,"message":"quota"}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("continued"))
        val result = harness.chat()
        assertEquals("continued", result.result.content)
        assertEquals(2, harness.transport.requests.size)
        // Same model, next Gmail's key.
        assertTrue(
            harness.transport.requests.all {
                it.body.contains("gemini-3.5-flash-lite")
            },
        )
        assertTrue(
            harness.transport.requests[1].authorization
                ?.contains("fake-gemini-key-2") == true,
        )
    }

    @Test
    fun `truncated stream without done or finish falls back`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        // EOF mid-plan: no [DONE], no finish_reason.
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"Plan: bui"}}]}""" +
                "\n\n",
        )
        harness.transport.enqueue(200, sseReply("whole reply"))
        val result = harness.chat()
        assertEquals("whole reply", result.result.content)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `incomplete tool arguments fall back instead of executing`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,""" +
                """"id":"c1","function":{"name":"write_file",""" +
                """"arguments":"{\"path\":"}}]},"finish_reason":"tool_calls"}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("recovered"))
        val result = harness.chat(
            tools = listOf(ToolDef("write_file", "write")),
        )
        assertEquals("recovered", result.result.content)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `default attempt budget walks past 24 gmail keys on 429`() {
        // Owner pool: 20-30 Gmails. The old 24 cap died inside
        // the first candidate's key walk.
        val keys = (1..30).map { geminiKey(it, group = "gmail-$it") }
        val harness = Harness(mapOf(Providers.GEMINI.id to keys))
        repeat(29) {
            harness.transport.enqueue(429, errorJson("quota"))
        }
        harness.transport.enqueue(200, sseReply("thirtieth gmail"))
        val result = runBlocking {
            harness.router.chat(
                task = TaskClass.CHEAP,
                messages = listOf(ChatMessage.user("hi")),
                allowKeyless = false,
            )
        }
        assertEquals("thirtieth gmail", result.result.content)
        assertEquals(30, harness.transport.requests.size)
    }

    @Test
    fun `maxAttempts caps fallback`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2), geminiKey(3)),
            ),
        )
        repeat(3) { harness.transport.enqueue(500, errorJson("boom")) }

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 2)
        }
        assertEquals(2, e.attempts)
        assertEquals(500, e.lastError?.httpStatus)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `deadline passing mid-fallback stops further attempts`() {
        lateinit var harness: Harness
        harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(500, errorJson("boom")) {
            harness.now = NOW + 200_000L // past the 180 s deadline
        }
        harness.transport.enqueue(200, sseReply("too late"))

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(1, e.attempts)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `keys are least-used first, interleaved across account groups`() {
        val a = geminiKey(1, group = "gmail-1")
        val b = geminiKey(2, group = "gmail-1")
        val c = geminiKey(3, group = "gmail-2")
        val d = geminiKey(4, group = "gmail-2")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(a, b, c, d)),
        )
        // Within gmail-1: b(0) before a(5). Within gmail-2: d(0) before
        // c(1). Interleaved rounds, each round least-used first:
        // b, d, then c(1) before a(5) — round order is not frozen
        // by round 1.
        harness.cooldowns.entry(a.id).apply {
            usesToday = 5
            dayBucket = Router.pacificDay(NOW)
        }
        harness.cooldowns.entry(c.id).apply {
            usesToday = 1
            dayBucket = Router.pacificDay(NOW)
        }
        // 401 is key-shaped: next key, same model, so the recorded
        // order is exactly the key ordering under test.
        repeat(4) { harness.transport.enqueue(401, errorJson("bad key")) }

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 4)
        }
        assertEquals(4, e.attempts)
        assertEquals(
            listOf(
                "Bearer fake-gemini-key-2",
                "Bearer fake-gemini-key-4",
                "Bearer fake-gemini-key-3",
                "Bearer fake-gemini-key-1",
            ),
            harness.transport.requests.map { it.authorization },
        )
    }

    @Test
    fun `explicit model is tried first and still falls back`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
            ),
        )
        harness.transport.enqueue(500, errorJson("groq boom"))
        harness.transport.enqueue(200, sseReply("gemini answer"))

        val result = harness.chat(
            explicit = ModelRef(Providers.GROQ.id, "openai/gpt-oss-20b"),
        )

        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals(2, result.attempts)
        assertTrue(harness.transport.requests[0].url.contains("api.groq.com"))
        assertTrue(
            harness.transport.requests[0].body.contains("openai/gpt-oss-20b"),
        )
        assertTrue(
            harness.transport.requests[1].url
                .contains("generativelanguage.googleapis.com"),
        )
    }

    @Test
    fun `planning defaults to high reasoning effort, explicit effort wins`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(200, sseReply("plan"))
        harness.transport.enqueue(200, sseReply("plan2"))

        harness.chat(task = TaskClass.PLANNING)
        harness.chat(task = TaskClass.PLANNING, reasoningEffort = "low")

        assertTrue(
            harness.transport.requests[0].body
                .contains("\"reasoning_effort\":\"high\""),
        )
        assertTrue(
            harness.transport.requests[1].body
                .contains("\"reasoning_effort\":\"low\""),
        )
        assertTrue(
            harness.transport.requests.all { it.body.contains("gemini-4-hydrogen") },
        )
    }

    @Test
    fun `failure message never contains the key that was sent`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            500,
            errorJson("upstream rejected fake-gemini-key-1 badly"),
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertFalse(e.message!!.contains("fake-gemini-key-1"))
        assertFalse(e.lastError!!.message!!.contains("fake-gemini-key-1"))
    }

    @Test
    fun `cancellation records no failure and tries no fallback`() {
        val only = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(only, geminiKey(2))),
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        harness.transport.enqueue(200, sseReply("never seen")) {
            started.countDown()
            release.await(30, TimeUnit.SECONDS)
        }

        runBlocking {
            val deferred = async(Dispatchers.Default) {
                harness.router.chat(
                    task = TaskClass.CHEAP,
                    messages = listOf(ChatMessage.user("hi")),
                    allowKeyless = false,
                )
            }
            assertTrue(started.await(30, TimeUnit.SECONDS))
            deferred.cancel()
            release.countDown()
            assertThrows(CancellationException::class.java) {
                runBlocking { deferred.await() }
            }
        }

        assertEquals(1, harness.transport.requests.size)
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
        assertFalse(harness.cooldowns.entry(only.id).disabled)
    }
}

// ------------------------------------------------------------ keyless lanes

class RouterKeylessTest {

    @Test
    fun `no own keys uses a keyless lane with no credential and labels training`() {
        val harness = Harness()
        harness.transport.enqueue(200, sseReply("free answer"))

        val result = harness.chat(allowKeyless = true)

        // Server free lanes first (site order), Kilo demoted.
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertNull(result.keyId)
        assertTrue(result.usedKeylessLane)
        // free:zai is a clean lane: per-lane verdict, no
        // trains label (caution lanes still label — see
        // SiteFreeAuthFixTest / served-lane tests).
        assertFalse(result.trainsOnPrompts)
        assertNull(harness.transport.requests.single().authorization)
    }

    @Test
    fun `own keys are preferred by default, free lanes first when asked`() {
        val keys = mapOf(Providers.GEMINI.id to listOf(geminiKey(1)))

        val ownFirst = Harness(keys)
        ownFirst.transport.enqueue(200, sseReply("own"))
        val ownResult = ownFirst.chat(allowKeyless = true)
        assertEquals(Providers.GEMINI.id, ownResult.providerId)
        assertFalse(ownResult.usedKeylessLane)
        assertEquals(1, ownFirst.transport.requests.size)

        val freeFirst = Harness(keys)
        freeFirst.transport.enqueue(200, sseReply("free"))
        val freeResult = freeFirst.chat(allowKeyless = true, preferFree = true)
        assertEquals(Providers.SITE_FREE.id, freeResult.providerId)
        assertEquals("free:zai", freeResult.model)
        assertTrue(freeResult.usedKeylessLane)
        assertEquals(1, freeFirst.transport.requests.size)
        assertNull(freeFirst.transport.requests.single().authorization)
    }

    @Test
    fun `exhausted own keys fall through to a keyless lane`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(401, errorJson("invalid api key"))
        harness.transport.enqueue(200, sseReply("free fallback"))

        val result = harness.chat(allowKeyless = true)

        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(2, result.attempts)
        assertTrue(result.usedKeylessLane)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `keyless auth and server failures park the lane, not a key`() {
        // Kilo parking under test: park the server lanes first
        // (they now lead the free chain), so a tool turn isolates
        // local Kilo as the only native-tool keyless lane left.
        val tools = listOf(ToolDef("browse_navigate", "browse"))
        val cases = listOf(
            401 to ("lane:kilo" to 15 * MINUTE),
            403 to ("lane:kilo" to 15 * MINUTE),
            // M2: 402 parks the provider, not the lane entry.
            402 to ("provider:kilo" to HOUR),
        )
        for ((status, park) in cases) {
            val harness = Harness()
            parkSiteFree(harness)
            harness.transport.enqueue(status, errorJson("lane down"))
            val e = assertThrows(NoProviderAvailableException::class.java) {
                harness.chat(tools = tools, allowKeyless = true)
            }
            assertEquals("status $status", 1, e.attempts)
            assertEquals("status $status", 1, harness.transport.requests.size)
            assertEquals(
                "status $status",
                NOW + park.second,
                harness.cooldowns.entry(park.first).cooldownUntilMs,
            )
            assertFalse(harness.cooldowns.entry("lane:kilo").disabled)
        }

        // Pass-5 M4: a lane 5xx parks the model 30 s (not the lane
        // entry), and the lane's other model is NOT sent this turn —
        // a gateway fault is lane-shaped.
        val serverError = Harness()
        parkSiteFree(serverError)
        serverError.transport.enqueue(500, errorJson("lane down"))
        val e500 = assertThrows(NoProviderAvailableException::class.java) {
            serverError.chat(tools = tools, allowKeyless = true)
        }
        assertEquals(1, e500.attempts)
        assertEquals(1, serverError.transport.requests.size)
        assertEquals(
            NOW + 30_000L,
            serverError.cooldowns
                .entry("model:kilo:kilo-auto/free").cooldownUntilMs,
        )
        assertFalse(serverError.cooldowns.isParked("lane:kilo", NOW))
    }

    @Test
    fun `keyless 429 park is clamped between five and sixty minutes`() {
        // Kilo's lane park under test; server lanes parked first.
        val tools = listOf(ToolDef("browse_navigate", "browse"))

        val tooShort = Harness()
        parkSiteFree(tooShort)
        tooShort.transport.enqueue(
            429,
            errorJson("slow down"),
            headers = mapOf("Retry-After" to "10"),
        )
        assertThrows(NoProviderAvailableException::class.java) {
            tooShort.chat(tools = tools, allowKeyless = true)
        }
        assertEquals(
            NOW + 5 * MINUTE,
            tooShort.cooldowns
                .entry("lane:kilo").cooldownUntilMs,
        )

        val tooLong = Harness()
        parkSiteFree(tooLong)
        tooLong.transport.enqueue(
            429,
            errorJson("slow down"),
            headers = mapOf("Retry-After" to "7200"),
        )
        assertThrows(NoProviderAvailableException::class.java) {
            tooLong.chat(tools = tools, allowKeyless = true)
        }
        assertEquals(
            NOW + HOUR,
            tooLong.cooldowns
                .entry("lane:kilo").cooldownUntilMs,
        )
    }

    @Test
    fun `parked lane is skipped for its other models too`() {
        val harness = Harness()
        parkSiteFree(harness)
        harness.cooldowns.entry("lane:kilo").cooldownUntilMs = NOW + MINUTE
        // Server lanes and Kilo parked: next chat lane is
        // UncloseAI, which needs model discovery first.
        harness.transport.enqueue(200, """{"data":[{"id":"hermes-x"}]}""")
        harness.transport.enqueue(200, sseReply("unclose answer"))

        val result = harness.chat(allowKeyless = true)

        assertEquals(Providers.UNCLOSEAI.id, result.providerId)
        assertEquals("hermes-x", result.model)
        // Discovery fetch + chat send (L12).
        assertEquals(2, result.attempts)
        assertEquals(2, harness.transport.requests.size)
        assertEquals("GET", harness.transport.requests[0].method)
        assertTrue(harness.transport.requests[0].url.endsWith("/v1/models"))
        assertNull(harness.transport.requests[0].authorization)
        assertTrue(harness.transport.requests[1].body.contains("hermes-x"))
    }

    @Test
    fun `discovery prefers a free-marked model and caches for an hour`() {
        val harness = Harness()
        val explicit = ModelRef(Providers.UNCLOSEAI.id, "", supportsTools = false)
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"plain-model"},{"id":"free-model:free"}]}""",
        )
        harness.transport.enqueue(200, sseReply("one"))
        harness.transport.enqueue(200, sseReply("two"))
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"rotated-model"}]}""",
        )
        harness.transport.enqueue(200, sseReply("three"))

        val first = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals("free-model:free", first.model)
        assertEquals(2, harness.transport.requests.size)

        // Within the cache hour: no second discovery request.
        harness.now = NOW + 30 * MINUTE
        val second = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals("free-model:free", second.model)
        assertEquals(3, harness.transport.requests.size)
        assertEquals("POST", harness.transport.requests[2].method)

        // After it: discovery runs again and picks up the rotated model.
        harness.now = NOW + 61 * MINUTE
        val third = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals("rotated-model", third.model)
        assertEquals(5, harness.transport.requests.size)
        assertEquals("GET", harness.transport.requests[3].method)
    }

    @Test
    fun `discovery failure parks the lane briefly and falls back`() {
        val harness = Harness()
        val explicit = ModelRef(Providers.UNCLOSEAI.id, "", supportsTools = false)
        harness.transport.enqueue(500, errorJson("no catalog"))
        harness.transport.enqueue(200, sseReply("server free fallback"))
        harness.transport.enqueue(200, """{"data":[{"id":"hermes-x"}]}""")
        harness.transport.enqueue(200, sseReply("unclose again"))

        val result = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        // Failed discovery fetch + fallback send (L12).
        assertEquals(2, result.attempts)
        assertEquals(
            NOW + 30_000L,
            harness.cooldowns.entry("lane:uncloseai").cooldownUntilMs,
        )

        // Pass-3 M8: a transient 5xx discovery failure is cached
        // only for the 30 s park, so at +1 min discovery retries
        // and the lane serves again.
        harness.now = NOW + MINUTE
        val second = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals(Providers.UNCLOSEAI.id, second.providerId)
        assertEquals(
            2,
            harness.transport.requests.count { it.method == "GET" },
        )
    }

    @Test
    fun `ai horde discovery and chat carry only the public anon key`() {
        val harness = Harness()
        harness.transport.enqueue(200, """{"data":[{"id":"horde-model"}]}""")
        harness.transport.enqueue(200, sseReply("horde answer"))

        val result = harness.chat(
            explicit = ModelRef(Providers.AI_HORDE.id, "", supportsTools = false),
            allowKeyless = true,
        )

        assertEquals(Providers.AI_HORDE.id, result.providerId)
        assertEquals("horde-model", result.model)
        assertTrue(result.usedKeylessLane)
        assertNull(result.keyId)
        assertEquals(
            listOf("Bearer 0000000000", "Bearer 0000000000"),
            harness.transport.requests.map { it.authorization },
        )
    }
}

// ------------------------------------------------------- pass-2 audit fixes

class RouterPass2Test {

    @Test
    fun `gemini per-minute 429 with quotaId parks seconds not to midnight`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        // Realistic Gemini shape (H1): same message phrase as daily,
        // distinguished only by details[].violations[].quotaId.
        harness.transport.enqueue(
            429,
            """{"error":{"code":429,"message":"Quota exceeded for metric: """ +
                """generativelanguage.googleapis.com/generate_content_free_tier_requests, """ +
                """limit: 15, model: gemini-3.5-flash-lite","status":"RESOURCE_EXHAUSTED",""" +
                """"details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure",""" +
                """"violations":[{"quotaMetric":"generativelanguage.googleapis.com/""" +
                """generate_content_free_tier_requests","quotaId":""" +
                """"GenerateRequestsPerMinutePerProjectPerModel-FreeTier"}]},""" +
                """{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"90s"}]}}""",
        )
        harness.transport.enqueue(200, sseReply("other key"))
        harness.chat()
        // retryDelay 90s wins over the 65s floor (L2); not midnight.
        assertEquals(
            NOW + 90_000L,
            harness.cooldowns.entry(
                "quota:${first.id}:gemini:gemini-3.5-flash-lite",
            ).cooldownUntilMs,
        )
    }

    @Test
    fun `daily quota on one model leaves same key usable for other models`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(
            429,
            errorJson("quota exceeded: requests per day"),
        )
        harness.transport.enqueue(200, sseReply("flash answer"))
        // CODING tries Hydrogen first; its daily quota is gone, but
        // the same key's Flash quota is untouched (H2).
        val result = harness.chat(task = TaskClass.CODING)
        assertEquals("gemini-3.8-flash", result.model)
        assertEquals(only.id, result.keyId)
        assertEquals(2, result.attempts)
    }

    @Test
    fun `offline turn parks nothing and next turn works immediately`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueueFailure(IOException("no network"))
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        // M1: one transport failure skips the provider this turn
        // instead of walking every model parking the key.
        assertEquals(1, e.attempts)
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
        harness.transport.enqueue(200, sseReply("back online"))
        assertEquals("back online", harness.chat().result.content)
    }

    @Test
    fun `three consecutive transport failures abort the chain`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
                Providers.OPENROUTER.id to
                    listOf(key(Providers.OPENROUTER.id, "fake-openrouter-key-1")),
            ),
        )
        repeat(3) { harness.transport.enqueueFailure(IOException("offline")) }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertEquals(3, e.attempts)
        assertEquals(3, harness.transport.requests.size)
    }

    @Test
    fun `discovery advances past a parked catalog model`() {
        val harness = Harness()
        val explicit = ModelRef(Providers.UNCLOSEAI.id, "", supportsTools = false)
        harness.cooldowns
            .entry("model:uncloseai:dead-model").cooldownUntilMs = NOW + HOUR
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"dead-model"},{"id":"alive-model"}]}""",
        )
        harness.transport.enqueue(200, sseReply("alive"))
        harness.transport.enqueue(200, sseReply("alive again"))
        // M6: cached catalog's first entry is parked; pick the next
        // instead of skipping the lane for the cache hour.
        assertEquals(
            "alive-model",
            harness.chat(explicit = explicit, allowKeyless = true).model,
        )
        assertEquals(
            "alive-model",
            harness.chat(explicit = explicit, allowKeyless = true).model,
        )
        assertEquals(
            1,
            harness.transport.requests.count { it.method == "GET" },
        )
    }

    @Test
    fun `discovery 401 parks the lane for fifteen minutes`() {
        val harness = Harness()
        val explicit = ModelRef(Providers.UNCLOSEAI.id, "", supportsTools = false)
        harness.transport.enqueue(401, errorJson("unauthorized"))
        harness.transport.enqueue(200, sseReply("server free fallback"))
        val result = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(
            NOW + 15 * MINUTE,
            harness.cooldowns.entry("lane:uncloseai").cooldownUntilMs,
        )
    }

    @Test
    fun `explicit model cannot bypass keyless gate or free-only rule`() {
        // M8: keyless explicit with allowKeyless=false is dropped.
        val keyless = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        keyless.transport.enqueue(200, sseReply("own key"))
        val r1 = keyless.chat(
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
            allowKeyless = false,
        )
        assertEquals(Providers.GEMINI.id, r1.providerId)
        assertTrue(
            keyless.transport.requests.none { it.url.contains("kilo.ai") },
        )

        // Paid OpenRouter explicit is dropped, free chain serves.
        val paid = Harness(
            mapOf(
                Providers.OPENROUTER.id to
                    listOf(key(Providers.OPENROUTER.id, "fake-openrouter-key-1")),
            ),
        )
        paid.transport.enqueue(200, sseReply("free model"))
        val r2 = paid.chat(
            explicit = ModelRef(Providers.OPENROUTER.id, "openai/gpt-5"),
            allowKeyless = false,
        )
        assertTrue(r2.model.endsWith(":free") || r2.model == "openrouter/free")
        assertTrue(
            paid.transport.requests.none { it.body.contains("openai/gpt-5\"") },
        )

        // Paid Gemini explicit is dropped too.
        val paidGemini = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        paidGemini.transport.enqueue(200, sseReply("flash"))
        val r3 = paidGemini.chat(
            explicit = ModelRef(Providers.GEMINI.id, "gemini-3.1-pro-preview"),
            allowKeyless = false,
        )
        assertEquals("gemini-3.5-flash-lite", r3.model)
    }

    @Test
    fun `invalid-key 400 disables the key and tries next key same model`() {
        val bad = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(bad, geminiKey(2))),
        )
        harness.transport.enqueue(
            400,
            """{"error":{"code":400,"message":"API key not valid. """ +
                """Please pass a valid API key.","status":"INVALID_ARGUMENT",""" +
                """"details":[{"reason":"API_KEY_INVALID"}]}}""",
        )
        harness.transport.enqueue(200, sseReply("good key"))
        val result = harness.chat()
        // M9: same model, next key; bad key disabled like a 401.
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertTrue(harness.cooldowns.entry(bad.id).disabled)
    }

    @Test
    fun `content parts and bare JSON bodies are not dropped`() {
        val parts = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        parts.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":[{"type":"text","text":"par"},{"type":"text","text":"ts"}]}}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        assertEquals("parts", parts.chat().result.content)

        val bare = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        bare.transport.enqueue(
            200,
            """{"choices":[{"message":{"content":"bare json reply"},"finish_reason":"stop"}]}""",
        )
        assertEquals("bare json reply", bare.chat().result.content)
    }

    @Test
    fun `pollinations pacing skips a second immediate send`() {
        val harness = Harness()
        val explicit = ModelRef(
            Providers.POLLINATIONS.id,
            "openai-fast",
            supportsTools = false,
        )
        harness.transport.enqueue(200, sseReply("pollinations"))
        harness.transport.enqueue(200, sseReply("server free"))
        assertEquals(
            Providers.POLLINATIONS.id,
            harness.chat(explicit = explicit, allowKeyless = true).providerId,
        )
        // M12: 1 req/45s/IP — the immediate second send is paced out
        // and the turn falls to the next lane (server free first)
        // instead of eating a 429.
        assertEquals(
            Providers.SITE_FREE.id,
            harness.chat(explicit = explicit, allowKeyless = true).providerId,
        )
        harness.now = NOW + 46_000L
        harness.transport.enqueue(200, sseReply("pollinations again"))
        assertEquals(
            Providers.POLLINATIONS.id,
            harness.chat(explicit = explicit, allowKeyless = true).providerId,
        )
    }

    @Test
    fun `generic credential echoes are scrubbed from errors`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            500,
            """{"error":{"message":"upstream said \"x-api-key\": \"sekritvalue123\" and api_key=anothersekrit99"}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 1)
        }
        assertFalse(e.message!!.contains("sekritvalue123"))
        assertFalse(e.message!!.contains("anothersekrit99"))
    }

    @Test
    fun `health-skipped lane is retried when nothing else serves`() {
        HealthGate.update(
            HealthSnapshot(
                entries = listOf(
                    HealthEntry(
                        id = HealthEntry.laneId(Providers.KILO.id),
                        kind = HealthKind.LANE,
                        providerId = Providers.KILO.id,
                        providerName = "Kilo",
                        maskedLabel = "Kilo",
                        skipUntilMs = NOW + HOUR,
                    ),
                ),
            ),
        )
        try {
            // Tool turn with the server lanes parked: Kilo is the
            // only native-tool keyless lane left. Fail-open second
            // pass must still try it despite the health skip.
            val harness = Harness()
            parkSiteFree(harness)
            harness.transport.enqueue(200, sseReply("kilo anyway"))
            val result = harness.chat(
                tools = listOf(ToolDef("browse_navigate", "browse")),
                allowKeyless = true,
            )
            assertEquals(Providers.KILO.id, result.providerId)
            assertEquals("kilo anyway", result.result.content)
        } finally {
            HealthGate.update(HealthSnapshot())
        }
    }

    @Test
    fun `reasoning emitted then failure recovers on next candidate`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"reasoning_content":"thinking..."}}]}""" +
                "\n\n" +
                """data: {"error":{"code":500,"message":"boom"}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("recovered"))
        val reasoning = mutableListOf<String>()
        val result = harness.chat(
            onReasoningDelta = { reasoning.add(it) },
        )
        assertEquals("recovered", result.result.content)
        assertEquals(listOf("thinking..."), reasoning)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `retry-after http-date form is honoured`() {
        val first = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
        )
        harness.transport.enqueue(
            429,
            errorJson("slow down"),
            headers = mapOf(
                "Date" to "Thu, 15 Jan 2026 12:00:00 GMT",
                "Retry-After" to "Thu, 15 Jan 2026 12:02:00 GMT",
            ),
        )
        harness.transport.enqueue(200, sseReply("ok"))
        harness.chat()
        assertEquals(
            NOW + 120_000L,
            harness.cooldowns.entry(
                "quota:${first.id}:gemini:gemini-3.5-flash-lite",
            ).cooldownUntilMs,
        )
    }

    @Test
    fun `local deadline parks nothing`() {
        lateinit var harness: Harness
        val only = geminiKey(1)
        harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(200, sseReply("too late")) {
            harness.now = NOW + 2_000L
            // Outlast the 1s real-time poll slice by a wide margin.
            Thread.sleep(3_500)
        }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(deadlineMs = 1_000L)
        }
        assertEquals(1, e.attempts)
        assertTrue(e.lastError!!.isLocalDeadline)
        assertFalse(harness.cooldowns.isParked(only.id, harness.now))
    }

    @Test
    fun `keys are snapshotted once per provider per turn`() {
        var keysForCalls = 0
        val transport = FakeTransport()
        val router = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = object : KeySource {
                override fun keysFor(providerId: String): List<KeyEntry> {
                    keysForCalls++
                    return if (providerId == Providers.GEMINI.id) {
                        listOf(geminiKey(1))
                    } else {
                        emptyList()
                    }
                }
            },
            clientFor = { provider ->
                OpenAiCompatClient(provider, transport.client, transport.client)
            },
            clock = { NOW },
        )
        transport.enqueue(500, errorJson("boom"))
        transport.enqueue(200, sseReply("second model"))
        val result = runBlocking {
            router.chat(
                task = TaskClass.CHEAP,
                messages = listOf(ChatMessage.user("hi")),
                allowKeyless = false,
            )
        }
        assertEquals("second model", result.result.content)
        // hasKeys (default = keysFor) once per own-key provider (3)
        // + one snapshot for the provider actually tried. Not per
        // chain entry / per candidate (M7).
        assertTrue("keysForCalls=$keysForCalls", keysForCalls <= 4)
    }

    @Test
    fun `usage numbers are clamped`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"hi"}}],"usage":{"prompt_tokens":9999999999999,"completion_tokens":-5,"total_tokens":10}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val usage = harness.chat().result.usage!!
        assertEquals(Int.MAX_VALUE, usage.promptTokens)
        assertEquals(0, usage.completionTokens)
        assertEquals(10, usage.totalTokens)
    }

    @Test
    fun `structured tool args merge and index-less repeat call splits`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"write_file","arguments":{"path":"a.txt"}}}]}}]}""" +
                "\n\n" +
                """data: {"choices":[{"delta":{"tool_calls":[{"function":{"arguments":{"content":"x"}}}]}}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val result = harness.chat(tools = listOf(ToolDef("write_file", "write")))
        assertEquals(1, result.result.toolCalls.size)
        val args = result.result.toolCalls.single().argumentsJson
        assertTrue(args.contains("\"path\":\"a.txt\""))
        assertTrue(args.contains("\"content\":\"x\""))
    }
}

class RouterPass2ClientTest {

    @Test
    fun `stream delivers invalid tool schema via onError not a throw`() {
        val transport = FakeTransport()
        val client = OpenAiCompatClient(
            Providers.GEMINI,
            transport.client,
            transport.client,
        )
        val latch = CountDownLatch(1)
        var errorHolder: ApiException? = null
        // M15: must not throw synchronously.
        client.stream(
            ChatRequest(
                model = "gemini-3.5-flash-lite",
                messages = listOf(ChatMessage.user("hi")),
                tools = listOf(ToolDef("bad", "bad", parametersJson = "{not json")),
            ),
            apiKey = "fake-gemini-key-1",
            callback = object : StreamCallback {
                override fun onError(error: ApiException) {
                    this@RouterPass2ClientTest.let { }
                    errorHolder = error
                    latch.countDown()
                }
            },
        )
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        assertEquals(400, errorHolder!!.httpStatus)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `keyless lane never receives a caller supplied key`() {
        val transport = FakeTransport()
        transport.enqueue(200, sseReply("free"))
        val client = OpenAiCompatClient(
            Providers.KILO,
            transport.client,
            transport.client,
        )
        runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "kilo-auto/free",
                    messages = listOf(ChatMessage.user("hi")),
                ),
                apiKey = "fake-user-key-must-not-leak",
            )
        }
        assertNull(transport.requests.single().authorization)
    }

    @Test
    fun `gemini thought signature is captured and echoed verbatim`() {
        // Gemini 3+ rejects the round after a tool call when
        // extra_content.google.thought_signature is not echoed.
        val transport = FakeTransport()
        transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",""" +
                """"type":"function","function":{"name":"read_skill",""" +
                """"arguments":"{\"name\":\"frontend-design\"}"},""" +
                """"extra_content":{"google":{"thought_signature":"sig-abc123"}}}]},""" +
                """"finish_reason":"tool_calls"}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        transport.enqueue(200, sseReply("done"))
        val client = OpenAiCompatClient(
            Providers.GEMINI,
            transport.client,
            transport.client,
        )
        val first = runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "gemini-3.5-flash-lite",
                    messages = listOf(ChatMessage.user("build")),
                    tools = listOf(ToolDef("read_skill", "skill")),
                ),
                apiKey = "fake-gemini-key-1",
            )
        }
        val call = first.toolCalls.single()
        assertEquals("read_skill", call.name)
        assertTrue(
            call.extraContentJson!!.contains("thought_signature"),
        )
        assertTrue(call.extraContentJson!!.contains("sig-abc123"))
        runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "gemini-3.5-flash-lite",
                    messages = listOf(
                        ChatMessage.user("build"),
                        ChatMessage.assistant(null, listOf(call)),
                        ChatMessage.toolResult(call.id, "skill body"),
                    ),
                    tools = listOf(ToolDef("read_skill", "skill")),
                ),
                apiKey = "fake-gemini-key-1",
            )
        }
        val secondBody = transport.requests[1].body
        assertTrue(secondBody.contains("extra_content"))
        assertTrue(secondBody.contains("sig-abc123"))
    }

    @Test
    fun `unsigned history gets sentinel on first gemini call only`() {
        // History produced by another lane (no thought_signature)
        // replayed to Gemini 400ed the whole request. The bypass
        // sentinel rides the first call only; parallel siblings
        // stay unsigned, and non-Gemini lanes never see it.
        val unsigned = listOf(
            ToolCall("call_1", "list_files", "{}"),
            ToolCall("call_2", "read_file", "{\"path\":\"a.txt\"}"),
        )
        fun bodyFor(provider: com.farid.websitebuilder.net.ProviderConfig): String {
            val transport = FakeTransport()
            transport.enqueue(200, sseReply("done"))
            val client = OpenAiCompatClient(
                provider, transport.client, transport.client,
            )
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = "m",
                        messages = listOf(
                            ChatMessage.user("build"),
                            ChatMessage.assistant(null, unsigned),
                            ChatMessage.toolResult("call_1", "files"),
                            ChatMessage.toolResult("call_2", "body"),
                        ),
                        tools = listOf(ToolDef("list_files", "list")),
                    ),
                    apiKey = "test-key",
                )
            }
            return transport.requests.single().body
        }
        val geminiBody = bodyFor(Providers.GEMINI)
        assertEquals(
            1,
            geminiBody.split("skip_thought_signature_validator")
                .size - 1,
        )
        assertTrue(
            geminiBody.indexOf("skip_thought_signature_validator") <
                geminiBody.indexOf("call_2"),
        )
        assertFalse(
            bodyFor(Providers.GROQ)
                .contains("skip_thought_signature_validator"),
        )
        // A real signature anywhere in the message: no sentinel.
        val signed = listOf(
            ToolCall(
                "call_1", "list_files", "{}",
                extraContentJson =
                    "{\"google\":{\"thought_signature\":\"sig-real\"}}",
            ),
            ToolCall("call_2", "read_file", "{}"),
        )
        val transport = FakeTransport()
        transport.enqueue(200, sseReply("done"))
        val client = OpenAiCompatClient(
            Providers.GEMINI, transport.client, transport.client,
        )
        runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "m",
                    messages = listOf(
                        ChatMessage.user("build"),
                        ChatMessage.assistant(null, signed),
                        ChatMessage.toolResult("call_1", "files"),
                        ChatMessage.toolResult("call_2", "body"),
                    ),
                    tools = listOf(ToolDef("list_files", "list")),
                ),
                apiKey = "test-key",
            )
        }
        val signedBody = transport.requests.single().body
        assertTrue(signedBody.contains("sig-real"))
        assertFalse(
            signedBody.contains("skip_thought_signature_validator"),
        )
        // Signed sibling only: validator needs the FIRST part
        // signed, so the sentinel still rides call_1.
        // Top-level signature: folded into google.*, no sentinel.
        fun geminiBody(calls: List<ToolCall>): String {
            val t = FakeTransport()
            t.enqueue(200, sseReply("done"))
            val c = OpenAiCompatClient(
                Providers.GEMINI, t.client, t.client,
            )
            runBlocking {
                c.streamSuspend(
                    ChatRequest(
                        model = "m",
                        messages = listOf(
                            ChatMessage.user("build"),
                            ChatMessage.assistant(null, calls),
                            ChatMessage.toolResult("call_1", "files"),
                            ChatMessage.toolResult("call_2", "body"),
                        ),
                        tools = listOf(ToolDef("list_files", "list")),
                    ),
                    apiKey = "test-key",
                )
            }
            return t.requests.single().body
        }
        val siblingSigned = geminiBody(
            listOf(
                ToolCall("call_1", "list_files", "{}"),
                ToolCall(
                    "call_2", "read_file", "{}",
                    extraContentJson =
                        "{\"google\":{\"thought_signature\":\"sig-2\"}}",
                ),
            ),
        )
        assertTrue(
            siblingSigned.contains("skip_thought_signature_validator"),
        )
        assertTrue(siblingSigned.contains("sig-2"))
        val topLevel = geminiBody(
            listOf(
                ToolCall(
                    "call_1", "list_files", "{}",
                    extraContentJson =
                        "{\"thought_signature\":\"sig-top\"}",
                ),
                ToolCall("call_2", "read_file", "{}"),
            ),
        )
        assertTrue(topLevel.contains("sig-top"))
        assertTrue(topLevel.contains("\"google\""))
        assertFalse(
            topLevel.contains("skip_thought_signature_validator"),
        )
    }

    @Test
    fun `non-finite temperature and unknown effort are not sent`() {
        val transport = FakeTransport()
        transport.enqueue(200, sseReply("ok"))
        val client = OpenAiCompatClient(
            Providers.GEMINI,
            transport.client,
            transport.client,
        )
        runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "gemini-3.5-flash-lite",
                    messages = listOf(ChatMessage.user("hi")),
                    temperature = Double.NaN,
                    reasoningEffort = "turbo",
                    toolChoice = "sometimes",
                    tools = listOf(ToolDef("write_file", "write")),
                ),
                apiKey = "fake-gemini-key-1",
            )
        }
        val body = transport.requests.single().body
        assertFalse(body.contains("NaN"))
        assertFalse(body.contains("temperature"))
        assertFalse(body.contains("reasoning_effort"))
        assertTrue(body.contains("\"tool_choice\":\"auto\""))
    }

    @Test
    fun `http clients share dispatcher and never silently resend`() {
        assertFalse(Http.streaming.retryOnConnectionFailure)
        assertFalse(Http.standard.retryOnConnectionFailure)
        assertTrue(Http.streaming.dispatcher === Http.standard.dispatcher)
        assertTrue(
            Http.streaming.connectionPool === Http.standard.connectionPool,
        )
        assertEquals(200_000, Http.streaming.readTimeoutMillis)
    }

    @Test
    fun `isAllowedUrl rejects embedded credentials, allows localhost dot`() {
        assertFalse(Http.isAllowedUrl("https://user:pass@example.com/v1"))
        assertFalse(Http.isAllowedUrl("http://example.com/v1"))
        assertTrue(Http.isAllowedUrl("https://example.com/v1"))
        assertTrue(Http.isAllowedUrl("http://localhost.:3000/v1"))
        assertTrue(Http.isAllowedUrl("http://127.0.0.1:3000/v1"))
        assertFalse(Http.isAllowedUrl("http://127.0.0.1.evil.com/v1"))
    }

    @Test
    fun `cooldown restore clamps and prune evicts idle entries`() {
        val store = CooldownStore()
        store.restore(
            mapOf(
                "k" to mapOf(
                    "disabled" to false,
                    "cooldownUntilMs" to Long.MAX_VALUE,
                    "usesToday" to -50,
                    "dayBucket" to "2026-01-15",
                    "lastUsedMs" to Long.MAX_VALUE,
                ),
            ),
        )
        val entry = store.entry("k")
        assertTrue(entry.cooldownUntilMs < Long.MAX_VALUE)
        assertEquals(0, entry.usesToday)
        assertTrue(entry.lastUsedMs <= System.currentTimeMillis())

        val pruned = CooldownStore()
        pruned.entry("old").lastUsedMs = NOW - 25 * HOUR
        pruned.entry("recent").lastUsedMs = NOW - MINUTE
        pruned.entry("preset-budget").usesToday = 500
        pruned.entry("disabled-old").apply {
            disabled = true
            lastUsedMs = NOW - 25 * HOUR
        }
        pruned.prune(NOW)
        val snapshot = pruned.snapshot()
        assertFalse(snapshot.containsKey("old"))
        assertTrue(snapshot.containsKey("recent"))
        assertTrue(snapshot.containsKey("disabled-old"))
        assertTrue(snapshot.containsKey("preset-budget"))
    }
}

// ------------------------------------------------------- pass-3 audit fixes

class RouterPass3Test {

    @Test
    fun `reasoning-only reply falls back when reasoning is not shown`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"reasoning_content":"thinking only"},"finish_reason":"length"}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("real answer"))
        // No onReasoningDelta: reasoning is invisible (H2).
        val result = harness.chat()
        assertEquals("real answer", result.result.content)
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(2, result.attempts)
    }

    @Test
    fun `reasoning then mid-stream error falls back when not shown`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"reasoning_content":"thinking..."}}]}""" +
                "\n\n" +
                """data: {"error":{"code":500,"message":"boom"}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        harness.transport.enqueue(200, sseReply("recovered"))
        assertEquals("recovered", harness.chat().result.content)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `groq per-minute 429 and 403 park the provider not keys`() {
        for (status in listOf(429, 403)) {
            val groq = key(Providers.GROQ.id, "fake-groq-key-1")
            val harness = Harness(
                mapOf(
                    Providers.GEMINI.id to listOf(geminiKey(1)),
                    Providers.GROQ.id to listOf(groq, key(Providers.GROQ.id, "fake-groq-key-2")),
                ),
            )
            harness.transport.enqueue(status, errorJson("slow down"))
            harness.transport.enqueue(200, sseReply("gemini answer"))
            val result = harness.chat(
                explicit = ModelRef(Providers.GROQ.id, "openai/gpt-oss-20b"),
            )
            assertEquals("status $status", Providers.GEMINI.id, result.providerId)
            assertEquals("status $status", 2, harness.transport.requests.size)
            assertTrue(
                "status $status",
                harness.cooldowns.isParked("provider:groq", NOW),
            )
            assertFalse(
                "status $status",
                harness.cooldowns.isParked(groq.id, NOW),
            )
        }
    }

    @Test
    fun `kilo hourly cap paces the lane out`() {
        val harness = Harness()
        // Server lanes parked first: Kilo's pacing is under test.
        parkSiteFree(harness)
        val lane = harness.cooldowns.entry("lane:kilo")
        repeat(200) { lane.recentUsesMs.addLast(NOW - it * 1_000L) }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(
                // Browsing tool keeps Kilo eligible, so the hourly
                // pacing cap — not the private-tool trains gate —
                // is what blocks the lane here.
                tools = listOf(ToolDef("browse_navigate", "browse")),
                allowKeyless = true,
            )
        }
        assertEquals(0, e.attempts)
        assertTrue(harness.transport.requests.isEmpty())
    }

    @Test
    fun `keyless bare retry counts against lane pacing`() {
        val harness = Harness()
        // Server lanes parked first: Kilo's pacing is under test.
        parkSiteFree(harness)
        harness.transport.enqueue(400, errorJson("tools are not supported here"))
        harness.transport.enqueue(200, sseReply("bare kilo"))
        val result = harness.chat(
            // Browsing tool: a private tool would gate Kilo out
            // before the bare retry this test exercises.
            tools = listOf(ToolDef("browse_navigate", "browse")),
            allowKeyless = true,
        )
        assertTrue(result.toolsDropped)
        assertEquals(Providers.KILO.id, result.providerId)
        assertEquals(2, harness.cooldowns.entry("lane:kilo").usesToday)
        assertEquals(2, harness.cooldowns.entry("lane:kilo").recentUsesMs.size)
    }

    @Test
    fun `local request build failure aborts and parks nothing`() {
        val only = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(only, geminiKey(2))),
        )
        val e = assertThrows(ApiException::class.java) {
            harness.chat(
                tools = listOf(ToolDef("bad", "bad", parametersJson = "{not json")),
            )
        }
        assertTrue(e.isLocalRequest)
        assertTrue(harness.transport.requests.isEmpty())
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
        assertEquals(0, harness.cooldowns.entry(only.id).usesToday)
    }

    @Test
    fun `discovery embedding-only catalog falls back`() {
        val harness = Harness()
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"text-embedding-3-small"}]}""",
        )
        harness.transport.enqueue(200, sseReply("server free fallback"))
        val result = harness.chat(
            explicit = ModelRef(Providers.UNCLOSEAI.id, "", supportsTools = false),
            allowKeyless = true,
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
    }

    @Test
    fun `free model gate rejects groq paid and gemini image ids`() {
        assertFalse(Providers.isFreeModel(Providers.GROQ.id, "openai/gpt-5"))
        assertTrue(Providers.isFreeModel(Providers.GROQ.id, "openai/gpt-oss-20b"))
        assertFalse(
            Providers.isFreeModel(Providers.GEMINI.id, "gemini-2.5-flash-image"),
        )
        assertFalse(
            Providers.isFreeModel(Providers.GEMINI.id, "gemini-embedding-001"),
        )
        assertTrue(
            Providers.isFreeModel(Providers.GEMINI.id, "gemini-3.5-flash-lite"),
        )
    }

    @Test
    fun `quota markers and basic auth echoes are scrubbed`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            429,
            """{"error":{"message":"authorization: Basic dXNlcjpwYXNzd29yZA== quota","details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]},{"violations":[{"quotaId":"Bearer sekritvalue123456"}]}]}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 1)
        }
        assertFalse(e.message!!.contains("dXNlcjpwYXNzd29yZA"))
        assertFalse(e.message!!.contains("sekritvalue123456"))
        assertTrue(e.lastError!!.body.contains("PerDay"))
        assertTrue(e.lastError!!.body.length <= 500)
        assertTrue(e.lastError!!.isDailyQuota)
    }

    @Test
    fun `error metadata without message is not stringified into body`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            500,
            """{"error":{"metadata":{"upstream":"sekritvalue123456"}}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 1)
        }
        assertFalse(e.message!!.contains("sekritvalue123456"))
    }

    @Test
    fun `infinite retry delay does not saturate`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            429,
            """{"error":{"message":"slow down","details":[{"retryDelay":"Infinitys"}]}}""",
        )
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 1)
        }
        val retryAfter = e.lastError!!.retryAfterSeconds
        assertTrue(retryAfter == null || retryAfter <= 7L * 24 * 60 * 60)
    }

    @Test
    fun `ndjson and leading whitespace bare bodies are parsed`() {
        val ndjson = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        ndjson.transport.enqueue(
            200,
            """{"choices":[{"delta":{"content":"a"}}]}""" + "\n" +
                """{"choices":[{"delta":{"content":"b"},"finish_reason":"stop"}]}""" + "\n",
        )
        assertEquals("ab", ndjson.chat().result.content)

        val padded = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        padded.transport.enqueue(
            200,
            " ".repeat(2_000) +
                """{"choices":[{"message":{"content":"padded"},"finish_reason":"stop"}]}""",
        )
        assertEquals("padded", padded.chat().result.content)
    }

    @Test
    fun `structured arg cap counts many small fragments`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        val fragments = buildString {
            repeat(2_000) { i ->
                append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"write_file","arguments":{"k""")
                append(i)
                append("""":"""")
                append("x".repeat(600))
                append("""}}}]}}]}""")
                append("\n\n")
            }
            append("data: [DONE]\n\n")
        }
        harness.transport.enqueue(200, fragments)
        harness.transport.enqueue(200, sseReply("fallback"))
        assertEquals("fallback", harness.chat().result.content)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `caller total deadline is not floored for coding`() {
        lateinit var harness: Harness
        harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(200, sseReply("too late")) {
            harness.now = NOW + 2_000L
            // Outlast the 1s real-time poll slice by a wide margin.
            Thread.sleep(3_500)
        }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(
                task = TaskClass.CODING,
                deadlineMs = null,
                idleDeadlineMs = 180_000L,
                totalDeadlineMs = 1_000L,
            )
        }
        assertEquals(1, e.attempts)
        assertTrue(e.lastError!!.isLocalDeadline)
    }

    @Test
    fun `transport abort needs three distinct providers`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2), geminiKey(3)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
                Providers.OPENROUTER.id to
                    listOf(key(Providers.OPENROUTER.id, "fake-openrouter-key-1")),
            ),
        )
        repeat(3) { harness.transport.enqueueFailure(IOException("offline")) }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(allowKeyless = true)
        }
        // One send per provider; keyless lanes are not reached after
        // three distinct transport failures.
        assertEquals(3, e.attempts)
        assertTrue(
            harness.transport.requests.none {
                it.url.contains("kilo.ai") ||
                    it.url.contains("onrender.com/api/free")
            },
        )
    }

    @Test
    fun `cooldown prune evicts bare entries and snapshot keeps recent uses`() {
        val store = CooldownStore()
        store.entry("bare")
        store.entry("preset").usesToday = 5
        val realNow = System.currentTimeMillis()
        store.entry("used").apply {
            lastUsedMs = realNow
            recentUsesMs.addLast(realNow)
            cooldownSetMs = realNow
        }
        store.prune(NOW)
        val snapshot = store.snapshot()
        assertFalse(snapshot.containsKey("bare"))
        assertTrue(snapshot.containsKey("preset"))
        val restored = CooldownStore()
        restored.restore(snapshot)
        assertEquals(1, restored.entry("used").recentUsesMs.size)
    }

    @Test
    fun `tool and keepalive activity reach streamSuspend callbacks`() {
        val transport = FakeTransport()
        transport.enqueue(
            200,
            ": OPENROUTER PROCESSING\n\n" +
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"write_file","arguments":"{}"}}]}}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val client = OpenAiCompatClient(
            Providers.GEMINI,
            transport.client,
            transport.client,
        )
        var activity = 0
        var toolDeltas = 0
        runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "gemini-3.5-flash-lite",
                    messages = listOf(ChatMessage.user("hi")),
                ),
                apiKey = "fake-gemini-key-1",
                onToolCallDelta = { _, _, _, _ -> toolDeltas++ },
                onActivity = { activity++ },
            )
        }
        assertEquals(1, toolDeltas)
        assertTrue("activity=$activity", activity >= 2)
    }
}

// ------------------------------------------------------------ pass 4

class RouterPass4Test {

    @Test
    fun `reEnableKey clears disabled and quota parks`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(401, errorJson("invalid key"))
        assertThrows(NoProviderAvailableException::class.java) {
            harness.chat()
        }
        assertTrue(harness.cooldowns.isParked(only.id, NOW))
        // A per-model quota park on the same key must clear too (H1).
        harness.cooldowns.entry(
            "quota:${only.id}:gemini:gemini-3.5-flash-lite",
        ).cooldownUntilMs = NOW + HOUR
        harness.router.reEnableKey(only.id)
        assertFalse(harness.cooldowns.isParked(only.id, NOW))
        assertFalse(
            harness.cooldowns.isParked(
                "quota:${only.id}:gemini:gemini-3.5-flash-lite", NOW,
            ),
        )
        harness.transport.enqueue(200, sseReply("back"))
        assertEquals("back", harness.chat().result.content)
    }

    @Test
    fun `snapshot restore hook and json roundtrip without disabled`() {
        val hookSnapshots =
            CopyOnWriteArrayList<Map<String, Map<String, Any>>>()
        val transport = FakeTransport()
        val router = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = KeySource { providerId ->
                if (providerId == Providers.GEMINI.id) {
                    listOf(geminiKey(1))
                } else {
                    emptyList()
                }
            },
            clientFor = { provider ->
                OpenAiCompatClient(provider, transport.client, transport.client)
            },
            clock = { NOW },
            onCooldownsChanged = { hookSnapshots.add(it) },
        )
        transport.enqueue(500, errorJson("boom"))
        transport.enqueue(200, sseReply("ok"))
        runBlocking {
            router.chat(
                task = TaskClass.CHEAP,
                messages = listOf(ChatMessage.user("hi")),
                allowKeyless = false,
            )
        }
        assertTrue("hook fired", hookSnapshots.isNotEmpty())
        val snapshot = router.snapshotCooldowns()
        assertTrue(
            snapshot.containsKey("model:gemini:gemini-3.5-flash-lite"),
        )
        // disabled is KeyPool-owned and never persisted (M4/H1).
        assertTrue(snapshot.values.none { it.containsKey("disabled") })
        val restored = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = KeySource { emptyList() },
            clock = { NOW },
        )
        assertTrue(restored.restoreCooldownsJson(router.snapshotCooldownsJson()))
        assertTrue(
            restored.snapshotCooldowns()
                .containsKey("model:gemini:gemini-3.5-flash-lite"),
        )
        assertFalse(restored.restoreCooldownsJson("{not json"))
    }

    @Test
    fun `idle deadline kill skips other keys on same model`() {
        lateinit var harness: Harness
        harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2)),
            ),
        )
        harness.transport.enqueue(200, sseReply("too late")) {
            harness.now = NOW + 3_000L
            // Outlast the 2s real-time idle slice by a wide margin.
            Thread.sleep(4_500)
        }
        harness.transport.enqueue(200, sseReply("second model"))
        val result = harness.chat(
            deadlineMs = 60_000L,
            idleDeadlineMs = 2_000L,
        )
        assertEquals("second model", result.result.content)
        // One send on the stalled model, then fallback (M1).
        assertEquals(2, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests[1].body
                .contains("gemini-3.1-flash-lite"),
        )
    }

    @Test
    fun `kilo 429 parks lane so second model is not sent`() {
        val harness = Harness()
        // Server lanes parked first: Kilo's park is under test.
        parkSiteFree(harness)
        harness.transport.enqueue(429, errorJson("slow down"))
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(
                // Browsing tool keeps Kilo eligible so its 429 lane
                // park is what stops the second Kilo model.
                tools = listOf(ToolDef("browse_navigate", "browse")),
                allowKeyless = true,
            )
        }
        assertEquals(1, e.attempts)
        assertEquals(1, harness.transport.requests.size)
        assertTrue(harness.cooldowns.isParked("lane:kilo", NOW))
    }

    @Test
    fun `empty discovery catalog is short cached not one hour`() {
        val harness = Harness()
        for (lane in listOf(
            "provider:site-free", "lane:kilo", "lane:pollinations",
        )) {
            harness.cooldowns.entry(lane).cooldownUntilMs = NOW + HOUR
        }
        harness.transport.enqueue(200, """{"data":[]}""")
        harness.transport.enqueue(
            200, """{"data":[{"id":"horde-model"}]}""",
        )
        harness.transport.enqueue(200, sseReply("horde one"))
        assertEquals(
            "horde one",
            harness.chat(allowKeyless = true).result.content,
        )
        harness.now = NOW + 31_000L
        harness.transport.enqueue(200, """{"data":[]}""")
        harness.transport.enqueue(200, sseReply("horde two"))
        assertEquals(
            "horde two",
            harness.chat(allowKeyless = true).result.content,
        )
        val uncloseCalls = harness.transport.requests.count {
            it.url.contains("unturf")
        }
        assertEquals(2, uncloseCalls)
    }

    @Test
    fun `discovery skipped while lane parked and uses unparked key`() {
        val harness = Harness()
        for (lane in listOf(
            "provider:site-free", "lane:kilo", "lane:uncloseai",
            "lane:pollinations", "lane:aihorde",
        )) {
            harness.cooldowns.entry(lane).cooldownUntilMs = NOW + HOUR
        }
        assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(allowKeyless = true)
        }
        assertTrue(harness.transport.requests.isEmpty())

        val dead = geminiKey(1)
        val alive = geminiKey(2)
        val own = Harness(
            mapOf(Providers.GEMINI.id to listOf(dead, alive)),
        )
        own.cooldowns.entry(dead.id).disabled = true
        own.transport.enqueue(
            200, """{"data":[{"id":"gemini-3.5-flash-lite"}]}""",
        )
        own.transport.enqueue(200, sseReply("discovered"))
        val result = own.chat(
            explicit = ModelRef(Providers.GEMINI.id, ""),
        )
        assertEquals("discovered", result.result.content)
        assertEquals(
            "Bearer fake-gemini-key-2",
            own.transport.requests.first().authorization,
        )
    }

    @Test
    fun `live flushed ndjson is read to eof`() {
        val pipe = okio.Pipe(64 * 1024)
        val client = OpenAiCompatClient(
            Providers.KILO,
            pipeClient(pipe, "application/x-ndjson"),
            pipeClient(pipe, "application/x-ndjson"),
        )
        val writer = Thread {
            val sink = pipe.sink.buffer()
            sink.writeUtf8(
                """{"choices":[{"delta":{"content":"one "}}]}""" + "\n",
            )
            sink.flush()
            Thread.sleep(1_000)
            sink.writeUtf8(
                """{"choices":[{"delta":{"content":"two"}}]}""" + "\n",
            )
            sink.flush()
            sink.close()
        }
        writer.start()
        val result = runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "kilo-auto/free",
                    messages = listOf(ChatMessage.user("hi")),
                ),
                apiKey = null,
            )
        }
        writer.join(30_000)
        assertFalse(writer.isAlive)
        assertEquals("one two", result.content)
    }

    @Test
    fun `listModels body io failure leaves as ApiException`() {
        val failing = object : okio.Source {
            override fun read(sink: okio.Buffer, byteCount: Long): Long =
                throw IOException("drop after headers")
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun close() {}
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .body(object : okhttp3.ResponseBody() {
                    override fun contentType() =
                        "application/json".toMediaType()
                    override fun contentLength(): Long = -1
                    override fun source(): okio.BufferedSource =
                        failing.buffer()
                })
                .build()
        }.build()
        val client = OpenAiCompatClient(Providers.GEMINI, http, http)
        val e = assertThrows(ApiException::class.java) {
            client.listModels("fake-gemini-key-1")
        }
        assertNull(e.httpStatus)
        val e2 = assertThrows(ApiException::class.java) {
            runBlocking { client.listModelsSuspend("fake-gemini-key-1") }
        }
        assertNull(e2.httpStatus)
    }

    @Test
    fun `no delta fires after cancel`() {
        val pipe = okio.Pipe(64 * 1024)
        val client = OpenAiCompatClient(
            Providers.GEMINI,
            pipeClient(pipe, "text/event-stream"),
            pipeClient(pipe, "text/event-stream"),
        )
        val deltas = CopyOnWriteArrayList<String>()
        val firstSeen = CountDownLatch(1)
        val sink = pipe.sink.buffer()
        val handle = client.stream(
            ChatRequest(
                model = "gemini-3.5-flash-lite",
                messages = listOf(ChatMessage.user("hi")),
            ),
            apiKey = "fake-gemini-key-1",
            callback = object : StreamCallback {
                override fun onDelta(text: String) {
                    deltas.add(text)
                    firstSeen.countDown()
                }
            },
        )
        sink.writeUtf8(
            """data: {"choices":[{"delta":{"content":"first"}}]}""" +
                "\n\n",
        )
        sink.flush()
        assertTrue(firstSeen.await(30, TimeUnit.SECONDS))
        handle.cancel()
        sink.writeUtf8(
            """data: {"choices":[{"delta":{"content":"stale"}}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        sink.flush()
        sink.close()
        // Negative assertion: give a stale delta ample time to land.
        Thread.sleep(2_000)
        assertEquals(listOf("first"), deltas.toList())
    }

    @Test
    fun `long quota markers keep per day signal and scrub encoded key`() {
        val transport = FakeTransport()
        val longId = "a".repeat(110)
        val details = (1..3).joinToString(",") {
            """{"violations":[{"quotaId":"$longId-$it"}]}"""
        } + """,{"violations":[{"quotaId":"GenerateRequestsPerDayPerProject"}]}"""
        transport.enqueue(
            429,
            """{"error":{"message":"quota fake+key+1 exceeded","details":[$details]}}""",
        )
        val client = OpenAiCompatClient(
            Providers.GEMINI, transport.client, transport.client,
        )
        val e = assertThrows(ApiException::class.java) {
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = "gemini-3.5-flash-lite",
                        messages = listOf(ChatMessage.user("hi")),
                    ),
                    apiKey = "fake key 1",
                )
            }
        }
        assertTrue(e.body.length <= 500)
        assertTrue(e.body.contains("PerDay"))
        assertFalse(e.body.contains("fake+key+1"))
    }

    @Test
    fun `render wake ping exception fails round not stuck waking`() {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        val pinger = com.farid.websitebuilder.net.RenderWakePinger(
            ping = { throw IllegalStateException("boom") },
            scope = scope,
            timeoutMs = 300L,
        )
        pinger.start()
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline &&
            pinger.state.value !is
            com.farid.websitebuilder.net.RenderWakeState.Failed
        ) {
            Thread.sleep(50)
        }
        assertTrue(
            pinger.state.value is
                com.farid.websitebuilder.net.RenderWakeState.Failed,
        )
        pinger.stop()
        assertTrue(
            pinger.state.value is
                com.farid.websitebuilder.net.RenderWakeState.Idle,
        )
    }

    @Test
    fun `first byte extension latches after activity past total`() {
        var now = NOW
        val pipe = okio.Pipe(64 * 1024)
        val requestSeen = CountDownLatch(1)
        val router = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = KeySource { emptyList() },
            clientFor = { provider ->
                OpenAiCompatClient(
                    provider,
                    pipeClient(pipe, "text/event-stream") {
                        requestSeen.countDown()
                    },
                    pipeClient(pipe, "text/event-stream") {
                        requestSeen.countDown()
                    },
                )
            },
            clock = { now },
        )
        val writer = Thread {
            val sink = pipe.sink.buffer()
            // Latch, not a guessed sleep: the fake clock must
            // jump only after chat() read its start/deadline
            // and the attempt actually reached the transport.
            requestSeen.await(30, TimeUnit.SECONDS)
            now = NOW + 2_000L // activity lands past the 1s total
            sink.writeUtf8(
                """data: {"choices":[{"delta":{"content":"queued "}}]}""" +
                    "\n\n",
            )
            sink.flush()
            // Outlast Router's 5s poll slice: without the latch the
            // effective total snaps back and kills the stream here.
            Thread.sleep(7_500)
            sink.writeUtf8(
                """data: {"choices":[{"delta":{"content":"done"}}]}""" +
                    "\n\ndata: [DONE]\n\n",
            )
            sink.flush()
            sink.close()
        }
        writer.start()
        val result = runBlocking {
            router.chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                explicit = ModelRef(Providers.AI_HORDE.id, "horde-model"),
                allowKeyless = true,
                totalDeadlineMs = 1_000L,
                idleDeadlineMs = 10_000L,
                allowFirstByteExtension = true,
            )
        }
        writer.join(30_000)
        assertFalse(writer.isAlive)
        assertEquals("queued done", result.result.content)
    }

    private fun pipeClient(
        pipe: okio.Pipe,
        contentType: String,
        onRequest: () -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        onRequest()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("ok")
            .header("Content-Type", contentType)
            .body(object : okhttp3.ResponseBody() {
                override fun contentType() = contentType.toMediaType()
                override fun contentLength(): Long = -1
                override fun source(): okio.BufferedSource =
                    pipe.source.buffer()
            })
            .build()
    }.build()
}

// ------------------------------------------------------------ pass 5

class RouterPass5Test {

    private fun parkDiscoveryLanes(harness: Harness) {
        // Server lanes too: they lead the free chain now, and
        // Pollinations sits ahead of demoted Kilo, so Kilo tests
        // pin Kilo explicitly and park everything ahead of the
        // Pollinations fallback.
        for (lane in listOf(
            "provider:site-free", "lane:uncloseai", "lane:aihorde",
        )) {
            harness.cooldowns.entry(lane).cooldownUntilMs = NOW + HOUR
        }
    }

    @Test
    fun `kilo 5xx skips second kilo model this turn`() {
        val harness = Harness()
        parkDiscoveryLanes(harness)
        harness.transport.enqueue(500, errorJson("gateway down"))
        harness.transport.enqueue(200, sseReply("pollinations"))
        val result = harness.chat(
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
            allowKeyless = true,
        )
        assertEquals("pollinations", result.result.content)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(harness.transport.requests[0].url.contains("kilo.ai"))
        assertTrue(
            harness.transport.requests[1].url.contains("pollinations"),
        )
        // Failed trains attempt still labels the served turn (L10 gap).
        assertTrue(result.trainsOnPrompts)
    }

    @Test
    fun `kilo idle stall skips second kilo model this turn`() {
        lateinit var harness: Harness
        harness = Harness()
        parkDiscoveryLanes(harness)
        harness.transport.enqueue(200, sseReply("too late")) {
            harness.now = NOW + 3_000L
            // Outlast the 2s real-time idle slice by a wide margin.
            Thread.sleep(4_500)
        }
        harness.transport.enqueue(200, sseReply("pollinations"))
        val result = harness.chat(
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
            allowKeyless = true,
            deadlineMs = 60_000L,
            idleDeadlineMs = 2_000L,
        )
        assertEquals("pollinations", result.result.content)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests[1].url.contains("pollinations"),
        )
    }

    @Test
    fun `live flushed ndjson under application json is read whole`() {
        val pipe = okio.Pipe(64 * 1024)
        val client = OpenAiCompatClient(
            Providers.KILO,
            pipeClient(pipe, "application/json"),
            pipeClient(pipe, "application/json"),
        )
        val writer = Thread {
            val sink = pipe.sink.buffer()
            sink.writeUtf8(
                """{"choices":[{"delta":{"content":"one "}}]}""" + "\n",
            )
            sink.flush()
            Thread.sleep(1_000)
            sink.writeUtf8(
                """{"choices":[{"delta":{"content":"two"}}]}""" + "\n",
            )
            sink.flush()
            sink.close()
        }
        writer.start()
        val result = runBlocking {
            client.streamSuspend(
                ChatRequest(
                    model = "kilo-auto/free",
                    messages = listOf(ChatMessage.user("hi")),
                ),
                apiKey = null,
            )
        }
        writer.join(30_000)
        assertFalse(writer.isAlive)
        assertEquals("one two", result.content)
    }

    @Test
    fun `pretty and whitespace separated ndjson objects parse`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(
            200,
            "{\n  \"choices\": [{\"delta\": {\"content\": \"a\"}}]\n}" +
                "   " +
                """{"choices":[{"delta":{"content":"b"}}]}""",
        )
        assertEquals("ab", harness.chat().result.content)
    }

    @Test
    fun `restore filters before cap keeps newest and uses clock`() {
        val corrupt = (1..10_000).associate {
            ("x".repeat(513) + it) to emptyMap<String, Any>()
        }
        val store = CooldownStore()
        store.restore(
            corrupt + ("legit" to mapOf<String, Any>(
                "cooldownUntilMs" to NOW + 30 * 24 * HOUR,
                "recentUsesMs" to (0 until 1_500).map { NOW - 1_500L + it },
            )),
            nowMs = NOW,
        )
        // Legit entry survived the cap; park clamped to +7d from NOW.
        assertTrue(store.isParked("legit", NOW + 6 * 24 * HOUR))
        assertFalse(store.isParked("legit", NOW + 8 * 24 * HOUR))
        val recent = store.entry("legit").recentUsesMs
        assertEquals(1_000, recent.size)
        assertEquals(NOW - 1_000L, recent.first())
        assertEquals(NOW - 1L, recent.last())
    }

    @Test
    fun `withEntry writes survive concurrent prune`() {
        val store = CooldownStore()
        val threads = (1..4).map {
            Thread {
                repeat(500) {
                    store.withEntry("k") { e -> e.usesToday++ }
                    store.prune(NOW)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }
        assertFalse(threads.any { it.isAlive })
        assertEquals(2_000, store.entry("k").usesToday)
        // Snapshot does not prune (M3): bare entries survive it.
        val harness = Harness()
        harness.cooldowns.entry("bare")
        assertTrue(harness.router.snapshotCooldowns().containsKey("bare"))
    }

    @Test
    fun `discovery skips quota parked model and normalizes id`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.cooldowns.entry(
            "quota:${only.id}:gemini:gemini-model-a",
        ).cooldownUntilMs = NOW + HOUR
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"google/gemini-model-a"},""" +
                """{"id":"google/gemini-3.5-flash-lite"}]}""",
        )
        harness.transport.enqueue(200, sseReply("discovered"))
        val result = harness.chat(
            explicit = ModelRef(Providers.GEMINI.id, ""),
        )
        assertEquals("discovered", result.result.content)
        assertEquals("gemini-3.5-flash-lite", result.model)
    }

    @Test
    fun `local request failure does not over label trains lane`() {
        val harness = Harness()
        val e = assertThrows(ApiException::class.java) {
            harness.chat(
                tools = listOf(
                    // Browsing tool: a private tool would gate the
                    // explicit Kilo candidate out before the local
                    // request build this test exercises.
                    ToolDef("browse_navigate", "browse", parametersJson = "{bad"),
                ),
                explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
                allowKeyless = true,
            )
        }
        assertTrue(e.isLocalRequest)
        assertFalse(e.trainsOnPrompts)
        assertTrue(harness.transport.requests.isEmpty())
    }

    @Test
    fun `scrub removes lowercase and unicode escaped key echoes`() {
        val transport = FakeTransport()
        transport.enqueue(
            429,
            "echo fake%2fkey%2b1 and fake\\u002fkey\\u002b1 end",
        )
        val client = OpenAiCompatClient(
            Providers.GEMINI, transport.client, transport.client,
        )
        val e = assertThrows(ApiException::class.java) {
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = "gemini-3.5-flash-lite",
                        messages = listOf(ChatMessage.user("hi")),
                    ),
                    apiKey = "fake/key+1",
                )
            }
        }
        assertFalse(e.body.contains("fake%2fkey%2b1"))
        assertFalse(e.body.contains("fake\\u002fkey"))
        assertTrue(e.body.contains("***"))
    }

    @Test
    fun `listModels bogus charset falls back instead of raw runtime`() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .body(
                    """{"data":[{"id":"m1"}]}""".toResponseBody(
                        "application/json; charset=bogus-charset-xyz"
                            .toMediaType(),
                    ),
                )
                .build()
        }.build()
        val client = OpenAiCompatClient(Providers.GEMINI, http, http)
        assertEquals(listOf("m1"), client.listModels("fake-gemini-key-1"))
    }

    @Test
    fun `gemini max tier is not a free pick`() {
        assertFalse(Providers.isFreeModel(Providers.GEMINI.id, "gemini-9-max"))
        assertTrue(
            Providers.isFreeModel(Providers.GEMINI.id, "gemini-3.8-flash"),
        )
    }

    @Test
    fun `render wake ping error fails round not stuck waking`() {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        val pinger = com.farid.websitebuilder.net.RenderWakePinger(
            ping = { throw AssertionError("boom") },
            scope = scope,
            timeoutMs = 300L,
        )
        pinger.start()
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline &&
            pinger.state.value !is
            com.farid.websitebuilder.net.RenderWakeState.Failed
        ) {
            Thread.sleep(50)
        }
        assertTrue(
            pinger.state.value is
                com.farid.websitebuilder.net.RenderWakeState.Failed,
        )
        pinger.stop()
    }

    @Test
    fun `free lane first byte capped per attempt, own key not`() {
        // Audit pass-2: a silent free lane fails over at the cap
        // instead of holding the turn for the 180 s idle budget.
        assertEquals(30_000L, FREE_LANE_FIRST_BYTE_CAP_MS)
        for (provider in listOf(
            Providers.SITE_FREE, Providers.KILO,
            Providers.POLLINATIONS, Providers.UNCLOSEAI,
        )) {
            assertEquals(
                provider.id,
                FREE_LANE_FIRST_BYTE_CAP_MS,
                firstByteIdleMs(provider, 180_000L),
            )
            // A smaller caller idle budget still wins.
            assertEquals(
                provider.id, 5_000L,
                firstByteIdleMs(provider, 5_000L),
            )
        }
        // Own-key providers keep the caller's idle budget.
        for (provider in listOf(
            Providers.GEMINI, Providers.GROQ, Providers.OPENROUTER,
        )) {
            assertEquals(
                provider.id, 180_000L,
                firstByteIdleMs(provider, 180_000L),
            )
        }
        // AI Horde's documented queue allowance is exempt.
        assertEquals(
            240_000L,
            firstByteIdleMs(Providers.AI_HORDE, 180_000L),
        )
    }

    @Test
    fun `first byte just before total still gets idle window`() {
        var now = NOW
        val pipe = okio.Pipe(64 * 1024)
        val requestSeen = CountDownLatch(1)
        val router = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = KeySource { emptyList() },
            clientFor = { provider ->
                OpenAiCompatClient(
                    provider,
                    pipeClient(pipe, "text/event-stream") {
                        requestSeen.countDown()
                    },
                    pipeClient(pipe, "text/event-stream") {
                        requestSeen.countDown()
                    },
                )
            },
            clock = { now },
        )
        val writer = Thread {
            val sink = pipe.sink.buffer()
            // Latch, not a guessed sleep: the fake clock must
            // jump only after chat() read its start/deadline
            // and the attempt actually reached the transport.
            requestSeen.await(30, TimeUnit.SECONDS)
            now = NOW + 900L // first activity just before 1s total
            sink.writeUtf8(
                """data: {"choices":[{"delta":{"content":"queued "}}]}""" +
                    "\n\n",
            )
            sink.flush()
            Thread.sleep(7_500)
            sink.writeUtf8(
                """data: {"choices":[{"delta":{"content":"done"}}]}""" +
                    "\n\ndata: [DONE]\n\n",
            )
            sink.flush()
            sink.close()
        }
        writer.start()
        val result = runBlocking {
            router.chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                explicit = ModelRef(Providers.AI_HORDE.id, "horde-model"),
                allowKeyless = true,
                totalDeadlineMs = 1_000L,
                idleDeadlineMs = 10_000L,
                allowFirstByteExtension = true,
            )
        }
        writer.join(30_000)
        assertFalse(writer.isAlive)
        assertEquals("queued done", result.result.content)
    }

    private fun pipeClient(
        pipe: okio.Pipe,
        contentType: String,
        onRequest: () -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        onRequest()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("ok")
            .header("Content-Type", contentType)
            .body(object : okhttp3.ResponseBody() {
                override fun contentType() = contentType.toMediaType()
                override fun contentLength(): Long = -1
                override fun source(): okio.BufferedSource =
                    pipe.source.buffer()
            })
            .build()
    }.build()
}

/** Audit B4/B5: retry budgets hard-bounded; shared cooldown store. */
class RouterAuditB45Test {

    @Test
    fun `attempt count is capped whatever the caller asks`() {
        val keys = (1..200).map { geminiKey(it) }
        val harness = Harness(mapOf(Providers.GEMINI.id to keys))
        repeat(200) {
            harness.transport.enqueue(401, errorJson("bad key"))
        }
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 10_000)
        }
        assertEquals(120, e.attempts)
        assertEquals(120, harness.transport.requests.size)
    }

    @Test
    fun `huge total deadline is capped not overflowed`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(200, sseReply("ok"))
        val result = harness.chat(
            deadlineMs = null,
            totalDeadlineMs = Long.MAX_VALUE,
            idleDeadlineMs = Long.MAX_VALUE,
        )
        assertEquals("ok", result.result.content)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `no retry starts inside the last second of budget`() {
        lateinit var harness: Harness
        harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
        )
        harness.transport.enqueue(500, errorJson("boom")) {
            harness.now = NOW + 59_500L
        }
        harness.transport.enqueue(200, sseReply("too late"))
        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(deadlineMs = 60_000L)
        }
        assertEquals(1, e.attempts)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `routers sharing one cooldown store honour each others parks`() {
        // Audit B5: the per-coder shape — two Routers, one
        // CooldownStore, one persist hook. A 401 disable earned
        // through router A must skip the key in router B, and
        // the hook must fire for B's outcomes too.
        val shared = CooldownStore()
        val hookSnapshots = CopyOnWriteArrayList<Map<String, Map<String, Any>>>()
        val dead = geminiKey(1)
        val alive = geminiKey(2)
        fun routerWith(
            transport: FakeTransport,
            keys: List<KeyEntry>,
        ) = Router(
            // Lane-logic tests simulate the live /api/free proxy;
            // production Auto skips site-free until it is live.
            siteFreeProxyLive = true,
            keySource = KeySource { providerId ->
                if (providerId == Providers.GEMINI.id) keys
                else emptyList()
            },
            cooldowns = shared,
            clientFor = { provider ->
                OpenAiCompatClient(
                    provider, transport.client, transport.client,
                )
            },
            clock = { NOW },
            onCooldownsChanged = { hookSnapshots.add(it) },
        )
        val transportA = FakeTransport()
        transportA.enqueue(401, errorJson("bad key"))
        transportA.enqueue(200, sseReply("from alive"))
        val resultA = runBlocking {
            routerWith(transportA, listOf(dead, alive)).chat(
                task = TaskClass.CHEAP,
                messages = listOf(ChatMessage.user("hi")),
                allowKeyless = false,
            )
        }
        assertEquals(alive.id, resultA.keyId)
        assertTrue(shared.isParked(dead.id, NOW))

        // Router B offers ONLY the dead key: no request is made.
        val transportB = FakeTransport()
        val e = assertThrows(NoProviderAvailableException::class.java) {
            runBlocking {
                routerWith(transportB, listOf(dead)).chat(
                    task = TaskClass.CHEAP,
                    messages = listOf(ChatMessage.user("hi")),
                    allowKeyless = false,
                )
            }
        }
        assertEquals(0, e.attempts)
        assertTrue(transportB.requests.isEmpty())
        assertTrue(hookSnapshots.isNotEmpty())
    }
}

// ------------------------------------------------- routing/free/rotation fixes

class RouterRoutingFixTest {

    @Test
    fun `explicit pin is not health skipped behind a fallback`() {
        HealthGate.update(
            HealthSnapshot(
                entries = listOf(
                    HealthEntry(
                        id = HealthEntry.laneId(Providers.KILO.id),
                        kind = HealthKind.LANE,
                        providerId = Providers.KILO.id,
                        providerName = "Kilo",
                        maskedLabel = "Kilo",
                        skipUntilMs = NOW + HOUR,
                    ),
                ),
            ),
        )
        try {
            // HealthGate contract: the owner's explicit pick is
            // tried even when the lane is health-flagged; deferring
            // it let the own-key fallback silently serve instead.
            val harness = Harness(
                mapOf(Providers.GEMINI.id to listOf(geminiKey(1))),
            )
            harness.transport.enqueue(200, sseReply("pinned kilo"))
            val result = harness.chat(
                explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
                allowKeyless = true,
            )
            assertEquals(Providers.KILO.id, result.providerId)
            assertEquals(1, harness.transport.requests.size)
        } finally {
            HealthGate.update(HealthSnapshot())
        }
    }

    @Test
    fun `key walk reserve leaves an attempt for a later provider`() {
        // 30 Gemini keys all quota-parked model after model used
        // to consume the whole attempt budget; Groq (and, in the
        // real chain, the free server lanes) was never reached.
        val geminiKeys = (1..30).map { geminiKey(it, group = "gmail-$it") }
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to geminiKeys,
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                ),
            ),
        )
        repeat(23) {
            harness.transport.enqueue(429, errorJson("quota per minute"))
        }
        harness.transport.enqueue(200, sseReply("groq fallback"))
        val result = harness.chat(maxAttempts = 24)
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals(24, result.attempts)
        assertEquals(24, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.last().url.contains("api.groq.com"),
        )
    }

    @Test
    fun `blank and duplicate keys are not rotation slots`() {
        val healthy = geminiKey(2, group = "gmail-2")
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(
                    key(Providers.GEMINI.id, "  ", group = "gmail-1"),
                    healthy,
                    healthy,
                ),
            ),
        )
        harness.transport.enqueue(200, sseReply("healthy key"))
        val result = harness.chat()
        assertEquals(healthy.id, result.keyId)
        assertEquals(1, harness.transport.requests.size)
    }

    @Test
    fun `expired key 400 disables it and rotates same model`() {
        val dead = geminiKey(1)
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(dead, geminiKey(2))),
        )
        harness.transport.enqueue(
            400,
            errorJson("API key expired. Please renew the API key."),
        )
        harness.transport.enqueue(200, sseReply("next gmail"))
        val result = harness.chat()
        assertEquals(geminiKey(2).id, result.keyId)
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertTrue(harness.cooldowns.entry(dead.id).disabled)
    }

    @Test
    fun `groq invalid key 403 rotates keys instead of parking provider`() {
        val harness = Harness(
            mapOf(
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                    key(Providers.GROQ.id, "fake-groq-key-2"),
                ),
            ),
        )
        harness.transport.enqueue(403, errorJson("invalid api key"))
        harness.transport.enqueue(200, sseReply("second groq key"))
        val result = harness.chat(
            explicit = ModelRef(Providers.GROQ.id, "openai/gpt-oss-20b"),
        )
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals("openai/gpt-oss-20b", result.model)
        assertEquals(2, harness.transport.requests.size)
        assertFalse(
            harness.cooldowns.isParked("provider:groq", NOW),
        )
    }

    @Test
    fun `discovery skips live models for a chat model`() {
        val harness = Harness()
        harness.transport.enqueue(
            200,
            """{"data":[{"id":"gemini-3.8-live"},{"id":"chat-model"}]}""",
        )
        harness.transport.enqueue(200, sseReply("chat answer"))
        val result = harness.chat(
            explicit = ModelRef(
                Providers.UNCLOSEAI.id, "", supportsTools = false,
            ),
            allowKeyless = true,
        )
        assertEquals("chat-model", result.model)
        assertTrue(
            harness.transport.requests.last().body.contains("chat-model"),
        )
    }

    @Test
    fun `hyphenated quota markers classify daily vs per minute`() {
        fun error(body: String) =
            ApiException(Providers.GEMINI.id, "m", 429, body)
        assertTrue(error("per-day limit reached").isDailyQuota)
        assertFalse(error("per-minute limit reached").isDailyQuota)
        assertTrue(
            ApiException(Providers.GROQ.id, "m", 403, "api key revoked")
                .isInvalidKey,
        )
    }

    @Test
    fun `interleaved chain reserve does not starve groq`() {
        // Coding chain: Gemini x5, OpenRouter x3, Groq x2,
        // OpenRouter-free, then the free chain (server lanes,
        // Kilo x2 demoted last). Counting already-attempted
        // OpenRouter in Groq's reserve used to skip Groq entirely
        // and hand its attempt to OpenRouter-free / free lanes.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to (1..10).map {
                    geminiKey(it, group = "gmail-$it")
                },
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                ),
                Providers.OPENROUTER.id to listOf(
                    key(Providers.OPENROUTER.id, "fake-or-key-1"),
                ),
            ),
        )
        // Budget 11, reserve OR+Groq+site-free+Kilo=4 (the
        // server lanes are one more reserve provider than the
        // old Kilo-only free chain): Gemini cap 7.
        repeat(7) {
            harness.transport.enqueue(429, errorJson("quota per minute"))
        }
        // OpenRouter attempt 8 (429 parks the provider), then
        // Groq must get attempt 9 — not OpenRouter-free.
        harness.transport.enqueue(429, errorJson("quota per minute"))
        harness.transport.enqueue(200, sseReply("groq answer"))
        val result = harness.chat(
            task = TaskClass.CODING,
            allowKeyless = true,
            maxAttempts = 11,
        )
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals(9, result.attempts)
        assertEquals(9, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.last().url.contains("api.groq.com"),
        )
    }

    @Test
    fun `small budget tries providers in chain order`() {
        // Budget 2, three providers: the reserve used to give
        // the LAST provider (OpenRouter) the second attempt and
        // skip Groq, which sits ahead of it in the cheap chain.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1)),
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                ),
                Providers.OPENROUTER.id to listOf(
                    key(Providers.OPENROUTER.id, "fake-or-key-1"),
                ),
            ),
        )
        harness.transport.enqueue(429, errorJson("quota per minute"))
        harness.transport.enqueue(200, sseReply("groq answer"))
        val result = harness.chat(maxAttempts = 2)
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals(2, result.attempts)
    }

    @Test
    fun `reserve for a parked provider is not wasted`() {
        // Groq is provider-parked: holding a reserved attempt
        // for it used to fail the turn at attempts=cap while a
        // healthy Gemini key remained untried.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to (1..6).map {
                    geminiKey(it, group = "gmail-$it")
                },
                Providers.GROQ.id to listOf(
                    key(Providers.GROQ.id, "fake-groq-key-1"),
                ),
            ),
        )
        harness.cooldowns.entry("provider:groq").cooldownUntilMs =
            NOW + HOUR
        repeat(4) {
            harness.transport.enqueue(429, errorJson("quota per minute"))
        }
        harness.transport.enqueue(200, sseReply("gemini answer"))
        val result = harness.chat(maxAttempts = 5)
        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals(5, result.attempts)
    }

    @Test
    fun `leftover pass reclaims reserve from an unusable provider`() {
        // Reserve holds attempts for Groq + OpenRouter; Groq's
        // only key turns out parked (no attempt possible) and
        // OpenRouter 429s. The leftover budget must return to
        // Gemini's untried keys instead of failing with
        // attempts < maxAttempts.
        val groqKey = key(Providers.GROQ.id, "fake-groq-key-1")
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to (1..6).map {
                    geminiKey(it, group = "gmail-$it")
                },
                Providers.GROQ.id to listOf(groqKey),
                Providers.OPENROUTER.id to listOf(
                    key(Providers.OPENROUTER.id, "fake-or-key-1"),
                ),
            ),
        )
        harness.cooldowns.entry(groqKey.id).cooldownUntilMs =
            NOW + HOUR
        // Budget 6, reserve Groq+OpenRouter=2: Gemini cap 4.
        repeat(4) {
            harness.transport.enqueue(429, errorJson("quota per minute"))
        }
        harness.transport.enqueue(429, errorJson("quota per minute"))
        harness.transport.enqueue(200, sseReply("gemini leftover"))
        val result = harness.chat(maxAttempts = 6)
        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertEquals(6, result.attempts)
        assertEquals(6, harness.transport.requests.size)
    }

    @Test
    fun `gemini model shaped 403 parks model not key`() {
        val first = geminiKey(1, group = "gmail-1")
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(
                    first, geminiKey(2, group = "gmail-2"),
                ),
            ),
        )
        harness.transport.enqueue(
            403,
            errorJson(
                "Permission denied for model gemini-3.5-flash-lite",
            ),
        )
        harness.transport.enqueue(200, sseReply("next model"))
        val result = harness.chat()
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(2, result.attempts)
        assertTrue(
            harness.cooldowns.isParked(
                "model:gemini:gemini-3.5-flash-lite", NOW,
            ),
        )
        assertFalse(harness.cooldowns.isParked(first.id, NOW))
    }

    @Test
    fun `repeated generic gemini 403 across gmails parks model`() {
        // Three distinct Gmail groups 403 on the same model:
        // stop walking (and parking) the remaining keys, park
        // the model, and serve from the next model.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to (1..5).map {
                    geminiKey(it, group = "gmail-$it")
                },
            ),
        )
        repeat(3) {
            harness.transport.enqueue(403, errorJson("permission denied"))
        }
        harness.transport.enqueue(200, sseReply("next model"))
        val result = harness.chat()
        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(4, result.attempts)
        assertEquals(
            3,
            harness.transport.requests.count {
                it.body.contains("gemini-3.5-flash-lite")
            },
        )
        assertTrue(
            harness.cooldowns.isParked(
                "model:gemini:gemini-3.5-flash-lite", NOW,
            ),
        )
        // Keys 4 and 5 were never sent to the parked model and
        // stay unparked for other models.
        assertFalse(
            harness.cooldowns.isParked(geminiKey(4).id, NOW),
        )
        assertFalse(
            harness.cooldowns.isParked(geminiKey(5).id, NOW),
        )
    }

    @Test
    fun `leaked key 403s walk keys and never park the model`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to (1..5).map {
                    geminiKey(it, group = "gmail-$it")
                },
            ),
        )
        repeat(3) {
            harness.transport.enqueue(
                403,
                errorJson(
                    "Your API key was reported as leaked. " +
                        "Please use another API key.",
                ),
            )
        }
        harness.transport.enqueue(200, sseReply("healthy key"))
        val result = harness.chat()
        assertEquals("gemini-3.5-flash-lite", result.model)
        assertEquals(geminiKey(4).id, result.keyId)
        assertFalse(
            harness.cooldowns.isParked(
                "model:gemini:gemini-3.5-flash-lite", NOW,
            ),
        )
    }
}

// ------------------------------------------------- explicitOnly strict pin

class RouterExplicitOnlyTest {

    @Test
    fun `strict pin failure never falls back to another provider or model`() {
        // Broadcast/compare: the answer must come from the pinned
        // provider/model or fail honestly. Groq keys and keyless
        // lanes are configured as fallback bait; the pinned model
        // is not the chain head, so other Gemini models are bait
        // too. Key rotation WITHIN the pin still applies: key 1's
        // 401 walks to key 2 on the same pinned model, then the
        // 500 exhausts the turn — exactly the two pinned requests.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
            ),
        )
        harness.transport.enqueue(401, errorJson("invalid api key"))
        harness.transport.enqueue(500, errorJson("boom"))
        // Bait: a fallback would consume this and succeed.
        harness.transport.enqueue(200, sseReply("fallback bait"))

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(
                explicit = ModelRef(Providers.GEMINI.id, "gemini-3.1-flash-lite"),
                explicitOnly = true,
                allowKeyless = true,
            )
        }

        assertEquals(2, e.attempts)
        assertEquals(500, e.lastError?.httpStatus)
        assertEquals(2, harness.transport.requests.size)
        assertEquals(
            listOf("Bearer fake-gemini-key-1", "Bearer fake-gemini-key-2"),
            harness.transport.requests.map { it.authorization },
        )
        for (request in harness.transport.requests) {
            assertTrue(
                request.url.contains("generativelanguage.googleapis.com"),
            )
            assertTrue(request.body.contains("gemini-3.1-flash-lite"))
            assertFalse(request.body.contains("gemini-3.5-flash-lite"))
            assertFalse(request.url.contains("api.groq.com"))
            assertFalse(request.url.contains("onrender.com/api/free"))
        }
    }

    @Test
    fun `strict pin success serves exactly the pinned model`() {
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
            ),
        )
        harness.transport.enqueue(200, sseReply("pinned answer"))

        val result = harness.chat(
            explicit = ModelRef(Providers.GROQ.id, "openai/gpt-oss-20b"),
            explicitOnly = true,
            allowKeyless = true,
        )

        assertEquals("pinned answer", result.result.content)
        assertEquals(Providers.GROQ.id, result.providerId)
        assertEquals("openai/gpt-oss-20b", result.model)
        assertEquals(1, result.attempts)
        assertEquals(1, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.single().url.contains("api.groq.com"),
        )
    }

    @Test
    fun `default explicit pin still falls back when it fails`() {
        // explicitOnly defaults to false: the pin is a preference,
        // tried first, and the normal chain serves behind it.
        val harness = Harness(
            mapOf(
                Providers.GEMINI.id to listOf(geminiKey(1)),
                Providers.GROQ.id to listOf(key(Providers.GROQ.id, "fake-groq-key-1")),
            ),
        )
        harness.transport.enqueue(500, errorJson("groq boom"))
        harness.transport.enqueue(200, sseReply("gemini answer"))

        val result = harness.chat(
            explicit = ModelRef(Providers.GROQ.id, "openai/gpt-oss-20b"),
            explicitOnly = false,
        )

        assertEquals("gemini answer", result.result.content)
        assertEquals(Providers.GEMINI.id, result.providerId)
        assertEquals(2, result.attempts)
        assertEquals(2, harness.transport.requests.size)
        assertTrue(harness.transport.requests[0].url.contains("api.groq.com"))
        assertTrue(
            harness.transport.requests[0].body.contains("openai/gpt-oss-20b"),
        )
        assertTrue(
            harness.transport.requests[1].url
                .contains("generativelanguage.googleapis.com"),
        )
    }

    @Test
    fun `gated-out strict pin makes zero requests`() {
        // Every gate that drops an explicit pin must, under
        // explicitOnly, fail with no candidates — never fall
        // through to the chain behind it. Each harness is armed
        // with a success bait a fallback would consume.
        val geminiKeys = mapOf(Providers.GEMINI.id to listOf(geminiKey(1)))
        val cases: List<Pair<Harness, () -> RoutedResult>> = listOf(
            // Paid model on a free-only gate.
            Harness(geminiKeys).let { harness ->
                harness.transport.enqueue(200, sseReply("bait"))
                harness to {
                    harness.chat(
                        explicit = ModelRef(
                            Providers.GEMINI.id,
                            "gemini-3.1-pro-preview",
                        ),
                        explicitOnly = true,
                        allowKeyless = false,
                    )
                }
            },
            // Keyless lane while keyless is disallowed.
            Harness(geminiKeys).let { harness ->
                harness.transport.enqueue(200, sseReply("bait"))
                harness to {
                    harness.chat(
                        explicit = ModelRef(Providers.KILO.id, "kilo-auto/free"),
                        explicitOnly = true,
                        allowKeyless = false,
                    )
                }
            },
            // Unknown provider.
            Harness(geminiKeys).let { harness ->
                harness.transport.enqueue(200, sseReply("bait"))
                harness to {
                    harness.chat(
                        explicit = ModelRef("no-such-provider", "m"),
                        explicitOnly = true,
                        allowKeyless = true,
                    )
                }
            },
            // No pin at all.
            Harness(geminiKeys).let { harness ->
                harness.transport.enqueue(200, sseReply("bait"))
                harness to {
                    harness.chat(
                        explicit = null,
                        explicitOnly = true,
                        allowKeyless = true,
                    )
                }
            },
        )

        for ((harness, call) in cases) {
            val e = assertThrows(NoProviderAvailableException::class.java) {
                call()
            }
            assertEquals(0, e.attempts)
            assertNull(e.lastError)
            assertTrue(harness.transport.requests.isEmpty())
        }
    }
}
