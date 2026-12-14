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
 * surface [noticeBn] (AuthManager publishes it; MainActivity should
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
) {
    enum class Outcome {
        /** Bound to this account (quarantine/restore may have run). */
        BOUND,

        /** Storage failed: pool left unscoped, key use is blocked. */
        FAILED,
    }

    val isBound: Boolean get() = outcome == Outcome.BOUND

    /** Bengali user notice, or null when nothing worth saying happened. */
    fun noticeBn(): String? = when {
        outcome == Outcome.FAILED ->
            "কীগুলো এই অ্যাকাউন্টের সঙ্গে যুক্ত করা যায়নি — " +
                "নিরাপত্তার জন্য কী ব্যবহার বন্ধ রাখা হয়েছে। " +
                "আবার সাইন ইন করে চেষ্টা করুন।"
        quarantined > 0 || restored > 0 || claimedUnbound > 0 -> buildString {
            if (quarantined > 0) {
                append(
                    "আগের অ্যাকাউন্টের ${quarantined}টি কী মুছে ফেলা হয়নি — " +
                        "আলাদা করে রাখা হয়েছে, ওই অ্যাকাউন্টে আবার " +
                        "সাইন ইন করলেই ফিরে আসবে। ",
                )
            }
            if (restored > 0) append("আপনার আগের ${restored}টি কী ফিরিয়ে আনা হয়েছে। ")
            if (claimedUnbound > 0) {
                append(
                    "সাইন আউট অবস্থায় যোগ করা ${claimedUnbound}টি কী " +
                        "এই অ্যাকাউন্টের সঙ্গে যুক্ত করা হয়েছে।",
                )
            }
        }.trim()
        else -> null
    }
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
    synchronized(encryptedPrefsCache) { encryptedPrefsResetFiles += fileName }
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
 * Never throws (audit M3): ESP creation can fail on keystore
 * corruption / restore onto a new device / master-key invalidation,
 * and an uncaught throw here crash-looped every KeyStore/KeyPool
 * construction. Recovery order: retry creation once WITHOUT
 * deleting (transient keystore errors must not destroy keys), only
 * then delete the corrupt prefs file and recreate. The shared
 * master-key alias is NOT deleted — other ESP files still decrypt
 * with it. If recreation also fails, fall back to in-memory prefs
 * for the process: the app keeps working, nothing is written in
 * plaintext, [encryptedPrefsWasReset] lets the UI warn, and
 * [encryptedPrefsIsMemoryOnly] lets it refuse adds that would
 * silently vanish. (security-crypto 1.1.0-alpha06 is deprecated;
 * migrating off ESP is a separate, larger change.)
 */
internal fun encryptedPrefs(context: Context, fileName: String): SharedPreferences =
    synchronized(encryptedPrefsCache) {
        encryptedPrefsCache.getOrPut(fileName) {
            runCatching { createEncryptedPrefs(context, fileName) }
                .recoverCatching { createEncryptedPrefs(context, fileName) }
                .getOrElse {
                    encryptedPrefsResetFiles += fileName
                    runCatching {
                        context.applicationContext.deleteSharedPreferences(fileName)
                    }
                    runCatching { createEncryptedPrefs(context, fileName) }
                        .getOrElse {
                            encryptedPrefsMemoryFiles += fileName
                            MemoryPrefs()
                        }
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
     * Per-paste input cap in chars, applied BEFORE splitting (audit
     * L6): 200 tokens × 512-char max key + labels/newlines headroom.
     * A multi-MB paste must not be fully parsed to keep 200 tokens.
     */
    const val MAX_BULK_CHARS = 160_000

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

    /** Stable non-reversible account tag for rows/quarantine (H2). */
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
        val firstToken = parseBulk(pasted).firstOrNull() ?: return false
        return firstToken.length >= 20 && firstToken in clipText
    }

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
        text.take(MAX_BULK_CHARS)
            .split('\n', ',', ';')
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

class KeyStore(context: Context) {

    private val prefs: SharedPreferences = encryptedPrefs(context, PREFS_FILE)

    // Process-wide, not per-instance: App, the Keys screen and the
    // health checker each hold their own KeyStore over the same file,
    // so a per-instance lock would not exclude check-then-write races
    // (duplicate add, lost disable) between them.
    private val lock: Any get() = sharedLock

    /** True when encrypted storage had to be reset (audit M3). */
    val storageWasReset: Boolean get() = encryptedPrefsWasReset(PREFS_FILE)

    /** True when keys would vanish on process death (audit M3). */
    val storageIsMemoryOnly: Boolean get() = encryptedPrefsIsMemoryOnly(PREFS_FILE)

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
    fun noteSignedOut(): Boolean = synchronized(lock) {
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
        val all = safeAll()
        val editor = prefs.edit()
        var quarantined = 0
        var restored = 0
        var claimed = 0
        val activeValues = HashSet<String>()
        // Pass 1: active rows.
        for ((name, raw) in all) {
            if (!name.startsWith("k:") || raw !is String) continue
            val id = name.removePrefix("k:")
            val key = KeyCodec.decode(id, raw) ?: continue
            when {
                key.ownerUidHash == myHash -> activeValues += key.value
                key.ownerUidHash.isEmpty() -> {
                    val bound = key.copy(ownerUidHash = myHash)
                    editor.putString(name, KeyCodec.encode(bound))
                    activeValues += key.value
                    claimed++
                }
                else -> {
                    editor.remove(name)
                    editor.putString(
                        "q:${key.ownerUidHash}:$id",
                        KeyCodec.encode(key),
                    )
                    quarantined++
                }
            }
        }
        // Pass 2: restore this account's quarantined rows. An active
        // row with the same value wins; the quarantine copy is dropped.
        val myQuarantine = "q:$myHash:"
        for ((name, raw) in all) {
            if (!name.startsWith(myQuarantine) || raw !is String) continue
            val id = name.removePrefix(myQuarantine)
            val key = KeyCodec.decode(id, raw) ?: continue
            editor.remove(name)
            if (key.value !in activeValues) {
                editor.putString(
                    prefKey(id),
                    KeyCodec.encode(key.copy(ownerUidHash = myHash)),
                )
                activeValues += key.value
                restored++
            }
        }
        editor.putString(META_OWNER_UID, clean)
        editor.putString(META_SESSION_UID, clean)
        val committed = runCatching { editor.commit() }.getOrDefault(false)
        if (!committed) {
            scopeBlockedForHash = myHash
            return AccountScopeResult(AccountScopeResult.Outcome.FAILED)
        }
        scopeBlockedForHash = null // any successful scope unblocks
        AccountScopeResult(
            outcome = AccountScopeResult.Outcome.BOUND,
            quarantined = quarantined,
            restored = restored,
            claimedUnbound = claimed,
        )
    }

    /** True while a failed scope blocks key use for the session (M1). */
    fun isScopeBlocked(): Boolean = scopeBlockedForHash != null

    /** Owner hash stamped on keys added right now ("" = unbound). */
    private fun sessionOwnerHashLocked(): String =
        safeGet(META_SESSION_UID)?.takeIf { it.isNotBlank() }
            ?.let { KeyCodec.uidHash(it) } ?: ""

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
        val existing = allLocked().toMutableList()
        val counts = existing.groupingBy { it.provider }.eachCount().toMutableMap()
        val editor = prefs.edit()
        val result = addLocked(
            rawValue, provider, group, label, nowMs, existing, counts, editor,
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
        val inputTruncated = text.length > KeyCodec.MAX_BULK_CHARS
        val (tokens, truncated) = KeyCodec.capBulk(KeyCodec.parseBulk(text))
        if (storageIsMemoryOnly || isScopeBlocked()) {
            return BulkAddResult(
                results = tokens.map { token ->
                    AddKeyResult.Invalid(
                        KeyCodec.hintFor(
                            KeyCodec.detectProvider(token) ?: defaultProvider,
                            token,
                        ),
                        "storage",
                    )
                },
                truncated = truncated,
                inputTruncated = inputTruncated,
            )
        }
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
            if (duplicate.provider != resolved &&
                (counts[resolved] ?: 0) < KeyCodec.MAX_KEYS_PER_PROVIDER
            ) {
                // Correction must not push the target provider past
                // its cap (audit L6); at cap the row stays as-is.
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
            group = KeyCodec.displayGroup(group),
            label = label.trim().take(KeyCodec.MAX_LABEL_CHARS),
            addedAtMs = nowMs,
            disabled = false,
            ownerUidHash = sessionOwnerHashLocked(),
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

    /** Committed delete (M4): a deleted key must not resurrect. */
    fun delete(id: String): Boolean = synchronized(lock) {
        if (storedLocked(id) == null) {
            false
        } else {
            runCatching { prefs.edit().remove(prefKey(id)).commit() }
                .getOrDefault(false)
        }
    }

    /** Manual enable/disable, committed (M4). Sticky until re-enabled. */
    fun setDisabled(id: String, disabled: Boolean): Boolean = synchronized(lock) {
        val stored = storedLocked(id) ?: return false
        if (stored.disabled == disabled) {
            true
        } else {
            runCatching {
                prefs.edit()
                    .putString(
                        prefKey(id),
                        KeyCodec.encode(stored.copy(disabled = disabled)),
                    )
                    .commit()
            }.getOrDefault(false)
        }
    }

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
    internal fun knownIds(): Set<String> = synchronized(lock) {
        safeAll().keys.mapNotNull { name ->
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
        runCatching { prefs.getString(name, null) }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }
            .getOrNull()

    /** Read guard (M3): a decrypt throw reads as empty + reset flag. */
    private fun safeAll(): Map<String, *> =
        runCatching { prefs.all }
            .onFailure { encryptedPrefsMarkReset(PREFS_FILE) }
            .getOrDefault(emptyMap())

    private fun storedLocked(id: String): StoredKey? {
        val line = safeGet(prefKey(id)) ?: return null
        return KeyCodec.decode(id, line)
    }

    private fun allLocked(): List<StoredKey> =
        safeAll().entries.mapNotNull { (name, value) ->
            if (!name.startsWith("k:") || value !is String) {
                null
            } else {
                KeyCodec.decode(name.removePrefix("k:"), value)
            }
        }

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
