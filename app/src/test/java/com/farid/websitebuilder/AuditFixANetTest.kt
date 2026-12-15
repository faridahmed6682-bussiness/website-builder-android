package com.farid.websitebuilder

import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.ChatRequest
import com.farid.websitebuilder.net.CooldownStore
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.RoutedResult
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.net.ToolCall
import com.farid.websitebuilder.net.ToolDef
import java.io.IOException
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
 * Audit slice A (net): BazaarLink tool-capable, site-free parks
 * lane-scoped with a short provider park only for a
 * proxy-shaped-body 404/400 (model/invalid/context lane faults
 * fall through), thought_signature 400 repair retry + google
 * extra_content stripped for non-Gemini, direct local lanes
 * pinnable in the selector.
 *
 * No network: scripted OkHttp interceptor, fake clock, fake keys.
 */

private val FIX_A_NOW: Long =
    Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()

private class FixATransport {
    val bodies = CopyOnWriteArrayList<String>()
    val urls = CopyOnWriteArrayList<String>()
    private val script = ConcurrentLinkedQueue<Pair<Int, String>>()

    fun enqueue(status: Int, body: String) {
        script.add(status to body)
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            bodies.add(buffer.readUtf8())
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

private fun fixASse(content: String): String =
    """data: {"choices":[{"delta":{"content":"$content"}}]}""" +
        "\n\ndata: [DONE]\n\n"

private fun fixAError(message: String): String =
    """{"error":{"message":"$message"}}"""

private class FixAHarness(
    keys: Map<String, List<KeyEntry>> = emptyMap(),
) {
    val transport = FixATransport()
    val cooldowns = CooldownStore()
    var now: Long = FIX_A_NOW
    val router = Router(
        // Lane-logic tests simulate the live /api/free proxy;
        // production Auto skips site-free until it is live.
        siteFreeProxyLive = true,
        keySource = KeySource { keys[it].orEmpty() },
        cooldowns = cooldowns,
        clientFor = { provider ->
            OpenAiCompatClient(provider, transport.client, transport.client)
        },
        clock = { now },
    )

    fun chat(
        task: TaskClass = TaskClass.CHAT,
        messages: List<ChatMessage> = listOf(ChatMessage.user("hi")),
        tools: List<ToolDef> = emptyList(),
        preferFree: Boolean = true,
        allowKeyless: Boolean = true,
        maxAttempts: Int = 120,
    ): RoutedResult = runBlocking {
        router.chat(
            task = task,
            messages = messages,
            tools = tools,
            preferFree = preferFree,
            allowKeyless = allowKeyless,
            maxAttempts = maxAttempts,
            deadlineMs = 180_000L,
            idleDeadlineMs = 180_000L,
        )
    }

    /** Park every direct local lane so only site-free can run. */
    fun parkDirectLanes() {
        for (lane in listOf(
            "lane:uncloseai", "lane:pollinations", "lane:aihorde",
            "lane:kilo",
        )) {
            cooldowns.entry(lane).cooldownUntilMs = now + 3_600_000L
        }
    }
}

class AuditFixANetTest {

    @Test
    fun bazaarlinkIsToolCapableEverywhere() {
        // The site serves BazaarLink in the coding chain
        // conditionally (discovery-gated); the old chat-only
        // fence here hid a coding lane the site offers.
        assertFalse("bazaarlink" in Providers.chatOnlyServerLanes)
        for (task in listOf(TaskClass.CODING, TaskClass.PLANNING)) {
            val ref = Providers.freeChain(task)
                .first { it.model == "free:bazaarlink" }
            assertTrue(ref.supportsTools)
        }
        val chat = Providers.freeChain(TaskClass.CHAT)
            .first { it.model == "free:bazaarlink" }
        assertTrue(chat.supportsTools)
        val row = ModelCatalog.choices()
            .first { it.ref?.model == "free:bazaarlink" }
        assertTrue(row.ref!!.supportsTools)
        assertFalse(row.detail.contains("chat only, no tools"))
    }

    @Test
    fun siteFreeLaneFaultsParkOnlyThatLane() {
        // Lane 429 / 403 / 402 / 5xx on free:zai must fall
        // through to free:freeai in the same turn, not park/skip
        // all 23. (401 is proxy-auth, provider-scoped since the
        // /api/free flip — see SiteFreeWireContractTest.)
        for (status in listOf(429, 403, 402, 500)) {
            val harness = FixAHarness()
            harness.transport.enqueue(status, fixAError("lane fault"))
            harness.transport.enqueue(200, fixASse("freeai ok"))
            val result = harness.chat()
            assertEquals("$status", "free:freeai", result.model)
            assertEquals("$status", 2, harness.transport.bodies.size)
            assertFalse(
                "$status provider parked",
                harness.cooldowns.isParked(
                    "provider:site-free", FIX_A_NOW,
                ),
            )
            assertFalse(
                "$status next lane parked",
                harness.cooldowns.isParked(
                    "lane:site-free:freeai", FIX_A_NOW,
                ),
            )
        }
        // The 429 park itself is lane-scoped and persists: the
        // next turn starts at free:freeai, zai stays parked.
        val harness = FixAHarness()
        harness.transport.enqueue(429, fixAError("slow down"))
        harness.transport.enqueue(200, fixASse("one"))
        assertEquals("free:freeai", harness.chat().model)
        assertTrue(
            harness.cooldowns.isParked(
                "lane:site-free:zai", FIX_A_NOW,
            ),
        )
        harness.transport.enqueue(200, fixASse("two"))
        assertEquals("free:freeai", harness.chat().model)
        assertEquals(3, harness.transport.bodies.size)
    }

    @Test
    fun siteFreeProxy404And400ParkProviderBrieflyNot23Walks() {
        // Only a proxy-shaped BODY parks the provider: the site's
        // own unknown-/api/* 404, and a proxy-endpoint 400.
        val proxyBodies = mapOf(
            404 to "API route not found.",
            400 to "site proxy endpoint not configured",
        )
        for ((status, body) in proxyBodies) {
            val harness = FixAHarness()
            harness.parkDirectLanes()
            harness.transport.enqueue(status, fixAError(body))
            val e = assertThrows(
                NoProviderAvailableException::class.java,
            ) { harness.chat() }
            // One walk, not 23: the provider park skips the rest.
            assertEquals("$status", 1, e.attempts)
            assertEquals("$status", 1, harness.transport.bodies.size)
            val until = harness.cooldowns
                .entry("provider:site-free").cooldownUntilMs
            assertTrue("$status parked", until > FIX_A_NOW)
            // Short park (<= 60 s), and no hour-long model park.
            assertTrue("$status short", until - FIX_A_NOW <= 60_000L)
            assertFalse(
                "$status model parked",
                harness.cooldowns.isParked(
                    "model:site-free:free:zai", FIX_A_NOW,
                ),
            )
            // Still parked next turn: zero attempts, no walk.
            val e2 = assertThrows(
                NoProviderAvailableException::class.java,
            ) { harness.chat() }
            assertEquals("$status", 0, e2.attempts)
            assertEquals("$status", 1, harness.transport.bodies.size)
            // After the short park the proxy is retried.
            harness.now = FIX_A_NOW + 61_000L
            harness.transport.enqueue(200, fixASse("back"))
            assertEquals("free:zai", harness.chat().model)
        }
    }

    @Test
    fun siteFreeModelInvalidContext400404FallThroughToNextLane() {
        // Upstream lane-shaped 400/404s must NOT park the
        // provider (all 23 lanes): each falls through to
        // free:freeai in the same turn. Includes an ambiguous
        // bare "not found" (status/body do not prove the proxy
        // route is missing) and a proxy-mentioning body whose
        // model fault vetoes the proxy park.
        val cases = listOf(
            404 to "model not found",
            404 to "invalid model: glm-4.7-flash",
            400 to "invalid model",
            400 to "invalid request: messages[0] is malformed",
            400 to "invalid api key",
            400 to "context length exceeded: maximum context " +
                "length is 8192 tokens",
            404 to "context_length_exceeded",
            404 to "not found",
            404 to "proxy upstream error: model not found",
        )
        for ((status, body) in cases) {
            val harness = FixAHarness()
            harness.transport.enqueue(status, fixAError(body))
            harness.transport.enqueue(200, fixASse("freeai ok"))
            val result = harness.chat()
            assertEquals("$status $body", "free:freeai", result.model)
            assertEquals("$status $body", 2, harness.transport.bodies.size)
            assertFalse(
                "$status $body provider parked",
                harness.cooldowns.isParked(
                    "provider:site-free", FIX_A_NOW,
                ),
            )
            assertFalse(
                "$status $body next lane parked",
                harness.cooldowns.isParked(
                    "lane:site-free:freeai", FIX_A_NOW,
                ),
            )
        }
        // The lane-scoped consequence still lands: a model 404
        // model-parks only free:zai, an invalid-key 400 parks
        // only that lane — the next turn starts at free:freeai.
        val modelFault = FixAHarness()
        modelFault.transport.enqueue(404, fixAError("model not found"))
        modelFault.transport.enqueue(200, fixASse("one"))
        assertEquals("free:freeai", modelFault.chat().model)
        assertTrue(
            modelFault.cooldowns.isParked(
                "model:site-free:free:zai", FIX_A_NOW,
            ),
        )
        val invalidKey = FixAHarness()
        invalidKey.transport.enqueue(400, fixAError("invalid api key"))
        invalidKey.transport.enqueue(200, fixASse("one"))
        assertEquals("free:freeai", invalidKey.chat().model)
        assertTrue(
            invalidKey.cooldowns.isParked(
                "lane:site-free:zai", FIX_A_NOW,
            ),
        )
    }

    @Test
    fun thoughtSignature400RetriesOnceStrippedSentinel() {
        val harness = FixAHarness(
            mapOf(
                Providers.GEMINI.id to listOf(
                    KeyEntry(Providers.GEMINI.id, "fake-gemini-key-1"),
                ),
            ),
        )
        val messages = listOf(
            ChatMessage.user("build"),
            ChatMessage.assistant(
                null,
                listOf(
                    ToolCall(
                        "call_1", "list_files", "{}",
                        extraContentJson =
                            "{\"google\":{\"thought_signature\":" +
                                "\"sig-stale\"}}",
                    ),
                ),
            ),
            ChatMessage.toolResult("call_1", "files"),
        )
        harness.transport.enqueue(
            400,
            fixAError(
                "Function call is missing a thought_signature " +
                    "in functionCall parts",
            ),
        )
        harness.transport.enqueue(200, fixASse("repaired"))
        val result = harness.chat(
            task = TaskClass.CHEAP,
            messages = messages,
            tools = listOf(ToolDef("list_files", "list")),
            preferFree = false,
            allowKeyless = false,
        )
        assertEquals("repaired", result.result.content)
        assertEquals(2, harness.transport.bodies.size)
        assertTrue(harness.transport.bodies[0].contains("sig-stale"))
        // Retry: sentinel only, stale signature stripped.
        assertTrue(
            harness.transport.bodies[1]
                .contains("skip_thought_signature_validator"),
        )
        assertFalse(harness.transport.bodies[1].contains("sig-stale"))
        // Nothing parked for a history-shaped 400.
        assertFalse(
            harness.cooldowns.isParked(
                "model:gemini:gemini-3.5-flash-lite", FIX_A_NOW,
            ),
        )
    }

    @Test
    fun thoughtSignatureRetryIsOnceOnly() {
        val harness = FixAHarness(
            mapOf(
                Providers.GEMINI.id to listOf(
                    KeyEntry(Providers.GEMINI.id, "fake-gemini-key-1"),
                ),
            ),
        )
        val messages = listOf(
            ChatMessage.user("build"),
            ChatMessage.assistant(
                null,
                listOf(
                    ToolCall(
                        "call_1", "list_files", "{}",
                        extraContentJson =
                            "{\"google\":{\"thought_signature\":" +
                                "\"sig-stale\"}}",
                    ),
                ),
            ),
            ChatMessage.toolResult("call_1", "files"),
        )
        harness.transport.enqueue(
            400, fixAError("invalid thought_signature"),
        )
        harness.transport.enqueue(
            400, fixAError("invalid thought_signature"),
        )
        // Budget of 2: original + one repair retry, no third send
        // of the same candidate.
        assertThrows(NoProviderAvailableException::class.java) {
            harness.chat(
                task = TaskClass.CHEAP,
                messages = messages,
                tools = listOf(ToolDef("list_files", "list")),
                preferFree = false,
                allowKeyless = false,
                maxAttempts = 2,
            )
        }
        assertEquals(2, harness.transport.bodies.size)
    }

    @Test
    fun googleExtraContentStrippedForNonGemini() {
        fun bodyFor(
            providerId: String,
            repair: Boolean = false,
        ): String {
            val transport = FixATransport()
            transport.enqueue(200, fixASse("done"))
            val provider = Providers.byId(providerId)!!
            val client = OpenAiCompatClient(
                provider, transport.client, transport.client,
            )
            runBlocking {
                client.streamSuspend(
                    ChatRequest(
                        model = "m",
                        messages = listOf(
                            ChatMessage.user("build"),
                            ChatMessage.assistant(
                                null,
                                listOf(
                                    ToolCall(
                                        "call_1", "list_files", "{}",
                                        extraContentJson =
                                            "{\"google\":{" +
                                                "\"thought_signature\":" +
                                                "\"sig-real\"}," +
                                                "\"other\":\"keep-me\"}",
                                    ),
                                ),
                            ),
                            ChatMessage.toolResult("call_1", "files"),
                        ),
                        tools = listOf(ToolDef("list_files", "list")),
                        repairThoughtSignatures = repair,
                    ),
                    apiKey = "fake-key-1",
                )
            }
            return transport.bodies.single()
        }
        // Non-Gemini: google payload gone, other opaque keys kept.
        val groq = bodyFor(Providers.GROQ.id)
        assertFalse(groq.contains("thought_signature"))
        assertFalse(groq.contains("sig-real"))
        assertFalse(groq.contains("\"google\""))
        assertTrue(groq.contains("keep-me"))
        // Repair retry on non-Gemini: no extra_content at all.
        val repaired = bodyFor(Providers.GROQ.id, repair = true)
        assertFalse(repaired.contains("extra_content"))
        assertFalse(repaired.contains("keep-me"))
        // Gemini normal: real signature still echoes verbatim.
        val gemini = bodyFor(Providers.GEMINI.id)
        assertTrue(gemini.contains("sig-real"))
        assertTrue(gemini.contains("keep-me"))
    }

    @Test
    fun directLocalLanesArePinnable() {
        val kilo = ModelCatalog.chatPin(
            Providers.KILO.id, "kilo-auto/free",
        )
        assertEquals(Providers.KILO.id, kilo?.providerId)
        assertEquals(
            Providers.UNCLOSEAI.id,
            ModelCatalog.chatPin(Providers.UNCLOSEAI.id, "")
                ?.providerId,
        )
        assertEquals(
            Providers.POLLINATIONS.id,
            ModelCatalog.chatPin(
                Providers.POLLINATIONS.id, "openai-fast",
            )?.providerId,
        )
        assertEquals(
            Providers.AI_HORDE.id,
            ModelCatalog.chatPin(Providers.AI_HORDE.id, "")
                ?.providerId,
        )
        // Server pin still resolves to the proxy row, distinct
        // from the direct row of the same lane.
        assertEquals(
            Providers.SITE_FREE.id,
            ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:kilo")
                ?.providerId,
        )
        assertTrue(
            ModelCatalog.headerLabel(Providers.KILO.id, "kilo-auto/free")
                .endsWith("· direct"),
        )
    }
}
