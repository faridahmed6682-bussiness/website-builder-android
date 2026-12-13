package com.farid.websitebuilder.auth

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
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
     * Read the cloud preferences for [uid]. Success with null means "no
     * cloud copy yet" (first sign-in) — not an error.
     */
    suspend fun pull(uid: String?): Result<SyncedPreferences?> {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(IllegalStateException("Not signed in."))
        if (!isAvailable) {
            return Result.failure(IllegalStateException(NOT_CONFIGURED_REASON))
        }
        val result = runCatching {
            val snapshot = withTimeoutOrNull(TIMEOUT_MS) {
                preferencesRef(cleanUid).get().awaitTask()
            } ?: throw IllegalStateException("Preferences sync timed out.")
            if (!snapshot.exists()) return@runCatching null
            val data = snapshot.data ?: return@runCatching null
            // A doc stamped for another uid is treated as not-found,
            // exactly like the server's readPreferences.
            if (data["ownerUid"] != cleanUid) return@runCatching null
            SyncedPreferences(
                defaultModel = data["defaultModel"] as? String,
                chainOverrides = (data["chainOverrides"] as? Map<*, *>)
                    ?.entries
                    ?.mapNotNull { (key, value) ->
                        val k = key as? String ?: return@mapNotNull null
                        val v = value as? String ?: return@mapNotNull null
                        k to v
                    }
                    ?.toMap()
                    ?: emptyMap(),
                updatedAtMs = (data["updatedAtMs"] as? Number)?.toLong() ?: 0L,
                extras = data.filterKeys { it !in KNOWN_FIELDS }
                    .filterValues { it == null || it is String || it is Number || it is Boolean },
            )
        }
        // runCatching also catches caller cancellation; that must
        // propagate, not come back as a sync failure.
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    /**
     * Merge-write [prefs] to the cloud, stamped with the current time.
     * Returns the stamped copy on success. A null [SyncedPreferences.defaultModel]
     * is omitted (merge cannot clear a field), so clearing the default
     * model stays a local-only change until a non-null value is pushed.
     *
     * Note: Firestore queues writes offline; a timeout here means "not
     * confirmed yet", and the queued write may still land later. That is
     * safe for last-write-wins because the stamp travels with the write.
     */
    suspend fun push(uid: String?, prefs: SyncedPreferences): Result<SyncedPreferences> {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(IllegalStateException("Not signed in."))
        if (!isAvailable) {
            return Result.failure(IllegalStateException(NOT_CONFIGURED_REASON))
        }
        // Never stamp older than the copy being pushed: with a device
        // clock behind the site's, stamping "now" could land below the
        // cloud copy sync() just compared against, and the next sync
        // would pull the cloud copy back over this push.
        val stamped = prefs.copy(
            updatedAtMs = maxOf(System.currentTimeMillis(), prefs.updatedAtMs),
        )
        val result = runCatching {
            // Firestore's set() takes Map<String, Object>: values must be
            // non-null Any, so null extras are skipped (merge keeps any
            // existing cloud value for those keys).
            val fields = LinkedHashMap<String, Any>()
            fields["ownerUid"] = cleanUid
            fields["schemaVersion"] = 1
            fields["updatedAtMs"] = stamped.updatedAtMs
            stamped.defaultModel?.let { fields["defaultModel"] = it }
            fields["chainOverrides"] = stamped.chainOverrides
            for ((key, value) in stamped.extras) {
                if (key !in KNOWN_FIELDS && value != null) fields[key] = value
            }
            withTimeoutOrNull(TIMEOUT_MS) {
                preferencesRef(cleanUid)
                    .set(fields, SetOptions.merge())
                    .awaitTask()
            } ?: throw IllegalStateException("Preferences sync timed out.")
            stamped
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return result
    }

    /**
     * One last-write-wins round against [local]: pull, compare
     * `updatedAtMs`, push only when local is strictly newer. With no
     * cloud copy, a local copy that has ever been edited
     * (updatedAtMs > 0) is pushed; a pristine local copy stays local.
     */
    suspend fun sync(uid: String?, local: SyncedPreferences): SyncOutcome {
        if (uid.isNullOrBlank()) return SyncOutcome.Unavailable("Not signed in.")
        if (!isAvailable) return SyncOutcome.Unavailable(NOT_CONFIGURED_REASON)
        val cloud = pull(uid).getOrElse { error ->
            return SyncOutcome.Failed(error.message ?: "Preferences sync failed.")
        }
        return when {
            cloud == null -> {
                if (local.updatedAtMs > 0L) {
                    push(uid, local).fold(
                        onSuccess = { SyncOutcome.Pushed(it) },
                        onFailure = { SyncOutcome.Failed(it.message ?: "Preferences sync failed.") },
                    )
                } else {
                    SyncOutcome.UpToDate(local)
                }
            }
            cloud.updatedAtMs > local.updatedAtMs -> SyncOutcome.Pulled(cloud)
            local.updatedAtMs > cloud.updatedAtMs -> push(uid, local).fold(
                onSuccess = { SyncOutcome.Pushed(it) },
                onFailure = { SyncOutcome.Failed(it.message ?: "Preferences sync failed.") },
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
