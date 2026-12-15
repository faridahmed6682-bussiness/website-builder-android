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
 * Audit slice A (net): BazaarLink chat-only, site-free parks
 * lane-scoped with a short provider park only for proxy
 * 404/400, thought_signature 400 repair retry + google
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
    fun bazaarlinkIsChatOnlyEverywhere() {
        assertTrue("bazaarlink" in Providers.chatOnlyServerLanes)
        for (task in listOf(TaskClass.CODING, TaskClass.PLANNING)) {
            assertFalse(
                Providers.freeChain(task)
                    .any { it.model == "free:bazaarlink" },
            )
        }
        val chat = Providers.freeChain(TaskClass.CHAT)
            .first { it.model == "free:bazaarlink" }
        assertFalse(chat.supportsTools)
        val row = ModelCatalog.choices()
            .first { it.ref?.model == "free:bazaarlink" }
        assertFalse(row.ref!!.supportsTools)
        assertTrue(row.detail.contains("chat only, no tools"))
    }

    @Test
    fun siteFreeLaneFaultsParkOnlyThatLane() {
        // 429 / 401 / 402 / 5xx on free:zai must fall through to
        // free:freeai in the same turn, not park/skip all 24.
        for (status in listOf(429, 401, 403, 402, 500)) {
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
    fun siteFreeProxy404And400ParkProviderBrieflyNot24Walks() {
        for (status in listOf(404, 400)) {
            val harness = FixAHarness()
            harness.parkDirectLanes()
            harness.transport.enqueue(status, fixAError("not found"))
            val e = assertThrows(
                NoProviderAvailableException::class.java,
            ) { harness.chat() }
            // One walk, not 24: the provider park skips the rest.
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
