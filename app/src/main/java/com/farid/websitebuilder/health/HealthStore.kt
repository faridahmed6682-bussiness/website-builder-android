package com.farid.websitebuilder.health

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.net.Providers

/**
 * Last health-check results, persisted across process death so the
 * auto-skip gate and the status screen work before the next check runs.
 *
 * The snapshot contains NO secrets (masked hints, group labels, status
 * codes, timings — see [HealthEntry]), so plain prefs would be safe; it
 * still uses the same Keystore-backed encrypted prefs as the key stores
 * because group labels are often Gmail addresses. If the Keystore is
 * unavailable (rare, seen on some OEM ROMs after lock-screen changes),
 * it falls back to plain prefs rather than crashing a background worker —
 * acceptable precisely because nothing secret is stored here.
 */
class HealthStore internal constructor(
    private val prefsProvider: () -> SharedPreferences,
) {
    // Via a factory so the stored lambda captures only the
    // application context, never an Activity.
    constructor(context: Context) : this(prefsProviderFor(context))

    // Resolved per access, like KeyStore/KeyPool: the ESP cache
    // may swap a memory-only/read-failed instance for a recovered
    // one, and a captured instance would keep reading/writing the
    // broken fallback for the life of this store.
    private val prefs: SharedPreferences get() = prefsProvider()

    fun load(): HealthSnapshot = loadOrNull() ?: HealthSnapshot()

    /**
     * Stored snapshot, or null when the load FAILED (ESP decrypt
     * throw, or a present-but-undecodable row) as opposed to no
     * snapshot being stored yet (empty snapshot). Merge-and-save
     * callers (ApiHealthChecker) must use this and skip the
     * persist on null: merging from the empty failure snapshot
     * and saving overwrote the stored verdicts/throttles with a
     * partial run on a transient read failure. The gate is only
     * updated on a successful read, so a failed load cannot
     * regress skips a newer run established. Never throws: a
     * decrypt failure must not crash the worker, the status
     * screen's init, or app-start priming.
     */
    fun loadOrNull(): HealthSnapshot? = synchronized(LOCK) {
        val raw = runCatching { prefs.getString(KEY_SNAPSHOT, null) }
            .getOrElse { return null }
        val snapshot = HealthCodec.decodeOrNull(raw) ?: return null
        // Guarded inside HealthGate: a stale load never regresses skips
        // that a newer in-memory run already established.
        HealthGate.update(snapshot)
        snapshot
    }

    /**
     * Persist [snapshot] and prime the gate. With
     * [persist] = false the stored snapshot is left untouched
     * and the probed verdicts are MERGED into the gate's held
     * snapshot — the load-failed path, where this run merged
     * from an empty base: writing it would erase the stored
     * snapshot, and swapping it into the gate wholesale erased
     * lane skips the gate already held for lanes this run did
     * not probe.
     */
    fun save(snapshot: HealthSnapshot, persist: Boolean = true) {
        synchronized(LOCK) {
            if (persist) {
                // Guarded: a failed persist must not abort the
                // run that produced these verdicts. The in-memory
                // gate still takes them, so lane skipping works
                // for this process even if the write was lost.
                runCatching {
                    prefs.edit()
                        .putString(
                            KEY_SNAPSHOT,
                            HealthCodec.encode(snapshot),
                        )
                        .apply()
                }
                HealthGate.update(snapshot)
            } else {
                HealthGate.merge(snapshot)
            }
        }
    }

    companion object {
        // Process-wide: every checker/worker/UI builds its own store
        // instance, so a per-instance lock serialised nothing.
        private val LOCK = Any()

        internal const val KEY_SNAPSHOT = "snapshot_v1"
        private const val ENCRYPTED_FILE = "wba_health_encrypted"
        private const val PLAIN_FILE = "wba_health"

        private fun prefsProviderFor(
            context: Context,
        ): () -> SharedPreferences {
            val appContext = context.applicationContext
            return { openPrefs(appContext) }
        }

        private fun openPrefs(appContext: Context): SharedPreferences =
            try {
                encryptedPrefs(appContext, ENCRYPTED_FILE)
            } catch (e: Exception) {
                // No secret is stored here; plain prefs beat no health gate.
                appContext.getSharedPreferences(PLAIN_FILE, Context.MODE_PRIVATE)
            }
    }
}

/**
 * In-memory auto-skip gate the Router consults. Context-free and
 * lock-free (single volatile snapshot swap) so it can be read on the
 * candidate-building hot path.
 *
 * Wiring (already in place): primed at startup via
 * `HealthStore(context).load()`, periodic check via
 * `HealthScheduler.schedule(context)`, and Router's candidate loop
 * consults [HealthGate.isLaneSkipped]. Own keys need no extra hook:
 * a DEAD verdict disables the key in KeyPool, a 429/403 parks it
 * there, so KeyPoolKeySource already withholds them; key skip
 * windows mirror those pool parks exactly.
 *
 * REQUIRED Router contract (net slice): the gate is advisory, never a
 * hard block. A models-endpoint verdict does not prove chat is dead,
 * so when honouring the gate would leave NO candidate to attempt —
 * or for the user's explicit model pick — the Router must still try
 * the skipped lane(s) (fail open) rather than fail the turn.
 */
object HealthGate {
    @Volatile
    private var snapshot: HealthSnapshot = HealthSnapshot()

    /**
     * Swap in [next] unless it is older than what the gate already
     * holds: a stale [HealthStore.load] (or a losing race between two
     * runs) must not regress lane skips. Partial/cap-deferred runs
     * keep the previous `checkedAtMs` but stamp `lastRunAtMs`, and
     * equal timestamps still update entry verdicts.
     */
    @Synchronized
    fun update(next: HealthSnapshot) {
        // Compare by last run too (M-3): cap-deferred runs keep the
        // old full-sweep stamp but carry newer entry verdicts.
        val nextStamp = maxOf(next.lastRunAtMs, next.checkedAtMs)
        val heldStamp = maxOf(snapshot.lastRunAtMs, snapshot.checkedAtMs)
        if (nextStamp >= heldStamp) {
            snapshot = next
        }
    }

    /**
     * Merge a partial run's probed entries into the held
     * snapshot (load-failed path: the run merged from an empty
     * base, so [next] holds only what it probed). Held entries
     * the run did not probe — lane skips above all — survive;
     * a probed entry replaces the held one only when it is at
     * least as fresh, so an unstamped local-failure UNKNOWN
     * cannot clear a held skip. Stamps only move forward.
     */
    @Synchronized
    internal fun merge(next: HealthSnapshot) {
        val byId = LinkedHashMap<String, HealthEntry>()
        snapshot.entries.forEach { byId[it.id] = it }
        for (entry in next.entries) {
            val held = byId[entry.id]
            if (held == null || entry.checkedAtMs >= held.checkedAtMs) {
                byId[entry.id] = entry
            }
        }
        snapshot = HealthSnapshot(
            entries = byId.values.toList(),
            checkedAtMs = maxOf(snapshot.checkedAtMs, next.checkedAtMs),
            lastRunAtMs = maxOf(snapshot.lastRunAtMs, next.lastRunAtMs),
        )
    }

    /** Test isolation: the gate is process-wide. */
    @Synchronized
    internal fun clearForTest() {
        snapshot = HealthSnapshot()
    }

    /**
     * True while [providerId]'s keyless lane is health-skipped.
     * The site-free proxy lane is EXEMPT, always: one probe
     * verdict on `GET /api/free/models` must never defer all 23
     * server lanes (an unauthenticated probe once read the
     * proxy's auth 401 as DEAD and skipped them for 1 h behind
     * direct Kilo; the probe is authenticated now and a
     * site-free 401 classifies UNKNOWN with no window — this
     * exemption is the second line of defence, and it also
     * neutralises a skip window already stored by the old bug
     * without waiting for the next check). Real-call parks in
     * the Router (per-lane, plus the short provider-scoped
     * auth/busy park) remain the authority for site-free.
     */
    fun isLaneSkipped(
        providerId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = providerId != Providers.SITE_FREE.id &&
        snapshot.entry(HealthEntry.laneId(providerId))
            ?.isSkipped(nowMs) == true
}
