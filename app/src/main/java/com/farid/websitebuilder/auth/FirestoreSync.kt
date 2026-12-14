package com.farid.websitebuilder.auth

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Preferences shared with the website through Firestore
 * `nexus_users/{uid}/settings/preferences` — the exact doc the site's
 * per-user key-pool code reads/writes (ownerUid / schemaVersion /
 * updatedAtMs / defaultModel / chainOverrides). [extras] carries any
 * other primitive fields found in the doc so app-only settings can ride
 * along without a schema change; the site merge-writes only its known
 * fields, so extras survive site writes, and this class merge-writes
 * too, so site fields survive app writes.
 */
data class SyncedPreferences(
    val defaultModel: String? = null,
    val chainOverrides: Map<String, String> = emptyMap(),
    val updatedAtMs: Long = 0L,
    val extras: Map<String, Any?> = emptyMap(),
)

/** Outcome of a [FirestoreSync.sync] round. Never an exception. */
sealed interface SyncOutcome {
    /** Cloud copy was newer (or no local copy); apply [prefs] locally. */
    data class Pulled(val prefs: SyncedPreferences) : SyncOutcome

    /** Local copy was newer and has been written to the cloud. */
    data class Pushed(val prefs: SyncedPreferences) : SyncOutcome

    /** Both sides already agree (same updatedAtMs). */
    data class UpToDate(val prefs: SyncedPreferences) : SyncOutcome

    /**
     * Sync cannot run at all: Firebase not configured in this build, or
     * nobody is signed in. Local preferences remain the source of truth.
     */
    data class Unavailable(val reason: String) : SyncOutcome

    /** Sync was attempted and failed (offline, rules, timeout...). */
    data class Failed(val message: String) : SyncOutcome
}

/** Pure validation / clamping rules for [FirestoreSync] (M1/L6). */
internal object FirestoreSyncRules {
    /** Firebase uids: no slashes, so a uid can never escape its tree. */
    private val UID_RE = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val EXTRA_KEY_RE = Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")

    const val SUPPORTED_SCHEMA_VERSION = 1
    const val MAX_SKEW_MS = 5 * 60_000L
    const val MAX_CHAIN_OVERRIDES = 50
    const val MAX_EXTRAS = 20
    const val MAX_FIELD_CHARS = 1024

    fun isValidUid(uid: String?): Boolean = uid != null && UID_RE.matches(uid)

    /** Future stamps (clock skew) win only up to a small skew (L6). */
    fun clampStamp(stampMs: Long, nowMs: Long): Long =
        stampMs.coerceIn(0L, nowMs + MAX_SKEW_MS)

    fun sanitizeChainOverrides(
        raw: Map<String, String>,
    ): Map<String, String> = raw.entries
        .filter { (k, v) ->
            k.isNotBlank() && k.length <= 128 && !k.startsWith("__") &&
                v.length <= MAX_FIELD_CHARS
        }
        .take(MAX_CHAIN_OVERRIDES)
        .associate { it.key to it.value }

    fun sanitizeExtras(raw: Map<String, Any?>): Map<String, Any?> =
        raw.entries
            .filter { (k, v) ->
                EXTRA_KEY_RE.matches(k) && !k.startsWith("__") &&
                    (v == null || v is Number || v is Boolean ||
                        (v is String && v.length <= MAX_FIELD_CHARS))
            }
            .take(MAX_EXTRAS)
            .associate { it.key to it.value }
}

/**
 * Preferences sync against the user's own Firestore tree. The
 * `nexus_users/{uid}` doc itself is never written (site invariant) —
 * only the `settings/preferences` doc under it. Every read checks the
 * doc's `ownerUid` against the caller's uid and treats a mismatch as
 * not-found, mirroring the server.
 *
 * Graceful failure is the contract: unconfigured Firebase, no uid,
 * offline, permission errors and timeouts all come back as failed
 * [Result] / [SyncOutcome.Unavailable] / [SyncOutcome.Failed]. Nothing
 * here throws, and nothing here blocks sign-in or chat — sync is a
 * background nicety, local prefs always work without it.
 */
class FirestoreSync(context: Context) {

    private val appContext: Context = context.applicationContext

    /** True when Firebase initialised in this build (google-services.json). */
    val isAvailable: Boolean
        get() {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                runCatching { FirebaseApp.initializeApp(appContext) }
            }
            return FirebaseApp.getApps(appContext).isNotEmpty()
        }

    /**
     * The uid sync may touch: ALWAYS the signed-in Firebase user's
     * (audit M1). A caller-supplied [requested] uid is only a
     * cross-check — a mismatch (or nobody signed in, or a malformed
     * uid that could escape `nexus_users/{uid}`) refuses.
     */
    private fun resolveUid(requested: String?): String? {
        if (!isAvailable) return null
        val authUid = runCatching {
            FirebaseAuth.getInstance().currentUser?.uid
        }.getOrNull() ?: return null
        if (!FirestoreSyncRules.isValidUid(authUid)) return null
        val clean = requested?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && clean != authUid) return null
        return authUid
    }

    private sealed interface PullResult {
        data object NoDoc : PullResult
        data object OwnerMismatch : PullResult
        data class Prefs(val prefs: SyncedPreferences) : PullResult
    }

    private suspend fun pullInternal(uid: String): Result<PullResult> {
        val result = runCatching {
            val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                preferencesRef(uid).get().awaitTask()
            } ?: throw IllegalStateException("Preferences sync timed out.")
            if (!snapshot.exists()) return@runCatching PullResult.NoDoc
            val data = snapshot.data ?: return@runCatching PullResult.NoDoc
            // A doc stamped for another uid is NOT "no cloud copy":
            // sync must refuse to push over it (audit M1).
            if (data["ownerUid"] != uid) return@runCatching PullResult.OwnerMismatch
            val schema = (data["schemaVersion"] as? Number)?.toInt() ?: 1
            if (schema > FirestoreSyncRules.SUPPORTED_SCHEMA_VERSION) {
                throw IllegalStateException(
                    "Cloud preferences use a newer schema (v$schema); not touching them.",
                )
            }
            val now = System.currentTimeMillis()
            PullResult.Prefs(
                SyncedPreferences(
                    defaultModel = (data["defaultModel"] as? String)
                        ?.take(FirestoreSyncRules.MAX_FIELD_CHARS),
                    chainOverrides = FirestoreSyncRules.sanitizeChainOverrides(
                        (data["chainOverrides"] as? Map<*, *>)
                            ?.entries
                            ?.mapNotNull { (key, value) ->
                                val k = key as? String ?: return@mapNotNull null
                                val v = value as? String ?: return@mapNotNull null
                                k to v
                            }
                            ?.toMap()
                            ?: emptyMap(),
                    ),
                    updatedAtMs = FirestoreSyncRules.clampStamp(
                        (data["updatedAtMs"] as? Number)?.toLong() ?: 0L,
                        now,
                    ),
                    extras = FirestoreSyncRules.sanitizeExtras(
                        data.filterKeys { it !in KNOWN_FIELDS },
                    ),
                ),
            )
        }
        // runCatching also catches caller cancellation; that must
        // propagate, not come back as a sync failure.
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    /**
     * Read the cloud preferences for the signed-in user. [uid] is a
     * cross-check only (see [resolveUid]). Success with null means
     * "no cloud copy yet" (first sign-in) — an ownerUid-mismatched
     * doc is a FAILURE, never null, so callers cannot mistake it for
     * absence and push over it.
     */
    suspend fun pull(uid: String?): Result<SyncedPreferences?> {
        if (!isAvailable) {
            return Result.failure(IllegalStateException(NOT_CONFIGURED_REASON))
        }
        val cleanUid = resolveUid(uid)
            ?: return Result.failure(IllegalStateException("Not signed in."))
        return pullInternal(cleanUid).mapCatching { pull ->
            when (pull) {
                PullResult.NoDoc -> null
                PullResult.OwnerMismatch -> throw IllegalStateException(
                    "Cloud preferences belong to a different account; refusing to sync.",
                )
                is PullResult.Prefs -> pull.prefs
            }
        }
    }

    /**
     * Merge-write [prefs] to the cloud, stamped with the current time
     * (clamped against future skew). Runs in a transaction that
     * re-checks `ownerUid` on the existing doc, so a mismatched doc
     * is never overwritten (M1). `mergeFields` replaces
     * `chainOverrides` wholesale, so removals propagate instead of
     * resurrecting from a deep merge (L6). A null
     * [SyncedPreferences.defaultModel] is omitted (merge cannot clear
     * a field), so clearing the default model stays local-only until
     * a non-null value is pushed. Note: transactions do not queue
     * offline like plain writes — an offline push fails and the next
     * sync retries; local prefs remain the source of truth.
     */
    suspend fun push(uid: String?, prefs: SyncedPreferences): Result<SyncedPreferences> {
        if (!isAvailable) {
            return Result.failure(IllegalStateException(NOT_CONFIGURED_REASON))
        }
        val cleanUid = resolveUid(uid)
            ?: return Result.failure(IllegalStateException("Not signed in."))
        val now = System.currentTimeMillis()
        // Never stamp older than the copy being pushed (device clock
        // behind the site's), but never far in the future either (L6).
        val stamped = prefs.copy(
            chainOverrides = FirestoreSyncRules.sanitizeChainOverrides(
                prefs.chainOverrides,
            ),
            extras = FirestoreSyncRules.sanitizeExtras(prefs.extras),
            updatedAtMs = FirestoreSyncRules.clampStamp(
                maxOf(now, prefs.updatedAtMs),
                now,
            ),
        )
        val result = runCatching {
            val fields = LinkedHashMap<String, Any>()
            fields["ownerUid"] = cleanUid
            fields["schemaVersion"] = FirestoreSyncRules.SUPPORTED_SCHEMA_VERSION
            fields["updatedAtMs"] = stamped.updatedAtMs
            stamped.defaultModel?.let {
                fields["defaultModel"] =
                    it.take(FirestoreSyncRules.MAX_FIELD_CHARS)
            }
            fields["chainOverrides"] = stamped.chainOverrides
            for ((key, value) in stamped.extras) {
                if (key !in KNOWN_FIELDS && value != null) fields[key] = value
            }
            val ref = preferencesRef(cleanUid)
            withTimeoutOrNull(TIMEOUT_MS) {
                FirebaseFirestore.getInstance().runTransaction { transaction ->
                    val existing = transaction.get(ref)
                    if (existing.exists() &&
                        existing.getString("ownerUid") != cleanUid
                    ) {
                        throw IllegalStateException(
                            "Cloud preferences belong to a different " +
                                "account; refusing to overwrite.",
                        )
                    }
                    val schema = existing.getLong("schemaVersion")?.toInt() ?: 1
                    if (existing.exists() &&
                        schema > FirestoreSyncRules.SUPPORTED_SCHEMA_VERSION
                    ) {
                        throw IllegalStateException(
                            "Cloud preferences use a newer schema (v$schema).",
                        )
                    }
                    transaction.set(
                        ref,
                        fields,
                        SetOptions.mergeFields(fields.keys.toList()),
                    )
                    stamped
                }.awaitTask()
            } ?: throw IllegalStateException("Preferences sync timed out.")
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    /**
     * One last-write-wins round against [local]: pull, compare
     * `updatedAtMs` (both clamped), push only when local is strictly
     * newer. With no cloud copy, a local copy that has ever been
     * edited (updatedAtMs > 0) is pushed; a pristine local copy
     * stays local. An ownerUid-mismatched cloud doc refuses the
     * whole round — it is never pushed over (M1).
     */
    suspend fun sync(uid: String?, local: SyncedPreferences): SyncOutcome {
        if (!isAvailable) return SyncOutcome.Unavailable(NOT_CONFIGURED_REASON)
        val cleanUid = resolveUid(uid)
            ?: return SyncOutcome.Unavailable("Not signed in.")
        val pull = pullInternal(cleanUid).getOrElse { error ->
            return SyncOutcome.Failed(error.message ?: "Preferences sync failed.")
        }
        val cloud = when (pull) {
            PullResult.NoDoc -> null
            PullResult.OwnerMismatch -> return SyncOutcome.Failed(
                "Cloud preferences belong to a different account; refusing to sync.",
            )
            is PullResult.Prefs -> pull.prefs
        }
        val localStamp = FirestoreSyncRules.clampStamp(
            local.updatedAtMs,
            System.currentTimeMillis(),
        )
        return when {
            cloud == null -> {
                if (localStamp > 0L) {
                    push(cleanUid, local).fold(
                        onSuccess = { SyncOutcome.Pushed(it) },
                        onFailure = {
                            SyncOutcome.Failed(it.message ?: "Preferences sync failed.")
                        },
                    )
                } else {
                    SyncOutcome.UpToDate(local)
                }
            }
            cloud.updatedAtMs > localStamp -> SyncOutcome.Pulled(cloud)
            localStamp > cloud.updatedAtMs -> push(cleanUid, local).fold(
                onSuccess = { SyncOutcome.Pushed(it) },
                onFailure = {
                    SyncOutcome.Failed(it.message ?: "Preferences sync failed.")
                },
            )
            else -> SyncOutcome.UpToDate(cloud)
        }
    }

    private fun preferencesRef(uid: String): DocumentReference =
        FirebaseFirestore.getInstance()
            .collection("nexus_users").document(uid)
            .collection("settings").document("preferences")

    companion object {
        private const val TIMEOUT_MS = 15_000L

        private const val NOT_CONFIGURED_REASON =
            "Cloud sync is not set up in this build (google-services.json missing)."

        private val KNOWN_FIELDS = setOf(
            "ownerUid",
            "schemaVersion",
            "updatedAtMs",
            "defaultModel",
            "chainOverrides",
        )
    }
}

/**
 * Await a Play Services [Task] without the
 * kotlinx-coroutines-play-services dependency (not in the build).
 */
private suspend fun <T> Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) {
                cont.resumeWithException(IllegalStateException("The operation was cancelled."))
            }
        }
    }
