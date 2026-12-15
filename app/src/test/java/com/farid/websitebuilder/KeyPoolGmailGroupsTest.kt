package com.farid.websitebuilder

import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.keys.AddKeyResult
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.MemoryPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gmail-wise key pools: cap above 300 keys, per-Gmail bulk-paste
 * grouping, interleaved rotation across sequential acquires, and
 * per-Gmail usage. All key values are fake fixtures.
 */
class KeyPoolGmailGroupsTest {

    private fun geminiKey(n: Int): String =
        "AIza" + "A".repeat(26) + "%04d".format(n)

    /** MemoryPrefs wrapper: a bare MemoryPrefs reads as broken storage. */
    private class FakePrefs(
        backing: MemoryPrefs = MemoryPrefs(),
    ) : android.content.SharedPreferences by backing

    private fun store(): KeyStore {
        val prefs = FakePrefs()
        return KeyStore { prefs }
    }

    @Test
    fun `caps hold a 300 plus key gmail pool in one paste`() {
        assertTrue(KeyCodec.MAX_KEYS_PER_PROVIDER >= 300)
        assertTrue(KeyCodec.MAX_BULK_TOKENS >= 300)
        // 32 Gmails × 10 project keys = 320 keys, header sections.
        val paste = buildString {
            var n = 0
            for (gmail in 1..32) {
                appendLine("[gmail$gmail@example.com]")
                repeat(10) { appendLine(geminiKey(++n)) }
            }
        }
        val store = store()
        val result = store.addBulk(paste)
        assertEquals(320, result.added)
        assertEquals(0, result.truncated)
        assertEquals(32, result.groupCount)
        val masked = store.listMasked(KeyProvider.GEMINI)
        assertEquals(320, masked.size)
        val byGroup = masked.groupBy { it.group }
        assertEquals(32, byGroup.size)
        assertTrue(byGroup.values.all { it.size == 10 })
        assertEquals(10, byGroup.getValue("gmail7@example.com").size)
    }

    @Test
    fun `bulk paste per gmail grouping formats`() {
        val k = (1..12).map { geminiKey(it) }
        val paste = """
            [gmail1@example.com]
            ${k[0]}
            ${k[1]}
            # gmail2
            ${k[2]}
            Gmail: gmail3@example.com
            ${k[3]}
            gmail4@example.com ${k[4]}
            gmail5: ${k[5]}
            gmail6=${k[6]}
            ${k[7]} gmail7@example.com
            ${k[8]} (gmail8)
            group=gmail9 ${k[9]}
            gmail10@example.com,${k[10]}
            ${k[11]}
        """.trimIndent()
        val entries = KeyCodec.parseBulkGrouped(paste)
        assertEquals(k, entries.map { it.token })
        assertEquals(
            listOf(
                "gmail1@example.com", "gmail1@example.com",
                "gmail2", "gmail3@example.com",
                "gmail4@example.com", "gmail5", "gmail6",
                "gmail7@example.com", "gmail8", "gmail9",
                "gmail10@example.com",
                // Last key inherits the gmail10 comma label? No:
                // a per-line label does not carry to the next line;
                // the last header was gmail3, so it lands there.
                "gmail3@example.com",
            ),
            entries.map { it.group },
        )
    }

    @Test
    fun `comma label forms cover the whole line`() {
        val k = (1..5).map { geminiKey(it) }
        val entries = KeyCodec.parseBulkGrouped(
            "gmail1: ${k[0]}, ${k[1]}\n" +
                "group=gmail2, ${k[2]}, ${k[3]}\n" +
                "${k[4]},gmail3@example.com",
        )
        assertEquals(k, entries.map { it.token })
        assertEquals(
            listOf(
                "gmail1", "gmail1", "gmail2", "gmail2",
                "gmail3@example.com",
            ),
            entries.map { it.group },
        )
    }

    @Test
    fun `prose and env lines are not gmail labels`() {
        val groq = "gsk_" + "B".repeat(30) + "1"
        val entries = KeyCodec.parseBulkGrouped(
            "# keys for later, do not use yet\n" +
                "my groq key is $groq ok\n" +
                "GEMINI_API_KEY=${geminiKey(1)}\n" +
                "not-a-key-at-all",
        )
        assertEquals(
            listOf(groq, geminiKey(1), "not-a-key-at-all"),
            entries.map { it.token },
        )
        assertTrue(entries.all { it.group.isEmpty() })
    }

    @Test
    fun `bulk remainder keeps gmail labels for the retry`() {
        val paste = "[gmail1@example.com]\n${geminiKey(1)}\n" +
            "gmail2 ${geminiKey(2)}"
        val masked = com.farid.websitebuilder.keys.MaskedKey(
            id = "key-x", provider = KeyProvider.GEMINI, hint = "AIza",
            group = "gmail1@example.com", label = "",
            addedAtMs = 0L, disabled = false,
        )
        val remainder = KeyCodec.bulkRemainder(
            paste,
            listOf(
                AddKeyResult.Added(masked),
                AddKeyResult.Invalid("AIza", "malformed"),
            ),
        )
        assertEquals(listOf("gmail2 ${geminiKey(2)}"), remainder)
        // And the remainder re-parses to the same group.
        assertEquals(
            "gmail2",
            KeyCodec.parseBulkGrouped(remainder.single()).single().group,
        )
    }

    @Test
    fun `re-pasting saved keys with gmail labels regroups them`() {
        val store = store()
        val keys = (1..4).map { geminiKey(it) }
        // First paste: one blanket group (the old behaviour).
        store.addBulk(keys.joinToString("\n"), group = "all")
        assertTrue(
            store.listMasked().all { it.group == "all" },
        )
        // Re-paste labelled per Gmail: exists, but regrouped.
        val result = store.addBulk(
            "[gmail1@example.com]\n${keys[0]}\n${keys[1]}\n" +
                "[gmail2@example.com]\n${keys[2]}\n${keys[3]}",
        )
        assertEquals(0, result.added)
        assertEquals(4, result.exists)
        assertEquals(2, result.groupCount)
        val byGroup = store.listMasked().groupBy { it.group }
        assertEquals(2, byGroup.getValue("gmail1@example.com").size)
        assertEquals(2, byGroup.getValue("gmail2@example.com").size)
        // A blank-label re-paste never erases the grouping.
        store.addBulk(keys.joinToString("\n"))
        assertEquals(
            2,
            store.listMasked()
                .count { it.group == "gmail1@example.com" },
        )
    }

    @Test
    fun `sequential acquires interleave gmail by gmail`() {
        val store = store()
        val paste = buildString {
            appendLine("[gmail1@example.com]")
            repeat(3) { appendLine(geminiKey(it + 1)) }
            appendLine("[gmail2@example.com]")
            repeat(3) { appendLine(geminiKey(it + 11)) }
        }
        store.addBulk(paste)
        val poolPrefs = MemoryPrefs()
        val pool = KeyPool(store, { poolPrefs })
        val groups = (1..6).map {
            pool.acquire(KeyProvider.GEMINI)!!.group
        }
        // Alternates Gmail1/Gmail2 instead of draining Gmail1's
        // three project keys first.
        for (i in 1 until groups.size) {
            assertTrue(
                "acquire $i must switch Gmail: $groups",
                groups[i] != groups[i - 1],
            )
        }
        assertEquals(3, groups.count { it == "gmail1@example.com" })
        assertEquals(3, groups.count { it == "gmail2@example.com" })
    }

    @Test
    fun `gemini budget is per key inside a gmail group`() {
        val store = store()
        store.addBulk(
            "[gmail1@example.com]\n${geminiKey(1)}\n${geminiKey(2)}",
        )
        val poolPrefs = MemoryPrefs()
        var now = 1_800_000_000_000L
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        val ids = store.listMasked().map { it.id }
        val bucket = KeyPoolRules.pacificDayBucket(now)
        // First key spent its whole 500/day project budget. The
        // group total is 500, which the old per-group budget
        // treated as exhausted for BOTH keys.
        poolPrefs.edit()
            .putString("s:${ids[0]}", "500|$bucket|0|0|NONE|0")
            .commit()
        assertTrue(pool.hasUsable(KeyProvider.GEMINI))
        val lease = pool.acquire(KeyProvider.GEMINI)
        assertNotNull(lease)
        assertEquals(ids[1], lease!!.id)
        // Second key also at 500: group budget (2×500) spent.
        poolPrefs.edit()
            .putString("s:${ids[1]}", "500|$bucket|0|0|NONE|0")
            .commit()
        assertNull(pool.acquire(KeyProvider.GEMINI))
        assertTrue(!pool.hasUsable(KeyProvider.GEMINI))
        now += 1 // silence unused-var style warnings in readers
    }

    @Test
    fun `group usage aggregates per gmail`() {
        val store = store()
        store.addBulk(
            "[gmail1@example.com]\n${geminiKey(1)}\n${geminiKey(2)}\n" +
                "[gmail2@example.com]\n${geminiKey(3)}",
        )
        val poolPrefs = MemoryPrefs()
        val pool = KeyPool(store, { poolPrefs })
        pool.acquire(KeyProvider.GEMINI)
        pool.acquire(KeyProvider.GEMINI)
        val usage = pool.groupUsage(KeyProvider.GEMINI)
        assertEquals(2, usage.size)
        val gmail1 = usage.single { it.group == "gmail1@example.com" }
        val gmail2 = usage.single { it.group == "gmail2@example.com" }
        assertEquals(2, gmail1.keyCount)
        assertEquals(1, gmail2.keyCount)
        // Two acquires interleaved: one use in each Gmail.
        assertEquals(1, gmail1.usesToday)
        assertEquals(1, gmail2.usesToday)
        assertEquals(999, gmail1.remainingToday)
        assertEquals(499, gmail2.remainingToday)
        assertEquals(2, gmail1.usableCount)
    }

    @Test
    fun `keysFor keeps candidates past 500 group uses like usage`() {
        val store = store()
        // Same Gmail group under trim/case variants, plus a
        // disabled neighbour: grouping is trim+lowercase and
        // only enabled keys lend uses/size to the budget.
        fun add(n: Int, group: String): String =
            (store.addKey(geminiKey(n), group = group)
                as AddKeyResult.Added).key.id
        val first = add(1, " Gmail1@Example.com ")
        val second = add(2, "gmail1@example.COM")
        val spent = add(3, "gmail1@example.com")
        val disabled = add(4, "GMAIL1@example.com")
        assertTrue(store.setDisabled(disabled, true))
        val poolPrefs = MemoryPrefs()
        val now = System.currentTimeMillis()
        val pool = KeyPool(store, { poolPrefs }, nowMs = { now })
        val bucket = KeyPoolRules.pacificDayBucket(now)
        // Enabled group: 400+200+500 = 1100 uses over 3 enabled
        // keys -- past the old flat 500/group cap, inside the
        // 3x500 budget acquire/Usage use. The disabled key's
        // 900 uses lend nothing. `spent` sits at the per-key
        // 500 cap, so only the other two stay candidates.
        fun uses(id: String, count: Int) {
            poolPrefs.edit()
                .putString("s:$id", "$count|$bucket|0|0|NONE|0")
                .commit()
        }
        uses(first, 400)
        uses(second, 200)
        uses(spent, 500)
        uses(disabled, 900)

        val candidates = Wiring.KeyPoolKeySource(store, pool)
            .keysFor(KeyProvider.GEMINI.id)
        assertEquals(
            setOf(first, second),
            candidates.map { it.id }.toSet(),
        )

        // Usage agrees: same usable count, and remaining is
        // min(per-key remainders 100+300+0, 1500-1100 headroom).
        val usage = pool.groupUsage(KeyProvider.GEMINI).single()
        assertEquals(candidates.size, usage.usableCount)
        assertEquals(400, usage.remainingToday)
    }
}
