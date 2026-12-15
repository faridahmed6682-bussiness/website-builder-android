package com.farid.websitebuilder

import com.farid.websitebuilder.chat.GoalStatus
import com.farid.websitebuilder.chat.MemoryToolExecutor
import com.farid.websitebuilder.chat.MemoryToolStore
import com.farid.websitebuilder.chat.MemoryTools
import com.farid.websitebuilder.chat.ReminderEntry
import com.farid.websitebuilder.chat.ReminderFireDecision
import com.farid.websitebuilder.chat.ReminderScheduler
import com.farid.websitebuilder.chat.ReminderStatus
import com.farid.websitebuilder.chat.reminderFireDecision
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Durable memory / lessons / reminders / goals
 * (chat/MemoryTools.kt): persistence across store instances (the
 * process-death case), de-duplication, caps, secret refusal, corrupt
 * quarantine, reminder scheduling through a fake scheduler, and the
 * tool schemas / executor contract wiring will rely on.
 */
class MemoryToolsTest {

    private var now = 1_700_000_000_000L
    private var idCounter = 0

    private fun tempDir(): File {
        val dir = Files.createTempDirectory("wba-memory-tools").toFile()
        dir.deleteOnExit()
        return dir
    }

    private fun store(
        dir: File,
        maxMemories: Int = MemoryToolStore.MAX_MEMORIES,
        maxGoals: Int = MemoryToolStore.MAX_GOALS,
        maxPendingReminders: Int =
            MemoryToolStore.MAX_PENDING_REMINDERS,
    ): MemoryToolStore = MemoryToolStore(
        dir = dir,
        clock = { now },
        idGen = { prefix -> "$prefix-${++idCounter}" },
        maxMemories = maxMemories,
        maxGoals = maxGoals,
        maxPendingReminders = maxPendingReminders,
    )

    private class FakeScheduler : ReminderScheduler {
        val scheduled = mutableListOf<ReminderEntry>()
        val cancelled = mutableListOf<String>()
        var failSchedule = false

        override fun schedule(reminder: ReminderEntry) {
            if (failSchedule) throw IllegalStateException("no workmanager")
            scheduled.removeAll { it.id == reminder.id }
            scheduled += reminder
        }

        override fun cancel(reminderId: String) {
            cancelled += reminderId
            scheduled.removeAll { it.id == reminderId }
        }
    }

    private fun executor(
        store: MemoryToolStore,
        scheduler: FakeScheduler = FakeScheduler(),
    ): MemoryToolExecutor = MemoryToolExecutor(
        store = store, scheduler = scheduler, clock = { now },
    )

    private fun args(json: String): JsonValue.Obj =
        Json.parse(json).asObject()!!

    private fun exec(
        executor: MemoryToolExecutor,
        name: String,
        json: String = "{}",
    ): JsonValue.Obj = runBlocking {
        Json.parse(executor.execute(name, args(json))).asObject()!!
    }

    // ---------------------------------------------------------- memories

    @Test
    fun memorySurvivesNewStoreInstance() {
        val dir = tempDir()
        val saved = store(dir).saveMemory(
            "Guard dozen buy price target is 150-160 taka",
            category = "business", pinned = true,
        )
        assertFalse(saved.deduped)

        // Fresh instance = process death / app restart.
        val read = store(dir).readMemories(query = "guard price")
        assertEquals(1, read.size)
        assertEquals(saved.entry.id, read[0].id)
        assertEquals("business", read[0].category)
        assertTrue(read[0].pinned)
    }

    @Test
    fun duplicateMemoryUpdatesInsteadOfDuplicating() {
        val dir = tempDir()
        val s = store(dir)
        val first = s.saveMemory("Prefers Bengali replies")
        now += 1_000
        val second = s.saveMemory(
            "  prefers   bengali replies ",
            category = "preference", pinned = true,
        )
        assertTrue(second.deduped)
        assertEquals(first.entry.id, second.entry.id)
        assertEquals(1, s.memoryCount())
        val read = s.readMemories()
        assertEquals("preference", read[0].category)
        assertTrue(read[0].pinned)
        assertEquals(now, read[0].updatedAtMs)
    }

    @Test
    fun readMemorySearchCategoryAndPinnedOrder() {
        val s = store(tempDir())
        s.saveMemory("Shop opens at 9am", category = "business")
        now += 10
        s.saveMemory("Mother lives in Palashbari", category = "family")
        now += 10
        s.saveMemory("Shop rent due on the 5th", category = "business",
            pinned = true)

        val shop = s.readMemories(query = "shop")
        assertEquals(2, shop.size)
        // Pinned first even though it is also newest; and pinned wins
        // over a newer unpinned entry:
        now += 10
        s.saveMemory("Shop sign repainted", category = "business")
        assertEquals(
            "Shop rent due on the 5th",
            s.readMemories(query = "shop")[0].text,
        )
        assertEquals(
            1, s.readMemories(category = "FAMILY").size,
        )
        // Every query token must match.
        assertEquals(0, s.readMemories(query = "shop palashbari").size)
        assertEquals(1, s.readMemories(limit = 1).size)
    }

    @Test
    fun memoryCapEvictsOldestUnpinnedFirst() {
        val s = store(tempDir(), maxMemories = 3)
        s.saveMemory("pinned fact", pinned = true)
        now += 10; s.saveMemory("old fact")
        now += 10; s.saveMemory("mid fact")
        now += 10; s.saveMemory("new fact")
        val texts = s.readMemories(limit = 50).map { it.text }
        assertEquals(3, texts.size)
        assertTrue("pinned fact" in texts)
        assertFalse("old fact" in texts)
        assertTrue("new fact" in texts)
    }

    @Test
    fun secretShapedMemoryIsRefused() {
        val s = store(tempDir())
        for (secret in listOf(
            "my key is sk-abcdefghijklmnopqrstuvwxyz0123456789",
            "AIzaSyA1234567890abcdefghijklmnopqrstu",
            "-----BEGIN PRIVATE KEY----- abc",
            "token ghp_abcdefghijklmnopqrstuvwxyz0123456789",
        )) {
            try {
                s.saveMemory(secret)
                fail("secret-shaped memory must be refused: $secret")
            } catch (expected: IllegalArgumentException) {
                assertTrue(
                    expected.message!!.contains("Refusing"),
                )
            }
        }
        assertEquals(0, s.memoryCount())
        // Ordinary text mentioning keys is fine.
        s.saveMemory("API keys live in the Keys tab, never in chat")
        assertEquals(1, s.memoryCount())
    }

    @Test
    fun blankAndOversizeMemoryRefused() {
        val s = store(tempDir())
        try {
            s.saveMemory("   ")
            fail("blank memory must be refused")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            s.saveMemory("x".repeat(MemoryToolStore.MAX_MEMORY_CHARS + 1))
            fail("oversize memory must be refused")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // ----------------------------------------------------------- lessons

    @Test
    fun lessonSavesDedupesAndShowsInContext() {
        val dir = tempDir()
        val s = store(dir)
        val first = s.saveLesson(
            "Check imports before assuming an icon is missing",
            context = "CI failure",
        )
        val again = s.saveLesson(
            "check imports before assuming an icon is missing",
        )
        assertTrue(again.deduped)
        assertEquals(first.entry.id, again.entry.id)
        assertEquals(1, store(dir).readLessons().size)

        s.saveMemory("Prefers Bengali replies", pinned = true)
        s.saveGoal("Launch rental plugin")
        val block = s.contextBlock()
        assertTrue(block.contains("Prefers Bengali replies"))
        assertTrue(block.contains("Lessons learned:"))
        assertTrue(block.contains("Check imports"))
        assertTrue(block.contains("Active goals:"))
        assertTrue(block.contains("Launch rental plugin"))
        assertTrue(block.length <= MemoryToolStore.MAX_CONTEXT_BLOCK_CHARS)
    }

    @Test
    fun contextBlockEmptyWhenNothingStored() {
        assertEquals("", store(tempDir()).contextBlock())
    }

    // ------------------------------------------------------------- goals

    @Test
    fun goalLifecycleAndList() {
        val dir = tempDir()
        val ex = executor(store(dir))
        val saved = exec(
            ex, MemoryTools.SAVE_GOAL,
            """{"title":"Set Freemius payout","detail":"Payoneer"}""",
        )
        assertFalse(saved.optBoolean("updated_existing"))
        val id = saved["goal"]!!.asObject()!!.optString("id")
        assertTrue(id.isNotBlank())

        // Same title updates instead of duplicating.
        val updated = exec(
            ex, MemoryTools.SAVE_GOAL,
            """{"title":"set freemius payout","status":"done"}""",
        )
        assertTrue(updated.optBoolean("updated_existing"))
        assertEquals(
            id, updated["goal"]!!.asObject()!!.optString("id"),
        )

        exec(ex, MemoryTools.SAVE_GOAL, """{"title":"Second goal"}""")
        val all = exec(ex, MemoryTools.LIST_GOALS)
        assertEquals(2, all.optInt("count"))
        assertEquals(1, all.optInt("active_count"))
        assertEquals(1, all.optInt("done_count"))
        // Active listed before done.
        val goals = all["goals"]!!.asArray()!!.items
        assertEquals(
            "active", goals[0].asObject()!!.optString("status"),
        )
        val activeOnly = exec(
            ex, MemoryTools.LIST_GOALS, """{"status":"active"}""",
        )
        assertEquals(1, activeOnly.optInt("count"))
        // Durable across instances.
        assertEquals(2, store(dir).listGoals(null).size)
        assertEquals(
            GoalStatus.DONE,
            store(dir).listGoals(GoalStatus.DONE)[0].status,
        )
    }

    @Test
    fun goalCapRefusesWhenAllActive() {
        val s = store(tempDir(), maxGoals = 2)
        s.saveGoal("one")
        s.saveGoal("two")
        try {
            s.saveGoal("three")
            fail("full active goal list must refuse")
        } catch (expected: IllegalStateException) {
            // expected
        }
        // Finishing one makes room (oldest finished evicted).
        s.saveGoal("one", status = GoalStatus.DONE)
        s.saveGoal("three")
        assertEquals(
            setOf("two", "three"),
            s.listGoals(null).map { it.title }.toSet(),
        )
    }

    @Test
    fun saveGoalUnknownIdIsAnError() {
        val ex = executor(store(tempDir()))
        try {
            exec(
                ex, MemoryTools.SAVE_GOAL,
                """{"title":"x","id":"goal-nope"}""",
            )
            fail("unknown goal id must error")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("list_goals"))
        }
    }

    // --------------------------------------------------------- reminders

    @Test
    fun remindByDelaySchedulesAndPersists() {
        val dir = tempDir()
        val scheduler = FakeScheduler()
        val ex = executor(store(dir), scheduler)
        val result = exec(
            ex, MemoryTools.REMIND,
            """{"text":"Call the supplier","delay_minutes":30}""",
        )
        assertTrue(result.optBoolean("scheduled"))
        val reminder = result["reminder"]!!.asObject()!!
        assertEquals(now + 30 * 60_000L, reminder.optLong("due_at_epoch_ms"))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(
            reminder.optString("id"), scheduler.scheduled[0].id,
        )
        // Pending row survives a fresh instance (reboot case).
        val pending = store(dir).listReminders()
        assertEquals(1, pending.size)
        assertEquals("Call the supplier", pending[0].text)
    }

    @Test
    fun remindByAbsoluteTimeAndFractionalDelay() {
        val ex = executor(store(tempDir()))
        val at = now + 3_600_000L
        val byAt = exec(
            ex, MemoryTools.REMIND,
            """{"text":"a","at_epoch_ms":$at}""",
        )
        assertEquals(
            at,
            byAt["reminder"]!!.asObject()!!.optLong("due_at_epoch_ms"),
        )
        val byDelay = exec(
            ex, MemoryTools.REMIND,
            """{"text":"b","delay_minutes":0.5}""",
        )
        assertEquals(
            now + 30_000L,
            byDelay["reminder"]!!.asObject()!!
                .optLong("due_at_epoch_ms"),
        )
    }

    @Test
    fun remindRejectsPastBothAndNeither() {
        val ex = executor(store(tempDir()))
        for (json in listOf(
            """{"text":"x","at_epoch_ms":${now - 1}}""",
            """{"text":"x","delay_minutes":-5}""",
            """{"text":"x"}""",
            """{"text":"x","delay_minutes":5,"at_epoch_ms":${now + 1000}}""",
            """{"text":"x","delay_minutes":${60 * 24 * 400}}""",
        )) {
            try {
                exec(ex, MemoryTools.REMIND, json)
                fail("must reject: $json")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun remindScheduleFailureStillSavesAndReportsHonestly() {
        val dir = tempDir()
        val scheduler = FakeScheduler().apply { failSchedule = true }
        val ex = executor(store(dir), scheduler)
        val result = exec(
            ex, MemoryTools.REMIND,
            """{"text":"Water the plants","delay_minutes":10}""",
        )
        assertFalse(result.optBoolean("scheduled"))
        assertTrue(result.optString("note").contains("re-armed"))
        assertEquals(1, store(dir).listReminders().size)

        // Next start re-arms it.
        scheduler.failSchedule = false
        assertEquals(1, ex.reschedulePending())
        assertEquals(1, scheduler.scheduled.size)
    }

    @Test
    fun cancelReminderStopsDelivery() {
        val dir = tempDir()
        val scheduler = FakeScheduler()
        val ex = executor(store(dir), scheduler)
        val created = exec(
            ex, MemoryTools.REMIND,
            """{"text":"x","delay_minutes":10}""",
        )
        val id = created["reminder"]!!.asObject()!!.optString("id")
        val cancelled = exec(
            ex, MemoryTools.CANCEL_REMINDER, """{"id":"$id"}""",
        )
        assertTrue(cancelled.optBoolean("cancelled"))
        assertEquals(listOf(id), scheduler.cancelled)
        assertEquals(0, store(dir).listReminders().size)
        assertEquals(
            ReminderStatus.CANCELLED,
            store(dir).reminder(id)!!.status,
        )
        // Second cancel / unknown id report false, not an error.
        assertFalse(
            exec(ex, MemoryTools.CANCEL_REMINDER, """{"id":"$id"}""")
                .optBoolean("cancelled"),
        )
        assertFalse(
            exec(
                ex, MemoryTools.CANCEL_REMINDER,
                """{"id":"rem-nope"}""",
            ).optBoolean("cancelled"),
        )
    }

    @Test
    fun firedReminderIsIdempotentAndListed() {
        val dir = tempDir()
        val s = store(dir)
        val entry = s.addReminder("done thing", now + 60_000)
        assertTrue(s.markReminderFired(entry.id, delivered = true))
        assertFalse(s.markReminderFired(entry.id, delivered = true))
        assertFalse(s.cancelReminder(entry.id))
        val fired = store(dir).listReminders(ReminderStatus.FIRED)
        assertEquals(1, fired.size)
        assertTrue(fired[0].delivered)
        assertEquals(now, fired[0].firedAtMs)
    }

    @Test
    fun pendingReminderCapRefuses() {
        val s = store(tempDir(), maxPendingReminders = 2)
        s.addReminder("a", now + 1_000)
        s.addReminder("b", now + 2_000)
        try {
            s.addReminder("c", now + 3_000)
            fail("pending cap must refuse")
        } catch (expected: IllegalStateException) {
            // expected
        }
        // Cancelling frees a slot.
        s.cancelReminder(s.listReminders()[0].id)
        s.addReminder("c", now + 3_000)
        assertEquals(2, s.listReminders().size)
    }

    @Test
    fun reminderFireDecisionFromStoredState() {
        val pending = ReminderEntry(
            id = "rem-1", text = "x", dueAtMs = now, createdAtMs = now,
        )
        assertEquals(
            ReminderFireDecision.DELIVER,
            reminderFireDecision(pending, now),
        )
        assertEquals(
            ReminderFireDecision.DELIVER,
            reminderFireDecision(pending, now + 3_600_000),
        )
        assertEquals(
            ReminderFireDecision.RESCHEDULE,
            reminderFireDecision(
                pending.copy(dueAtMs = now + 3_600_000), now,
            ),
        )
        assertEquals(
            ReminderFireDecision.SKIP,
            reminderFireDecision(
                pending.copy(status = ReminderStatus.CANCELLED), now,
            ),
        )
        assertEquals(
            ReminderFireDecision.SKIP,
            reminderFireDecision(null, now),
        )
    }

    @Test
    fun reschedulePendingRearmsOverdueToo() {
        val dir = tempDir()
        val s = store(dir)
        s.addReminder("overdue", now - 60_000)
        s.addReminder("future", now + 60_000)
        val done = s.addReminder("fired", now - 1_000)
        s.markReminderFired(done.id, delivered = true)
        val scheduler = FakeScheduler()
        val ex = executor(s, scheduler)
        assertEquals(2, ex.reschedulePending())
        assertEquals(
            setOf("overdue", "future"),
            scheduler.scheduled.map { it.text }.toSet(),
        )
    }

    // ------------------------------------------------------------ store

    @Test
    fun corruptStoreIsQuarantinedNotOverwritten() {
        val dir = tempDir()
        val s = store(dir)
        s.saveMemory("before corruption")
        val file = File(dir, MemoryToolStore.FILE_NAME)
        file.writeText("{not json", Charsets.UTF_8)

        val recovered = store(dir)
        // Slice J: the committed .bak restores the last landed
        // document instead of starting empty.
        assertEquals(1, recovered.memoryCount())
        assertEquals(
            "before corruption",
            recovered.readMemories().single().text,
        )
        assertNotNull(recovered.recoveredCorruptFile)
        val quarantined = File(dir, recovered.recoveredCorruptFile!!)
        assertTrue(quarantined.isFile)
        assertEquals("{not json", quarantined.readText(Charsets.UTF_8))

        // Store keeps working afterwards and warns in read results.
        recovered.saveMemory("after corruption")
        val ex = executor(recovered)
        val read = exec(ex, MemoryTools.READ_MEMORY)
        assertEquals(2, read.optInt("count"))
        assertTrue(read.optString("warning").contains("quarantined"))
        assertEquals(2, store(dir).memoryCount())
    }

    @Test
    fun malformedRowsAreSkippedNotFatal() {
        val dir = tempDir()
        dir.mkdirs()
        File(dir, MemoryToolStore.FILE_NAME).writeText(
            """{"version":1,"memories":[
              {"id":"mem-1","text":"kept","createdAtMs":1,"updatedAtMs":2},
              {"id":"","text":"dropped"},
              {"text":"no id"},
              42
            ],"lessons":[],"goals":[],"reminders":[]}""",
            Charsets.UTF_8,
        )
        val read = store(dir).readMemories()
        assertEquals(1, read.size)
        assertEquals("kept", read[0].text)
        assertNull(store(dir).recoveredCorruptFile)
    }

    // ------------------------------------------------------ tool contract

    @Test
    fun toolDefsCoverAllNamesWithValidSchemas() {
        val defs = MemoryTools.toolDefs()
        assertEquals(MemoryTools.ALL_NAMES, defs.map { it.name }.toSet())
        assertEquals(defs.size, defs.map { it.name }.toSet().size)
        for (def in defs) {
            assertTrue(def.description.isNotBlank())
            val schema = Json.parse(def.parametersJson).asObject()
            assertNotNull("schema must parse: ${def.name}", schema)
            assertEquals("object", schema!!.optString("type"))
            val props = schema["properties"]!!.asObject()!!
            val required = schema["required"]!!.asArray()!!.items
                .map { it.asString() }
            for (name in required) {
                assertTrue(
                    "$name required but not a property of ${def.name}",
                    props.contains(name),
                )
            }
        }
        val byName = defs.associateBy { it.name }
        fun requiredOf(name: String): List<String> =
            Json.parse(byName.getValue(name).parametersJson)
                .asObject()!!["required"]!!.asArray()!!.items
                .map { it.asString() }
        assertEquals(listOf("text"), requiredOf(MemoryTools.SAVE_MEMORY))
        assertEquals(listOf("text"), requiredOf(MemoryTools.SAVE_LESSON))
        assertEquals(listOf("text"), requiredOf(MemoryTools.REMIND))
        assertEquals(listOf("id"), requiredOf(MemoryTools.CANCEL_REMINDER))
        assertEquals(listOf("title"), requiredOf(MemoryTools.SAVE_GOAL))
        assertEquals(emptyList<String>(), requiredOf(MemoryTools.READ_MEMORY))
        assertEquals(emptyList<String>(), requiredOf(MemoryTools.LIST_GOALS))
    }

    @Test
    fun classificationSetsPartitionAllNames() {
        assertTrue(
            MemoryTools.READ_ONLY_NAMES
                .intersect(MemoryTools.SIDE_EFFECTING_NAMES).isEmpty(),
        )
        assertEquals(
            MemoryTools.ALL_NAMES,
            MemoryTools.READ_ONLY_NAMES + MemoryTools.SIDE_EFFECTING_NAMES,
        )
        // Only the delete-type tool (cancel_reminder) cards.
        for (name in MemoryTools.ALL_NAMES) {
            assertEquals(
                name,
                name == MemoryTools.CANCEL_REMINDER,
                MemoryTools.requiresConfirmation(name),
            )
        }
    }

    @Test
    fun executorRejectsUnknownToolAndBadArgTypes() {
        val ex = executor(store(tempDir()))
        try {
            exec(ex, "forget_everything")
            fail("unknown tool must error")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            exec(ex, MemoryTools.SAVE_MEMORY, """{"text":42}""")
            fail("wrong-typed text must error, not silently default")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            exec(ex, MemoryTools.SAVE_MEMORY, "{}")
            fail("missing text must error")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            exec(
                ex, MemoryTools.LIST_GOALS, """{"status":"bogus"}""",
            )
            fail("bogus status must error")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun executorSaveAndReadMemoryRoundTrip() {
        val ex = executor(store(tempDir()))
        val saved = exec(
            ex, MemoryTools.SAVE_MEMORY,
            """{"text":"Daughter's school is in Gaibandha",""" +
                """"category":"family"}""",
        )
        assertTrue(saved.optBoolean("saved"))
        val read = exec(
            ex, MemoryTools.READ_MEMORY,
            """{"query":"school gaibandha","include_lessons":true}""",
        )
        assertEquals(1, read.optInt("count"))
        assertEquals(1, read.optInt("total_memories"))
        assertNotNull(read["lessons"])
        val lesson = exec(
            ex, MemoryTools.SAVE_LESSON,
            """{"text":"Verify CI log lines verbatim"}""",
        )
        assertTrue(lesson.optBoolean("saved"))
        val withLessons = exec(
            ex, MemoryTools.READ_MEMORY,
            """{"include_lessons":true}""",
        )
        assertEquals(
            1, withLessons["lessons"]!!.asArray()!!.items.size,
        )
    }

    @Test
    fun backupRestoreAndUncommittedBackupRefused() {
        val dir = tempDir()
        val s = store(dir)
        s.saveMemory("committed fact")
        // Primary deleted: committed .bak restores.
        assertTrue(File(dir, MemoryToolStore.FILE_NAME).delete())
        assertEquals(1, store(dir).memoryCount())
        // Uncommitted .bak (gen marker mismatch) never restores:
        // corrupt primary + tampered backup reads empty/quarantined.
        File(dir, MemoryToolStore.FILE_NAME)
            .writeText("{torn", Charsets.UTF_8)
        File(dir, MemoryToolStore.FILE_NAME + ".bak").writeText(
            "{\"version\":1,\"memories\":[{\"id\":\"m-x\"," +
                "\"text\":\"uncommitted\",\"createdAtMs\":1," +
                "\"updatedAtMs\":2}],\"lessons\":[],\"goals\":[]," +
                "\"reminders\":[]}",
            Charsets.UTF_8,
        )
        val recovered = store(dir)
        assertEquals(0, recovered.memoryCount())
        assertNotNull(recovered.recoveredCorruptFile)
    }

    @Test
    fun broadenedSecretShapesAreRefused() {
        val s = store(tempDir())
        val fake = "a1b2c3d4e5f6g7h8i9j0k1l2m3n4"
        for (secret in listOf(
            "github_pat_" + fake + "abcd",
            "glpat-" + fake,
            "AKIA" + "1234567890ABCDEF",
            "sk_live_" + fake,
            "gsk_" + fake + "abcd",
            "hf_" + fake + "abcd",
            "npm_" + fake + "abcd",
            "xapp-1-" + fake,
            "ya29." + fake,
            "Bearer " + fake,
            "postgres://user:s3cr3tpass@db.example.com/app",
            "password: hunter2x",
            "my password is hunter2x",
            "api_key=" + fake,
            "client_secret: " + fake,
        )) {
            try {
                s.saveMemory(secret)
                fail("secret-shaped memory must be refused: $secret")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("Refusing"))
            }
        }
        assertEquals(0, s.memoryCount())
        // Ordinary prose about secrets still saves.
        s.saveMemory("password is required for the shop wifi")
        s.saveMemory("API keys live in the Keys tab, never in chat")
        assertEquals(2, s.memoryCount())
    }

}
