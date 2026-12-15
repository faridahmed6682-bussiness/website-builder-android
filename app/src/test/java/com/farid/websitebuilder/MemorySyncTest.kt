package com.farid.websitebuilder

import com.farid.websitebuilder.chat.GoalEntry
import com.farid.websitebuilder.chat.GoalStatus
import com.farid.websitebuilder.chat.LessonEntry
import com.farid.websitebuilder.chat.MemoryEntry
import com.farid.websitebuilder.chat.MemorySyncCodec
import com.farid.websitebuilder.chat.MemorySyncData
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.chat.ReminderStatus
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory Firestore sync (chat/MemorySync.kt): pure merge/conflict,
 * owner-hash + secret fence on both sides, encode/decode (never a
 * settings/user doc), push diff, and the store export/import seam
 * (other owners + reminders untouched).
 */
class MemorySyncTest {

    private val owner = "owner-hash-a"
    private val foreign = "owner-hash-b"
    private val now = 1_700_000_000_000L

    private fun memory(
        id: String = "mem-1",
        text: String = "Guard price is 240 per dozen",
        category: String = "",
        pinned: Boolean = false,
        created: Long = now - 10_000,
        updated: Long = now - 5_000,
        ownerHash: String = owner,
    ) = MemoryEntry(id, text, category, pinned, created, updated, ownerHash)

    private fun lesson(
        id: String = "les-1",
        text: String = "Check CI summary first",
        context: String = "",
        created: Long = now - 10_000,
        updated: Long = now - 5_000,
        ownerHash: String = owner,
    ) = LessonEntry(id, text, context, created, updated, ownerHash)

    private fun goal(
        id: String = "goal-1",
        title: String = "Ship the app",
        detail: String = "",
        status: GoalStatus = GoalStatus.ACTIVE,
        created: Long = now - 10_000,
        updated: Long = now - 5_000,
        ownerHash: String = owner,
    ) = GoalEntry(id, title, detail, status, created, updated, ownerHash)

    private fun merge(
        local: MemorySyncData,
        remote: MemorySyncData,
        maxMemories: Int = MemoryToolStore.MAX_MEMORIES,
    ) = MemorySyncCodec.merge(
        local, remote, ownerHash = owner, nowMs = now,
        maxMemories = maxMemories,
    )

    // ------------------------------------------------------------ merge

    @Test
    fun unionKeepsRowsFromBothSides() {
        val result = merge(
            local = MemorySyncData(memories = listOf(memory("mem-a"))),
            remote = MemorySyncData(
                memories = listOf(memory("mem-b", "Remote fact")),
                lessons = listOf(lesson()),
                goals = listOf(goal()),
            ),
        )
        assertEquals(
            setOf("mem-a", "mem-b"),
            result.merged.memories.map { it.id }.toSet(),
        )
        assertEquals(1, result.merged.lessons.size)
        assertEquals(1, result.merged.goals.size)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(0, result.overwrittenCount)
    }

    @Test
    fun newerStampWinsAndOverwriteIsCounted() {
        val result = merge(
            local = MemorySyncData(
                memories = listOf(memory(text = "new", updated = now - 1)),
            ),
            remote = MemorySyncData(
                memories = listOf(memory(text = "old", updated = now - 9)),
            ),
        )
        assertEquals("new", result.merged.memories.single().text)
        assertEquals(1, result.overwrittenCount)
        assertTrue(result.conflicts.isEmpty())

        val remoteNewer = merge(
            local = MemorySyncData(
                goals = listOf(goal(status = GoalStatus.ACTIVE)),
            ),
            remote = MemorySyncData(
                goals = listOf(
                    goal(
                        status = GoalStatus.DONE,
                        updated = now - 1,
                    ),
                ),
            ),
        )
        assertEquals(
            GoalStatus.DONE,
            remoteNewer.merged.goals.single().status,
        )
        assertEquals(1, remoteNewer.overwrittenCount)
    }

    @Test
    fun identicalRowsAreNotConflictsOrOverwrites() {
        val row = memory()
        val result = merge(
            MemorySyncData(memories = listOf(row)),
            MemorySyncData(memories = listOf(row)),
        )
        assertEquals(listOf(row), result.merged.memories)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(0, result.overwrittenCount)
    }

    @Test
    fun equalStampConflictIsNamedAndDeterministic() {
        val local = MemorySyncData(
            memories = listOf(memory(text = "alpha fact")),
        )
        val remote = MemorySyncData(
            memories = listOf(memory(text = "beta fact")),
        )
        val forward = merge(local, remote)
        val backward = merge(remote, local)
        // Same winner regardless of which side is "local".
        assertEquals(
            forward.merged.memories.single().text,
            backward.merged.memories.single().text,
        )
        assertEquals(1, forward.conflicts.size)
        assertEquals("memory", forward.conflicts[0].kind)
        assertEquals("mem-1", forward.conflicts[0].entryId)
        // Conflict record carries no entry content.
        assertFalse(forward.conflicts[0].reason.contains("alpha"))
        assertFalse(forward.conflicts[0].reason.contains("beta"))
    }

    @Test
    fun equalStampPinnedAndTerminalGoalWin() {
        val pinned = merge(
            MemorySyncData(memories = listOf(memory(text = "zzz"))),
            MemorySyncData(
                memories = listOf(memory(text = "aaa", pinned = true)),
            ),
        )
        assertTrue(pinned.merged.memories.single().pinned)
        assertEquals("remote", pinned.conflicts.single().kept)

        val closed = merge(
            MemorySyncData(goals = listOf(goal(status = GoalStatus.ACTIVE))),
            MemorySyncData(goals = listOf(goal(status = GoalStatus.DONE))),
        )
        assertEquals(GoalStatus.DONE, closed.merged.goals.single().status)
        assertEquals(1, closed.conflicts.size)
    }

    @Test
    fun sameFactDifferentIdsDedupes() {
        val result = merge(
            local = MemorySyncData(
                memories = listOf(
                    memory(
                        "mem-a", "Guard  price is 240",
                        pinned = true, created = now - 20_000,
                        updated = now - 8_000,
                    ),
                ),
            ),
            remote = MemorySyncData(
                memories = listOf(
                    memory(
                        "mem-b", "guard price is 240",
                        category = "shop", created = now - 9_000,
                        updated = now - 1_000,
                    ),
                ),
            ),
        )
        val merged = result.merged.memories.single()
        assertEquals(1, result.dedupedCount)
        assertTrue(merged.pinned)
        assertEquals("shop", merged.category)
        assertEquals(now - 20_000, merged.createdAtMs)
        assertEquals(now - 1_000, merged.updatedAtMs)
    }

    @Test
    fun futureStampsClampSoSkewedClockCannotWinForever() {
        val result = merge(
            local = MemorySyncData(
                memories = listOf(memory(text = "local", updated = now)),
            ),
            remote = MemorySyncData(
                memories = listOf(
                    memory(
                        text = "from the future",
                        created = now + 86_400_000,
                        updated = now + 86_400_000,
                    ),
                ),
            ),
        )
        assertEquals(1, result.clampedFutureCount)
        assertTrue(
            result.merged.memories.single().updatedAtMs <= now,
        )
    }

    @Test
    fun capsReapplyAfterMergeAndCutsAreCounted() {
        val result = merge(
            local = MemorySyncData(
                memories = listOf(
                    memory("mem-old", "old fact", updated = now - 9_000),
                    memory(
                        "mem-pinned", "pinned fact", pinned = true,
                        updated = now - 9_500,
                    ),
                ),
            ),
            remote = MemorySyncData(
                memories = listOf(
                    memory("mem-new", "new fact", updated = now - 100),
                ),
            ),
            maxMemories = 2,
        )
        assertEquals(
            setOf("mem-pinned", "mem-new"),
            result.merged.memories.map { it.id }.toSet(),
        )
        assertEquals(1, result.cappedOutCount)
    }

    // ------------------------------------------------------------- fence

    @Test
    fun foreignAndBlankOwnerRowsDropFromBothSides() {
        val result = merge(
            local = MemorySyncData(
                memories = listOf(memory(ownerHash = foreign)),
            ),
            remote = MemorySyncData(
                memories = listOf(
                    memory("mem-b", "other fact", ownerHash = ""),
                ),
                goals = listOf(goal(ownerHash = foreign)),
            ),
        )
        assertTrue(result.merged.memories.isEmpty())
        assertTrue(result.merged.goals.isEmpty())
        assertEquals(3, result.droppedForeignCount)
    }

    @Test
    fun secretShapedRowsDropFromBothSides() {
        val secret = "sk-" + "a".repeat(24)
        val result = merge(
            local = MemorySyncData(
                memories = listOf(memory(text = "key is $secret")),
            ),
            remote = MemorySyncData(
                lessons = listOf(lesson(text = "token $secret")),
                goals = listOf(goal(detail = "password: hunter2secret")),
                memories = listOf(memory("mem-ok", "clean fact")),
            ),
        )
        assertEquals(
            listOf("mem-ok"),
            result.merged.memories.map { it.id },
        )
        assertTrue(result.merged.lessons.isEmpty())
        assertTrue(result.merged.goals.isEmpty())
        assertEquals(3, result.droppedSecretCount)
    }

    // ------------------------------------------------------ encode/decode

    @Test
    fun encodeCarriesOnlyEntryFieldsNeverSettings() {
        val uid = "uid-123"
        val fields = MemorySyncCodec.encodeMemory(
            uid, memory(ownerHash = "hash"),
        )
        assertEquals(
            setOf(
                "ownerUid", "ownerUidHash", "schemaVersion", "kind",
                "entryId", "text", "category", "pinned",
                "createdAtMs", "updatedAtMs",
            ),
            fields.keys,
        )
        assertFalse(fields.keys.any { it.contains("setting", true) })
        assertFalse(fields.keys.any { it.contains("key", true) })
        // Doc id is a hash: no raw entry id, no path separators.
        val docId = MemorySyncCodec.docId("memory", "mem/../evil")
        assertEquals(64, docId.length)
        assertFalse(docId.contains("/"))
        assertFalse(docId.contains("evil"))
    }

    @Test
    fun decodeDropsForeignStampedAndMalformedDocs() {
        val uid = "uid-123"
        val good = MemorySyncCodec.encodeMemory(
            uid, memory(ownerHash = owner),
        )
        val foreignDoc = MemorySyncCodec.encodeMemory(
            "uid-other", memory("mem-x", "foreign", ownerHash = owner),
        )
        val wrongHash = MemorySyncCodec.encodeLesson(
            uid, lesson(ownerHash = foreign),
        )
        val malformed = mapOf<String, Any?>(
            "ownerUid" to uid, "ownerUidHash" to owner,
            "kind" to "settings", "entryId" to "s-1",
        )
        val futureSchema = MemorySyncCodec.encodeMemory(
            uid, memory("mem-future", "future", ownerHash = owner),
        ) + ("schemaVersion" to 99)
        val decoded = MemorySyncCodec.decodeAll(
            listOf(good, foreignDoc, wrongHash, malformed, futureSchema),
            uid = uid, ownerHash = owner,
        )
        assertEquals(listOf("mem-1"), decoded.data.memories.map { it.id })
        assertTrue(decoded.data.lessons.isEmpty())
        assertEquals(4, decoded.droppedCount)
    }

    @Test
    fun encodeDecodeRoundTripsAllKinds() {
        val uid = "uid-123"
        val docs = listOf(
            MemorySyncCodec.encodeMemory(uid, memory(ownerHash = owner)),
            MemorySyncCodec.encodeLesson(
                uid, lesson(context = "ctx", ownerHash = owner),
            ),
            MemorySyncCodec.encodeGoal(
                uid,
                goal(
                    detail = "d", status = GoalStatus.DONE,
                    ownerHash = owner,
                ),
            ),
        )
        val decoded = MemorySyncCodec.decodeAll(docs, uid, owner)
        assertEquals(0, decoded.droppedCount)
        assertEquals(memory(ownerHash = owner), decoded.data.memories.single())
        assertEquals(
            lesson(context = "ctx", ownerHash = owner),
            decoded.data.lessons.single(),
        )
        assertEquals(
            goal(detail = "d", status = GoalStatus.DONE, ownerHash = owner),
            decoded.data.goals.single(),
        )
    }

    @Test
    fun pushDiffOnlyWritesMissingOrChangedAndRefences() {
        // pushDiff derives the owner hash from the uid, so build
        // rows stamped with that hash.
        val uid = "uid-123"
        val hash = com.farid.websitebuilder.chat.uidHash(uid)
        val same = memory("mem-same", "same fact", ownerHash = hash)
        val changed = memory("mem-changed", "new text", ownerHash = hash)
        val secretRow = memory(
            "mem-secret", "sk-" + "b".repeat(24), ownerHash = hash,
        )
        val foreignRow = memory(
            "mem-foreign", "foreign fact", ownerHash = foreign,
        )
        val diff = MemorySyncCodec.pushDiff(
            merged = MemorySyncData(
                memories = listOf(same, changed, secretRow, foreignRow),
            ),
            remote = MemorySyncData(
                memories = listOf(
                    same,
                    changed.copy(text = "old text"),
                    // Cloud-only row: never deleted by sync.
                    memory("mem-cloud", "cloud only", ownerHash = hash),
                ),
            ),
            uid = uid,
        )
        assertEquals(1, diff.size)
        assertEquals(
            MemorySyncCodec.docId("memory", "mem-changed"),
            diff.single().first,
        )
        assertEquals("new text", diff.single().second["text"])
    }

    // -------------------------------------------------------- store seam

    private fun tempDir(): File =
        Files.createTempDirectory("wba-memory-sync").toFile()
            .apply { deleteOnExit() }

    @Test
    fun storeSeamIsOwnerScopedAndLeavesRemindersAlone() {
        val dir = tempDir()
        var currentOwner: String? = owner
        var ids = 0
        val store = MemoryToolStore(
            dir = dir,
            clock = { now },
            idGen = { prefix -> "$prefix-${++ids}" },
            currentOwnerHash = { currentOwner },
        )
        store.saveMemory("owner A fact")
        val reminder = store.addReminder("call supplier", now + 60_000)
        currentOwner = foreign
        store.saveMemory("owner B fact")
        currentOwner = owner

        val exported = store.exportForSync()
        assertEquals(
            listOf("owner A fact"),
            exported.memories.map { it.text },
        )

        // Import a merged set containing a foreign row and a
        // secret row: both must drop at the seam too.
        val stored = store.importMergedForSync(
            MemorySyncData(
                memories = listOf(
                    memory("mem-remote", "remote fact"),
                    memory("mem-foreign", "foreign", ownerHash = foreign),
                    memory(
                        "mem-secret",
                        "sk-" + "c".repeat(24),
                    ),
                ),
            ),
        )
        assertEquals(listOf("mem-remote"), stored.memories.map { it.id })
        assertEquals(
            listOf("remote fact"),
            store.readMemories().map { it.text },
        )
        // Reminder untouched; owner B's row untouched.
        assertEquals(
            ReminderStatus.PENDING,
            store.reminder(reminder.id)?.status,
        )
        currentOwner = foreign
        assertEquals(
            listOf("owner B fact"),
            store.readMemories().map { it.text },
        )
        // Signed out exports nothing.
        currentOwner = null
        assertTrue(store.exportForSync().memories.isEmpty())
    }
}
