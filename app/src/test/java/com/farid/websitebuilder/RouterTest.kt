package com.farid.websitebuilder

import com.farid.websitebuilder.net.ApiException
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.PartialStreamException
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.RoutedResult
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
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
        deadlineMs: Long = 180_000L,
        reasoningEffort: String? = null,
        onDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {},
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
            reasoningEffort = reasoningEffort,
            onDelta = onDelta,
            onReasoningDelta = onReasoningDelta,
        )
    }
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
            setOf("disabled", "cooldownUntilMs", "usesToday", "dayBucket", "lastUsedMs"),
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
        // The marker alone is not enough: it must be a 429.
        assertFalse(error(500, "daily quota").isDailyQuota)
    }

    @Test
    fun `model fault vs request fault 400s`() {
        assertTrue(error(404, "whatever").isModelFault)
        assertTrue(error(400, "model not found: x").isModelFault)
        assertTrue(error(400, "INVALID MODEL").isModelFault)
        assertFalse(error(400, "messages must not be empty").isModelFault)
        assertFalse(error(500, "model not found").isModelFault)
    }

    @Test
    fun `mentionsTools only for tool-shaped 400s`() {
        assertTrue(error(400, "tools are not supported").mentionsTools)
        assertTrue(error(400, "unknown field: tool_choice").mentionsTools)
        assertFalse(error(400, "bad request").mentionsTools)
        assertFalse(error(500, "tool exploded").mentionsTools)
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
        val tools = listOf(ToolDef("write_file", "write a file"))
        // Explicit pick is a chat-only lane: skipped, Kilo (native tools)
        // serves instead; the other chat-only lanes are never called.
        val harness = Harness()
        harness.transport.enqueue(200, sseReply("kilo"))
        val result = harness.chat(
            tools = tools,
            explicit = ModelRef(Providers.POLLINATIONS.id, "openai-fast"),
            allowKeyless = true,
        )
        assertEquals(Providers.KILO.id, result.providerId)
        assertEquals(1, harness.transport.requests.size)
        assertTrue(harness.transport.requests.single().url.contains("kilo.ai"))

        // A model flagged chat-only on a tool-capable lane is also skipped.
        val modelFlagged = Harness()
        modelFlagged.transport.enqueue(200, sseReply("kilo2"))
        val result2 = modelFlagged.chat(
            tools = tools,
            explicit = ModelRef(Providers.KILO.id, "kilo-auto/free", supportsTools = false),
            allowKeyless = true,
        )
        assertEquals("openrouter/free", result2.model)
        assertEquals(1, modelFlagged.transport.requests.size)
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
    fun `server error falls to the next key on the same model`() {
        val first = geminiKey(1, projectId = "proj-a")
        val second = geminiKey(2, projectId = "proj-a")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, second)),
        )
        harness.transport.enqueue(500, errorJson("boom"))
        harness.transport.enqueue(200, sseReply("second key"))

        val result = harness.chat()

        assertEquals("second key", result.result.content)
        assertEquals(second.id, result.keyId)
        assertEquals(2, result.attempts)
        // Same model both times: key rotation before model drop.
        assertEquals(
            listOf("Bearer fake-gemini-key-1", "Bearer fake-gemini-key-2"),
            harness.transport.requests.map { it.authorization },
        )
        assertTrue(
            harness.transport.requests.all {
                it.body.contains("gemini-3.5-flash-lite")
            },
        )
        // Failed key parked 60 s; the HTTP failure still counts against
        // the shared daily budget (failure + success = 2).
        assertEquals(
            NOW + MINUTE,
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
        assertEquals(2, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `transport failure falls back but does not count against the budget`() {
        val first = geminiKey(1, projectId = "proj-a")
        val second = geminiKey(2, projectId = "proj-a")
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(first, second)),
        )
        harness.transport.enqueueFailure(IOException("socket closed"))
        harness.transport.enqueue(200, sseReply("recovered"))

        val result = harness.chat()

        assertEquals(second.id, result.keyId)
        assertEquals(2, result.attempts)
        assertEquals(
            NOW + MINUTE,
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
        // Only the successful HTTP response counted.
        assertEquals(1, harness.cooldowns.entry("budget:gemini:proj-a").usesToday)
    }

    @Test
    fun `all keys failing on a model exhausts without touching keyless lanes`() {
        val harness = Harness(
            mapOf(Providers.GEMINI.id to listOf(geminiKey(1), geminiKey(2))),
        )
        harness.transport.enqueue(500, errorJson("boom"))
        harness.transport.enqueue(503, errorJson("still boom"))

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(allowKeyless = false)
        }
        assertEquals(2, e.attempts)
        assertEquals(503, e.lastError?.httpStatus)
        assertTrue(e.message!!.contains("HTTP 503"))
        // Parked keys are not retried on the next model, and no keyless
        // lane was called behind the caller's back.
        assertEquals(2, harness.transport.requests.size)
        assertTrue(
            harness.transport.requests.all {
                it.url.contains("generativelanguage.googleapis.com")
            },
        )
    }

    @Test
    fun `model fault parks the model to pacific midnight, not the key`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(404, errorJson("model not found"))
        harness.transport.enqueue(200, sseReply("next model"))

        val result = harness.chat()

        assertEquals("gemini-3.1-flash-lite", result.model)
        assertEquals(only.id, result.keyId)
        assertEquals(2, result.attempts)
        assertEquals(
            Router.nextPacificMidnightMs(NOW),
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
    fun `daily 429 parks the key until pacific midnight`() {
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
        assertEquals(
            Router.nextPacificMidnightMs(NOW),
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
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
            noHeader.cooldowns.entry(geminiKey(1).id).cooldownUntilMs,
        )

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
            withHeader.cooldowns.entry(geminiKey(1).id).cooldownUntilMs,
        )
    }

    @Test
    fun `403 and 402 park an own key for an hour without disabling it`() {
        for (status in listOf(403, 402)) {
            val first = geminiKey(1)
            val harness = Harness(
                mapOf(Providers.GEMINI.id to listOf(first, geminiKey(2))),
            )
            harness.transport.enqueue(status, errorJson("nope"))
            harness.transport.enqueue(200, sseReply("ok"))
            harness.chat()
            val entry = harness.cooldowns.entry(first.id)
            assertEquals("status $status", NOW + HOUR, entry.cooldownUntilMs)
            assertFalse("status $status", entry.disabled)
        }
    }

    @Test
    fun `empty reply is a failure and falls to the next key`() {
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
        assertEquals(2, result.attempts)
        assertEquals(
            NOW + MINUTE,
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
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
        assertEquals(
            NOW + MINUTE,
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
    }

    @Test
    fun `tool-shaped 400 retries bare on the same key exactly once`() {
        val only = geminiKey(1)
        val harness = Harness(mapOf(Providers.GEMINI.id to listOf(only)))
        harness.transport.enqueue(400, errorJson("tools are not supported here"))
        harness.transport.enqueue(200, sseReply("bare answer"))

        val result = harness.chat(tools = listOf(ToolDef("write_file", "write")))

        assertEquals("bare answer", result.result.content)
        // One attempt, two sends, same key; the retry carries no tools.
        assertEquals(1, result.attempts)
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
        assertEquals(2, result.attempts)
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
    fun `mid-stream failure after visible content does not restart elsewhere`() {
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
        val deltas = mutableListOf<String>()

        val e = assertThrows(PartialStreamException::class.java) {
            harness.chat(onDelta = { deltas.add(it) })
        }
        assertEquals(listOf("Hel"), deltas)
        assertEquals(500, e.causeError.httpStatus)
        // No silent second attempt that would duplicate the visible text.
        assertEquals(1, harness.transport.requests.size)
        assertEquals(
            NOW + MINUTE,
            harness.cooldowns.entry(first.id).cooldownUntilMs,
        )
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
        // c(1). Interleaved rounds: b, d, a, c.
        harness.cooldowns.entry(a.id).usesToday = 5
        harness.cooldowns.entry(c.id).usesToday = 1
        repeat(4) { harness.transport.enqueue(500, errorJson("boom")) }

        val e = assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(maxAttempts = 4)
        }
        assertEquals(4, e.attempts)
        assertEquals(
            listOf(
                "Bearer fake-gemini-key-2",
                "Bearer fake-gemini-key-4",
                "Bearer fake-gemini-key-1",
                "Bearer fake-gemini-key-3",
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
            release.await(10, TimeUnit.SECONDS)
        }

        runBlocking {
            val deferred = async(Dispatchers.Default) {
                harness.router.chat(
                    task = TaskClass.CHEAP,
                    messages = listOf(ChatMessage.user("hi")),
                    allowKeyless = false,
                )
            }
            assertTrue(started.await(10, TimeUnit.SECONDS))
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

        assertEquals(Providers.KILO.id, result.providerId)
        assertEquals("kilo-auto/free", result.model)
        assertNull(result.keyId)
        assertTrue(result.usedKeylessLane)
        // Kilo may train on prompts: the UI must be able to label it.
        assertTrue(result.trainsOnPrompts)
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
        assertEquals(Providers.KILO.id, freeResult.providerId)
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

        assertEquals(Providers.KILO.id, result.providerId)
        assertEquals(2, result.attempts)
        assertTrue(result.usedKeylessLane)
        assertEquals(2, harness.transport.requests.size)
    }

    @Test
    fun `keyless auth and server failures park the lane, not a key`() {
        // Tool turns isolate Kilo, the only native-tool keyless lane.
        val tools = listOf(ToolDef("write_file", "write"))
        val cases = listOf(
            401 to 15 * MINUTE,
            403 to 15 * MINUTE,
            402 to HOUR,
            500 to 30_000L,
        )
        for ((status, parkMs) in cases) {
            val harness = Harness()
            harness.transport.enqueue(status, errorJson("lane down"))
            val e = assertThrows(NoProviderAvailableException::class.java) {
                harness.chat(tools = tools, allowKeyless = true)
            }
            assertEquals("status $status", 1, e.attempts)
            assertEquals("status $status", 1, harness.transport.requests.size)
            assertEquals(
                "status $status",
                NOW + parkMs,
                harness.cooldowns.entry("lane:kilo").cooldownUntilMs,
            )
            assertFalse(harness.cooldowns.entry("lane:kilo").disabled)
        }
    }

    @Test
    fun `keyless 429 park is clamped between five and sixty minutes`() {
        val tools = listOf(ToolDef("write_file", "write"))

        val tooShort = Harness()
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
            tooShort.cooldowns.entry("lane:kilo").cooldownUntilMs,
        )

        val tooLong = Harness()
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
            tooLong.cooldowns.entry("lane:kilo").cooldownUntilMs,
        )
    }

    @Test
    fun `parked lane is skipped for its other models too`() {
        val harness = Harness()
        harness.cooldowns.entry("lane:kilo").cooldownUntilMs = NOW + MINUTE
        // Next chat lane is UncloseAI, which needs model discovery first.
        harness.transport.enqueue(200, """{"data":[{"id":"hermes-x"}]}""")
        harness.transport.enqueue(200, sseReply("unclose answer"))

        val result = harness.chat(allowKeyless = true)

        assertEquals(Providers.UNCLOSEAI.id, result.providerId)
        assertEquals("hermes-x", result.model)
        assertEquals(1, result.attempts)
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
        harness.transport.enqueue(200, sseReply("kilo fallback"))
        harness.transport.enqueue(200, sseReply("kilo again"))

        val result = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals(Providers.KILO.id, result.providerId)
        // Discovery is not counted as a chat attempt.
        assertEquals(1, result.attempts)
        assertEquals(
            NOW + 30_000L,
            harness.cooldowns.entry("lane:uncloseai").cooldownUntilMs,
        )

        // The failure is cached for five minutes: even after the 30 s
        // lane park expires, no new discovery request is made yet.
        harness.now = NOW + MINUTE
        val second = harness.chat(explicit = explicit, allowKeyless = true)
        assertEquals(Providers.KILO.id, second.providerId)
        assertEquals(
            1,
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
