package com.farid.websitebuilder.browser

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import java.io.File
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Per-user, on-device cookie vault (R4 §2.6) — replaces the site worker's two
 * global cookie buckets. Cookies live only on this phone, encrypted at rest:
 *
 * - AES-256-GCM, key per signed-in uid in the Android Keystore (never leaves
 *   the device), random 12-byte IV per record, AAD bound to uid|domain|name|path
 *   so a ciphertext cannot be transplanted into another row.
 * - Plaintext on disk is metadata only (domain/name/path/expiry/flags — what the
 *   status UI needs); the cookie VALUE is always ciphertext.
 * - Values are never logged, never shown in UI, and [VaultCookie.toString]
 *   redacts them. Status exposes counts + domain names only, like the site.
 *
 * [CookieManager] is the runtime jar (app-global, not per-user, not encrypted
 * by us), never the source of truth: [restore] decrypts the vault into it
 * before navigation, [harvest] merges what the jar holds back into the vault.
 * Harvest is lossy (getCookie returns no attributes), so imported attributes
 * are preserved on merge and a cookie missing from a harvest is NOT deleted —
 * absence may just be path/domain scoping. Only [clear] or expiry deletes.
 *
 * Import format is Netscape cookies.txt (the "Get cookies.txt LOCALLY"
 * export the site already uses): domain, include-subdomains, path, secure,
 * expiry (epoch seconds), name, value — tab separated, `#HttpOnly_` prefix
 * supported. This is the path for Google sign-in, which Google blocks inside
 * WebView (`disallowed_useragent`); other sites can also sign in directly in
 * the WebView and be picked up by [harvest].
 *
 * Methods do file/crypto work: call them off the main thread.
 */
class CookieVault(context: Context, private val uid: String) {

    /**
     * One cookie. [value] is a secret: it exists in memory only between
     * decrypt/parse and injection into CookieManager.
     */
    class VaultCookie(
        val domain: String,
        val includeSubdomains: Boolean,
        val path: String,
        val secure: Boolean,
        val httpOnly: Boolean,
        /** Epoch seconds; 0 = session cookie. */
        val expiresEpochSec: Long,
        val name: String,
        val value: String,
        val source: String,
    ) {
        override fun toString(): String =
            "VaultCookie(domain=$domain, name=$name, path=$path, secure=$secure, " +
                "httpOnly=$httpOnly, expires=$expiresEpochSec, value=***)"
    }

    data class ImportResult(val imported: Int, val skipped: Int, val domains: List<String>)

    /** Counts + domains only — safe to show in UI. Never carries values. */
    data class Status(val count: Int, val domains: List<String>, val earliestExpiryEpochSec: Long?)

    private val appContext = context.applicationContext
    private val vaultFile: File
        get() = File(appContext.filesDir, "cookie-vault-${uidHash()}.txt")

    // Shared across instances: a new fragment/view creates a new vault for
    // the same uid and file, so a per-instance lock would not serialize
    // load-modify-save (or the shared .tmp path) at all.
    private val lock: Any get() = GLOBAL_LOCK

    // ------------------------------------------------------------------ import

    /**
     * Parse a cookies.txt export, upsert into the encrypted vault, and inject
     * into CookieManager so the next navigation is signed in.
     */
    fun importCookiesTxt(text: String): ImportResult {
        require(text.length <= MAX_IMPORT_CHARS) { "cookies.txt is too large (max 2 MB)." }
        val parsed = parseCookiesTxt(text)
        val nowSec = System.currentTimeMillis() / 1000
        val live = parsed.filter { it.expiresEpochSec == 0L || it.expiresEpochSec > nowSec }
        synchronized(lock) {
            val merged = loadLocked().associateBy { keyOf(it) }.toMutableMap()
            for (cookie in live) merged[keyOf(cookie)] = cookie
            saveLocked(merged.values.toList())
            inject(live)
        }
        return ImportResult(
            imported = live.size,
            skipped = parsed.size - live.size,
            domains = live.map { it.domain.removePrefix(".") }.distinct().sorted(),
        )
    }

    // ------------------------------------------------------------------ runtime jar

    /** Decrypt the vault into CookieManager (call before first navigation). */
    fun restore(): Int {
        val nowSec = System.currentTimeMillis() / 1000
        synchronized(lock) {
            val cookies = loadLocked()
            val live = cookies.filter { it.expiresEpochSec == 0L || it.expiresEpochSec > nowSec }
            if (live.size != cookies.size) saveLocked(live) // prune expired
            inject(live)
            return live.size
        }
    }

    /** Inject cookies into the runtime jar with their attributes intact. */
    fun inject(cookies: List<VaultCookie>) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        for (cookie in cookies) {
            // Re-validate at injection time: name/value/domain/path are
            // concatenated into a Set-Cookie string, so a crafted import
            // containing ';' could otherwise smuggle its own Domain=/Path=
            // attributes and plant a cookie on another site (audit A5).
            if (!isValidCookie(cookie.domain, cookie.path, cookie.name, cookie.value)) continue
            val host = cookie.domain.removePrefix(".")
            val url = "https://$host${cookie.path.ifEmpty { "/" }}"
            val sb = StringBuilder()
            sb.append(cookie.name).append('=').append(cookie.value)
            if (cookie.includeSubdomains) {
                // The include-subdomains flag is authoritative: a leading
                // dot with the flag off must not widen a host-only cookie.
                sb.append("; Domain=").append(cookie.domain.removePrefix("."))
            }
            sb.append("; Path=").append(cookie.path.ifEmpty { "/" })
            if (cookie.expiresEpochSec > 0) {
                sb.append("; Expires=").append(formatExpiry(cookie.expiresEpochSec))
            }
            // Always Secure: cleartext is blocked app-wide, and a session
            // cookie must never ride a downgraded http request.
            sb.append("; Secure")
            if (cookie.httpOnly) sb.append("; HttpOnly")
            manager.setCookie(url, sb.toString())
        }
        manager.flush()
    }

    /**
     * Merge cookies the runtime jar holds for [urls] back into the vault
     * (sign-ins done directly in the WebView survive restarts). Imported
     * attributes win; only values are refreshed. Returns cookies seen.
     */
    fun harvest(urls: Collection<String>): Int {
        val manager = CookieManager.getInstance()
        var seen = 0
        synchronized(lock) {
            val merged = loadLocked().associateBy { keyOf(it) }.toMutableMap()
            for (url in urls) {
                val uri = try {
                    URI(url)
                } catch (e: Exception) {
                    continue
                }
                val host = uri.host ?: continue
                val header = manager.getCookie(url) ?: continue
                for (pair in header.split(';')) {
                    val trimmed = pair.trim()
                    val eq = trimmed.indexOf('=')
                    if (eq <= 0) continue
                    val name = trimmed.substring(0, eq).trim()
                    val value = trimmed.substring(eq + 1).trim()
                    if (name.isEmpty() || value.length > MAX_VALUE_CHARS) continue
                    // Proper domain match only: "evilgoogle.com" must not
                    // match a "google.com" cookie, and a host-only cookie
                    // must not be refreshed from a subdomain (audit A5).
                    // Among matches prefer the exact host, then the longest
                    // domain, then the longest path that prefixes this URL:
                    // same-name cookies at different paths/domains must not
                    // have their values transplanted into each other.
                    val urlPath = uri.path?.ifEmpty { "/" } ?: "/"
                    val existing = merged.values
                        .filter {
                            val bare = it.domain.removePrefix(".").lowercase()
                            it.name == name && (host.lowercase() == bare ||
                                (it.includeSubdomains &&
                                    host.lowercase().endsWith(".$bare")))
                        }
                        .maxWithOrNull(
                            compareBy<VaultCookie>(
                                { it.domain.removePrefix(".").equals(host, ignoreCase = true) },
                                { it.domain.length },
                                { if (urlPath.startsWith(it.path)) it.path.length else -1 },
                            )
                        )
                    if (value.isEmpty()) {
                        // An emptied cookie is the site deleting it (logout):
                        // drop the vault copy instead of resurrecting the
                        // old session value on the next restore.
                        if (existing != null) {
                            merged.remove(keyOf(existing))
                            seen++
                        }
                        continue
                    }
                    if (!isValidCookie(host, "/", name, value)) continue
                    seen++
                    if (existing != null) {
                        if (existing.value != value) {
                            merged[keyOf(existing)] = VaultCookie(
                                domain = existing.domain,
                                includeSubdomains = existing.includeSubdomains,
                                path = existing.path,
                                secure = existing.secure,
                                httpOnly = existing.httpOnly,
                                expiresEpochSec = existing.expiresEpochSec,
                                name = existing.name,
                                value = value,
                                source = SOURCE_HARVEST,
                            )
                        }
                    } else {
                        // getCookie returns no attributes, so the original
                        // scope is unknown. Keep the narrowest safe shape:
                        // host-only, and HttpOnly+Secure so a harvested
                        // session token is never downgraded to a
                        // script-readable cookie on restore. (Trade-off: a
                        // cookie the site's own JS reads, e.g. a CSRF token
                        // cookie, will not be JS-visible after a restore.)
                        val fresh = VaultCookie(
                            domain = host,
                            includeSubdomains = false,
                            path = "/",
                            secure = true,
                            httpOnly = true,
                            expiresEpochSec = 0,
                            name = name,
                            value = value,
                            source = SOURCE_HARVEST,
                        )
                        merged[keyOf(fresh)] = fresh
                    }
                }
            }
            saveLocked(merged.values.toList())
        }
        manager.flush()
        return seen
    }

    fun status(): Status {
        val cookies = synchronized(lock) { loadLocked() }
        return Status(
            count = cookies.size,
            domains = cookies.map { it.domain.removePrefix(".") }.distinct().sorted(),
            earliestExpiryEpochSec = cookies.map { it.expiresEpochSec }.filter { it > 0 }.minOrNull(),
        )
    }

    /**
     * Wipe saved sign-ins: vault file, runtime jar, and the Keystore key.
     * (App sign-out alone should only clear the runtime jar via
     * [clearRuntimeJar]; the encrypted vault can stay for the same uid.)
     */
    fun clear() {
        synchronized(lock) {
            if (vaultFile.exists()) vaultFile.delete()
            try {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (keyStore.containsAlias(keyAlias())) keyStore.deleteEntry(keyAlias())
            } catch (e: Exception) {
                // Key already gone / unavailable: the ciphertext file is deleted,
                // which is what protects the values.
            }
            clearRuntimeJar()
        }
    }

    /** Sign the WebView out of everything without touching the vault. */
    fun clearRuntimeJar(onDone: (() -> Unit)? = null) {
        val manager = CookieManager.getInstance()
        manager.removeAllCookies { onDone?.invoke() }
        manager.flush()
    }

    // ------------------------------------------------------------------ storage

    private fun keyOf(cookie: VaultCookie): String =
        "${cookie.domain.lowercase()}|${cookie.path}|${cookie.name}"

    private fun uidHash(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun keyAlias(): String = "wb-cookie-vault-${uidHash()}"

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias(), null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias(),
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun aad(domain: String, name: String, path: String): ByteArray =
        "$uid|$domain|$name|$path".toByteArray(Charsets.UTF_8)

    /**
     * File format: header line, then one tab-separated record per cookie —
     * domain, includeSubdomains, path, secure, httpOnly, expires, name, source,
     * base64(iv), base64(ciphertext). Metadata fields are validated to contain
     * no tabs/newlines at parse time.
     */
    private fun saveLocked(cookies: List<VaultCookie>) {
        val sb = try {
            encryptAll(cookies, secretKey())
        } catch (e: Exception) {
            // A permanently invalidated Keystore key must not brick the
            // vault forever: drop it, mint a fresh one, retry once. The
            // old records were undecryptable either way.
            deleteKeyAlias()
            encryptAll(cookies, secretKey())
        }
        val tmp = File(vaultFile.parentFile, vaultFile.name + ".tmp")
        tmp.writeText(sb.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(vaultFile)) {
            vaultFile.writeText(sb.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun encryptAll(cookies: List<VaultCookie>, key: SecretKey): StringBuilder {
        val sb = StringBuilder(FILE_HEADER).append('\n')
        for (cookie in cookies) {
            if (!isValidCookie(cookie.domain, cookie.path, cookie.name, cookie.value)) continue
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad(cookie.domain, cookie.name, cookie.path))
            val ciphertext = cipher.doFinal(cookie.value.toByteArray(Charsets.UTF_8))
            val encoder = Base64.getEncoder()
            sb.append(cookie.domain).append('\t')
                .append(if (cookie.includeSubdomains) "TRUE" else "FALSE").append('\t')
                .append(cookie.path).append('\t')
                .append(if (cookie.secure) "TRUE" else "FALSE").append('\t')
                .append(if (cookie.httpOnly) "1" else "0").append('\t')
                .append(cookie.expiresEpochSec).append('\t')
                .append(cookie.name).append('\t')
                // Source is written raw into a tab-separated record; only
                // the two known constants may ever reach the file.
                .append(if (cookie.source == SOURCE_IMPORT) SOURCE_IMPORT else SOURCE_HARVEST)
                .append('\t')
                .append(encoder.encodeToString(cipher.iv)).append('\t')
                .append(encoder.encodeToString(ciphertext)).append('\n')
        }
        return sb
    }

    private fun deleteKeyAlias() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(keyAlias())) keyStore.deleteEntry(keyAlias())
        } catch (e: Exception) {
            // Nothing more we can do; the retry will surface the failure.
        }
    }

    private fun loadLocked(): List<VaultCookie> {
        if (!vaultFile.exists()) return emptyList()
        val lines = try {
            vaultFile.readLines(Charsets.UTF_8)
        } catch (e: Exception) {
            return emptyList()
        }
        if (lines.isEmpty() || lines.first() != FILE_HEADER) return emptyList()
        val key = try {
            secretKey()
        } catch (e: Exception) {
            return emptyList()
        }
        val decoder = Base64.getDecoder()
        val out = mutableListOf<VaultCookie>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val f = line.split('\t')
            if (f.size != 10) continue
            try {
                val domain = f[0]; val path = f[2]; val name = f[6]
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(GCM_TAG_BITS, decoder.decode(f[8])),
                )
                cipher.updateAAD(aad(domain, name, path))
                val value = String(cipher.doFinal(decoder.decode(f[9])), Charsets.UTF_8)
                out.add(
                    VaultCookie(
                        domain = domain,
                        includeSubdomains = f[1].equals("TRUE", ignoreCase = true),
                        path = path,
                        secure = f[3].equals("TRUE", ignoreCase = true),
                        httpOnly = f[4] == "1",
                        expiresEpochSec = f[5].toLongOrNull() ?: 0,
                        name = name,
                        value = value,
                        source = f[7],
                    )
                )
            } catch (e: Exception) {
                // One undecryptable record (e.g. key rotated) must not lose the rest.
                continue
            }
        }
        return out
    }

    companion object {
        private val GLOBAL_LOCK = Any()
        const val SOURCE_IMPORT = "import"
        const val SOURCE_HARVEST = "harvest"
        const val MAX_IMPORT_CHARS = 2_000_000
        const val MAX_VALUE_CHARS = 8_192
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val FILE_HEADER = "WBCOOKIES1"
        private const val MAX_EXPIRY_EPOCH_SEC = 253_402_300_799L // 9999-12-31

        private val DOMAIN_RE = Regex(
            "^\\.?[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*$",
        )
        private val COOKIE_NAME_RE = Regex("^[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+$")

        /**
         * A cookie record is only safe to store/inject when no field can
         * break out of its slot: domain is a plain hostname, path is an
         * absolute path with no separators/whitespace, name is a token,
         * and the value contains no ';', whitespace or control chars
         * (attribute smuggling / file-format corruption — audit A5).
         */
        internal fun isValidCookie(
            domain: String,
            path: String,
            name: String,
            value: String,
        ): Boolean {
            if (!DOMAIN_RE.matches(domain) || domain.length > 253) return false
            if (!path.startsWith("/") || path.length > 512 ||
                path.any { it == ';' || it == '\\' || it.isWhitespace() || it.code < 0x20 }
            ) return false
            if (!COOKIE_NAME_RE.matches(name) || name.length > 256) return false
            if (value.length > MAX_VALUE_CHARS) return false
            if (value.any { it == ';' || it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
                return false
            }
            return true
        }

        private fun formatExpiry(epochSec: Long): String {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT")
            // Cap before multiplying: an absurd imported expiry would
            // overflow epochSec * 1000 and wrap into the past.
            return format.format(Date(epochSec.coerceIn(0L, MAX_EXPIRY_EPOCH_SEC) * 1000))
        }

        /**
         * Parse Netscape cookies.txt content. Pure function (no Android APIs)
         * so it is unit-testable. Malformed lines are skipped, never fatal.
         */
        fun parseCookiesTxt(text: String): List<VaultCookie> {
            val out = mutableListOf<VaultCookie>()
            for (rawLine in text.lineSequence()) {
                var line = rawLine.trimEnd('\r', '\n')
                if (line.isBlank()) continue
                var httpOnly = false
                if (line.startsWith("#HttpOnly_")) {
                    httpOnly = true
                    line = line.removePrefix("#HttpOnly_")
                } else if (line.startsWith("#")) {
                    continue // comment / header
                }
                val f = line.split('\t', limit = 7)
                if (f.size < 7) continue
                val domain = f[0].trim()
                val path = f[2].trim().ifEmpty { "/" }
                val name = f[5].trim()
                val value = f[6]
                if (!isValidCookie(domain, path, name, value)) continue
                out.add(
                    VaultCookie(
                        domain = domain,
                        includeSubdomains = f[1].trim().equals("TRUE", ignoreCase = true),
                        path = path,
                        secure = f[3].trim().equals("TRUE", ignoreCase = true),
                        httpOnly = httpOnly,
                        expiresEpochSec = f[4].trim().toLongOrNull() ?: 0,
                        name = name,
                        value = value,
                        source = SOURCE_IMPORT,
                    )
                )
            }
            return out
        }
    }
}
