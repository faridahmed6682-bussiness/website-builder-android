package com.farid.websitebuilder

import com.farid.websitebuilder.bg.PushPayload
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.bg.parsePushPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S12: pin [parsePushPayload] normalisation (caps, fallback chain,
 * type/flag matching, forwarded extras) and the [PushTokenRegistrar]
 * token-hash document id. Sender payloads are not disciplined, so
 * every boundary here is a behaviour a server change could break
 * silently (lost HIGH channel, deep link matching no chat, doc id
 * drifting after a locale/encoding change).
 */
class PushServiceTest {

    private fun parse(
        data: Map<String, String> = emptyMap(),
        notificationTitle: String? = null,
        notificationBody: String? = null,
    ): PushPayload = parsePushPayload(
        data = data,
        notificationTitle = notificationTitle,
        notificationBody = notificationBody,
        defaultTitle = "default title",
        defaultBody = "default body",
    )

    // ---------------------------------------------------------- caps

    @Test
    fun titleAndBodyCapsAreExactBoundaries() {
        val atCap = parse(
            mapOf("title" to "t".repeat(200), "body" to "b".repeat(1_000)),
        )
        assertEquals("t".repeat(200), atCap.title)
        assertEquals("b".repeat(1_000), atCap.body)

        val overCap = parse(
            mapOf("title" to "t".repeat(201), "body" to "b".repeat(1_001)),
        )
        assertEquals("t".repeat(200), overCap.title)
        assertEquals("b".repeat(1_000), overCap.body)
    }

    @Test
    fun trimmingHappensBeforeCapping() {
        // Leading/trailing whitespace must not eat the cap budget.
        val payload = parse(
            mapOf(
                "title" to "   " + "t".repeat(200) + "   ",
                "chat_id" to "  " + "c".repeat(200) + "\t",
            ),
        )
        assertEquals("t".repeat(200), payload.title)
        assertEquals("c".repeat(200), payload.chatId)
    }

    @Test
    fun idCapsAre200() {
        val payload = parse(
            mapOf(
                "chat_id" to "c".repeat(500),
                "job_id" to "j".repeat(500),
            ),
        )
        assertEquals("c".repeat(200), payload.chatId)
        assertEquals("j".repeat(200), payload.jobId)
        // session_id fallback is capped the same way.
        assertEquals(
            "s".repeat(200),
            parse(mapOf("session_id" to "s".repeat(500))).chatId,
        )
    }

    @Test
    fun notificationFallbackTextIsAlsoCapped() {
        val payload = parse(
            notificationTitle = "n".repeat(500),
            notificationBody = "m".repeat(5_000),
        )
        assertEquals("n".repeat(200), payload.title)
        assertEquals("m".repeat(1_000), payload.body)
    }

    // ------------------------------------------------------ fallback

    @Test
    fun dataWinsOverNotificationAndDefault() {
        val payload = parse(
            data = mapOf("title" to "data title", "body" to "data body"),
            notificationTitle = "notif title",
            notificationBody = "notif body",
        )
        assertEquals("data title", payload.title)
        assertEquals("data body", payload.body)
    }

    @Test
    fun blankDataFallsBackToNotificationThenDefault() {
        val fromNotif = parse(
            data = mapOf("title" to "   ", "body" to ""),
            notificationTitle = "  notif title ",
            notificationBody = "notif body",
        )
        assertEquals("notif title", fromNotif.title)
        assertEquals("notif body", fromNotif.body)

        val fromDefault = parse(
            data = mapOf("title" to " ", "body" to "\t\n"),
            notificationTitle = "",
            notificationBody = "   ",
        )
        assertEquals("default title", fromDefault.title)
        assertEquals("default body", fromDefault.body)

        val empty = parse()
        assertEquals("default title", empty.title)
        assertEquals("default body", empty.body)
        assertNull(empty.chatId)
        assertNull(empty.jobId)
        assertFalse(empty.needsInput)
        assertFalse(empty.resumeJob)
        assertTrue(empty.extras.isEmpty())
    }

    @Test
    fun chatIdFallsBackToSessionIdOnlyWhenBlankOrAbsent() {
        assertEquals(
            "chat-1",
            parse(
                mapOf("chat_id" to "chat-1", "session_id" to "sess-1"),
            ).chatId,
        )
        assertEquals(
            "sess-1",
            parse(
                mapOf("chat_id" to "  ", "session_id" to " sess-1 "),
            ).chatId,
        )
        assertEquals(
            "sess-1",
            parse(mapOf("session_id" to "sess-1")).chatId,
        )
        assertNull(
            parse(mapOf("chat_id" to "", "session_id" to " ")).chatId,
        )
        assertNull(parse(mapOf("job_id" to "  ")).jobId)
    }

    // --------------------------------------------------------- types

    @Test
    fun needsInputFlagSpellings() {
        for (flag in listOf("true", "TRUE", " True ", "1", "yes", "YES")) {
            assertTrue(
                "needs_input=$flag",
                parse(mapOf("needs_input" to flag)).needsInput,
            )
        }
        for (flag in listOf("false", "0", "no", "", "  ", "y", "on")) {
            assertFalse(
                "needs_input=$flag",
                parse(mapOf("needs_input" to flag)).needsInput,
            )
        }
    }

    @Test
    fun needsInputTypesAreCaseAndSpaceInsensitive() {
        for (type in listOf(
            "needs_input", "Needs_Input", " NEEDS_INPUT ",
            "agent_needs_input", "Agent_Needs_Input",
        )) {
            val payload = parse(mapOf("type" to type))
            assertTrue("type=$type", payload.needsInput)
            assertFalse("type=$type", payload.resumeJob)
        }
    }

    @Test
    fun resumeTypesAreCaseAndSpaceInsensitive() {
        for (type in listOf(
            "interrupted", "agent_interrupted", "resume", "agent_resume",
            " INTERRUPTED ", "Agent_Resume",
        )) {
            val payload = parse(mapOf("type" to type))
            assertTrue("type=$type", payload.resumeJob)
            assertFalse("type=$type", payload.needsInput)
        }
    }

    @Test
    fun otherTypesRaiseNeitherFlag() {
        for (type in listOf(
            "agent_done", "agent_failed", "done", "", "  ",
            "needs-input", "resumed", "agent_done ",
        )) {
            val payload = parse(mapOf("type" to type))
            // "agent_done " trims to a known non-flag type; the
            // hyphenated/unknown spellings must not fuzzy-match.
            assertFalse("type=$type", payload.needsInput)
            assertFalse("type=$type", payload.resumeJob)
        }
        // Flag and type combine independently.
        val both = parse(
            mapOf("type" to "resume", "needs_input" to "true"),
        )
        assertTrue(both.resumeJob)
        assertTrue(both.needsInput)
    }

    // -------------------------------------------------------- extras

    @Test
    fun extrasArePrefixedAndIncludeRoutingKeys() {
        val payload = parse(
            mapOf(
                "title" to "Hi",
                "type" to "agent_done",
                "chat_id" to "chat-1",
                "custom_key-1.x" to "v",
            ),
        )
        assertEquals("Hi", payload.extras["push_title"])
        assertEquals("agent_done", payload.extras["push_type"])
        assertEquals("chat-1", payload.extras["push_chat_id"])
        assertEquals("v", payload.extras["push_custom_key-1.x"])
        // Nothing is forwarded unprefixed, so a payload key can
        // never override bg_chat_id / bg_job_id routing extras.
        assertTrue(payload.extras.keys.all { it.startsWith("push_") })
    }

    @Test
    fun extrasDropMalformedKeys() {
        val payload = parse(
            mapOf(
                "" to "empty",
                "has space" to "no",
                "slash/key" to "no",
                "bang!" to "no",
                "colon:key" to "no",
                "k".repeat(65) to "too long",
                "k".repeat(64) to "at cap",
                "ok_1.-" to "yes",
            ),
        )
        assertEquals(
            setOf("push_" + "k".repeat(64), "push_ok_1.-"),
            payload.extras.keys,
        )
        assertEquals("at cap", payload.extras["push_" + "k".repeat(64)])
    }

    @Test
    fun extrasCapAt32AndBadKeysDoNotConsumeSlots() {
        val many = (1..40).associate { "key$it" to "v$it" }
        val capped = parse(many)
        assertEquals(32, capped.extras.size)
        assertEquals("v1", capped.extras["push_key1"])
        assertEquals("v32", capped.extras["push_key32"])
        assertFalse(capped.extras.containsKey("push_key33"))

        // Filtering runs before the cap: malformed keys ahead of
        // good ones do not push the good ones out.
        val mixed = LinkedHashMap<String, String>()
        repeat(40) { mixed["bad key $it"] = "no" }
        mixed["good"] = "kept"
        assertEquals("kept", parse(mixed).extras["push_good"])
    }

    @Test
    fun extrasValuesAreCappedButNotTrimmed() {
        val payload = parse(
            mapOf(
                "long" to "v".repeat(1_500),
                "padded" to "  keep my spaces  ",
            ),
        )
        assertEquals("v".repeat(1_000), payload.extras["push_long"])
        // Forwarded verbatim apart from the cap (unlike title/ids).
        assertEquals("  keep my spaces  ", payload.extras["push_padded"])
    }

    // ----------------------------------------------------- tokenHash

    @Test
    fun tokenHashMatchesKnownSha256Vectors() {
        // Standard SHA-256 test vector; the hash is the Firestore
        // device-doc id, so any drift orphans registered devices.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PushTokenRegistrar.tokenHash("abc"),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            PushTokenRegistrar.tokenHash(""),
        )
        assertEquals(
            "034192845dc489deca291f9f5ae0bb8e5472c991020bf64b3ebc6dec5a1d7e47",
            PushTokenRegistrar.tokenHash("token-123"),
        )
        // UTF-8 encoding is pinned too (non-ASCII input).
        assertEquals(
            "ea0c90d57a6e2aee8d0334a108b1798e99ebcd2f9c2c453279312d5399e3f432",
            PushTokenRegistrar.tokenHash("টোকেন"),
        )
        // Distinct tokens, distinct docs; whitespace is significant
        // (callers trim before hashing — the hash itself does not).
        assertFalse(
            PushTokenRegistrar.tokenHash("token-123") ==
                PushTokenRegistrar.tokenHash("token-124"),
        )
        assertFalse(
            PushTokenRegistrar.tokenHash("abc") ==
                PushTokenRegistrar.tokenHash(" abc "),
        )
    }
}
