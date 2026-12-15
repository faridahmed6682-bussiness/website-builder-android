package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.MemoryPrefs
import com.farid.websitebuilder.net.ChatMessage
import com.farid.websitebuilder.net.KeyEntry
import com.farid.websitebuilder.net.KeySource
import com.farid.websitebuilder.net.LocalKeyRefusalException
import com.farid.websitebuilder.net.OpenAiCompatClient
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import com.farid.websitebuilder.net.Usage
import com.farid.websitebuilder.net.UsageParser
import com.farid.websitebuilder.ui.buildUsageReport
import com.farid.websitebuilder.ui.usageModelLabel
import com.farid.websitebuilder.ui.usageProviderLabel
import com.farid.websitebuilder.ui.usageTokenLine
import com.farid.websitebuilder.usage.UsageAttempt
import com.farid.websitebuilder.usage.UsageBucket
import com.farid.websitebuilder.usage.UsageSnapshot
import com.farid.websitebuilder.usage.UsageStore
import com.farid.websitebuilder.usage.UsageTotals
import com.farid.websitebuilder.usage.aggregateUsage
import com.farid.websitebuilder.usage.decodeUsageAttribution
import com.farid.websitebuilder.usage.normalizeOwnerScope
import com.farid.websitebuilder.usage.sanitizeUsageId
import com.farid.websitebuilder.usage.usageReportIsPartial
import java.io.IOException
import java.lang.reflect.Proxy
import java.time.Instant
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice S10: per-attempt token usage — parser aliases/merge,
 * encrypted store aggregation + site-free attribution decode,
 * Router-seam recording (failed attempts included, local
 * refusals excluded), and the dashboard's token/coverage lines.
 * All key values are obviously fake fixtures.
 */
class UsageTokensS10Test {

    // 2026-01-15T12:00Z == 04:00 PST on 2026-01-15.
    private val now: Long =
        Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()

    // -------------------------------------------------------- parser

    @Test
    fun `parser reads alias shapes`() {
        val anthropic = UsageParser.parse(
            mapOf(
                "input_tokens" to 100,
                "cache_creation_input_tokens" to 10,
                "cache_read_input_tokens" to 5,
                "output_tokens" to 40,
            ),
        )!!
        // Cache tokens are billed input on this shape.
        assertEquals(115, anthropic.promptTokens)
        assertEquals(40, anthropic.completionTokens)
        assertNull(anthropic.totalTokens)

        val gemini = UsageParser.parse(
            mapOf(
                "promptTokenCount" to 200,
                "candidatesTokenCount" to 50,
                "thoughtsTokenCount" to 30,
                "totalTokenCount" to 280,
            ),
        )!!
        // Thoughts fold into completion so parts reconcile.
        assertEquals(200, gemini.promptTokens)
        assertEquals(80, gemini.completionTokens)
        assertEquals(280, gemini.totalTokens)

        val strings = UsageParser.parse(
            mapOf(
                "prompt_tokens" to "123",
                "completion_tokens" to "7",
                "total_tokens" to "130",
            ),
        )!!
        assertEquals(123, strings.promptTokens)
        assertEquals(130, strings.totalTokens)
    }

    @Test
    fun `parser clamps hostile counts`() {
        val usage = UsageParser.parse(
            mapOf(
                "prompt_tokens" to 9_999_999_999_999L,
                "completion_tokens" to -5,
                "total_tokens" to Double.NaN,
            ),
        )!!
        assertEquals(Int.MAX_VALUE, usage.promptTokens)
        assertEquals(0, usage.completionTokens)
        assertNull(usage.totalTokens)
        assertNull(UsageParser.parse("not a map"))
        assertNull(UsageParser.parse(null))
    }

    @Test
    fun `parser merges split reports field-wise`() {
        val early = Usage(promptTokens = 100)
        val late = Usage(completionTokens = 25, totalTokens = 125)
        assertEquals(
            Usage(100, 25, 125),
            UsageParser.merge(early, late),
        )
        // A zeroed trailer never wipes real counts.
        assertEquals(
            Usage(100, 25, 125),
            UsageParser.merge(
                Usage(100, 25, 125),
                Usage(0, 0, 0),
            ),
        )
        // A zero placeholder first, real counts later: real wins.
        assertEquals(
            Usage(100, 25, 125),
            UsageParser.merge(Usage(0, 0, 0), Usage(100, 25, 125)),
        )
        assertEquals(early, UsageParser.merge(early, null))
        assertEquals(late, UsageParser.merge(null, late))
        assertNull(UsageParser.merge(null, null))
    }

    @Test
    fun `parser finds usage in error and choice shapes`() {
        val fromError = UsageParser.fromChunk(
            mapOf(
                "error" to mapOf(
                    "message" to "boom",
                    "usage" to mapOf(
                        "input_tokens" to 10,
                        "output_tokens" to 2,
                    ),
                ),
            ),
        )!!
        assertEquals(10, fromError.promptTokens)
        assertEquals(2, fromError.completionTokens)

        val fromChoice = UsageParser.fromChunk(
            mapOf(
                "choices" to listOf(
                    mapOf(
                        "usage" to mapOf("total_tokens" to 42),
                    ),
                ),
                "usageMetadata" to mapOf(
                    "promptTokenCount" to 40,
                    "candidatesTokenCount" to 2,
                ),
            ),
        )!!
        assertEquals(40, fromChoice.promptTokens)
        assertEquals(2, fromChoice.completionTokens)
        assertEquals(42, fromChoice.totalTokens)

        assertNull(
            UsageParser.fromChunk(mapOf("choices" to emptyList<Any>())),
        )
    }

    // ---------------------------------------------------- attribution

    @Test
    fun `site-free attempts decode to the upstream lane`() {
        assertEquals(
            "zai" to "glm-4.7-flash",
            decodeUsageAttribution(
                "site-free", "free:zai", "glm-4.7-flash",
            ),
        )
        // No upstream model reported: keep the lane id as model.
        assertEquals(
            "zai" to "free:zai",
            decodeUsageAttribution("site-free", "free:zai", null),
        )
        // A bogus lane id stays attributed to the proxy, and
        // the model is restricted to the safe charset.
        assertEquals(
            "site-free" to "free:Not-A-Lane",
            decodeUsageAttribution(
                "site-free", "free:Not A Lane!", null,
            ),
        )
        // Kilo serving openrouter/free is Kilo usage, not the
        // user's OpenRouter key usage.
        assertEquals(
            "kilo" to "openrouter/free",
            decodeUsageAttribution(
                "kilo", "openrouter/free", "some/model:free",
            ),
        )
        // Discovery lane: blank request model, reported fills in.
        assertEquals(
            "uncloseai" to "rotating-model",
            decodeUsageAttribution("uncloseai", "", "rotating-model"),
        )
        assertEquals("Z.ai (free)", usageProviderLabel("zai"))
        assertEquals(
            "Gemini",
            usageProviderLabel(Providers.GEMINI.id),
        )
        assertEquals(
            "Z.ai (free)",
            usageModelLabel("zai", "free:zai"),
        )
        assertEquals(
            "(model not reported)",
            usageModelLabel("kilo", ""),
        )
    }

    // ---------------------------------------------------------- store

    private fun attempt(
        providerId: String = "gemini",
        model: String = "gemini-3.5-flash-lite",
        keyId: String? = "key-1",
        usage: Usage? = Usage(100, 25, 125),
        success: Boolean = true,
        atMs: Long = now,
        responseModel: String? = null,
    ) = UsageAttempt(
        providerId = providerId,
        model = model,
        responseModel = responseModel,
        keyId = keyId,
        usage = usage,
        success = success,
        atMs = atMs,
    )

    @Test
    fun `store aggregates attempts with coverage`() {
        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(attempt())
        // Failed attempt with reported tokens still counts.
        store.record(
            attempt(usage = Usage(10, 0, 10), success = false),
        )
        // Attempt with no reported tokens: coverage denominator.
        store.record(attempt(usage = null, success = false))
        // Zero-only usage is not a report.
        store.record(attempt(usage = Usage(0, 0, 0)))
        // Keyless lane, separate bucket.
        store.record(
            attempt(
                providerId = "kilo",
                model = "kilo-auto/free",
                keyId = null,
                usage = Usage(5, 5, null),
            ),
        )

        val snapshot = store.loadToday(now)
        assertFalse(snapshot.loadFailed)
        assertEquals("2026-01-15", snapshot.day)
        val aggregation = aggregateUsage(snapshot.buckets)
        assertEquals(5L, aggregation.total.attempts)
        assertEquals(3L, aggregation.total.reportedAttempts)
        assertEquals(2L, aggregation.total.failedAttempts)
        assertEquals(115L, aggregation.total.promptTokens)
        assertEquals(30L, aggregation.total.completionTokens)
        // Kilo total fell back to prompt+completion.
        assertEquals(145L, aggregation.total.totalTokens)
        assertEquals(60, aggregation.total.coveragePercent)
        assertFalse(aggregation.total.isComplete)

        val gemini = aggregation.byProvider
            .single { it.providerId == "gemini" }
        assertEquals(4L, gemini.totals.attempts)
        val byKey = aggregation.byKey.single()
        assertEquals("key-1", byKey.keyId)
        assertEquals(135L, byKey.totals.totalTokens)
        val byModel = aggregation.byModel
            .single { it.providerId == "kilo" }
        assertEquals("kilo-auto/free", byModel.model)
        assertNull(byModel.keyId)
    }

    @Test
    fun `store decodes site-free and persists across instances`() {
        val prefs = MemoryPrefs()
        UsageStore { prefs }.record(
            attempt(
                providerId = "site-free",
                model = "free:zai",
                keyId = null,
                usage = Usage(7, 3, 10),
                responseModel = "glm-4.7-flash",
            ),
        )
        val bucket = UsageStore { prefs }.loadToday(now)
            .buckets.single()
        assertEquals("zai", bucket.providerId)
        assertEquals("glm-4.7-flash", bucket.model)
        assertNull(bucket.keyId)
        assertEquals(10L, bucket.totalTokens)
    }

    @Test
    fun `store prunes old days`() {
        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(attempt(atMs = now - 30L * 24 * 3600 * 1000))
        store.record(attempt())
        // The 30-day-old bucket was pruned on the second record.
        assertEquals(1, store.loadToday(now).buckets.size)
        assertTrue(
            store.loadToday(now - 30L * 24 * 3600 * 1000)
                .buckets.isEmpty(),
        )
        // A backdated attempt after today exists must neither
        // prune today's bucket nor resurrect the old day.
        store.record(attempt(atMs = now - 30L * 24 * 3600 * 1000))
        assertEquals(1, store.loadToday(now).buckets.size)
        assertTrue(
            store.loadToday(now - 30L * 24 * 3600 * 1000)
                .buckets.isEmpty(),
        )
    }

    @Test
    fun `corrupt blob is unknown and never overwritten`() {
        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(attempt())
        val variants = listOf(
            "{corrupt",
            "",
            // Unknown future version: preserve, do not downgrade.
            "{\"v\":99,\"buckets\":[]}",
            // One malformed row poisons the blob, not just itself.
            "{\"v\":2,\"buckets\":[{\"day\":\"nope\"}]," +
                "\"dropped\":[]}",
            // Inconsistent counters are corrupt, not clamped away.
            "{\"v\":2,\"buckets\":[{\"day\":\"2026-01-15\"," +
                "\"owner\":\"\",\"provider\":\"gemini\"," +
                "\"model\":\"m\",\"key\":null,\"attempts\":1," +
                "\"reported\":2,\"partial\":0,\"failed\":0," +
                "\"prompt\":1,\"completion\":1,\"total\":2," +
                "\"lastAt\":1}],\"dropped\":[]}",
        )
        for (blob in variants) {
            prefs.edit()
                .putString(UsageStore.KEY_BUCKETS, blob)
                .commit()
            val snapshot = store.loadToday(now)
            assertTrue(snapshot.loadFailed)
            assertTrue(snapshot.corrupt)
            assertTrue(snapshot.buckets.isEmpty())
            assertFalse(snapshot.isComplete)
            // Recording must not overwrite the corrupt blob.
            store.record(attempt())
            assertEquals(
                blob,
                prefs.getString(UsageStore.KEY_BUCKETS, null),
            )
        }
    }

    @Test
    fun `store load failure is unknown and never overwritten`() {
        var editCalls = 0
        val throwing = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> throw RuntimeException("decrypt")
                "edit" -> {
                    editCalls++
                    throw RuntimeException("decrypt")
                }
                else -> null
            }
        } as SharedPreferences
        val store = UsageStore { throwing }
        val snapshot = store.loadToday(now)
        assertTrue(snapshot.loadFailed)
        assertTrue(snapshot.buckets.isEmpty())
        // Record must not throw and must not write over a store
        // that may recover.
        store.record(attempt())
        assertEquals(0, editCalls)
    }

    @Test
    fun `aggregation groups and sorts purely`() {
        val buckets = listOf(
            UsageBucket(
                day = "2026-01-15", providerId = "groq",
                model = "m1", keyId = "k1",
                attempts = 2, reportedAttempts = 2,
                promptTokens = 10, completionTokens = 10,
                totalTokens = 20,
            ),
            UsageBucket(
                day = "2026-01-15", providerId = "groq",
                model = "m2", keyId = "k1",
                attempts = 1, reportedAttempts = 0,
                failedAttempts = 1,
            ),
            UsageBucket(
                day = "2026-01-15", providerId = "kilo",
                model = "kilo-auto/free", keyId = null,
                attempts = 3, reportedAttempts = 3,
                promptTokens = 90, completionTokens = 10,
                totalTokens = 100,
            ),
        )
        val aggregation = aggregateUsage(buckets)
        assertEquals(
            listOf("kilo", "groq"),
            aggregation.byProvider.map { it.providerId },
        )
        assertEquals(6L, aggregation.total.attempts)
        assertEquals(83, aggregation.total.coveragePercent)
        // Keyless rows never appear in the per-key grouping.
        assertEquals(
            listOf("k1"),
            aggregation.byKey.map { it.keyId },
        )
        assertEquals(3L, aggregation.byKey.single().totals.attempts)
        assertNull(UsageTotals().coveragePercent)
    }

    // ------------------------------------------------- F10 hardening

    @Test
    fun `buckets are account scoped and quarantined on switch`() {
        val prefs = MemoryPrefs()
        var owner: String? = "alice-uid"
        val store = UsageStore(ownerScopeProvider = { owner }) { prefs }
        store.record(attempt())
        // The raw scope/uid is never persisted, only its hash.
        val raw = prefs.getString(UsageStore.KEY_BUCKETS, null)!!
        assertFalse(raw.contains("alice"))
        assertEquals(
            normalizeOwnerScope("alice-uid"),
            store.loadToday(now).buckets.single().ownerHash,
        )

        // Another account sees none of Alice's usage; it is
        // quarantined, not merged or deleted.
        owner = "bob-uid"
        val bobEmpty = store.loadToday(now)
        assertTrue(bobEmpty.buckets.isEmpty())
        assertEquals(1, bobEmpty.quarantinedBuckets)
        // Same provider/model/key under Bob is a separate bucket.
        store.record(attempt(usage = Usage(1, 1, 2)))
        assertEquals(
            2L,
            aggregateUsage(store.loadToday(now).buckets)
                .total.totalTokens,
        )
        // Alice's bucket is restored intact on her return.
        owner = "alice-uid"
        val alice = store.loadToday(now)
        assertEquals(125L, alice.buckets.single().totalTokens)
        assertEquals(1, alice.quarantinedBuckets)
        // Signed out is its own scope too.
        owner = ""
        assertTrue(store.loadToday(now).buckets.isEmpty())
        assertEquals(2, store.loadToday(now).quarantinedBuckets)
    }

    @Test
    fun `unresolvable account scope records nothing and reads unknown`() {
        val prefs = MemoryPrefs()
        val store = UsageStore(ownerScopeProvider = { null }) { prefs }
        store.record(attempt())
        assertNull(prefs.getString(UsageStore.KEY_BUCKETS, null))
        val snapshot = store.loadToday(now)
        assertTrue(snapshot.loadFailed)
        assertFalse(snapshot.corrupt)
        assertTrue(snapshot.buckets.isEmpty())
    }

    @Test
    fun `legacy v1 buckets quarantine from signed-in accounts`() {
        val prefs = MemoryPrefs()
        // A v1 blob: no owner, no partial count.
        prefs.edit().putString(
            UsageStore.KEY_BUCKETS,
            "{\"v\":1,\"buckets\":[{\"day\":\"2026-01-15\"," +
                "\"provider\":\"gemini\",\"model\":\"m\"," +
                "\"key\":\"key-1\",\"attempts\":2,\"reported\":2," +
                "\"failed\":0,\"prompt\":100,\"completion\":25," +
                "\"total\":125,\"lastAt\":1}]}",
        ).commit()
        // Signed out: visible, but reported attempts count as
        // partial (v1 never recorded completeness) — a floor.
        val signedOut = UsageStore { prefs }.loadToday(now)
        assertEquals(1, signedOut.buckets.size)
        val totals = aggregateUsage(signedOut.buckets).total
        assertEquals(2L, totals.partialAttempts)
        assertFalse(totals.isComplete)
        assertFalse(signedOut.isComplete)
        // Signed in: never claimed by an account it may not
        // belong to.
        val signedIn = UsageStore(
            ownerScopeProvider = { "alice-uid" },
        ) { prefs }.loadToday(now)
        assertTrue(signedIn.buckets.isEmpty())
        assertEquals(1, signedIn.quarantinedBuckets)
    }

    @Test
    fun `partial token reports break completeness`() {
        assertTrue(usageReportIsPartial(Usage(100, null, null)))
        assertTrue(usageReportIsPartial(Usage(null, 25, 125)))
        assertTrue(usageReportIsPartial(Usage(100, 25, 200)))
        assertTrue(usageReportIsPartial(Usage(100, 25, 50)))
        assertFalse(usageReportIsPartial(Usage(100, 25, 125)))
        assertFalse(usageReportIsPartial(Usage(100, 25, null)))
        assertFalse(usageReportIsPartial(Usage(0, 0, 0)))
        assertFalse(usageReportIsPartial(null))

        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(attempt(usage = Usage(100, null, null)))
        // A reported total below the parts never understates.
        store.record(attempt(usage = Usage(100, 25, 50)))
        val snapshot = store.loadToday(now)
        val totals = aggregateUsage(snapshot.buckets).total
        assertEquals(2L, totals.reportedAttempts)
        assertEquals(2L, totals.partialAttempts)
        assertEquals(225L, totals.totalTokens)
        assertEquals(100, totals.coveragePercent)
        assertEquals(0, totals.completeCoveragePercent)
        assertFalse(totals.isComplete)
        assertFalse(snapshot.isComplete)
    }

    @Test
    fun `bucket cap evicts oldest and surfaces dropped attempts`() {
        val prefs = MemoryPrefs()
        val store = UsageStore(maxBuckets = 3) { prefs }
        // Oldest bucket carries two attempts.
        store.record(attempt(model = "m-old", atMs = now))
        store.record(attempt(model = "m-old", atMs = now + 1))
        store.record(attempt(model = "m-mid", atMs = now + 2))
        store.record(attempt(model = "m-new", atMs = now + 3))
        // The cap is full: a fourth model evicts the oldest
        // bucket instead of silently dropping the new attempt.
        store.record(attempt(model = "m-fourth", atMs = now + 4))
        val snapshot = store.loadToday(now)
        assertEquals(
            setOf("m-mid", "m-new", "m-fourth"),
            snapshot.buckets.map { it.model }.toSet(),
        )
        assertEquals(2L, snapshot.droppedAttempts)
        assertFalse(snapshot.droppedUnknown)
        assertFalse(snapshot.isComplete)
        // The dropped tally persists across instances and
        // reaches the dashboard report.
        val report = buildUsageReport(
            statuses = emptyList(),
            health = HealthSnapshot(),
            nowMs = now,
            tokenUsage = UsageStore(maxBuckets = 3) { prefs }
                .loadToday(now),
        )
        assertEquals(2L, report.tokenDroppedAttempts)
        assertFalse(report.tokenCorrupt)
        // Updating an existing bucket at the cap evicts nothing.
        store.record(attempt(model = "m-fourth", atMs = now + 5))
        assertEquals(2L, store.loadToday(now).droppedAttempts)
        assertEquals(3, store.loadToday(now).buckets.size)
    }

    @Test
    fun `cap eviction prefers quarantined rows and tallies per account`() {
        val prefs = MemoryPrefs()
        var owner: String? = "alice-uid"
        val store = UsageStore(
            ownerScopeProvider = { owner },
            maxBuckets = 2,
        ) { prefs }
        store.record(attempt(model = "m-a1", atMs = now))
        store.record(attempt(model = "m-a2", atMs = now + 1))
        // Bob's first bucket evicts Alice's oldest (quarantined
        // rows go before today's current-account rows).
        owner = "bob-uid"
        store.record(attempt(model = "m-b1", atMs = now + 2))
        val bob = store.loadToday(now)
        assertEquals(listOf("m-b1"), bob.buckets.map { it.model })
        assertEquals(0L, bob.droppedAttempts)
        // The loss is tallied under Alice's scope, surfaced
        // when she returns — not leaked into Bob's dashboard.
        owner = "alice-uid"
        val alice = store.loadToday(now)
        assertEquals(listOf("m-a2"), alice.buckets.map { it.model })
        assertEquals(1L, alice.droppedAttempts)
    }

    @Test
    fun `model charset strips bidi controls and spaces`() {
        assertEquals(
            "gemini-evil-model",
            sanitizeUsageId("gemini\u202Eevil\u200B model", 256),
        )
        assertEquals(
            "meta-llama/llama-3.3-70b:free",
            sanitizeUsageId("meta-llama/llama-3.3-70b:free", 256),
        )
        assertEquals(
            "gemini" to "bad-model-name",
            decodeUsageAttribution(
                "gemini", "bad\u0007 model\tname", null,
            ),
        )
        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(
            attempt(model = "evil\u202Emodel name", keyId = "k\u200B1"),
        )
        val bucket = store.loadToday(now).buckets.single()
        assertEquals("evil-model-name", bucket.model)
        assertEquals("k-1", bucket.keyId)
        assertEquals(
            "(model not reported)",
            usageModelLabel("gemini", "\u202E\u200B"),
        )
    }

    // --------------------------------------------------- Router seam

    private class ScriptedTransport {
        private class Scripted(
            val status: Int,
            val body: String,
            val failure: IOException?,
        )

        val requests = CopyOnWriteArrayList<String>()
        private val script = ConcurrentLinkedQueue<Scripted>()

        fun enqueue(status: Int, body: String) {
            script.add(Scripted(status, body, null))
        }

        fun enqueueFailure(failure: IOException) {
            script.add(Scripted(0, "", failure))
        }

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requests.add(chain.request().url.toString())
                val next = script.poll()
                    ?: throw IOException("unexpected request")
                next.failure?.let { throw it }
                val mediaType = if (next.status in 200..299) {
                    "text/event-stream".toMediaType()
                } else {
                    "application/json".toMediaType()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(next.status)
                    .message("scripted ${next.status}")
                    .body(next.body.toResponseBody(mediaType))
                    .build()
            }
            .build()
    }

    private fun routerWith(
        transport: ScriptedTransport,
        keys: List<KeyEntry>,
        recorded: MutableList<UsageAttempt>,
    ): Router = Router(
        keySource = KeySource { providerId ->
            if (providerId == Providers.GEMINI.id) keys
            else emptyList()
        },
        clientFor = { provider ->
            OpenAiCompatClient(
                provider, transport.client, transport.client,
            )
        },
        clock = { now },
        usageRecorder = { recorded.add(it) },
    )

    private fun chat(router: Router) = runBlocking {
        router.chat(
            task = TaskClass.CHEAP,
            messages = listOf(ChatMessage.user("hi")),
            allowKeyless = false,
        )
    }

    @Test
    fun `router records failed and successful attempts`() {
        val transport = ScriptedTransport()
        // First attempt fails; its error envelope reports tokens.
        transport.enqueue(
            500,
            """{"error":{"message":"boom","usage":""" +
                """{"prompt_tokens":40,"completion_tokens":0,""" +
                """"total_tokens":40}}}""",
        )
        // Second attempt succeeds with split usage reports:
        // prompt early (alias shape), completion late.
        transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"hi"}}],""" +
                """"usage":{"input_tokens":100}}""" +
                "\n\n" +
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                """"usage":{"output_tokens":25,"total_tokens":125}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val recorded = mutableListOf<UsageAttempt>()
        val key = KeyEntry(
            Providers.GEMINI.id, "fake-gemini-key-1", id = "key-1",
        )
        val result = chat(routerWith(transport, listOf(key), recorded))
        assertEquals("hi", result.result.content)
        assertEquals(2, recorded.size)
        val failed = recorded[0]
        assertFalse(failed.success)
        assertEquals("gemini", failed.providerId)
        assertEquals("key-1", failed.keyId)
        assertEquals(40, failed.usage?.promptTokens)
        assertEquals(40, failed.usage?.totalTokens)
        val succeeded = recorded[1]
        assertTrue(succeeded.success)
        assertEquals(100, succeeded.usage?.promptTokens)
        assertEquals(25, succeeded.usage?.completionTokens)
        assertEquals(125, succeeded.usage?.totalTokens)
    }

    @Test
    fun `router records empty-reply usage as a failed attempt`() {
        val transport = ScriptedTransport()
        transport.enqueue(
            200,
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":9,"completion_tokens":0,""" +
                """"total_tokens":9}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"ok"}}]}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val recorded = mutableListOf<UsageAttempt>()
        val key = KeyEntry(
            Providers.GEMINI.id, "fake-gemini-key-1", id = "key-1",
        )
        chat(routerWith(transport, listOf(key), recorded))
        assertEquals(2, recorded.size)
        assertFalse(recorded[0].success)
        assertEquals(9, recorded[0].usage?.totalTokens)
        assertTrue(recorded[1].success)
        // No usage reported on the success: coverage denominator.
        assertNull(recorded[1].usage)
    }

    @Test
    fun `router does not record a local key refusal`() {
        val transport = ScriptedTransport()
        transport.enqueueFailure(
            LocalKeyRefusalException("pool refused"),
        )
        transport.enqueue(
            200,
            """data: {"choices":[{"delta":{"content":"ok"}}],""" +
                """"usage":{"prompt_tokens":3,"completion_tokens":1,""" +
                """"total_tokens":4}}""" +
                "\n\ndata: [DONE]\n\n",
        )
        val recorded = mutableListOf<UsageAttempt>()
        val keys = listOf(
            KeyEntry(
                Providers.GEMINI.id, "fake-gemini-key-1", id = "key-1",
            ),
            KeyEntry(
                Providers.GEMINI.id, "fake-gemini-key-2", id = "key-2",
            ),
        )
        chat(routerWith(transport, keys, recorded))
        // Nothing was sent on the refused key: only the real
        // send is recorded.
        assertEquals(1, recorded.size)
        assertTrue(recorded.single().success)
        assertEquals("key-2", recorded.single().keyId)
    }

    // ------------------------------------------------------ dashboard

    @Test
    fun `report carries tokens per key provider and model`() {
        val prefs = MemoryPrefs()
        val store = UsageStore { prefs }
        store.record(attempt())
        store.record(
            attempt(
                providerId = "site-free",
                model = "free:zai",
                keyId = null,
                usage = Usage(7, 3, 10),
            ),
        )
        val status = KeyStatus(
            key = com.farid.websitebuilder.keys.MaskedKey(
                id = "key-1",
                provider = KeyProvider.GEMINI,
                hint = "AIza",
                group = "",
                label = "",
                addedAtMs = 1L,
                disabled = false,
            ),
            usesToday = 1,
            cooldownUntilMs = 0L,
            limitKind = com.farid.websitebuilder.keys
                .KeyLimitKind.NONE,
            lastUsedAtMs = 0L,
        )
        val report = buildUsageReport(
            statuses = listOf(status),
            health = HealthSnapshot(),
            nowMs = now,
            tokenUsage = store.loadToday(now),
        )
        assertFalse(report.tokenLoadFailed)
        val gemini = report.providers.single()
        assertEquals(125L, gemini.tokens?.totalTokens)
        assertEquals(
            125L,
            gemini.rows.single().tokens?.totalTokens,
        )
        val aggregation = report.tokenUsage!!
        assertEquals(135L, aggregation.total.totalTokens)
        assertEquals(
            setOf("gemini", "zai"),
            aggregation.byProvider.map { it.providerId }.toSet(),
        )
        assertEquals(
            "free:zai",
            aggregation.byModel
                .single { it.providerId == "zai" }.model,
        )

        val failedReport = buildUsageReport(
            statuses = listOf(status),
            health = HealthSnapshot(),
            nowMs = now,
            tokenUsage = UsageSnapshot(
                day = "2026-01-15",
                loadFailed = true,
            ),
        )
        assertTrue(failedReport.tokenLoadFailed)
        assertNull(failedReport.tokenUsage)
        assertNull(
            failedReport.providers.single().rows.single().tokens,
        )
    }

    @Test
    fun `token line labels coverage honestly`() {
        val complete = usageTokenLine(
            UsageTotals(
                attempts = 2, reportedAttempts = 2,
                promptTokens = 1000, completionTokens = 234,
                totalTokens = 1234,
            ),
        )
        assertTrue(complete.contains("1,234 recorded-chat tokens today"))
        assertTrue(complete.contains("2/2 recorded chat attempts"))
        assertTrue(complete.contains("100% coverage"))
        // Even complete recorded-chat coverage is a floor for
        // all usage: non-chat sends are not recorded.
        assertTrue(complete.contains("floor"))
        assertTrue(complete.contains("non-chat"))

        val partial = usageTokenLine(
            UsageTotals(
                attempts = 10, reportedAttempts = 8,
                promptTokens = 100, completionTokens = 25,
                totalTokens = 125,
            ),
        )
        assertTrue(partial.contains("8/10 recorded chat attempts"))
        assertTrue(partial.contains("80% coverage"))
        assertTrue(partial.contains("floor"))

        // Full coverage with partial reports is still a floor.
        val partialReports = usageTokenLine(
            UsageTotals(
                attempts = 2, reportedAttempts = 2,
                partialAttempts = 1,
                promptTokens = 100, completionTokens = 0,
                totalTokens = 100,
            ),
        )
        assertTrue(partialReports.contains("partial token counts"))
        assertTrue(partialReports.contains("floor"))
    }
}
