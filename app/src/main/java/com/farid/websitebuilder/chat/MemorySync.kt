package com.farid.websitebuilder.chat

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Firestore sync for the cross-chat memory store ([MemoryToolStore]:
 * memories, lessons, goals), local-first, reusing [ChatSync]'s
 * conventions: owner-hash gating ([ChatSync.currentOwnerHashOrNull]
 * / [uidHash]), the secret fence ([MemoryToolStore.refuseSecrets],
 * which includes SecretShapes), `ownerUid` + `schemaVersion` +
 * `updatedAtMs` on every doc, a doc stamped for another uid reads
 * as not-found, 15 s timeouts, and graceful failure — signed-out,
 * unconfigured Firebase, offline and permission errors come back
 * as [MemorySyncOutcome.Unavailable] / [MemorySyncOutcome.Failed] /
 * [MemorySyncOutcome.Queued], never a throw, never blocking a tool
 * call (the local save has already landed before sync is nudged).
 *
 * Cloud layout — the `nexus_users/{uid}` doc itself is never
 * written (site invariant: that doc / its settings are NOT the
 * sync document); everything lives under it, one doc per entry so
 * the per-owner caps (500+500+200 rows) can never breach
 * Firestore's 1 MiB single-doc limit:
 *
 * ```
 * nexus_users/{uid}/memoryTools/{sha256(kind + ":" + entryId)}
 * ```
 *
 * Scope, honestly: memories, lessons and goals sync; reminders do
 * NOT (pending/fired/delivered is device-local scheduling truth —
 * syncing it would double-fire). There is no delete-memory tool,
 * so there are no tombstones: merge is a union by id with
 * last-write-wins on `updatedAtMs`. A row evicted by the local cap
 * is therefore not a deletion and can be restored by a later
 * merge, after which the cap re-applies — eviction is not
 * propagated. Same-fact duplicates saved on two devices (different
 * ids, same normalised text) are de-duplicated in merge; the
 * losing cloud doc is left in place (never deleted by sync) and
 * simply de-duplicates again on every later merge.
 *
 * Firestore rules must allow the owner `nexus_users/{uid}/
 * memoryTools/`; if the deployed rules enumerate subcollections
 * (chats/keyPools/…) without this one, every call here fails
 * gracefully and memory stays local-only until the rules gain it.
 *
 * Rounds are serialised on one process-wide mutex (every caller
 * builds a fresh [MemorySync], so an instance lock would not
 * serialise anything): the restore round, a debounced mutation
 * round and a sign-in round can never interleave fetch/import/
 * push. The local side is re-exported and re-merged atomically
 * at import time ([MemoryToolStore.mergeAndImportForSync]), so a
 * memory saved during the cloud fetch survives the round and is
 * pushed by it. The fetch is capped ([MemorySync.MAX_FETCH_DOCS],
 * queried at cap+1): an over-cap collection fails the round
 * closed — no partial merge, no push — rather than merging a
 * truncated view (which could also overwrite a future-schema
 * doc the truncated fetch never saw). A future-schema doc is
 * never decoded, imported or overwritten: its doc id is
 * protected from the push diff. Sync never claims unowned
 * legacy rows (see [MemoryToolStore.exportForSync]). Every
 * round's outcome is logged (counts/reason only, never content)
 * and published on [MemorySync.lastOutcome] for any UI surface.
 */

/** Syncable slice of [MemoryToolStore] (no reminders, no settings). */
data class MemorySyncData(
    val memories: List<MemoryEntry> = emptyList(),
    val lessons: List<LessonEntry> = emptyList(),
    val goals: List<GoalEntry> = emptyList(),
)

/**
 * One merge conflict that LWW could not settle silently. Carries
 * no entry content — kind/id/reason only, safe to surface/log.
 */
data class MemorySyncConflict(
    val kind: String,
    val entryId: String,
    /** "local", "remote" or "merged" — whose content was kept. */
    val kept: String,
    val reason: String,
)

data class MemorySyncMergeResult(
    val merged: MemorySyncData,
    val conflicts: List<MemorySyncConflict> = emptyList(),
    /** Rows where a differing older copy was overwritten by LWW. */
    val overwrittenCount: Int = 0,
    /** Same-normalised-text duplicates collapsed across ids. */
    val dedupedCount: Int = 0,
    /** Rows dropped by the secret fence (either side). */
    val droppedSecretCount: Int = 0,
    /** Rows dropped for a foreign/blank owner stamp (either side). */
    val droppedForeignCount: Int = 0,
    /** Rows cut by the per-owner caps after merging. */
    val cappedOutCount: Int = 0,
    /** Rows whose future stamp was clamped to now. */
    val clampedFutureCount: Int = 0,
)

/** Outcome of one memory sync. Never an exception. */
sealed interface MemorySyncOutcome {
    data class Synced(
        val pushedCount: Int,
        val pulledCount: Int,
        val conflicts: List<MemorySyncConflict>,
        val droppedSecretCount: Int,
        val droppedForeignCount: Int,
        /** Future-schema cloud docs left untouched (never pushed over). */
        val protectedFutureCount: Int = 0,
    ) : MemorySyncOutcome

    /**
     * Push handed to Firestore's offline queue but not acknowledged
     * within the timeout; it lands when connectivity returns. The
     * local merge already applied.
     */
    data class Queued(
        val pushedCount: Int,
        val protectedFutureCount: Int = 0,
    ) : MemorySyncOutcome

    /** Sync cannot run: Firebase unconfigured, signed out, account switched. */
    data class Unavailable(val reason: String) : MemorySyncOutcome

    data class Failed(val message: String) : MemorySyncOutcome
}

/**
 * One-line, content-free outcome summary for the log / a minimal
 * UI status line: counts and the plain reason only, never entry
 * text, ids or the uid.
 */
fun MemorySyncOutcome.summary(): String = when (this) {
    is MemorySyncOutcome.Synced ->
        "memory sync synced pushed=$pushedCount pulled=$pulledCount " +
            "conflicts=${conflicts.size} " +
            "droppedSecret=$droppedSecretCount " +
            "droppedForeign=$droppedForeignCount " +
            "protectedFuture=$protectedFutureCount"
    is MemorySyncOutcome.Queued ->
        "memory sync queued pushed=$pushedCount " +
            "protectedFuture=$protectedFutureCount"
    is MemorySyncOutcome.Unavailable ->
        "memory sync unavailable: $reason"
    is MemorySyncOutcome.Failed -> "memory sync failed: $message"
}

class MemorySync(
    context: Context,
    private val store: MemoryToolStore = MemoryToolStore(context),
    private val uidProvider: () -> String? = { currentFirebaseUid() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val appContext: Context = context.applicationContext

    /**
     * One local-first round, serialised process-wide by
     * [MemorySyncEngine]'s mutex: fetch cloud (capped), then
     * re-export + re-merge + import atomically against the
     * CURRENT local rows, then push only the rows the cloud does
     * not already hold identically (never over a future-schema
     * doc). The account is re-checked when the round actually
     * starts (it may have queued behind another round), after
     * the fetch and again before the push, so an account switch
     * mid-round never applies or uploads one account's memory
     * under another. Every outcome is logged and published on
     * [lastOutcome]; cancellation is the only throw.
     */
    suspend fun syncNow(): MemorySyncOutcome {
        val outcome = try {
            syncNowInner()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MemorySyncOutcome.Failed(plainMessage(e))
        }
        publishOutcome(outcome)
        return outcome
    }

    private suspend fun syncNowInner(): MemorySyncOutcome {
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            runCatching { FirebaseApp.initializeApp(appContext) }
        }
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            return MemorySyncOutcome.Unavailable(
                "Cloud sync is not set up in this build " +
                    "(google-services.json missing).",
            )
        }
        val uid = cleanUid()
            ?: return MemorySyncOutcome.Unavailable("Not signed in.")
        val ref = runCatching {
            FirebaseFirestore.getInstance()
                .collection("nexus_users").document(uid)
                .collection(COLLECTION)
        }.getOrElse {
            return MemorySyncOutcome.Failed(
                "Cloud memory is unavailable.",
            )
        }
        return MemorySyncEngine.run(
            store = store,
            uid = uid,
            ownerHash = uidHash(uid),
            clock = clock,
            stillOwner = { cleanUid() == uid },
            fetch = {
                // Cap+1 so an over-cap collection is detected and
                // the round fails closed instead of merging a
                // truncated view (see file doc).
                val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                    ref.limit((MAX_FETCH_DOCS + 1).toLong())
                        .get().awaitMemoryTask()
                } ?: throw MemorySyncFetchTimeout()
                snapshot.documents.map { doc ->
                    val fields: Map<String, Any?> =
                        doc.data ?: emptyMap()
                    doc.id to fields
                }
            },
            push = { toPush ->
                val db = FirebaseFirestore.getInstance()
                var queued = false
                for (chunk in toPush.chunked(MAX_BATCH_WRITES)) {
                    val batch = db.batch()
                    for ((docId, fields) in chunk) {
                        batch.set(ref.document(docId), fields)
                    }
                    val committed = withTimeoutOrNull(TIMEOUT_MS) {
                        batch.commit().awaitMemoryTask()
                    }
                    if (committed == null) {
                        // Offline queue holds the write; later
                        // batches are still handed over so
                        // nothing is lost.
                        queued = true
                    }
                }
                queued
            },
        )
    }

    private fun cleanUid(): String? =
        runCatching { uidProvider() }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val COLLECTION = "memoryTools"
        const val SCHEMA_VERSION = 1

        /**
         * Fetch cap: the per-owner caps total 1,200 rows; 2,000
         * leaves room for dedupe-loser / capped-out cloud docs
         * (never deleted) while bounding one round's read. The
         * query asks for cap+1 and an over-cap result fails the
         * round closed (no partial merge/push).
         */
        const val MAX_FETCH_DOCS = 2_000

        private const val TAG = "MemorySync"
        private const val TIMEOUT_MS = 15_000L
        private const val DEBOUNCE_MS = 2_000L
        private const val MAX_BATCH_WRITES = 400

        private val _lastOutcome =
            MutableStateFlow<MemorySyncOutcome?>(null)

        /**
         * Most recent round's outcome, for a minimal UI status
         * surface (counts/reason only — see [summary]). Null
         * until the first round finishes this process.
         */
        val lastOutcome: StateFlow<MemorySyncOutcome?> =
            _lastOutcome.asStateFlow()

        internal fun publishOutcome(outcome: MemorySyncOutcome) {
            _lastOutcome.value = outcome
            // Log is a stub on the JVM unit-test classpath; the
            // outcome must surface there via lastOutcome anyway.
            runCatching {
                when (outcome) {
                    is MemorySyncOutcome.Failed,
                    is MemorySyncOutcome.Unavailable,
                    -> Log.w(TAG, outcome.summary())
                    else -> Log.i(TAG, outcome.summary())
                }
            }
        }

        private val scope =
            CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val scheduleLock = Any()
        private var pendingJob: Job? = null

        /**
         * Debounced sync nudge after a local mutation. Coalesces
         * bursts; safe signed-out (the round returns Unavailable).
         */
        fun schedule(context: Context) {
            val appContext = context.applicationContext
            synchronized(scheduleLock) {
                pendingJob?.cancel()
                pendingJob = scope.launch {
                    delay(DEBOUNCE_MS)
                    try {
                        MemorySync(appContext).syncNow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // syncNow already reports outcomes; this is
                        // only a last-resort guard for the scope.
                    }
                }
            }
        }

        private fun currentFirebaseUid(): String? =
            runCatching {
                FirebaseAuth.getInstance().currentUser?.uid
            }.getOrNull()
    }
}

/** Fetch exceeded its timeout; mapped to a plain Failed outcome. */
internal class MemorySyncFetchTimeout : Exception(
    "Cloud memory fetch timed out; local memory is unchanged.",
)

/**
 * The serialised round itself, with fetch/push injected so the
 * race cases (mutation during fetch, concurrent rounds, over-cap
 * fetch, future-schema protection) are JVM-unit-testable without
 * Firebase. One process-wide [Mutex]: rounds never interleave,
 * whichever [MemorySync] instance or trigger started them. A
 * round that queued behind another re-checks the account before
 * fetching, so it cannot run for a stale uid.
 */
internal object MemorySyncEngine {

    private val mutex = Mutex()

    /**
     * [fetch] returns (docId, fields) pairs, at most
     * [maxFetchDocs] + 1 of them (the +1 detects over-cap);
     * [push] writes the diff and returns true when Firestore's
     * offline queue holds it unacknowledged. Both may throw;
     * failures become [MemorySyncOutcome.Failed], cancellation
     * propagates.
     */
    suspend fun run(
        store: MemoryToolStore,
        uid: String,
        ownerHash: String,
        clock: () -> Long,
        stillOwner: () -> Boolean,
        maxFetchDocs: Int = MemorySync.MAX_FETCH_DOCS,
        fetch: suspend () -> List<Pair<String, Map<String, Any?>>>,
        push: suspend (List<Pair<String, Map<String, Any?>>>) -> Boolean,
    ): MemorySyncOutcome = mutex.withLock {
        runLocked(
            store, uid, ownerHash, clock, stillOwner,
            maxFetchDocs, fetch, push,
        )
    }

    private suspend fun runLocked(
        store: MemoryToolStore,
        uid: String,
        ownerHash: String,
        clock: () -> Long,
        stillOwner: () -> Boolean,
        maxFetchDocs: Int,
        fetch: suspend () -> List<Pair<String, Map<String, Any?>>>,
        push: suspend (List<Pair<String, Map<String, Any?>>>) -> Boolean,
    ): MemorySyncOutcome {
        if (!stillOwner()) {
            return MemorySyncOutcome.Unavailable(
                "Account changed during sync; nothing was applied.",
            )
        }
        val docs = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return MemorySyncOutcome.Failed(plainMessage(e))
        }
        if (docs.size > maxFetchDocs) {
            // Truncated view: merging/pushing from it could drop
            // unseen rows' protection (e.g. overwrite a future-
            // schema doc beyond the cap). Fail closed, untouched.
            return MemorySyncOutcome.Failed(
                "Cloud memory has more than $maxFetchDocs entries; " +
                    "sync paused, local memory is unchanged.",
            )
        }
        if (!stillOwner()) {
            return MemorySyncOutcome.Unavailable(
                "Account changed during sync; nothing was applied.",
            )
        }
        val decoded = MemorySyncCodec.decodeAll(
            docs,
            uid = uid,
            ownerHash = ownerHash,
        )
        // Re-export + re-merge + import atomically under the
        // store lock: rows saved during the fetch are in the
        // fresh local export, so the import cannot lose them.
        var result: MemorySyncMergeResult? = null
        var freshLocal: MemorySyncData? = null
        val stored = try {
            store.mergeAndImportForSync(ownerHash) { local ->
                freshLocal = local
                val merged = MemorySyncCodec.merge(
                    local = local,
                    remote = decoded.data,
                    ownerHash = ownerHash,
                    nowMs = clock(),
                )
                result = merged
                merged.merged
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return MemorySyncOutcome.Failed(
                "Merged memory could not be saved locally.",
            )
        }
        val mergeResult = result
            ?: return MemorySyncOutcome.Failed(
                "Merged memory could not be saved locally.",
            )
        val pulled = countNewOrChanged(
            freshLocal ?: MemorySyncData(),
            stored,
        )
        val toPush = MemorySyncCodec.pushDiff(
            merged = stored,
            remote = decoded.data,
            uid = uid,
            excludeDocIds = decoded.protectedDocIds,
        )
        val protectedCount = decoded.protectedDocIds.size
        if (toPush.isEmpty()) {
            return MemorySyncOutcome.Synced(
                pushedCount = 0,
                pulledCount = pulled,
                conflicts = mergeResult.conflicts,
                droppedSecretCount = mergeResult.droppedSecretCount,
                droppedForeignCount = mergeResult.droppedForeignCount +
                    decoded.droppedCount,
                protectedFutureCount = protectedCount,
            )
        }
        if (!stillOwner()) {
            return MemorySyncOutcome.Unavailable(
                "Account changed during sync; local merge kept, " +
                    "nothing was uploaded.",
            )
        }
        val queued = try {
            push(toPush)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return MemorySyncOutcome.Failed(plainMessage(e))
        }
        return if (queued) {
            MemorySyncOutcome.Queued(
                pushedCount = toPush.size,
                protectedFutureCount = protectedCount,
            )
        } else {
            MemorySyncOutcome.Synced(
                pushedCount = toPush.size,
                pulledCount = pulled,
                conflicts = mergeResult.conflicts,
                droppedSecretCount = mergeResult.droppedSecretCount,
                droppedForeignCount = mergeResult.droppedForeignCount +
                    decoded.droppedCount,
                protectedFutureCount = protectedCount,
            )
        }
    }

    private fun countNewOrChanged(
        before: MemorySyncData,
        after: MemorySyncData,
    ): Int {
        var count = 0
        val beforeMemories = before.memories.associateBy { it.id }
        count += after.memories.count { beforeMemories[it.id] != it }
        val beforeLessons = before.lessons.associateBy { it.id }
        count += after.lessons.count { beforeLessons[it.id] != it }
        val beforeGoals = before.goals.associateBy { it.id }
        count += after.goals.count { beforeGoals[it.id] != it }
        return count
    }
}

/** Error text safe to surface: message only, never memory content. */
private fun plainMessage(error: Throwable): String =
    error.message?.take(300)?.takeIf { it.isNotBlank() }
        ?: "Memory sync failed."

private suspend fun <T> Task<T>.awaitMemoryTask(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) {
                cont.resumeWithException(
                    IllegalStateException("The operation was cancelled."),
                )
            }
        }
    }

// ------------------------------------------------------------------ codec

/**
 * Pure (no Android, no Firebase) encode/decode/merge logic for
 * [MemorySync], so the owner-hash + secret fence and the conflict
 * rule are JVM-unit-testable.
 */
object MemorySyncCodec {

    const val KIND_MEMORY = "memory"
    const val KIND_LESSON = "lesson"
    const val KIND_GOAL = "goal"

    /**
     * Firestore doc id for one entry. Entry ids are only unique
     * within their kind and may contain characters a doc id must
     * not, so the id is the SHA-256 of `kind:id` (stable across
     * devices, which is what makes per-entry LWW converge).
     */
    fun docId(kind: String, entryId: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$kind:$entryId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // -------------------------------------------------------------- encode

    fun encodeMemory(uid: String, entry: MemoryEntry): Map<String, Any?> =
        linkedMapOf(
            "ownerUid" to uid,
            "ownerUidHash" to entry.ownerUidHash,
            "schemaVersion" to MemorySync.SCHEMA_VERSION,
            "kind" to KIND_MEMORY,
            "entryId" to entry.id,
            "text" to entry.text,
            "category" to entry.category,
            "pinned" to entry.pinned,
            "createdAtMs" to entry.createdAtMs,
            "updatedAtMs" to entry.updatedAtMs,
        )

    fun encodeLesson(uid: String, entry: LessonEntry): Map<String, Any?> =
        linkedMapOf(
            "ownerUid" to uid,
            "ownerUidHash" to entry.ownerUidHash,
            "schemaVersion" to MemorySync.SCHEMA_VERSION,
            "kind" to KIND_LESSON,
            "entryId" to entry.id,
            "text" to entry.text,
            "context" to entry.context,
            "createdAtMs" to entry.createdAtMs,
            "updatedAtMs" to entry.updatedAtMs,
        )

    fun encodeGoal(uid: String, entry: GoalEntry): Map<String, Any?> =
        linkedMapOf(
            "ownerUid" to uid,
            "ownerUidHash" to entry.ownerUidHash,
            "schemaVersion" to MemorySync.SCHEMA_VERSION,
            "kind" to KIND_GOAL,
            "entryId" to entry.id,
            "title" to entry.title,
            "detail" to entry.detail,
            "status" to entry.status.name.lowercase(),
            "createdAtMs" to entry.createdAtMs,
            "updatedAtMs" to entry.updatedAtMs,
        )

    /**
     * Docs to write so the cloud holds [merged]: rows the cloud
     * lacks or holds differently. Rows present only in the cloud
     * are never deleted (no tombstones — see file doc). Every row
     * is re-fenced here, so a secret-shaped or foreign row can
     * never be encoded for upload even if merge is bypassed.
     * [excludeDocIds] (future-schema docs decode dropped) are
     * never written over, even when a local row shares the id:
     * this build must not downgrade a newer build's doc.
     */
    fun pushDiff(
        merged: MemorySyncData,
        remote: MemorySyncData,
        uid: String,
        excludeDocIds: Set<String> = emptySet(),
    ): List<Pair<String, Map<String, Any?>>> {
        val ownerHash = uidHash(uid)
        val out = mutableListOf<Pair<String, Map<String, Any?>>>()
        val remoteMemories = remote.memories.associateBy { it.id }
        for (entry in merged.memories) {
            if (entry.ownerUidHash != ownerHash ||
                !secretFree(entry.id, entry.text, entry.category)
            ) {
                continue
            }
            val id = docId(KIND_MEMORY, entry.id)
            if (id !in excludeDocIds && remoteMemories[entry.id] != entry) {
                out += id to encodeMemory(uid, entry)
            }
        }
        val remoteLessons = remote.lessons.associateBy { it.id }
        for (entry in merged.lessons) {
            if (entry.ownerUidHash != ownerHash ||
                !secretFree(entry.id, entry.text, entry.context)
            ) {
                continue
            }
            val id = docId(KIND_LESSON, entry.id)
            if (id !in excludeDocIds && remoteLessons[entry.id] != entry) {
                out += id to encodeLesson(uid, entry)
            }
        }
        val remoteGoals = remote.goals.associateBy { it.id }
        for (entry in merged.goals) {
            if (entry.ownerUidHash != ownerHash ||
                !secretFree(entry.id, entry.title, entry.detail)
            ) {
                continue
            }
            val id = docId(KIND_GOAL, entry.id)
            if (id !in excludeDocIds && remoteGoals[entry.id] != entry) {
                out += id to encodeGoal(uid, entry)
            }
        }
        return out
    }

    // -------------------------------------------------------------- decode

    data class Decoded(
        val data: MemorySyncData,
        val droppedCount: Int,
        /**
         * Doc ids of future-schema docs: not decoded, not counted
         * as dropped, and excluded from the push diff so this
         * build never overwrites a newer build's doc.
         */
        val protectedDocIds: Set<String> = emptySet(),
    )

    /**
     * Decode cloud docs ((docId, fields) pairs). A doc stamped
     * for another uid (or with a mismatched owner hash) reads as
     * not-found, exactly like [ChatSync]; malformed/unknown-kind
     * docs are dropped and counted, never guessed at.
     * Secret-shaped rows survive decode only so [merge] can fence
     * and count them in one place.
     */
    fun decodeAll(
        docs: List<Pair<String, Map<String, Any?>>>,
        uid: String,
        ownerHash: String,
    ): Decoded {
        val memories = mutableListOf<MemoryEntry>()
        val lessons = mutableListOf<LessonEntry>()
        val goals = mutableListOf<GoalEntry>()
        val protectedDocIds = mutableSetOf<String>()
        var dropped = 0
        for ((docId, data) in docs) {
            // A newer schema than this build understands is left
            // completely alone — checked before the owner stamp,
            // whose meaning a future schema may have changed, and
            // protected from the push diff by doc id.
            val schema = (data["schemaVersion"] as? Number)
                ?.toInt() ?: MemorySync.SCHEMA_VERSION
            if (schema > MemorySync.SCHEMA_VERSION) {
                if (docId.isNotBlank()) protectedDocIds += docId
                continue
            }
            if (data["ownerUid"] != uid ||
                data["ownerUidHash"] != ownerHash
            ) {
                dropped++
                continue
            }
            val id = (data["entryId"] as? String)?.take(500).orEmpty()
            if (id.isBlank()) {
                dropped++
                continue
            }
            fun str(key: String, max: Int): String =
                (data[key] as? String)?.take(max).orEmpty()
            fun stamp(key: String): Long =
                ((data[key] as? Number)?.toLong() ?: 0L)
                    .coerceAtLeast(0L)
            when (data["kind"]) {
                KIND_MEMORY -> {
                    val text = str("text", MemoryToolStore.MAX_MEMORY_CHARS)
                    if (text.isBlank()) {
                        dropped++
                    } else {
                        memories += MemoryEntry(
                            id = id, text = text,
                            category = str(
                                "category",
                                MemoryToolStore.MAX_CATEGORY_CHARS,
                            ),
                            pinned = data["pinned"] == true,
                            createdAtMs = stamp("createdAtMs"),
                            updatedAtMs = stamp("updatedAtMs"),
                            ownerUidHash = ownerHash,
                        )
                    }
                }
                KIND_LESSON -> {
                    val text = str("text", MemoryToolStore.MAX_LESSON_CHARS)
                    if (text.isBlank()) {
                        dropped++
                    } else {
                        lessons += LessonEntry(
                            id = id, text = text,
                            context = str(
                                "context",
                                MemoryToolStore.MAX_CONTEXT_CHARS,
                            ),
                            createdAtMs = stamp("createdAtMs"),
                            updatedAtMs = stamp("updatedAtMs"),
                            ownerUidHash = ownerHash,
                        )
                    }
                }
                KIND_GOAL -> {
                    val title = str(
                        "title", MemoryToolStore.MAX_GOAL_TITLE_CHARS,
                    )
                    if (title.isBlank()) {
                        dropped++
                    } else {
                        goals += GoalEntry(
                            id = id, title = title,
                            detail = str(
                                "detail",
                                MemoryToolStore.MAX_GOAL_DETAIL_CHARS,
                            ),
                            status = runCatching {
                                GoalStatus.valueOf(
                                    str("status", 32).uppercase(),
                                )
                            }.getOrDefault(GoalStatus.ACTIVE),
                            createdAtMs = stamp("createdAtMs"),
                            updatedAtMs = stamp("updatedAtMs"),
                            ownerUidHash = ownerHash,
                        )
                    }
                }
                else -> dropped++
            }
        }
        return Decoded(
            MemorySyncData(memories, lessons, goals),
            dropped,
            protectedDocIds,
        )
    }

    // --------------------------------------------------------------- merge

    /**
     * Union merge, last-write-wins per id, with every loss counted
     * or named — nothing is silently overwritten:
     *
     * - foreign/blank-owner and secret-shaped rows drop (counted);
     * - future stamps clamp to [nowMs] (counted), so a skewed
     *   clock cannot win every future merge;
     * - same id, differing content, newer stamp wins and the
     *   overwrite is counted; equal stamps are a real conflict —
     *   a deterministic winner is kept (terminal goal status, then
     *   pinned, then lexicographically larger canonical content)
     *   and a [MemorySyncConflict] names it;
     * - same normalised text/title under different ids (the same
     *   fact saved on two devices) collapses to one row: pinned
     *   OR-ed, blank fields filled from the loser, earliest
     *   creation and latest update kept (counted as deduped);
     * - per-owner caps re-apply last (pinned memories first),
     *   cut rows counted.
     */
    fun merge(
        local: MemorySyncData,
        remote: MemorySyncData,
        ownerHash: String,
        nowMs: Long,
        maxMemories: Int = MemoryToolStore.MAX_MEMORIES,
        maxLessons: Int = MemoryToolStore.MAX_LESSONS,
        maxGoals: Int = MemoryToolStore.MAX_GOALS,
    ): MemorySyncMergeResult {
        require(ownerHash.isNotBlank()) { "ownerHash must not be blank" }
        val conflicts = mutableListOf<MemorySyncConflict>()
        var overwritten = 0
        var deduped = 0
        var droppedSecret = 0
        var droppedForeign = 0
        var clamped = 0

        fun clampMemory(e: MemoryEntry): MemoryEntry {
            if (e.createdAtMs <= nowMs && e.updatedAtMs <= nowMs) return e
            clamped++
            return e.copy(
                createdAtMs = e.createdAtMs.coerceIn(0L, nowMs),
                updatedAtMs = e.updatedAtMs.coerceIn(0L, nowMs),
            )
        }
        fun clampLesson(e: LessonEntry): LessonEntry {
            if (e.createdAtMs <= nowMs && e.updatedAtMs <= nowMs) return e
            clamped++
            return e.copy(
                createdAtMs = e.createdAtMs.coerceIn(0L, nowMs),
                updatedAtMs = e.updatedAtMs.coerceIn(0L, nowMs),
            )
        }
        fun clampGoal(e: GoalEntry): GoalEntry {
            if (e.createdAtMs <= nowMs && e.updatedAtMs <= nowMs) return e
            clamped++
            return e.copy(
                createdAtMs = e.createdAtMs.coerceIn(0L, nowMs),
                updatedAtMs = e.updatedAtMs.coerceIn(0L, nowMs),
            )
        }

        fun fenceMemories(rows: List<MemoryEntry>): List<MemoryEntry> =
            rows.mapNotNull { row ->
                when {
                    row.ownerUidHash != ownerHash -> {
                        droppedForeign++
                        null
                    }
                    row.id.isBlank() || row.text.isBlank() -> {
                        droppedForeign++
                        null
                    }
                    !secretFree(row.id, row.text, row.category) -> {
                        droppedSecret++
                        null
                    }
                    else -> clampMemory(row)
                }
            }
        fun fenceLessons(rows: List<LessonEntry>): List<LessonEntry> =
            rows.mapNotNull { row ->
                when {
                    row.ownerUidHash != ownerHash -> {
                        droppedForeign++
                        null
                    }
                    row.id.isBlank() || row.text.isBlank() -> {
                        droppedForeign++
                        null
                    }
                    !secretFree(row.id, row.text, row.context) -> {
                        droppedSecret++
                        null
                    }
                    else -> clampLesson(row)
                }
            }
        fun fenceGoals(rows: List<GoalEntry>): List<GoalEntry> =
            rows.mapNotNull { row ->
                when {
                    row.ownerUidHash != ownerHash -> {
                        droppedForeign++
                        null
                    }
                    row.id.isBlank() || row.title.isBlank() -> {
                        droppedForeign++
                        null
                    }
                    !secretFree(row.id, row.title, row.detail) -> {
                        droppedSecret++
                        null
                    }
                    else -> clampGoal(row)
                }
            }

        // ---- memories: by id, then by normalised text
        val memoryById = LinkedHashMap<String, MemoryEntry>()
        fun putMemory(row: MemoryEntry, side: String) {
            val existing = memoryById[row.id]
            if (existing == null) {
                memoryById[row.id] = row
                return
            }
            if (existing == row) return
            when {
                row.updatedAtMs > existing.updatedAtMs -> {
                    overwritten++
                    memoryById[row.id] = row
                }
                row.updatedAtMs < existing.updatedAtMs -> overwritten++
                else -> {
                    // Equal stamps, different content: deterministic
                    // winner (pinned first, then canonical content),
                    // named as a conflict either way.
                    val keepNew = when {
                        row.pinned != existing.pinned -> row.pinned
                        else -> canonicalMemory(row) >
                            canonicalMemory(existing)
                    }
                    conflicts += MemorySyncConflict(
                        kind = KIND_MEMORY,
                        entryId = row.id,
                        kept = if (keepNew) side else otherSide(side),
                        reason = "equal updatedAtMs, different content",
                    )
                    if (keepNew) memoryById[row.id] = row
                }
            }
        }
        fenceMemories(local.memories).forEach { putMemory(it, "local") }
        fenceMemories(remote.memories).forEach { putMemory(it, "remote") }
        val memoriesDeduped = memoryById.values
            .groupBy { MemoryToolStore.normalize(it.text) }
            .values.map { group ->
                if (group.size == 1) return@map group[0]
                deduped += group.size - 1
                val winner = group.maxWithOrNull(
                    compareBy<MemoryEntry> { it.updatedAtMs }
                        .thenBy { it.pinned }
                        .thenBy { canonicalMemory(it) },
                )!!
                winner.copy(
                    category = winner.category.ifBlank {
                        group.firstOrNull { it.category.isNotBlank() }
                            ?.category.orEmpty()
                    },
                    pinned = group.any { it.pinned },
                    createdAtMs = group.minOf { it.createdAtMs },
                    updatedAtMs = group.maxOf { it.updatedAtMs },
                )
            }

        // ---- lessons
        val lessonById = LinkedHashMap<String, LessonEntry>()
        fun putLesson(row: LessonEntry, side: String) {
            val existing = lessonById[row.id]
            if (existing == null) {
                lessonById[row.id] = row
                return
            }
            if (existing == row) return
            when {
                row.updatedAtMs > existing.updatedAtMs -> {
                    overwritten++
                    lessonById[row.id] = row
                }
                row.updatedAtMs < existing.updatedAtMs -> overwritten++
                else -> {
                    val keepNew = canonicalLesson(row) >
                        canonicalLesson(existing)
                    conflicts += MemorySyncConflict(
                        kind = KIND_LESSON,
                        entryId = row.id,
                        kept = if (keepNew) side else otherSide(side),
                        reason = "equal updatedAtMs, different content",
                    )
                    if (keepNew) lessonById[row.id] = row
                }
            }
        }
        fenceLessons(local.lessons).forEach { putLesson(it, "local") }
        fenceLessons(remote.lessons).forEach { putLesson(it, "remote") }
        val lessonsDeduped = lessonById.values
            .groupBy { MemoryToolStore.normalize(it.text) }
            .values.map { group ->
                if (group.size == 1) return@map group[0]
                deduped += group.size - 1
                val winner = group.maxWithOrNull(
                    compareBy<LessonEntry> { it.updatedAtMs }
                        .thenBy { canonicalLesson(it) },
                )!!
                winner.copy(
                    context = winner.context.ifBlank {
                        group.firstOrNull { it.context.isNotBlank() }
                            ?.context.orEmpty()
                    },
                    createdAtMs = group.minOf { it.createdAtMs },
                    updatedAtMs = group.maxOf { it.updatedAtMs },
                )
            }

        // ---- goals
        val goalById = LinkedHashMap<String, GoalEntry>()
        fun putGoal(row: GoalEntry, side: String) {
            val existing = goalById[row.id]
            if (existing == null) {
                goalById[row.id] = row
                return
            }
            if (existing == row) return
            when {
                row.updatedAtMs > existing.updatedAtMs -> {
                    overwritten++
                    goalById[row.id] = row
                }
                row.updatedAtMs < existing.updatedAtMs -> overwritten++
                else -> {
                    // A goal closed on one device at the same stamp
                    // another edited it stays closed; never silently
                    // resurrects to ACTIVE.
                    val keepNew = when {
                        (row.status == GoalStatus.ACTIVE) !=
                            (existing.status == GoalStatus.ACTIVE) ->
                            row.status != GoalStatus.ACTIVE
                        else -> canonicalGoal(row) >
                            canonicalGoal(existing)
                    }
                    conflicts += MemorySyncConflict(
                        kind = KIND_GOAL,
                        entryId = row.id,
                        kept = if (keepNew) side else otherSide(side),
                        reason = "equal updatedAtMs, different content",
                    )
                    if (keepNew) goalById[row.id] = row
                }
            }
        }
        fenceGoals(local.goals).forEach { putGoal(it, "local") }
        fenceGoals(remote.goals).forEach { putGoal(it, "remote") }
        val goalsDeduped = goalById.values
            .groupBy { MemoryToolStore.normalize(it.title) }
            .values.map { group ->
                if (group.size == 1) return@map group[0]
                deduped += group.size - 1
                val winner = group.maxWithOrNull(
                    compareBy<GoalEntry> { it.updatedAtMs }
                        .thenBy { it.status != GoalStatus.ACTIVE }
                        .thenBy { canonicalGoal(it) },
                )!!
                winner.copy(
                    detail = winner.detail.ifBlank {
                        group.firstOrNull { it.detail.isNotBlank() }
                            ?.detail.orEmpty()
                    },
                    createdAtMs = group.minOf { it.createdAtMs },
                    updatedAtMs = group.maxOf { it.updatedAtMs },
                )
            }

        // ---- caps (same ordering the store itself evicts by)
        val memories = memoriesDeduped
            .sortedWith(
                compareByDescending<MemoryEntry> { it.pinned }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxMemories.coerceAtLeast(0))
            .sortedBy { it.createdAtMs }
        val lessons = lessonsDeduped
            .sortedByDescending { it.updatedAtMs }
            .take(maxLessons.coerceAtLeast(0))
            .sortedBy { it.createdAtMs }
        val goals = goalsDeduped
            .sortedWith(
                compareBy<GoalEntry> { it.status.ordinal }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(maxGoals.coerceAtLeast(0))
        val cappedOut = (memoriesDeduped.size - memories.size) +
            (lessonsDeduped.size - lessons.size) +
            (goalsDeduped.size - goals.size)

        return MemorySyncMergeResult(
            merged = MemorySyncData(memories, lessons, goals),
            conflicts = conflicts,
            overwrittenCount = overwritten,
            dedupedCount = deduped,
            droppedSecretCount = droppedSecret,
            droppedForeignCount = droppedForeign,
            cappedOutCount = cappedOut,
            clampedFutureCount = clamped,
        )
    }

    private fun otherSide(side: String): String =
        if (side == "local") "remote" else "local"

    private fun canonicalMemory(e: MemoryEntry): String =
        listOf(e.text, e.category, e.pinned.toString(), e.id)
            .joinToString("\u0001")

    private fun canonicalLesson(e: LessonEntry): String =
        listOf(e.text, e.context, e.id).joinToString("\u0001")

    private fun canonicalGoal(e: GoalEntry): String =
        listOf(e.title, e.detail, e.status.name, e.id)
            .joinToString("\u0001")

    internal fun secretFree(vararg fields: String): Boolean =
        fields.all { field ->
            field.isBlank() || runCatching {
                MemoryToolStore.refuseSecrets(field, "memory")
            }.isSuccess
        }
}
