package com.farid.websitebuilder.features

import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Passphrase-encrypted backup/export for user data (notes, chats, settings
 * metadata). Pure JVM/Android: only `javax.crypto`, `java.security` and
 * `java.util` — no Android framework classes, no org.json — so it unit-tests
 * on the JVM exactly as it runs on device.
 *
 * Crypto:
 * - AES-256-GCM (128-bit tag) — tampering or a wrong passphrase fails the
 *   tag check and yields NO plaintext at all.
 * - Key derived with PBKDF2WithHmacSHA256 (available on Android API 26+;
 *   this app's minSdk is 26), [DEFAULT_ITERATIONS] rounds by default, never
 *   below [MIN_ITERATIONS]. The iteration count is stored in the header so
 *   it can be raised later without breaking old backups.
 * - Fresh random 16-byte salt and 12-byte IV per backup ([SecureRandom]).
 * - The whole header is fed to GCM as additional authenticated data, so
 *   editing magic/version/iterations/salt/IV is detected too.
 *
 * Wire format (binary, then Base64 text with the codec below):
 *   magic "WBKB" (4) | version (1) | iterations (4, big-endian)
 *   | salt length (1) | salt | IV length (1) | IV | ciphertext+tag
 *
 * Secrets policy: [encrypt] always runs [sanitize] first — there is
 * deliberately no opt-out switch. [sanitize] is a best-effort safety net,
 * not a guarantee: it strips entries/sections whose NAME looks
 * secret-bearing and entries whose VALUE contains a recognisable
 * secret-shaped string (known key prefixes, `Bearer ...`, a
 * `apiKey=...`-style assignment, a long hex/base64 token assignment,
 * a JWT, a PEM private-key header). It cannot catch every secret — a
 * bare password stored under an innocent name, or a secret that is
 * split, encoded or obfuscated, can slip through — so callers must
 * still never put credentials into a [BackupPayload] in the first place.
 */
object EncryptedBackup {

    const val FORMAT_VERSION: Int = 1

    /** OWASP-recommended PBKDF2-HMAC-SHA256 work factor. */
    const val DEFAULT_ITERATIONS: Int = 600_000
    const val MIN_ITERATIONS: Int = 120_000

    /** Upper bound for encrypt and decrypt, so a crafted header cannot DoS. */
    const val MAX_ITERATIONS: Int = 2_000_000

    /** Shortest passphrase [encrypt] accepts (decrypt still opens older backups). */
    const val MIN_PASSPHRASE_LENGTH: Int = 8

    /** Largest backup text [decrypt] will even look at, in characters. */
    const val MAX_ENCODED_CHARS: Int = 32_000_000

    /**
     * Largest total payload [encrypt] accepts, in characters summed over
     * every section name, key and value (checked before sanitising, so a
     * huge payload is rejected without scanning it).
     */
    const val MAX_PAYLOAD_CHARS: Int = 16_000_000
    private const val SALT_BYTES: Int = 16
    private const val IV_BYTES: Int = 12
    private const val KEY_BITS: Int = 256
    private const val GCM_TAG_BITS: Int = 128
    private val MAGIC: ByteArray = byteArrayOf('W'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 'B'.code.toByte())

    private val secureRandom = SecureRandom()

    /**
     * A backup: named sections ("notes", "chats", "settings", ...), each a
     * flat key/value map of strings. Callers serialise richer structures to
     * strings (e.g. one note per entry) before handing them over.
     */
    data class BackupPayload(val sections: Map<String, Map<String, String>>) {
        companion object {
            val EMPTY: BackupPayload = BackupPayload(emptyMap())
        }
    }

    enum class FailureReason {
        /** Not a backup file at all (bad Base64, truncated, bad magic...). */
        MALFORMED,

        /** A backup from a newer format version than this build understands. */
        UNSUPPORTED_VERSION,

        /** GCM tag check failed: wrong passphrase or tampered data. */
        WRONG_PASSPHRASE_OR_TAMPERED,
    }

    sealed class DecryptResult {
        data class Success(val payload: BackupPayload) : DecryptResult()
        data class Failure(val reason: FailureReason) : DecryptResult()
    }

    // ------------------------------------------------------------------
    // Secret stripping
    // ------------------------------------------------------------------

    /**
     * Name fragments that mark a key/section as secret-bearing. Matched
     * against the normalised name (lowercase, separators removed), so
     * "apiKey", "api_key", "API-KEY" and "xApiKeyValue" all match "apikey".
     */
    private val SECRET_FRAGMENTS: List<String> = listOf(
        "apikey",
        "password",
        "passwd",
        "secret",
        "token",
        "cookie",
        "credential",
        "privatekey",
        "authorization",
        "bearer",
        "sessionid",
        "sessionkey",
        "refreshtoken",
        "accesstoken",
        "clientsecret",
        "signingkey",
        "encryptionkey",
        "passphrase",
        "pincode",
        "otpcode",
        "private",
        "jwt",
        "seedphrase",
        "mnemonic",
        "signing",
        "signature",
    )

    /**
     * Whole-word tokens (split on camelCase / snake_case / kebab-case) that
     * mark a name as secret-bearing. Word matching keeps innocent names
     * alive: "authorName" contains "auth" as a substring but its words are
     * [author, name], so it is kept; "authToken" -> [auth, token] is cut.
     */
    private val SECRET_WORDS: Set<String> = setOf(
        "auth",
        "pin",
        "otp",
        "pwd",
        "key",
        "keys",
        "session",
        "pass",
        "private",
        "api",
    )

    /**
     * Secret-shaped strings searched for inside VALUES, so a credential
     * pasted into an innocently-named entry (a note, a settings blob)
     * is stripped too. Best-effort only — see the class KDoc.
     */
    private val SECRET_VALUE_PATTERNS: List<Regex> = listOf(
        // Known API-key / token prefixes.
        Regex("""\bsk-[A-Za-z0-9_-]{8,}"""),
        Regex("""\bAIza[0-9A-Za-z_-]{10,}"""),
        Regex("""\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{16,}"""),
        Regex("""\bgithub_pat_[A-Za-z0-9_]{16,}"""),
        // Authorization header value.
        Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}"""),
        // JWT (three base64url segments, header starts with eyJ).
        Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}"""),
        // PEM private key.
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        // Secret-named assignment, e.g. apiKey=..., "password": "...".
        Regex(
            """(?i)\b(?:api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|""" +
                """client[_-]?secret|private[_-]?key|password|passwd|passphrase|""" +
                """secret|token|authorization)\b\s*["']?\s*[:=]\s*["']?\S{4,}""",
        ),
        // Any assignment of a long hex token, e.g. data=<64 hex chars>.
        Regex("""\b[A-Za-z][A-Za-z0-9_-]{1,}\s*[:=]\s*["']?[0-9a-fA-F]{32,}\b"""),
        // Any assignment of a long base64/base64url token.
        Regex("""\b[A-Za-z][A-Za-z0-9_-]{1,}\s*[:=]\s*["']?[A-Za-z0-9+/=_-]{40,}"""),
    )

    /** True when [value] contains a recognisable secret-shaped string. */
    fun isSecretValue(value: String): Boolean =
        SECRET_VALUE_PATTERNS.any { it.containsMatchIn(value) }

    /** True when [name] looks like it holds a secret and must not be backed up. */
    fun isSecretName(name: String): Boolean {
        val normalised = name.lowercase(Locale.US).filter { it.isLetterOrDigit() }
        if (normalised.isEmpty()) return false
        if (SECRET_FRAGMENTS.any { normalised.contains(it) }) return true
        return splitWords(name).any { it in SECRET_WORDS }
    }

    private fun splitWords(name: String): List<String> {
        val words = mutableListOf<String>()
        val current = StringBuilder()
        for (i in name.indices) {
            val c = name[i]
            when {
                !c.isLetterOrDigit() -> {
                    if (current.isNotEmpty()) {
                        words += current.toString().lowercase(Locale.US)
                        current.clear()
                    }
                }
                c.isUpperCase() && current.isNotEmpty() && !current.last().isUpperCase() -> {
                    words += current.toString().lowercase(Locale.US)
                    current.clear()
                    current.append(c)
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty()) words += current.toString().lowercase(Locale.US)
        return words
    }

    /**
     * Returns a copy of [payload] with every secret-named section removed
     * entirely, and every entry removed whose key is secret-named OR
     * whose value contains a secret-shaped string ([isSecretValue]).
     * Best-effort only — see the class KDoc; this is a safety net, not
     * proof that a payload contains no secret.
     */
    fun sanitize(payload: BackupPayload): BackupPayload {
        val cleaned = LinkedHashMap<String, Map<String, String>>()
        for ((section, entries) in payload.sections) {
            if (isSecretName(section)) continue
            cleaned[section] = entries.filter { (key, value) ->
                !isSecretName(key) && !isSecretValue(value)
            }
        }
        return BackupPayload(cleaned)
    }

    // ------------------------------------------------------------------
    // Encrypt / decrypt
    // ------------------------------------------------------------------

    /**
     * Encrypts [payload] under [passphrase] and returns the Base64 backup
     * text (line-wrapped, safe to save as a file or paste). Secrets are
     * stripped first — see [sanitize]. The caller keeps ownership of
     * [passphrase] and should wipe it after use.
     */
    fun encrypt(
        payload: BackupPayload,
        passphrase: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
    ): String {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
        }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "Iterations must be between $MIN_ITERATIONS and $MAX_ITERATIONS (was $iterations)"
        }
        // Total-size cap first, before sanitize scans any values.
        var totalChars = 0L
        for ((section, entries) in payload.sections) {
            totalChars += section.length
            require(totalChars <= MAX_PAYLOAD_CHARS) {
                "Backup payload is too large (over $MAX_PAYLOAD_CHARS characters)"
            }
            for ((key, value) in entries) {
                totalChars += key.length.toLong() + value.length
                require(totalChars <= MAX_PAYLOAD_CHARS) {
                    "Backup payload is too large (over $MAX_PAYLOAD_CHARS characters)"
                }
            }
        }
        val plaintext = serialize(sanitize(payload)).toByteArray(Charsets.UTF_8)

        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }

        val header = buildHeader(iterations, salt, iv)
        val key = deriveKey(passphrase, salt, iterations)
        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(plaintext)
        } finally {
            wipe(key)
            plaintext.fill(0)
        }
        return Base64Codec.encode(header + ciphertext, wrap = true)
    }

    /**
     * Decrypts backup text produced by [encrypt]. Any problem — malformed
     * text, unsupported version, wrong passphrase, tampered bytes — returns
     * [DecryptResult.Failure]; partial plaintext is never exposed.
     */
    fun decrypt(encoded: String, passphrase: CharArray): DecryptResult {
        if (passphrase.isEmpty()) {
            return DecryptResult.Failure(FailureReason.WRONG_PASSPHRASE_OR_TAMPERED)
        }
        if (encoded.length > MAX_ENCODED_CHARS) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        }
        val bytes = Base64Codec.decode(encoded)
            ?: return DecryptResult.Failure(FailureReason.MALFORMED)

        // Smallest legal blob: header (4+1+4+1+salt+1+iv) + GCM tag.
        val minSize = MAGIC.size + 1 + 4 + 1 + 1 + 1 + 1 + (GCM_TAG_BITS / 8)
        if (bytes.size < minSize) return DecryptResult.Failure(FailureReason.MALFORMED)
        if (!bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        }
        var offset = MAGIC.size
        val version = bytes[offset++].toInt() and 0xFF
        if (version != FORMAT_VERSION) {
            return DecryptResult.Failure(FailureReason.UNSUPPORTED_VERSION)
        }
        val iterations = readIntBE(bytes, offset)
        offset += 4
        // Reject weak work factors too: a backup claiming fewer than
        // MIN_ITERATIONS rounds is not one this app would have written.
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        }
        val saltLength = bytes[offset++].toInt() and 0xFF
        if (saltLength != SALT_BYTES || offset + saltLength + 1 > bytes.size) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        }
        val salt = bytes.copyOfRange(offset, offset + saltLength)
        offset += saltLength
        val ivLength = bytes[offset++].toInt() and 0xFF
        if (ivLength != IV_BYTES || offset + ivLength + (GCM_TAG_BITS / 8) > bytes.size) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        }
        val iv = bytes.copyOfRange(offset, offset + ivLength)
        offset += ivLength
        val header = bytes.copyOfRange(0, offset)
        val ciphertext = bytes.copyOfRange(offset, bytes.size)

        val key = deriveKey(passphrase, salt, iterations)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            return DecryptResult.Failure(FailureReason.WRONG_PASSPHRASE_OR_TAMPERED)
        } catch (e: Exception) {
            return DecryptResult.Failure(FailureReason.MALFORMED)
        } finally {
            wipe(key)
        }
        return try {
            val payload = deserialize(String(plaintext, Charsets.UTF_8))
                ?: return DecryptResult.Failure(FailureReason.MALFORMED)
            DecryptResult.Success(payload)
        } finally {
            plaintext.fill(0)
        }
    }

    /** Suggested export file name, e.g. `website-builder-backup-2026-12-26.wbk`. */
    fun exportFileName(date: Date = Date(), timeZone: TimeZone = TimeZone.getDefault()): String {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.timeZone = timeZone
        return "website-builder-backup-" + format.format(date) + ".wbk"
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private fun buildHeader(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val header = ByteArray(MAGIC.size + 1 + 4 + 1 + salt.size + 1 + iv.size)
        var offset = 0
        MAGIC.copyInto(header, offset)
        offset += MAGIC.size
        header[offset++] = FORMAT_VERSION.toByte()
        header[offset++] = (iterations ushr 24).toByte()
        header[offset++] = (iterations ushr 16).toByte()
        header[offset++] = (iterations ushr 8).toByte()
        header[offset++] = iterations.toByte()
        header[offset++] = salt.size.toByte()
        salt.copyInto(header, offset)
        offset += salt.size
        header[offset++] = iv.size.toByte()
        iv.copyInto(header, offset)
        return header
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
                ?: throw IllegalStateException("Key derivation produced no key material")
            try {
                // SecretKeySpec copies the key material, so the encoded
                // array handed to us can (and must) be wiped right away.
                return SecretKeySpec(encoded, "AES")
            } finally {
                encoded.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun wipe(key: SecretKeySpec) {
        // SecretKeySpec copies the key material; encoded returns a copy, so
        // wipe that copy. The spec's own copy is left to GC — best effort.
        try {
            key.encoded?.fill(0)
        } catch (_: Exception) {
            // Destroyed/unavailable encoding: nothing more we can do.
        }
    }

    /**
     * Plaintext layout (UTF-8, tab-separated, backslash-escaped, keys
     * sorted for determinism):
     *   WBK-PAYLOAD-1
     *   <sectionCount>
     *   <sectionName>\t<entryCount>
     *   <key>\t<value>          (repeated entryCount times)
     *   ...
     */
    private fun serialize(payload: BackupPayload): String {
        val out = StringBuilder()
        out.append("WBK-PAYLOAD-1\n")
        val sections = payload.sections.toSortedMap()
        out.append(sections.size).append('\n')
        for ((section, entries) in sections) {
            val sorted = entries.toSortedMap()
            out.append(escape(section)).append('\t').append(sorted.size).append('\n')
            for ((key, value) in sorted) {
                out.append(escape(key)).append('\t').append(escape(value)).append('\n')
            }
        }
        return out.toString()
    }

    private fun deserialize(text: String): BackupPayload? {
        val lines = text.split('\n')
        var index = 0
        fun nextLine(): String? = if (index < lines.size) lines[index++] else null

        if (nextLine() != "WBK-PAYLOAD-1") return null
        val sectionCount = nextLine()?.toIntOrNull() ?: return null
        if (sectionCount < 0) return null
        val sections = LinkedHashMap<String, Map<String, String>>()
        repeat(sectionCount) {
            val headerLine = nextLine() ?: return null
            val tab = headerLine.indexOf('\t')
            if (tab < 0) return null
            val section = unescape(headerLine.substring(0, tab)) ?: return null
            val entryCount = headerLine.substring(tab + 1).toIntOrNull() ?: return null
            if (entryCount < 0) return null
            val entries = LinkedHashMap<String, String>()
            repeat(entryCount) {
                val entryLine = nextLine() ?: return null
                val entryTab = entryLine.indexOf('\t')
                if (entryTab < 0) return null
                val key = unescape(entryLine.substring(0, entryTab)) ?: return null
                val value = unescape(entryLine.substring(entryTab + 1)) ?: return null
                entries[key] = value
            }
            sections[section] = entries
        }
        return BackupPayload(sections)
    }

    private fun escape(value: String): String {
        val out = StringBuilder(value.length)
        for (c in value) {
            when (c) {
                '\\' -> out.append("\\\\")
                '\t' -> out.append("\\t")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    private fun unescape(value: String): String? {
        if (!value.contains('\\')) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            if (i + 1 >= value.length) return null
            when (value[i + 1]) {
                '\\' -> out.append('\\')
                't' -> out.append('\t')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                else -> return null
            }
            i += 2
        }
        return out.toString()
    }
}

/**
 * Minimal standard Base64 codec (RFC 4648, with padding). Written out
 * instead of using java.util.Base64 / android.util.Base64 so the backup
 * format behaves identically on every API level and in JVM unit tests.
 * Decoding ignores whitespace and returns null on any invalid input.
 */
internal object Base64Codec {

    private const val ALPHABET: String =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE: IntArray = IntArray(128) { -1 }.also { table ->
        ALPHABET.forEachIndexed { index, c -> table[c.code] = index }
    }

    fun encode(bytes: ByteArray, wrap: Boolean = false): String {
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i + 3 <= bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[(n ushr 18) and 0x3F])
            out.append(ALPHABET[(n ushr 12) and 0x3F])
            out.append(ALPHABET[(n ushr 6) and 0x3F])
            out.append(ALPHABET[n and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = (bytes[i].toInt() and 0xFF) shl 16
                out.append(ALPHABET[(n ushr 18) and 0x3F])
                out.append(ALPHABET[(n ushr 12) and 0x3F])
                out.append("==")
            }
            2 -> {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[(n ushr 18) and 0x3F])
                out.append(ALPHABET[(n ushr 12) and 0x3F])
                out.append(ALPHABET[(n ushr 6) and 0x3F])
                out.append('=')
            }
        }
        if (!wrap) return out.toString()
        return out.toString().chunked(64).joinToString("\n")
    }

    fun decode(text: String): ByteArray? {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.isEmpty() || clean.length % 4 != 0) return null
        var padding = 0
        if (clean.endsWith("==")) padding = 2 else if (clean.endsWith("=")) padding = 1
        val body = if (padding == 0) clean else clean.dropLast(padding)
        if (body.any { it.code >= 128 || DECODE_TABLE[it.code] < 0 }) return null

        val out = ByteArray(clean.length / 4 * 3 - padding)
        var outIndex = 0
        var i = 0
        while (i < clean.length) {
            val values = IntArray(4)
            for (j in 0 until 4) {
                val c = clean[i + j]
                values[j] = if (c == '=') 0 else DECODE_TABLE[c.code]
            }
            val n = (values[0] shl 18) or (values[1] shl 12) or
                (values[2] shl 6) or values[3]
            if (outIndex < out.size) out[outIndex++] = (n ushr 16).toByte()
            if (outIndex < out.size) out[outIndex++] = (n ushr 8).toByte()
            if (outIndex < out.size) out[outIndex++] = n.toByte()
            i += 4
        }
        return out
    }
}
