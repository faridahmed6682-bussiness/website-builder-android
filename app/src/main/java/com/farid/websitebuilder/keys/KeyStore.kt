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
 * display surface gets [MaskedKey] (first-4-char hint only, mirroring
 * the website's key-pool hint rule — see findings R2).
 *
 * Provider ids match the website pool doc ids: gemini / groq /
 * openrouter, plus "custom" for any other OpenAI-compatible key the
 * user pastes (Android-only; the website pool has no custom provider).
 */
enum class KeyProvider(val id: String, val displayName: String) {
    GEMINI("gemini", "Gemini"),
    GROQ("groq", "Groq"),
    OPENROUTER("openrouter", "OpenRouter"),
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
) {
    val added: Int get() = results.count { it is AddKeyResult.Added }
    val exists: Int get() = results.count { it is AddKeyResult.Exists }
    val unrecognized: Int get() = results.count { it is AddKeyResult.Unrecognized }
    val invalid: Int get() = results.count { it is AddKeyResult.Invalid }
}

/** Outcome of binding the on-device key pool to a signed-in account. */
enum class AccountScopeResult {
    /** Already bound to this account (or legacy pool claimed by it). */
    BOUND,

    /** Pool belonged to a different account; its keys were cleared. */
    CLEARED_PREVIOUS,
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

/** True when [fileName] had to be reset / fell back to memory (M3). */
internal fun encryptedPrefsWasReset(fileName: String): Boolean =
    synchronized(encryptedPrefsCache) { fileName in encryptedPrefsResetFiles }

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
 * Never throws (audit M3): ESP creation can fail on keystore
 * corruption / restore onto a new device / master-key invalidation,
 * and an uncaught throw here crash-looped every KeyStore/KeyPool
 * construction. Recovery: delete the corrupt prefs file and recreate
 * once (keys are re-enterable). The shared master-key alias is NOT
 * deleted — other ESP files still decrypt with it. If recreation
 * also fails, fall back to in-memory prefs for the process: the app
 * keeps working, nothing is written in plaintext, and
 * [encryptedPrefsWasReset] lets the UI warn that keys must be
 * re-entered. (security-crypto 1.1.0-alpha06 is deprecated; migrating
 * off ESP is a separate, larger change.)
 */
internal fun encryptedPrefs(context: Context, fileName: String): SharedPreferences =
    synchronized(encryptedPrefsCache) {
        encryptedPrefsCache.getOrPut(fileName) {
            runCatching { createEncryptedPrefs(context, fileName) }
                .getOrElse {
                    encryptedPrefsResetFiles += fileName
                    runCatching {
                        context.applicationContext.deleteSharedPreferences(fileName)
                    }
                    runCatching { createEncryptedPrefs(context, fileName) }
                        .getOrElse { MemoryPrefs() }
                }
        }
    }

/** Process-lifetime fallback when encrypted storage is unusable. */
private class MemoryPrefs : SharedPreferences {
    private val map = HashMap<String, Any?>()
    private val listeners =
        mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): Map<String, *> = synchronized(map) { HashMap(map) }
    override fun getString(key: String, defValue: String?): String? =
        synchronized(map) { map[key] as? String ?: defValue }
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        synchronized(map) {
            @Suppress("UNCHECKED_CAST")
            (map[key] as? Set<String>) ?: defValues
        }
    override fun getInt(key: String, defValue: Int): Int =
        synchronized(map) { map[key] as? Int ?: defValue }
    override fun getLong(key: String, defValue: Long): Long =
        synchronized(map) { map[key] as? Long ?: defValue }
    override fun getFloat(key: String, defValue: Float): Float =
        synchronized(map) { map[key] as? Float ?: defValue }
    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        synchronized(map) { map[key] as? Boolean ?: defValue }
    override fun contains(key: String): Boolean = synchronized(map) { key in map }
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        synchronized(listeners) { listeners += listener }
    }
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        synchronized(listeners) { listeners -= listener }
    }

    private inner class Editor : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { pending[key] = value }
        override fun putStringSet(
            key: String,
            values: Set<String>?,
        ): SharedPreferences.Editor = apply { pending[key] = values }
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
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            val changed: List<String>
            synchronized(map) {
                if (clearAll) map.clear()
                for ((key, value) in pending) {
                    if (value == null) map.remove(key) else map[key] = value
                }
                changed = pending.keys.toList()
            }
            val snapshot = synchronized(listeners) { listeners.toList() }
            for (listener in snapshot) {
                for (key in changed) {
                    listener.onSharedPreferenceChanged(this@MemoryPrefs, key)
                }
            }
        }
    }
}

/**
 * Pure parsing / codec helpers (no Android types) so they stay unit
 * testable on the JVM. No org.json anywhere in this slice.
 */
internal object KeyCodec {
    const val MAX_KEYS_PER_PROVIDER = 50
    const val MAX_LABEL_CHARS = 40

    /** Per-paste token cap (audit M5): one paste cannot ANR the app. */
    const val MAX_BULK_TOKENS = 200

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

    /** Display hint: provider prefix only, never secret characters. */
    fun hintFor(provider: KeyProvider?, value: String): String = when {
        value.startsWith("AIza") -> "AIza"
        value.startsWith("AQ.") -> "AQ."
        value.startsWith("gsk_") -> "gsk_"
        value.startsWith("sk-or-") -> "sk-or-"
        value.startsWith("sk-") -> "sk-"
        provider == KeyProvider.CUSTOM -> "custom"
        else -> "••••"
    }

    /** Group labels group case-insensitively (audit L7). */
    fun normalizeGroup(group: String): String =
        group.trim().lowercase().take(MAX_LABEL_CHARS)

    /** Caps a bulk token list; returns (kept, droppedCount). */
    fun capBulk(tokens: List<String>): Pair<List<String>, Int> =
        if (tokens.size <= MAX_BULK_TOKENS) {
            tokens to 0
        } else {
            tokens.take(MAX_BULK_TOKENS) to (tokens.size - MAX_BULK_TOKENS)
        }

    /**
     * Provider detection by prefix only (a live test proves validity):
     * Gemini `AIza…` / `AQ.…`, Groq `gsk_…`, OpenRouter `sk-or-v1-…`
     * (findings R2). A bare `sk-…` is treated as a custom
     * OpenAI-compatible key. Anything else is unrecognized.
     */
    fun detectProvider(value: String): KeyProvider? = when {
        value.startsWith("AIza") || value.startsWith("AQ.") -> KeyProvider.GEMINI
        value.startsWith("gsk_") -> KeyProvider.GROQ
        value.startsWith("sk-or-") -> KeyProvider.OPENROUTER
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
            KeyProvider.CUSTOM -> true
        }
    }

    /**
     * Splits a bulk paste into candidate key tokens: one per line, also
     * comma/semicolon separated; tolerates `NAME=value` env lines,
     * bullets, numbering and surrounding quotes/backticks.
     */
    fun parseBulk(text: String): List<String> =
        text.split('\n', ',', ';')
            .map { cleanToken(it) }
            .filter { it.isNotEmpty() }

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

    // Storage line: v1|provider|group|label|addedAtMs|disabled|value
    // Free-text fields and the value are Base64url so delimiters in user
    // labels can never corrupt the record.
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()

    private fun enc(s: String): String =
        encoder.encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun dec(s: String): String =
        String(decoder.decode(s), Charsets.UTF_8)

    fun encode(key: StoredKey): String = listOf(
        "v1",
        key.provider.id,
        enc(key.group),
        enc(key.label),
        key.addedAtMs.toString(),
        if (key.disabled) "1" else "0",
        enc(key.value),
    ).joinToString("|")

    fun decode(id: String, line: String): StoredKey? = runCatching {
        val parts = line.split("|")
        if (parts.size != 7 || parts[0] != "v1") return null
        val provider = KeyProvider.fromId(parts[1]) ?: return null
        StoredKey(
            id = id,
            provider = provider,
            group = normalizeGroup(dec(parts[2])),
            label = dec(parts[3]),
            addedAtMs = parts[4].toLong(),
            disabled = parts[5] == "1",
            value = dec(parts[6]),
        )
    }.getOrNull()
}

class KeyStore(context: Context) {

    private val prefs: SharedPreferences = encryptedPrefs(context, PREFS_FILE)

    // Process-wide, not per-instance: App, the Keys screen and the
    // health checker each hold their own KeyStore over the same file,
    // so a per-instance lock would not exclude check-then-write races
    // (duplicate add, lost disable) between them.
    private val lock: Any get() = sharedLock

    /** True when encrypted storage had to be reset (audit M3). */
    val storageWasReset: Boolean get() = encryptedPrefsWasReset(PREFS_FILE)

    /** Account uid this pool is bound to, or null if never bound. */
    fun ownerUid(): String? = synchronized(lock) {
        prefs.getString(META_OWNER_UID, null)?.takeIf { it.isNotBlank() }
    }

    /**
     * Bind the pool to [uid] (audit M2). A pool bound to a different
     * account is cleared first, so a new sign-in never inherits (or
     * burns) the previous account's keys. A never-bound (legacy) pool
     * is claimed by the first account that binds it — those keys were
     * entered on this device before scoping existed. Committed
     * synchronously so process death cannot resurrect cleared keys.
     */
    fun scopeToAccount(uid: String): AccountScopeResult = synchronized(lock) {
        val clean = uid.trim()
        require(clean.isNotEmpty()) { "uid must not be blank" }
        val current = prefs.getString(META_OWNER_UID, null)
        if (current == clean) return AccountScopeResult.BOUND
        val editor = prefs.edit()
        if (!current.isNullOrBlank()) {
            prefs.all.keys.filter { it.startsWith("k:") }
                .forEach { editor.remove(it) }
        }
        editor.putString(META_OWNER_UID, clean)
        editor.commit()
        if (current.isNullOrBlank()) {
            AccountScopeResult.BOUND
        } else {
            AccountScopeResult.CLEARED_PREVIOUS
        }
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
        val existing = allLocked().toMutableList()
        val counts = existing.groupingBy { it.provider }.eachCount().toMutableMap()
        val editor = prefs.edit()
        val result = addLocked(
            rawValue, provider, group, label, nowMs, existing, counts, editor,
        )
        if ((result is AddKeyResult.Added || result is AddKeyResult.Exists) &&
            !editor.commit()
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
     * provider auto-detected per key. [defaultProvider] is used only
     * for lines whose prefix is unrecognized. Capped at
     * [KeyCodec.MAX_BULK_TOKENS] tokens and done in ONE scan + ONE
     * commit (audit M5) instead of decrypt-all per key. Callers must
     * run this off the main thread. Per-line results carry hints
     * only, never values.
     */
    fun addBulk(
        text: String,
        defaultProvider: KeyProvider? = null,
        group: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): BulkAddResult = synchronized(lock) {
        val (tokens, truncated) = KeyCodec.capBulk(KeyCodec.parseBulk(text))
        val existing = allLocked().toMutableList()
        val counts = existing.groupingBy { it.provider }.eachCount().toMutableMap()
        val editor = prefs.edit()
        var overrides = 0
        val results = tokens.map { token ->
            // A recognised prefix always wins; the default provider is
            // only a fallback for unrecognized lines.
            val detected = KeyCodec.detectProvider(token)
            if (detected != null && defaultProvider != null &&
                detected != defaultProvider
            ) {
                overrides++
            }
            addLocked(
                token, detected ?: defaultProvider, group, "", nowMs,
                existing, counts, editor,
            )
        }
        val committed = editor.commit()
        BulkAddResult(
            results = if (committed) {
                results
            } else {
                results.map { result ->
                    if (result is AddKeyResult.Added) {
                        AddKeyResult.Invalid(result.key.hint, "storage")
                    } else {
                        result
                    }
                }
            },
            truncated = truncated,
            prefixOverrides = overrides,
        )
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
            if (duplicate.provider != resolved) {
                val corrected = duplicate.copy(provider = resolved)
                existing[duplicateIndex] = corrected
                counts[duplicate.provider] =
                    (counts[duplicate.provider] ?: 1) - 1
                counts[resolved] = (counts[resolved] ?: 0) + 1
                editor.putString(prefKey(corrected.id), KeyCodec.encode(corrected))
                return AddKeyResult.Exists(corrected.masked())
            }
            return AddKeyResult.Exists(duplicate.masked())
        }
        if ((counts[resolved] ?: 0) >= KeyCodec.MAX_KEYS_PER_PROVIDER) {
            return AddKeyResult.Invalid(hint, "pool-full")
        }
        val stored = StoredKey(
            id = KeyCodec.newId(),
            provider = resolved,
            value = value,
            group = KeyCodec.normalizeGroup(group),
            label = label.trim().take(KeyCodec.MAX_LABEL_CHARS),
            addedAtMs = nowMs,
            disabled = false,
        )
        existing += stored
        counts[resolved] = (counts[resolved] ?: 0) + 1
        editor.putString(prefKey(stored.id), KeyCodec.encode(stored))
        return AddKeyResult.Added(stored.masked())
    }

    /** Masked list, optionally for one provider, oldest first. */
    fun listMasked(provider: KeyProvider? = null): List<MaskedKey> =
        synchronized(lock) {
            allLocked()
                .filter { provider == null || it.provider == provider }
                .sortedWith(compareBy({ it.provider.id }, { it.addedAtMs }))
                .map { it.masked() }
        }

    fun count(provider: KeyProvider? = null): Int = listMasked(provider).size

    /** Committed delete (M4): a deleted key must not resurrect. */
    fun delete(id: String): Boolean = synchronized(lock) {
        if (storedLocked(id) == null) {
            false
        } else {
            prefs.edit().remove(prefKey(id)).commit()
        }
    }

    /** Manual enable/disable, committed (M4). Sticky until re-enabled. */
    fun setDisabled(id: String, disabled: Boolean): Boolean = synchronized(lock) {
        val stored = storedLocked(id) ?: return false
        if (stored.disabled == disabled) {
            true
        } else {
            prefs.edit()
                .putString(prefKey(id), KeyCodec.encode(stored.copy(disabled = disabled)))
                .commit()
        }
    }

    /**
     * The full key value, for the provider call path and the key tester
     * ONLY. Callers must never log it, display it, or put it in an
     * error message / exception.
     */
    fun keyValue(id: String): String? = synchronized(lock) { storedLocked(id)?.value }

    internal fun stored(id: String): StoredKey? = synchronized(lock) { storedLocked(id) }

    internal fun allStored(provider: KeyProvider? = null): List<StoredKey> =
        synchronized(lock) {
            allLocked().filter { provider == null || it.provider == provider }
        }

    private fun prefKey(id: String): String = "k:$id"

    private fun storedLocked(id: String): StoredKey? {
        val line = prefs.getString(prefKey(id), null) ?: return null
        return KeyCodec.decode(id, line)
    }

    private fun allLocked(): List<StoredKey> =
        prefs.all.entries.mapNotNull { (name, value) ->
            if (!name.startsWith("k:") || value !is String) {
                null
            } else {
                KeyCodec.decode(name.removePrefix("k:"), value)
            }
        }

    private companion object {
        const val PREFS_FILE = "wba_keys_encrypted"
        const val META_OWNER_UID = "meta:ownerUid"
        val sharedLock = Any()
    }
}
