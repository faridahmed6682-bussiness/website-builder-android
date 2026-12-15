package com.farid.websitebuilder

import com.farid.websitebuilder.chat.GoalEntry
import com.farid.websitebuilder.chat.GoalStatus
import com.farid.websitebuilder.chat.LessonEntry
import com.farid.websitebuilder.chat.MemoryEntry
import com.farid.websitebuilder.chat.MemorySync
import com.farid.websitebuilder.chat.MemorySyncCodec
import com.farid.websitebuilder.chat.MemorySyncConflict
import com.farid.websitebuilder.chat.MemorySyncData
import com.farid.websitebuilder.chat.MemorySyncEngine
import com.farid.websitebuilder.chat.MemorySyncOutcome
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.chat.ReminderStatus
import com.farid.websitebuilder.chat.summary
import com.farid.websitebuilder.chat.uidHash
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        val futureDocId =
            MemorySyncCodec.docId("memory", "mem-future")
        val decoded = MemorySyncCodec.decodeAll(
            listOf(
                "doc-good" to good,
                "doc-foreign" to foreignDoc,
                "doc-wrong-hash" to wrongHash,
                "doc-malformed" to malformed,
                futureDocId to futureSchema,
            ),
            uid = uid, ownerHash = owner,
        )
        assertEquals(listOf("mem-1"), decoded.data.memories.map { it.id })
        assertTrue(decoded.data.lessons.isEmpty())
        // Future-schema is protected, not dropped-as-foreign.
        assertEquals(3, decoded.droppedCount)
        assertEquals(setOf(futureDocId), decoded.protectedDocIds)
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
        val decoded = MemorySyncCodec.decodeAll(
            docs.mapIndexed { index, doc -> "doc-$index" to doc },
            uid, owner,
        )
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

    // ----------------------------------------------------- engine rounds

    private fun engineStore(dir: File, hash: String): MemoryToolStore {
        var ids = 0
        return MemoryToolStore(
            dir = dir,
            clock = { now },
            idGen = { prefix -> "$prefix-${++ids}" },
            currentOwnerHash = { hash },
        )
    }

    @Test
    fun mutationDuringFetchSurvivesImportAndIsPushed() = runBlocking {
        val uid = "uid-123"
        val hash = uidHash(uid)
        val store = engineStore(tempDir(), hash)
        store.saveMemory("before fetch fact")
        val pushed = mutableListOf<Pair<String, Map<String, Any?>>>()
        val outcome = MemorySyncEngine.run(
            store = store, uid = uid, ownerHash = hash,
            clock = { now }, stillOwner = { true },
            fetch = {
                // A tool save lands while the cloud fetch is in
                // flight: the round must re-export/re-merge at
                // import, not replace this row away.
                store.saveMemory("during fetch fact")
                val remote = memory(
                    "mem-remote", "remote fact", ownerHash = hash,
                )
                listOf(
                    MemorySyncCodec.docId("memory", remote.id) to
                        MemorySyncCodec.encodeMemory(uid, remote),
                )
            },
            push = { diff -> pushed += diff; false },
        )
        assertTrue(outcome is MemorySyncOutcome.Synced)
        assertEquals(
            setOf("before fetch fact", "during fetch fact", "remote fact"),
            store.readMemories().map { it.text }.toSet(),
        )
        // Both local rows pushed; the identical remote row is not.
        assertEquals(
            setOf("before fetch fact", "during fetch fact"),
            pushed.map { it.second["text"] }.toSet(),
        )
        assertEquals(1, (outcome as MemorySyncOutcome.Synced).pulledCount)
    }

    @Test
    fun concurrentRoundsAreSerialisedOnOneMutex() = runBlocking {
        val uid = "uid-123"
        val hash = uidHash(uid)
        val store = engineStore(tempDir(), hash)
        val events = mutableListOf<String>()
        var active = 0
        var maxActive = 0
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        suspend fun round(name: String): MemorySyncOutcome =
            MemorySyncEngine.run(
                store = store, uid = uid, ownerHash = hash,
                clock = { now }, stillOwner = { true },
                fetch = {
                    active++
                    maxActive = maxOf(maxActive, active)
                    events += "$name-fetch"
                    if (name == "first") {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                    active--
                    emptyList()
                },
                push = { false },
            )
        val first = async { round("first") }
        withTimeout(5_000) { firstEntered.await() }
        val second = async { round("second") }
        delay(150)
        // Second round has not entered its fetch while the first
        // round is still in flight.
        assertEquals(listOf("first-fetch"), events)
        releaseFirst.complete(Unit)
        assertTrue(first.await() is MemorySyncOutcome.Synced)
        assertTrue(second.await() is MemorySyncOutcome.Synced)
        assertEquals(listOf("first-fetch", "second-fetch"), events)
        assertEquals(1, maxActive)
    }

    @Test
    fun futureSchemaDocIsNeverPushedOver() = runBlocking {
        val uid = "uid-123"
        val hash = uidHash(uid)
        val store = engineStore(tempDir(), hash)
        store.saveMemory("local version")
        val localId = store.readMemories().single().id
        val futureDocId = MemorySyncCodec.docId("memory", localId)
        val futureDoc = MemorySyncCodec.encodeMemory(
            uid,
            memory(localId, "future version", ownerHash = hash),
        ) + ("schemaVersion" to 99)
        var pushCalled = false
        val outcome = MemorySyncEngine.run(
            store = store, uid = uid, ownerHash = hash,
            clock = { now }, stillOwner = { true },
            fetch = { listOf(futureDocId to futureDoc) },
            push = { pushCalled = true; false },
        )
        // Local row kept, nothing uploaded over the future doc.
        assertFalse(pushCalled)
        assertEquals(
            listOf("local version"),
            store.readMemories().map { it.text },
        )
        val synced = outcome as MemorySyncOutcome.Synced
        assertEquals(0, synced.pushedCount)
        assertEquals(1, synced.protectedFutureCount)
        assertEquals(0, synced.droppedForeignCount)

        // Codec level: exclusion is by doc id, other rows still push.
        val other = memory("mem-other", "other fact", ownerHash = hash)
        val diff = MemorySyncCodec.pushDiff(
            merged = MemorySyncData(
                memories = listOf(
                    memory(localId, "local version", ownerHash = hash),
                    other,
                ),
            ),
            remote = MemorySyncData(),
            uid = uid,
            excludeDocIds = setOf(futureDocId),
        )
        assertEquals(
            listOf(MemorySyncCodec.docId("memory", "mem-other")),
            diff.map { it.first },
        )
    }

    @Test
    fun overCapFetchFailsClosedWithoutImportOrPush() = runBlocking {
        val uid = "uid-123"
        val hash = uidHash(uid)
        val store = engineStore(tempDir(), hash)
        store.saveMemory("local fact")
        var pushCalled = false
        val remoteDocs = (1..3).map { i ->
            val row = memory("mem-r$i", "remote $i", ownerHash = hash)
            MemorySyncCodec.docId("memory", row.id) to
                MemorySyncCodec.encodeMemory(uid, row)
        }
        val outcome = MemorySyncEngine.run(
            store = store, uid = uid, ownerHash = hash,
            clock = { now }, stillOwner = { true },
            maxFetchDocs = 2,
            fetch = { remoteDocs },
            push = { pushCalled = true; false },
        )
        assertTrue(outcome is MemorySyncOutcome.Failed)
        assertFalse(pushCalled)
        // Truncated view never merged: local exactly as before.
        assertEquals(
            listOf("local fact"),
            store.readMemories().map { it.text },
        )
        // The production cap leaves headroom over the row caps.
        assertTrue(
            MemorySync.MAX_FETCH_DOCS >
                MemoryToolStore.MAX_MEMORIES +
                MemoryToolStore.MAX_LESSONS +
                MemoryToolStore.MAX_GOALS,
        )
    }

    @Test
    fun accountChangeDuringFetchAppliesNothing() = runBlocking {
        val uid = "uid-123"
        val hash = uidHash(uid)
        val store = engineStore(tempDir(), hash)
        store.saveMemory("local fact")
        var stillOwner = true
        var pushCalled = false
        val remote = memory("mem-remote", "remote", ownerHash = hash)
        val outcome = MemorySyncEngine.run(
            store = store, uid = uid, ownerHash = hash,
            clock = { now }, stillOwner = { stillOwner },
            fetch = {
                stillOwner = false
                listOf(
                    MemorySyncCodec.docId("memory", remote.id) to
                        MemorySyncCodec.encodeMemory(uid, remote),
                )
            },
            push = { pushCalled = true; false },
        )
        assertTrue(outcome is MemorySyncOutcome.Unavailable)
        assertFalse(pushCalled)
        assertEquals(
            listOf("local fact"),
            store.readMemories().map { it.text },
        )
    }

    @Test
    fun syncNeverClaimsOrUploadsLegacyUnownedRows() = runBlocking {
        val dir = tempDir()
        dir.mkdirs()
        val file = File(dir, MemoryToolStore.FILE_NAME)
        file.writeText(
            """{"version":1,
              "memories":[{"id":"mem-legacy","text":"legacy fact",
                "createdAtMs":1,"updatedAtMs":2}],
              "lessons":[],"goals":[],"reminders":[]}
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val uid = "uid-123"
        val hash = uidHash(uid)
        var currentOwner: String? = hash
        var ids = 0
        val store = MemoryToolStore(
            dir = dir,
            clock = { now },
            idGen = { prefix -> "$prefix-${++ids}" },
            currentOwnerHash = { currentOwner },
        )
        // Export alone must not claim (or stamp the file).
        assertTrue(store.exportForSync().memories.isEmpty())
        assertFalse(file.readText(Charsets.UTF_8).contains(hash))

        val pushed = mutableListOf<Pair<String, Map<String, Any?>>>()
        val outcome = MemorySyncEngine.run(
            store = store, uid = uid, ownerHash = hash,
            clock = { now }, stillOwner = { true },
            fetch = { emptyList() },
            push = { diff -> pushed += diff; false },
        )
        assertTrue(outcome is MemorySyncOutcome.Synced)
        assertTrue(pushed.isEmpty())
        assertFalse(file.readText(Charsets.UTF_8).contains(hash))

        // Import preserves the still-unclaimed legacy row instead
        // of claiming-then-deleting it.
        store.importMergedForSync(
            MemorySyncData(
                memories = listOf(
                    memory("mem-remote", "remote fact", ownerHash = hash),
                ),
            ),
        )
        assertEquals(
            listOf("remote fact"),
            store.exportForSync().memories.map { it.text },
        )
        // Proof it stayed unclaimed through sync+import: another
        // account's first interactive read is what claims it.
        currentOwner = foreign
        assertEquals(
            listOf("legacy fact"),
            store.readMemories().map { it.text },
        )
    }

    @Test
    fun outcomeSummaryAndLastOutcomeAreContentFree() {
        val outcome = MemorySyncOutcome.Synced(
            pushedCount = 2,
            pulledCount = 1,
            conflicts = listOf(
                MemorySyncConflict(
                    kind = "memory",
                    entryId = "mem-secret-id",
                    kept = "local",
                    reason = "equal updatedAtMs, different content",
                ),
            ),
            droppedSecretCount = 1,
            droppedForeignCount = 3,
            protectedFutureCount = 1,
        )
        val summary = outcome.summary()
        assertTrue(summary.contains("pushed=2"))
        assertTrue(summary.contains("protectedFuture=1"))
        assertFalse(summary.contains("mem-secret-id"))
        MemorySync.publishOutcome(outcome)
        assertEquals(outcome, MemorySync.lastOutcome.value)
    }
}
