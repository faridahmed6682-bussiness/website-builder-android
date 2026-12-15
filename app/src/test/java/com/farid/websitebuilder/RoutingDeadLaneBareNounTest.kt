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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NO-GO routing fixes:
 * 1. The 24 site-free proxy lanes are known-dead until the site
 *    serves /api/free: Auto candidates skip them (they headed
 *    every free chain), the selector keeps pending labels, and
 *    an explicit pin may still try exactly that one lane.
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

    private fun router(transport: Transport) = Router(
        // Production default: siteFreeProxyLive = false.
        keySource = KeySource { emptyList() },
        clientFor = { provider ->
            OpenAiCompatClient(provider, transport.client, transport.client)
        },
    )

    @Test
    fun siteFreeProxyIsNotLiveYet() {
        assertFalse(Providers.SITE_FREE_PROXY_LIVE)
    }

    @Test
    fun autoChatSkipsDeadSiteFreeLanes() {
        val transport = Transport()
        val result = runBlocking {
            router(transport).chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }
        assertEquals(0, transport.apiFreeRequests())
        assertTrue(result.providerId != Providers.SITE_FREE.id)
    }

    @Test
    fun autoCodingSkipsDeadSiteFreeLanes() {
        val transport = Transport()
        val result = runBlocking {
            router(transport).chat(
                task = TaskClass.CODING,
                messages = listOf(ChatMessage.user("build a website")),
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }
        // Direct Kilo is the keyless coding fallback, not the
        // 13 tool-capable dead proxy lanes ahead of it.
        assertEquals(0, transport.apiFreeRequests())
        assertEquals(Providers.KILO.id, result.providerId)
    }

    @Test
    fun explicitSiteFreePinMayStillTryThatOneLane() {
        val transport = Transport()
        val result = runBlocking {
            router(transport).chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                explicit = ModelRef(Providers.SITE_FREE.id, "free:zai"),
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }
        assertEquals(Providers.SITE_FREE.id, result.providerId)
        assertEquals("free:zai", result.model)
        assertEquals(1, transport.apiFreeRequests())
        assertEquals(1, transport.urls.size)
    }

    @Test
    fun failedSiteFreePinDoesNotWalkOtherDeadLanes() {
        val transport = Transport(500)
        val result = runBlocking {
            router(transport).chat(
                task = TaskClass.CHAT,
                messages = listOf(ChatMessage.user("hi")),
                explicit = ModelRef(Providers.SITE_FREE.id, "free:zai"),
                preferFree = true,
                allowKeyless = true,
                deadlineMs = 180_000L,
                idleDeadlineMs = 180_000L,
            )
        }
        // Exactly the pinned lane was tried on the dead proxy;
        // fallback went to direct lanes, not free:freeai etc.
        assertEquals(1, transport.apiFreeRequests())
        assertTrue(result.providerId != Providers.SITE_FREE.id)
    }

    @Test
    fun selectorKeepsPendingSiteFreeRows() {
        val rows = ModelCatalog.choices().filter {
            it.ref?.providerId == Providers.SITE_FREE.id
        }
        assertEquals(24, rows.size)
        assertTrue(rows.all { "pending" in it.detail })
        assertTrue(rows.all { "site proxy pending" in it.title })
        assertNotNull(
            ModelCatalog.chatPin(Providers.SITE_FREE.id, "free:zai"),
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
