package com.farid.websitebuilder.chat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.farid.websitebuilder.R
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.SecretShapes
import com.farid.websitebuilder.net.ToolDef
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Durable cross-chat memory / lessons / reminders / goals tools.
 *
 * Self-contained slice (wiring is a separate step): this file owns the
 * tool schemas ([MemoryTools.toolDefs]), the executor
 * ([MemoryToolExecutor.execute], same `(name, args) -> result text`
 * shape as the other engine handlers), the on-disk store
 * ([MemoryToolStore], plain JSON under `filesDir/memory-tools/`, so it
 * survives process death, app updates and reboots) and the reminder
 * delivery ([ReminderWorker] via WorkManager unique work — WorkManager
 * persists its own schedule across reboot, so no manifest receiver and
 * no exact-alarm permission are needed; Doze may still defer delivery
 * somewhat, which the tool description states honestly).
 *
 * This is the cross-chat store: it complements, and does not replace,
 * the per-chat memory notes in [ChatWorkspaceStore]. Every entry is
 * stamped with its owning account's uid hash ([ownerUidHash], hash
 * only, like the chat-notes marker) and every read/write/context/
 * reminder path is gated on the current owner: another account — and
 * signed-out, which gets nothing — never sees, counts, evicts or
 * fires the first account's rows. Legacy unowned rows (pre-stamp
 * store) are claimed by the first signed-in owner to touch the store
 * and hidden from everyone until then; they are never assigned to a
 * signed-out session. The wiring layer must still treat reads as
 * private data (like file reads) for exfiltration gating, and must
 * not advertise the tools to subagents.
 *
 * Safety: secret-shaped text (API keys, private keys) is refused at
 * save time AND dropped row-wise at load time (a hand-edited or
 * pre-fence store must not replay a credential into prompts) —
 * durable memory must never become a credential stash. Caps bound
 * every list per owner; a corrupt store file is quarantined (renamed
 * aside, never silently overwritten) and reported in read results.
 */

// ------------------------------------------------------------------ models

data class MemoryEntry(
    val id: String,
    val text: String,
    val category: String = "",
    val pinned: Boolean = false,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Owning account uid hash; "" only on a legacy unclaimed row. */
    val ownerUidHash: String = "",
)

data class LessonEntry(
    val id: String,
    val text: String,
    val context: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Owning account uid hash; "" only on a legacy unclaimed row. */
    val ownerUidHash: String = "",
)

enum class GoalStatus { ACTIVE, DONE, CANCELLED }

data class GoalEntry(
    val id: String,
    val title: String,
    val detail: String = "",
    val status: GoalStatus = GoalStatus.ACTIVE,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /** Owning account uid hash; "" only on a legacy unclaimed row. */
    val ownerUidHash: String = "",
)

enum class ReminderStatus { PENDING, FIRED, CANCELLED }

data class ReminderEntry(
    val id: String,
    val text: String,
    val title: String = "",
    val dueAtMs: Long,
    val status: ReminderStatus = ReminderStatus.PENDING,
    val createdAtMs: Long,
    val firedAtMs: Long = 0L,
    /** True only when the notification was actually handed to the OS. */
    val delivered: Boolean = false,
    /** Owning account uid hash; "" only on a legacy unclaimed row. */
    val ownerUidHash: String = "",
)

/** Result of a save that may have de-duplicated onto an existing row. */
data class SaveOutcome<T>(val entry: T, val deduped: Boolean)

// ------------------------------------------------------------------ store

/**
 * File-backed store. Cheap to construct; all instances share one lock
 * and the same file (same pattern as [ChatWorkspaceStore]). Every
 * mutation rewrites the whole document atomically (tmp + fsync +
 * rename); the caps keep that document small.
 */
class MemoryToolStore(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGen: (String) -> String = { prefix ->
        prefix + "-" + UUID.randomUUID().toString().take(8)
    },
    private val maxMemories: Int = MAX_MEMORIES,
    private val maxLessons: Int = MAX_LESSONS,
    private val maxGoals: Int = MAX_GOALS,
    private val maxPendingReminders: Int = MAX_PENDING_REMINDERS,
    /**
     * Signed-in account's owner uid hash, resolved per call (the
     * account can switch under a shared store). Null/blank/garbage =
     * signed out, which gets nothing — never "anyone". The default
     * fails closed; production wiring passes the Firebase-backed
     * resolver, tests pass a fake owner.
     */
    private val currentOwnerHash: () -> String? = { null },
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, DIR_NAME),
        currentOwnerHash = { ChatSync.currentOwnerHashOrNull() },
    )

    init {
        // A zero/negative cap made eviction remove the just-saved
        // row while save still reported success.
        require(maxMemories >= 1) { "maxMemories must be at least 1" }
        require(maxLessons >= 1) { "maxLessons must be at least 1" }
        require(maxGoals >= 1) { "maxGoals must be at least 1" }
        require(maxPendingReminders >= 1) {
            "maxPendingReminders must be at least 1"
        }
    }

    private val file: File get() = File(dir, FILE_NAME)

    /** Name of the quarantined corrupt file, if recovery happened. */
    @Volatile
    var recoveredCorruptFile: String? = null
        private set

    /**
     * Effective owner for one call: an explicit [explicit] hash wins
     * (a queued turn resumed after an account switch must act for
     * its own account, "" = that turn was signed out); null resolves
     * the currently signed-in account. Anything unusable reads as
     * signed out ("") so every gate below fails closed.
     */
    private fun resolveOwner(explicit: String?): String =
        (explicit ?: runCatching { currentOwnerHash() }.getOrNull())
            ?.trim()
            ?.takeIf { owner ->
                owner.isNotEmpty() && owner.length <= MAX_OWNER_CHARS &&
                    owner.none { it.isWhitespace() || it.isISOControl() }
            }
            ?: ""

    private fun requireOwner(explicit: String?): String =
        resolveOwner(explicit).ifBlank {
            throw IllegalStateException(
                "Memory tools need a signed-in account; nothing " +
                    "was saved or read while signed out.",
            )
        }

    /**
     * Load the full document for [owner] (LOCK held), claiming any
     * legacy unowned rows for that signed-in owner and persisting
     * the stamp so no later account can claim them instead. A
     * signed-out load claims nothing and leaves the file untouched:
     * unclaimed rows stay hidden until an owner signs in. Other
     * owners' rows ride along untouched so a write never drops them.
     */
    private fun loadForOwnerLocked(owner: String): Doc {
        val doc = loadLocked()
        if (owner.isBlank()) return doc
        var claimed = false
        doc.memories.replaceAll { row ->
            if (row.ownerUidHash.isBlank()) {
                claimed = true
                row.copy(ownerUidHash = owner)
            } else {
                row
            }
        }
        doc.lessons.replaceAll { row ->
            if (row.ownerUidHash.isBlank()) {
                claimed = true
                row.copy(ownerUidHash = owner)
            } else {
                row
            }
        }
        doc.goals.replaceAll { row ->
            if (row.ownerUidHash.isBlank()) {
                claimed = true
                row.copy(ownerUidHash = owner)
            } else {
                row
            }
        }
        doc.reminders.replaceAll { row ->
            if (row.ownerUidHash.isBlank()) {
                claimed = true
                row.copy(ownerUidHash = owner)
            } else {
                row
            }
        }
        if (claimed) {
            // Best-effort persist: the in-memory claim already gates
            // this call; a failed write re-claims on the next load.
            runCatching { writeLocked(doc) }
        }
        return doc
    }

    private data class Doc(
        val memories: MutableList<MemoryEntry> = mutableListOf(),
        val lessons: MutableList<LessonEntry> = mutableListOf(),
        val goals: MutableList<GoalEntry> = mutableListOf(),
        val reminders: MutableList<ReminderEntry> = mutableListOf(),
    )

    // ------------------------------------------------------------ memories

    fun saveMemory(
        text: String,
        category: String = "",
        pinned: Boolean = false,
        ownerUidHash: String? = null,
    ): SaveOutcome<MemoryEntry> {
        val owner = requireOwner(ownerUidHash)
        val clean = requireCleanText(text, MAX_MEMORY_CHARS, "memory")
        val cleanCategory = category.trim().take(MAX_CATEGORY_CHARS)
        // Category is replayed into the prompt context block too.
        if (cleanCategory.isNotBlank()) refuseSecrets(cleanCategory, "memory")
        return synchronized(LOCK) {
            val doc = loadForOwnerLocked(owner)
            val key = normalize(clean)
            val existing = doc.memories.firstOrNull {
                it.ownerUidHash == owner && normalize(it.text) == key
            }
            if (existing != null) {
                val updated = existing.copy(
                    category = cleanCategory.ifBlank { existing.category },
                    pinned = pinned || existing.pinned,
                    updatedAtMs = clock(),
                )
                doc.memories[doc.memories.indexOf(existing)] = updated
                writeLocked(doc)
                return@synchronized SaveOutcome(updated, deduped = true)
            }
            val now = clock()
            val entry = MemoryEntry(
                id = uniqueIdLocked("mem", doc.memories.map { it.id }.toSet()), text = clean,
                category = cleanCategory, pinned = pinned,
                createdAtMs = now, updatedAtMs = now,
                ownerUidHash = owner,
            )
            doc.memories += entry
            evictMemoriesLocked(doc, owner, protectId = entry.id)
            writeLocked(doc)
            SaveOutcome(entry, deduped = false)
        }
    }

    /**
     * Pinned first, then most recently updated. [query] matches when
     * every whitespace-separated token appears (case-insensitive) in
     * the text or category.
     */
    fun readMemories(
        query: String = "",
        category: String = "",
        limit: Int = DEFAULT_READ_LIMIT,
        ownerUidHash: String? = null,
    ): List<MemoryEntry> = synchronized(LOCK) {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return@synchronized emptyList()
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        loadForOwnerLocked(owner).memories
            .filter { it.ownerUidHash == owner }
            .filter {
                category.isBlank() ||
                    it.category.equals(category.trim(), ignoreCase = true)
            }
            .filter { entry ->
                val hay = (entry.text + " " + entry.category).lowercase()
                tokens.all { it in hay }
            }
            .sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(limit.coerceIn(1, MAX_READ_LIMIT))
    }

    fun memoryCount(ownerUidHash: String? = null): Int =
        synchronized(LOCK) {
            val owner = resolveOwner(ownerUidHash)
            if (owner.isBlank()) {
                0
            } else {
                loadForOwnerLocked(owner).memories
                    .count { it.ownerUidHash == owner }
            }
        }

    // ------------------------------------------------------------- lessons

    fun saveLesson(
        text: String,
        context: String = "",
        ownerUidHash: String? = null,
    ): SaveOutcome<LessonEntry> {
        val owner = requireOwner(ownerUidHash)
        val clean = requireCleanText(text, MAX_LESSON_CHARS, "lesson")
        val cleanContext = context.trim().take(MAX_CONTEXT_CHARS)
        if (cleanContext.isNotBlank()) refuseSecrets(cleanContext, "lesson")
        return synchronized(LOCK) {
            val doc = loadForOwnerLocked(owner)
            val key = normalize(clean)
            val existing = doc.lessons.firstOrNull {
                it.ownerUidHash == owner && normalize(it.text) == key
            }
            if (existing != null) {
                val updated = existing.copy(
                    context = cleanContext.ifBlank { existing.context },
                    updatedAtMs = clock(),
                )
                doc.lessons[doc.lessons.indexOf(existing)] = updated
                writeLocked(doc)
                return@synchronized SaveOutcome(updated, deduped = true)
            }
            val now = clock()
            val entry = LessonEntry(
                id = uniqueIdLocked("les", doc.lessons.map { it.id }.toSet()), text = clean, context = cleanContext,
                createdAtMs = now, updatedAtMs = now,
                ownerUidHash = owner,
            )
            doc.lessons += entry
            while (doc.lessons.count { it.ownerUidHash == owner } >
                maxLessons
            ) {
                // Never evict the just-saved lesson (clock-backwards
                // makes it the oldest; see evictMemoriesLocked), and
                // never another owner's lesson to make room.
                val victim = doc.lessons.indices
                    .filter {
                        doc.lessons[it].ownerUidHash == owner &&
                            doc.lessons[it].id != entry.id
                    }
                    .minByOrNull { doc.lessons[it].updatedAtMs }
                    ?: break
                doc.lessons.removeAt(victim)
            }
            writeLocked(doc)
            SaveOutcome(entry, deduped = false)
        }
    }

    fun readLessons(
        query: String = "",
        limit: Int = DEFAULT_READ_LIMIT,
        ownerUidHash: String? = null,
    ): List<LessonEntry> = synchronized(LOCK) {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return@synchronized emptyList()
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        loadForOwnerLocked(owner).lessons
            .filter { it.ownerUidHash == owner }
            .filter { entry ->
                val hay = (entry.text + " " + entry.context).lowercase()
                tokens.all { it in hay }
            }
            .sortedByDescending { it.updatedAtMs }
            .take(limit.coerceIn(1, MAX_READ_LIMIT))
    }

    // --------------------------------------------------------------- goals

    /**
     * Create a goal, or update one: by [id] when given, else by exact
     * (normalised) title match, else a new row.
     */
    fun saveGoal(
        title: String,
        detail: String = "",
        status: GoalStatus = GoalStatus.ACTIVE,
        id: String = "",
        ownerUidHash: String? = null,
    ): SaveOutcome<GoalEntry> {
        val owner = requireOwner(ownerUidHash)
        val cleanTitle = requireCleanText(title, MAX_GOAL_TITLE_CHARS, "goal")
        val cleanDetail = detail.trim().take(MAX_GOAL_DETAIL_CHARS)
        if (cleanDetail.isNotBlank()) refuseSecrets(cleanDetail, "goal")
        return synchronized(LOCK) {
            val doc = loadForOwnerLocked(owner)
            // Another owner's goal id reads as unknown, never as a
            // row this account may rename or close.
            val existing = when {
                id.isNotBlank() -> doc.goals.firstOrNull {
                    it.id == id && it.ownerUidHash == owner
                } ?: throw IllegalArgumentException(
                    "No goal with id '$id'. Use list_goals to see ids.",
                )
                else -> doc.goals.firstOrNull {
                    it.ownerUidHash == owner &&
                        normalize(it.title) == normalize(cleanTitle)
                }
            }
            if (existing != null) {
                val updated = existing.copy(
                    title = cleanTitle,
                    detail = cleanDetail.ifBlank { existing.detail },
                    status = status,
                    updatedAtMs = clock(),
                )
                doc.goals[doc.goals.indexOf(existing)] = updated
                writeLocked(doc)
                return@synchronized SaveOutcome(updated, deduped = true)
            }
            while (doc.goals.count { it.ownerUidHash == owner } >=
                maxGoals
            ) {
                // Make room from this owner's finished goals only;
                // never drop an active goal silently, and never
                // another owner's goal. Loop: a loaded over-cap doc
                // must come back within the cap, not stay over it.
                val finished = doc.goals
                    .filter {
                        it.ownerUidHash == owner &&
                            it.status != GoalStatus.ACTIVE
                    }
                    .minByOrNull { it.updatedAtMs }
                    ?: throw IllegalStateException(
                        "Goal list is full ($maxGoals active goals). " +
                            "Mark some done or cancelled first.",
                    )
                doc.goals.remove(finished)
            }
            val now = clock()
            val entry = GoalEntry(
                id = uniqueIdLocked("goal", doc.goals.map { it.id }.toSet()), title = cleanTitle,
                detail = cleanDetail, status = status,
                createdAtMs = now, updatedAtMs = now,
                ownerUidHash = owner,
            )
            doc.goals += entry
            writeLocked(doc)
            SaveOutcome(entry, deduped = false)
        }
    }

    /** Active first, then done, then cancelled; newest first inside. */
    fun listGoals(
        status: GoalStatus? = null,
        ownerUidHash: String? = null,
    ): List<GoalEntry> =
        synchronized(LOCK) {
            val owner = resolveOwner(ownerUidHash)
            if (owner.isBlank()) return@synchronized emptyList()
            loadForOwnerLocked(owner).goals
                .filter { it.ownerUidHash == owner }
                .filter { status == null || it.status == status }
                .sortedWith(
                    compareBy<GoalEntry> { it.status.ordinal }
                        .thenByDescending { it.updatedAtMs },
                )
        }

    // ----------------------------------------------------------- reminders

    fun addReminder(
        text: String,
        dueAtMs: Long,
        title: String = "",
        ownerUidHash: String? = null,
    ): ReminderEntry {
        val owner = requireOwner(ownerUidHash)
        val clean = requireCleanText(text, MAX_REMINDER_CHARS, "reminder")
        val cleanTitle = title.trim().take(MAX_REMINDER_TITLE_CHARS)
        if (cleanTitle.isNotBlank()) refuseSecrets(cleanTitle, "reminder")
        return synchronized(LOCK) {
            val doc = loadForOwnerLocked(owner)
            val pending = doc.reminders.count {
                it.ownerUidHash == owner &&
                    it.status == ReminderStatus.PENDING
            }
            if (pending >= maxPendingReminders) {
                throw IllegalStateException(
                    "Too many pending reminders ($maxPendingReminders). " +
                        "Cancel some first.",
                )
            }
            val entry = ReminderEntry(
                id = uniqueIdLocked("rem", doc.reminders.map { it.id }.toSet()), text = clean, title = cleanTitle,
                dueAtMs = dueAtMs, createdAtMs = clock(),
                ownerUidHash = owner,
            )
            doc.reminders += entry
            pruneRemindersLocked(doc, owner)
            writeLocked(doc)
            entry
        }
    }

    /**
     * One reminder by id, only for its owner: another account (or
     * signed-out) reads it as unknown, so the fire path can never
     * deliver or consume a reminder whose owner is not signed in.
     */
    fun reminder(
        id: String,
        ownerUidHash: String? = null,
    ): ReminderEntry? = synchronized(LOCK) {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return@synchronized null
        loadForOwnerLocked(owner).reminders.firstOrNull {
            it.id == id && it.ownerUidHash == owner
        }
    }

    fun listReminders(
        status: ReminderStatus? = ReminderStatus.PENDING,
        ownerUidHash: String? = null,
    ): List<ReminderEntry> = synchronized(LOCK) {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return@synchronized emptyList()
        loadForOwnerLocked(owner).reminders
            .filter { it.ownerUidHash == owner }
            .filter { status == null || it.status == status }
            .sortedBy { it.dueAtMs }
    }

    /** False when the id is unknown or the reminder already fired. */
    fun cancelReminder(
        id: String,
        ownerUidHash: String? = null,
    ): Boolean = synchronized(LOCK) {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return@synchronized false
        val doc = loadForOwnerLocked(owner)
        val idx = doc.reminders.indexOfFirst {
            it.id == id && it.ownerUidHash == owner
        }
        if (idx < 0 ||
            doc.reminders[idx].status != ReminderStatus.PENDING
        ) {
            return@synchronized false
        }
        doc.reminders[idx] = doc.reminders[idx].copy(
            status = ReminderStatus.CANCELLED,
        )
        writeLocked(doc)
        true
    }

    /** Idempotent: only a pending reminder transitions to fired. */
    fun markReminderFired(
        id: String,
        delivered: Boolean,
        ownerUidHash: String? = null,
    ): Boolean =
        synchronized(LOCK) {
            val owner = resolveOwner(ownerUidHash)
            if (owner.isBlank()) return@synchronized false
            val doc = loadForOwnerLocked(owner)
            val idx = doc.reminders.indexOfFirst {
                it.id == id && it.ownerUidHash == owner
            }
            if (idx < 0 ||
                doc.reminders[idx].status != ReminderStatus.PENDING
            ) {
                return@synchronized false
            }
            doc.reminders[idx] = doc.reminders[idx].copy(
                status = ReminderStatus.FIRED,
                firedAtMs = clock(),
                delivered = delivered,
            )
            writeLocked(doc)
            true
        }

    // ------------------------------------------------------- prompt context

    /**
     * Compact block for the system prompt: pinned + recent memories,
     * recent lessons, active goals. Empty string when nothing is
     * stored, so wiring can append it unconditionally.
     */
    fun contextBlock(
        maxChars: Int = MAX_CONTEXT_BLOCK_CHARS,
        ownerUidHash: String? = null,
    ): String =
        synchronized(LOCK) {
            val owner = resolveOwner(ownerUidHash)
            // Signed out gets no saved-memory block at all, and a
            // legacy store is not claimed by a signed-out read.
            if (owner.isBlank()) return@synchronized ""
            val loaded = loadForOwnerLocked(owner)
            val doc = Doc(
                memories = loaded.memories
                    .filter { it.ownerUidHash == owner }
                    .toMutableList(),
                lessons = loaded.lessons
                    .filter { it.ownerUidHash == owner }
                    .toMutableList(),
                goals = loaded.goals
                    .filter { it.ownerUidHash == owner }
                    .toMutableList(),
                reminders = mutableListOf(),
            )
            if (doc.memories.isEmpty() && doc.lessons.isEmpty() &&
                doc.goals.none { it.status == GoalStatus.ACTIVE }
            ) {
                return@synchronized ""
            }
            val sb = StringBuilder(
                "Saved memory (durable, across chats; " +
                    "read_memory / list_goals for more):\n",
            )
            val memories = doc.memories.sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            for (m in memories) {
                val line = "- " +
                    (if (m.category.isBlank()) "" else "[${m.category}] ") +
                    m.text + "\n"
                if (sb.length + line.length > maxChars) break
                sb.append(line)
            }
            val lessons = doc.lessons
                .sortedByDescending { it.updatedAtMs }
            if (lessons.isNotEmpty()) {
                val header = "Lessons learned:\n"
                if (sb.length + header.length <= maxChars) {
                    sb.append(header)
                    for (l in lessons) {
                        val line = "- ${l.text}\n"
                        if (sb.length + line.length > maxChars) break
                        sb.append(line)
                    }
                }
            }
            val goals = doc.goals
                .filter { it.status == GoalStatus.ACTIVE }
                .sortedByDescending { it.updatedAtMs }
            if (goals.isNotEmpty()) {
                val header = "Active goals:\n"
                if (sb.length + header.length <= maxChars) {
                    sb.append(header)
                    for (g in goals) {
                        val line = "- ${g.title}\n"
                        if (sb.length + line.length > maxChars) break
                        sb.append(line)
                    }
                }
            }
            // Header alone can exceed a small cap; the cap is a cap.
            sb.toString().trimEnd().take(maxChars.coerceAtLeast(0))
        }

    // ------------------------------------------------------------ sync seam

    /**
     * All syncable rows (memories/lessons/goals) for [ownerUidHash],
     * uncapped by the read limit. Reminders are deliberately NOT
     * syncable: pending/fired/delivered state is device-local
     * scheduling truth, and syncing it would double-fire on two
     * devices. Signed out exports nothing.
     *
     * Legacy gate: sync NEVER claims unowned legacy rows. A
     * background round at process start / sign-in must not stamp
     * pre-account rows for whichever account happens to sign in
     * first and upload them to that account's cloud; claiming
     * stays with the interactive paths (read/save/context), after
     * which the rows are stamped and sync normally.
     */
    fun exportForSync(ownerUidHash: String? = null): MemorySyncData =
        synchronized(LOCK) {
            val owner = resolveOwner(ownerUidHash)
            if (owner.isBlank()) {
                MemorySyncData()
            } else {
                exportForSyncLocked(owner)
            }
        }

    /** LOCK held; non-claiming (see [exportForSync] legacy gate). */
    private fun exportForSyncLocked(owner: String): MemorySyncData {
        val doc = loadLocked()
        return MemorySyncData(
            memories = doc.memories.filter { it.ownerUidHash == owner },
            lessons = doc.lessons.filter { it.ownerUidHash == owner },
            goals = doc.goals.filter { it.ownerUidHash == owner },
        )
    }

    /**
     * Atomically re-export this owner's CURRENT rows, run [merge]
     * on them, and import the result — all under the store LOCK.
     * This is the sync round's apply step: a memory saved while
     * the cloud fetch was in flight (or at any point before the
     * import) is in the re-export and therefore in the merge, so
     * the import can never replace it away; a save that lands
     * after this call simply applies on top and its mutation hook
     * schedules the next round. [merge] must be pure and bounded
     * (the codec merge is: capped rows, no I/O) — it runs with
     * tool saves briefly waiting on the same lock. Returns what
     * was actually stored.
     */
    fun mergeAndImportForSync(
        ownerUidHash: String? = null,
        merge: (MemorySyncData) -> MemorySyncData,
    ): MemorySyncData = synchronized(LOCK) {
        val owner = requireOwner(ownerUidHash)
        importMergedLocked(merge(exportForSyncLocked(owner)), owner)
    }

    /**
     * Replace ONLY [ownerUidHash]'s memories/lessons/goals with the
     * merged sync result, atomically. Other owners' rows, still-
     * unclaimed legacy rows and every reminder ride along
     * untouched. Defence in depth, independent
     * of the caller's merge: foreign/unstamped rows, secret-shaped
     * rows and blank rows are dropped, stamps are clamped to now
     * (a future stamp must not win every later merge), duplicate
     * ids keep the newest, and the per-owner caps re-apply.
     * Returns what was actually stored.
     */
    fun importMergedForSync(
        data: MemorySyncData,
        ownerUidHash: String? = null,
    ): MemorySyncData = synchronized(LOCK) {
        importMergedLocked(data, requireOwner(ownerUidHash))
    }

    /** LOCK held; non-claiming, like [exportForSyncLocked]. */
    private fun importMergedLocked(
        data: MemorySyncData,
        owner: String,
    ): MemorySyncData {
        val now = clock()
        fun secretFree(vararg fields: String): Boolean =
            fields.all { field ->
                field.isBlank() || runCatching {
                    refuseSecrets(field, "memory")
                }.isSuccess
            }
        fun stamp(ms: Long): Long = ms.coerceIn(0L, now)
        val memories = data.memories
            .filter { it.ownerUidHash == owner && it.id.isNotBlank() }
            .map {
                it.copy(
                    text = it.text.trim().take(MAX_MEMORY_CHARS),
                    category = it.category.trim().take(MAX_CATEGORY_CHARS),
                    createdAtMs = stamp(it.createdAtMs),
                    updatedAtMs = stamp(it.updatedAtMs),
                )
            }
            .filter {
                it.text.isNotBlank() &&
                    secretFree(it.id, it.text, it.category)
            }
            .groupBy { it.id }.values
            .map { rows -> rows.maxByOrNull { it.updatedAtMs }!! }
            .sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxMemories)
            .sortedBy { it.createdAtMs }
        val lessons = data.lessons
            .filter { it.ownerUidHash == owner && it.id.isNotBlank() }
            .map {
                it.copy(
                    text = it.text.trim().take(MAX_LESSON_CHARS),
                    context = it.context.trim().take(MAX_CONTEXT_CHARS),
                    createdAtMs = stamp(it.createdAtMs),
                    updatedAtMs = stamp(it.updatedAtMs),
                )
            }
            .filter {
                it.text.isNotBlank() &&
                    secretFree(it.id, it.text, it.context)
            }
            .groupBy { it.id }.values
            .map { rows -> rows.maxByOrNull { it.updatedAtMs }!! }
            .sortedByDescending { it.updatedAtMs }
            .take(maxLessons)
            .sortedBy { it.createdAtMs }
        val goals = data.goals
            .filter { it.ownerUidHash == owner && it.id.isNotBlank() }
            .map {
                it.copy(
                    title = it.title.trim().take(MAX_GOAL_TITLE_CHARS),
                    detail = it.detail.trim().take(MAX_GOAL_DETAIL_CHARS),
                    createdAtMs = stamp(it.createdAtMs),
                    updatedAtMs = stamp(it.updatedAtMs),
                )
            }
            .filter {
                it.title.isNotBlank() &&
                    secretFree(it.id, it.title, it.detail)
            }
            .groupBy { it.id }.values
            .map { rows -> rows.maxByOrNull { it.updatedAtMs }!! }
            .sortedWith(
                compareBy<GoalEntry> { it.status.ordinal }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxGoals)
        // Non-claiming load: other owners' rows AND still-unclaimed
        // legacy rows (blank stamp, != owner) ride along untouched
        // — sync must neither claim nor delete them.
        val doc = loadLocked()
        val merged = Doc(
            memories = (doc.memories.filter { it.ownerUidHash != owner } +
                memories).toMutableList(),
            lessons = (doc.lessons.filter { it.ownerUidHash != owner } +
                lessons).toMutableList(),
            goals = (doc.goals.filter { it.ownerUidHash != owner } +
                goals).toMutableList(),
            reminders = doc.reminders,
        )
        writeLocked(merged)
        return MemorySyncData(memories, lessons, goals)
    }

    /**
     * Ids are 8 hex chars of a UUID; at hundreds of rows a collision
     * is plausible and a duplicate id breaks cancel/update-by-id
     * (first match wins). Regenerate until unique within the list.
     */
    private fun uniqueIdLocked(prefix: String, taken: Set<String>): String {
        repeat(100) {
            val id = idGen(prefix)
            if (id.isNotBlank() && id !in taken) return id
        }
        return prefix + "-" + UUID.randomUUID().toString()
    }

    // ------------------------------------------------------------- storage

    private fun evictMemoriesLocked(
        doc: Doc,
        owner: String,
        protectId: String = "",
    ) {
        while (doc.memories.count { it.ownerUidHash == owner } >
            maxMemories
        ) {
            // Oldest non-pinned goes first; pinned only when all are.
            // The just-saved row is never the victim: with the clock
            // set backwards it is the "oldest" and save would report
            // success for a row that was never persisted. Another
            // owner's rows are never victims either.
            val candidates = doc.memories.indices
                .filter {
                    doc.memories[it].ownerUidHash == owner &&
                        doc.memories[it].id != protectId
                }
            val victim = candidates
                .filter { !doc.memories[it].pinned }
                .minByOrNull { doc.memories[it].updatedAtMs }
                ?: candidates.minByOrNull {
                    doc.memories[it].updatedAtMs
                }
                ?: return
            doc.memories.removeAt(victim)
        }
    }

    private fun pruneRemindersLocked(doc: Doc, owner: String) {
        // Keep this owner's history bounded: newest finished rows
        // only; another owner's history is not pruned by this save.
        val finished = doc.reminders
            .filter {
                it.ownerUidHash == owner &&
                    it.status != ReminderStatus.PENDING
            }
            .sortedByDescending { maxOf(it.firedAtMs, it.createdAtMs) }
        if (finished.size > MAX_REMINDER_HISTORY) {
            // Index-based: removeAll(set) also drops equal-valued
            // duplicates that were meant to be kept.
            val dropIds = finished.drop(MAX_REMINDER_HISTORY)
                .map { it.id }.toSet()
            var dropped = 0
            val excess = finished.size - MAX_REMINDER_HISTORY
            doc.reminders.removeAll {
                it.ownerUidHash == owner &&
                    it.status != ReminderStatus.PENDING &&
                    it.id in dropIds && dropped++ < excess
            }
        }
    }

    private fun loadLocked(): Doc {
        val f = file
        if (f.isFile && !Files.isSymbolicLink(f.toPath()) &&
            f.length() <= MAX_STORE_BYTES
        ) {
            val text = runCatching { f.readText(Charsets.UTF_8) }
                .getOrNull()
            val doc = text?.let { parseDoc(it) }
            if (doc != null) {
                // Sweep tmp writes older than the landed main file:
                // recovering one after a later corruption would
                // resurrect rows (e.g. a cancelled reminder) that
                // the landed writes already superseded.
                dir.listFiles()?.forEach { child ->
                    if (child.name.startsWith("$FILE_NAME.tmp-") &&
                        child.lastModified() <= f.lastModified()
                    ) {
                        runCatching { child.delete() }
                    }
                }
                return doc
            }
            // Unreadable/corrupt primary: a complete fsynced tmp
            // from a killed write is newer truth; failing that, the
            // committed .bak (slice J) restores the last landed
            // document instead of quarantining everything to empty.
            recoverTmpLocked()?.let { return it }
            restoreBackupLocked()?.let { return it }
            quarantineLocked(f)
            return Doc()
        }
        if (f.exists() || Files.isSymbolicLink(f.toPath())) {
            // Oversized, a directory, or a symlink (never followed):
            // never read unbounded/through a link into memory, and
            // never silently start empty over it.
            recoverTmpLocked()?.let { return it }
            restoreBackupLocked()?.let { return it }
            quarantineLocked(f)
            return Doc()
        }
        // Main file absent: crash between tmp fsync and rename, or
        // a deleted primary with a committed .bak still present.
        return recoverTmpLocked() ?: restoreBackupLocked() ?: Doc()
    }

    /**
     * Restore the committed `.bak` copy (slice J), mirroring the
     * other stores: backup is written before the primary and the
     * `.gen` hash marker last, so only a backup whose hash matches
     * the marker may restore — an uncommitted newer backup (kill
     * mid-write) never resurrects rows. No marker = legacy backup,
     * allowed once. The corrupt primary is quarantined first.
     */
    private fun restoreBackupLocked(): Doc? {
        val backup = File(dir, FILE_NAME + BACKUP_SUFFIX)
        if (!backup.isFile || Files.isSymbolicLink(backup.toPath()) ||
            backup.length() !in 1..MAX_STORE_BYTES
        ) {
            return null
        }
        val text = runCatching { backup.readText(Charsets.UTF_8) }
            .getOrNull() ?: return null
        val doc = parseDoc(text) ?: return null
        val gen = File(dir, FILE_NAME + GEN_SUFFIX)
        if (gen.exists() || Files.isSymbolicLink(gen.toPath())) {
            if (!gen.isFile || Files.isSymbolicLink(gen.toPath())) {
                return null
            }
            val committed = runCatching { gen.readText().trim() }
                .getOrNull() ?: return null
            if (committed != sha256Hex(text.toByteArray(Charsets.UTF_8))) {
                return null
            }
        }
        if (file.exists() || Files.isSymbolicLink(file.toPath())) {
            quarantineLocked(file)
        }
        runCatching {
            writeAtomicLocked(file, text.toByteArray(Charsets.UTF_8))
        }
        return doc
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Newest complete tmp write, promoted to the main file. */
    private fun recoverTmpLocked(): Doc? {
        val mainStamp = if (file.exists()) file.lastModified() else 0L
        val tmps = dir.listFiles()
            ?.filter {
                it.isFile && !Files.isSymbolicLink(it.toPath()) &&
                    it.name.startsWith("$FILE_NAME.tmp-") &&
                    it.length() in 1..MAX_STORE_BYTES &&
                    it.lastModified() >= mainStamp
            }
            ?.sortedByDescending { it.lastModified() }
            ?: return null
        for (tmp in tmps) {
            val text = runCatching { tmp.readText(Charsets.UTF_8) }
                .getOrNull() ?: continue
            val doc = parseDoc(text) ?: continue
            runCatching {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            return doc
        }
        return null
    }

    private fun parseDoc(text: String): Doc? {
        val root = Json.parseOrNull(text)?.asObject() ?: return null
        fun arr(key: String): List<JsonValue.Obj> =
            (root[key]?.asArray()?.items ?: emptyList())
                .mapNotNull { it.asObject() }
        // Loaded state is normalised to the same caps writes enforce:
        // a hand-edited/corrupt-but-parseable doc must not persist
        // unbounded lists, duplicate ids (cancel/update hit the
        // first match only) or future stamps that win every
        // eviction/ordering comparison forever. Caps apply PER
        // OWNER (one account's rows never crowd out another's),
        // with a hard multi-owner ceiling so a hand-edited doc with
        // thousands of fake owners still loads bounded.
        val now = clock()
        fun stamp(o: JsonValue.Obj, key: String): Long =
            o.optLong(key).coerceIn(0L, now)
        // Owner stamp: "" = legacy unclaimed row (hidden until a
        // signed-in owner claims it); a malformed stamp drops the
        // row — it could never match a real owner, and keeping it
        // would let it ride every rewrite forever.
        fun ownerOf(o: JsonValue.Obj): String? =
            o.optString("ownerUidHash").trim().takeIf { owner ->
                owner.length <= MAX_OWNER_CHARS &&
                    owner.none { it.isWhitespace() || it.isISOControl() }
            }
        // Secret fence on LOAD, not just save: a pre-fence or
        // hand-edited store must not replay a credential into the
        // prompt, a tool result or a notification. The row is
        // dropped (quarantined from every read); the next write
        // persists the cleaned document without it.
        fun secretFree(vararg fields: String): Boolean =
            fields.all { field ->
                field.isBlank() || runCatching {
                    refuseSecrets(field, "memory")
                }.isSuccess
            }
        val memories = arr("memories").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_MEMORY_CHARS)
            val category = o.optString("category")
                .take(MAX_CATEGORY_CHARS)
            val owner = ownerOf(o)
            if (id.isBlank() || t.isBlank() || owner == null ||
                !secretFree(id, t, category)
            ) {
                null
            } else {
                MemoryEntry(
                    id = id, text = t,
                    category = category,
                    pinned = o.optBoolean("pinned"),
                    createdAtMs = stamp(o, "createdAtMs"),
                    updatedAtMs = stamp(o, "updatedAtMs"),
                    ownerUidHash = owner,
                )
            }
        }.distinctBy { it.id }
            .groupBy { it.ownerUidHash }
            .values.flatMap { own ->
                own.sortedWith(
                    compareByDescending<MemoryEntry> { it.pinned }
                        .thenByDescending { it.updatedAtMs },
                ).take(maxMemories)
            }
            .sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxMemories * MAX_OWNERS_KEPT)
            .sortedBy { it.createdAtMs }
        val lessons = arr("lessons").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_LESSON_CHARS)
            val context = o.optString("context")
                .take(MAX_CONTEXT_CHARS)
            val owner = ownerOf(o)
            if (id.isBlank() || t.isBlank() || owner == null ||
                !secretFree(id, t, context)
            ) {
                null
            } else {
                LessonEntry(
                    id = id, text = t, context = context,
                    createdAtMs = stamp(o, "createdAtMs"),
                    updatedAtMs = stamp(o, "updatedAtMs"),
                    ownerUidHash = owner,
                )
            }
        }.distinctBy { it.id }
            .groupBy { it.ownerUidHash }
            .values.flatMap { own ->
                own.sortedByDescending { it.updatedAtMs }
                    .take(maxLessons)
            }
            .sortedByDescending { it.updatedAtMs }
            .take(maxLessons * MAX_OWNERS_KEPT)
            .sortedBy { it.createdAtMs }
        val goals = arr("goals").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("title").take(MAX_GOAL_TITLE_CHARS)
            val detail = o.optString("detail")
                .take(MAX_GOAL_DETAIL_CHARS)
            val owner = ownerOf(o)
            if (id.isBlank() || t.isBlank() || owner == null ||
                !secretFree(id, t, detail)
            ) {
                null
            } else {
                GoalEntry(
                    id = id, title = t,
                    detail = detail,
                    status = runCatching {
                        GoalStatus.valueOf(
                            o.optString("status").uppercase(),
                        )
                    }.getOrDefault(GoalStatus.ACTIVE),
                    createdAtMs = stamp(o, "createdAtMs"),
                    updatedAtMs = stamp(o, "updatedAtMs"),
                    ownerUidHash = owner,
                )
            }
        }.distinctBy { it.id }
            .groupBy { it.ownerUidHash }
            .values.flatMap { own ->
                own.sortedWith(
                    compareBy<GoalEntry> { it.status.ordinal }
                        .thenByDescending { it.updatedAtMs },
                ).take(maxGoals)
            }
            .sortedWith(
                compareBy<GoalEntry> { it.status.ordinal }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxGoals * MAX_OWNERS_KEPT)
        val reminders = arr("reminders").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_REMINDER_CHARS)
            val title = o.optString("title")
                .take(MAX_REMINDER_TITLE_CHARS)
            val owner = ownerOf(o)
            if (id.isBlank() || t.isBlank() || owner == null ||
                !secretFree(id, t, title)
            ) {
                null
            } else {
                ReminderEntry(
                    id = id, text = t,
                    title = title,
                    dueAtMs = o.optLong("dueAtMs").coerceAtLeast(0L),
                    status = runCatching {
                        ReminderStatus.valueOf(
                            o.optString("status").uppercase(),
                        )
                    }.getOrDefault(ReminderStatus.PENDING),
                    createdAtMs = stamp(o, "createdAtMs"),
                    firedAtMs = stamp(o, "firedAtMs"),
                    delivered = o.optBoolean("delivered"),
                    ownerUidHash = owner,
                )
            }
        }.distinctBy { it.id }
        // Pending reminders are never dropped by the load cap (they
        // are future user commitments); finished history is capped
        // per owner.
        val pending = reminders
            .filter { it.status == ReminderStatus.PENDING }
        val finished = reminders
            .filter { it.status != ReminderStatus.PENDING }
            .groupBy { it.ownerUidHash }
            .values.flatMap { own ->
                own.sortedByDescending {
                    maxOf(it.firedAtMs, it.createdAtMs)
                }.take(MAX_REMINDER_HISTORY)
            }
            .sortedByDescending { maxOf(it.firedAtMs, it.createdAtMs) }
            .take(MAX_REMINDER_HISTORY * MAX_OWNERS_KEPT)
        return Doc(
            memories = memories.toMutableList(),
            lessons = lessons.toMutableList(),
            goals = goals.toMutableList(),
            reminders = (pending + finished).toMutableList(),
        )
    }

    private fun quarantineLocked(f: File) {
        // Unique name: a same-millisecond second corruption must not
        // rename over (destroy) the first quarantined copy.
        val aside = File(
            dir,
            "$FILE_NAME.corrupt-${clock()}-${UUID.randomUUID()}",
        )
        if (runCatching { f.renameTo(aside) }.getOrDefault(false)) {
            recoveredCorruptFile = aside.name
        }
        // Bounded: quarantined docs hold private memory text.
        dir.listFiles()
            ?.filter { it.name.startsWith("$FILE_NAME.corrupt-") }
            ?.sortedBy { it.lastModified() }
            ?.dropLast(MAX_QUARANTINE_FILES)
            ?.forEach { runCatching { it.delete() } }
    }

    private fun writeLocked(doc: Doc) {
        dir.mkdirs()
        val payload = Json.stringify(
            linkedMapOf<String, Any?>(
                "version" to 2,
                "memories" to doc.memories.map { m ->
                    linkedMapOf<String, Any?>(
                        "id" to m.id, "text" to m.text,
                        "category" to m.category, "pinned" to m.pinned,
                        "createdAtMs" to m.createdAtMs,
                        "updatedAtMs" to m.updatedAtMs,
                        "ownerUidHash" to m.ownerUidHash,
                    )
                },
                "lessons" to doc.lessons.map { l ->
                    linkedMapOf<String, Any?>(
                        "id" to l.id, "text" to l.text,
                        "context" to l.context,
                        "createdAtMs" to l.createdAtMs,
                        "updatedAtMs" to l.updatedAtMs,
                        "ownerUidHash" to l.ownerUidHash,
                    )
                },
                "goals" to doc.goals.map { g ->
                    linkedMapOf<String, Any?>(
                        "id" to g.id, "title" to g.title,
                        "detail" to g.detail,
                        "status" to g.status.name.lowercase(),
                        "createdAtMs" to g.createdAtMs,
                        "updatedAtMs" to g.updatedAtMs,
                        "ownerUidHash" to g.ownerUidHash,
                    )
                },
                "reminders" to doc.reminders.map { r ->
                    linkedMapOf<String, Any?>(
                        "id" to r.id, "text" to r.text,
                        "title" to r.title, "dueAtMs" to r.dueAtMs,
                        "status" to r.status.name.lowercase(),
                        "createdAtMs" to r.createdAtMs,
                        "firedAtMs" to r.firedAtMs,
                        "delivered" to r.delivered,
                        "ownerUidHash" to r.ownerUidHash,
                    )
                },
            ),
        )
        // Backup, primary, .gen commit marker LAST (slice J,
        // same discipline as the other stores): a corrupt primary
        // restores the committed .bak instead of starting empty,
        // and an uncommitted backup generation never restores.
        // Every temp is CREATE_NEW + NOFOLLOW (slice J): a planted
        // symlink at the temp path is never written through.
        val bytes = payload.toByteArray(Charsets.UTF_8)
        writeAtomicLocked(File(dir, FILE_NAME + BACKUP_SUFFIX), bytes)
        writeAtomicLocked(file, bytes)
        writeAtomicLocked(
            File(dir, FILE_NAME + GEN_SUFFIX),
            sha256Hex(bytes).toByteArray(Charsets.UTF_8),
        )
    }

    private fun writeAtomicLocked(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val prefix = if (target.name == FILE_NAME) {
            "$FILE_NAME.tmp-"
        } else {
            ".${target.name}.tmp-"
        }
        val temp = createTempFileNoFollow(dir, prefix)
        val tmp = temp.file
        try {
            temp.writeBytes(bytes)
            temp.close()
            if (!tmp.renameTo(target)) {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            runCatching {
                java.nio.channels.FileChannel.open(
                    dir.toPath(),
                    java.nio.file.StandardOpenOption.READ,
                ).use { it.force(true) }
            }
        } catch (e: Exception) {
            temp.close()
            tmp.delete()
            throw e
        }
    }

    companion object {
        const val DIR_NAME = "memory-tools"
        const val FILE_NAME = "store.json"
        const val MAX_MEMORIES = 500
        const val MAX_LESSONS = 500
        const val MAX_GOALS = 200
        const val MAX_PENDING_REMINDERS = 100
        const val MAX_REMINDER_HISTORY = 100
        const val MAX_MEMORY_CHARS = 2_000
        const val MAX_LESSON_CHARS = 2_000
        const val MAX_CATEGORY_CHARS = 60
        const val MAX_CONTEXT_CHARS = 500
        const val MAX_GOAL_TITLE_CHARS = 200
        const val MAX_GOAL_DETAIL_CHARS = 1_000
        const val MAX_REMINDER_CHARS = 500
        const val MAX_REMINDER_TITLE_CHARS = 80
        const val DEFAULT_READ_LIMIT = 20
        const val MAX_READ_LIMIT = 50
        const val MAX_CONTEXT_BLOCK_CHARS = 4_000
        private const val MAX_ID_CHARS = 500
        private const val MAX_OWNER_CHARS = 128

        /** Multi-owner load ceiling multiplier (see parseDoc). */
        private const val MAX_OWNERS_KEPT = 16
        private const val MAX_QUARANTINE_FILES = 3
        private const val BACKUP_SUFFIX = ".bak"
        private const val GEN_SUFFIX = ".gen"

        /** Hard read cap; capped lists keep a legit doc far below. */
        private const val MAX_STORE_BYTES = 8L * 1024 * 1024

        private val LOCK = Any()

        internal fun normalize(text: String): String =
            text.trim().replace(Regex("\\s+"), " ").lowercase()

        internal fun requireCleanText(
            text: String,
            maxChars: Int,
            what: String,
        ): String {
            val clean = text.trim()
            require(clean.isNotBlank()) { "$what text must not be blank." }
            require(clean.length <= maxChars) {
                "$what text is ${clean.length} chars (max $maxChars)."
            }
            refuseSecrets(clean, what)
            return clean
        }

        // Slice J: broadened to the provider shapes the rest of
        // the app already fences (AgentToolPolicy/GitHubFence) —
        // durable memory is replayed into prompts, so any of these
        // landing here is a credential stash. No word-boundary
        // anchors, matching SecretShapes: a key glued to a
        // preceding word character ("xsk-…") or a trailing one
        // must still match — a missed key is worse than refusing a
        // lookalike identifier. Assignment-shaped
        // secrets (`password: …`, `api_key=…`) are judged by value
        // below so ordinary prose about passwords still saves.
        private val SECRET_PATTERNS = listOf(
            Regex(
                "-----BEGIN [A-Z ]*PRIVATE KEY(?: BLOCK)?-----",
                RegexOption.IGNORE_CASE,
            ),
            Regex("sk-[A-Za-z0-9_-]{20,}"),
            Regex("AIza[A-Za-z0-9_-]{20,}"),
            Regex("gh[pousr]_[A-Za-z0-9]{20,}"),
            Regex("github_pat_[A-Za-z0-9_]{20,}"),
            Regex("glpat-[A-Za-z0-9_-]{16,}"),
            Regex("xox[baprs]-[A-Za-z0-9-]{10,}"),
            Regex("xapp-[A-Za-z0-9-]{10,}"),
            Regex("hooks\\.slack\\.com/services/[A-Za-z0-9/]+"),
            Regex("discord(?:app)?\\.com/api/webhooks/\\d+/[A-Za-z0-9_-]+"),
            Regex("(?:AKIA|ASIA)[0-9A-Z]{16}"),
            Regex("[sr]k_(?:live|test)_[A-Za-z0-9]{16,}"),
            Regex("whsec_[A-Za-z0-9]{16,}"),
            Regex("SG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}"),
            Regex("npm_[A-Za-z0-9]{20,}"),
            Regex("pypi-[A-Za-z0-9_-]{20,}"),
            Regex("dckr_pat_[A-Za-z0-9_-]{16,}"),
            Regex("hf_[A-Za-z0-9]{20,}"),
            Regex("gsk_[A-Za-z0-9]{20,}"),
            Regex("xai-[A-Za-z0-9]{20,}"),
            Regex("nvapi-[A-Za-z0-9_-]{20,}"),
            Regex("pplx-[A-Za-z0-9]{20,}"),
            Regex("r8_[A-Za-z0-9]{20,}"),
            Regex("sbp_[A-Za-z0-9_-]{16,}"),
            Regex("rnd_[A-Za-z0-9_-]{16,}"),
            Regex("csk-[A-Za-z0-9_-]{16,}"),
            Regex("dop_v1_[A-Za-z0-9]{32,}"),
            Regex("shpat_[A-Za-z0-9]{16,}"),
            Regex("lin_api_[A-Za-z0-9]{16,}"),
            Regex("sq0(?:atp|csp)-[A-Za-z0-9_-]{16,}"),
            Regex("ya29\\.[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]+)*"),
            Regex("\\d{8,10}:AA[A-Za-z0-9_-]{30,}"),
            Regex(
                "eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}" +
                    "\\.[A-Za-z0-9_-]{10,}",
            ),
            Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]{16,}"),
            Regex(
                "(?i)Authorization\\s*:\\s*(?:Basic|Token|Digest|" +
                    "OAuth|ApiKey|API-Key)\\s+[A-Za-z0-9._~+/=-]{8,}",
            ),
            Regex("(?i)AccountKey\\s*=\\s*[A-Za-z0-9+/=]{20,}"),
            // Credentialled URL with a real password part.
            Regex(
                "[a-z][a-z0-9+.-]*://[^\\s/'\"<>@]+:" +
                    "[^\\s/'\"<>@]{4,}@[^\\s/'\"<>]+",
                RegexOption.IGNORE_CASE,
            ),
            // Gemini AQ.… + Jina jina_… (shared source,
            // SecretShapes): durable memory must refuse both.
        ) + SecretShapes.ALL

        private val SECRET_ASSIGNMENT = Regex(
            "(?i)(?:api[_\\s-]?key|access[_\\s-]?token|" +
                "refresh[_\\s-]?token|auth[_\\s-]?token|" +
                "client[_\\s-]?secret|secret[_\\s-]?key|" +
                "private[_\\s-]?key|password|passwd|passphrase|" +
                "credentials?)\\s*(?:is|:|=)\\s*" +
                "(?:[\"']([^\"']{4,})[\"']|([^\\s,;]{4,}))",
        )

        private val SECRET_VALUE_STOPLIST = setOf(
            "required", "optional", "true", "false", "null", "none",
            "empty", "missing", "redacted", "example", "placeholder",
            "changeme", "changed", "reset", "forgotten", "protected",
            "encrypted", "stored", "saved", "needed", "unknown",
            "your-password", "your_password", "your-api-key",
            "your_api_key", "xxxx", "********",
        )

        internal fun refuseSecrets(text: String, what: String) {
            val assignmentSecret = SECRET_ASSIGNMENT
                .findAll(text).any { match ->
                    val value = (match.groupValues[1]
                        .ifBlank { match.groupValues[2] })
                        .trim().trim('.', ')', ']', '}')
                    val lower = value.lowercase()
                    lower !in SECRET_VALUE_STOPLIST &&
                        !lower.startsWith("your-") &&
                        !lower.startsWith("your_") &&
                        !lower.startsWith("<") &&
                        !lower.startsWith("\${") &&
                        !lower.contains("example") &&
                        !lower.contains("placeholder")
                }
            require(
                !assignmentSecret &&
                    SECRET_PATTERNS.none { it.containsMatchIn(text) },
            ) {
                "Refusing to save a $what that looks like it contains " +
                    "an API key or private key. Secrets belong in the " +
                    "Keys tab / secure storage, never in memory."
            }
        }
    }
}

// ------------------------------------------------------------- scheduling

/**
 * Port for reminder delivery. The store is the source of truth; the
 * scheduler only needs to wake up at [ReminderEntry.dueAtMs] and let
 * [ReminderWorker] re-read the row (so cancel/reschedule races resolve
 * against stored state, never against a stale intent extra).
 */
interface ReminderScheduler {
    /** Throws with a showable message when scheduling is impossible. */
    fun schedule(reminder: ReminderEntry)
    fun cancel(reminderId: String)
}

/**
 * WorkManager-backed scheduler: unique work per reminder id, initial
 * delay until due. WorkManager persists the request, so delivery
 * survives process death and reboot with no manifest receiver and no
 * exact-alarm permission. Trade-off, stated in the tool description:
 * Doze / app-standby may defer the notification past the due time.
 */
class WorkManagerReminderScheduler(context: Context) : ReminderScheduler {
    private val appContext = context.applicationContext

    override fun schedule(reminder: ReminderEntry) {
        val delayMs = (reminder.dueAtMs - System.currentTimeMillis())
            .coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(
                Data.Builder()
                    .putString(ReminderWorker.KEY_REMINDER_ID, reminder.id)
                    .build(),
            )
            .addTag(TAG)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            uniqueName(reminder.id), ExistingWorkPolicy.REPLACE, request,
        )
    }

    override fun cancel(reminderId: String) {
        runCatching {
            WorkManager.getInstance(appContext)
                .cancelUniqueWork(uniqueName(reminderId))
        }
    }

    companion object {
        const val TAG = "memory-reminders"
        fun uniqueName(reminderId: String): String =
            "memory-reminder-$reminderId"
    }
}

/** What a fired wake-up should do, decided from stored state alone. */
enum class ReminderFireDecision { DELIVER, SKIP, RESCHEDULE }

internal fun reminderFireDecision(
    reminder: ReminderEntry?,
    nowMs: Long,
): ReminderFireDecision = when {
    reminder == null -> ReminderFireDecision.SKIP
    reminder.status != ReminderStatus.PENDING ->
        ReminderFireDecision.SKIP
    // Woke early (clock moved / stale request): re-arm for the real
    // due time instead of delivering early. 60s slack absorbs
    // WorkManager jitter around the due instant.
    reminder.dueAtMs > nowMs + 60_000L -> ReminderFireDecision.RESCHEDULE
    else -> ReminderFireDecision.DELIVER
}

/**
 * Delivers one reminder as a local notification. Reads the row fresh
 * from the store, so a cancelled/fired reminder never notifies even
 * if its work request was already running.
 */
class ReminderWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_REMINDER_ID)
            ?.takeIf { it.isNotBlank() } ?: return Result.success()
        val store = MemoryToolStore(applicationContext)
        // Owner-gated fire: the reminder delivers only while its
        // owning account is the signed-in one. Signed out or a
        // different account reads it as unknown and skips WITHOUT
        // consuming it — it stays pending for its owner (re-armed
        // by reschedulePending on a later signed-in start).
        val owner = ChatSync.currentOwnerHashOrNull() ?: ""
        val reminder = store.reminder(id, ownerUidHash = owner)
        return when (
            reminderFireDecision(reminder, System.currentTimeMillis())
        ) {
            ReminderFireDecision.SKIP -> Result.success()
            ReminderFireDecision.RESCHEDULE -> {
                runCatching {
                    WorkManagerReminderScheduler(applicationContext)
                        .schedule(reminder!!)
                }
                Result.success()
            }
            ReminderFireDecision.DELIVER -> {
                val delivered = runCatching {
                    postReminderNotification(applicationContext, reminder!!)
                }.getOrDefault(false)
                // Mark fired either way: re-delivering a reminder the
                // OS refused (permission off) on every retry would
                // spam; `delivered` records the truth for list output.
                store.markReminderFired(id, delivered, owner)
                Result.success()
            }
        }
    }

    companion object {
        const val KEY_REMINDER_ID = "reminder_id"
        const val CHANNEL_REMINDERS = "reminders"

        /**
         * Post the notification; false when permission/channel state
         * means the OS would silently drop it. Lock-screen public
         * version stays generic (reminder text can be private).
         */
        internal fun postReminderNotification(
            context: Context,
            reminder: ReminderEntry,
        ): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val manager = NotificationManagerCompat.from(context)
            if (!manager.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(
                    NotificationManager::class.java,
                ) ?: return false
                if (nm.getNotificationChannel(CHANNEL_REMINDERS) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_REMINDERS, "Reminders",
                            NotificationManager.IMPORTANCE_HIGH,
                        ).apply {
                            description =
                                "Reminders you asked the assistant to set"
                        },
                    )
                }
                val channel = nm.getNotificationChannel(CHANNEL_REMINDERS)
                if (channel == null ||
                    channel.importance == NotificationManager.IMPORTANCE_NONE
                ) {
                    return false
                }
            }
            val launch = context.packageManager
                .getLaunchIntentForPackage(context.packageName)
                ?: Intent(Intent.ACTION_MAIN)
                    .setPackage(context.packageName)
            launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            val contentIntent = PendingIntent.getActivity(
                context, notificationId(reminder.id), launch,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE,
            )
            val title = reminder.title.ifBlank { "Reminder" }
            val publicVersion = NotificationCompat.Builder(
                context, CHANNEL_REMINDERS,
            )
                .setSmallIcon(R.drawable.ic_stat_notification)
                .setContentTitle("Reminder")
                .setContentText("You have a reminder.")
                .build()
            val notification = NotificationCompat.Builder(
                context, CHANNEL_REMINDERS,
            )
                .setSmallIcon(R.drawable.ic_stat_notification)
                .setContentTitle(title)
                .setContentText(reminder.text)
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(reminder.text),
                )
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
            return try {
                manager.notify(notificationId(reminder.id), notification)
                true
            } catch (_: SecurityException) {
                false
            }
        }

        /** Own id range, clear of bg/Notifications ids (< ~2.5M). */
        internal fun notificationId(reminderId: String): Int =
            3_000_000 + (reminderId.hashCode() and 0xFFFFF)
    }
}

// ---------------------------------------------------------------- executor

/**
 * Executes the memory tools. [execute] returns JSON result text for
 * the model and throws [IllegalArgumentException] with a showable
 * message on bad input, matching the other engine handlers.
 */
class MemoryToolExecutor(
    private val store: MemoryToolStore,
    private val scheduler: ReminderScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Signed-in account's owner uid hash, resolved per call.
     * Null/blank = signed out: dispatch refuses and the context
     * block is empty. Default fails closed; production wiring
     * passes the Firebase-backed resolver.
     */
    private val currentOwnerHash: () -> String? = { null },
    /**
     * Fired after a successful syncable mutation (memory/lesson/
     * goal save) so wiring can debounce a cloud sync. Local save
     * already landed; a throwing hook never fails the tool.
     * Reminders do not fire it — they are device-local.
     */
    private val onSyncableMutation: () -> Unit = {},
) {
    /**
     * Effective owner: explicit [explicit] wins ("" = the turn was
     * signed out), null resolves the signed-in account.
     */
    private fun resolveOwner(explicit: String?): String =
        (explicit ?: runCatching { currentOwnerHash() }.getOrNull())
            ?.trim().orEmpty()

    /**
     * Compact saved-memory block for the system prompt ("" = none,
     * and always "" signed out / for another account's rows).
     */
    fun contextBlock(ownerUidHash: String? = null): String {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return ""
        return runCatching {
            store.contextBlock(ownerUidHash = owner)
        }.getOrDefault("")
    }

    suspend fun execute(
        toolName: String,
        args: JsonValue.Obj,
        ownerUidHash: String? = null,
    ): String {
        // Dispatch gate, same rule as the chat-notes context: the
        // tools act only for the signed-in owner (or the explicit
        // turn owner); signed out gets a refusal, never data.
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) {
            throw IllegalArgumentException(
                "Memory tools need a signed-in account; signed-out " +
                    "sessions cannot read or save memory, goals or " +
                    "reminders.",
            )
        }
        val result = when (toolName) {
            MemoryTools.SAVE_MEMORY -> saveMemory(args, owner)
            MemoryTools.READ_MEMORY -> readMemory(args, owner)
            MemoryTools.SAVE_LESSON -> saveLesson(args, owner)
            MemoryTools.REMIND -> remind(args, owner)
            MemoryTools.LIST_REMINDERS -> listReminders(args, owner)
            MemoryTools.CANCEL_REMINDER ->
                cancelReminder(args, owner)
            MemoryTools.SAVE_GOAL -> saveGoal(args, owner)
            MemoryTools.LIST_GOALS -> listGoals(args, owner)
            else -> throw IllegalArgumentException(
                "Unknown memory tool: $toolName",
            )
        }
        if (toolName == MemoryTools.SAVE_MEMORY ||
            toolName == MemoryTools.SAVE_LESSON ||
            toolName == MemoryTools.SAVE_GOAL
        ) {
            runCatching { onSyncableMutation() }
        }
        return result
    }

    /**
     * Re-arm every pending reminder (call once at wiring/app start).
     * Overdue rows schedule with zero delay so a reminder missed
     * while the app was uninstalled-from-WorkManager / force-stopped
     * still arrives instead of rotting as pending forever.
     * Returns how many were (re)scheduled.
     */
    fun reschedulePending(ownerUidHash: String? = null): Int {
        val owner = resolveOwner(ownerUidHash)
        if (owner.isBlank()) return 0
        var count = 0
        for (reminder in store.listReminders(ownerUidHash = owner)) {
            if (runCatching { scheduler.schedule(reminder) }.isSuccess) {
                count++
            }
        }
        return count
    }

    private fun saveMemory(args: JsonValue.Obj, owner: String): String {
        val outcome = store.saveMemory(
            text = args.requireString("text"),
            category = args.optionalString("category"),
            pinned = args.optionalBoolean("pinned"),
            ownerUidHash = owner,
        )
        return result(
            "saved" to true,
            "deduped" to outcome.deduped,
            "memory" to memoryJson(outcome.entry),
        )
    }

    private fun readMemory(args: JsonValue.Obj, owner: String): String {
        val limit = args.optionalInt(
            "limit", MemoryToolStore.DEFAULT_READ_LIMIT,
        )
        val memories = store.readMemories(
            query = args.optionalString("query"),
            category = args.optionalString("category"),
            limit = limit,
            ownerUidHash = owner,
        )
        val pairs = mutableListOf<Pair<String, Any?>>(
            "count" to memories.size,
            "total_memories" to store.memoryCount(owner),
            "memories" to memories.map { memoryJson(it) },
        )
        if (args.optionalBoolean("include_lessons")) {
            val lessons = store.readLessons(
                query = args.optionalString("query"), limit = limit,
                ownerUidHash = owner,
            )
            pairs += "lessons" to lessons.map { lessonJson(it) }
        }
        store.recoveredCorruptFile?.let {
            pairs += "warning" to
                "A corrupt memory file was quarantined as $it; " +
                "older entries may be missing."
        }
        return result(*pairs.toTypedArray())
    }

    private fun saveLesson(args: JsonValue.Obj, owner: String): String {
        val outcome = store.saveLesson(
            text = args.requireString("text"),
            context = args.optionalString("context"),
            ownerUidHash = owner,
        )
        return result(
            "saved" to true,
            "deduped" to outcome.deduped,
            "lesson" to lessonJson(outcome.entry),
        )
    }

    private fun remind(args: JsonValue.Obj, owner: String): String {
        val now = clock()
        val atMs = args.optionalLongOrNull("at_epoch_ms")
        val delayMinutes = args.optionalDoubleOrNull("delay_minutes")
        require((atMs == null) != (delayMinutes == null)) {
            "remind needs exactly one of at_epoch_ms or delay_minutes. " +
                "Current time is $now epoch ms " +
                "(${Instant.ofEpochMilli(now)})."
        }
        val dueAtMs = atMs ?: (now + (delayMinutes!! * 60_000.0).toLong())
        // Range-check BEFORE formatting an Instant: an extreme
        // at_epoch_ms (Long.MAX_VALUE) overflowed dueAtMs - now,
        // passed the horizon check, was persisted + scheduled, and
        // only then threw formatting the result.
        require(dueAtMs > now && dueAtMs - now <= MAX_REMINDER_HORIZON_MS) {
            "Reminder time must be in the future and at most 366 " +
                "days ahead. Current time is $now epoch ms " +
                "(${Instant.ofEpochMilli(now)})."
        }
        val entry = store.addReminder(
            text = args.requireString("text"),
            dueAtMs = dueAtMs,
            title = args.optionalString("title"),
            ownerUidHash = owner,
        )
        // Stored first, then scheduled: if scheduling fails the row
        // stays pending and reschedulePending() re-arms it later;
        // report that honestly instead of claiming success.
        val scheduled = runCatching { scheduler.schedule(entry) }
        return result(
            "reminder" to reminderJson(entry),
            "scheduled" to scheduled.isSuccess,
            "note" to if (scheduled.isSuccess) {
                "Local notification scheduled for " +
                    "${Instant.ofEpochMilli(dueAtMs)} (device time " +
                    "zone applies; Doze may delay it slightly)."
            } else {
                "Saved, but scheduling failed " +
                    "(${scheduled.exceptionOrNull()?.message}); it " +
                    "will be re-armed on next app start."
            },
        )
    }

    private fun listReminders(args: JsonValue.Obj, owner: String): String {
        val statusArg = args.optionalString("status")
            .ifBlank { "pending" }.lowercase()
        val status = when (statusArg) {
            "pending" -> ReminderStatus.PENDING
            "fired" -> ReminderStatus.FIRED
            "cancelled" -> ReminderStatus.CANCELLED
            "all" -> null
            else -> throw IllegalArgumentException(
                "status must be pending, fired, cancelled or all.",
            )
        }
        val reminders = store.listReminders(status, owner)
        return result(
            "count" to reminders.size,
            "now_epoch_ms" to clock(),
            "reminders" to reminders.map { reminderJson(it) },
        )
    }

    private fun cancelReminder(args: JsonValue.Obj, owner: String): String {
        val id = args.requireString("id")
        val cancelled = store.cancelReminder(id, owner)
        if (cancelled) scheduler.cancel(id)
        return result(
            "id" to id,
            "cancelled" to cancelled,
            "note" to if (cancelled) {
                "Reminder cancelled."
            } else {
                "No pending reminder with that id " +
                    "(unknown, already fired, or already cancelled)."
            },
        )
    }

    private fun saveGoal(args: JsonValue.Obj, owner: String): String {
        val statusArg = args.optionalString("status")
            .ifBlank { "active" }.lowercase()
        val status = when (statusArg) {
            "active" -> GoalStatus.ACTIVE
            "done" -> GoalStatus.DONE
            "cancelled" -> GoalStatus.CANCELLED
            else -> throw IllegalArgumentException(
                "status must be active, done or cancelled.",
            )
        }
        val outcome = store.saveGoal(
            title = args.requireString("title"),
            detail = args.optionalString("detail"),
            status = status,
            id = args.optionalString("id"),
            ownerUidHash = owner,
        )
        return result(
            "saved" to true,
            "updated_existing" to outcome.deduped,
            "goal" to goalJson(outcome.entry),
        )
    }

    private fun listGoals(args: JsonValue.Obj, owner: String): String {
        val statusArg = args.optionalString("status")
            .ifBlank { "all" }.lowercase()
        val status = when (statusArg) {
            "active" -> GoalStatus.ACTIVE
            "done" -> GoalStatus.DONE
            "cancelled" -> GoalStatus.CANCELLED
            "all" -> null
            else -> throw IllegalArgumentException(
                "status must be active, done, cancelled or all.",
            )
        }
        val goals = store.listGoals(status, owner)
        val all = store.listGoals(null, owner)
        return result(
            "count" to goals.size,
            "active_count" to all.count { it.status == GoalStatus.ACTIVE },
            "done_count" to all.count { it.status == GoalStatus.DONE },
            "goals" to goals.map { goalJson(it) },
        )
    }

    // ------------------------------------------------------------ helpers

    private fun safeInstant(ms: Long): String =
        runCatching { Instant.ofEpochMilli(ms).toString() }
            .getOrDefault("")

    private fun result(vararg pairs: Pair<String, Any?>): String =
        Json.stringify(linkedMapOf(*pairs))

    private fun memoryJson(m: MemoryEntry): Map<String, Any?> =
        linkedMapOf(
            "id" to m.id, "text" to m.text, "category" to m.category,
            "pinned" to m.pinned,
            "updated_at" to safeInstant(m.updatedAtMs),
        )

    private fun lessonJson(l: LessonEntry): Map<String, Any?> =
        linkedMapOf(
            "id" to l.id, "text" to l.text, "context" to l.context,
            "updated_at" to safeInstant(l.updatedAtMs),
        )

    private fun goalJson(g: GoalEntry): Map<String, Any?> =
        linkedMapOf(
            "id" to g.id, "title" to g.title, "detail" to g.detail,
            "status" to g.status.name.lowercase(),
            "updated_at" to safeInstant(g.updatedAtMs),
        )

    private fun reminderJson(r: ReminderEntry): Map<String, Any?> =
        linkedMapOf(
            "id" to r.id, "text" to r.text, "title" to r.title,
            "due_at_epoch_ms" to r.dueAtMs,
            // A loaded extreme due stamp must not throw listing.
            "due_at" to runCatching {
                Instant.ofEpochMilli(r.dueAtMs).toString()
            }.getOrDefault(""),
            "status" to r.status.name.lowercase(),
            "delivered" to r.delivered,
        )

    companion object {
        const val MAX_REMINDER_HORIZON_MS: Long =
            366L * 24 * 60 * 60 * 1000
    }
}

// Strict arg readers: a wrong-typed argument is a model error to
// report, never a silent default (optString would hide it).
private fun JsonValue.Obj.requireString(name: String): String {
    val value = get(name)
        ?: throw IllegalArgumentException("Missing required '$name'.")
    return value.asStringOrNull()
        ?: throw IllegalArgumentException("'$name' must be a string.")
}

private fun JsonValue.Obj.optionalString(name: String): String {
    val value = get(name) ?: return ""
    if (value.isNull) return ""
    return value.asStringOrNull()
        ?: throw IllegalArgumentException("'$name' must be a string.")
}

private fun JsonValue.Obj.optionalBoolean(name: String): Boolean {
    val value = get(name) ?: return false
    if (value.isNull) return false
    return value.asBooleanOrNull()
        ?: throw IllegalArgumentException("'$name' must be a boolean.")
}

private fun JsonValue.Obj.optionalInt(name: String, default: Int): Int {
    val value = get(name) ?: return default
    if (value.isNull) return default
    return value.asIntOrNull()
        ?: throw IllegalArgumentException("'$name' must be an integer.")
}

private fun JsonValue.Obj.optionalLongOrNull(name: String): Long? {
    val value = get(name) ?: return null
    if (value.isNull) return null
    return value.asLongOrNull()
        ?: throw IllegalArgumentException("'$name' must be a number.")
}

private fun JsonValue.Obj.optionalDoubleOrNull(name: String): Double? {
    val value = get(name) ?: return null
    if (value.isNull) return null
    val number = value.asDoubleOrNull()
        ?: throw IllegalArgumentException("'$name' must be a number.")
    require(number.isFinite()) { "'$name' must be a finite number." }
    return number
}

// ------------------------------------------------------------------- tools

/**
 * Names, schemas and wiring classification for the memory tools.
 * ToolDefs folds these in behind includeMemoryTools (engine
 * executor injected by Wiring), CODER/GENERAL only, never
 * subagents, so advertised == dispatchable.
 */
object MemoryTools {

    const val SAVE_MEMORY = "save_memory"
    const val READ_MEMORY = "read_memory"
    const val SAVE_LESSON = "save_lesson"
    const val REMIND = "remind"
    const val LIST_REMINDERS = "list_reminders"
    const val CANCEL_REMINDER = "cancel_reminder"
    const val SAVE_GOAL = "save_goal"
    const val LIST_GOALS = "list_goals"

    val ALL_NAMES: Set<String> = setOf(
        SAVE_MEMORY, READ_MEMORY, SAVE_LESSON, REMIND,
        LIST_REMINDERS, CANCEL_REMINDER, SAVE_GOAL, LIST_GOALS,
    )

    /** Reads of private on-device data (exfiltration-gate input). */
    val READ_ONLY_NAMES: Set<String> = setOf(
        READ_MEMORY, LIST_REMINDERS, LIST_GOALS,
    )

    /** Repeat has a side effect (loop-detection input). */
    val SIDE_EFFECTING_NAMES: Set<String> = ALL_NAMES - READ_ONLY_NAMES

    /** Top-level argument keys each tool accepts (schemas say so too). */
    val ARG_KEYS: Map<String, Set<String>> = mapOf(
        SAVE_MEMORY to setOf("text", "category", "pinned"),
        READ_MEMORY to setOf(
            "query", "category", "limit", "include_lessons",
        ),
        SAVE_LESSON to setOf("text", "context"),
        REMIND to setOf(
            "text", "title", "delay_minutes", "at_epoch_ms",
        ),
        LIST_REMINDERS to setOf("status"),
        CANCEL_REMINDER to setOf("id"),
        SAVE_GOAL to setOf("title", "detail", "status", "id"),
        LIST_GOALS to setOf("status"),
    )

    /**
     * Owner order: no confirmation card except delete/destructive.
     * There is no delete_memory tool; the one delete-type tool is
     * [CANCEL_REMINDER] (it destroys a pending reminder), so only
     * it cards. Saving/reading memory, lessons, goals and
     * reminders run straight through. Wiring should still keep
     * them off subagents and out of SEARCH/IMAGE modes.
     */
    fun requiresConfirmation(name: String): Boolean =
        name == CANCEL_REMINDER

    /** Executor over the app store + WorkManager, reminders re-armed. */
    fun create(context: Context): MemoryToolExecutor {
        val appContext = context.applicationContext
        val executor = MemoryToolExecutor(
            store = MemoryToolStore(appContext),
            scheduler = WorkManagerReminderScheduler(appContext),
            currentOwnerHash = { ChatSync.currentOwnerHashOrNull() },
            onSyncableMutation = { MemorySync.schedule(appContext) },
        )
        runCatching { executor.reschedulePending() }
        return executor
    }

    fun toolDefs(): List<ToolDef> = listOf(
        tool(
            SAVE_MEMORY,
            "Save a durable fact about the user or their work to " +
                "long-term memory (survives across chats and app " +
                "restarts). Use for preferences, names, prices, " +
                "decisions the user will want recalled later. Never " +
                "save API keys, passwords or other secrets — they " +
                "are refused. Saving the same fact again updates " +
                "the existing entry instead of duplicating it.",
            props(
                "text" to str(
                    "The fact to remember, in one or two sentences.",
                    MemoryToolStore.MAX_MEMORY_CHARS,
                ),
                "category" to str(
                    "Optional grouping, e.g. \"business\", \"family\", " +
                        "\"preference\".",
                    MemoryToolStore.MAX_CATEGORY_CHARS,
                ),
                "pinned" to bool(
                    "Pin important facts so they are always shown " +
                        "first and never evicted. Default false.",
                ),
            ),
            required = listOf("text"),
        ),
        tool(
            READ_MEMORY,
            "Read saved long-term memory. With no query it returns " +
                "pinned and most recent entries; pass query words to " +
                "search. Check here before asking the user to repeat " +
                "something they may have told you before.",
            props(
                "query" to str(
                    "Optional search words; every word must match.",
                    200,
                ),
                "category" to str(
                    "Optional category filter, e.g. \"business\".",
                    MemoryToolStore.MAX_CATEGORY_CHARS,
                ),
                "limit" to int(
                    "Maximum entries to return. Default 20.",
                    1, MemoryToolStore.MAX_READ_LIMIT,
                ),
                "include_lessons" to bool(
                    "Also return matching saved lessons. " +
                        "Default false.",
                ),
            ),
        ),
        tool(
            SAVE_LESSON,
            "Save a lesson learned (a mistake to avoid repeating, " +
                "or an approach that worked) to durable memory. " +
                "Lessons are shown in future chats so the same " +
                "mistake is not made again.",
            props(
                "text" to str(
                    "The lesson, stated as a rule for next time.",
                    MemoryToolStore.MAX_LESSON_CHARS,
                ),
                "context" to str(
                    "Optional: what happened / when this applies.",
                    MemoryToolStore.MAX_CONTEXT_CHARS,
                ),
            ),
            required = listOf("text"),
        ),
        tool(
            REMIND,
            "Set a reminder that arrives as a local phone " +
                "notification at the requested time, even if the " +
                "app is closed. Give exactly one of delay_minutes " +
                "(from now, may be fractional) or at_epoch_ms " +
                "(absolute Unix epoch milliseconds). Delivery uses " +
                "WorkManager, so battery saving (Doze) may delay " +
                "the notification slightly past the due time.",
            props(
                "text" to str(
                    "What to remind the user about.",
                    MemoryToolStore.MAX_REMINDER_CHARS,
                ),
                "title" to str(
                    "Optional short notification title.",
                    MemoryToolStore.MAX_REMINDER_TITLE_CHARS,
                ),
                "delay_minutes" to num(
                    "Minutes from now (e.g. 30, or 0.5 for 30 " +
                        "seconds). Exactly one of delay_minutes / " +
                        "at_epoch_ms.",
                ),
                "at_epoch_ms" to int(
                    "Absolute due time, Unix epoch milliseconds. " +
                        "Exactly one of delay_minutes / at_epoch_ms.",
                ),
            ),
            required = listOf("text"),
        ),
        tool(
            LIST_REMINDERS,
            "List reminders (pending by default) with their ids " +
                "and due times.",
            props(
                "status" to enumStr(
                    "Which reminders to list. Default pending.",
                    listOf("pending", "fired", "cancelled", "all"),
                ),
            ),
        ),
        tool(
            CANCEL_REMINDER,
            "Cancel a pending reminder by the id from remind or " +
                "list_reminders.",
            props(
                "id" to str("Reminder id, e.g. \"rem-1a2b3c4d\".", 64),
            ),
            required = listOf("id"),
        ),
        tool(
            SAVE_GOAL,
            "Save or update a durable goal the user is working " +
                "toward. Saving with an existing title (or id) " +
                "updates that goal — use status done/cancelled to " +
                "close it.",
            props(
                "title" to str(
                    "Short goal title.",
                    MemoryToolStore.MAX_GOAL_TITLE_CHARS,
                ),
                "detail" to str(
                    "Optional detail / next step.",
                    MemoryToolStore.MAX_GOAL_DETAIL_CHARS,
                ),
                "status" to enumStr(
                    "Goal status. Default active.",
                    listOf("active", "done", "cancelled"),
                ),
                "id" to str(
                    "Optional existing goal id to update (from " +
                        "list_goals) when renaming.",
                    64,
                ),
            ),
            required = listOf("title"),
        ),
        tool(
            LIST_GOALS,
            "List the user's saved goals (all by default, active " +
                "first) with counts.",
            props(
                "status" to enumStr(
                    "Which goals to list. Default all.",
                    listOf("active", "done", "cancelled", "all"),
                ),
            ),
        ),
    )

    // Schema builders mirroring ToolDefs' private helpers.
    private fun tool(
        name: String,
        description: String,
        properties: Map<String, Any?>,
        required: List<String> = emptyList(),
    ): ToolDef = ToolDef(
        name = name,
        description = description,
        parametersJson = Json.stringify(
            mapOf(
                "type" to "object",
                "properties" to properties,
                "required" to required,
                "additionalProperties" to false,
            ),
        ),
    )

    private fun props(
        vararg pairs: Pair<String, Any?>,
    ): Map<String, Any?> = linkedMapOf(*pairs)

    private fun str(
        description: String,
        maxLength: Int? = null,
    ): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength != null) put("maxLength", maxLength)
    }

    private fun enumStr(
        description: String,
        values: List<String>,
    ): Map<String, Any?> = mapOf(
        "type" to "string",
        "description" to description,
        "enum" to values,
    )

    private fun int(
        description: String,
        minimum: Int? = null,
        maximum: Int? = null,
    ): Map<String, Any?> = buildMap {
        put("type", "integer")
        put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (maximum != null) put("maximum", maximum)
    }

    private fun num(description: String): Map<String, Any?> = mapOf(
        "type" to "number",
        "description" to description,
    )

    private fun bool(description: String): Map<String, Any?> =
        mapOf("type" to "boolean", "description" to description)
}
