package com.farid.websitebuilder.browser

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Per-user, on-device cookie vault (R4 §2.6) — replaces the site worker's two
 * global cookie buckets. Cookies live only on this phone, encrypted at rest:
 *
 * - AES-256-GCM, key per signed-in uid in the Android Keystore (never leaves
 *   the device), random 12-byte IV per record, AAD bound to every record
 *   field (uid, domain, scope flags, path, expiry, name, source) so neither
 *   a ciphertext nor its metadata can be transplanted or widened by editing
 *   the file. Records written before that binding are read once via the old
 *   AAD and rewritten under the new one on the next save.
 * - Plaintext on disk is metadata only (domain/name/path/expiry/flags — what the
 *   status UI needs); the cookie VALUE is always ciphertext.
 * - Values are never logged, never shown in UI, and [VaultCookie.toString]
 *   redacts them. Status exposes counts + domain names only, like the site.
 *
 * [CookieManager] is the runtime jar (app-global, not per-user, not encrypted
 * by us), never the source of truth: [restore] clears the jar first, then
 * decrypts this uid's vault into it before navigation, so a previous
 * account's live session cookies cannot leak into the next account.
 * [harvest] merges what the jar holds back into the vault and is
 * authoritative for cookies that would be sent to the harvested URL: a
 * vault cookie in scope for that URL but absent from the jar (site logged
 * the user out by expiring it) is deleted, never resurrected on restore.
 * Session cookies get a bounded vault lifetime ([SESSION_TTL_SEC]) instead
 * of living forever.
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

    /** What an import would do, shown to the user before anything changes. */
    data class ImportPreview(
        val imported: Int,
        val skipped: Int,
        val domains: List<String>,
        val overwriteCount: Int,
        val overwriteDomains: List<String>,
    )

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
    /** Parse + compare against the vault without changing anything. */
    fun previewImportCookiesTxt(text: String): ImportPreview {
        require(text.length <= MAX_IMPORT_CHARS) { "cookies.txt is too large (max 2 MB)." }
        val parsed = parseCookiesTxt(text)
        val nowSec = System.currentTimeMillis() / 1000
        val live = distinctLive(parsed, nowSec)
        val existingKeys = synchronized(lock) {
            loadLocked().map { keyOf(it) }.toSet()
        }
        val overwrites = live.filter { keyOf(it) in existingKeys }
        return ImportPreview(
            imported = live.size,
            skipped = parsed.size - live.size,
            domains = live.map { it.domain.removePrefix(".") }.distinct().sorted(),
            overwriteCount = overwrites.size,
            overwriteDomains = overwrites
                .map { it.domain.removePrefix(".") }.distinct().sorted(),
        )
    }

    fun importCookiesTxt(text: String): ImportResult {
        require(text.length <= MAX_IMPORT_CHARS) { "cookies.txt is too large (max 2 MB)." }
        val parsed = parseCookiesTxt(text)
        val nowSec = System.currentTimeMillis() / 1000
        val live = distinctLive(parsed, nowSec)
        synchronized(lock) {
            val existing = loadLocked()
            val merged = existing.associateBy { keyOf(it) }.toMutableMap()
            for (cookie in live) merged[keyOf(cookie)] = cookie
            if (!sameCookies(existing, merged.values.toList())) {
                saveLocked(merged.values.toList())
            }
            inject(live)
        }
        return ImportResult(
            imported = live.size,
            skipped = parsed.size - live.size,
            domains = live.map { it.domain.removePrefix(".") }.distinct().sorted(),
        )
    }

    /**
     * Live cookies from a parse, deduped by vault key (last wins, as the
     * upsert would), with session cookies bounded to [SESSION_TTL_SEC]
     * from import instead of forever.
     */
    private fun distinctLive(parsed: List<VaultCookie>, nowSec: Long): List<VaultCookie> {
        val byKey = linkedMapOf<String, VaultCookie>()
        for (cookie in parsed) {
            if (cookie.expiresEpochSec != 0L && cookie.expiresEpochSec <= nowSec) continue
            val bounded = if (cookie.expiresEpochSec == 0L) {
                VaultCookie(
                    domain = cookie.domain,
                    includeSubdomains = cookie.includeSubdomains,
                    path = cookie.path,
                    secure = cookie.secure,
                    httpOnly = cookie.httpOnly,
                    expiresEpochSec = nowSec + SESSION_TTL_SEC,
                    name = cookie.name,
                    value = cookie.value,
                    source = cookie.source,
                )
            } else {
                cookie
            }
            byKey[keyOf(bounded)] = bounded
        }
        return byKey.values.toList()
    }

    private fun sameCookies(a: List<VaultCookie>, b: List<VaultCookie>): Boolean {
        if (a.size != b.size) return false
        val byKey = a.associateBy { keyOf(it) }
        return b.all { other ->
            val mine = byKey[keyOf(other)] ?: return@all false
            mine.value == other.value &&
                mine.includeSubdomains == other.includeSubdomains &&
                mine.secure == other.secure &&
                mine.httpOnly == other.httpOnly &&
                mine.expiresEpochSec == other.expiresEpochSec &&
                mine.source == other.source
        }
    }

    // ------------------------------------------------------------------ runtime jar

    /**
     * Clear the runtime jar, then decrypt this uid's vault into it (call
     * before first navigation). Clearing first is what makes account
     * switching safe: the previous account's live session cookies are
     * gone before this account's are injected, so they can neither be
     * used nor harvested into this vault. If the clear cannot be
     * confirmed, nothing is injected (fail closed) and -1 is returned.
     * Blocking: call off the main thread.
     */
    fun restore(): Int {
        val nowSec = System.currentTimeMillis() / 1000
        // Clear + inject under the same lock harvest uses: a concurrent
        // harvest must not read the just-cleared jar and authoritatively
        // delete the vault cookies restore is about to inject.
        synchronized(lock) {
            if (!clearRuntimeJarBlocking()) return -1
            val cookies = loadLocked()
            var changed = false
            val live = cookies.mapNotNull { cookie ->
                when {
                    cookie.expiresEpochSec == 0L -> {
                        // Legacy session cookie stored forever: bound it
                        // from now instead of resurrecting it indefinitely.
                        changed = true
                        VaultCookie(
                            domain = cookie.domain,
                            includeSubdomains = cookie.includeSubdomains,
                            path = cookie.path,
                            secure = cookie.secure,
                            httpOnly = cookie.httpOnly,
                            expiresEpochSec = nowSec + SESSION_TTL_SEC,
                            name = cookie.name,
                            value = cookie.value,
                            source = cookie.source,
                        )
                    }
                    cookie.expiresEpochSec > nowSec -> cookie
                    else -> {
                        changed = true
                        null // prune expired
                    }
                }
            }
            if (changed) saveLocked(live)
            inject(live)
            return live.size
        }
    }

    /**
     * Clear the runtime jar and wait for confirmation. Returns false on
     * timeout. Must not be called on the main thread (the callback is
     * delivered there).
     */
    fun clearRuntimeJarBlocking(timeoutMs: Long = 5_000L): Boolean {
        val latch = CountDownLatch(1)
        clearRuntimeJar { latch.countDown() }
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * Inject cookies into the runtime jar with their attributes intact,
     * waiting for the setCookie callbacks so a navigation right after
     * restore/import cannot race ahead signed-out. Blocking: call off
     * the main thread.
     */
    fun inject(cookies: List<VaultCookie>) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        val valid = cookies.filter {
            isValidCookie(it.domain, it.path, it.name, it.value)
        }
        val latch = CountDownLatch(valid.size)
        for (cookie in valid) {
            // Re-validated above at injection time: name/value/domain/path
            // are concatenated into a Set-Cookie string, so a crafted
            // import containing ';' could otherwise smuggle its own
            // Domain=/Path= attributes and plant a cookie on another site.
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
            manager.setCookie(url, sb.toString()) { latch.countDown() }
        }
        try {
            latch.await(5, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        manager.flush()
    }

    /**
     * Merge cookies the runtime jar holds for [urls] back into the vault
     * (sign-ins done directly in the WebView survive restarts). Imported
     * attributes win; only values are refreshed. In-scope vault cookies
     * absent from the jar are deleted (logout). Returns cookies seen.
     */
    fun harvest(urls: Collection<String>): Int {
        val manager = CookieManager.getInstance()
        var seen = 0
        val nowSec = System.currentTimeMillis() / 1000
        synchronized(lock) {
            val original = loadLocked()
            val merged = original.associateBy { keyOf(it) }.toMutableMap()
            for (url in urls) {
                val uri = try {
                    URI(url)
                } catch (e: Exception) {
                    continue
                }
                val host = uri.host ?: continue
                val scheme = uri.scheme?.lowercase()
                if (scheme != "https" && scheme != "http") continue
                val urlPath = uri.path?.ifEmpty { "/" } ?: "/"
                val header = manager.getCookie(url)
                // Parse the jar header for this URL. Duplicate names are
                // ambiguous (host-only vs domain cookie, / vs /admin all
                // collapse to bare name=value pairs): skip those names
                // entirely instead of transplanting values between scopes.
                val pairs = mutableListOf<Pair<String, String>>()
                if (header != null) {
                    for (pair in header.split(';')) {
                        val trimmed = pair.trim()
                        val eq = trimmed.indexOf('=')
                        if (eq <= 0) continue
                        val name = trimmed.substring(0, eq).trim()
                        val value = trimmed.substring(eq + 1).trim()
                        if (name.isEmpty() || value.length > MAX_VALUE_CHARS) continue
                        pairs.add(name to value)
                    }
                }
                val nameCounts = pairs.groupingBy { it.first }.eachCount()
                val presentNames = pairs.map { it.first }.toSet()
                // Authoritative deletion: a vault cookie that would be
                // sent to this URL (domain match, path prefix, secure
                // scheme) but is absent from the jar was deleted/expired
                // by the site (logout). Drop it instead of resurrecting
                // the old session on the next restore. Cookies out of
                // scope for this URL (other path/host, secure on http)
                // are untouched — absence there proves nothing.
                val absent = merged.values.filter { cookie ->
                    cookie.name !in presentNames && inScopeFor(cookie, host, urlPath, scheme)
                }
                for (cookie in absent) {
                    merged.remove(keyOf(cookie))
                    seen++
                }
                for ((name, value) in pairs) {
                    if ((nameCounts[name] ?: 0) > 1) continue // ambiguous duplicate
                    // Proper domain match only: "evilgoogle.com" must not
                    // match a "google.com" cookie, and a host-only cookie
                    // must not be refreshed from a subdomain. Among matches
                    // prefer the exact host, then the longest domain, then
                    // the longest path that prefixes this URL.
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
                        // An emptied cookie is the site deleting it (logout).
                        if (existing != null) {
                            merged.remove(keyOf(existing))
                            seen++
                        }
                        continue
                    }
                    if (!isValidCookie(host, "/", name, value)) continue
                    seen++
                    if (existing != null) {
                        // Refresh the value; imported attributes (scope,
                        // expiry) are preserved. A legacy session row is
                        // bounded from now; a harvested session row's
                        // bounded lifetime slides with activity.
                        val newExpiry = when {
                            existing.expiresEpochSec == 0L -> nowSec + SESSION_TTL_SEC
                            existing.source == SOURCE_HARVEST &&
                                existing.expiresEpochSec <= nowSec + SESSION_TTL_SEC ->
                                nowSec + SESSION_TTL_SEC
                            else -> existing.expiresEpochSec
                        }
                        if (existing.value != value || newExpiry != existing.expiresEpochSec) {
                            merged[keyOf(existing)] = VaultCookie(
                                domain = existing.domain,
                                includeSubdomains = existing.includeSubdomains,
                                path = existing.path,
                                secure = existing.secure,
                                httpOnly = existing.httpOnly,
                                expiresEpochSec = newExpiry,
                                name = existing.name,
                                value = value,
                                source = existing.source,
                            )
                        }
                    } else {
                        // getCookie returns no attributes, so the original
                        // scope is unknown. Keep the narrowest safe shape:
                        // host-only, HttpOnly+Secure so a harvested session
                        // token is never downgraded to a script-readable
                        // cookie on restore, and a bounded lifetime instead
                        // of forever. (Trade-off: a cookie the site's own
                        // JS reads, e.g. a CSRF token cookie, will not be
                        // JS-visible after a restore; path is widened to /
                        // because the real path is unknown.)
                        val fresh = VaultCookie(
                            domain = host,
                            includeSubdomains = false,
                            path = "/",
                            secure = true,
                            httpOnly = true,
                            expiresEpochSec = nowSec + SESSION_TTL_SEC,
                            name = name,
                            value = value,
                            source = SOURCE_HARVEST,
                        )
                        merged[keyOf(fresh)] = fresh
                    }
                }
            }
            // Skip the rewrite (and re-encryption of everything) when the
            // harvest changed nothing — this runs on every page finish.
            if (!sameCookies(original, merged.values.toList())) {
                saveLocked(merged.values.toList())
            }
        }
        manager.flush()
        return seen
    }

    /** Would [cookie] be sent to a URL with this host/path/scheme? */
    private fun inScopeFor(
        cookie: VaultCookie,
        host: String,
        urlPath: String,
        scheme: String?,
    ): Boolean {
        val bare = cookie.domain.removePrefix(".").lowercase()
        val lowerHost = host.lowercase()
        val domainMatches = lowerHost == bare ||
            (cookie.includeSubdomains && lowerHost.endsWith(".$bare"))
        if (!domainMatches) return false
        // RFC path match: /admin cookie is not sent to /administrator.
        val pathMatches = urlPath == cookie.path ||
            (cookie.path.endsWith("/") && urlPath.startsWith(cookie.path)) ||
            urlPath.startsWith(cookie.path + "/")
        if (!pathMatches) return false
        // Secure cookies are only sent over https; absence on an http
        // harvest proves nothing. (Inject always sets Secure, so in
        // practice every vault cookie is https-only in the jar.)
        if (scheme != "https") return false
        return true
    }

    fun status(): Status {
        // Metadata only: counting sign-ins must not decrypt every value.
        val nowSec = System.currentTimeMillis() / 1000
        val cookies = synchronized(lock) { loadMetadataLocked() }
            .filter { it.expiresEpochSec == 0L || it.expiresEpochSec > nowSec }
        return Status(
            count = cookies.size,
            domains = cookies.map { it.domain.removePrefix(".") }.distinct().sorted(),
            earliestExpiryEpochSec = cookies.map { it.expiresEpochSec }
                .filter { it > nowSec }.minOrNull(),
        )
    }

    private class CookieMetadata(
        val domain: String,
        val expiresEpochSec: Long,
    )

    private fun loadMetadataLocked(): List<CookieMetadata> {
        if (!vaultFile.exists()) return emptyList()
        if (vaultFile.length() > MAX_VAULT_BYTES) return emptyList()
        val out = mutableListOf<CookieMetadata>()
        try {
            vaultFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                val iterator = lines.iterator()
                if (!iterator.hasNext() || iterator.next() != FILE_HEADER) return emptyList()
                var count = 0
                while (iterator.hasNext() && count < MAX_COOKIES) {
                    val line = iterator.next()
                    if (line.isBlank()) continue
                    val f = line.split('\t')
                    if (f.size != 10) continue
                    if (!isValidCookie(f[0], f[2], f[6], "")) continue
                    out.add(CookieMetadata(f[0], f[5].toLongOrNull() ?: 0))
                    count++
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return out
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
            // Wait for the jar clear to be confirmed (call off main).
            clearRuntimeJarBlocking()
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

    /**
     * AAD binding every record field: flipping includeSubdomains, secure,
     * httpOnly, expiry or source in the file breaks decryption, so scope
     * cannot be widened by editing plaintext metadata.
     */
    private fun aad(cookie: VaultCookie): ByteArray =
        listOf(
            uid, cookie.domain, cookie.includeSubdomains.toString(), cookie.path,
            cookie.secure.toString(), cookie.httpOnly.toString(),
            cookie.expiresEpochSec.toString(), cookie.name,
            if (cookie.source == SOURCE_IMPORT) SOURCE_IMPORT else SOURCE_HARVEST,
        ).joinToString("|").toByteArray(Charsets.UTF_8)

    /** Pre-binding AAD, accepted once on load for migration. */
    private fun legacyAad(domain: String, name: String, path: String): ByteArray =
        "$uid|$domain|$name|$path".toByteArray(Charsets.UTF_8)

    /**
     * File format: header line, then one tab-separated record per cookie —
     * domain, includeSubdomains, path, secure, httpOnly, expires, name, source,
     * base64(iv), base64(ciphertext). Metadata fields are validated to contain
     * no tabs/newlines at parse time.
     */
    private fun saveLocked(cookies: List<VaultCookie>) {
        val capped = capCookies(cookies)
        val sb = try {
            encryptAll(capped, secretKey())
        } catch (e: Exception) {
            // Only a proven-invalid Keystore key is rotated. Any other
            // failure (transient, OOM, IO) must not delete the key and
            // make the existing vault permanently undecryptable.
            if (e is KeyPermanentlyInvalidatedException || e is InvalidKeyException ||
                e.cause is KeyPermanentlyInvalidatedException ||
                e.cause is InvalidKeyException
            ) {
                deleteKeyAlias()
                encryptAll(capped, secretKey())
            } else {
                throw e
            }
        }
        // tmp + fsync + rename only; never truncate the vault in place,
        // so a crash mid-write cannot corrupt the existing records.
        val tmp = File(vaultFile.parentFile, vaultFile.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.channel.force(true) }
        }
        if (!tmp.renameTo(vaultFile)) {
            if (vaultFile.exists() && !vaultFile.delete()) {
                tmp.delete()
                throw IOException("Could not replace the cookie vault file.")
            }
            if (!tmp.renameTo(vaultFile)) {
                tmp.delete()
                throw IOException("Could not replace the cookie vault file.")
            }
        }
    }

    /**
     * Bound vault growth: expired rows go first, then the soonest to
     * expire, keeping at most [MAX_COOKIES]. Imported rows are kept
     * ahead of harvested ones at equal expiry (explicit user action).
     */
    private fun capCookies(cookies: List<VaultCookie>): List<VaultCookie> {
        val nowSec = System.currentTimeMillis() / 1000
        val live = cookies.filter {
            it.expiresEpochSec == 0L || it.expiresEpochSec > nowSec
        }
        if (live.size <= MAX_COOKIES) return live
        return live.sortedWith(
            compareByDescending<VaultCookie> { it.source == SOURCE_IMPORT }
                .thenByDescending { if (it.expiresEpochSec == 0L) Long.MAX_VALUE else it.expiresEpochSec }
        ).take(MAX_COOKIES)
    }

    private fun encryptAll(cookies: List<VaultCookie>, key: SecretKey): StringBuilder {
        val sb = StringBuilder(FILE_HEADER).append('\n')
        for (cookie in cookies) {
            if (!isValidCookie(cookie.domain, cookie.path, cookie.name, cookie.value)) continue
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad(cookie))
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
        // Stream with caps: a bloated/corrupt file must not OOM the app.
        if (vaultFile.length() > MAX_VAULT_BYTES) return emptyList()
        val key = try {
            secretKey()
        } catch (e: Exception) {
            return emptyList()
        }
        val decoder = Base64.getDecoder()
        val out = mutableListOf<VaultCookie>()
        try {
            vaultFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                val iterator = lines.iterator()
                if (!iterator.hasNext() || iterator.next() != FILE_HEADER) {
                    return emptyList()
                }
                while (iterator.hasNext() && out.size < MAX_COOKIES) {
                    val line = iterator.next()
                    if (line.isBlank()) continue
                    val f = line.split('\t')
                    if (f.size != 10) continue
                    val expires = f[5].toLongOrNull() ?: continue
                    if (expires < 0 || expires > MAX_EXPIRY_EPOCH_SEC) continue
                    if (f[7] != SOURCE_IMPORT && f[7] != SOURCE_HARVEST) continue
                    // Re-validate every field on load; invalid rows drop.
                    if (!isValidCookie(f[0], f[2], f[6], "")) continue
                    val cookie = VaultCookie(
                        domain = f[0],
                        includeSubdomains = f[1].equals("TRUE", ignoreCase = true),
                        path = f[2],
                        secure = f[3].equals("TRUE", ignoreCase = true),
                        httpOnly = f[4] == "1",
                        expiresEpochSec = expires,
                        name = f[6],
                        value = "",
                        source = f[7],
                    )
                    val value = try {
                        decryptRecord(key, decoder.decode(f[8]), decoder.decode(f[9]), aad(cookie))
                    } catch (e: Exception) {
                        // Migration: records written before the full-field
                        // AAD binding decrypt under the legacy AAD once and
                        // are rewritten bound on the next save.
                        try {
                            decryptRecord(
                                key, decoder.decode(f[8]), decoder.decode(f[9]),
                                legacyAad(cookie.domain, cookie.name, cookie.path),
                            )
                        } catch (e2: Exception) {
                            continue
                        }
                    }
                    if (!isValidCookie(cookie.domain, cookie.path, cookie.name, value)) {
                        continue
                    }
                    out.add(
                        VaultCookie(
                            domain = cookie.domain,
                            includeSubdomains = cookie.includeSubdomains,
                            path = cookie.path,
                            secure = cookie.secure,
                            httpOnly = cookie.httpOnly,
                            expiresEpochSec = cookie.expiresEpochSec,
                            name = cookie.name,
                            value = value,
                            source = cookie.source,
                        )
                    )
                }
            }
        } catch (e: Exception) {
            return out
        }
        return out
    }

    private fun decryptRecord(
        key: SecretKey,
        iv: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray,
    ): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    companion object {
        private val GLOBAL_LOCK = Any()
        const val SOURCE_IMPORT = "import"
        const val SOURCE_HARVEST = "harvest"
        const val MAX_IMPORT_CHARS = 2_000_000
        const val MAX_VALUE_CHARS = 8_192
        const val MAX_COOKIES = 1_000
        /** Bounded vault lifetime for session cookies: 30 days. */
        const val SESSION_TTL_SEC = 30L * 24 * 60 * 60
        private const val MAX_VAULT_BYTES = 8L * 1024 * 1024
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
