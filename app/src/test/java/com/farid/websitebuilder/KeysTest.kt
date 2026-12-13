package com.farid.websitebuilder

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
    fun `daily wording in error text means daily`() {
        assertTrue(KeyPoolRules.isDailyLimit(null, "Quota exceeded for requests per day"))
        assertTrue(KeyPoolRules.isDailyLimit(null, "Daily limit reached"))
        assertTrue(KeyPoolRules.isDailyLimit(null, "RPD limit exceeded"))
        assertTrue(KeyPoolRules.isDailyLimit(null, "RESOURCE_EXHAUSTED: quota exceeded"))
        // Matching is case-insensitive.
        assertTrue(KeyPoolRules.isDailyLimit(null, "QUOTA EXCEEDED"))
    }

    @Test
    fun `per-minute quota wording stays per-minute`() {
        assertFalse(KeyPoolRules.isDailyLimit(null, "quota exceeded per minute"))
        assertFalse(KeyPoolRules.isDailyLimit(null, "requests per minute limit"))
        assertFalse(KeyPoolRules.isDailyLimit(null, "tokens per minute exceeded"))
    }

    @Test
    fun `daily wording wins even if minute is also mentioned`() {
        assertTrue(KeyPoolRules.isDailyLimit(null, "daily quota exhausted, retry next minute"))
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
