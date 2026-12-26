package com.farid.websitebuilder

import com.farid.websitebuilder.features.AccountSession
import com.farid.websitebuilder.features.AddSessionResult
import com.farid.websitebuilder.features.LimitState
import com.farid.websitebuilder.features.MultiAccountCodec
import com.farid.websitebuilder.features.MultiAccountPresets
import com.farid.websitebuilder.features.MultiAccountRegistry
import com.farid.websitebuilder.features.MultiAccountValidation
import com.farid.websitebuilder.features.RenameSessionResult
import com.farid.websitebuilder.features.Route
import com.farid.websitebuilder.features.SwitchSessionResult
import com.farid.websitebuilder.features.decideRoute
import com.farid.websitebuilder.features.effectiveLimitState
import com.farid.websitebuilder.features.isLimitError
import com.farid.websitebuilder.features.routeExplanationBn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Multi-account sessions: manual switching only, API-key/free-lane
 * fallback when the ACTIVE account hits its limit, and proof that
 * fallback never picks another account (no rotation, no proxy).
 */
class MultiAccountSessionsTest {

    private fun session(
        id: String,
        label: String = "অ্যাকাউন্ট $id",
        provider: String = "example",
        purpose: String = "",
        createdAt: Long = 1_000L,
        lastUsedAt: Long = 1_000L,
        limitState: LimitState = LimitState.OK,
        limitResetAt: Long? = null,
    ) = AccountSession(
        id = id,
        label = label,
        provider = provider,
        purpose = purpose,
        createdAt = createdAt,
        lastUsedAt = lastUsedAt,
        limitState = limitState,
        limitResetAt = limitResetAt,
    )

    // -- model: no secrets ---------------------------------------------------

    @Test
    fun accountSessionHasNoCredentialFields() {
        val fieldNames = AccountSession::class.java.declaredFields
            .map { it.name.lowercase() }
        val forbidden = listOf(
            "token", "cookie", "password", "secret", "credential",
            "apikey", "api_key", "auth", "sessionkey", "bearer",
        )
        for (name in fieldNames) {
            for (bad in forbidden) {
                assertFalse("field $name looks like a credential", name.contains(bad))
            }
        }
        assertEquals(
            setOf(
                "id", "label", "provider", "purpose",
                "createdat", "lastusedat", "limitstate", "limitresetat",
            ),
            fieldNames.toSet(),
        )
    }

    @Test
    fun invalidSessionFieldsAreRejected() {
        val bad = listOf<() -> AccountSession>(
            { session(id = "") },
            { session(id = "has space") },
            { session(id = "a".repeat(65)) },
            { session(id = "ok", label = "") },
            { session(id = "ok", label = "  ") },
            { session(id = "ok", label = "x".repeat(41)) },
            { session(id = "ok", label = "line\nbreak") },
            { session(id = "ok", provider = "") },
            { session(id = "ok", purpose = "x".repeat(121)) },
            { session(id = "ok", createdAt = -1L) },
            { session(id = "ok", limitResetAt = -5L) },
        )
        for (make in bad) {
            try {
                make()
                fail("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun labelValidationBoundaries() {
        assertTrue(MultiAccountValidation.isValidLabel("ক".repeat(40)))
        assertFalse(MultiAccountValidation.isValidLabel("ক".repeat(41)))
        assertFalse(MultiAccountValidation.isValidLabel(""))
        assertFalse(MultiAccountValidation.isValidLabel(" untrimmed"))
        assertFalse(MultiAccountValidation.isValidLabel("two  spaces"))
        assertEquals("কাজের অ্যাকাউন্ট", MultiAccountValidation.normalizeLabel("  কাজের   অ্যাকাউন্ট "))
    }

    // -- registry -------------------------------------------------------------

    @Test
    fun addDoesNotAutoActivate() {
        val registry = MultiAccountRegistry()
        assertEquals(AddSessionResult.ADDED, registry.add(session("a")))
        assertEquals(AddSessionResult.ADDED, registry.add(session("b")))
        assertNull(registry.activeId)
        assertNull(registry.active())
    }

    @Test
    fun duplicateIdAndCapAreEnforced() {
        val registry = MultiAccountRegistry()
        assertEquals(AddSessionResult.ADDED, registry.add(session("a")))
        assertEquals(AddSessionResult.DUPLICATE_ID, registry.add(session("a")))
        for (i in 2..MultiAccountRegistry.MAX_ACCOUNTS) {
            assertEquals(AddSessionResult.ADDED, registry.add(session("s$i")))
        }
        assertEquals(MultiAccountRegistry.MAX_ACCOUNTS, registry.size)
        assertEquals(
            AddSessionResult.ACCOUNT_CAP_REACHED,
            registry.add(session("one-too-many")),
        )
        assertEquals(MultiAccountRegistry.MAX_ACCOUNTS, registry.size)
    }

    @Test
    fun createAndAddNormalisesAndValidates() {
        val registry = MultiAccountRegistry()
        assertEquals(
            AddSessionResult.ADDED,
            registry.createAndAdd(" shop ", "  দোকানের   অ্যাকাউন্ট ", " example ", " অর্ডারের কাজ ", 5_000L),
        )
        val stored = registry.get("shop")
        assertNotNull(stored)
        assertEquals("দোকানের অ্যাকাউন্ট", stored!!.label)
        assertEquals("example", stored.provider)
        assertEquals("অর্ডারের কাজ", stored.purpose)
        assertEquals(5_000L, stored.createdAt)
        assertEquals(
            AddSessionResult.INVALID,
            registry.createAndAdd("bad id!", "লেবেল", "example", "", 5_000L),
        )
        assertEquals(
            AddSessionResult.INVALID,
            registry.createAndAdd("ok2", "   ", "example", "", 5_000L),
        )
    }

    @Test
    fun manualSwitchIsTheOnlyWayToChangeActive() {
        val registry = MultiAccountRegistry()
        registry.add(session("a", lastUsedAt = 100L))
        registry.add(session("b", lastUsedAt = 100L))
        assertEquals(SwitchSessionResult.SWITCHED, registry.switchManually("a", 2_000L))
        assertEquals("a", registry.activeId)
        assertEquals(2_000L, registry.get("a")!!.lastUsedAt)
        // Unknown id: active stays put.
        assertEquals(SwitchSessionResult.NOT_FOUND, registry.switchManually("nope", 3_000L))
        assertEquals("a", registry.activeId)
        // Explicit user switch to the other account is allowed.
        assertEquals(SwitchSessionResult.SWITCHED, registry.switchManually("b", 4_000L))
        assertEquals("b", registry.activeId)
        // lastUsedAt never moves backwards.
        assertEquals(SwitchSessionResult.SWITCHED, registry.switchManually("b", 1L))
        assertEquals(4_000L, registry.get("b")!!.lastUsedAt)
    }

    @Test
    fun removingActiveClearsInsteadOfPickingAnother() {
        val registry = MultiAccountRegistry()
        registry.add(session("a"))
        registry.add(session("b"))
        registry.switchManually("a", 2_000L)
        assertTrue(registry.remove("a"))
        // NOT auto-switched to "b".
        assertNull(registry.activeId)
        assertNull(registry.active())
        assertFalse(registry.remove("a"))
    }

    @Test
    fun removingNonActiveKeepsActive() {
        val registry = MultiAccountRegistry()
        registry.add(session("a"))
        registry.add(session("b"))
        registry.switchManually("a", 2_000L)
        assertTrue(registry.remove("b"))
        assertEquals("a", registry.activeId)
    }

    @Test
    fun renameValidatesAndNormalises() {
        val registry = MultiAccountRegistry()
        registry.add(session("a"))
        assertEquals(
            RenameSessionResult.RENAMED,
            registry.rename("a", "  নতুন   নাম "),
        )
        assertEquals("নতুন নাম", registry.get("a")!!.label)
        assertEquals(RenameSessionResult.INVALID_LABEL, registry.rename("a", "   "))
        assertEquals(
            RenameSessionResult.INVALID_LABEL,
            registry.rename("a", "x".repeat(41)),
        )
        assertEquals(RenameSessionResult.NOT_FOUND, registry.rename("nope", "নাম"))
        assertEquals("নতুন নাম", registry.get("a")!!.label)
    }

    @Test
    fun listSortedByLastUsedThenLabelThenId() {
        val registry = MultiAccountRegistry()
        registry.add(session("old", label = "পুরনো", lastUsedAt = 100L))
        registry.add(session("new", label = "নতুন", lastUsedAt = 300L))
        registry.add(session("mid-b", label = "beta", lastUsedAt = 200L))
        registry.add(session("mid-a", label = "Alpha", lastUsedAt = 200L))
        assertEquals(
            listOf("new", "mid-a", "mid-b", "old"),
            registry.listSorted().map { it.id },
        )
    }

    @Test
    fun markingLimitNeverSwitchesAccount() {
        val registry = MultiAccountRegistry()
        registry.add(session("a"))
        registry.add(session("b"))
        registry.switchManually("a", 2_000L)
        assertTrue(registry.markLimitReached("a", limitResetAt = 9_000L))
        assertEquals("a", registry.activeId)
        assertEquals(LimitState.LIMIT_REACHED, registry.active()!!.limitState)
        assertEquals(9_000L, registry.active()!!.limitResetAt)
        assertTrue(registry.markOk("a"))
        assertEquals(LimitState.OK, registry.active()!!.limitState)
        assertNull(registry.active()!!.limitResetAt)
        assertFalse(registry.markLimitReached("nope"))
        assertFalse(registry.markOk("nope"))
    }

    // -- fallback routing -------------------------------------------------------

    @Test
    fun okAccountAlwaysRoutesToAccount() {
        val active = session("a", limitState = LimitState.OK)
        assertEquals(Route.ACCOUNT, decideRoute(active, true, true).route)
        assertEquals(Route.ACCOUNT, decideRoute(active, false, false).route)
    }

    @Test
    fun unknownLimitStateTriesTheSameAccount() {
        val active = session("a", limitState = LimitState.UNKNOWN)
        val decision = decideRoute(active, true, true)
        assertEquals(Route.ACCOUNT, decision.route)
        assertTrue(decision.explanationBn.contains("API key"))
    }

    @Test
    fun limitedAccountFallsBackToApiKeyThenFreeLaneThenStop() {
        val active = session("a", limitState = LimitState.LIMIT_REACHED)
        assertEquals(Route.API_KEY, decideRoute(active, true, true).route)
        assertEquals(Route.API_KEY, decideRoute(active, true, false).route)
        assertEquals(Route.FREE_LANE, decideRoute(active, false, true).route)
        assertEquals(Route.STOP_ASK_USER, decideRoute(active, false, false).route)
    }

    @Test
    fun noActiveAccountUsesApiKeyFreeLaneOrStops() {
        assertEquals(Route.API_KEY, decideRoute(null, true, true).route)
        assertEquals(Route.FREE_LANE, decideRoute(null, false, true).route)
        assertEquals(Route.STOP_ASK_USER, decideRoute(null, false, false).route)
    }

    /**
     * The core guarantee: with another perfectly healthy account sitting
     * in the registry, a limited active account still falls back to the
     * API key / free lane / stop — never to that other account — and
     * the active selection does not change.
     */
    @Test
    fun fallbackNeverPicksAnotherAccount() {
        val registry = MultiAccountRegistry()
        registry.add(session("a", limitState = LimitState.LIMIT_REACHED))
        registry.add(session("b", limitState = LimitState.OK))
        registry.switchManually("a", 2_000L)

        val cases = listOf(
            Triple(true, true, Route.API_KEY),
            Triple(true, false, Route.API_KEY),
            Triple(false, true, Route.FREE_LANE),
            Triple(false, false, Route.STOP_ASK_USER),
        )
        for ((apiKey, freeLane, expected) in cases) {
            val decision = decideRoute(registry.active(), apiKey, freeLane)
            assertEquals(expected, decision.route)
            assertFalse(
                "fallback must never route to another account",
                decision.route == Route.ACCOUNT,
            )
            // Decision is pure: active account is still "a", untouched.
            assertEquals("a", registry.activeId)
        }
        // Even after the limit is recorded through the registry, the
        // healthy account "b" is not selected automatically.
        assertTrue(registry.markLimitReached("a"))
        assertEquals("a", registry.activeId)
        assertEquals(
            Route.API_KEY,
            decideRoute(registry.active(), apiKeyAvailable = true, freeLaneAvailable = true).route,
        )
        assertEquals("a", registry.activeId)
    }

    @Test
    fun resetTimePassedRetriesSameAccountAsUnknown() {
        val active = session(
            "a",
            limitState = LimitState.LIMIT_REACHED,
            limitResetAt = 10_000L,
        )
        assertEquals(LimitState.LIMIT_REACHED, effectiveLimitState(active, 9_999L))
        assertEquals(LimitState.UNKNOWN, effectiveLimitState(active, 10_000L))
        assertEquals(
            Route.API_KEY,
            decideRoute(active, true, true, now = 9_999L).route,
        )
        assertEquals(
            Route.ACCOUNT,
            decideRoute(active, true, true, now = 10_000L).route,
        )
        // No reset time known: stays limited.
        val noReset = session("a", limitState = LimitState.LIMIT_REACHED)
        assertEquals(
            Route.API_KEY,
            decideRoute(noReset, true, true, now = Long.MAX_VALUE).route,
        )
    }

    @Test
    fun everyRouteHasDistinctBengaliExplanation() {
        val explanations = Route.values().map { routeExplanationBn(it) }
        assertEquals(explanations.size, explanations.toSet().size)
        for (text in explanations) {
            assertTrue(text.isNotBlank())
            assertTrue("expected Bengali text: $text", text.any { it.code in 0x0980..0x09FF })
        }
        // Fallback explanations promise no silent account switch.
        assertTrue(routeExplanationBn(Route.API_KEY).contains("অন্য অ্যাকাউন্টে"))
        assertTrue(routeExplanationBn(Route.FREE_LANE).contains("অন্য অ্যাকাউন্টে"))
        assertTrue(routeExplanationBn(Route.STOP_ASK_USER).contains("অন্য অ্যাকাউন্টে"))
        // decideRoute carries the explanation through.
        val limited = session("a", limitState = LimitState.LIMIT_REACHED)
        assertEquals(
            routeExplanationBn(Route.API_KEY),
            decideRoute(limited, true, false).explanationBn,
        )
    }

    // -- limit-error detection --------------------------------------------------

    @Test
    fun status429IsALimitError() {
        assertTrue(isLimitError(429, null))
        assertTrue(isLimitError(429, ""))
        assertTrue(isLimitError(429, "লিমিট শেষ"))
    }

    @Test
    fun englishLimitPhrasesAreDetected() {
        val messages = listOf(
            "Quota exceeded for this project",
            "insufficient_quota",
            "Rate limit reached, try again later",
            "rate_limit_error",
            "Too Many Requests",
            "You have reached your limit for today",
            "Daily limit exceeded",
            "RESOURCE_EXHAUSTED",
            "Request throttled",
        )
        for (message in messages) {
            assertTrue(message, isLimitError(null, message))
            assertTrue(message, isLimitError(400, message))
        }
    }

    @Test
    fun bengaliLimitPhrasesAreDetected() {
        val messages = listOf(
            "আপনার লিমিট শেষ হয়ে গেছে",
            "কোটা শেষ, পরে আবার চেষ্টা করুন",
            "ব্যবহারের সীমা পার হয়ে গেছে",
            "রেট লিমিট: অনেক বেশি অনুরোধ পাঠানো হয়েছে",
        )
        for (message in messages) {
            assertTrue(message, isLimitError(null, message))
        }
    }

    @Test
    fun authAndServerErrorsAreNotLimitErrors() {
        assertFalse(isLimitError(401, "quota exceeded"))
        assertFalse(isLimitError(401, "invalid api key"))
        assertFalse(isLimitError(403, "rate limit"))
        assertFalse(isLimitError(403, "permission denied"))
        assertFalse(isLimitError(500, "quota exceeded"))
        assertFalse(isLimitError(502, "rate limit"))
        assertFalse(isLimitError(503, "service unavailable"))
        assertFalse(isLimitError(500, null))
    }

    @Test
    fun nonLimitTextDoesNotMatch() {
        assertFalse(isLimitError(null, null))
        assertFalse(isLimitError(null, ""))
        assertFalse(isLimitError(null, "   "))
        assertFalse(isLimitError(200, "unlimited plan active"))
        assertFalse(isLimitError(null, "limit: 100 requests per day"))
        assertFalse(isLimitError(404, "model not found"))
        assertFalse(isLimitError(null, "network timeout"))
    }

    // -- serialization ------------------------------------------------------------

    @Test
    fun codecRoundTripsBengaliQuotesNewlinesAndEmoji() {
        val registry = MultiAccountRegistry()
        registry.add(
            session(
                id = "shop-1",
                label = "দোকানের \"প্রধান\" অ্যাকাউন্ট",
                provider = "example",
                purpose = "অর্ডারের কাজ\nদ্বিতীয় লাইন\tট্যাব \\ ব্যাকস্ল্যাশ 🙂",
                createdAt = 1_111L,
                lastUsedAt = 2_222L,
                limitState = LimitState.LIMIT_REACHED,
                limitResetAt = 3_333L,
            )
        )
        registry.add(
            session(
                id = "personal",
                label = "ব্যক্তিগত",
                provider = "example",
                purpose = "",
                createdAt = 1_000L,
                lastUsedAt = 1_500L,
                limitState = LimitState.OK,
                limitResetAt = null,
            )
        )
        registry.switchManually("shop-1", 2_222L)

        val encoded = MultiAccountCodec.encode(registry)
        // Stored form is plain ASCII (Bengali/emoji are \u-escaped).
        assertTrue(encoded.all { it.code in 0x09..0x7E })
        assertFalse(encoded.contains("দোকান"))

        val decoded = MultiAccountCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals("shop-1", decoded!!.activeId)
        assertEquals(
            registry.listSorted().toSet(),
            decoded.listSorted().toSet(),
        )
        val shop = decoded.get("shop-1")!!
        assertEquals("দোকানের \"প্রধান\" অ্যাকাউন্ট", shop.label)
        assertEquals("অর্ডারের কাজ\nদ্বিতীয় লাইন\tট্যাব \\ ব্যাকস্ল্যাশ 🙂", shop.purpose)
        assertEquals(LimitState.LIMIT_REACHED, shop.limitState)
        assertEquals(3_333L, shop.limitResetAt)
        assertNull(decoded.get("personal")!!.limitResetAt)
        // Re-encoding the decoded registry is stable.
        assertEquals(encoded, MultiAccountCodec.encode(decoded))
    }

    @Test
    fun codecRoundTripsEmptyAndNoActive() {
        val empty = MultiAccountCodec.decode(
            MultiAccountCodec.encode(MultiAccountRegistry())
        )
        assertNotNull(empty)
        assertEquals(0, empty!!.size)
        assertNull(empty.activeId)

        val registry = MultiAccountRegistry()
        registry.add(session("a"))
        val decoded = MultiAccountCodec.decode(MultiAccountCodec.encode(registry))
        assertNotNull(decoded)
        assertNull(decoded!!.activeId)
        assertEquals(1, decoded.size)
    }

    @Test
    fun codecRejectsMalformedInput() {
        val good = MultiAccountCodec.encode(
            MultiAccountRegistry(listOf(session("a")), initialActiveId = "a")
        )
        assertNotNull(MultiAccountCodec.decode(good))

        val malformed = listOf(
            "",
            "garbage",
            good.replaceFirst("MAS1", "MAS2"),
            good.replace("count=1", "count=2"),
            good.replace("count=1", "count=-1"),
            good.replace("count=1", "count=${MultiAccountRegistry.MAX_ACCOUNTS + 1}"),
            good + "\nextra-line",
            good.replace("active=a", "active=missing"),
            good.replace("\tOK\t", "\tSLEEPING\t"),
            good.replace("1000\t1000", "soon\t1000"),
        )
        for (text in malformed) {
            assertNull("should reject: $text", MultiAccountCodec.decode(text))
        }
    }

    @Test
    fun codecToleratesTrailingNewlineAndCrlf() {
        val registry = MultiAccountRegistry(
            listOf(session("a"), session("b")),
            initialActiveId = "a",
        )
        val good = MultiAccountCodec.encode(registry)
        for (variant in listOf(
            good + "\n",
            good + "\r\n",
            good + "\n\n",
            good.replace("\n", "\r\n"),
            good.replace("\n", "\r\n") + "\r\n",
        )) {
            val decoded = MultiAccountCodec.decode(variant)
            assertNotNull("should accept trailing newline/CRLF variant", decoded)
            assertEquals("a", decoded!!.activeId)
            assertEquals(2, decoded.size)
        }
        // Trailing junk after the newline is still malformed.
        assertNull(MultiAccountCodec.decode(good + "\nextra-line\n"))
    }

    @Test
    fun codecRejectsOversizedInput() {
        assertNull(
            MultiAccountCodec.decode(
                "x".repeat(MultiAccountCodec.MAX_ENCODED_CHARS + 1),
            ),
        )
    }

    @Test
    fun codecRejectsBadEscapesDuplicatesAndCapOverflow() {
        // Bad escape sequence in a label field.
        val badEscape = "MAS1\nactive=\ncount=1\n" +
            "a\tbad\\xescape\texample\t\t1000\t1000\tOK\t"
        assertNull(MultiAccountCodec.decode(badEscape))
        // Trailing backslash.
        val trailing = "MAS1\nactive=\ncount=1\n" +
            "a\tlabel\\\texample\t\t1000\t1000\tOK\t"
        assertNull(MultiAccountCodec.decode(trailing))
        // Raw (unescaped) Bengali in stored text is not our format.
        val rawBengali = "MAS1\nactive=\ncount=1\n" +
            "a\tবাংলা\texample\t\t1000\t1000\tOK\t"
        assertNull(MultiAccountCodec.decode(rawBengali))
        // Duplicate ids.
        val line = "a\tlabel\texample\t\t1000\t1000\tOK\t"
        assertNull(
            MultiAccountCodec.decode("MAS1\nactive=\ncount=2\n$line\n$line")
        )
        // Exceeding the account cap even in stored form is rejected.
        val overCapCount = MultiAccountRegistry.MAX_ACCOUNTS + 1
        val overCap = (1..overCapCount).joinToString("\n") { "s$it\tlabel\texample\t\t1000\t1000\tOK\t" }
        assertNull(MultiAccountCodec.decode("MAS1\nactive=\ncount=$overCapCount\n$overCap"))
        // Invalid label inside stored form (blank after unescape).
        val blankLabel = "MAS1\nactive=\ncount=1\n" +
            "a\t\texample\t\t1000\t1000\tOK\t"
        assertNull(MultiAccountCodec.decode(blankLabel))
    }

    @Test
    fun encodeRejectsDuplicatesCapOverflowAndMissingActive() {
        try {
            MultiAccountCodec.encode(listOf(session("a"), session("a")), null)
            fail("duplicate ids must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            MultiAccountCodec.encode(
                (1..(MultiAccountRegistry.MAX_ACCOUNTS + 1)).map { session("s$it") },
                null,
            )
            fail("cap overflow must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            MultiAccountCodec.encode(listOf(session("a")), "missing")
            fail("missing active must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun registryConstructorRejectsDuplicatesCapAndMissingActive() {
        val bad = listOf<() -> MultiAccountRegistry>(
            { MultiAccountRegistry(listOf(session("a"), session("a"))) },
            { MultiAccountRegistry((1..(MultiAccountRegistry.MAX_ACCOUNTS + 1)).map { session("s$it") }) },
            { MultiAccountRegistry(listOf(session("a")), initialActiveId = "nope") },
        )
        for (make in bad) {
            try {
                make()
                fail("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    // -- provider presets & isolated profile names ----------------------------

    @Test
    fun allSevenProviderPresetsExistWithHttpsUrls() {
        val ids = MultiAccountPresets.all.map { it.id }
        assertEquals(
            listOf("muse", "chatgpt", "claude", "gemini", "deepseek", "grok", "perplexity"),
            ids,
        )
        for (preset in MultiAccountPresets.all) {
            assertTrue("${preset.id} must use https", preset.startUrl.startsWith("https://"))
            assertEquals(preset, MultiAccountPresets.findByProvider(preset.displayName))
            assertEquals(preset, MultiAccountPresets.findByProvider(preset.id.uppercase()))
            assertEquals(preset.startUrl, MultiAccountPresets.startUrlFor(preset.displayName))
        }
        assertNull(MultiAccountPresets.findByProvider("Google"))
        assertNull(MultiAccountPresets.startUrlFor("UnknownService"))
    }

    @Test
    fun profileNamesAreDeterministicSafeAndUnique() {
        val s1 = session("acct-1234", provider = "ChatGPT")
        val s2 = session("acct-5678", provider = "ChatGPT")
        val p1 = MultiAccountPresets.profileNameFor(s1)
        val p2 = MultiAccountPresets.profileNameFor(s2)
        assertTrue(p1 != p2)
        assertTrue(p1.startsWith(MultiAccountPresets.PROFILE_PREFIX))
        assertTrue(p1 != "Default")
        assertTrue(p1.length <= 64)
        assertTrue(p1.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*")))
        assertEquals("profile:$p1", MultiAccountPresets.vaultUidForProfile(p1))
    }

    @Test
    fun appGoogleSessionDetectionAndSorting() {
        val google = session("g1", label = "fa***@gmail.com", provider = "Google")
        val muse = session("m1", label = "Muse", provider = "Muse")
        val perplexity = session("p1", label = "Perplexity", provider = "Perplexity")
        val custom = session("c1", label = "Custom", provider = "MyAI")
        assertTrue(MultiAccountPresets.isAppGoogleSession(google))
        assertFalse(MultiAccountPresets.isAppGoogleSession(muse))
        assertFalse(MultiAccountPresets.isAppGoogleSession(custom))
        assertEquals(
            listOf("m1", "p1", "c1", "g1"),
            MultiAccountPresets.sortForDisplay(listOf(google, custom, perplexity, muse)).map { it.id },
        )
    }

    @Test
    fun nextPresetLabelNumbersAdditionalAccounts() {
        val first = MultiAccountPresets.nextPresetLabel(MultiAccountPresets.CHATGPT, emptyList())
        assertEquals("ChatGPT", first)
        val second = MultiAccountPresets.nextPresetLabel(
            MultiAccountPresets.CHATGPT,
            listOf(session("c1", label = "ChatGPT", provider = "ChatGPT")),
        )
        assertEquals("ChatGPT #2", second)
    }
}
