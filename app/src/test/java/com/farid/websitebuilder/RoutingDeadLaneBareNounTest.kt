package com.farid.websitebuilder

import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Site-free flip + bare-noun routing:
 * 1. /api/free verified live 2026-12-15 (unauthenticated POST
 *    401, not 404; /api/free-tier/status 200): Auto includes
 *    the 23 site-free lanes while signed in, skips them signed
 *    out (the proxy 401s without pairing/token; direct lanes
 *    serve), the selector labels them live, and an explicit
 *    pin may still try one signed out.
 * 2. classifyPrompt: a bare coding noun / Bengali statement /
 *    URL alone is chat, not CODING/Hydrogen — CODING requires a
 *    build/change verb or own-code context.
 *
 * No network: scripted OkHttp interceptor, no keys.
 */
class RoutingDeadLaneBareNounTest {

    private class Transport(vararg statuses: Int) {
        val urls = CopyOnWriteArrayList<String>()
        private val script = ConcurrentLinkedQueue(statuses.toList())
        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                urls.add(request.url.toString())
                val status = script.poll() ?: 200
                val body = if (status in 200..299) {
                    "data: {\"choices\":[{\"delta\":" +
                        "{\"content\":\"ok\"}}]}\n\n" +
                        "data: [DONE]\n\n"
                } else {
                    "{\"error\":{\"message\":\"boom\"}}"
                }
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

        fun apiFreeRequests(): Int = urls.count { "/api/free" in it }
    }

    private fun router(
        transport: Transport,
        signedIn: Boolean = true,
    ) = Router(
        // Production defaults: proxy live; sign-in supplied here.
        keySource = KeySource { emptyList() },
        clientFor = { provider ->
            OpenAiCompatClient(provider, transport.client, transport.client)
        },
        siteFreeSignedIn = { signedIn },
    )

    private fun chat(
        transport: Transport,
        task: TaskClass = TaskClass.CHAT,
        signedIn: Boolean = true,
        explicit: ModelRef? = null,
    ) = runBlocking {
        router(transport, signedIn).chat(
            task = task,
            messages = listOf(ChatMessage.user("hi")),
            explicit = explicit,
            preferFree = true,
            allowKeyless = true,
            deadlineMs = 180_000L,
            idleDeadlineMs = 180_000L,
        )
    }

    @Test
    fun siteFreeProxyIsLive() {
        assertTrue(Providers.SITE_FREE_PROXY_LIVE)
    }

    @Test
    fun autoChatUsesLiveSiteFreeFirst() {
        val transport = Transport()
        val result = chat(transport)
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(1, transport.apiFreeRequests())
    }

    @Test
    fun autoCodingUsesLiveSiteFreeToolLane() {
        val transport = Transport()
        val result = chat(transport, task = TaskClass.CODING)
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(1, transport.apiFreeRequests())
    }

    @Test
    fun signedOutAutoSkipsSiteFree() {
        val chatTransport = Transport()
        val chatResult = chat(chatTransport, signedIn = false)
        assertEquals(0, chatTransport.apiFreeRequests())
        assertTrue(chatResult.providerId != Providers.SITE_FREE.id)

        val codingTransport = Transport()
        val codingResult = chat(
            codingTransport, task = TaskClass.CODING, signedIn = false,
        )
        // Direct Kilo is the signed-out keyless coding fallback.
        assertEquals(0, codingTransport.apiFreeRequests())
        assertEquals(Providers.KILO.id, codingResult.providerId)
    }

    @Test
    fun explicitSiteFreePinMayStillTrySignedOut() {
        val transport = Transport()
        val result = chat(
            transport,
            signedIn = false,
            explicit = ModelRef(Providers.SITE_FREE.id, "free:zai"),
        )
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(1, transport.apiFreeRequests())
        assertEquals(1, transport.urls.size)
    }

    @Test
    fun failedSiteFreeLaneFallsThroughToNextLane() {
        val transport = Transport(500)
        val result = chat(
            transport,
            explicit = ModelRef(Providers.SITE_FREE.id, "free:zai"),
        )
        // Lane fault: next server lane serves, not a provider park.
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:freeai", result.model)
        assertEquals(2, transport.apiFreeRequests())
    }

    @Test
    fun selectorListsLiveSiteFreeRows() {
        val rows = ModelCatalog.choices().filter {
            it.ref?.providerId == Providers.SITE_FREE.id
        }
        assertEquals(23, rows.size)
        assertTrue(rows.all { "live" in it.detail })
        assertTrue(rows.none { "pending" in it.detail })
        assertTrue(rows.none { "pending" in it.title })
        assertNotNull(
            ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:zai"),
        )
        // Morph removed (billing-locked): stale pin routes Auto.
        assertNull(
            ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:morph"),
        )
        assertFalse(
            Providers.isFreeModel(Providers.SITE_FREE.id, "free:morph"),
        )
    }

    @Test
    fun bareCodingNounsAndUrlAloneAreChat() {
        val chat = listOf(
            "my shop opens at 9",
            "আমার দোকান সকাল ৯টায় খোলে",
            "আমার ওয়েবসাইট আছে",
            "দোকানটা আজ বন্ধ",
            "অ্যাপটা ভালো লাগছে",
            "my app is popular",
            "this game is fun",
            "the website is down",
            "my building opens at 9",
            "https://example.com",
            "https://example.com/index.html",
            "www.example.com",
            "example.com",
            "explain https://example.com",
            "write a report summary",
            "make tea",
            "কীভাবে চা বানাবো?",
        )
        for (prompt in chat) {
            assertEquals(
                prompt, TaskClass.CHAT, Providers.classifyPrompt(prompt),
            )
        }
    }

    @Test
    fun buildVerbOrOwnCodeContextIsCoding() {
        val coding = listOf(
            "build a shop website",
            "ওয়েবসাইট বানাও",
            "দোকানের জন্য একটা ওয়েবসাইট তৈরি করো",
            "ওয়েবসাইট কীভাবে বানাবো?",
            "add a button to the form",
            "update the dashboard pages",
            "make a website",
            "write code",
            "fix it",
            "deploy it",
            "ঠিক করো",
            "github-এ পুশ করো",
            "clone example.com and build it",
            "build a website like https://example.com",
            "explain this code",
            "আমার কোডটা দেখো",
            "MainActivity.kt",
            "অ্যাপ কেন crash করে?",
            "কোড কেন কাজ করে না?",
        )
        for (prompt in coding) {
            assertEquals(
                prompt, TaskClass.CODING, Providers.classifyPrompt(prompt),
            )
        }
    }
}
