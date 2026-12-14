package com.farid.websitebuilder

import com.farid.websitebuilder.auth.FirestoreSyncRules
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.auth.SiteJson
import com.farid.websitebuilder.keys.AccountScopeResult
import com.farid.websitebuilder.keys.AddKeyResult
import com.farid.websitebuilder.keys.BulkAddResult
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyLease
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.keys.StoredKey
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure-logic parts of the keys slice (T2):
 * bulk-paste parsing / prefix detection ([KeyCodec]) and the
 * failure-classification / rotation rules ([KeyPoolRules]).
 *
 * [com.farid.websitebuilder.keys.KeyPool.recordFailure] itself needs
 * Android prefs, so it is not exercised here; what is tested is the
 * pure classification it delegates to (daily-vs-minute 429, Pacific
 * midnight parking, candidate ordering).
 *
 * All key values below are obviously fake fixtures, never real keys.
 */
private val GEMINI_1 = "AIza" + "A".repeat(30) + "1"
private val GEMINI_2 = "AIza" + "A".repeat(30) + "2"
private val GEMINI_AQ = "AQ." + "E".repeat(30) + "1"
private val GROQ_1 = "gsk_" + "B".repeat(30) + "1"
private val GROQ_2 = "gsk_" + "B".repeat(30) + "2"
private val OPENROUTER_1 = "sk-or-v1-" + "C".repeat(30) + "1"
private val CUSTOM_1 = "sk-" + "D".repeat(30) + "1"

class KeysPrefixDetectionTest {

    @Test
    fun `detects each provider by prefix`() {
        assertEquals(KeyProvider.GEMINI, KeyCodec.detectProvider(GEMINI_1))
        assertEquals(KeyProvider.GEMINI, KeyCodec.detectProvider(GEMINI_AQ))
        assertEquals(KeyProvider.GROQ, KeyCodec.detectProvider(GROQ_1))
        assertEquals(KeyProvider.OPENROUTER, KeyCodec.detectProvider(OPENROUTER_1))
        assertEquals(KeyProvider.CUSTOM, KeyCodec.detectProvider(CUSTOM_1))
    }

    @Test
    fun `openrouter prefix wins over bare sk custom prefix`() {
        // "sk-or-…" also starts with "sk-"; detection order matters.
        assertEquals(KeyProvider.OPENROUTER, KeyCodec.detectProvider("sk-or-"))
        assertEquals(KeyProvider.CUSTOM, KeyCodec.detectProvider("sk-"))
        // Without the trailing dash it is not the OpenRouter prefix.
        assertEquals(KeyProvider.CUSTOM, KeyCodec.detectProvider("sk-or"))
    }

    @Test
    fun `bare prefixes alone still detect`() {
        assertEquals(KeyProvider.GEMINI, KeyCodec.detectProvider("AIza"))
        assertEquals(KeyProvider.GEMINI, KeyCodec.detectProvider("AQ."))
        assertEquals(KeyProvider.GROQ, KeyCodec.detectProvider("gsk_"))
    }

    @Test
    fun `unrecognized values return null`() {
        assertNull(KeyCodec.detectProvider(""))
        assertNull(KeyCodec.detectProvider("hello-world-this-is-not-a-key"))
        assertNull(KeyCodec.detectProvider("AIz")) // truncated Gemini prefix
        assertNull(KeyCodec.detectProvider("AQ")) // missing the dot
        assertNull(KeyCodec.detectProvider("gsk")) // missing the underscore
        assertNull(KeyCodec.detectProvider("xAIza" + "A".repeat(30))) // prefix not at start
    }

    @Test
    fun `detection is case sensitive and does not trim`() {
        assertNull(KeyCodec.detectProvider("aiza" + "A".repeat(30)))
        assertNull(KeyCodec.detectProvider("Gsk_" + "B".repeat(30)))
        assertNull(KeyCodec.detectProvider("SK-" + "D".repeat(30)))
        // Trimming is cleanToken's job, not detectProvider's.
        assertNull(KeyCodec.detectProvider(" $GEMINI_1"))
    }

    @Test
    fun `well formed accepts each provider shape`() {
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.GEMINI, GEMINI_1))
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.GEMINI, GEMINI_AQ))
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.GROQ, GROQ_1))
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.OPENROUTER, OPENROUTER_1))
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.CUSTOM, CUSTOM_1))
        // Custom accepts any well-shaped token, even another prefix.
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.CUSTOM, GEMINI_1))
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.CUSTOM, "z".repeat(24)))
    }

    @Test
    fun `well formed rejects cross-provider prefixes`() {
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.GEMINI, GROQ_1))
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.GROQ, GEMINI_1))
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.OPENROUTER, CUSTOM_1))
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.GEMINI, CUSTOM_1))
    }

    @Test
    fun `well formed enforces length bounds 20 to 512`() {
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.GEMINI, "AIza" + "A".repeat(15))) // 19
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.GEMINI, "AIza" + "A".repeat(16))) // 20
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.GEMINI, "AIza" + "A".repeat(508))) // 512
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.GEMINI, "AIza" + "A".repeat(509))) // 513
        assertFalse(KeyCodec.looksWellFormed(KeyProvider.CUSTOM, ""))
    }

    @Test
    fun `well formed rejects characters outside the key charset`() {
        for (bad in listOf("/", "+", "=", " ", ":", "#", "@")) {
            val value = "AIza" + "A".repeat(30) + bad
            assertFalse("char '$bad' must be rejected", KeyCodec.looksWellFormed(KeyProvider.GEMINI, value))
        }
        // Dot, underscore and dash are allowed inside the value.
        assertTrue(KeyCodec.looksWellFormed(KeyProvider.CUSTOM, "sk-abc_def.ghi-jkl_mno.pqr"))
        // Custom providers may issue base64-ish keys with + / = (L7).
        assertTrue(
            KeyCodec.looksWellFormed(
                KeyProvider.CUSTOM,
                "AbC+dEf/GhI+jKl/MnO+pQr=",
            ),
        )
        assertFalse(
            KeyCodec.looksWellFormed(KeyProvider.GEMINI, "AIza" + "A".repeat(28) + "+="),
        )
    }

    @Test
    fun `provider fromId trims and lowercases`() {
        assertEquals(KeyProvider.GEMINI, KeyProvider.fromId("gemini"))
        assertEquals(KeyProvider.GROQ, KeyProvider.fromId(" Groq "))
        assertEquals(KeyProvider.OPENROUTER, KeyProvider.fromId("OPENROUTER"))
        assertEquals(KeyProvider.CUSTOM, KeyProvider.fromId("custom"))
        assertNull(KeyProvider.fromId("anthropic"))
        assertNull(KeyProvider.fromId(""))
        assertNull(KeyProvider.fromId(null))
    }
}

class KeysBulkParseTest {

    @Test
    fun `one key per line`() {
        val text = "$GEMINI_1\n$GROQ_1\n$OPENROUTER_1\n$CUSTOM_1"
        assertEquals(
            listOf(GEMINI_1, GROQ_1, OPENROUTER_1, CUSTOM_1),
            KeyCodec.parseBulk(text),
        )
    }

    @Test
    fun `comma and semicolon also split`() {
        assertEquals(
            listOf(GEMINI_1, GROQ_1, GEMINI_2),
            KeyCodec.parseBulk("$GEMINI_1, $GROQ_1;$GEMINI_2"),
        )
    }

    @Test
    fun `blank lines and stray separators are dropped`() {
        assertEquals(emptyList<String>(), KeyCodec.parseBulk(""))
        assertEquals(emptyList<String>(), KeyCodec.parseBulk("  \n\n , ; \n"))
        assertEquals(listOf(GEMINI_1), KeyCodec.parseBulk("\n\n$GEMINI_1\n\n"))
    }

    @Test
    fun `crlf line endings and surrounding whitespace are tolerated`() {
        assertEquals(
            listOf(GEMINI_1, GROQ_1),
            KeyCodec.parseBulk("  $GEMINI_1  \r\n\t$GROQ_1\t\r\n"),
        )
    }

    @Test
    fun `env style lines keep only the value`() {
        assertEquals(
            listOf(GEMINI_1, GROQ_1),
            KeyCodec.parseBulk("GEMINI_API_KEY=$GEMINI_1\nexport GROQ_API_KEY=$GROQ_1"),
        )
        assertEquals(GEMINI_1, KeyCodec.cleanToken("gemini_api_key = $GEMINI_1"))
        assertEquals(GEMINI_1, KeyCodec.cleanToken("GEMINI_API_KEY=\"$GEMINI_1\""))
    }

    @Test
    fun `bullets and numbering are stripped`() {
        val text = "- $GEMINI_1\n* $GROQ_1\n• $GEMINI_2\n1. $GROQ_2\n2) $OPENROUTER_1"
        assertEquals(
            listOf(GEMINI_1, GROQ_1, GEMINI_2, GROQ_2, OPENROUTER_1),
            KeyCodec.parseBulk(text),
        )
    }

    @Test
    fun `surrounding quotes and backticks are stripped`() {
        assertEquals(GEMINI_1, KeyCodec.cleanToken("\"$GEMINI_1\""))
        assertEquals(GROQ_1, KeyCodec.cleanToken("'$GROQ_1'"))
        assertEquals(CUSTOM_1, KeyCodec.cleanToken("`$CUSTOM_1`"))
    }

    @Test
    fun `labelled line keeps the longest word`() {
        assertEquals(GEMINI_1, KeyCodec.cleanToken("gmail1 $GEMINI_1"))
        assertEquals(GROQ_1, KeyCodec.cleanToken("my groq key is $GROQ_1 ok"))
    }

    @Test
    fun `order and duplicates are preserved for the store to dedupe`() {
        assertEquals(
            listOf(GROQ_1, GEMINI_1, GROQ_1),
            KeyCodec.parseBulk("$GROQ_1\n$GEMINI_1\n$GROQ_1"),
        )
    }

    @Test
    fun `mixed paste parses and each token detects its provider`() {
        val text = """
            GEMINI_API_KEY=$GEMINI_1
            - $GROQ_1
            1. "$OPENROUTER_1"
            $GEMINI_AQ, $CUSTOM_1
        """.trimIndent()
        val tokens = KeyCodec.parseBulk(text)
        assertEquals(listOf(GEMINI_1, GROQ_1, OPENROUTER_1, GEMINI_AQ, CUSTOM_1), tokens)
        assertEquals(
            listOf(
                KeyProvider.GEMINI,
                KeyProvider.GROQ,
                KeyProvider.OPENROUTER,
                KeyProvider.GEMINI,
                KeyProvider.CUSTOM,
            ),
            tokens.map { KeyCodec.detectProvider(it) },
        )
    }

    @Test
    fun `unrecognized lines survive parsing so caller can report them`() {
        // parseBulk does not filter by prefix; addBulk reports these.
        val tokens = KeyCodec.parseBulk("not-a-key-at-all\n$GEMINI_1")
        assertEquals(listOf("not-a-key-at-all", GEMINI_1), tokens)
        assertNull(KeyCodec.detectProvider(tokens[0]))
    }
}

class KeyPoolFailureClassificationTest {

    @Test
    fun `unknown 429 is per-minute not daily`() {
        assertFalse(KeyPoolRules.isDailyLimit(null, null))
        assertFalse(KeyPoolRules.isDailyLimit(60, null))
        assertFalse(KeyPoolRules.isDailyLimit(null, ""))
        assertFalse(KeyPoolRules.isDailyLimit(null, "rate limit exceeded"))
    }

    @Test
    fun `retry-after over an hour means daily`() {
        assertTrue(KeyPoolRules.isDailyLimit(3601, null))
        assertTrue(KeyPoolRules.isDailyLimit(86_400, "rate limit"))
        // Exactly one hour is not over the threshold.
        assertFalse(KeyPoolRules.isDailyLimit(3600, null))
        assertFalse(KeyPoolRules.isDailyLimit(-5, null))
    }

    @Test
    fun `daily metric names mean daily, bare daily wording does not`() {
        assertTrue(KeyPoolRules.isDailyLimit(null, "Quota exceeded for requests per day"))
        assertTrue(
            KeyPoolRules.isDailyLimit(
                null,
                "Rate limit exceeded: free-models-per-day",
            ),
        )
        // Audit L4: bare "daily"/"rpd" substrings false-positive on
        // per-minute bodies; metric names only.
        assertFalse(KeyPoolRules.isDailyLimit(null, "Daily limit reached"))
        assertFalse(KeyPoolRules.isDailyLimit(null, "RPD limit exceeded"))
        assertFalse(
            KeyPoolRules.isDailyLimit(
                null,
                "daily limit resets in a minute",
            ),
        )
        // A strict caller's explicit verdict wins both ways (M7).
        assertTrue(KeyPoolRules.isDailyLimit(null, "per minute", explicitDaily = true))
        assertFalse(
            KeyPoolRules.isDailyLimit(86_400, "per day", explicitDaily = false),
        )
    }

    @Test
    fun `per-minute quota wording stays per-minute`() {
        assertFalse(KeyPoolRules.isDailyLimit(null, "quota exceeded per minute"))
        assertFalse(KeyPoolRules.isDailyLimit(null, "requests per minute limit"))
        assertFalse(KeyPoolRules.isDailyLimit(null, "tokens per minute exceeded"))
        // Real Gemini metric names (L1/L12).
        assertFalse(
            KeyPoolRules.isDailyLimit(
                null,
                "Quota exceeded for quota metric " +
                    "'generativelanguage.googleapis.com/" +
                    "generate_content_free_tier_requests' and limit " +
                    "'GenerateRequestsPerMinutePerProjectPerModel-FreeTier'",
            ),
        )
        assertTrue(
            KeyPoolRules.isDailyLimit(
                null,
                "Quota exceeded for quota metric " +
                    "'generativelanguage.googleapis.com/" +
                    "generate_content_free_tier_requests' and limit " +
                    "'GenerateRequestsPerDayPerProjectPerModel-FreeTier'",
            ),
        )
        // Bare quota with no metric is unknown: RPM, not a day park.
        assertFalse(
            KeyPoolRules.isDailyLimit(null, "RESOURCE_EXHAUSTED: quota exceeded"),
        )
        assertFalse(KeyPoolRules.isDailyLimit(null, "QUOTA EXCEEDED"))
    }

    @Test
    fun `daily metric wins even if minute is also mentioned`() {
        assertTrue(
            KeyPoolRules.isDailyLimit(
                null,
                "GenerateRequestsPerDay exhausted, retry next minute",
            ),
        )
    }

    @Test
    fun `park and budget constants match the failure matrix`() {
        assertEquals(65_000L, KeyPoolRules.RPM_PARK_MIN_MS)
        assertEquals(60_000L, KeyPoolRules.ERROR_COOLDOWN_MS)
        assertEquals(15 * 60_000L, KeyPoolRules.FORBIDDEN_PARK_MS)
        assertEquals(500, KeyPoolRules.GEMINI_DAILY_BUDGET_PER_GROUP)
        assertEquals(1000, KeyPoolRules.GROQ_DAILY_BUDGET_SHARED)
        assertEquals(50, KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED)
    }

    private fun ms(isoInstant: String): Long = Instant.parse(isoInstant).toEpochMilli()

    @Test
    fun `pacific day bucket flips at pacific midnight not utc`() {
        // Winter: PST = UTC-8, so Pacific midnight is 08:00Z.
        assertEquals("2026-12-13", KeyPoolRules.pacificDayBucket(ms("2026-12-14T07:59:59Z")))
        assertEquals("2026-12-14", KeyPoolRules.pacificDayBucket(ms("2026-12-14T08:00:00Z")))
        // Summer: PDT = UTC-7, so Pacific midnight is 07:00Z.
        assertEquals("2026-06-30", KeyPoolRules.pacificDayBucket(ms("2026-07-01T06:59:59Z")))
        assertEquals("2026-07-01", KeyPoolRules.pacificDayBucket(ms("2026-07-01T07:00:00Z")))
    }

    @Test
    fun `next pacific midnight is strictly after now`() {
        // Midday PST -> next 08:00Z.
        assertEquals(
            ms("2026-12-15T08:00:00Z"),
            KeyPoolRules.nextPacificMidnightMs(ms("2026-12-14T20:00:00Z")),
        )
        // Exactly at Pacific midnight -> the following midnight, not now.
        assertEquals(
            ms("2026-12-15T08:00:00Z"),
            KeyPoolRules.nextPacificMidnightMs(ms("2026-12-14T08:00:00Z")),
        )
        // One second before Pacific midnight -> one second later.
        assertEquals(
            ms("2026-12-14T08:00:00Z"),
            KeyPoolRules.nextPacificMidnightMs(ms("2026-12-14T07:59:59Z")),
        )
    }

    @Test
    fun `next pacific midnight handles dst transitions`() {
        // Spring forward 2026-03-08: that Pacific day is 23 hours;
        // 13:00 PDT on Mar 8 parks until Mar 9 00:00 PDT = 07:00Z.
        assertEquals(
            ms("2026-03-09T07:00:00Z"),
            KeyPoolRules.nextPacificMidnightMs(ms("2026-03-08T20:00:00Z")),
        )
        // Fall back 2026-11-01: 12:00 PST on Nov 1 parks until
        // Nov 2 00:00 PST = 08:00Z.
        assertEquals(
            ms("2026-11-02T08:00:00Z"),
            KeyPoolRules.nextPacificMidnightMs(ms("2026-11-01T20:00:00Z")),
        )
    }
}

class KeyPoolRotationTest {

    private fun cand(id: String, group: String, uses: Int, lastUsed: Long = 0L) =
        KeyPoolRules.Candidate(id = id, group = group, usesToday = uses, lastUsedAtMs = lastUsed)

    @Test
    fun `empty and single candidate`() {
        assertEquals(emptyList<String>(), KeyPoolRules.orderCandidates(emptyList()))
        assertEquals(listOf("a1"), KeyPoolRules.orderCandidates(listOf(cand("a1", "g", 3))))
    }

    @Test
    fun `interleaves across groups before second key of a group`() {
        val ordered = KeyPoolRules.orderCandidates(
            listOf(
                cand("a1", "gmail1", 0), cand("a2", "gmail1", 0),
                cand("b1", "gmail2", 0), cand("b2", "gmail2", 0),
            )
        )
        assertEquals(listOf("a1", "b1", "a2", "b2"), ordered)
    }

    @Test
    fun `least used group head goes first regardless of id`() {
        val ordered = KeyPoolRules.orderCandidates(
            listOf(
                cand("a1", "gmail1", 3), cand("a2", "gmail1", 4),
                cand("z1", "gmail2", 0), cand("z2", "gmail2", 1),
            )
        )
        assertEquals(listOf("z1", "a1", "z2", "a2"), ordered)
    }

    @Test
    fun `within a group least used then least recently used then id`() {
        assertEquals(
            listOf("a2", "a1"),
            KeyPoolRules.orderCandidates(listOf(cand("a1", "g", 2), cand("a2", "g", 0))),
        )
        assertEquals(
            listOf("a2", "a1"),
            KeyPoolRules.orderCandidates(
                listOf(cand("a1", "g", 1, lastUsed = 100), cand("a2", "g", 1, lastUsed = 50))
            ),
        )
        assertEquals(
            listOf("a1", "a2"),
            KeyPoolRules.orderCandidates(
                listOf(cand("a2", "g", 1, lastUsed = 50), cand("a1", "g", 1, lastUsed = 50))
            ),
        )
    }

    @Test
    fun `blank group keys are each their own group`() {
        val ordered = KeyPoolRules.orderCandidates(
            listOf(
                cand("x", "", 0), cand("y", "", 0),
                cand("m", "gmail1", 0), cand("n", "gmail1", 0),
            )
        )
        // n is gmail1's second key, so it comes after every group's first.
        assertEquals(listOf("m", "x", "y", "n"), ordered)
    }

    @Test
    fun `uneven group sizes still return every candidate once`() {
        val ordered = KeyPoolRules.orderCandidates(
            listOf(
                cand("a1", "gmail1", 0), cand("a2", "gmail1", 0), cand("a3", "gmail1", 0),
                cand("b1", "gmail2", 0),
            )
        )
        assertEquals(listOf("a1", "b1", "a2", "a3"), ordered)
    }

    @Test
    fun `key status parked and usable boundaries`() {
        val masked = MaskedKey(
            id = "key-x", provider = KeyProvider.GEMINI, hint = "AIza",
            group = "", label = "", addedAtMs = 0L, disabled = false,
        )
        val parked = KeyStatus(masked, usesToday = 1, cooldownUntilMs = 1001L,
            limitKind = KeyLimitKind.RPM, lastUsedAtMs = 0L)
        assertTrue(parked.isParked(1000L))
        assertFalse(parked.isParked(1001L)) // expiry instant itself is usable
        assertFalse(parked.isUsable(1000L))
        assertTrue(parked.isUsable(1001L))

        val disabled = KeyStatus(masked.copy(disabled = true), usesToday = 0,
            cooldownUntilMs = 0L, limitKind = KeyLimitKind.DISABLED, lastUsedAtMs = 0L)
        assertFalse(disabled.isParked(1000L))
        assertFalse(disabled.isUsable(1000L)) // disabled stays unusable unparked
    }
}

class KeysCodecTest {

    @Test
    fun `id is a stable sha256 fingerprint with website shape`() {
        // sha256("test") starts 9f86d081884c7d65…
        assertEquals("key-9f86d081884c7d65", KeyCodec.idFor("test"))
        assertEquals(KeyCodec.idFor(GEMINI_1), KeyCodec.idFor(GEMINI_1))
        assertTrue(KeyCodec.idFor(GEMINI_1) != KeyCodec.idFor(GEMINI_2))
        assertEquals(20, KeyCodec.idFor(GEMINI_1).length)
    }

    @Test
    fun `encode decode round trips delimiters and unicode in labels`() {
        val stored = StoredKey(
            id = "key-abc", provider = KeyProvider.GROQ, value = GROQ_1,
            group = "gmail|1", label = "a|b ünïcode", addedAtMs = 123456789L,
            disabled = true,
        )
        assertEquals(stored, KeyCodec.decode("key-abc", KeyCodec.encode(stored)))
    }

    @Test
    fun `decode rejects malformed lines`() {
        assertNull(KeyCodec.decode("key-abc", ""))
        assertNull(KeyCodec.decode("key-abc", "v2|groq||||0|eA")) // wrong version
        assertNull(KeyCodec.decode("key-abc", "v1|groq|only|three")) // wrong field count
        assertNull(KeyCodec.decode("key-abc", "v1|anthropic||||0|eA")) // unknown provider
        assertNull(KeyCodec.decode("key-abc", "v1|groq|!!!|eA|1|0|eA")) // bad base64
    }

    @Test
    fun `masked form shows hint only and toString never leaks value`() {
        val stored = StoredKey(
            id = "key-abc", provider = KeyProvider.GEMINI, value = GEMINI_1,
            group = "", label = "", addedAtMs = 0L, disabled = false,
        )
        assertEquals("AIza", stored.masked().hint)
        assertEquals("AIza••••••••", stored.masked().masked)
        assertFalse(stored.toString().contains(GEMINI_1))
        assertFalse(stored.masked().toString().contains(GEMINI_1))

        val lease = KeyLease(
            id = "key-abc", provider = KeyProvider.GEMINI, group = "",
            hint = "AIza", value = GEMINI_1,
        )
        assertFalse(lease.toString().contains(GEMINI_1))
    }

    @Test
    fun `bulk result counts each outcome`() {
        val masked = MaskedKey(
            id = "key-x", provider = KeyProvider.GEMINI, hint = "AIza",
            group = "", label = "", addedAtMs = 0L, disabled = false,
        )
        val result = BulkAddResult(
            listOf(
                AddKeyResult.Added(masked),
                AddKeyResult.Added(masked),
                AddKeyResult.Exists(masked),
                AddKeyResult.Unrecognized("zzzz"),
                AddKeyResult.Invalid("AIza", "malformed"),
            )
        )
        assertEquals(2, result.added)
        assertEquals(1, result.exists)
        assertEquals(1, result.unrecognized)
        assertEquals(1, result.invalid)
    }
}

class KeyPoolFailureDecisionTest {

    private val now = Instant.parse("2026-12-14T20:00:00Z").toEpochMilli()

    @Test
    fun `401 disables permanently`() {
        val d = KeyPoolRules.failureDecision(401, null, null, now)
        assertTrue(d.disable)
        assertEquals(KeyLimitKind.DISABLED, d.limitKind)
        assertEquals(0L, d.cooldownUntilMs)
    }

    @Test
    fun `leaked key 403 disables like 401, plain 403 parks 15 minutes`() {
        val leaked = KeyPoolRules.failureDecision(
            403,
            null,
            "PERMISSION_DENIED: API key was reported as leaked. " +
                "Please use another API key.",
            now,
        )
        assertTrue(leaked.disable)
        assertEquals(KeyLimitKind.DISABLED, leaked.limitKind)

        val plain = KeyPoolRules.failureDecision(
            403, null, "PERMISSION_DENIED: model not available", now,
        )
        assertFalse(plain.disable)
        assertEquals(KeyLimitKind.ERROR, plain.limitKind)
        assertEquals(now + KeyPoolRules.FORBIDDEN_PARK_MS, plain.cooldownUntilMs)
    }

    @Test
    fun `429 rpm parks max of 65s and retry-after, rpd parks to pacific midnight`() {
        val rpm = KeyPoolRules.failureDecision(429, null, "per minute", now)
        assertEquals(KeyLimitKind.RPM, rpm.limitKind)
        assertEquals(now + 65_000L, rpm.cooldownUntilMs)

        val rpmRetry = KeyPoolRules.failureDecision(429, 120, "per minute", now)
        assertEquals(now + 120_000L, rpmRetry.cooldownUntilMs)

        val rpd = KeyPoolRules.failureDecision(429, null, "per day", now)
        assertEquals(KeyLimitKind.RPD, rpd.limitKind)
        assertEquals(KeyPoolRules.nextPacificMidnightMs(now), rpd.cooldownUntilMs)
    }

    @Test
    fun `400 and 404 never park, other errors park 60s`() {
        for (code in listOf(400, 404)) {
            val d = KeyPoolRules.failureDecision(code, null, "bad request", now)
            assertFalse(d.disable)
            assertEquals(KeyLimitKind.NONE, d.limitKind)
            assertEquals(0L, d.cooldownUntilMs)
        }
        for (code in listOf(0, 500, 503)) {
            val d = KeyPoolRules.failureDecision(code, null, null, now)
            assertEquals(KeyLimitKind.ERROR, d.limitKind)
            assertEquals(now + KeyPoolRules.ERROR_COOLDOWN_MS, d.cooldownUntilMs)
        }
    }

    @Test
    fun `success clears only rpm and error parks never rpd`() {
        assertTrue(KeyPoolRules.successClearsPark(KeyLimitKind.RPM))
        assertTrue(KeyPoolRules.successClearsPark(KeyLimitKind.ERROR))
        assertFalse(KeyPoolRules.successClearsPark(KeyLimitKind.RPD))
        assertFalse(KeyPoolRules.successClearsPark(KeyLimitKind.DISABLED))
        assertFalse(KeyPoolRules.successClearsPark(KeyLimitKind.NONE))
    }
}

class KeysCodecHardeningTest {

    @Test
    fun `hint is provider prefix only, no secret characters`() {
        assertEquals("AIza", KeyCodec.hintFor(KeyProvider.GEMINI, GEMINI_1))
        assertEquals("AQ.", KeyCodec.hintFor(KeyProvider.GEMINI, GEMINI_AQ))
        assertEquals("gsk_", KeyCodec.hintFor(KeyProvider.GROQ, GROQ_1))
        assertEquals(
            "sk-or-",
            KeyCodec.hintFor(KeyProvider.OPENROUTER, OPENROUTER_1),
        )
        assertEquals("sk-", KeyCodec.hintFor(KeyProvider.CUSTOM, CUSTOM_1))
        // Unknown custom value reveals nothing of the value itself.
        assertEquals(
            "custom",
            KeyCodec.hintFor(KeyProvider.CUSTOM, "z".repeat(24)),
        )
    }

    @Test
    fun `new ids are random uuids, not value fingerprints`() {
        val a = KeyCodec.newId()
        val b = KeyCodec.newId()
        assertTrue(a.startsWith("key-"))
        assertTrue(a != b)
        assertTrue(a != KeyCodec.idFor(GEMINI_1))
    }

    @Test
    fun `group labels normalise case and whitespace`() {
        assertEquals("gmail1", KeyCodec.normalizeGroup("  Gmail1 "))
        assertEquals("gmail1", KeyCodec.normalizeGroup("GMAIL1"))
        assertEquals("", KeyCodec.normalizeGroup("   "))
    }

    @Test
    fun `bulk cap keeps first tokens and counts dropped`() {
        val many = (1..250).map { "token-$it" }
        val (kept, dropped) = KeyCodec.capBulk(many)
        assertEquals(KeyCodec.MAX_BULK_TOKENS, kept.size)
        assertEquals(50, dropped)
        val (keptSmall, droppedSmall) = KeyCodec.capBulk(listOf(GEMINI_1))
        assertEquals(listOf(GEMINI_1), keptSmall)
        assertEquals(0, droppedSmall)
    }

    @Test
    fun `env parsing does not eat base64 custom keys`() {
        val custom = "AbCdEfGhIjKlMnOpQrStUvWx=="
        assertEquals(custom, KeyCodec.cleanToken(custom))
        assertEquals(GEMINI_1, KeyCodec.cleanToken("GEMINI_API_KEY=$GEMINI_1"))
    }
}

class AuthSliceRulesTest {

    @Test
    fun `firestore uid validation rejects path escapes`() {
        assertTrue(FirestoreSyncRules.isValidUid("abcXYZ_123-xyz"))
        assertFalse(FirestoreSyncRules.isValidUid("a/b/c"))
        assertFalse(FirestoreSyncRules.isValidUid("../other"))
        assertFalse(FirestoreSyncRules.isValidUid(""))
        assertFalse(FirestoreSyncRules.isValidUid(null))
        assertFalse(FirestoreSyncRules.isValidUid("a".repeat(129)))
        assertFalse(FirestoreSyncRules.isValidUid("uid with spaces"))
    }

    @Test
    fun `future stamps clamp to now plus small skew`() {
        val now = 1_000_000L
        assertEquals(now, FirestoreSyncRules.clampStamp(now, now))
        assertEquals(
            now + FirestoreSyncRules.MAX_SKEW_MS,
            FirestoreSyncRules.clampStamp(now + 86_400_000L, now),
        )
        assertEquals(0L, FirestoreSyncRules.clampStamp(-5L, now))
    }

    @Test
    fun `extras and chain overrides are capped and sanitised`() {
        val extras = FirestoreSyncRules.sanitizeExtras(
            mapOf(
                "ok_field" to "v",
                "__reserved__" to "x",
                "bad-key" to "x",
                "nested" to mapOf("a" to 1),
            ),
        )
        assertEquals(setOf("ok_field"), extras.keys)
        val chain = FirestoreSyncRules.sanitizeChainOverrides(
            mapOf("a" to "b", "__x__" to "y", "" to "z"),
        )
        assertEquals(mapOf("a" to "b"), chain)
    }

    @Test
    fun `pairing cookie parsing is strict`() {
        val id = "0123456789abcdef0123456789abcdef"
        assertEquals(
            id,
            SiteClient.parsePairingCookie(
                "nexus_pair_id=$id; Path=/; HttpOnly",
            ),
        )
        assertNull(SiteClient.parsePairingCookie("other=$id; Path=/"))
        assertNull(SiteClient.parsePairingCookie("nexus_pair_id=short; Path=/"))
        assertNull(
            SiteClient.parsePairingCookie(
                "nexus_pair_id=${id.uppercase()}; Path=/",
            ),
        )
        assertNull(SiteClient.parsePairingCookie("nexus_pair_id="))
    }

    @Test
    fun `site json depth cap degrades to empty instead of throwing`() {
        val deep = "[".repeat(200) + "]".repeat(200)
        assertEquals(emptyMap<String, Any?>(), SiteJson.parseObject(deep))
        assertEquals(
            mapOf("a" to 1.0),
            SiteJson.parseObject("{\"a\":1}"),
        )
    }

    @Test
    fun `server error text is capped and control-stripped`() {
        assertNull(SiteClient.sanitizeServerError(null))
        assertNull(SiteClient.sanitizeServerError("   "))
        val cleaned = SiteClient.sanitizeServerError(
            "bad\u0007error " + "x".repeat(500),
        )
        assertTrue(cleaned != null && cleaned.length <= 200)
        assertFalse(cleaned!!.contains('\u0007'))
    }
}

class KeysPass3FixesTest {

    private fun stored(
        id: String,
        value: String,
        provider: KeyProvider = KeyProvider.GEMINI,
        group: String = "",
        ownerUidHash: String = "",
    ) = StoredKey(
        id = id,
        provider = provider,
        value = value,
        group = group,
        label = "",
        addedAtMs = 1L,
        disabled = false,
        ownerUidHash = ownerUidHash,
    )

    @Test
    fun `lookup by value finds uuid-id keys fingerprint lookup misses`() {
        // Audit H1 regression: a key added since UUID ids must be
        // resolvable by the recording interceptor's value scan.
        val key = stored(KeyCodec.newId(), GEMINI_1)
        val keys = listOf(stored(KeyCodec.newId(), GEMINI_2), key)
        assertEquals(key, KeyCodec.findByValue(keys, GEMINI_1))
        assertEquals(
            key,
            KeyCodec.findByValue(keys, GEMINI_1, KeyProvider.GEMINI),
        )
        assertNull(KeyCodec.findByValue(keys, GEMINI_1, KeyProvider.GROQ))
        assertNull(KeyCodec.findByValue(keys, GROQ_1))
        // The old fingerprint-id path cannot find this row at all.
        assertTrue(keys.none { it.id == KeyCodec.idFor(GEMINI_1) })
    }

    @Test
    fun `quarantine prefix is per-account and uid is hashed`() {
        val a = KeyCodec.quarantinePrefix("uid-a")
        val b = KeyCodec.quarantinePrefix("uid-b")
        assertTrue(a.startsWith("q:"))
        assertTrue(a != b)
        assertFalse(a.contains("uid-a"))
        assertEquals(a, KeyCodec.quarantinePrefix(" uid-a "))
        assertEquals(32, KeyCodec.uidHash("uid-a").length)
    }

    @Test
    fun `scope result notice covers quarantine restore claim failure`() {
        assertNull(
            AccountScopeResult(AccountScopeResult.Outcome.BOUND).noticeBn(),
        )
        val moved = AccountScopeResult(
            AccountScopeResult.Outcome.BOUND,
            quarantined = 3,
            restored = 2,
            claimedUnbound = 1,
        ).noticeBn()
        assertTrue(moved!!.contains("3"))
        assertTrue(moved.contains("2"))
        assertTrue(moved.contains("1"))
        assertTrue(
            AccountScopeResult(AccountScopeResult.Outcome.FAILED)
                .noticeBn()!!.isNotBlank(),
        )
    }

    @Test
    fun `encode v2 round trips owner hash and group case, v1 is unbound`() {
        val key = stored(
            "key-x", GEMINI_1,
            group = "Gmail1",
            ownerUidHash = KeyCodec.uidHash("uid-a"),
        )
        assertEquals(key, KeyCodec.decode("key-x", KeyCodec.encode(key)))
        // Legacy v1 line (no owner field) decodes as unbound.
        val v1 = KeyCodec.encode(key).replaceFirst("v2|", "v1|")
            .substringBeforeLast("|")
        val decoded = KeyCodec.decode("key-x", v1)
        assertEquals("", decoded!!.ownerUidHash)
        assertEquals("Gmail1", decoded.group)
    }

    @Test
    fun `test success preserves unexpired rpd park only`() {
        val now = 1_000_000L
        assertEquals(
            KeyLimitKind.RPD to now + 60_000L,
            KeyPoolRules.parkAfterTestSuccess(
                KeyLimitKind.RPD, now + 60_000L, now,
            ),
        )
        assertEquals(
            KeyLimitKind.NONE to 0L,
            KeyPoolRules.parkAfterTestSuccess(
                KeyLimitKind.RPD, now - 1L, now,
            ),
        )
        assertEquals(
            KeyLimitKind.NONE to 0L,
            KeyPoolRules.parkAfterTestSuccess(
                KeyLimitKind.RPM, now + 60_000L, now,
            ),
        )
        assertEquals(
            KeyLimitKind.NONE to 0L,
            KeyPoolRules.parkAfterTestSuccess(
                KeyLimitKind.DISABLED, 0L, now,
            ),
        )
    }

    @Test
    fun `huge retry-after cannot overflow the rpm park`() {
        val now = 1_000_000L
        val d = KeyPoolRules.failureDecision(
            429, Long.MAX_VALUE, null, now, explicitDaily = false,
        )
        assertEquals(KeyLimitKind.RPM, d.limitKind)
        assertEquals(now + 86_400_000L, d.cooldownUntilMs)
    }

    @Test
    fun `bulk parse caps input chars before splitting`() {
        val huge = GEMINI_1 + "\n" + "x".repeat(KeyCodec.MAX_BULK_CHARS)
        val tokens = KeyCodec.parseBulk(huge)
        assertEquals(GEMINI_1, tokens.first())
        assertTrue(tokens.all { it.length <= KeyCodec.MAX_BULK_CHARS })
    }

    @Test
    fun `clipboard match tolerates wrappers but not other text`() {
        assertTrue(KeyCodec.clipboardMatches(GEMINI_1, GEMINI_1))
        assertTrue(KeyCodec.clipboardMatches("$GEMINI_1\n", GEMINI_1))
        assertTrue(
            KeyCodec.clipboardMatches("keys:\n$GEMINI_1\n", GEMINI_1),
        )
        assertFalse(KeyCodec.clipboardMatches(GROQ_1, GEMINI_1))
        assertFalse(KeyCodec.clipboardMatches(null, GEMINI_1))
        assertFalse(KeyCodec.clipboardMatches(GEMINI_1, ""))
    }
}
