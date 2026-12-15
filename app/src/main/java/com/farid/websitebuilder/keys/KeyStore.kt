package com.farid.websitebuilder.keys

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * On-device API-key storage (slice S3).
 *
 * Keys the user enters on their own phone live only here, in
 * Keystore-backed [EncryptedSharedPreferences] (AES-256-GCM value
 * encryption, AES-256-SIV key encryption). Nothing in this file logs,
 * and no API returns a full key except [KeyStore.keyValue], which exists
 * solely so the call path / key tester can use the key. Every list or
 * display surface gets [MaskedKey] (provider-prefix hint only, mirroring
 * the website's key-pool hint rule — see findings R2).
 *
 * Provider ids match the website pool doc ids: gemini / groq /
 * openrouter, plus "custom" for any other OpenAI-compatible key the
 * user pastes (Android-only; the website pool has no custom provider).
 * "jina" is not a model provider at all: it is the OPTIONAL Jina AI
 * reader key for the web_fetch fallback (core/Wiring). web_fetch works
 * free with no Jina key; a stored one only raises the reader's rate
 * limit, so it must never count as a usable model key anywhere.
 */
enum class KeyProvider(val id: String, val displayName: String) {
    GEMINI("gemini", "Gemini"),
    GROQ("groq", "Groq"),
    OPENROUTER("openrouter", "OpenRouter"),
    JINA("jina", "Jina AI"),
    CUSTOM("custom", "Custom");

    companion object {
        fun fromId(id: String?): KeyProvider? =
            entries.firstOrNull { it.id == id?.trim()?.lowercase() }
    }
}

/** Safe-to-display view of a stored key. Never carries the key value. */
data class MaskedKey(
    val id: String,
    val provider: KeyProvider,
    /** Provider prefix only, e.g. "AIza" / "gsk_" — no secret chars. */
    val hint: String,
    /** Gmail / account / project label used for interleaved rotation. */
    val group: String,
    val label: String,
    val addedAtMs: Long,
    val disabled: Boolean,
) {
    /** Masked form for UI: hint + bullets. The full key is never shown. */
    val masked: String get() = "$hint••••••••"
}

/** Full record. Internal: [value] must never be logged or displayed. */
internal data class StoredKey(
    val id: String,
    val provider: KeyProvider,
    val value: String,
    val group: String,
    val label: String,
    val addedAtMs: Long,
    val disabled: Boolean,
    /**
     * Hash of the account uid this key belongs to (never the uid
     * itself in the row), or "" when unbound: entered while signed
     * out, or a legacy pre-scoping row. Unbound keys are CLAIMED by
     * the next account that signs in — never quarantined as another
     * account's (audit H2).
     */
    val ownerUidHash: String = "",
) {
    // Redacted so an accidental toString()/log can never leak the value.
    override fun toString(): String =
        "StoredKey(id=$id, provider=${provider.id}, " +
            "hint=${KeyCodec.hintFor(provider, value)}••••, disabled=$disabled)"

    fun masked(): MaskedKey = MaskedKey(
        id = id,
        provider = provider,
        hint = KeyCodec.hintFor(provider, value),
        group = group,
        label = label,
        addedAtMs = addedAtMs,
        disabled = disabled,
    )
}

sealed interface AddKeyResult {
    data class Added(val key: MaskedKey) : AddKeyResult
    data class Exists(val key: MaskedKey) : AddKeyResult

    /** Prefix not recognised and no default provider was given. */
    data class Unrecognized(val hint: String) : AddKeyResult

    /** Recognised/forced provider but the value is malformed, or pool full. */
    data class Invalid(val hint: String, val reason: String) : AddKeyResult
}

data class BulkAddResult(
    val results: List<AddKeyResult>,
    /** Tokens dropped by the per-paste cap (not attempted). */
    val truncated: Int = 0,
    /** Tokens whose recognised prefix overrode the chosen provider. */
    val prefixOverrides: Int = 0,
    /** Paste exceeded the input-char cap and was cut before parsing. */
    val inputTruncated: Boolean = false,
    /** Distinct Gmail/group labels among added/already-saved keys. */
    val groupCount: Int = 0,
) {
    val added: Int get() = results.count { it is AddKeyResult.Added }
    val exists: Int get() = results.count { it is AddKeyResult.Exists }
    val unrecognized: Int get() = results.count { it is AddKeyResult.Unrecognized }
    val invalid: Int get() = results.count { it is AddKeyResult.Invalid }
}

/**
 * Outcome of binding the on-device key pool to a signed-in account.
 *
 * Audit H2: a different account's keys are QUARANTINED, never
 * deleted — they move to `q:<uidHash>:<id>` rows and are restored
 * automatically when that account signs in again. Callers MUST
 * surface [notice] (AuthManager publishes it; MainActivity should
 * toast it — see wiring note in AuthManager) so the move is never
 * silent.
 */
data class AccountScopeResult(
    val outcome: Outcome,
    /** Previous account's keys moved to quarantine (not deleted). */
    val quarantined: Int = 0,
    /** This account's quarantined keys restored to the active pool. */
    val restored: Int = 0,
    /** Unbound (signed-out / legacy) keys claimed by this account. */
    val claimedUnbound: Int = 0,
    /** Undecodable rows quarantined under bad: (pass-5 L3). */
    val corruptDropped: Int = 0,
    /** Oldest quarantined rows evicted over the total cap (M9). */
    val quarantineEvicted: Int = 0,
    /** This account's keys left quarantined over the provider cap (M9). */
    val restoreSkipped: Int = 0,
) {
    enum class Outcome {
        /** Bound to this account (quarantine/restore may have run). */
        BOUND,

        /** Storage failed: pool left unscoped, key use is blocked. */
        FAILED,
    }

    val isBound: Boolean get() = outcome == Outcome.BOUND

    /** User notice, or null when nothing worth saying happened. */
    fun notice(): String? = when {
        outcome == Outcome.FAILED ->
            "Keys could not be linked to this account — " +
                "key use has been disabled for safety. " +
                "Sign in again and try again."
        quarantined > 0 || restored > 0 || claimedUnbound > 0 ||
            corruptDropped > 0 || quarantineEvicted > 0 ||
            restoreSkipped > 0 -> buildString {
            if (quarantined > 0) {
                append(
                    "Previous account keys kept separately (not deleted): " +
                        "$quarantined — they will return when you sign in to that " +
                        "account again. ",
                )
            }
            if (restored > 0) append("Your previous keys have been restored: $restored. ")
            if (claimedUnbound > 0) {
                append(
                    "Keys added while signed out have been linked to " +
                        "this account: $claimedUnbound. ",
                )
            }
            if (restoreSkipped > 0) {
                append(
                    "Keys still kept separately because the limit is " +
                        "full: $restoreSkipped. ",
                )
            }
            if (quarantineEvicted > 0) {
                append(
                    "Oldest separately-kept keys deleted to make room: " +
                        "$quarantineEvicted. ",
                )
            }
            if (corruptDropped > 0) {
                // Not always "kept": past the quarantine cap (or a
                // non-string row) the row is dropped, so do not
                // promise it survives.
                append(
                    "Unreadable keys were set aside: $corruptDropped.",
                )
            }
        }.trim()
        else -> null
    }

    /** Legacy alias for [notice]. */
    fun noticeBn(): String? = notice()
}

/**
 * Shared factory so every keys-slice store uses identical encryption.
 *
 * Instances are cached per file for the process: several KeyStore /
 * KeyPool instances exist at once (App, Keys screen, health checker),
 * and creating EncryptedSharedPreferences for the same file
 * concurrently races its keyset initialisation, besides hitting the
 * keystore on every construction. The cache holds the application
 * context only (through the prefs), never an Activity.
 */
private val encryptedPrefsCache = HashMap<String, SharedPreferences>()
private val encryptedPrefsResetFiles = HashSet<String>()
private val encryptedPrefsMemoryFiles = HashSet<String>()
private val encryptedPrefsReadFailedFiles = HashSet<String>()
private val encryptedPrefsLastRetryMs = HashMap<String, Long>()

/** Minimum gap between ESP re-creation attempts for a broken file. */
private const val ESP_RETRY_INTERVAL_MS = 30_000L

/** True when [fileName] had to be reset / fell back to memory (M3). */
internal fun encryptedPrefsWasReset(fileName: String): Boolean =
    synchronized(encryptedPrefsCache) { fileName in encryptedPrefsResetFiles }

/**
 * True when [fileName] is backed by process memory only: writes
 * appear to succeed but vanish on process death. Callers must warn
 * and refuse key adds instead of silently losing them (audit M3).
 */
internal fun encryptedPrefsIsMemoryOnly(fileName: String): Boolean =
    synchronized(encryptedPrefsCache) { fileName in encryptedPrefsMemoryFiles }

/** Record a read-time decrypt failure as a reset so UI can warn (M3). */
internal fun encryptedPrefsMarkReset(fileName: String) {
    synchronized(encryptedPrefsCache) {
        encryptedPrefsResetFiles += fileName
        // A read-time decrypt failure may be transient (keystore
        // busy/locked): the next access after the retry interval
        // re-creates the ESP instance instead of reading-as-empty
        // for the life of the process (audit M6).
        encryptedPrefsReadFailedFiles += fileName
    }
}

/** UI acknowledged the reset warning; stop warning forever (M6). */
internal fun encryptedPrefsAcknowledgeReset(fileName: String) {
    synchronized(encryptedPrefsCache) { encryptedPrefsResetFiles -= fileName }
}

private fun createEncryptedPrefs(context: Context, fileName: String): SharedPreferences {
    val masterKey = MasterKey.Builder(context.applicationContext)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    return EncryptedSharedPreferences.create(
        context.applicationContext,
        fileName,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}

/**
 * Never throws (audit M3) and NEVER deletes the prefs file
 * (pass-5 H1): ESP creation can fail transiently (keystore locked /
 * busy right after reboot or restore, master key temporarily
 * unavailable) exactly as easily as from true corruption, and two
 * immediate retries cannot tell them apart — deleting on first
 * failure destroyed the whole key pool / pairing before the
 * throttled-retry machinery ever got a chance. Instead: retry
 * creation once, then fall back to in-memory prefs for the process
 * with the file left untouched on disk. The throttled retry (M6)
 * re-creates the ESP later; on recovery, memory-only writes are
 * migrated into it before the swap (pass-5 M8) and the
 * reset/read-failed flags clear, so nothing written meanwhile
 * vanishes and the warning does not nag forever. Nothing is ever
 * written in plaintext; [encryptedPrefsWasReset] lets the UI warn
 * and [encryptedPrefsIsMemoryOnly] lets it refuse adds that would
 * silently vanish. (security-crypto 1.1.0-alpha06 is deprecated;
 * migrating off ESP is a separate, larger change.)
 */
internal fun encryptedPrefs(context: Context, fileName: String): SharedPreferences =
    synchronized(encryptedPrefsCache) {
        val cached = encryptedPrefsCache[fileName]
        val broken = cached != null &&
            (fileName in encryptedPrefsMemoryFiles ||
                fileName in encryptedPrefsReadFailedFiles)
        if (cached != null && !broken) {
            cached
        } else if (cached != null && !espRetryDueLocked(fileName)) {
            cached
        } else {
            // First creation, or a throttled retry of a memory-only /
            // read-failed file (audit M6): a transient keystore
            // failure must not make keys un-addable until restart.
            // Retry NEVER deletes the file when a cached instance
            // exists — the rows may still be recoverable.
            encryptedPrefsLastRetryMs[fileName] = System.currentTimeMillis()
            val created = runCatching { createEncryptedPrefs(context, fileName) }
                .recoverCatching { createEncryptedPrefs(context, fileName) }
                .getOrNull()
            when {
                created != null && cached is MemoryPrefs -> {
                    // Recovery (pass-5 M8): migrate memory-only
                    // writes (pairing, disable verdicts, parks)
                    // into the real ESP BEFORE swapping, or they
                    // vanish silently. If the ESP cannot be read
                    // or the migration commit fails, stay on
                    // memory and retry later — never lose writes
                    // to claim recovery.
                    if (migrateMemoryPrefs(cached, created)) {
                        encryptedPrefsCache[fileName] = created
                        encryptedPrefsMemoryFiles -= fileName
                        encryptedPrefsReadFailedFiles -= fileName
                        encryptedPrefsResetFiles -= fileName
                        created
                    } else {
                        cached
                    }
                }
                created != null -> {
                    encryptedPrefsCache[fileName] = created
                    encryptedPrefsMemoryFiles -= fileName
                    if (cached != null) {
                        // Read-failed ESP replaced: clear the flags
                        // only once reads actually work again
                        // (pass-5 M8), else keep warning + retrying.
                        if (runCatching { created.all }.isSuccess) {
                            encryptedPrefsReadFailedFiles -= fileName
                            encryptedPrefsResetFiles -= fileName
                        }
                    }
                    created
                }
                cached != null -> cached
                else -> {
                    // Pass-5 H1: first-creation failure must NOT
                    // delete the file — a transient keystore
                    // failure would wipe every key. Memory-only
                    // fallback; the throttled retry recovers the
                    // intact file later.
                    encryptedPrefsResetFiles += fileName
                    encryptedPrefsMemoryFiles += fileName
                    val fallback = MemoryPrefs()
                    encryptedPrefsCache[fileName] = fallback
                    fallback
                }
            }
        }
    }

private fun espRetryDueLocked(fileName: String): Boolean {
    val last = encryptedPrefsLastRetryMs[fileName] ?: return true
    return System.currentTimeMillis() - last >= ESP_RETRY_INTERVAL_MS
}

/**
 * Merge memory-only writes into a recovered ESP (pass-5 M8).
 * Memory entries are the NEWER writes (pairing stored, verdicts,
 * parks recorded while the file was unreadable), so they win over
 * same-name ESP rows; names deleted in memory are removed from the
 * ESP too, so a deleted key/pairing does not resurrect on recovery.
 * Returns false (caller stays memory-only) when the ESP cannot be
 * read or the migration commit fails. Pure over the
 * SharedPreferences interface so it is unit-testable.
 *
 * The merge itself runs under [MemoryPrefs]' migration lock
 * (concurrency H3, see [MemoryPrefs.migrateInto]): the old shape
 * read clearedAll / deletedNames / all as three separate
 * snapshots with no lock against concurrent writers, so a write
 * landing mid-migration — or after it, through a stale
 * MemoryPrefs reference a caller still held — went into the
 * orphaned in-memory map and vanished on the swap to the ESP.
 */
internal fun migrateMemoryPrefs(
    memory: MemoryPrefs,
    target: SharedPreferences,
): Boolean = memory.migrateInto(target)

/** Replay one entry into [editor]; null removes. Unknown types skip. */
private fun putPrefsValue(
    editor: SharedPreferences.Editor,
    name: String,
    value: Any?,
) {
    when (value) {
        null -> editor.remove(name)
        is String -> editor.putString(name, value)
        is Set<*> -> @Suppress("UNCHECKED_CAST")
            editor.putStringSet(name, HashSet(value as Set<String>))
        is Int -> editor.putInt(name, value)
        is Long -> editor.putLong(name, value)
        is Float -> editor.putFloat(name, value)
        is Boolean -> editor.putBoolean(name, value)
        else -> Unit // unknown type: never written by this app
    }
}

/**
 * Process-lifetime fallback when encrypted storage is unusable.
 *
 * Migration lock (concurrency H3): [migrateInto] and every
 * [Editor] apply/commit take [migrationLock], so a write either
 * lands in [map] before the migration snapshot (and is merged)
 * or after [migratedTo] is set (and is forwarded to the recovered
 * ESP) — never into the orphaned map in between. Callers holding
 * a stale reference to this instance after the cache swaps to the
 * ESP therefore keep reading/writing the real store instead of a
 * dead in-memory copy. Reads delegate once migrated.
 */
internal class MemoryPrefs : SharedPreferences {
    private val map = HashMap<String, Any?>()
    private val listeners =
        mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
    /** Serialises migration against editor writes (H3). */
    private val migrationLock = Any()

    /** Recovered ESP this instance migrated into, once done (H3). */
    @Volatile
    private var migratedTo: SharedPreferences? = null


    // Names removed while memory-only, so ESP recovery migration
    // (pass-5 M8) deletes them there too instead of resurrecting a
    // deleted key/pairing. A name written again leaves this set.
    private val deleted = HashSet<String>()

    /** True when clear() ran while memory-only (migration replays it). */
    @Volatile
    var clearedAll: Boolean = false
        private set

    fun deletedNames(): Set<String> = synchronized(map) { HashSet(deleted) }

    /**
     * Merge this instance into [target] under the migration lock
     * (H3): snapshot (clear flag + deletions + entries) is one
     * consistent view, writers block for the commit and then
     * forward to [target], and listeners registered here are
     * re-registered there so change events keep flowing. Returns
     * false (still memory-only, retry later) when [target] cannot
     * be read or the commit fails; idempotent once migrated.
     */
    fun migrateInto(target: SharedPreferences): Boolean =
        synchronized(migrationLock) {
            migratedTo?.let { return@synchronized it === target }
            // Probe readability first: merging blind over unread
            // rows could overwrite the real pool with a partial
            // memory view.
            if (runCatching { target.all }.isFailure) {
                return@synchronized false
            }
            val clear: Boolean
            val deletions: Set<String>
            val entries: Map<String, Any?>
            synchronized(map) {
                clear = clearedAll
                deletions = HashSet(deleted)
                entries = HashMap(map)
            }
            val editor = target.edit()
            if (clear) editor.clear()
            for (name in deletions) editor.remove(name)
            for ((name, value) in entries) {
                putPrefsValue(editor, name, value)
            }
            if (!runCatching { editor.commit() }.getOrDefault(false)) {
                return@synchronized false
            }
            migratedTo = target
            val registered = synchronized(listeners) { listeners.toList() }
            for (listener in registered) {
                runCatching {
                    target.registerOnSharedPreferenceChangeListener(listener)
                }
            }
            true
        }

    override fun getAll(): Map<String, *> =
        migratedTo?.all ?: synchronized(map) { HashMap(map) }
    // Nullable getters must branch on migratedTo itself, not Elvis
    // on the result: once migrated, a null from the ESP (key absent
    // or removed there) is the answer — Elvis would fall through to
    // the stale pre-migration map and resurrect the deleted value.
    override fun getString(key: String, defValue: String?): String? {
        val target = migratedTo
        return if (target != null) {
            target.getString(key, defValue)
        } else {
            synchronized(map) { map[key] as? String ?: defValue }
        }
    }
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? {
        val target = migratedTo
        return if (target != null) {
            target.getStringSet(key, defValues)
        } else {
            synchronized(map) {
                @Suppress("UNCHECKED_CAST")
                (map[key] as? Set<String>)?.let { HashSet(it) }
                    ?: defValues
            }
        }
    }
    override fun getInt(key: String, defValue: Int): Int =
        migratedTo?.getInt(key, defValue)
            ?: synchronized(map) { map[key] as? Int ?: defValue }
    override fun getLong(key: String, defValue: Long): Long =
        migratedTo?.getLong(key, defValue)
            ?: synchronized(map) { map[key] as? Long ?: defValue }
    override fun getFloat(key: String, defValue: Float): Float =
        migratedTo?.getFloat(key, defValue)
            ?: synchronized(map) { map[key] as? Float ?: defValue }
    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        migratedTo?.getBoolean(key, defValue)
            ?: synchronized(map) { map[key] as? Boolean ?: defValue }
    override fun contains(key: String): Boolean =
        migratedTo?.contains(key)
            ?: synchronized(map) { key in map }
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        // Under migrationLock (H3) so registration cannot slip
        // between migrateInto's listener snapshot and migratedTo
        // being set, which would lose the listener entirely.
        synchronized(migrationLock) {
            synchronized(listeners) { listeners += listener }
            migratedTo?.registerOnSharedPreferenceChangeListener(listener)
        }
    }
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        synchronized(migrationLock) {
            synchronized(listeners) { listeners -= listener }
            migratedTo?.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    private inner class Editor : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putStringSet(
            key: String,
            values: Set<String>?,
        ): SharedPreferences.Editor =
            // Copy: the caller mutating its set afterwards must
            // not mutate the stored/migrated value.
            apply { pending[key] = values?.let { HashSet(it) } }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun remove(key: String): SharedPreferences.Editor =
            apply { pending[key] = null }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean = applyInternal(commit = true)
        override fun apply() {
            applyInternal(commit = false)
        }

        /**
         * Under [migrationLock] (H3): before migration the write
         * lands in [map] (and is in the migration snapshot); once
         * migrated it forwards to the recovered ESP, so a stale
         * MemoryPrefs reference can never swallow a write into
         * the orphaned map. Listener notification happens outside
         * the lock (a listener may write back in here).
         */
        private fun applyInternal(commit: Boolean): Boolean {
            val changed: List<String>
            synchronized(migrationLock) {
                val target = migratedTo
                if (target != null) {
                    val editor = target.edit()
                    if (clearAll) editor.clear()
                    for ((key, value) in pending) {
                        putPrefsValue(editor, key, value)
                    }
                    return if (commit) {
                        runCatching { editor.commit() }
                            .getOrDefault(false)
                    } else {
                        editor.apply()
                        true
                    }
                }
                synchronized(map) {
                    if (clearAll) {
                        map.clear()
                        deleted.clear()
                        clearedAll = true
                    }
                    for ((key, value) in pending) {
                        if (value == null) {
                            map.remove(key)
                            deleted += key
                        } else {
                            map[key] = value
                            deleted -= key
                        }
                    }
                    changed = pending.keys.toList()
                }
            }
            val snapshot = synchronized(listeners) { listeners.toList() }
            for (listener in snapshot) {
                for (key in changed) {
                    listener.onSharedPreferenceChanged(this@MemoryPrefs, key)
                }
            }
            return true
        }
    }
}

/**
 * Pure parsing / codec helpers (no Android types) so they stay unit
 * testable on the JVM. No org.json anywhere in this slice.
 */
/** One bulk-paste token plus its per-line Gmail/group label ("" = none). */
internal data class BulkKeyEntry(val token: String, val group: String = "") {
    /** The token must never ride a log line/exception via toString. */
    override fun toString(): String =
        "BulkKeyEntry(token=[redacted], group=$group)"
}

internal object KeyCodec {
    /**
     * Per-provider pool cap. Sized for Gmail-wise pools: 20–30
     * Gmails × ~10 project keys each is 200–300+ Gemini keys, so the
     * old cap of 50 silently refused most of a real pool. 1,000 per
     * provider leaves headroom while still bounding storage; every
     * scan over the pool is a linear pass over at most this many
     * rows per provider, done off the main thread.
     */
    const val MAX_KEYS_PER_PROVIDER = 1000

    /**
     * Total quarantined rows kept across all accounts (audit M9):
     * oldest evicted first, with a notice, so a shared phone cannot
     * accumulate undeletable keys forever. Must exceed a full
     * 300+-key pool or an account switch would evict (delete) the
     * previous account's quarantined keys instead of keeping them.
     */
    const val MAX_QUARANTINED_TOTAL = 5000

    /** Deleted-key tombstones kept (audit L4). */
    const val MAX_TOMBSTONES = 1000

    /** 80 so a full Gmail address fits as a group label untruncated. */
    const val MAX_LABEL_CHARS = 80

    /**
     * Per-paste token cap (audit M5): one paste cannot ANR the app,
     * but a whole 300+-key Gmail-wise pool must fit in ONE paste.
     * Parsing/add run off the main thread (KeysUi IO dispatcher).
     */
    const val MAX_BULK_TOKENS = 1000

    /**
     * Per-paste input cap in chars, applied BEFORE splitting (audit
     * L6): 1,000 tokens × 512-char max key + Gmail labels/newlines
     * headroom. A multi-MB paste must not be fully parsed to keep
     * 1,000 tokens.
     */
    const val MAX_BULK_CHARS = 640_000

    /**
     * Legacy fingerprint id (website shape). Kept only so tests /
     * old rows stay readable; NEW keys get a random UUID id (audit
     * L8) so an extracted prefs file is not an equality oracle for a
     * known key value. Dedupe is by value scan, not by id.
     */
    fun idFor(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return "key-" + digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    fun newId(): String = "key-" + UUID.randomUUID().toString()

    /**
     * Stable account tag for rows/quarantine (H2). This is a plain
     * SHA-256 of the uid: uids are not secret, so anyone holding a
     * candidate uid can confirm equality — it is an equality tag,
     * not a secret (audit L9, accepted: HMAC would orphan every
     * existing quarantine row).
     */
    fun uidHash(uid: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(uid.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /** Prefs-name prefix holding [uid]'s quarantined keys (H2). */
    fun quarantinePrefix(uid: String): String = "q:${uidHash(uid)}:"

    /**
     * Lookup by VALUE (audit H1): new keys have random UUID ids, so
     * the old fingerprint-id lookup (`stored(idFor(value))`) finds
     * nothing for them. The recording interceptor must resolve the
     * sent key through this scan instead. [provider] narrows the
     * scan when known; null scans every provider.
     */
    fun findByValue(
        keys: List<StoredKey>,
        value: String,
        provider: KeyProvider? = null,
    ): StoredKey? = keys.firstOrNull {
        it.value == value && (provider == null || it.provider == provider)
    }

    /**
     * True when the clipboard still holds the pasted keys (audit
     * L7): exact/trimmed match, or the clipboard contains the first
     * pasted token (trailing-newline / wrapper differences). Note:
     * keyboard clipboard HISTORY (e.g. Gboard) is outside app reach.
     */
    fun clipboardMatches(clipText: String?, pasted: String): Boolean {
        if (clipText.isNullOrEmpty() || pasted.isBlank()) return false
        if (clipText == pasted || clipText.trim() == pasted.trim()) return true
        val tokens = parseBulk(pasted)
        val firstToken = tokens.firstOrNull() ?: return false
        if (firstToken.length < 20) return false
        // Audit L6: when the clipboard is much longer than the paste,
        // containing the first token proves little (the user may have
        // copied other text around it since) — require every pasted
        // token to still be present before clearing the whole clip.
        return if (clipText.length > pasted.length + 128) {
            tokens.all { it in clipText }
        } else {
            firstToken in clipText
        }
    }

    /**
     * Tokens from a bulk paste that were NOT stored (audit H3):
     * invalid/unrecognized lines, tokens over the per-paste cap, and
     * the tail beyond the input-char cap. The UI restores these into
     * the masked box and keeps the clipboard, so a partial success
     * can never destroy the only copy of the remainder. [results]
     * aligns with the capped token list from [parseBulk].
     */
    fun bulkRemainder(pasted: String, results: List<AddKeyResult>): List<String> {
        // Grouped entries, re-emitted WITH their Gmail label, so a
        // retry of the remainder keeps the per-Gmail grouping the
        // first paste carried instead of flattening it away.
        val entries = parseBulkGrouped(pasted)
        val remainder = mutableListOf<String>()
        entries.forEachIndexed { index, entry ->
            if (index >= MAX_BULK_TOKENS) {
                remainder += formatBulkEntry(entry)
            } else {
                when (results.getOrNull(index)) {
                    is AddKeyResult.Invalid,
                    is AddKeyResult.Unrecognized,
                    -> remainder += formatBulkEntry(entry)
                    else -> Unit
                }
            }
        }
        if (pasted.length > MAX_BULK_CHARS) {
            // Pass-5 M6: the token straddling the char cap appears
            // in NEITHER parseBulk (cut at the head's last
            // separator) nor a tail that drops its first fragment —
            // it was lost while the clipboard was cleared over it.
            // Reconstruct the straddling segment whole (head
            // fragment after the last separator + the tail from the
            // cap on) and parse it grouped, seeded with the last
            // Gmail header seen in the head so tail keys keep
            // their group.
            val head = pasted.take(MAX_BULK_CHARS)
            val tail = pasted.substring(MAX_BULK_CHARS)
            val headFragment = head.substring(
                head.lastIndexOfAny(charArrayOf('\n', ',', ';')) + 1,
            )
            val tailText = headFragment + tail
            remainder += parseBulkGrouped(
                tailText,
                initialGroup = lastHeaderGroup(head),
            ).map { formatBulkEntry(it) }
        }
        return remainder
    }

    /** Remainder line that re-parses to the same token + group. */
    private fun formatBulkEntry(entry: BulkKeyEntry): String = when {
        entry.group.isBlank() -> entry.token
        entry.group.none { it.isWhitespace() } ->
            "${entry.group} ${entry.token}"
        else -> "[${entry.group}]\n${entry.token}"
    }

    /** Last Gmail/group header in [text], or "" when there is none. */
    private fun lastHeaderGroup(text: String): String {
        var group = ""
        for (line in text.split('\n')) {
            headerGroup(line)?.let { group = it }
        }
        return group
    }

    /** Display hint: provider prefix only, never secret characters. */
    fun hintFor(provider: KeyProvider?, value: String): String = when {
        value.startsWith("AIza") -> "AIza"
        value.startsWith("AQ.") -> "AQ."
        value.startsWith("gsk_") -> "gsk_"
        value.startsWith("sk-or-") -> "sk-or-"
        value.startsWith("jina_") -> "jina_"
        value.startsWith("sk-") -> "sk-"
        provider == KeyProvider.CUSTOM -> "custom"
        else -> "••••"
    }

    /** Group labels group case-insensitively (audit L7). */
    fun normalizeGroup(group: String): String =
        group.trim().lowercase().take(MAX_LABEL_CHARS)

    /**
     * Display form of a group label: case preserved (audit L6 —
     * "Gmail1" must not silently become "gmail1" on screen);
     * [normalizeGroup] is only the grouping/budget key.
     */
    fun displayGroup(group: String): String =
        group.trim().take(MAX_LABEL_CHARS)

    /** Caps a bulk token list; returns (kept, droppedCount). */
    fun capBulk(tokens: List<String>): Pair<List<String>, Int> =
        if (tokens.size <= MAX_BULK_TOKENS) {
            tokens to 0
        } else {
            tokens.take(MAX_BULK_TOKENS) to (tokens.size - MAX_BULK_TOKENS)
        }

    /** Caps grouped bulk entries; returns (kept, droppedCount). */
    fun capBulkEntries(
        entries: List<BulkKeyEntry>,
    ): Pair<List<BulkKeyEntry>, Int> =
        if (entries.size <= MAX_BULK_TOKENS) {
            entries to 0
        } else {
            entries.take(MAX_BULK_TOKENS) to
                (entries.size - MAX_BULK_TOKENS)
        }

    /**
     * Provider detection by prefix only (a live test proves validity):
     * Gemini `AIza…` / `AQ.…`, Groq `gsk_…`, OpenRouter `sk-or-v1-…`
     * (findings R2), Jina AI `jina_…` (optional web-reader key). A bare
     * `sk-…` is treated as a custom OpenAI-compatible key. Anything
     * else is unrecognized.
     */
    fun detectProvider(value: String): KeyProvider? = when {
        value.startsWith("AIza") || value.startsWith("AQ.") -> KeyProvider.GEMINI
        value.startsWith("gsk_") -> KeyProvider.GROQ
        value.startsWith("sk-or-") -> KeyProvider.OPENROUTER
        value.startsWith("jina_") -> KeyProvider.JINA
        value.startsWith("sk-") -> KeyProvider.CUSTOM
        else -> null
    }

    private val KEY_CHARS = Regex("[A-Za-z0-9._\\-]+")

    // Custom providers may issue base64-ish keys (audit L7).
    private val CUSTOM_KEY_CHARS = Regex("[A-Za-z0-9._\\-+/=]+")

    /** Shape check only; never proves the key works. */
    fun looksWellFormed(provider: KeyProvider, value: String): Boolean {
        if (value.length < 20 || value.length > 512) return false
        val chars = if (provider == KeyProvider.CUSTOM) CUSTOM_KEY_CHARS else KEY_CHARS
        if (!chars.matches(value)) return false
        return when (provider) {
            KeyProvider.GEMINI -> value.startsWith("AIza") || value.startsWith("AQ.")
            KeyProvider.GROQ -> value.startsWith("gsk_")
            KeyProvider.OPENROUTER -> value.startsWith("sk-or-")
            KeyProvider.JINA -> value.startsWith("jina_")
            KeyProvider.CUSTOM -> true
        }
    }

    /**
     * Splits a bulk paste into candidate key tokens: one per line, also
     * comma/semicolon separated; tolerates `NAME=value` env lines,
     * bullets, numbering and surrounding quotes/backticks. Gmail
     * group labels (see [parseBulkGrouped]) are stripped here; use
     * the grouped form whenever the labels matter.
     */
    fun parseBulk(text: String): List<String> =
        parseBulkGrouped(text).map { it.token }

    private val LABEL_CHARS = Regex("[A-Za-z0-9._@+\\-]+")
    private val EMAIL_CHARS =
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")

    /** A word that can be a Gmail/group label, never a key itself. */
    private fun isLabelWord(word: String): Boolean =
        word.length in 1..MAX_LABEL_CHARS &&
            LABEL_CHARS.matches(word) &&
            word.any { it.isLetter() } &&
            detectProvider(word) == null

    private fun isEmailWord(word: String): Boolean =
        EMAIL_CHARS.matches(word)

    /** Word with wrapping quotes/brackets/parens removed. */
    private fun cleanWord(word: String): String =
        word.trim().trim('"', '\'', '`', '(', ')', '[', ']', '<', '>')
            .trimEnd(':', ',')

    /**
     * Gmail/group header line, or null when [line] is not one:
     * `[gmail1@gmail.com]`, `# gmail1`, `Gmail: gmail1@gmail.com`,
     * `group=gmail1`, `gmail1@gmail.com:` and a bare email / `gmailN`
     * line. A header carries no key; it labels every following key
     * until the next header. Plain words are NOT headers (an
     * unrecognized token must survive parsing to be reported).
     */
    private fun headerGroup(line: String): String? {
        val s = line.trim()
            .replace(Regex("^[-*•]\\s+"), "")
            .trim()
        if (s.isEmpty()) return null
        // A line holding a key is never a header.
        if (s.split(Regex("[\\s,;]+")).any {
                detectProvider(cleanWord(it)) != null
            }
        ) {
            return null
        }
        Regex("^\\[([^\\]]+)]\\s*:?$").matchEntire(s)?.let {
            return displayGroup(it.groupValues[1]).ifBlank { null }
        }
        // "# gmail2" is the label itself; "# Gmail: gmail2@x" and
        // "# group gmail2" strip the prefix word. The prefix only
        // counts when a separator/space follows it, so "gmail2"
        // is never eaten down to "2". A prose comment ("# keys
        // for later") is NOT a header: multi-word rests count
        // only with an explicit prefix or an email/gmailN first
        // word; the caller skips other #-lines as comments.
        Regex(
            "^#{1,6}\\s*(?:((?:group|gmail|label)\\s*[:=]\\s*|" +
                "(?:group|gmail|label)\\s+))?(.+)$",
            RegexOption.IGNORE_CASE,
        ).matchEntire(s)?.let { match ->
            val hasPrefix = match.groupValues[1].isNotEmpty()
            val rest = match.groupValues[2].trim().trimEnd(':')
            val first = cleanWord(rest.split(Regex("\\s+")).first())
            return when {
                !rest.contains(Regex("\\s")) && isLabelWord(first) ->
                    displayGroup(first)
                hasPrefix && isLabelWord(first) -> displayGroup(first)
                isEmailWord(first) ||
                    first.matches(Regex("(?i)gmail\\d+")) ->
                    displayGroup(first)
                else -> null
            }
        }
        Regex("^(?:group|gmail|label)\\s*[:=]\\s*(.+)$",
            RegexOption.IGNORE_CASE).matchEntire(s)?.let {
            return displayGroup(it.groupValues[1].trim().trimEnd(':'))
                .ifBlank { null }
        }
        Regex("^([A-Za-z0-9._@+\\-]+)\\s*:$").matchEntire(s)?.let {
            val label = it.groupValues[1]
            return if (isLabelWord(label)) displayGroup(label) else null
        }
        val word = cleanWord(s)
        if (!s.contains(Regex("\\s")) &&
            (isEmailWord(word) ||
                word.matches(Regex("(?i)gmail\\d+")))
        ) {
            return displayGroup(word)
        }
        return null
    }

    /**
     * Bulk paste with PER-GMAIL grouping. On top of [parseBulk]'s
     * shapes, each key can carry its Gmail/group label:
     *
     * - Header sections: `[gmail1@gmail.com]` / `# gmail1` /
     *   `Gmail: gmail1@gmail.com` / `group=gmail1` / a bare email
     *   line labels every key below it until the next header — the
     *   natural shape for "10 project keys per Gmail" pastes.
     * - Per line: `gmail1@gmail.com AIza…`, `gmail1: AIza…`,
     *   `gmail1=AIza…`, `AIza… gmail1@gmail.com`, `AIza… (gmail1)`,
     *   `group=gmail1 AIza…`, and comma form `gmail1@gmail.com,AIza…`.
     * - Unlabelled keys get [initialGroup] ("" normally; the Keys
     *   screen's group box is applied by the caller as fallback).
     *
     * Env lines (`GEMINI_API_KEY=…`) stay ungrouped, and prose
     * around a key ("my groq key is gsk_… ok") is not mistaken for
     * a label: a bare label word counts only beside exactly one
     * key, while an email or `group=` label counts anywhere.
     */
    fun parseBulkGrouped(
        text: String,
        initialGroup: String = "",
    ): List<BulkKeyEntry> {
        val capped = if (text.length <= MAX_BULK_CHARS) {
            text
        } else {
            // Audit L6: cutting at exactly MAX_BULK_CHARS can slice a
            // key into a >=20-char prefix-valid token that would be
            // stored as a real (dead) key. Cut at the last separator
            // instead, dropping the partial tail token entirely.
            val head = text.take(MAX_BULK_CHARS)
            val cut = head.lastIndexOfAny(charArrayOf('\n', ',', ';'))
            if (cut > 0) head.take(cut) else ""
        }
        val entries = mutableListOf<BulkKeyEntry>()
        var currentGroup = displayGroup(initialGroup)
        for (line in capped.split('\n')) {
            headerGroup(line)?.let { header ->
                currentGroup = header
                continue
            }
            // Comment lines carry no key and no label.
            val trimmed = line.trim()
            if (trimmed.startsWith("#") || trimmed.startsWith("//")) {
                continue
            }
            val segments = line.split(',', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            var pendingGroup: String? = null
            // A label stated once on a line ("gmail1: key1, key2"
            // or "group=gmail1, key1, key2") covers the line's
            // remaining comma-separated keys too.
            var lineGroup: String? = null
            val lineStart = entries.size
            segments.forEachIndexed { index, segment ->
                // "gmail1@gmail.com,AIza…" / "group=gmail1,AIza…":
                // a label-only segment labels the NEXT segment when
                // that segment actually holds a key.
                val labelOnly = labelOnlySegment(segment)
                val nextHasKey = segments.getOrNull(index + 1)
                    ?.let { segmentHasKey(it) } == true
                if (labelOnly != null && nextHasKey) {
                    pendingGroup = labelOnly
                    return@forEachIndexed
                }
                // Trailing label: "AIza…,gmail1@gmail.com" labels
                // the key before it on the same line.
                if (labelOnly != null && entries.size > lineStart) {
                    entries[entries.lastIndex] =
                        entries.last().copy(group = labelOnly)
                    return@forEachIndexed
                }
                val parsed = parseSegment(
                    segment,
                    pendingGroup ?: lineGroup ?: currentGroup,
                )
                entries += parsed
                if (pendingGroup != null) {
                    lineGroup = pendingGroup
                } else if (lineGroup == null) {
                    parsed.firstOrNull { it.group != currentGroup }
                        ?.let { lineGroup = it.group }
                }
                pendingGroup = null
            }
        }
        return entries
    }

    /** Label when [segment] is only a Gmail/group label, else null. */
    private fun labelOnlySegment(segment: String): String? {
        val s = segment.trim()
            .replace(Regex("^[-*•]\\s+"), "")
            .trim()
        Regex("^(?:group|gmail|label)\\s*=\\s*(\\S+)$",
            RegexOption.IGNORE_CASE).matchEntire(s)?.let {
            val label = cleanWord(it.groupValues[1])
            return if (isLabelWord(label)) displayGroup(label) else null
        }
        val word = cleanWord(s)
        // Any single label word: the caller only treats it as a
        // label beside a key segment, otherwise it stays a token
        // to be reported unrecognized.
        if (!s.contains(Regex("\\s")) && isLabelWord(word)) {
            return displayGroup(word)
        }
        return null
    }

    private fun segmentHasKey(segment: String): Boolean =
        segment.split(Regex("\\s+")).any { word ->
            val cleaned = cleanWord(word)
            detectProvider(cleaned) != null ||
                // label=key / label:key forms.
                cleaned.substringAfterLast('=').let {
                    it != cleaned && detectProvider(it) != null
                } ||
                cleaned.substringAfterLast(':').let {
                    it != cleaned && detectProvider(it) != null
                }
        }

    /** Entries from one comma/semicolon segment of a paste line. */
    private fun parseSegment(
        segment: String,
        currentGroup: String,
    ): List<BulkKeyEntry> {
        var s = segment.trim()
            .replace(Regex("^[-*•]\\s+"), "")
            .replace(Regex("^\\d+[.)]\\s+"), "")
            .trim()
        if (s.isEmpty()) return emptyList()
        // Env line: NAME=value (name has '_'), optionally exported.
        // Never a Gmail label, even beside a header group.
        val envName = s.removePrefix("export ").trim()
            .substringBefore('=', "").trim()
        if ('=' in s && envName.contains('_') &&
            envName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))
        ) {
            val token = cleanToken(s)
            return if (token.isEmpty()) {
                emptyList()
            } else {
                listOf(BulkKeyEntry(token, currentGroup))
            }
        }
        // Single-token label=key / label:key (no spaces).
        if (!s.contains(Regex("\\s"))) {
            for (sep in charArrayOf('=', ':')) {
                val at = s.indexOf(sep)
                if (at <= 0) continue
                val label = cleanWord(s.substring(0, at))
                val value = cleanWord(s.substring(at + 1))
                if (isLabelWord(label) &&
                    (detectProvider(value) != null || value.length >= 20)
                ) {
                    return listOf(
                        BulkKeyEntry(value, displayGroup(label)),
                    )
                }
            }
            val token = cleanToken(s)
            return if (token.isEmpty()) {
                emptyList()
            } else {
                listOf(BulkKeyEntry(token, currentGroup))
            }
        }
        // Multi-word segment: "label: key", "group=x key",
        // "gmail@x key", "key (label)", prose around a key, or
        // several space-separated keys.
        s = s.replace(Regex("^([A-Za-z0-9._@+\\-]+)\\s*:\\s+"), "$1 ")
        val words = s.split(Regex("\\s+"))
            .map { cleanWord(it) }
            .filter { it.isNotEmpty() }
        var explicitGroup: String? = null
        val keyWords = mutableListOf<String>()
        val otherWords = mutableListOf<String>()
        for (word in words) {
            val groupEq = Regex(
                "^(?:group|gmail|label)=(.+)$",
                RegexOption.IGNORE_CASE,
            ).matchEntire(word)
            when {
                groupEq != null -> {
                    val label = cleanWord(groupEq.groupValues[1])
                    if (isLabelWord(label)) explicitGroup = label
                }
                detectProvider(word) != null -> keyWords += word
                else -> otherWords += word
            }
        }
        if (keyWords.isEmpty()) {
            // No recognised prefix: a long token beside one short
            // label is a custom key with its Gmail label; anything
            // else keeps the old longest-word token, ungrouped by
            // prose, so unrecognized lines are still reported.
            val long = words.filter { it.length >= 20 }
            val labels = otherWords.filter { isLabelWord(it) }
            if (long.size == 1 && words.size == 2 && labels.size == 1) {
                return listOf(
                    BulkKeyEntry(
                        cleanToken(long.single()),
                        displayGroup(labels.single()),
                    ),
                )
            }
            val token = cleanToken(segment)
            return if (token.isEmpty()) {
                emptyList()
            } else {
                listOf(BulkKeyEntry(token, explicitGroup ?: currentGroup))
            }
        }
        val emailLabel = otherWords.firstOrNull { isEmailWord(it) }
        val bareLabel = if (words.size == 2) {
            otherWords.singleOrNull()?.takeIf { isLabelWord(it) }
        } else {
            null
        }
        val group = explicitGroup ?: emailLabel ?: bareLabel
            ?: currentGroup
        return keyWords.map { BulkKeyEntry(cleanToken(it), displayGroup(group)) }
    }

    fun cleanToken(raw: String): String {
        var token = raw.trim()
        // Env-style "GEMINI_API_KEY=AIza…" (also "export NAME=…"): the
        // value is after the first '=' when the left side looks like a
        // variable name. The name must contain '_' so a base64-ish
        // custom key containing '=' is not mistaken for an env line.
        val eq = token.indexOf('=')
        if (eq > 0) {
            val name = token.substring(0, eq).trim().removePrefix("export ").trim()
            if (name.contains('_') &&
                name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))
            ) {
                token = token.substring(eq + 1).trim()
            }
        }
        token = token.trimStart('-', '*', '•', ' ')
        // Leading list numbering like "1. AIza…" / "2) gsk_…".
        token = token.replace(Regex("^\\d+[.)]\\s+"), "")
        token = token.trim().trim('"', '\'', '`').trim()
        // A token with internal whitespace: keep the longest word, which
        // is the key in "label AIza…" style pastes.
        if (token.any { it.isWhitespace() }) {
            token = token.split(Regex("\\s+")).maxByOrNull { it.length }.orEmpty()
            token = token.trim('"', '\'', '`')
        }
        return token
    }

    // Storage line: v2|provider|group|label|addedAtMs|disabled|value|ownerUidHash
    // (v1 rows have no owner field and decode as unbound/legacy.)
    // Free-text fields and the value are Base64url so delimiters in user
    // labels can never corrupt the record.
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()

    private fun enc(s: String): String =
        encoder.encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun dec(s: String): String =
        String(decoder.decode(s), Charsets.UTF_8)

    fun encode(key: StoredKey): String = listOf(
        "v2",
        key.provider.id,
        enc(key.group),
        enc(key.label),
        key.addedAtMs.toString(),
        if (key.disabled) "1" else "0",
        enc(key.value),
        key.ownerUidHash,
    ).joinToString("|")

    fun decode(id: String, line: String): StoredKey? = runCatching {
        val parts = line.split("|")
        val ownerHash = when {
            parts.size == 7 && parts[0] == "v1" -> ""
            parts.size == 8 && parts[0] == "v2" -> parts[7]
            else -> return null
        }
        val provider = KeyProvider.fromId(parts[1]) ?: return null
        StoredKey(
            id = id,
            provider = provider,
            group = displayGroup(dec(parts[2])),
            label = dec(parts[3]),
            addedAtMs = parts[4].toLong(),
            disabled = parts[5] == "1",
            value = dec(parts[6]),
            ownerUidHash = ownerHash,
        )
    }.getOrNull()
}

class KeyStore internal constructor(
    private val prefsProvider: () -> SharedPreferences,
) {
    constructor(context: Context) : this(
        { encryptedPrefs(context.applicationContext, PREFS_FILE) },
    )

    // Resolved per access (audit M6): the ESP cache may replace a
    // memory-only / read-failed instance with a recovered one, and a
    // captured instance would keep reading the broken fallback.
    private val prefs: SharedPreferences get() = prefsProvider()

    // Process-wide, not per-instance: App, the Keys screen and the
    // health checker each hold their own KeyStore over the same file,
    // so a per-instance lock would not exclude check-then-write races
    // (duplicate add, lost disable) between them.
    private val lock: Any get() = sharedLock

    /** True when encrypted storage had to be reset (audit M3). */
    val storageWasReset: Boolean get() = encryptedPrefsWasReset(PREFS_FILE)

    /**
     * True when keys would vanish on process death (audit M3).
     * Resolves [prefs] FIRST (pass-5 M8): resolving triggers the
     * throttled ESP recovery retry, so the add path probing this
     * can recover storage instead of refusing forever until some
     * unrelated read happens to retry. Keyed on the factory's
     * per-file flag, not `prefs is MemoryPrefs` (ConnectorStore
     * parity): the factory sets the flag whenever it hands out
     * the memory fallback, so production refusal is unchanged,
     * while unit tests injecting MemoryPrefs directly stay
     * writable instead of every addKey returning Invalid.
     * Call off the main thread — a due retry touches the keystore.
     */
    val storageIsMemoryOnly: Boolean
        get() {
            prefs
            return encryptedPrefsIsMemoryOnly(PREFS_FILE)
        }

    /** UI showed the reset warning; do not warn forever (M6). */
    fun acknowledgeStorageReset() = encryptedPrefsAcknowledgeReset(PREFS_FILE)

    /** Account uid this pool is bound to, or null if never bound. */
    fun ownerUid(): String? = synchronized(lock) {
        safeGet(META_OWNER_UID)?.takeIf { it.isNotBlank() }
    }

    /**
     * Mark the signed-in session ended (AuthManager.signOut): keys
     * added after this are UNBOUND and will be claimed by the next
     * account, not quarantined as the previous account's (H2). The
     * pool stays bound to the last account so its keys return on
     * that account's next sign-in. Returns commit success.
     */
    fun noteSignedOut(previousUid: String? = null): Boolean =
        synchronized(lock) {
            // Audit M1: a scope-block left by the outgoing account
            // must not block signed-out key use for the life of the
            // process. Only clear a block that belongs to the
            // outgoing account (or any block when the caller has
            // verified nobody is signed in): a newer account's
            // pending block must survive a late sign-out cleanup.
            val blocked = scopeBlockedForHash
            if (blocked != null &&
                (previousUid == null ||
                    blocked == KeyCodec.uidHash(previousUid))
            ) {
                scopeBlockedForHash = null
            }
            // Pass-5 M3: remove the session stamp ONLY if it still
            // belongs to the outgoing account. A late sign-out
            // cleanup landing after a new account scoped must not
            // unstamp the new session (its added keys would read as
            // unbound and be claimed by whoever signs in next).
            // previousUid == null means the caller verified nobody
            // is signed in (under AuthManager's scope lock).
            val stamp = safeGetResult(META_SESSION_UID)
            if (stamp.isFailure) return false
            val current = stamp.getOrNull()?.takeIf { it.isNotBlank() }
            if (current == null) return true
            if (previousUid != null && current != previousUid) {
                return true // a newer session's stamp: leave it
            }
            runCatching { prefs.edit().remove(META_SESSION_UID).commit() }
                .getOrDefault(false)
        }

    /**
     * Bind the pool to [uid] (audits M2/H2/M1). NEVER deletes keys:
     * another account's active keys move to quarantine rows and are
     * restored when that account returns; this account's quarantined
     * keys move back; unbound keys (signed-out additions, legacy
     * rows) are claimed by [uid] — on a shared phone that claim is
     * by design (they were entered on this device with no account)
     * and is reported in the result notice. One commit; on commit
     * failure the result is FAILED and key use is blocked in-process
     * until a scope succeeds, so a failed scope cannot leave the
     * previous account's keys usable. Callers must pass the uid
     * from FirebaseAuth (AuthManager enforces this) — this API does
     * not trust an arbitrary uid from UI code. Run off the main
     * thread: this decrypts every row.
     */
    fun scopeToAccount(uid: String): AccountScopeResult = synchronized(lock) {
        val clean = uid.trim()
        require(clean.isNotEmpty()) { "uid must not be blank" }
        val myHash = KeyCodec.uidHash(clean)
        // Audit H2 fail-closed: a read failure is NOT an empty pool.
        // Scoping over unread rows would report BOUND while the
        // previous account's keys are still in the file, to be
        // inherited when reads recover. Fail and stay blocked.
        val all = safeAllOrNull() ?: run {
            scopeBlockedForHash = myHash
            return AccountScopeResult(AccountScopeResult.Outcome.FAILED)
        }
        val editor = prefs.edit()
        // Pass-5 L3: undecodable rows (unknown provider from a newer
        // build after downgrade, type-corrupt value) are quarantined
        // under bad: instead of deleted, capped so they cannot
        // accumulate forever; only past the cap are they dropped.
        var badRows = all.keys.count { it.startsWith("bad:") }
        fun quarantineBad(name: String, raw: Any?) {
            if (raw is String && badRows < KeyCodec.MAX_QUARANTINED_TOTAL) {
                editor.putString("bad:$name", raw)
                badRows++
            }
            editor.remove(name)
        }
        var quarantined = 0
        var restored = 0
        var claimed = 0
        var corruptDropped = 0
        var restoreSkipped = 0
        val activeValues = HashSet<String>()
        // Active rows by value (name to row as it will be stored),
        // so a quarantined row's disabled verdict can be passed
        // to every surviving active copy of the same value.
        val activeRowsByValue =
            HashMap<String, MutableList<Pair<String, StoredKey>>>()
        // Values carrying a disabled verdict in ANY quarantined
        // row — this account's, another account's, or one just
        // quarantined in pass 1. The add path inherits globally
        // (quarantinedDisabledValuesLocked); scope used to
        // inherit only from this account's dropped duplicate,
        // so re-scoping after a manual re-enable resurrected a
        // value another account's quarantined row proved dead.
        val quarantinedDisabledValues = HashSet<String>()
        val providerCounts = HashMap<KeyProvider, Int>()
        fun countActive(name: String, key: StoredKey) {
            activeValues += key.value
            activeRowsByValue.getOrPut(key.value) { mutableListOf() }
                .add(name to key)
            providerCounts[key.provider] =
                (providerCounts[key.provider] ?: 0) + 1
        }
        // Pass 1: active rows. Undecodable rows are dropped and
        // counted (audit M9) instead of staying invisible forever.
        for ((name, raw) in all) {
            if (!name.startsWith("k:")) continue
            val id = name.removePrefix("k:")
            val key = (raw as? String)?.let { KeyCodec.decode(id, it) }
            if (key == null) {
                quarantineBad(name, raw)
                corruptDropped++
                continue
            }
            when {
                key.ownerUidHash == myHash -> countActive(name, key)
                key.ownerUidHash.isEmpty() -> {
                    val bound = key.copy(ownerUidHash = myHash)
                    editor.putString(name, KeyCodec.encode(bound))
                    countActive(name, bound)
                    claimed++
                }
                else -> {
                    editor.remove(name)
                    editor.putString(
                        "q:${key.ownerUidHash}:$id",
                        KeyCodec.encode(key),
                    )
                    if (key.disabled) {
                        quarantinedDisabledValues += key.value
                    }
                    quarantined++
                }
            }
        }
        // Pass 2: restore this account's quarantined rows. An active
        // row with the same value wins; the quarantine copy is
        // dropped. Restore respects the per-provider cap (M9): over
        // cap, the row stays quarantined and is reported.
        val myQuarantine = "q:$myHash:"
        val quarantinedRows = mutableListOf<Pair<String, StoredKey>>()
        for ((name, raw) in all) {
            if (!name.startsWith("q:")) continue
            val id = name.substringAfterLast(':')
            val key = (raw as? String)?.let { KeyCodec.decode(id, it) }
            if (key == null) {
                quarantineBad(name, raw)
                corruptDropped++
                continue
            }
            if (key.disabled) {
                quarantinedDisabledValues += key.value
            }
            if (!name.startsWith(myQuarantine)) {
                // Another account's row stays quarantined — only
                // its disabled verdict (collected above) is
                // inherited by active copies below; the row
                // itself is never dropped for being a duplicate.
                quarantinedRows += name to key
                continue
            }
            when {
                key.value in activeValues -> {
                    // Duplicate: the active copy wins and this
                    // quarantined copy is dropped. A disabled
                    // verdict on it is inherited in the sweep
                    // below, or dropping the duplicate would
                    // resurrect a dead key enabled.
                    editor.remove(name)
                }
                (providerCounts[key.provider] ?: 0) >=
                    KeyCodec.MAX_KEYS_PER_PROVIDER -> {
                    restoreSkipped++
                    quarantinedRows += name to key
                }
                else -> {
                    editor.remove(name)
                    val restoredKey = key.copy(ownerUidHash = myHash)
                    editor.putString(
                        prefKey(id),
                        KeyCodec.encode(restoredKey),
                    )
                    countActive(prefKey(id), restoredKey)
                    restored++
                }
            }
        }
        // Disabled-verdict sweep, after every restore so map
        // iteration order cannot let a restored/claimed copy
        // escape: any active row whose value a quarantined row
        // (any owner, incl. just-quarantined) carries disabled
        // is disabled in place. Quarantined rows themselves are
        // untouched here.
        for (value in quarantinedDisabledValues) {
            val rows = activeRowsByValue[value] ?: continue
            rows.forEachIndexed { index, (rowName, row) ->
                if (!row.disabled) {
                    val disabledRow = row.copy(disabled = true)
                    editor.putString(
                        rowName,
                        KeyCodec.encode(disabledRow),
                    )
                    rows[index] = rowName to disabledRow
                }
            }
        }
        // Pass 3: cap total quarantine (M9), oldest first. Rows just
        // quarantined in pass 1 count toward the total; eviction
        // prefers the oldest rows overall and is reported.
        var quarantineEvicted = 0
        val totalQuarantined = quarantinedRows.size + quarantined
        if (totalQuarantined > KeyCodec.MAX_QUARANTINED_TOTAL) {
            var excess = totalQuarantined - KeyCodec.MAX_QUARANTINED_TOTAL
            for ((name, _) in quarantinedRows.sortedBy { it.second.addedAtMs }) {
                if (excess <= 0) break
                editor.remove(name)
                quarantineEvicted++
                excess--
            }
            // Still over (this scope alone quarantined > cap): the
            // just-quarantined rows stay — deleting the previous
            // account's keys in the same scope that promised to keep
            // them would break the H2 guarantee; the next scope or
            // the manual purge enforces the cap.
        }
        editor.putString(META_OWNER_UID, clean)
        editor.putString(META_SESSION_UID, clean)
        val committed = runCatching { editor.commit() }.getOrDefault(false)
        if (!committed) {
            scopeBlockedForHash = myHash
            return AccountScopeResult(AccountScopeResult.Outcome.FAILED)
        }
        // Audit H1 generation guard: clear the block ONLY if it is
        // this account's. A stale scope for account A finishing after
        // account B signed in (block = B's hash) must not unblock
        // B's session over A's still-active keys.
        if (scopeBlockedForHash == myHash) scopeBlockedForHash = null
        AccountScopeResult(
            outcome = AccountScopeResult.Outcome.BOUND,
            quarantined = quarantined,
            restored = restored,
            claimedUnbound = claimed,
            corruptDropped = corruptDropped,
            quarantineEvicted = quarantineEvicted,
            restoreSkipped = restoreSkipped,
        )
    }

    /** Rows held in quarantine for other accounts (audit M9). */
    fun quarantinedCount(): Int = synchronized(lock) {
        // bad: rows (undecodable, pass-5 L3) count too: they are
        // kept separately exactly like q: rows, and excluding them
        // left the purge button disabled with no way to delete
        // them short of clearing app data.
        safeAllOrNull()?.keys?.count {
            it.startsWith("q:") || it.startsWith("bad:")
        } ?: 0
    }

    /**
     * Delete every quarantined row (audit M9): the manual escape
     * hatch for a shared phone. Returns rows deleted, or -1 when
     * storage could not be read/committed (nothing is claimed).
     */
    fun purgeQuarantined(): Int = synchronized(lock) {
        val all = safeAllOrNull() ?: return -1
        val names = all.keys.filter {
            it.startsWith("q:") || it.startsWith("bad:")
        }
        if (names.isEmpty()) return 0
        val editor = prefs.edit()
        names.forEach { editor.remove(it) }
        if (runCatching { editor.commit() }.getOrDefault(false)) {
            names.size
        } else {
            -1
        }
    }

    /** True while a failed scope blocks key use for the session (M1). */
    fun isScopeBlocked(): Boolean = scopeBlockedForHash != null

    /**
     * Owner hash stamped on keys added right now ("" = unbound), or
     * null when the session stamp could not be READ (audit H2): a
     * throw must not stamp a signed-in user's key as unbound, to be
     * claimed by the next account. Callers refuse the add instead.
     */
    private fun sessionOwnerHashLocked(): String? {
        val read = safeGetResult(META_SESSION_UID)
        if (read.isFailure) return null
        return read.getOrNull()?.takeIf { it.isNotBlank() }
            ?.let { KeyCodec.uidHash(it) } ?: ""
    }

    /**
     * Adds one key. [provider] null means auto-detect from the prefix.
     * Duplicate values return [AddKeyResult.Exists] and are not stored
     * twice; if the duplicate was stored under a different provider,
     * its provider is corrected to [provider]/the detected one (L7).
     * The write is committed (audit M4): a just-added key the user was
     * told about must survive process death.
     */
    fun addKey(
        rawValue: String,
        provider: KeyProvider? = null,
        group: String = "",
        label: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): AddKeyResult = synchronized(lock) {
        if (storageIsMemoryOnly || isScopeBlocked()) {
            // Refuse rather than appear to save (M3) / add into an
            // unscoped pool (M1).
            return AddKeyResult.Invalid(
                KeyCodec.hintFor(provider, KeyCodec.cleanToken(rawValue)),
                "storage",
            )
        }
        // Audit H2: an unreadable pool is not an empty pool — dedupe
        // and caps computed over nothing would corrupt the real rows.
        val existing = allLockedOrNull()?.toMutableList()
            ?: return AddKeyResult.Invalid(
                KeyCodec.hintFor(provider, KeyCodec.cleanToken(rawValue)),
                "storage",
            )
        val counts = existing.groupingBy { it.provider }.eachCount().toMutableMap()
        val quarantinedDisabled = quarantinedDisabledValuesLocked()
            ?: return AddKeyResult.Invalid(
                KeyCodec.hintFor(provider, KeyCodec.cleanToken(rawValue)),
                "storage",
            )
        val editor = prefs.edit()
        val result = addLocked(
            rawValue, provider, group, label, nowMs, existing, counts,
            editor, quarantinedDisabled,
        )
        if ((result is AddKeyResult.Added || result is AddKeyResult.Exists) &&
            !runCatching { editor.commit() }.getOrDefault(false)
        ) {
            AddKeyResult.Invalid(
                KeyCodec.hintFor(provider, KeyCodec.cleanToken(rawValue)),
                "storage",
            )
        } else {
            result
        }
    }

    /**
     * Bulk paste: one key per line (comma/semicolon also split),
     * provider auto-detected per key, Gmail/group label taken per
     * line/section from the paste itself (see
     * [KeyCodec.parseBulkGrouped]); [group] is only the fallback
     * for unlabelled keys. [defaultProvider] is used only for lines
     * whose prefix is unrecognized. Capped at
     * [KeyCodec.MAX_BULK_TOKENS] tokens (a whole 300+-key pool fits
     * in one paste) and done in ONE scan + ONE commit (audit M5)
     * instead of decrypt-all per key. Re-pasting an already-saved
     * key with a Gmail label (re)groups it. Callers must run this
     * off the main thread. Per-line results carry hints only, never
     * values.
     */
    fun addBulk(
        text: String,
        defaultProvider: KeyProvider? = null,
        group: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): BulkAddResult = synchronized(lock) {
        val inputTruncated = text.length > KeyCodec.MAX_BULK_CHARS
        val (entries, truncated) =
            KeyCodec.capBulkEntries(KeyCodec.parseBulkGrouped(text))
        if (storageIsMemoryOnly || isScopeBlocked()) {
            return BulkAddResult(
                results = entries.map { entry ->
                    AddKeyResult.Invalid(
                        KeyCodec.hintFor(
                            KeyCodec.detectProvider(entry.token)
                                ?: defaultProvider,
                            entry.token,
                        ),
                        "storage",
                    )
                },
                truncated = truncated,
                inputTruncated = inputTruncated,
            )
        }
        val existing = allLockedOrNull()?.toMutableList()
            ?: return BulkAddResult(
                results = entries.map { entry ->
                    AddKeyResult.Invalid(
                        KeyCodec.hintFor(
                            KeyCodec.detectProvider(entry.token)
                                ?: defaultProvider,
                            entry.token,
                        ),
                        "storage",
                    )
                },
                truncated = truncated,
                inputTruncated = inputTruncated,
            )
        val counts = existing.groupingBy { it.provider }.eachCount().toMutableMap()
        val quarantinedDisabled = quarantinedDisabledValuesLocked()
        if (quarantinedDisabled == null) {
            return BulkAddResult(
                results = entries.map { entry ->
                    AddKeyResult.Invalid(
                        KeyCodec.hintFor(
                            KeyCodec.detectProvider(entry.token)
                                ?: defaultProvider,
                            entry.token,
                        ),
                        "storage",
                    )
                },
                truncated = truncated,
                inputTruncated = inputTruncated,
            )
        }
        val editor = prefs.edit()
        var overrides = 0
        val results = entries.map { entry ->
            val token = entry.token
            // A recognised prefix always wins; the default provider is
            // only a fallback for unrecognized lines.
            val detected = KeyCodec.detectProvider(token)
            if (detected != null && defaultProvider != null &&
                detected != defaultProvider
            ) {
                overrides++
            }
            addLocked(
                token, detected ?: defaultProvider,
                entry.group.ifBlank { group }, "", nowMs,
                existing, counts, editor, quarantinedDisabled,
            )
        }
        val committed = runCatching { editor.commit() }.getOrDefault(false)
        BulkAddResult(
            results = if (committed) {
                results
            } else {
                // Exists rows may carry a provider correction in the
                // same failed commit: report them as storage failures
                // too, not as safely stored (audit L3).
                results.map { result ->
                    when (result) {
                        is AddKeyResult.Added ->
                            AddKeyResult.Invalid(result.key.hint, "storage")
                        is AddKeyResult.Exists ->
                            AddKeyResult.Invalid(result.key.hint, "storage")
                        else -> result
                    }
                }
            },
            truncated = truncated,
            prefixOverrides = overrides,
            inputTruncated = inputTruncated,
            groupCount = if (committed) {
                results.mapNotNull { result ->
                    when (result) {
                        is AddKeyResult.Added -> result.key.group
                        is AddKeyResult.Exists -> result.key.group
                        else -> null
                    }
                }.map { KeyCodec.normalizeGroup(it) }
                    .filter { it.isNotEmpty() }
                    .distinct().size
            } else {
                0
            },
        )
    }

    /**
     * Values of quarantined rows carrying a disabled verdict, or
     * null when storage could not be read (fail closed like the
     * add path's other reads). Re-adding such a value — as a
     * fresh row or over an enabled active duplicate — must
     * inherit the disabled verdict, exactly as a delete
     * tombstone does: otherwise a 401/leaked key quarantined
     * under another account resurrects enabled when pasted again
     * signed-out or under a different account.
     */
    private fun quarantinedDisabledValuesLocked(): Set<String>? {
        val all = safeAllOrNull() ?: return null
        val values = HashSet<String>()
        for ((name, raw) in all) {
            if (!name.startsWith("q:") || raw !is String) continue
            val key = KeyCodec.decode(
                name.substringAfterLast(':'), raw,
            ) ?: continue
            if (key.disabled) values += key.value
        }
        return values
    }

    /** Shared add path; [existing]/[counts] are updated in place. */
    private fun addLocked(
        rawValue: String,
        provider: KeyProvider?,
        group: String,
        label: String,
        nowMs: Long,
        existing: MutableList<StoredKey>,
        counts: MutableMap<KeyProvider, Int>,
        editor: SharedPreferences.Editor,
        quarantinedDisabled: Set<String>,
    ): AddKeyResult {
        val value = KeyCodec.cleanToken(rawValue)
        val resolved = provider ?: KeyCodec.detectProvider(value)
            ?: return AddKeyResult.Unrecognized(KeyCodec.hintFor(null, value))
        val hint = KeyCodec.hintFor(resolved, value)
        if (!KeyCodec.looksWellFormed(resolved, value)) {
            return AddKeyResult.Invalid(hint, "malformed")
        }
        val duplicateIndex = existing.indexOfFirst { it.value == value }
        if (duplicateIndex >= 0) {
            val duplicate = existing[duplicateIndex]
            var updated = duplicate
            if (duplicate.provider != resolved &&
                (counts[resolved] ?: 0) < KeyCodec.MAX_KEYS_PER_PROVIDER
            ) {
                // Correction must not push the target provider past
                // its cap (audit L6); at cap the provider stays.
                updated = updated.copy(provider = resolved)
                counts[duplicate.provider] =
                    (counts[duplicate.provider] ?: 1) - 1
                counts[resolved] = (counts[resolved] ?: 0) + 1
            }
            // Re-pasting a saved key WITH a Gmail label (re)groups
            // it: pools added before per-Gmail labels existed, or
            // under one blanket group, are organised by re-pasting
            // the labelled list — no delete/re-add needed. A blank
            // label never erases an existing group.
            val newGroup = KeyCodec.displayGroup(group)
            if (newGroup.isNotBlank() &&
                KeyCodec.normalizeGroup(newGroup) !=
                KeyCodec.normalizeGroup(duplicate.group)
            ) {
                updated = updated.copy(group = newGroup)
            }
            // A quarantined copy of this value carries a disabled
            // verdict: the active duplicate inherits it instead
            // of staying enabled (see
            // quarantinedDisabledValuesLocked).
            if (!updated.disabled && value in quarantinedDisabled) {
                updated = updated.copy(disabled = true)
            }
            if (updated != duplicate) {
                existing[duplicateIndex] = updated
                editor.putString(
                    prefKey(updated.id),
                    KeyCodec.encode(updated),
                )
            }
            return AddKeyResult.Exists(updated.masked())
        }
        if ((counts[resolved] ?: 0) >= KeyCodec.MAX_KEYS_PER_PROVIDER) {
            return AddKeyResult.Invalid(hint, "pool-full")
        }
        val ownerHash = sessionOwnerHashLocked()
            ?: return AddKeyResult.Invalid(hint, "storage")
        val stored = StoredKey(
            id = KeyCodec.newId(),
            provider = resolved,
            value = value,
            group = KeyCodec.displayGroup(group),
            label = label.trim().take(KeyCodec.MAX_LABEL_CHARS),
            addedAtMs = nowMs,
            // Audit L4: re-adding a previously deleted DISABLED key
            // (401/leaked) must not resurrect it enabled; same for
            // a value whose quarantined copy is disabled.
            disabled = tombstoneDisabledLocked(value) ||
                value in quarantinedDisabled,
            ownerUidHash = ownerHash,
        )
        existing += stored
        counts[resolved] = (counts[resolved] ?: 0) + 1
        editor.putString(prefKey(stored.id), KeyCodec.encode(stored))
        return AddKeyResult.Added(stored.masked())
    }

    /** Masked list, optionally for one provider, oldest first. */
    fun listMasked(provider: KeyProvider? = null): List<MaskedKey> =
        synchronized(lock) {
            if (isScopeBlocked()) return emptyList()
            allLocked()
                .filter { provider == null || it.provider == provider }
                .sortedWith(compareBy({ it.provider.id }, { it.addedAtMs }))
                .map { it.masked() }
        }

    fun count(provider: KeyProvider? = null): Int = listMasked(provider).size

    /**
     * Committed delete (M4): a deleted key must not resurrect. A
     * tombstone hash of the value keeps a disabled verdict across a
     * delete/re-add (audit L4); tombstones are capped oldest-first.
     * Note commit-failure semantics (audit M7): SharedPreferences
     * applies to its in-memory map before the disk write, so a false
     * return means "may not survive restart", not "did not happen"
     * — callers re-read state before reporting.
     */
    fun delete(id: String): Boolean = synchronized(lock) {
        val stored = storedLocked(id) ?: return false
        runCatching {
            val editor = prefs.edit().remove(prefKey(id))
            val tombstone = tombstoneKey(stored.value)
            editor.putString(
                tombstone,
                "${if (stored.disabled) "1" else "0"}|${System.currentTimeMillis()}",
            )
            pruneTombstonesLocked(editor, keepKey = tombstone)
            editor.commit()
        }.getOrDefault(false)
    }

    private fun tombstoneKey(value: String): String =
        "t:" + KeyCodec.idFor(value).removePrefix("key-")

    private fun tombstoneDisabledLocked(value: String): Boolean =
        safeGet(tombstoneKey(value))?.startsWith("1|") == true

    private fun pruneTombstonesLocked(
        editor: SharedPreferences.Editor,
        keepKey: String,
    ) {
        val all = safeAllOrNull() ?: return
        // The tombstone being written is excluded from eviction:
        // at the cap, re-deleting a key whose OLD tombstone is the
        // oldest made prune remove(keepKey) after putString(keepKey)
        // in the same editor, silently dropping the disabled
        // verdict this delete just recorded — a re-add then
        // resurrected the dead key enabled. It also double-counted
        // a rewrite as a new row, evicting one extra.
        val tombstones = all.entries
            .filter { it.key.startsWith("t:") && it.key != keepKey }
            .sortedBy {
                (it.value as? String)?.substringAfter('|')?.toLongOrNull() ?: 0L
            }
        val excess = tombstones.size + 1 - KeyCodec.MAX_TOMBSTONES
        if (excess > 0) {
            tombstones.take(excess).forEach { editor.remove(it.key) }
        }
    }

    /** Manual enable/disable, committed (M4). Sticky until re-enabled. */
    fun setDisabled(id: String, disabled: Boolean): Boolean = synchronized(lock) {
        val (name, stored) = storedAnywhereLocked(id) ?: return false
        if (stored.disabled == disabled) {
            true
        } else {
            runCatching {
                prefs.edit()
                    .putString(
                        name,
                        KeyCodec.encode(stored.copy(disabled = disabled)),
                    )
                    .commit()
            }.getOrDefault(false)
        }
    }

    /**
     * Row for [id] whether active or quarantined, with its prefs
     * name (audit M4): a verdict landing after an account switch
     * must still disable the quarantined row, or a leaked key
     * revives unparked when its owner returns. Not gated on the
     * scope-block — recording a verdict is always safe.
     */
    private fun storedAnywhereLocked(id: String): Pair<String, StoredKey>? {
        storedLocked(id)?.let { return prefKey(id) to it }
        val all = safeAllOrNull() ?: return null
        for ((name, raw) in all) {
            if (!name.startsWith("q:") ||
                name.substringAfterLast(':') != id || raw !is String
            ) {
                continue
            }
            KeyCodec.decode(id, raw)?.let { return name to it }
        }
        return null
    }

    /**
     * True when a DECODABLE row for [id] exists active or
     * quarantined; null = unreadable. Pass-5 L3: an undecodable row
     * must not count — verdicts recorded against a key that can
     * never be listed or used are orphan state.
     */
    internal fun existsAnywhere(id: String): Boolean? = synchronized(lock) {
        val all = safeAllOrNull() ?: return null
        all.entries.any { (name, raw) ->
            val matches = name == prefKey(id) ||
                (name.startsWith("q:") && name.substringAfterLast(':') == id)
            matches && raw is String && KeyCodec.decode(id, raw) != null
        }
    }

    /**
     * Session uid hash keys added/leased right now belong to
     * ("" = signed out / unbound), or null when unreadable
     * (pass-5 M9 lease binding).
     */
    internal fun currentSessionUidHash(): String? = synchronized(lock) {
        sessionOwnerHashLocked()
    }

    /**
     * Run [block] under the process-wide store lock (pass-5 L4):
     * KeyPool.prune re-checks + commits under it so a key added
     * mid-prune cannot have its fresh state row deleted as an
     * orphan. Lock order stays pool -> store everywhere.
     */
    internal fun <T> withSharedLock(block: () -> T): T =
        synchronized(lock) { block() }

    /**
     * The full key value, for the provider call path and the key tester
     * ONLY. Callers must never log it, display it, or put it in an
     * error message / exception.
     */
    fun keyValue(id: String): String? = synchronized(lock) {
        if (isScopeBlocked()) null else storedLocked(id)?.value
    }

    internal fun stored(id: String): StoredKey? = synchronized(lock) {
        if (isScopeBlocked()) null else storedLocked(id)
    }

    internal fun allStored(provider: KeyProvider? = null): List<StoredKey> =
        synchronized(lock) {
            if (isScopeBlocked()) {
                emptyList()
            } else {
                allLocked().filter { provider == null || it.provider == provider }
            }
        }

    /**
     * Resolve a key by its VALUE (audit H1 — the keys-slice half).
     *
     * New keys carry random UUID ids, so `stored(KeyCodec.idFor(v))`
     * finds nothing for them. WIRING (core/Wiring.kt recording
     * interceptor, owned by core): replace
     * `store.stored(KeyCodec.idFor(value))?.takeIf { it.value == value }`
     * with `store.storedByValue(value)` (pass the provider when the
     * request path knows it to narrow the scan). Until that one-line
     * change lands, real-call recording stays dead for UUID-id keys.
     * Never log [value].
     */
    internal fun storedByValue(
        value: String,
        provider: KeyProvider? = null,
    ): StoredKey? = synchronized(lock) {
        if (isScopeBlocked()) {
            null
        } else {
            KeyCodec.findByValue(allLocked(), value, provider)
        }
    }

    /**
     * Ids of active AND quarantined keys, so KeyPool.prune does not
     * drop a quarantined key's park/uses state (it must survive
     * until the owner returns).
     */
    internal fun knownIds(): Set<String>? = synchronized(lock) {
        // Audit H2: null on read failure, never an empty set — prune
        // treating unreadable as "no keys" deleted every state row.
        val all = safeAllOrNull() ?: return null
        all.keys.mapNotNull { name ->
            when {
                name.startsWith("k:") -> name.removePrefix("k:")
                name.startsWith("q:") -> name.substringAfterLast(':')
                else -> null
            }
        }.toSet()
    }

    private fun prefKey(id: String): String = "k:$id"

    /** Read guard (M3): a decrypt throw reads as absent + reset flag. */
    private fun safeGet(name: String): String? =
        safeGetResult(name).getOrNull()

    /**
     * Read that DISTINGUISHES failure from absence (audit H2):
     * security-critical consumers (scope, claim, prune, add) must
     * fail closed on a throw instead of treating it as empty.
     */
    private fun safeGetResult(name: String): Result<String?> =
        runCatching { prefs.getString(name, null) }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }

    /** All rows, or null when the read threw (audit H2). */
    private fun safeAllOrNull(): Map<String, *>? =
        runCatching { prefs.all }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }
            .getOrNull()

    private fun allLockedOrNull(): List<StoredKey>? =
        safeAllOrNull()?.entries?.mapNotNull { (name, value) ->
            if (!name.startsWith("k:") || value !is String) {
                null
            } else {
                KeyCodec.decode(name.removePrefix("k:"), value)
            }
        }

    private fun storedLocked(id: String): StoredKey? {
        val line = safeGet(prefKey(id)) ?: return null
        return KeyCodec.decode(id, line)
    }

    private fun allLocked(): List<StoredKey> =
        allLockedOrNull() ?: emptyList()

    private companion object {
        const val PREFS_FILE = "wba_keys_encrypted"
        const val META_OWNER_UID = "meta:ownerUid"
        const val META_SESSION_UID = "meta:sessionUid"
        val sharedLock = Any()
    }
}

/** Uid hash whose scope failed/pending; key use blocked until fixed. */
@Volatile
private var scopeBlockedForHash: String? = null

/**
 * Block key use until scoping for [uid] completes (audit M1/M6):
 * AuthManager calls this synchronously on the auth callback before
 * launching IO scoping, closing the window where a persisted
 * different-account session could burn the previous pool. No
 * storage is touched, so it is main-thread safe.
 */
internal fun markKeyScopePending(uid: String) {
    scopeBlockedForHash = KeyCodec.uidHash(uid)
}

/** Current blocked hash, for generation-guard tests (audit H1). */
internal fun keyScopeBlockedHash(): String? = scopeBlockedForHash

/** Clear any block (sign-out verified by caller / tests). */
internal fun clearKeyScopeBlock() {
    scopeBlockedForHash = null
}
