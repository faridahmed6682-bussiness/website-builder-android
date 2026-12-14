package com.farid.websitebuilder.health

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.keys.encryptedPrefs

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
class HealthStore(context: Context) {

    private val prefs: SharedPreferences = openPrefs(context.applicationContext)

    fun load(): HealthSnapshot = synchronized(LOCK) {
        val snapshot = HealthCodec.decode(prefs.getString(KEY_SNAPSHOT, null))
        // Guarded inside HealthGate: a stale load never regresses skips
        // that a newer in-memory run already established.
        HealthGate.update(snapshot)
        snapshot
    }

    fun save(snapshot: HealthSnapshot) {
        synchronized(LOCK) {
            prefs.edit().putString(KEY_SNAPSHOT, HealthCodec.encode(snapshot)).apply()
            HealthGate.update(snapshot)
        }
    }

    fun clear() {
        synchronized(LOCK) {
            prefs.edit().remove(KEY_SNAPSHOT).apply()
            HealthGate.update(HealthSnapshot(), force = true)
        }
    }

    /** 0 when no check has ever completed. */
    fun lastCheckedAtMs(): Long = load().checkedAtMs

    companion object {
        // Process-wide: every checker/worker/UI builds its own store
        // instance, so a per-instance lock serialised nothing.
        private val LOCK = Any()

        private const val KEY_SNAPSHOT = "snapshot_v1"
        private const val ENCRYPTED_FILE = "wba_health_encrypted"
        private const val PLAIN_FILE = "wba_health"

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
 * COORDINATOR HOOKS (this slice does not edit Router/Wiring/App):
 *  1. Prime once at startup so skips survive process death, e.g. in
 *     App.onCreate or Wiring.router(...):
 *         HealthStore(context).load()
 *  2. Schedule the periodic check next to it:
 *         HealthScheduler.schedule(context)
 *  3. Skip dead lanes in Router.chat's candidate loop, right after the
 *     existing model-park check
 *     (`if (cooldowns.isParked(modelParkId(candidate), clock())) continue`):
 *         if (HealthGate.isLaneSkipped(provider.id, clock())) continue
 *     Own keys need no extra hook: a DEAD verdict disables the key in
 *     KeyPool, a 429/403 parks it there, so KeyPoolKeySource already
 *     withholds them. [skippedKeyIds] exists for any future KeySource
 *     that does not go through KeyPool; key skip windows now mirror
 *     those pool parks exactly.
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
     * runs) must not regress lane skips. Partial runs keep the previous
     * `checkedAtMs`, so equal timestamps still update entry verdicts.
     * [force] is for an explicit clear only.
     */
    @Synchronized
    fun update(next: HealthSnapshot, force: Boolean = false) {
        if (force || next.checkedAtMs >= snapshot.checkedAtMs) {
            snapshot = next
        }
    }

    fun current(): HealthSnapshot = snapshot

    /** True while [providerId]'s keyless lane is health-skipped. */
    fun isLaneSkipped(
        providerId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = snapshot.entry(HealthEntry.laneId(providerId))
        ?.isSkipped(nowMs) == true

    fun skippedLaneIds(nowMs: Long = System.currentTimeMillis()): Set<String> =
        snapshot.skippedLaneIds(nowMs)

    fun skippedKeyIds(nowMs: Long = System.currentTimeMillis()): Set<String> =
        snapshot.skippedKeyIds(nowMs)
}
