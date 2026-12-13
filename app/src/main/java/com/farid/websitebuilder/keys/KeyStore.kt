package com.farid.websitebuilder.keys

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.util.Base64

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
    /** First 4 characters only, e.g. "AIza". */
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
        "StoredKey(id=$id, provider=${provider.id}, hint=${value.take(4)}••••, disabled=$disabled)"

    fun masked(): MaskedKey = MaskedKey(
        id = id,
        provider = provider,
        hint = value.take(4),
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

data class BulkAddResult(val results: List<AddKeyResult>) {
    val added: Int get() = results.count { it is AddKeyResult.Added }
    val exists: Int get() = results.count { it is AddKeyResult.Exists }
    val unrecognized: Int get() = results.count { it is AddKeyResult.Unrecognized }
    val invalid: Int get() = results.count { it is AddKeyResult.Invalid }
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

internal fun encryptedPrefs(context: Context, fileName: String): SharedPreferences =
    synchronized(encryptedPrefsCache) {
        encryptedPrefsCache.getOrPut(fileName) {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context.applicationContext,
                fileName,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }

/**
 * Pure parsing / codec helpers (no Android types) so they stay unit
 * testable on the JVM. No org.json anywhere in this slice.
 */
internal object KeyCodec {
    const val MAX_KEYS_PER_PROVIDER = 50
    const val MAX_LABEL_CHARS = 40

    /** Same id shape as the website pool: `key-<first 16 of sha256(value)>`. */
    fun idFor(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return "key-" + digest.joinToString("") { "%02x".format(it) }.take(16)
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

    /** Shape check only; never proves the key works. */
    fun looksWellFormed(provider: KeyProvider, value: String): Boolean {
        if (value.length < 20 || value.length > 512) return false
        if (!KEY_CHARS.matches(value)) return false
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
        // variable name. Key values themselves never contain '=' here
        // because KEY_CHARS excludes it.
        val eq = token.indexOf('=')
        if (eq > 0) {
            val name = token.substring(0, eq).trim().removePrefix("export ").trim()
            if (name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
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
            group = dec(parts[2]),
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

    /**
     * Adds one key. [provider] null means auto-detect from the prefix.
     * Duplicate values (same id) return [AddKeyResult.Exists] and are
     * not stored twice.
     */
    fun addKey(
        rawValue: String,
        provider: KeyProvider? = null,
        group: String = "",
        label: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): AddKeyResult {
        val value = KeyCodec.cleanToken(rawValue)
        val hint = value.take(4)
        val resolved = provider ?: KeyCodec.detectProvider(value)
            ?: return AddKeyResult.Unrecognized(hint)
        if (!KeyCodec.looksWellFormed(resolved, value)) {
            return AddKeyResult.Invalid(hint, "malformed")
        }
        synchronized(lock) {
            val id = KeyCodec.idFor(value)
            storedLocked(id)?.let { return AddKeyResult.Exists(it.masked()) }
            val sameProvider = allLocked().count { it.provider == resolved }
            if (sameProvider >= KeyCodec.MAX_KEYS_PER_PROVIDER) {
                return AddKeyResult.Invalid(hint, "pool-full")
            }
            val stored = StoredKey(
                id = id,
                provider = resolved,
                value = value,
                group = group.trim().take(KeyCodec.MAX_LABEL_CHARS),
                label = label.trim().take(KeyCodec.MAX_LABEL_CHARS),
                addedAtMs = nowMs,
                disabled = false,
            )
            prefs.edit().putString(prefKey(id), KeyCodec.encode(stored)).apply()
            return AddKeyResult.Added(stored.masked())
        }
    }

    /**
     * Bulk paste: one key per line (comma/semicolon also split),
     * provider auto-detected per key. [defaultProvider] is used only
     * for lines whose prefix is unrecognized. Per-line results carry
     * hints only, never values.
     */
    fun addBulk(
        text: String,
        defaultProvider: KeyProvider? = null,
        group: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): BulkAddResult = BulkAddResult(
        KeyCodec.parseBulk(text).map { token ->
            // A recognised prefix always wins; the default provider is
            // only a fallback for unrecognized lines.
            addKey(
                token,
                KeyCodec.detectProvider(token) ?: defaultProvider,
                group,
                "",
                nowMs,
            )
        }
    )

    /** Masked list, optionally for one provider, oldest first. */
    fun listMasked(provider: KeyProvider? = null): List<MaskedKey> =
        synchronized(lock) {
            allLocked()
                .filter { provider == null || it.provider == provider }
                .sortedWith(compareBy({ it.provider.id }, { it.addedAtMs }))
                .map { it.masked() }
        }

    fun count(provider: KeyProvider? = null): Int = listMasked(provider).size

    fun delete(id: String): Boolean = synchronized(lock) {
        if (storedLocked(id) == null) {
            false
        } else {
            prefs.edit().remove(prefKey(id)).apply()
            true
        }
    }

    /** Manual enable/disable. Disabling is sticky until re-enabled. */
    fun setDisabled(id: String, disabled: Boolean): Boolean = synchronized(lock) {
        val stored = storedLocked(id) ?: return false
        if (stored.disabled != disabled) {
            prefs.edit()
                .putString(prefKey(id), KeyCodec.encode(stored.copy(disabled = disabled)))
                .apply()
        }
        true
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
        val sharedLock = Any()
    }
}
