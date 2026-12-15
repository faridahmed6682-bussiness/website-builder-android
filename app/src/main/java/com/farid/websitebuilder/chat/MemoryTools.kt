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
 * This is the GLOBAL store: it complements, and does not replace, the
 * per-chat memory notes in [ChatWorkspaceStore]. Nothing here is
 * per-account: entries are device-local user data, so the wiring layer
 * should treat reads as private data (like file reads) for exfiltration
 * gating, and must not advertise the tools to subagents.
 *
 * Safety: secret-shaped text (API keys, private keys) is refused at
 * save time — durable memory is replayed into prompts and must never
 * become a credential stash. Caps bound every list; a corrupt store
 * file is quarantined (renamed aside, never silently overwritten) and
 * reported in read results.
 */

// ------------------------------------------------------------------ models

data class MemoryEntry(
    val id: String,
    val text: String,
    val category: String = "",
    val pinned: Boolean = false,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class LessonEntry(
    val id: String,
    val text: String,
    val context: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

enum class GoalStatus { ACTIVE, DONE, CANCELLED }

data class GoalEntry(
    val id: String,
    val title: String,
    val detail: String = "",
    val status: GoalStatus = GoalStatus.ACTIVE,
    val createdAtMs: Long,
    val updatedAtMs: Long,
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
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, DIR_NAME),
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
    ): SaveOutcome<MemoryEntry> {
        val clean = requireCleanText(text, MAX_MEMORY_CHARS, "memory")
        val cleanCategory = category.trim().take(MAX_CATEGORY_CHARS)
        // Category is replayed into the prompt context block too.
        if (cleanCategory.isNotBlank()) refuseSecrets(cleanCategory, "memory")
        return synchronized(LOCK) {
            val doc = loadLocked()
            val key = normalize(clean)
            val existing = doc.memories.firstOrNull {
                normalize(it.text) == key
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
            )
            doc.memories += entry
            evictMemoriesLocked(doc, protectId = entry.id)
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
    ): List<MemoryEntry> = synchronized(LOCK) {
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        loadLocked().memories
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

    fun memoryCount(): Int = synchronized(LOCK) {
        loadLocked().memories.size
    }

    // ------------------------------------------------------------- lessons

    fun saveLesson(
        text: String,
        context: String = "",
    ): SaveOutcome<LessonEntry> {
        val clean = requireCleanText(text, MAX_LESSON_CHARS, "lesson")
        val cleanContext = context.trim().take(MAX_CONTEXT_CHARS)
        if (cleanContext.isNotBlank()) refuseSecrets(cleanContext, "lesson")
        return synchronized(LOCK) {
            val doc = loadLocked()
            val key = normalize(clean)
            val existing = doc.lessons.firstOrNull {
                normalize(it.text) == key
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
            )
            doc.lessons += entry
            while (doc.lessons.size > maxLessons) {
                // Never evict the just-saved lesson (clock-backwards
                // makes it the oldest; see evictMemoriesLocked).
                val victim = doc.lessons.indices
                    .filter { doc.lessons[it].id != entry.id }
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
    ): List<LessonEntry> = synchronized(LOCK) {
        val tokens = query.lowercase().split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        loadLocked().lessons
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
    ): SaveOutcome<GoalEntry> {
        val cleanTitle = requireCleanText(title, MAX_GOAL_TITLE_CHARS, "goal")
        val cleanDetail = detail.trim().take(MAX_GOAL_DETAIL_CHARS)
        if (cleanDetail.isNotBlank()) refuseSecrets(cleanDetail, "goal")
        return synchronized(LOCK) {
            val doc = loadLocked()
            val existing = when {
                id.isNotBlank() -> doc.goals.firstOrNull { it.id == id }
                    ?: throw IllegalArgumentException(
                        "No goal with id '$id'. Use list_goals to see ids.",
                    )
                else -> doc.goals.firstOrNull {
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
            while (doc.goals.size >= maxGoals) {
                // Make room from finished goals only; never drop an
                // active goal silently. Loop: a loaded over-cap doc
                // must come back within the cap, not stay over it.
                val finished = doc.goals
                    .filter { it.status != GoalStatus.ACTIVE }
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
            )
            doc.goals += entry
            writeLocked(doc)
            SaveOutcome(entry, deduped = false)
        }
    }

    /** Active first, then done, then cancelled; newest first inside. */
    fun listGoals(status: GoalStatus? = null): List<GoalEntry> =
        synchronized(LOCK) {
            loadLocked().goals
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
    ): ReminderEntry {
        val clean = requireCleanText(text, MAX_REMINDER_CHARS, "reminder")
        val cleanTitle = title.trim().take(MAX_REMINDER_TITLE_CHARS)
        if (cleanTitle.isNotBlank()) refuseSecrets(cleanTitle, "reminder")
        return synchronized(LOCK) {
            val doc = loadLocked()
            val pending = doc.reminders.count {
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
            )
            doc.reminders += entry
            pruneRemindersLocked(doc)
            writeLocked(doc)
            entry
        }
    }

    fun reminder(id: String): ReminderEntry? = synchronized(LOCK) {
        loadLocked().reminders.firstOrNull { it.id == id }
    }

    fun listReminders(
        status: ReminderStatus? = ReminderStatus.PENDING,
    ): List<ReminderEntry> = synchronized(LOCK) {
        loadLocked().reminders
            .filter { status == null || it.status == status }
            .sortedBy { it.dueAtMs }
    }

    /** False when the id is unknown or the reminder already fired. */
    fun cancelReminder(id: String): Boolean = synchronized(LOCK) {
        val doc = loadLocked()
        val idx = doc.reminders.indexOfFirst { it.id == id }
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
    fun markReminderFired(id: String, delivered: Boolean): Boolean =
        synchronized(LOCK) {
            val doc = loadLocked()
            val idx = doc.reminders.indexOfFirst { it.id == id }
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
    fun contextBlock(maxChars: Int = MAX_CONTEXT_BLOCK_CHARS): String =
        synchronized(LOCK) {
            val doc = loadLocked()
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

    private fun evictMemoriesLocked(doc: Doc, protectId: String = "") {
        while (doc.memories.size > maxMemories) {
            // Oldest non-pinned goes first; pinned only when all are.
            // The just-saved row is never the victim: with the clock
            // set backwards it is the "oldest" and save would report
            // success for a row that was never persisted.
            val candidates = doc.memories.indices
                .filter { doc.memories[it].id != protectId }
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

    private fun pruneRemindersLocked(doc: Doc) {
        // Keep history bounded: newest finished rows only.
        val finished = doc.reminders
            .filter { it.status != ReminderStatus.PENDING }
            .sortedByDescending { maxOf(it.firedAtMs, it.createdAtMs) }
        if (finished.size > MAX_REMINDER_HISTORY) {
            // Index-based: removeAll(set) also drops equal-valued
            // duplicates that were meant to be kept.
            val dropIds = finished.drop(MAX_REMINDER_HISTORY)
                .map { it.id }.toSet()
            var dropped = 0
            val excess = finished.size - MAX_REMINDER_HISTORY
            doc.reminders.removeAll {
                it.status != ReminderStatus.PENDING && it.id in dropIds &&
                    dropped++ < excess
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
        // eviction/ordering comparison forever.
        val now = clock()
        fun stamp(o: JsonValue.Obj, key: String): Long =
            o.optLong(key).coerceIn(0L, now)
        val memories = arr("memories").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_MEMORY_CHARS)
            if (id.isBlank() || t.isBlank()) null else MemoryEntry(
                id = id, text = t,
                category = o.optString("category")
                    .take(MAX_CATEGORY_CHARS),
                pinned = o.optBoolean("pinned"),
                createdAtMs = stamp(o, "createdAtMs"),
                updatedAtMs = stamp(o, "updatedAtMs"),
            )
        }.distinctBy { it.id }
            .sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxMemories)
            .sortedBy { it.createdAtMs }
        val lessons = arr("lessons").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_LESSON_CHARS)
            if (id.isBlank() || t.isBlank()) null else LessonEntry(
                id = id, text = t,
                context = o.optString("context").take(MAX_CONTEXT_CHARS),
                createdAtMs = stamp(o, "createdAtMs"),
                updatedAtMs = stamp(o, "updatedAtMs"),
            )
        }.distinctBy { it.id }
            .sortedByDescending { it.updatedAtMs }
            .take(maxLessons)
            .sortedBy { it.createdAtMs }
        val goals = arr("goals").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("title").take(MAX_GOAL_TITLE_CHARS)
            if (id.isBlank() || t.isBlank()) null else GoalEntry(
                id = id, title = t,
                detail = o.optString("detail")
                    .take(MAX_GOAL_DETAIL_CHARS),
                status = runCatching {
                    GoalStatus.valueOf(
                        o.optString("status").uppercase(),
                    )
                }.getOrDefault(GoalStatus.ACTIVE),
                createdAtMs = stamp(o, "createdAtMs"),
                updatedAtMs = stamp(o, "updatedAtMs"),
            )
        }.distinctBy { it.id }
            .sortedWith(
                compareBy<GoalEntry> { it.status.ordinal }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxGoals)
        val reminders = arr("reminders").mapNotNull { o ->
            val id = o.optString("id").take(MAX_ID_CHARS)
            val t = o.optString("text").take(MAX_REMINDER_CHARS)
            if (id.isBlank() || t.isBlank()) null else ReminderEntry(
                id = id, text = t,
                title = o.optString("title")
                    .take(MAX_REMINDER_TITLE_CHARS),
                dueAtMs = o.optLong("dueAtMs").coerceAtLeast(0L),
                status = runCatching {
                    ReminderStatus.valueOf(
                        o.optString("status").uppercase(),
                    )
                }.getOrDefault(ReminderStatus.PENDING),
                createdAtMs = stamp(o, "createdAtMs"),
                firedAtMs = stamp(o, "firedAtMs"),
                delivered = o.optBoolean("delivered"),
            )
        }.distinctBy { it.id }
        // Pending reminders are never dropped by the load cap (they
        // are future user commitments); finished history is capped.
        val pending = reminders
            .filter { it.status == ReminderStatus.PENDING }
        val finished = reminders
            .filter { it.status != ReminderStatus.PENDING }
            .sortedByDescending { maxOf(it.firedAtMs, it.createdAtMs) }
            .take(MAX_REMINDER_HISTORY)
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
                "version" to 1,
                "memories" to doc.memories.map { m ->
                    linkedMapOf<String, Any?>(
                        "id" to m.id, "text" to m.text,
                        "category" to m.category, "pinned" to m.pinned,
                        "createdAtMs" to m.createdAtMs,
                        "updatedAtMs" to m.updatedAtMs,
                    )
                },
                "lessons" to doc.lessons.map { l ->
                    linkedMapOf<String, Any?>(
                        "id" to l.id, "text" to l.text,
                        "context" to l.context,
                        "createdAtMs" to l.createdAtMs,
                        "updatedAtMs" to l.updatedAtMs,
                    )
                },
                "goals" to doc.goals.map { g ->
                    linkedMapOf<String, Any?>(
                        "id" to g.id, "title" to g.title,
                        "detail" to g.detail,
                        "status" to g.status.name.lowercase(),
                        "createdAtMs" to g.createdAtMs,
                        "updatedAtMs" to g.updatedAtMs,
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
        // landing here is a credential stash. Assignment-shaped
        // secrets (`password: …`, `api_key=…`) are judged by value
        // below so ordinary prose about passwords still saves.
        private val SECRET_PATTERNS = listOf(
            Regex(
                "-----BEGIN [A-Z ]*PRIVATE KEY(?: BLOCK)?-----",
                RegexOption.IGNORE_CASE,
            ),
            Regex("\\bsk-[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bAIza[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
            Regex("\\bglpat-[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
            Regex("\\bxapp-[A-Za-z0-9-]{10,}\\b"),
            Regex("hooks\\.slack\\.com/services/[A-Za-z0-9/]+"),
            Regex("discord(?:app)?\\.com/api/webhooks/\\d+/[A-Za-z0-9_-]+"),
            Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
            Regex("\\b[sr]k_(?:live|test)_[A-Za-z0-9]{16,}\\b"),
            Regex("\\bwhsec_[A-Za-z0-9]{16,}\\b"),
            Regex("\\bSG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bnpm_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bpypi-[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bdckr_pat_[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bhf_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bgsk_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bxai-[A-Za-z0-9]{20,}\\b"),
            Regex("\\bnvapi-[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bpplx-[A-Za-z0-9]{20,}\\b"),
            Regex("\\br8_[A-Za-z0-9]{20,}\\b"),
            Regex("\\bsbp_[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\brnd_[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bcsk-[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bdop_v1_[A-Za-z0-9]{32,}\\b"),
            Regex("\\bshpat_[A-Za-z0-9]{16,}\\b"),
            Regex("\\blin_api_[A-Za-z0-9]{16,}\\b"),
            Regex("\\bsq0(?:atp|csp)-[A-Za-z0-9_-]{16,}\\b"),
            Regex("\\bya29\\.[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]+)*"),
            Regex("\\b\\d{8,10}:AA[A-Za-z0-9_-]{30,}\\b"),
            Regex(
                "\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}" +
                    "\\.[A-Za-z0-9_-]{10,}\\b",
            ),
            Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{16,}"),
            Regex(
                "(?i)\\bAuthorization\\s*:\\s*(?:Basic|Token|Digest|" +
                    "OAuth|ApiKey|API-Key)\\s+[A-Za-z0-9._~+/=-]{8,}",
            ),
            Regex("(?i)\\bAccountKey\\s*=\\s*[A-Za-z0-9+/=]{20,}"),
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
            "(?i)\\b(?:api[_\\s-]?key|access[_\\s-]?token|" +
                "refresh[_\\s-]?token|auth[_\\s-]?token|" +
                "client[_\\s-]?secret|secret[_\\s-]?key|" +
                "private[_\\s-]?key|password|passwd|passphrase|" +
                "credentials?)\\b\\s*(?:is|:|=)\\s*" +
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
        val reminder = store.reminder(id)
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
                store.markReminderFired(id, delivered)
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
) {
    /** Compact saved-memory block for the system prompt ("" = none). */
    fun contextBlock(): String =
        runCatching { store.contextBlock() }.getOrDefault("")

    suspend fun execute(toolName: String, args: JsonValue.Obj): String =
        when (toolName) {
            MemoryTools.SAVE_MEMORY -> saveMemory(args)
            MemoryTools.READ_MEMORY -> readMemory(args)
            MemoryTools.SAVE_LESSON -> saveLesson(args)
            MemoryTools.REMIND -> remind(args)
            MemoryTools.LIST_REMINDERS -> listReminders(args)
            MemoryTools.CANCEL_REMINDER -> cancelReminder(args)
            MemoryTools.SAVE_GOAL -> saveGoal(args)
            MemoryTools.LIST_GOALS -> listGoals(args)
            else -> throw IllegalArgumentException(
                "Unknown memory tool: $toolName",
            )
        }

    /**
     * Re-arm every pending reminder (call once at wiring/app start).
     * Overdue rows schedule with zero delay so a reminder missed
     * while the app was uninstalled-from-WorkManager / force-stopped
     * still arrives instead of rotting as pending forever.
     * Returns how many were (re)scheduled.
     */
    fun reschedulePending(): Int {
        var count = 0
        for (reminder in store.listReminders()) {
            if (runCatching { scheduler.schedule(reminder) }.isSuccess) {
                count++
            }
        }
        return count
    }

    private fun saveMemory(args: JsonValue.Obj): String {
        val outcome = store.saveMemory(
            text = args.requireString("text"),
            category = args.optionalString("category"),
            pinned = args.optionalBoolean("pinned"),
        )
        return result(
            "saved" to true,
            "deduped" to outcome.deduped,
            "memory" to memoryJson(outcome.entry),
        )
    }

    private fun readMemory(args: JsonValue.Obj): String {
        val limit = args.optionalInt(
            "limit", MemoryToolStore.DEFAULT_READ_LIMIT,
        )
        val memories = store.readMemories(
            query = args.optionalString("query"),
            category = args.optionalString("category"),
            limit = limit,
        )
        val pairs = mutableListOf<Pair<String, Any?>>(
            "count" to memories.size,
            "total_memories" to store.memoryCount(),
            "memories" to memories.map { memoryJson(it) },
        )
        if (args.optionalBoolean("include_lessons")) {
            val lessons = store.readLessons(
                query = args.optionalString("query"), limit = limit,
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

    private fun saveLesson(args: JsonValue.Obj): String {
        val outcome = store.saveLesson(
            text = args.requireString("text"),
            context = args.optionalString("context"),
        )
        return result(
            "saved" to true,
            "deduped" to outcome.deduped,
            "lesson" to lessonJson(outcome.entry),
        )
    }

    private fun remind(args: JsonValue.Obj): String {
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

    private fun listReminders(args: JsonValue.Obj): String {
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
        val reminders = store.listReminders(status)
        return result(
            "count" to reminders.size,
            "now_epoch_ms" to clock(),
            "reminders" to reminders.map { reminderJson(it) },
        )
    }

    private fun cancelReminder(args: JsonValue.Obj): String {
        val id = args.requireString("id")
        val cancelled = store.cancelReminder(id)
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

    private fun saveGoal(args: JsonValue.Obj): String {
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
        )
        return result(
            "saved" to true,
            "updated_existing" to outcome.deduped,
            "goal" to goalJson(outcome.entry),
        )
    }

    private fun listGoals(args: JsonValue.Obj): String {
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
        val goals = store.listGoals(status)
        val all = store.listGoals(null)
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
