package com.farid.websitebuilder.ui

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import android.app.AlertDialog
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ProjectTreeException
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.scanProjectTree
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.connectors.containsSecretMaterial
import com.farid.websitebuilder.connectors.envTemplateHasRealValues
import com.farid.websitebuilder.connectors.isEnvTemplatePath
import com.farid.websitebuilder.connectors.isExecutableConfigPath
import com.farid.websitebuilder.connectors.isValidGitRefName
import com.farid.websitebuilder.connectors.redactSecrets
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.net.Http
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Base64
import java.util.Date
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Project ZIP export/share and deploy (GitHub Pages / Render hook),
 * plus a ready-to-call dialog ([ProjectExportUi]) so the host only
 * needs one menu item:
 *
 *   ProjectExportUi.show(activity, sessionId, projectName) {
 *       // optional: refresh files/preview after a version restore
 *   }
 *   // and forward onActivityResult to
 *   // ProjectExportUi.handleActivityResult(...) for "Save ZIP as…".
 *
 * Honesty rules, enforced in code rather than copy:
 *  - secret-path files (`.env*`, keys, credentials — see
 *    [ProjectFiles.isSecretPath]) are excluded from ZIPs and deploys
 *    by default and the exclusion is reported with a count; including
 *    them in a ZIP needs an explicit opt-in (deploy never includes
 *    them, and refuses files whose *content* carries token-shaped
 *    secret material);
 *  - symlinks are never followed into an export/deploy;
 *  - with no GitHub token connected, deploy returns
 *    [DeployResult.NeedsSetup] without touching the network — it
 *    never pretends to have deployed;
 *  - a Render deploy hook only *triggers* a build of the repo Render
 *    is connected to; it does not upload the phone's files, and the
 *    result says so. The hook URL carries a secret key: it is stored
 *    encrypted, entered through a password field, and never echoed
 *    in results, errors or logs;
 *  - GitHub Pages success means "files pushed + Pages enabled with
 *    this source"; the site build itself takes minutes and is not
 *    claimed live until the user opens the URL.
 *
 * All file/network work here is blocking: call off the main thread
 * ([ProjectExportUi] already does).
 */

// ------------------------------------------------------------------- ZIP

/** Outcome of a ZIP export; skipped things are counted, never silent. */
data class ZipExportResult(
    val fileCount: Int,
    val totalBytes: Long,
    /** Size of the finished ZIP, when written to a file. */
    val zipBytes: Long?,
    val skippedSecretPaths: Int,
    val skippedSymlinks: Int,
    val skippedDirs: Set<String>,
    val includesSecrets: Boolean,
)

/**
 * ZIP one project's files. `.git/`, `node_modules/` and `.gradle/`
 * are always left out; `dist/` too unless [includeDist] (build
 * output is usually reproducible and large). Secret-path files are
 * left out unless [includeSecrets] — only ever set that for a ZIP
 * the user keeps for themselves, never for sharing.
 */
class ProjectExporter(private val projectRoot: File) {

    /**
     * Write the ZIP to [destination] (temp file + rename in the same
     * folder, so a failed export never leaves a torn ZIP behind).
     * Refuses a destination inside the project itself: the next
     * export would otherwise swallow the previous ZIP.
     */
    fun exportZip(
        destination: File,
        includeSecrets: Boolean = false,
        includeDist: Boolean = false,
    ): ZipExportResult {
        val root = projectRoot.canonicalFile
        val dest = destination.canonicalFile
        if (dest.path == root.path ||
            dest.path.startsWith(root.path + File.separator)
        ) {
            throw ProjectTreeException(
                "Choose a ZIP location outside the project folder.",
            )
        }
        val parent = dest.parentFile
            ?: throw ProjectTreeException("ZIP destination has no folder.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw ProjectTreeException("Could not create folder ${parent.name}")
        }
        val tmp = File.createTempFile(".${dest.name}.tmp-", ".part", parent)
        try {
            val result = FileOutputStream(tmp).use { out ->
                val exported = exportZipTo(out, includeSecrets, includeDist)
                out.fd.sync()
                exported
            }
            // Publish by rename only. The old rename-failure
            // fallback copyTo(overwrite = true) truncated an
            // existing destination ZIP first, so a failure
            // mid-copy destroyed the previous export and left a
            // torn file. Files.move with REPLACE_EXISTING is the
            // same atomic same-folder rename; if it fails it
            // throws, the catch below removes the temp, and any
            // previous destination stays byte-for-byte intact.
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            return result.copy(zipBytes = dest.length())
        } catch (e: Exception) {
            tmp.delete()
            if (e is ProjectTreeException) throw e
            throw ProjectTreeException("ZIP export failed: ${e.message}")
        }
    }

    /**
     * Stream the ZIP to [output] (e.g. a Storage Access Framework
     * document). The caller owns [output] and must close it; this
     * finishes the ZIP and flushes, but does not close the stream.
     */
    fun exportZipTo(
        output: OutputStream,
        includeSecrets: Boolean = false,
        includeDist: Boolean = false,
    ): ZipExportResult {
        val skipped = if (includeDist) {
            ProjectFiles.SKIPPED_DIRS - "dist"
        } else {
            ProjectFiles.SKIPPED_DIRS
        }
        val scan = scanProjectTree(
            rootDir = projectRoot,
            includeSecrets = includeSecrets,
            skippedDirNames = skipped,
            maxFiles = MAX_ZIP_FILES,
            maxTotalBytes = MAX_ZIP_BYTES,
        )
        if (scan.entries.isEmpty()) {
            throw ProjectTreeException(
                "Nothing to export: the project has no files" +
                    if (scan.skippedSecretPaths > 0) {
                        " (only secret files, which are excluded)."
                    } else {
                        " yet."
                    },
            )
        }
        val zip = ZipOutputStream(output)
        val buffer = ByteArray(64 * 1024)
        for (entry in scan.entries) {
            val zipEntry = ZipEntry(entry.relPath)
            zipEntry.time = zipEntryTimeMs(entry.modifiedAtMs)
            // java.util.zip cannot store Unix modes, so the
            // executable bit does not survive a ZIP round trip
            // (snapshots and GitHub deploys do preserve it).
            zip.putNextEntry(zipEntry)
            var copied = 0L
            // Canonical-path check before open: an intermediate
            // directory swapped for a symlink after the scan
            // must not let the ZIP swallow a file outside the
            // project under this entry's relative path.
            if (!isCanonicalEntryPath(
                    projectRoot, entry.relPath, entry.file,
                )
            ) {
                throw ProjectTreeException(
                    "${entry.relPath} changed while the ZIP was " +
                        "being written; wait for the current work " +
                        "to finish and export again.",
                )
            }
            // NOFOLLOW: scan excluded symlinks, so a symlink here
            // means the file was swapped after the scan (TOCTOU) —
            // refuse rather than zip whatever it now points at.
            Files.newInputStream(
                entry.file.toPath(), LinkOption.NOFOLLOW_LINKS,
            ).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    copied += read
                    // Abort as soon as the file outgrows its scanned
                    // size instead of streaming an unbounded swapped
                    // file into the ZIP/temp first.
                    if (copied > entry.sizeBytes) {
                        throw ProjectTreeException(
                            "${entry.relPath} changed while the ZIP " +
                                "was being written; wait for the " +
                                "current work to finish and export again.",
                        )
                    }
                    zip.write(buffer, 0, read)
                }
            }
            zip.closeEntry()
            if (copied != entry.sizeBytes) {
                throw ProjectTreeException(
                    "${entry.relPath} changed while the ZIP was being " +
                        "written; wait for the current work to finish " +
                        "and export again.",
                )
            }
        }
        zip.finish()
        zip.flush()
        return ZipExportResult(
            fileCount = scan.entries.size,
            totalBytes = scan.totalBytes,
            zipBytes = null,
            skippedSecretPaths = scan.skippedSecretPaths,
            skippedSymlinks = scan.skippedSymlinks,
            skippedDirs = scan.skippedDirs,
            includesSecrets = includeSecrets,
        )
    }

    companion object {
        const val MAX_ZIP_FILES = 5_000
        const val MAX_ZIP_BYTES = 200L * 1024 * 1024

        /** Safe ZIP file name from a project/chat title. */
        fun zipFileName(projectName: String): String {
            val base = projectName
                .replace(Regex("[^A-Za-z0-9._-]+"), "-")
                .trim('-', '.', '_')
                .take(60)
                .ifBlank { "website-project" }
            return "$base.zip"
        }
    }
}

/** ZIP timestamps cannot predate 1980; clamp instead of failing. */
internal fun zipEntryTimeMs(modifiedAtMs: Long): Long =
    modifiedAtMs.coerceAtLeast(ZIP_EPOCH_MS)

private const val ZIP_EPOCH_MS = 315_532_800_000L // 1980-01-01 UTC

/**
 * True only when [file]'s canonical path is exactly
 * [root]'s canonical path + [relPath]. NOFOLLOW on open only
 * fences the final component; an intermediate directory
 * swapped for a symlink after the scan would otherwise let an
 * export/deploy open a file outside the project (or a secret
 * file inside it) under a clean relative path. The expected
 * path is built lexically from the canonical root — building
 * it with File(root, relPath).canonicalPath would resolve the
 * very symlink this check exists to catch.
 */
internal fun isCanonicalEntryPath(
    root: File,
    relPath: String,
    file: File,
): Boolean {
    if (relPath.isBlank()) return false
    return try {
        val expected = root.canonicalPath + File.separator +
            relPath.replace('/', File.separatorChar)
        file.canonicalPath == expected
    } catch (_: IOException) {
        false
    }
}

// ------------------------------------------------------- secret scanning

/**
 * Streaming secret scan over RAW bytes, for deploy fencing.
 *
 * Bytes are decoded ISO-8859-1 (a 1:1 byte-to-char map), so
 * undecodable / binary content is scanned as-is instead of being
 * waved through as "not text": an ASCII token embedded in a
 * binary file, after invalid UTF-8, or after NUL bytes still
 * matches. A NUL-stripped copy of each window is scanned too, so
 * a UTF-16LE/BE-encoded token (ASCII interleaved with NULs) is
 * caught as well. Clean binary assets match none of the
 * token-shaped patterns and pass.
 *
 * The stream is read in [chunkBytes] chunks with a
 * [SECRET_SCAN_OVERLAP_CHARS] tail carried into the next window,
 * so a secret spanning a chunk boundary is seen whole (every
 * pattern's minimum match is far shorter than the overlap).
 * Memory stays bounded regardless of file size — there is no
 * size cap on what gets scanned. Env-template files additionally
 * get the per-line real-value check, assembled line by line with
 * overlong lines flushed in bounded segments.
 *
 * Each window passes through the scan transforms first: the
 * shared pattern set backtracks quadratically on very long
 * unbroken token runs / lines (a 64 KB run of one letter takes
 * ~a minute), which scanning whole files of any size would
 * otherwise turn into a deploy hang on minified bundles and
 * base64 assets.
 */
internal fun secretMaterialInStream(
    input: InputStream,
    isEnvTemplate: Boolean,
    chunkBytes: Int = SECRET_SCAN_CHUNK_BYTES,
): Boolean {
    val buffer = ByteArray(chunkBytes)
    var tail = ""
    val line = StringBuilder()
    // Long-span forms (quoted assignment / credentialled URL /
    // Cookie line) whose ends never share a window; the second
    // tracker sees the NUL-stripped stream so a UTF-16-encoded
    // long span is carried too.
    val longSpan = LongSpanSecretTracker()
    val longSpanNulStripped = LongSpanSecretTracker()
    fun envLineHasSecret(text: String): Boolean =
        isEnvTemplate &&
            envTemplateHasRealValues(secretScanSkeleton(text).text)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        val chunk = String(buffer, 0, read, Charsets.ISO_8859_1)
        val window = tail + chunk
        if (windowHasSecret(window)) return true
        if ('\u0000' in window &&
            windowHasSecret(window.replace("\u0000", ""))
        ) {
            return true
        }
        if (longSpan.feed(chunk)) return true
        if ('\u0000' in chunk || longSpanNulStripped.active) {
            if (longSpanNulStripped.feed(
                    chunk.replace("\u0000", ""),
                )
            ) {
                return true
            }
        }
        tail = window.takeLast(SECRET_SCAN_OVERLAP_CHARS)
        if (isEnvTemplate) {
            var start = 0
            while (start < chunk.length) {
                val newline = chunk.indexOf('\n', start)
                val end = if (newline < 0) chunk.length else newline
                line.append(chunk, start, end)
                if (line.length >= SECRET_SCAN_MAX_LINE_CHARS) {
                    if (envLineHasSecret(line.toString())) return true
                    line.setLength(0)
                }
                if (newline < 0) break
                if (envLineHasSecret(line.toString())) return true
                line.setLength(0)
                start = newline + 1
            }
        }
    }
    if (longSpan.finish() || longSpanNulStripped.finish()) {
        return true
    }
    return envLineHasSecret(line.toString())
}

/** [secretMaterialInStream] over the exact bytes to be uploaded. */
internal fun secretMaterialInBytes(
    bytes: ByteArray,
    isEnvTemplate: Boolean,
): Boolean = secretMaterialInStream(
    ByteArrayInputStream(bytes),
    isEnvTemplate,
)

/**
 * Carry for secret forms whose span can exceed every scan
 * window, so no single window ever contains both ends:
 * `api_key="<400 KB>"`, `"private_key": "<400 KB>"`,
 * `scheme://user:<400 KB>@host`, an unquoted long assignment,
 * and a `Cookie:` line longer than the skeleton's line break
 * (the inserted newline used to break the Cookie pattern even
 * inside one window). The window/skeleton pass already covers
 * every form that terminates inside a window (run capping keeps
 * the surrounding syntax adjacent), so this tracker only
 * registers a context that is still unterminated at the end of
 * a chunk and carries it across chunks with bounded memory:
 * the prefix, the first [LONG_SPAN_HEAD_CHARS] value chars,
 * the last [LONG_SPAN_TAIL_CHARS], the total length, and
 * whether the value is uniformly placeholder chars (`xxxx…`).
 * At the terminator (or EOF, fail-closed) a synthetic
 * prefix + head + tail + terminator is judged by the shared
 * [containsSecretMaterial], so placeholder/head/tail laundering
 * is judged the same way as a short value. When the value is
 * longer than the captured head, its middle is unverifiable:
 * for a secret-recognised key (probed with a known-real value,
 * so `author = "<long text>"` stays clean) or a credentialled
 * URL that fails closed unless the whole value is uniformly
 * placeholder chars. Clean large files (minified bundles,
 * base64 assets, long non-secret strings, long Cookie lines
 * with no session cookie) register at most a handful of
 * pendings and pass. A small carry tail lets a trigger split
 * across a chunk boundary still register exactly once.
 */
private class LongSpanSecretTracker {

    private enum class Kind { QUOTED, UNQUOTED, URL, COOKIE }

    private class Pending(val kind: Kind, val prefix: String) {
        val head = StringBuilder()
        val tail = StringBuilder()
        var length = 0L
        var uniformPlaceholder = true
        var seenColon = false
        var suffixUniformPlaceholder = true
        var suffixLength = 0L

        /** URL only: host chars captured after the `@`. */
        var host: StringBuilder? = null

        /** Cookie only: line tail for a fragment split across chunks. */
        var fragmentTail = ""

        fun append(segment: String) {
            if (segment.isEmpty()) return
            length += segment.length
            if (head.length < LONG_SPAN_HEAD_CHARS) {
                head.append(
                    segment,
                    0,
                    minOf(
                        segment.length,
                        LONG_SPAN_HEAD_CHARS - head.length,
                    ),
                )
            }
            if (segment.length >= LONG_SPAN_TAIL_CHARS) {
                tail.setLength(0)
                tail.append(
                    segment,
                    segment.length - LONG_SPAN_TAIL_CHARS,
                    segment.length,
                )
            } else {
                tail.append(segment)
                if (tail.length > LONG_SPAN_TAIL_CHARS) {
                    tail.delete(0, tail.length - LONG_SPAN_TAIL_CHARS)
                }
            }
            for (c in segment) {
                if (c !in "xX*.") uniformPlaceholder = false
                if (seenColon) {
                    suffixLength++
                    if (c !in "xX*.") suffixUniformPlaceholder = false
                } else if (c == ':') {
                    seenColon = true
                }
            }
        }

        fun cappedValue(): String =
            if (length <= head.length) {
                head.toString()
            } else {
                head.toString() + tail.toString()
            }

        /** Whole value (or `user:` + value) is `xxxx…`-shaped. */
        fun placeholderUniform(): Boolean =
            uniformPlaceholder ||
                (seenColon && suffixLength > 0 &&
                    suffixUniformPlaceholder)
    }

    private val pendings = ArrayList<Pending>()
    private var carry = ""

    /** True while a context is being carried across chunks. */
    val active: Boolean get() = pendings.isNotEmpty()

    /** Feed one new (non-overlapping) chunk; true = secret found. */
    fun feed(chunk: String): Boolean {
        val iterator = pendings.iterator()
        while (iterator.hasNext()) {
            val (secret, done) = advance(iterator.next(), chunk)
            if (secret) return true
            if (done) iterator.remove()
        }
        val text = carry + chunk
        // Index-based remainder checks: copying the remainder
        // per trigger match would copy the chunk once per
        // assignment/URL in a minified bundle. The value is
        // only materialised for a context that actually
        // registers as pending (unterminated at chunk end).
        for (match in LONG_SPAN_ASSIGNMENT_TRIGGER.findAll(text)) {
            // A match ending inside the carry was already
            // considered with the previous chunk.
            val valueStart = match.range.last + 1
            if (valueStart <= carry.length) continue
            if (match.groupValues[1].isNotEmpty()) {
                if (text.indexOfAny(LONG_SPAN_QUOTES, valueStart) >= 0) {
                    continue
                }
                if (!register(
                        Pending(Kind.QUOTED, match.value),
                        text.substring(valueStart),
                    )
                ) {
                    return true
                }
            } else {
                var end = valueStart
                while (end < text.length &&
                    text[end] in LONG_SPAN_UNQUOTED_CHARS
                ) {
                    end++
                }
                if (end == valueStart || end < text.length) continue
                if (!register(
                        Pending(Kind.UNQUOTED, match.value),
                        text.substring(valueStart),
                    )
                ) {
                    return true
                }
            }
        }
        for (match in LONG_SPAN_DEFINE_TRIGGER.findAll(text)) {
            val valueStart = match.range.last + 1
            if (valueStart <= carry.length) continue
            if (text.indexOfAny(LONG_SPAN_QUOTES, valueStart) >= 0) {
                continue
            }
            if (!register(
                    Pending(Kind.QUOTED, match.value),
                    text.substring(valueStart),
                )
            ) {
                return true
            }
        }
        for (match in LONG_SPAN_URL_TRIGGER.findAll(text)) {
            val valueStart = match.range.last + 1
            if (valueStart <= carry.length) continue
            // `@` or a delimiter inside this text means the
            // window/skeleton pass already judged it (or it is
            // not a credentialled URL at all).
            if (text.indexOfAny(
                    LONG_SPAN_USERINFO_END, valueStart,
                ) >= 0
            ) {
                continue
            }
            if (!register(
                    Pending(Kind.URL, match.value),
                    text.substring(valueStart),
                )
            ) {
                return true
            }
        }
        for (match in LONG_SPAN_COOKIE_TRIGGER.findAll(text)) {
            val valueStart = match.range.last + 1
            if (valueStart <= carry.length) continue
            val newline = text.indexOf('\n', valueStart)
            val lineEnd = if (newline < 0) text.length else newline
            val line = text.substring(valueStart, lineEnd)
            // The skeleton's line break breaks the shared Cookie
            // pattern on long lines, so judge the line directly,
            // terminated in this chunk or not.
            if (LONG_SPAN_COOKIE_FRAGMENT.containsMatchIn(line)) {
                return true
            }
            if (newline < 0 &&
                pendings.none { it.kind == Kind.COOKIE }
            ) {
                val pending = Pending(Kind.COOKIE, match.value)
                pending.fragmentTail =
                    line.takeLast(LONG_SPAN_TAIL_CHARS)
                if (!register(pending, "")) return true
            }
        }
        carry = text.takeLast(LONG_SPAN_CARRY_CHARS)
        return false
    }

    /** EOF: an unterminated context is judged fail-closed. */
    fun finish(): Boolean {
        for (pending in pendings) {
            val secret = when (pending.kind) {
                Kind.QUOTED, Kind.UNQUOTED -> judgeAssignment(pending)
                Kind.URL -> judgeUrl(
                    pending,
                    pending.host?.toString()
                        ?.ifEmpty { "example.com" }
                        ?: "example.com",
                )
                Kind.COOKIE -> LONG_SPAN_COOKIE_FRAGMENT
                    .containsMatchIn(pending.fragmentTail)
            }
            if (secret) return true
        }
        return false
    }

    /** False = pending cap hit; the caller fails closed. */
    private fun register(pending: Pending, value: String): Boolean {
        if (pendings.size >= LONG_SPAN_MAX_PENDING) return false
        pending.append(value)
        pendings.add(pending)
        return true
    }

    /** Advance one pending over [chunk]; (secret, terminated). */
    private fun advance(
        pending: Pending,
        chunk: String,
    ): Pair<Boolean, Boolean> = when (pending.kind) {
        Kind.QUOTED -> {
            val end = chunk.indexOfAny(LONG_SPAN_QUOTES)
            if (end < 0) {
                pending.append(chunk)
                false to false
            } else {
                pending.append(chunk.substring(0, end))
                judgeAssignment(pending) to true
            }
        }
        Kind.UNQUOTED -> {
            val end = chunk.indexOfFirst {
                it !in LONG_SPAN_UNQUOTED_CHARS
            }
            if (end < 0) {
                pending.append(chunk)
                false to false
            } else {
                pending.append(chunk.substring(0, end))
                judgeAssignment(pending) to true
            }
        }
        Kind.URL -> advanceUrl(pending, chunk)
        Kind.COOKIE -> {
            val newline = chunk.indexOf('\n')
            val segment = if (newline < 0) {
                chunk
            } else {
                chunk.substring(0, newline)
            }
            val secret = LONG_SPAN_COOKIE_FRAGMENT.containsMatchIn(
                pending.fragmentTail + segment,
            )
            if (newline >= 0) {
                secret to true
            } else {
                pending.fragmentTail =
                    (pending.fragmentTail + segment)
                        .takeLast(LONG_SPAN_TAIL_CHARS)
                secret to false
            }
        }
    }

    private fun advanceUrl(
        pending: Pending,
        chunk: String,
    ): Pair<Boolean, Boolean> {
        val host = pending.host
        if (host != null) {
            val end = chunk.indexOfAny(LONG_SPAN_URL_DELIMITERS)
            val segment = if (end < 0) chunk else chunk.substring(0, end)
            if (host.length < LONG_SPAN_TAIL_CHARS) {
                host.append(
                    segment,
                    0,
                    minOf(
                        segment.length,
                        LONG_SPAN_TAIL_CHARS - host.length,
                    ),
                )
            }
            return if (end >= 0 ||
                host.length >= LONG_SPAN_TAIL_CHARS
            ) {
                judgeUrl(pending, host.toString()) to true
            } else {
                false to false
            }
        }
        val end = chunk.indexOfAny(LONG_SPAN_USERINFO_END)
        if (end < 0) {
            pending.append(chunk)
            return false to false
        }
        pending.append(chunk.substring(0, end))
        if (chunk[end] != '@') {
            // Delimiter before any `@`: not credentialled.
            return false to true
        }
        val rest = chunk.substring(end + 1)
        val hostEnd = rest.indexOfAny(LONG_SPAN_URL_DELIMITERS)
        return when {
            hostEnd >= 0 -> judgeUrl(
                pending,
                rest.substring(0, hostEnd)
                    .take(LONG_SPAN_TAIL_CHARS),
            ) to true
            rest.length >= LONG_SPAN_TAIL_CHARS -> judgeUrl(
                pending,
                rest.take(LONG_SPAN_TAIL_CHARS),
            ) to true
            else -> {
                pending.host = StringBuilder(rest)
                false to false
            }
        }
    }

    private fun judgeAssignment(pending: Pending): Boolean {
        val closing = if (pending.kind == Kind.QUOTED) "\"" else ""
        if (containsSecretMaterial(
                pending.prefix + pending.cappedValue() + closing,
            )
        ) {
            return true
        }
        if (pending.length <= LONG_SPAN_HEAD_CHARS ||
            pending.placeholderUniform()
        ) {
            return false
        }
        // The middle is unverifiable; fail closed only when the
        // key itself is secret-recognised (probe with a known
        // real value), so a long string under an innocuous key
        // that merely contains a trigger substring (`author`)
        // still deploys.
        return containsSecretMaterial(
            pending.prefix + LONG_SPAN_PROBE + closing,
        )
    }

    private fun judgeUrl(pending: Pending, host: String): Boolean {
        if (containsSecretMaterial(
                pending.prefix + pending.cappedValue() + "@" + host,
            )
        ) {
            return true
        }
        return pending.length > LONG_SPAN_HEAD_CHARS &&
            !pending.placeholderUniform()
    }
}

private const val LONG_SPAN_HEAD_CHARS = 1_024
private const val LONG_SPAN_TAIL_CHARS = 512
private const val LONG_SPAN_CARRY_CHARS = 1_024
private const val LONG_SPAN_MAX_PENDING = 16
private const val LONG_SPAN_PROBE = "Zx9RealSecret123456"
private const val LONG_SPAN_UNQUOTED_CHARS =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz" +
        "0123456789_~+/=.-!@#\$%^&*"
private val LONG_SPAN_QUOTES = charArrayOf('"', '\'', '`')
private val LONG_SPAN_URL_DELIMITERS =
    charArrayOf(' ', '\t', '\r', '\n', '/', '\'', '"', '<', '>')
private val LONG_SPAN_USERINFO_END =
    LONG_SPAN_URL_DELIMITERS + '@'

/**
 * Secret-assignment trigger, deliberately broader than the
 * shared assignment key set: the synthetic judgement (and the
 * probe) decides, so a broad trigger costs a pending slot, not
 * a false refusal. The lookbehind + bounded key keep the scan
 * linear on long token runs. Group 1 = opening quote, empty
 * for an unquoted value.
 */
private val LONG_SPAN_ASSIGNMENT_TRIGGER = Regex(
    "(?i)(?<![A-Za-z0-9_-])[\"']?[A-Za-z0-9_-]{0,96}?" +
        "(?:api[_-]?key|private[_-]?key|secret|token|password|" +
        "passwd|passphrase|pass[_-]?phrase|credentials?|auth|" +
        "cookie|phrase|pass|pwd)" +
        "[A-Za-z0-9_-]{0,64}[\"']?\\s*\\]?\\s*" +
        "(?::\\s*[A-Za-z_][A-Za-z0-9_<>.?\\[\\]]*\\s*)?[:=]\\s*" +
        "(?:!(?:![A-Za-z][A-Za-z0-9_-]*|<[^>\\s]+>|" +
        "[A-Za-z][A-Za-z0-9_-]*)\\s+)?" +
        "(?:([\"'`])|(?=[A-Za-z0-9_~+/=.\\-!@#\$%^&*]))",
)
private val LONG_SPAN_DEFINE_TRIGGER = Regex(
    "(?i)define\\s*\\(\\s*['\"][A-Z0-9_]{0,96}?" +
        "(?:PASSWORD|PASSWD|PASSPHRASE|SECRET|TOKEN|" +
        "API[_-]?KEY|AUTH)[A-Z0-9_]{0,64}['\"]\\s*,\\s*([\"'`])",
)
private val LONG_SPAN_URL_TRIGGER = Regex(
    "(?i)[a-z][a-z0-9+.-]{0,31}://(?=[^\\s/'\"<>@])",
)
private val LONG_SPAN_COOKIE_TRIGGER = Regex("(?i)\\bCookie\\s*:")
private val LONG_SPAN_COOKIE_FRAGMENT = Regex(
    "(?i)\\b(?:session|auth|token|sid)[A-Za-z0-9_-]*" +
        "\\s*=\\s*[A-Za-z0-9._~+/=-]{6,}",
)

/**
 * Prefix hints for every token-shaped pattern in
 * [containsSecretMaterial]; a superset gate for the segmented
 * pass (a false hint only costs the scan, never a miss).
 */
private val TOKEN_HINT = Regex(
    "(?i)gh[pousr]_|github_pat_|glpat-|AKIA|ASIA|AIza|ya29\\.|GOCSPX-|" +
        "AQ\\.|jina_|" +
        "sk-|[sr]k_live_|whsec_|SG\\.|npm_|pypi-|dckr_pat_|hf_|" +
        "xox[baprs]-|hooks\\.slack\\.com|discord|:AA|eyJ|Bearer|" +
        "gsk_|xai-|sq0(?:atp|csp)-|shpat_|lin_api_|sbp_|rnd_|" +
        "Authorization|" +
        "Cookie|AccountKey",
)

private val PEM_HEADER = Regex(
    "-----BEGIN (?:[A-Z]+ )*PRIVATE KEY(?: BLOCK)?-----",
    RegexOption.IGNORE_CASE,
)

private fun windowHasSecret(window: String): Boolean {
    val skeleton = secretScanSkeleton(window)
    // A bare PEM header is already secret material; checking it
    // directly (linear) avoids the block pattern's lazy scan to
    // end-of-window at every repeated header.
    if (PEM_HEADER.containsMatchIn(skeleton.text)) return true
    if (containsSecretMaterial(skeleton.text)) return true
    // A token buried inside a run longer than the skeleton cap
    // was dropped from the skeleton; the segmented pass emits
    // such runs in overlapping segments so every short token
    // substring appears whole in some segment. It only runs
    // when a token-pattern prefix hint is present at all — a
    // clean base64 blob otherwise pays a full second scan.
    // (Assignment/URL/PEM forms are already covered by the
    // skeleton pass, whose syntax survives run capping.)
    return skeleton.droppedRun &&
        TOKEN_HINT.containsMatchIn(window) &&
        containsSecretMaterial(secretScanSegmented(window))
}

private class ScanSkeleton(val text: String, val droppedRun: Boolean)

private fun isScanTokenChar(c: Char): Boolean =
    c.isLetterOrDigit() || c in "._~+/=-"

/**
 * Skeleton pass: maximal token-char runs capped at
 * [SECRET_SCAN_MAX_RUN_CHARS] (head kept, rest dropped, so the
 * following character — `@`, closing quote — stays adjacent).
 * This preserves the long-value forms (quoted assignment,
 * credentialled URL, concat) whose value run is capped but
 * whose surrounding syntax survives, while bounding the
 * pattern set's quadratic backtracking on long runs. Long
 * lines are broken at a delimiter (or forcibly at
 * [SECRET_SCAN_MAX_LINE_CHARS]) for the same reason; PEM body
 * lines (64-72 chars) are untouched.
 */
private fun secretScanSkeleton(text: String): ScanSkeleton {
    val out = StringBuilder(text.length)
    var run = 0
    var line = 0
    var dropped = false
    for (c in text) {
        if (c == '\n') {
            run = 0
            line = 0
            out.append(c)
            continue
        }
        if (isScanTokenChar(c)) {
            run++
            if (run > SECRET_SCAN_MAX_RUN_CHARS) {
                dropped = true
                continue
            }
        } else {
            run = 0
        }
        if (line >= SECRET_SCAN_MAX_LINE_CHARS &&
            (c == ' ' || c == ';' || c == ',' ||
                line >= SECRET_SCAN_FORCE_LINE_CHARS)
        ) {
            out.append('\n')
            line = 0
        }
        line++
        out.append(c)
    }
    return ScanSkeleton(out.toString(), dropped)
}

/**
 * Segmented pass: token-char runs are emitted in
 * [SECRET_SCAN_SEGMENT_CHARS]-char segments overlapping by
 * [SECRET_SCAN_SEGMENT_OVERLAP_CHARS], so any token substring
 * up to the overlap length (every token pattern's minimum
 * match) appears whole in some segment, wherever in the run it
 * was buried. Long lines are broken as in the skeleton pass.
 */
private fun secretScanSegmented(text: String): String {
    val out = StringBuilder(text.length + text.length / 2)
    var segmentRun = 0
    var line = 0
    val tail = StringBuilder()
    for (c in text) {
        if (c == '\n') {
            segmentRun = 0
            tail.setLength(0)
            line = 0
            out.append(c)
            continue
        }
        if (line >= SECRET_SCAN_MAX_LINE_CHARS &&
            (c == ' ' || c == ';' || c == ',' ||
                line >= SECRET_SCAN_FORCE_LINE_CHARS)
        ) {
            out.append('\n')
            line = 0
        }
        line++
        out.append(c)
        if (isScanTokenChar(c)) {
            segmentRun++
            tail.append(c)
            if (tail.length > SECRET_SCAN_SEGMENT_OVERLAP_CHARS) {
                tail.deleteCharAt(0)
            }
            if (segmentRun >= SECRET_SCAN_SEGMENT_CHARS) {
                out.append('\n').append(tail)
                line = tail.length
                segmentRun = SECRET_SCAN_SEGMENT_OVERLAP_CHARS
            }
        } else {
            segmentRun = 0
            tail.setLength(0)
        }
    }
    return out.toString()
}

/**
 * Read at most [maxBytes] from [input]; null when the stream is
 * longer (a file that grew past its scanned size/cap), so a
 * swapped-in huge file cannot OOM the deploy read.
 */
internal fun readBounded(input: InputStream, maxBytes: Long): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private const val SECRET_SCAN_CHUNK_BYTES = 256 * 1024
private const val SECRET_SCAN_OVERLAP_CHARS = 32 * 1024
private const val SECRET_SCAN_MAX_LINE_CHARS = 2 * 1024
private const val SECRET_SCAN_FORCE_LINE_CHARS = 8 * 1024
private const val SECRET_SCAN_MAX_RUN_CHARS = 256
private const val SECRET_SCAN_SEGMENT_CHARS = 96
private const val SECRET_SCAN_SEGMENT_OVERLAP_CHARS = 48

// ------------------------------------------------------------- share/save

/** How a ZIP can leave the app on this Android version. */
internal enum class ShareRoute { MEDIA_STORE_DOWNLOADS, SAVE_AS_ONLY }

internal fun shareRouteForSdk(sdkInt: Int): ShareRoute =
    if (sdkInt >= 29) ShareRoute.MEDIA_STORE_DOWNLOADS
    else ShareRoute.SAVE_AS_ONLY

/** Outcome of [ProjectShare.buildShareIntent]. */
data class ShareZipResult(
    /** Chooser intent to start, or null when sharing is unavailable. */
    val intent: Intent?,
    val export: ZipExportResult?,
    /** Why sharing is unavailable (honest, with the alternative). */
    val unavailableReason: String?,
)

/**
 * Share/save a project ZIP without a FileProvider (the manifest has
 * none): on Android 10+ the ZIP is published into Downloads through
 * MediaStore, which yields a shareable `content://` URI and also
 * leaves the user a copy in Downloads/WebsiteBuilder. On Android
 * 8/9 there is no permission-free shareable URI, so sharing reports
 * unavailable and "Save ZIP as…" (Storage Access Framework, every
 * version) is the route. If a FileProvider is ever added to the
 * manifest, this is the one place to switch to it.
 */
object ProjectShare {

    /**
     * Build the ZIP and a share chooser intent. Blocking IO — call
     * off the main thread, then `startActivity(result.intent)`.
     */
    fun buildShareIntent(
        context: Context,
        projectRoot: File,
        projectName: String,
        includeSecrets: Boolean = false,
    ): ShareZipResult {
        if (shareRouteForSdk(Build.VERSION.SDK_INT) ==
            ShareRoute.SAVE_AS_ONLY
        ) {
            return ShareZipResult(
                intent = null,
                export = null,
                unavailableReason = "Sharing a ZIP needs Android 10 or " +
                    "newer in this build. Use \"Save ZIP as…\" instead — " +
                    "you can share the saved file from your Files app.",
            )
        }
        val exportsDir = File(context.cacheDir, "exports")
        if (!exportsDir.exists()) exportsDir.mkdirs()
        pruneOldExports(exportsDir)
        val zipFile = File(
            exportsDir,
            ProjectExporter.zipFileName(projectName)
                .removeSuffix(".zip") + "-" + System.currentTimeMillis() + ".zip",
        )
        val export = ProjectExporter(projectRoot)
            .exportZip(zipFile, includeSecrets = includeSecrets)
        val uri = publishToDownloads(context, zipFile, projectName)
            ?: throw ProjectTreeException(
                "Could not publish the ZIP to Downloads. " +
                    "Use \"Save ZIP as…\" instead.",
            )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(
                Intent.EXTRA_SUBJECT,
                ProjectExporter.zipFileName(projectName),
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("project zip", uri)
        }
        return ShareZipResult(
            intent = Intent.createChooser(send, "Share project ZIP"),
            export = export,
            unavailableReason = null,
        )
    }

    /** "Save as…" picker intent; result URI goes to [writeZipToUri]. */
    fun saveAsIntent(projectName: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(
                Intent.EXTRA_TITLE,
                ProjectExporter.zipFileName(projectName),
            )
        }

    /**
     * Write the project ZIP into a SAF-picked [uri]. Blocking IO.
     *
     * The ZIP is built completely in a cache temp file FIRST and
     * only then copied to [uri]: opening the SAF document with
     * "wt" truncates whatever file the user picked, so streaming
     * the export straight into it destroyed the picked file and
     * left a torn ZIP behind whenever the export failed midway
     * (file changed during export, disk full, …). With temp-first,
     * an export failure never touches the picked document at all.
     */
    fun writeZipToUri(
        context: Context,
        uri: Uri,
        projectRoot: File,
        includeSecrets: Boolean = false,
    ): ZipExportResult {
        val exportsDir = File(context.cacheDir, "exports")
        if (!exportsDir.exists()) exportsDir.mkdirs()
        return writeZipViaTemp(exportsDir, projectRoot, includeSecrets) {
            context.contentResolver.openOutputStream(uri, "wt")
                ?: throw ProjectTreeException(
                    "Could not open the chosen file.",
                )
        }
    }

    /**
     * Build the ZIP in [tempDir], then copy the finished file to
     * the stream from [openDestination]. [openDestination] is not
     * called until the ZIP is complete and valid, so a failed
     * export leaves the destination untouched. The temp file is
     * always removed. Internal seam so the ordering is testable
     * without a Context/ContentResolver.
     */
    internal fun writeZipViaTemp(
        tempDir: File,
        projectRoot: File,
        includeSecrets: Boolean = false,
        openDestination: () -> OutputStream,
    ): ZipExportResult {
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            throw ProjectTreeException("Could not create a temp folder.")
        }
        val tmp = File.createTempFile(".saf-export-", ".zip", tempDir)
        try {
            val result = ProjectExporter(projectRoot)
                .exportZip(tmp, includeSecrets = includeSecrets)
            openDestination().use { out ->
                tmp.inputStream().use { input -> input.copyTo(out) }
            }
            return result
        } finally {
            tmp.delete()
        }
    }

    /** Copy [zipFile] into Downloads/WebsiteBuilder via MediaStore. */
    private fun publishToDownloads(
        context: Context,
        zipFile: File,
        projectName: String,
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                ProjectExporter.zipFileName(projectName),
            )
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "Download/WebsiteBuilder",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values,
        ) ?: return null
        return try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("no output stream")
            out.use { stream ->
                zipFile.inputStream().use { input -> input.copyTo(stream) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            // Check the publish actually landed: an unchecked
            // update returning 0 left the entry IS_PENDING=1
            // (invisible to other apps, reaped later) while the
            // caller reported a successful Downloads publish.
            // Throwing routes into the catch below, which
            // deletes the pending entry and returns null so the
            // caller fails honestly instead.
            if (resolver.update(uri, values, null, null) == 0) {
                throw IOException("could not publish ZIP to Downloads")
            }
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /** Keep the cache exports folder small: newest 5, max a day old. */
    private fun pruneOldExports(dir: File) {
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        files.forEachIndexed { index, file ->
            if (index >= 5 || file.lastModified() < cutoff) file.delete()
        }
    }
}

// ----------------------------------------------------------------- deploy

/** One HTTP response for the deploy transport (body already capped). */
data class DeployHttpResponse(val status: Int, val body: String)

/**
 * Blocking HTTP seam for deploy, so tests can fake GitHub/Render and
 * assert exactly what would be sent (and that nothing is sent when a
 * token/hook is absent).
 */
fun interface DeployHttpTransport {
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        bodyJson: String?,
    ): DeployHttpResponse
}

/** Default transport: the app's shared, credential-safe OkHttp client. */
class OkHttpDeployTransport(
    private val client: OkHttpClient = Http.standard,
) : DeployHttpTransport {
    override fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        bodyJson: String?,
    ): DeployHttpResponse {
        val body = when {
            bodyJson != null ->
                bodyJson.toRequestBody("application/json".toMediaType())
            method == "GET" -> null
            else -> "".toRequestBody("application/json".toMediaType())
        }
        val request = Request.Builder()
            .url(url)
            .method(method, body)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.let { responseBody ->
                // Cap the read: deploy responses are small JSON; a
                // hostile/broken endpoint must not OOM the phone.
                val source = responseBody.source()
                source.request(MAX_RESPONSE_BYTES + 1L)
                val buffer = source.buffer
                val size = minOf(buffer.size, MAX_RESPONSE_BYTES.toLong())
                buffer.readUtf8(size)
            } ?: ""
            return DeployHttpResponse(response.code, text)
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 256 * 1024
    }
}

/** Deploy outcome. [message] is always safe to show (no secrets). */
sealed interface DeployResult {
    val message: String

    /** Nothing was sent: a token/hook/repo decision is missing. */
    data class NeedsSetup(
        override val message: String,
        val setupHint: String,
    ) : DeployResult

    /** Attempted (or refused by a safety fence) and did not deploy. */
    data class Failed(
        override val message: String,
        val httpStatus: Int? = null,
    ) : DeployResult

    /**
     * Files pushed and Pages enabled. The Pages build still takes a
     * few minutes — [url] is where it will serve, not proof it is
     * live yet; [warnings] names anything that may still 404.
     */
    data class GitHubPagesDeployed(
        override val message: String,
        val url: String,
        val commitSha: String,
        val fileCount: Int,
        val skippedSecretPaths: Int,
        val warnings: List<String>,
    ) : DeployResult

    /**
     * Files pushed to a repository branch without changing GitHub Pages.
     */
    data class GitHubSynced(
        override val message: String,
        val repoUrl: String,
        val commitSha: String,
        val fileCount: Int,
        val skippedSecretPaths: Int,
        val warnings: List<String>,
    ) : DeployResult

    /**
     * Render accepted the deploy hook. That triggers a build of the
     * repo/branch Render is connected to — it does not upload this
     * phone's files and does not prove the deploy succeeded.
     */
    data class RenderHookAccepted(
        override val message: String,
    ) : DeployResult
}

/**
 * Deploy one project to GitHub Pages, or trigger a Render deploy hook.
 *
 * GitHub Pages flow (all through the REST API, token from the
 * encrypted connector store — never from the model, never logged):
 * scan (secrets excluded, secret *content* refused, workflow files
 * fenced) → repo check (create only with explicit public-repo
 * confirmation; free Pages needs a public repo) → blobs → tree that
 * exactly matches the project (no `base_tree`, so files deleted from
 * the project stop being published) → commit → branch ref → enable
 * or update Pages with that branch as source. Replacing the repo's
 * default branch this way wipes its previous tree, so it needs
 * [deployToGitHubPages]'s explicit confirmation flag; the default
 * target branch is `gh-pages`.
 */
class ProjectDeployer(
    private val projectRoot: File,
    private val tokenProvider: () -> String?,
    private val transport: DeployHttpTransport = OkHttpDeployTransport(),
    private val gitHubApiBase: String = "https://api.github.com",
) {

    /** Convenience: token from the encrypted connector store. */
    constructor(context: Context, projectRoot: File) : this(
        projectRoot = projectRoot,
        tokenProvider = {
            ConnectorStore(context.applicationContext)
                .tokenFor(Connectors.GITHUB.id)
        },
    )

    fun deployToGitHubPages(
        owner: String,
        repo: String,
        branch: String = "gh-pages",
        /** Deploy this subfolder's contents as the site root (e.g. `dist`). */
        sourceSubdir: String? = null,
        createRepoIfMissing: Boolean = false,
        /** Creating publishes the code in a new PUBLIC repo. */
        confirmPublicRepo: Boolean = false,
        /** Branch is the repo default: its old tree is replaced. */
        confirmReplaceDefaultBranch: Boolean = false,
        /** Include workflow/CI files under `.github` (executable config). */
        confirmExecutableConfig: Boolean = false,
        commitMessage: String = "Deploy website from Website Builder app",
        /** True = enable/update GitHub Pages; false = pure branch sync. */
        enablePages: Boolean = true,
    ): DeployResult {
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
            ?: return DeployResult.NeedsSetup(
                message = "GitHub is not connected, so nothing was deployed.",
                setupHint = "Connect GitHub first (menu → Connectors → " +
                    "GitHub), then deploy again. The token needs " +
                    "Contents read/write on the target repo.",
            )
        if (!OWNER_REGEX.matches(owner) || !REPO_REGEX.matches(repo)) {
            return DeployResult.Failed(
                "Invalid GitHub owner/repo: '$owner/$repo'.",
            )
        }
        if (!isValidGitRefName(branch)) {
            return DeployResult.Failed("Invalid branch name: '$branch'.")
        }
        if (commitMessage.isBlank() || commitMessage.length > 500 ||
            containsSecretMaterial(commitMessage)
        ) {
            return DeployResult.Failed("Invalid commit message.")
        }

        // --- scan + fences (before any network call) -------------------
        val sourceRoot = try {
            resolveSourceRoot(sourceSubdir)
        } catch (e: ProjectTreeException) {
            return DeployResult.Failed(e.message ?: "Invalid deploy source.")
        }
        val scan = try {
            scanProjectTree(
                rootDir = sourceRoot,
                includeSecrets = false,
                skippedDirNames = if (sourceSubdir == null) {
                    ProjectFiles.SKIPPED_DIRS
                } else {
                    ProjectFiles.SKIPPED_DIRS - "dist"
                },
                maxFiles = MAX_DEPLOY_FILES,
                maxTotalBytes = MAX_DEPLOY_BYTES,
            )
        } catch (e: ProjectTreeException) {
            return DeployResult.Failed(e.message ?: "Could not read the project.")
        }
        if (scan.entries.isEmpty()) {
            return DeployResult.Failed(
                "Nothing to deploy: no publishable files" +
                    if (sourceSubdir != null) " in $sourceSubdir/." else ".",
            )
        }
        val oversize = scan.entries.filter { it.sizeBytes > MAX_DEPLOY_FILE_BYTES }
        if (oversize.isNotEmpty()) {
            return DeployResult.Failed(
                "These files are over ${MAX_DEPLOY_FILE_BYTES / (1024 * 1024)} MB " +
                    "and cannot be deployed this way: " +
                    oversize.take(5).joinToString(", ") { it.relPath } +
                    if (oversize.size > 5) " (+${oversize.size - 5} more)" else "",
            )
        }
        val executable = scan.entries
            .map { it.relPath }
            .filter { isExecutableConfigPath(it) }
        if (executable.isNotEmpty() && !confirmExecutableConfig) {
            return DeployResult.Failed(
                "Refused: the project contains executable CI config (" +
                    executable.take(5).joinToString(", ") +
                    "). Deploying it needs explicit confirmation.",
            )
        }
        // Every entry, every size, streamed: a size cap here let a
        // >1 MB file carry a token straight past the fence, and
        // treating undecodable/binary files as clean let a token
        // embedded in binary (or invalid UTF-8) through. The
        // scanner reads raw bytes, so neither trick works; clean
        // binary assets (images, wasm) still deploy.
        // Canonical-path check before any deploy open: an
        // intermediate directory swapped for a symlink after
        // the scan must not publish a file from outside the
        // project under a clean relative path.
        val escaped = scan.entries
            .filter { entry ->
                !isCanonicalEntryPath(
                    sourceRoot, entry.relPath, entry.file,
                )
            }
            .map { it.relPath }
        if (escaped.isNotEmpty()) {
            return DeployResult.Failed(
                "Refused: these files changed or were replaced " +
                    "by a symlink during deploy: " +
                    escaped.take(5).joinToString(", ") +
                    ". Wait for the current work to finish and " +
                    "deploy again.",
            )
        }
        val secretContent = scan.entries
            .filter { entry ->
                // Re-checked at the open itself (fail closed):
                // the check above and this open are not atomic.
                if (!isCanonicalEntryPath(
                        sourceRoot, entry.relPath, entry.file,
                    )
                ) {
                    return@filter true
                }
                try {
                    Files.newInputStream(
                        entry.file.toPath(), LinkOption.NOFOLLOW_LINKS,
                    ).use { input ->
                        secretMaterialInStream(
                            input,
                            isEnvTemplate = isEnvTemplatePath(entry.relPath),
                        )
                    }
                } catch (_: IOException) {
                    // Unreadable / swapped for a symlink after the
                    // scan: fail closed, never publish unscanned.
                    true
                }
            }
            .map { it.relPath }
        if (secretContent.isNotEmpty()) {
            return DeployResult.Failed(
                "Refused: these files contain what looks like a real " +
                    "token/key and must never be published: " +
                    secretContent.take(5).joinToString(", ") +
                    ". Remove the secret (use env vars) and deploy again.",
            )
        }
        val warnings = ArrayList<String>()
        if (scan.entries.none { it.relPath == "index.html" }) {
            warnings.add(
                "No index.html at the site root — GitHub Pages will " +
                    "show a 404 until one exists" +
                    if (sourceSubdir == null) {
                        " (for a built app, deploy the dist/ folder)."
                    } else {
                        "."
                    },
            )
        }
        if (scan.skippedSecretPaths > 0) {
            warnings.add(
                "${scan.skippedSecretPaths} secret file(s) were left " +
                    "out of the deploy.",
            )
        }
        if (executable.isNotEmpty()) {
            warnings.add(
                "Executable CI config was included: " +
                    executable.joinToString(", "),
            )
        }

        // --- repo -------------------------------------------------------
        val repoPath = "/repos/$owner/$repo"
        val repoResponse = try {
            github(token, "GET", repoPath)
        } catch (e: Exception) {
            return networkFailure("checking the repo", e)
        }
        var defaultBranch: String? = null
        var isPrivate = false
        when (repoResponse.status) {
            200 -> {
                val json = Json.parseObjectOrNull(repoResponse.body)
                defaultBranch = json?.get("default_branch") as? String
                isPrivate = json?.get("private") as? Boolean ?: false
            }
            404 -> {
                if (!createRepoIfMissing) {
                    return DeployResult.NeedsSetup(
                        message = "Repo $owner/$repo was not found, so " +
                            "nothing was deployed.",
                        setupHint = "Create the repo on GitHub first, or " +
                            "tick \"create the repo\" in the deploy dialog " +
                            "(it will be public — free GitHub Pages " +
                            "needs a public repo).",
                    )
                }
                if (!confirmPublicRepo) {
                    return DeployResult.NeedsSetup(
                        message = "Creating $owner/$repo would publish " +
                            "this project's code in a new PUBLIC repo " +
                            "(free GitHub Pages needs public). Nothing " +
                            "was deployed.",
                        setupHint = "Confirm the public repo in the " +
                            "deploy dialog, or create the repo yourself " +
                            "and deploy again.",
                    )
                }
                val me = try {
                    github(token, "GET", "/user")
                } catch (e: Exception) {
                    return networkFailure("checking the GitHub account", e)
                }
                val login = Json.parseObjectOrNull(me.body)
                    ?.get("login") as? String
                if (me.status != 200 || login == null ||
                    !login.equals(owner, ignoreCase = true)
                ) {
                    return DeployResult.Failed(
                        "The connected GitHub account" +
                            (login?.let { " ($it)" } ?: "") +
                            " cannot create repos under '$owner'. " +
                            "Create $owner/$repo on GitHub first, then deploy.",
                    )
                }
                val created = try {
                    github(
                        token, "POST", "/user/repos",
                        mapOf(
                            "name" to repo,
                            "private" to false,
                            "auto_init" to true,
                            "description" to "Website deployed from the " +
                                "Website Builder app",
                        ),
                    )
                } catch (e: Exception) {
                    return networkFailure("creating the repo", e)
                }
                if (created.status != 201) {
                    return DeployResult.Failed(
                        "GitHub refused to create $owner/$repo " +
                            "(${created.status}): ${githubError(created.body)}" +
                            if (created.status == 403) {
                                ". The Nexus Agent 6682 GitHub App needs " +
                                    "Repository creation (or Administration) " +
                                    "Read and write; approve the updated " +
                                    "installation permissions, then reconnect."
                            } else {
                                ""
                            },
                        httpStatus = created.status,
                    )
                }
                val json = Json.parseObjectOrNull(created.body)
                defaultBranch = json?.get("default_branch") as? String
                warnings.add("Created public repo $owner/$repo.")
            }
            else -> return DeployResult.Failed(
                "GitHub repo check failed (${repoResponse.status}): " +
                    githubError(repoResponse.body),
                httpStatus = repoResponse.status,
            )
        }
        if (isPrivate) {
            warnings.add(
                "$owner/$repo is private — GitHub Pages on a private " +
                    "repo needs a paid GitHub plan.",
            )
        }
        if (defaultBranch != null && branch == defaultBranch &&
            !confirmReplaceDefaultBranch
        ) {
            return DeployResult.Failed(
                "Refused: '$branch' is the default branch of " +
                    "$owner/$repo and deploying replaces its whole " +
                    "file tree. Deploy to a 'gh-pages' branch instead, " +
                    "or explicitly confirm replacing the default branch.",
            )
        }

        // --- push tree --------------------------------------------------
        val headSha: String? = try {
            val ref = github(
                token, "GET",
                "$repoPath/git/ref/heads/${urlPath(branch)}",
            )
            when (ref.status) {
                200 -> (Json.parseObjectOrNull(ref.body)?.get("object")
                    as? Map<*, *>)?.get("sha") as? String
                404 -> null
                else -> return DeployResult.Failed(
                    "GitHub branch check failed (${ref.status}): " +
                        githubError(ref.body),
                    httpStatus = ref.status,
                )
            }
        } catch (e: Exception) {
            return networkFailure("checking the branch", e)
        }

        val treeEntries = ArrayList<Map<String, Any?>>()
        for (entry in scan.entries) {
            // Bounded, NOFOLLOW read of the exact bytes that will
            // be uploaded. The pre-scan above ran before network
            // calls, so a file swapped since (same size, secret
            // content; or a symlink to one) would otherwise ride
            // through on the old verdict — the bytes themselves
            // are re-scanned here, immediately before upload.
            if (!isCanonicalEntryPath(
                    sourceRoot, entry.relPath, entry.file,
                )
            ) {
                return DeployResult.Failed(
                    "${entry.relPath} changed during deploy; wait " +
                        "for the current work to finish and deploy " +
                        "again. No commit was made.",
                )
            }
            val bytes = try {
                Files.newInputStream(
                    entry.file.toPath(), LinkOption.NOFOLLOW_LINKS,
                ).use { input ->
                    readBounded(input, MAX_DEPLOY_FILE_BYTES)
                }
            } catch (e: IOException) {
                return DeployResult.Failed(
                    "Could not read ${entry.relPath}: ${e.message}. " +
                        "No commit was made.",
                )
            }
            if (bytes == null || bytes.size.toLong() != entry.sizeBytes) {
                return DeployResult.Failed(
                    "${entry.relPath} changed during deploy; wait for " +
                        "the current work to finish and deploy again. " +
                        "No commit was made.",
                )
            }
            if (secretMaterialInBytes(
                    bytes,
                    isEnvTemplate = isEnvTemplatePath(entry.relPath),
                )
            ) {
                return DeployResult.Failed(
                    "Refused: ${entry.relPath} contains what looks " +
                        "like a real token/key and must never be " +
                        "published. Remove the secret (use env vars) " +
                        "and deploy again. No commit was made.",
                )
            }
            val blob = try {
                github(
                    token, "POST", "$repoPath/git/blobs",
                    mapOf(
                        "content" to Base64.getEncoder().encodeToString(bytes),
                        "encoding" to "base64",
                    ),
                )
            } catch (e: Exception) {
                return networkFailure("uploading ${entry.relPath}", e)
            }
            val sha = Json.parseObjectOrNull(blob.body)?.get("sha") as? String
            if (blob.status != 201 || sha == null) {
                return DeployResult.Failed(
                    "GitHub refused the upload of ${entry.relPath} " +
                        "(${blob.status}): ${githubError(blob.body)}. " +
                        "No commit was made.",
                    httpStatus = blob.status,
                )
            }
            treeEntries.add(
                mapOf(
                    "path" to entry.relPath,
                    "mode" to if (entry.executable) "100755" else "100644",
                    "type" to "blob",
                    "sha" to sha,
                ),
            )
        }
        // No base_tree: the new tree is exactly the project, so files
        // deleted from the project stop being published.
        val tree = try {
            github(token, "POST", "$repoPath/git/trees", mapOf("tree" to treeEntries))
        } catch (e: Exception) {
            return networkFailure("creating the deploy tree", e)
        }
        val treeSha = Json.parseObjectOrNull(tree.body)?.get("sha") as? String
        if (tree.status != 201 || treeSha == null) {
            return DeployResult.Failed(
                "GitHub refused the deploy tree (${tree.status}): " +
                    "${githubError(tree.body)}. No commit was made.",
                httpStatus = tree.status,
            )
        }
        val commit = try {
            github(
                token, "POST", "$repoPath/git/commits",
                mapOf(
                    "message" to commitMessage,
                    "tree" to treeSha,
                    "parents" to listOfNotNull(headSha),
                ),
            )
        } catch (e: Exception) {
            return networkFailure("creating the deploy commit", e)
        }
        val commitSha = Json.parseObjectOrNull(commit.body)?.get("sha") as? String
        if (commit.status != 201 || commitSha == null) {
            return DeployResult.Failed(
                "GitHub refused the deploy commit (${commit.status}): " +
                    githubError(commit.body),
                httpStatus = commit.status,
            )
        }
        val refUpdate = try {
            if (headSha != null) {
                github(
                    token, "PATCH",
                    "$repoPath/git/refs/heads/${urlPath(branch)}",
                    mapOf("sha" to commitSha, "force" to false),
                )
            } else {
                github(
                    token, "POST", "$repoPath/git/refs",
                    mapOf("ref" to "refs/heads/$branch", "sha" to commitSha),
                )
            }
        } catch (e: Exception) {
            return networkFailure("updating the $branch branch", e)
        }
        if (refUpdate.status !in 200..201) {
            return DeployResult.Failed(
                "GitHub refused to update branch '$branch' " +
                    "(${refUpdate.status}): ${githubError(refUpdate.body)}",
                httpStatus = refUpdate.status,
            )
        }

        if (!enablePages) {
            return DeployResult.GitHubSynced(
                message = "Pushed ${scan.entries.size} file(s) to " +
                    "$owner/$repo@$branch (commit ${commitSha.take(7)}).",
                repoUrl = "https://github.com/$owner/$repo/tree/$branch",
                commitSha = commitSha,
                fileCount = scan.entries.size,
                skippedSecretPaths = scan.skippedSecretPaths,
                warnings = warnings,
            )
        }

        // --- enable / update Pages --------------------------------------
        val pagesBody = mapOf(
            "source" to mapOf("branch" to branch, "path" to "/"),
        )
        val pages = try {
            val existing = github(token, "GET", "$repoPath/pages")
            when (existing.status) {
                200 -> github(token, "PUT", "$repoPath/pages", pagesBody)
                404 -> github(token, "POST", "$repoPath/pages", pagesBody)
                else -> existing
            }
        } catch (e: Exception) {
            return DeployResult.Failed(
                "Files were pushed to $owner/$repo@$branch " +
                    "(commit ${commitSha.take(7)}), but enabling " +
                    "GitHub Pages failed: ${redactSecrets(e.message ?: "network error")}. " +
                    "Enable it in the repo's Settings → Pages " +
                    "(branch: $branch).",
            )
        }
        if (pages.status !in listOf(200, 201, 204)) {
            return DeployResult.Failed(
                "Files were pushed to $owner/$repo@$branch " +
                    "(commit ${commitSha.take(7)}), but GitHub Pages " +
                    "could not be enabled (${pages.status}): " +
                    "${githubError(pages.body)}. Enable it in the " +
                    "repo's Settings → Pages (branch: $branch).",
                httpStatus = pages.status,
            )
        }
        val apiUrl = Json.parseObjectOrNull(pages.body)
            ?.get("html_url") as? String
        val url = apiUrl?.takeIf { it.startsWith("https://") }
            ?: pagesUrl(owner, repo)
        return DeployResult.GitHubPagesDeployed(
            message = "Deployed ${scan.entries.size} file(s) to " +
                "$owner/$repo@$branch (commit ${commitSha.take(7)}). " +
                "GitHub Pages is building — the site usually appears " +
                "at $url within a few minutes.",
            url = url,
            commitSha = commitSha,
            fileCount = scan.entries.size,
            skippedSecretPaths = scan.skippedSecretPaths,
            warnings = warnings,
        )
    }

    /**
     * Trigger a Render deploy hook. [hookUrl] is the secret-bearing
     * URL from Render → service → Settings → Deploy Hook; it is never
     * echoed back. Absent/invalid hook = [DeployResult.NeedsSetup] /
     * [DeployResult.Failed] with nothing sent.
     */
    fun triggerRenderDeployHook(hookUrl: String?): DeployResult {
        if (hookUrl.isNullOrBlank()) {
            return DeployResult.NeedsSetup(
                message = "No Render deploy hook is saved, so nothing " +
                    "was triggered.",
                setupHint = "In Render, open your service → Settings → " +
                    "Deploy Hook, copy the hook URL and paste it here. " +
                    "Note: the hook only tells Render to rebuild the " +
                    "repo it is connected to — it does not upload " +
                    "files from this phone. Push the project to that " +
                    "repo first (e.g. deploy to GitHub), then trigger " +
                    "the hook.",
            )
        }
        val error = validateRenderHookUrl(hookUrl)
        if (error != null) {
            return DeployResult.Failed(error)
        }
        val response = try {
            transport.execute("POST", hookUrl.trim(), emptyMap(), null)
        } catch (e: Exception) {
            return DeployResult.Failed(
                "Render deploy hook could not be reached: " +
                    redactHook(hookUrl, e.message ?: "network error"),
            )
        }
        return if (response.status in 200..299) {
            DeployResult.RenderHookAccepted(
                message = "Render accepted the deploy hook " +
                    "(${response.status}) and will rebuild the repo " +
                    "it is connected to. This does not upload files " +
                    "from this phone, and the build itself can still " +
                    "fail — check the service's Events/Logs in Render.",
            )
        } else {
            DeployResult.Failed(
                "Render refused the deploy hook (${response.status}): " +
                    redactHook(hookUrl, response.body.take(300)),
                httpStatus = response.status,
            )
        }
    }

    // ------------------------------------------------------------- helpers

    /**
     * Strip the hook URL *and* its bare key value from [text]: an
     * error body may echo either, and neither may reach the UI.
     */
    private fun redactHook(hookUrl: String, text: String): String {
        var out = redactSecrets(text).replace(hookUrl.trim(), "[hook url]")
        val key = runCatching {
            URI(hookUrl.trim()).rawQuery?.split('&')
                ?.firstOrNull { it.startsWith("key=") }
                ?.removePrefix("key=")
        }.getOrNull()
        if (!key.isNullOrBlank()) out = out.replace(key, "[hook key]")
        return out
    }

    private fun resolveSourceRoot(sourceSubdir: String?): File {
        val root = projectRoot.canonicalFile
        if (sourceSubdir.isNullOrBlank()) return root
        val segments = sourceSubdir.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." } ||
            sourceSubdir.trim().startsWith("/")
        ) {
            throw ProjectTreeException("Invalid deploy folder: $sourceSubdir")
        }
        val lexical = File(root, segments.joinToString("/"))
        if (java.nio.file.Files.isSymbolicLink(lexical.toPath())) {
            throw ProjectTreeException(
                "Deploy folder $sourceSubdir is a symlink; refusing.",
            )
        }
        val canonical = lexical.canonicalFile
        if (!canonical.path.startsWith(root.path + File.separator)) {
            throw ProjectTreeException(
                "Deploy folder escapes the project: $sourceSubdir",
            )
        }
        if (ProjectFiles.isSecretPath(segments.joinToString("/"))) {
            throw ProjectTreeException(
                "Deploy folder $sourceSubdir is a secret path; refusing.",
            )
        }
        if (!canonical.isDirectory) {
            throw ProjectTreeException(
                "Deploy folder $sourceSubdir does not exist.",
            )
        }
        return canonical
    }

    private fun github(
        token: String,
        method: String,
        path: String,
        body: Map<String, Any?>? = null,
    ): DeployHttpResponse = transport.execute(
        method = method,
        url = gitHubApiBase.trimEnd('/') + path,
        headers = mapOf(
            "Authorization" to "Bearer $token",
            "Accept" to "application/vnd.github+json",
            "X-GitHub-Api-Version" to "2022-11-28",
            "User-Agent" to Http.USER_AGENT,
        ),
        bodyJson = body?.let { Json.stringify(it) },
    )

    private fun networkFailure(what: String, e: Exception): DeployResult.Failed =
        DeployResult.Failed(
            "Network error while $what: " +
                redactSecrets(e.message ?: e.javaClass.simpleName),
        )

    private fun githubError(body: String): String {
        val message = Json.parseObjectOrNull(body)?.get("message") as? String
        return redactSecrets((message ?: body).take(300))
            .ifBlank { "no detail from GitHub" }
    }

    private fun urlPath(ref: String): String =
        ref.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    companion object {
        const val MAX_DEPLOY_FILES = 500
        const val MAX_DEPLOY_BYTES = 50L * 1024 * 1024
        const val MAX_DEPLOY_FILE_BYTES = 10L * 1024 * 1024

        private val OWNER_REGEX =
            Regex("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?")
        private val REPO_REGEX =
            Regex("\\.?[A-Za-z0-9](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
        private val RENDER_HOOK_PATH = Regex("^/deploy/srv-[A-Za-z0-9]+$")

        /** The URL GitHub Pages serves [owner]/[repo] at. */
        fun pagesUrl(owner: String, repo: String): String =
            if (repo.equals("$owner.github.io", ignoreCase = true)) {
                "https://${owner.lowercase()}.github.io/"
            } else {
                "https://${owner.lowercase()}.github.io/$repo/"
            }

        /**
         * Null when [url] is a well-formed Render deploy hook, else a
         * showable error. The URL itself (it carries a secret key) is
         * never included in the error.
         */
        fun validateRenderHookUrl(url: String): String? {
            val uri = try {
                URI(url.trim())
            } catch (_: Exception) {
                return "That is not a valid Render deploy hook URL."
            }
            if (uri.scheme != "https" || uri.host != "api.render.com" ||
                !RENDER_HOOK_PATH.matches(uri.path ?: "")
            ) {
                return "That does not look like a Render deploy hook " +
                    "URL (expected https://api.render.com/deploy/srv-… " +
                    "with a key). Copy it from Render → service → " +
                    "Settings → Deploy Hook."
            }
            val hasKey = (uri.rawQuery ?: "").split('&').any { part ->
                part.startsWith("key=") && part.length > "key=".length
            }
            if (!hasKey) {
                return "That Render deploy hook URL is missing its " +
                    "key — copy the full URL from Render → service → " +
                    "Settings → Deploy Hook."
            }
            return null
        }
    }
}

// ------------------------------------------------------- deploy settings

/** Last GitHub Pages target used for a chat (prefills the dialog). */
data class GitHubDeployTarget(
    val owner: String,
    val repo: String,
    val branch: String = "gh-pages",
)

/** Per-chat GitHub sync state (timestamp, commit, options, synced blob SHAs). */
data class GitHubSyncMetadata(
    val targetKey: String,
    val lastSyncedAtMs: Long,
    val lastCommitSha: String? = null,
    val enablePages: Boolean = false,
    val sourceSubdir: String? = null,
    val commitMessage: String = DEFAULT_SYNC_COMMIT_MESSAGE,
    val syncedBlobShas: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_SYNC_COMMIT_MESSAGE = "Update website from Website Builder"
    }
}

/**
 * Per-chat deploy settings in encrypted prefs: the Render hook URL
 * (secret-bearing) and the last GitHub target. Keys are hashed
 * session ids, so no chat id or hook value leaks through key names.
 */
class DeploySettingsStore(context: Context) {
    private val appContext = context.applicationContext

    private fun prefs() = encryptedPrefs(appContext, PREFS_NAME)

    private fun key(sessionId: String, suffix: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) } + "." + suffix
    }

    fun renderHook(sessionId: String): String? =
        prefs().getString(key(sessionId, "render_hook"), null)
            ?.takeIf { it.isNotBlank() }

    /** Save (or clear, with null/blank) the hook. False = write failed. */
    fun setRenderHook(sessionId: String, hookUrl: String?): Boolean {
        val editor = prefs().edit()
        if (hookUrl.isNullOrBlank()) {
            editor.remove(key(sessionId, "render_hook"))
        } else {
            editor.putString(key(sessionId, "render_hook"), hookUrl.trim())
        }
        return editor.commit()
    }

    fun gitHubTarget(sessionId: String): GitHubDeployTarget? {
        val raw = prefs().getString(key(sessionId, "github_target"), null)
            ?: return null
        val map = Json.parseObjectOrNull(raw) ?: return null
        val owner = map["owner"] as? String ?: return null
        val repo = map["repo"] as? String ?: return null
        val branch = (map["branch"] as? String)
            ?.takeIf { it.isNotBlank() } ?: "gh-pages"
        return GitHubDeployTarget(owner, repo, branch)
    }

    fun setGitHubTarget(sessionId: String, target: GitHubDeployTarget): Boolean =
        prefs().edit()
            .putString(
                key(sessionId, "github_target"),
                Json.stringify(
                    mapOf(
                        "owner" to target.owner,
                        "repo" to target.repo,
                        "branch" to target.branch,
                    ),
                ),
            )
            .commit()

    fun clearGitHubTarget(sessionId: String): Boolean =
        prefs().edit()
            .remove(key(sessionId, "github_target"))
            .remove(key(sessionId, "github_sync_meta"))
            .commit()

    fun gitHubSyncState(sessionId: String): GitHubSyncMetadata? {
        val raw = prefs().getString(key(sessionId, "github_sync_meta"), null)
            ?: return null
        val map = Json.parseObjectOrNull(raw) ?: return null
        val targetKey = map["targetKey"] as? String ?: ""
        val lastSyncedAtMs = (map["lastSyncedAtMs"] as? Number)?.toLong() ?: 0L
        val lastCommitSha = (map["lastCommitSha"] as? String)?.takeIf { it.isNotBlank() }
        val enablePages = map["enablePages"] as? Boolean ?: false
        val sourceSubdir = (map["sourceSubdir"] as? String)?.takeIf { it.isNotBlank() }
        val commitMessage = (map["commitMessage"] as? String)
            ?.takeIf { it.isNotBlank() }
            ?: GitHubSyncMetadata.DEFAULT_SYNC_COMMIT_MESSAGE
        val rawHashes = map["syncedBlobShas"] as? Map<*, *>
        val hashes = LinkedHashMap<String, String>()
        rawHashes?.forEach { (k, v) ->
            if (k is String && v is String) hashes[k] = v
        }
        return GitHubSyncMetadata(
            targetKey = targetKey,
            lastSyncedAtMs = lastSyncedAtMs,
            lastCommitSha = lastCommitSha,
            enablePages = enablePages,
            sourceSubdir = sourceSubdir,
            commitMessage = commitMessage,
            syncedBlobShas = hashes,
        )
    }

    fun setGitHubSyncState(
        sessionId: String,
        state: GitHubSyncMetadata,
    ): Boolean = prefs().edit()
        .putString(
            key(sessionId, "github_sync_meta"),
            Json.stringify(
                mapOf(
                    "targetKey" to state.targetKey,
                    "lastSyncedAtMs" to state.lastSyncedAtMs,
                    "lastCommitSha" to state.lastCommitSha,
                    "enablePages" to state.enablePages,
                    "sourceSubdir" to state.sourceSubdir,
                    "commitMessage" to state.commitMessage,
                    // Cap stored manifest entries cleanly.
                    "syncedBlobShas" to state.syncedBlobShas.entries
                        .take(MAX_STORED_HASHES)
                        .associate { it.key to it.value },
                ),
            ),
        )
        .commit()

    private companion object {
        const val PREFS_NAME = "deploy_settings_encrypted"
        const val MAX_STORED_HASHES = 500
    }
}

/**
 * deploy_site agent-tool executor (audit pass 4/5 parity with the
 * site tool). Uses only this chat's saved settings + the encrypted
 * GitHub token; model args can pick target/owner/repo/branch/subdir
 * but never supply a token or hook URL. Creating a new PUBLIC repo,
 * replacing a default branch, and including executable config stay
 * dialog-only (all confirm flags false), so those cases return the
 * deployer's honest NeedsSetup/Failed text instead of publishing.
 */
class DeploySiteToolExecutor(context: Context) {
    private val appContext = context.applicationContext

    suspend fun execute(
        args: JsonValue.Obj,
        sessionId: String,
        projectRoot: File,
    ): String = kotlinx.coroutines.withContext(
        kotlinx.coroutines.Dispatchers.IO,
    ) {
        val target = args.optString("target").trim().lowercase()
            .ifBlank { "github_pages" }
        val settings = DeploySettingsStore(appContext)
        val deployer = ProjectDeployer(appContext, projectRoot)
        val result = when (target) {
            "render" -> deployer.triggerRenderDeployHook(
                settings.renderHook(sessionId),
            )
            "github_pages", "github-pages", "pages" -> {
                val saved = settings.gitHubTarget(sessionId)
                val owner = args.optString("owner").trim()
                    .ifBlank { saved?.owner.orEmpty() }
                val repo = args.optString("repo").trim()
                    .ifBlank { saved?.repo.orEmpty() }
                if (owner.isBlank() || repo.isBlank()) {
                    return@withContext "Nothing was deployed: deploy_site " +
                        "needs a GitHub owner and repo, and this chat has " +
                        "no saved deploy target. Ask the user for " +
                        "owner/repo, or tell them to set it once in the " +
                        "menu deploy dialog."
                }
                val branch = args.optString("branch").trim()
                    .ifBlank { saved?.branch ?: "gh-pages" }
                val deployed = deployer.deployToGitHubPages(
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    sourceSubdir = args.optString("source_subdir")
                        .trim().takeIf { it.isNotBlank() },
                    createRepoIfMissing = false,
                    confirmPublicRepo = false,
                    confirmReplaceDefaultBranch = false,
                    confirmExecutableConfig = false,
                )
                if (deployed is DeployResult.GitHubPagesDeployed) {
                    runCatching {
                        settings.setGitHubTarget(
                            sessionId,
                            GitHubDeployTarget(owner, repo, branch),
                        )
                    }
                }
                deployed
            }
            else -> return@withContext "Nothing was deployed: unknown " +
                "deploy target '$target' (use github_pages or render)."
        }
        when (result) {
            is DeployResult.NeedsSetup ->
                result.message + " " + result.setupHint
            is DeployResult.Failed -> result.message
            is DeployResult.GitHubPagesDeployed -> buildString {
                append(result.message)
                append(" URL: ").append(result.url)
                append(" (").append(result.fileCount)
                    .append(" file(s), commit ")
                    .append(result.commitSha.take(12)).append(")")
                if (result.skippedSecretPaths > 0) {
                    append(" ").append(result.skippedSecretPaths)
                        .append(" secret file(s) were left out.")
                }
                result.warnings.forEach { append(" ").append(it) }
            }
            is DeployResult.RenderHookAccepted -> result.message
            // deploy_site always enables Pages, so this is
            // unreachable today; handled for exhaustiveness.
            is DeployResult.GitHubSynced ->
                result.message + " " + result.repoUrl
        }
    }
}

// ------------------------------------------------------------- dialog UI

/**
 * Ready-to-call export / versions / deploy dialog. The host activity
 * only wires a menu item to [show] and forwards `onActivityResult`
 * to [handleActivityResult] (for "Save ZIP as…"). All work runs on a
 * background thread; results land as dialogs/toasts on the UI thread.
 */
object ProjectExportUi {

    const val REQUEST_SAVE_ZIP = 0x5A17

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "project-export").apply { isDaemon = true }
    }

    // Pending "Save ZIP as…" target, set by show()'s menu and
    // consumed by handleActivityResult. Process death between picker
    // and result loses it; the result is then honestly reported as
    // not handled instead of writing the wrong project's ZIP.
    @Volatile
    private var pendingSave: Triple<String, String, File>? = null

    fun show(
        activity: Activity,
        sessionId: String,
        projectName: String,
        onProjectRestored: () -> Unit = {},
    ) {
        val projectRoot = try {
            com.farid.websitebuilder.chat.ChatWorkspaceStore(activity)
                .ensureWorkspace(sessionId).projectDir
        } catch (e: Exception) {
            toast(activity, e.message ?: "Project folder unavailable.")
            return
        }
        val items = arrayOf(
            "Share project ZIP",
            "Save ZIP as…",
            "Save version snapshot",
            "Versions… (restore / delete)",
            "Deploy to GitHub Pages…",
            "Deploy with Render hook…",
        )
        AlertDialog.Builder(activity)
            .setTitle(projectName.ifBlank { "Project" })
            .setItems(items) { _, which ->
                when (which) {
                    0 -> shareZip(activity, projectRoot, projectName)
                    1 -> {
                        pendingSave = Triple(sessionId, projectName, projectRoot)
                        runCatching {
                            activity.startActivityForResult(
                                ProjectShare.saveAsIntent(projectName),
                                REQUEST_SAVE_ZIP,
                            )
                        }.onFailure {
                            pendingSave = null
                            toast(activity, "No file picker available.")
                        }
                    }
                    2 -> snapshotDialog(activity, sessionId)
                    3 -> versionsDialog(
                        activity, sessionId, onProjectRestored,
                    )
                    4 -> gitHubDialog(activity, sessionId, projectRoot)
                    5 -> renderDialog(activity, sessionId, projectRoot)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /**
     * Forward from the host's `onActivityResult`. Returns true when
     * the result belonged to "Save ZIP as…".
     */
    fun handleActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ): Boolean {
        if (requestCode != REQUEST_SAVE_ZIP) return false
        val pending = pendingSave
        pendingSave = null
        if (resultCode != Activity.RESULT_OK) return true
        val uri = data?.data
        if (pending == null || uri == null) {
            toast(
                activity,
                "ZIP was not saved (the app restarted while picking). " +
                    "Please try again.",
            )
            return true
        }
        val (_, projectName, projectRoot) = pending
        runAsync(activity, "Saving ZIP…") {
            val result = ProjectShare.writeZipToUri(
                activity.applicationContext, uri, projectRoot,
            )
            "Saved ${ProjectExporter.zipFileName(projectName)} — " +
                "${result.fileCount} file(s), ${formatBytes(result.totalBytes)}" +
                skippedNote(result.skippedSecretPaths, result.skippedDirs)
        }
        return true
    }

    // ------------------------------------------------------------ actions

    private fun shareZip(activity: Activity, projectRoot: File, projectName: String) {
        runAsyncRaw(activity) {
            val result = ProjectShare.buildShareIntent(
                activity.applicationContext, projectRoot, projectName,
            )
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val intent = result.intent
                if (intent != null) {
                    runCatching { activity.startActivity(intent) }
                        .onFailure { toast(activity, "No app can receive the ZIP.") }
                    result.export?.let { export ->
                        if (export.skippedSecretPaths > 0) {
                            toast(
                                activity,
                                "${export.skippedSecretPaths} secret file(s) " +
                                    "were left out of the ZIP.",
                            )
                        }
                    }
                } else {
                    AlertDialog.Builder(activity)
                        .setTitle("Share project ZIP")
                        .setMessage(result.unavailableReason)
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun snapshotDialog(activity: Activity, sessionId: String) {
        val input = editText(activity, "Label (optional, e.g. before redesign)")
        AlertDialog.Builder(activity)
            .setTitle("Save version snapshot")
            .setMessage(
                "Saves a local copy of the project files (including " +
                    ".env) that you can restore later. node_modules, " +
                    "dist and .git are not copied.",
            )
            .setView(padded(activity, input))
            .setPositiveButton("Save snapshot") { _, _ ->
                val label = input.text.toString()
                runAsync(activity, "Saving snapshot…") {
                    val result = ProjectVersions.forSession(activity, sessionId)
                        .createSnapshot(label)
                    if (!result.createdNew) {
                        "Nothing changed since the last snapshot " +
                            "(${result.version.label}); no duplicate saved."
                    } else {
                        "Snapshot saved: ${result.version.label} — " +
                            "${result.version.fileCount} file(s), " +
                            formatBytes(result.version.totalBytes) +
                            if (result.prunedCount > 0) {
                                ". ${result.prunedCount} oldest " +
                                    "snapshot(s) pruned."
                            } else {
                                "."
                            }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun versionsDialog(
        activity: Activity,
        sessionId: String,
        onProjectRestored: () -> Unit,
    ) {
        runAsyncRaw(activity) {
            val versions = runCatching {
                ProjectVersions.forSession(activity, sessionId).list()
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val list = versions.getOrElse {
                    toast(activity, it.message ?: "Could not load versions.")
                    return@runOnUiThread
                }
                if (list.isEmpty()) {
                    AlertDialog.Builder(activity)
                        .setTitle("Versions")
                        .setMessage(
                            "No snapshots yet. Use \"Save version " +
                                "snapshot\" before a big change, then " +
                                "restore it here if needed.",
                        )
                        .setPositiveButton("OK", null)
                        .show()
                    return@runOnUiThread
                }
                val dateFormat = DateFormat.getDateTimeInstance(
                    DateFormat.MEDIUM, DateFormat.SHORT,
                )
                val labels = list.map { version ->
                    "${version.label}\n${dateFormat.format(Date(version.createdAtMs))}" +
                        " · ${version.fileCount} files · " +
                        formatBytes(version.totalBytes)
                }.toTypedArray()
                AlertDialog.Builder(activity)
                    .setTitle("Versions")
                    .setItems(labels) { _, which ->
                        val version = list[which]
                        AlertDialog.Builder(activity)
                            .setTitle(version.label)
                            .setItems(
                                arrayOf("Restore this version", "Delete snapshot"),
                            ) { _, action ->
                                if (action == 0) {
                                    confirmRestore(
                                        activity, sessionId,
                                        version.id, version.label,
                                        onProjectRestored,
                                    )
                                } else {
                                    AlertDialog.Builder(activity)
                                        .setTitle("স্ন্যাপশট ডিলিট করবেন?")
                                        .setMessage(
                                            "\"${version.label}\" স্থায়ীভাবে " +
                                                "ডিলিট করা হবে।",
                                        )
                                        .setPositiveButton(
                                            "হ্যাঁ, ডিলিট করুন",
                                        ) { _, _ ->
                                            runAsync(activity, "Deleting…") {
                                                val deleted = ProjectVersions
                                                    .forSession(activity, sessionId)
                                                    .delete(version.id)
                                                if (deleted) {
                                                    "Snapshot deleted."
                                                } else {
                                                    "Snapshot was already gone."
                                                }
                                            }
                                        }
                                        .setNegativeButton("না", null)
                                        .show()
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun confirmRestore(
        activity: Activity,
        sessionId: String,
        versionId: String,
        label: String,
        onProjectRestored: () -> Unit,
    ) {
        AlertDialog.Builder(activity)
            .setTitle("\"$label\" ফিরিয়ে আনবেন?")
            .setMessage(
                "প্রজেক্টের ফাইলগুলো এই স্ন্যাপশট দিয়ে বদলে দেওয়া " +
                    "হবে। বর্তমান অবস্থা আগে নতুন স্ন্যাপশট হিসেবে " +
                    "সেভ করা হবে, তাই এটি ফেরত আনা যাবে। " +
                    "node_modules, dist আর .git-এ হাত দেওয়া হবে না।",
            )
            .setPositiveButton("হ্যাঁ, ফিরিয়ে আনুন") { _, _ ->
                runAsync(activity, "Restoring…") {
                    val result = ProjectVersions.forSession(activity, sessionId)
                        .restore(versionId)
                    activity.runOnUiThread { onProjectRestored() }
                    "Restored \"${result.restored.label}\" — " +
                        "${result.fileCount} file(s)." +
                        (result.backup?.let {
                            " Previous state saved as \"${it.label}\"."
                        } ?: "")
                }
            }
            .setNegativeButton("না", null)
            .show()
    }

    private fun gitHubDialog(
        activity: Activity,
        sessionId: String,
        projectRoot: File,
    ) {
        val store = DeploySettingsStore(activity)
        val saved = runCatching { store.gitHubTarget(sessionId) }.getOrNull()
        val ownerInput = editText(activity, "GitHub owner (your username)")
            .apply { setText(saved?.owner ?: "") }
        val repoInput = editText(activity, "Repository name")
            .apply { setText(saved?.repo ?: "") }
        val branchInput = editText(activity, "Branch")
            .apply { setText(saved?.branch ?: "gh-pages") }
        val subdirInput = editText(
            activity, "Folder to deploy (blank = project root)",
        )
        // Built React apps serve from dist/, not the source root.
        val distIndex = File(projectRoot, "dist/index.html").isFile
        val rootIndex = File(projectRoot, "index.html").isFile
        if (distIndex && !rootIndex) subdirInput.setText("dist")
        val createRepo = CheckBox(activity).apply {
            text = "Create the repo if it does not exist"
        }
        val publicRepo = CheckBox(activity).apply {
            text = "I understand a created repo is PUBLIC " +
                "(free GitHub Pages needs public; anyone can see the code)"
        }
        val replaceDefault = CheckBox(activity).apply {
            text = "Allow replacing the repo's default branch " +
                "(its old files are replaced)"
        }
        val executable = CheckBox(activity).apply {
            text = "Include workflow/CI files (.github/workflows)"
        }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ownerInput)
            addView(repoInput)
            addView(branchInput)
            addView(subdirInput)
            addView(createRepo)
            addView(publicRepo)
            addView(replaceDefault)
            addView(executable)
        }
        AlertDialog.Builder(activity)
            .setTitle("Deploy to GitHub Pages")
            .setMessage(
                "Pushes the project files to the branch and enables " +
                    "GitHub Pages. Secret files (.env, keys) are " +
                    "never published. GitHub must be connected " +
                    "(Connectors) with Contents write access.",
            )
            .setView(padded(activity, layout))
            .setPositiveButton("Deploy") { _, _ ->
                val owner = ownerInput.text.toString().trim()
                val repo = repoInput.text.toString().trim()
                val branch = branchInput.text.toString().trim()
                    .ifBlank { "gh-pages" }
                val subdir = subdirInput.text.toString().trim()
                    .ifBlank { null }
                if (owner.isBlank() || repo.isBlank()) {
                    toast(activity, "Enter the GitHub owner and repo name.")
                    return@setPositiveButton
                }
                // Destructive (the branch tree is replaced), so
                // this card stays — in Bengali (owner order).
                AlertDialog.Builder(activity)
                    .setTitle("$owner/$repo-তে ডিপ্লয় করবেন?")
                    .setMessage(
                        "ব্রাঞ্চ: $branch" +
                            (subdir?.let { "\nফোল্ডার: $it/" } ?: "") +
                            "\nব্রাঞ্চের ফাইলগুলো হুবহু প্রজেক্টের " +
                            "মতো হয়ে যাবে (প্রজেক্ট থেকে সরানো ফাইল " +
                            "আর প্রকাশিত থাকবে না, ব্রাঞ্চের পুরোনো " +
                            "ফাইল বদলে যাবে)।",
                    )
                    .setPositiveButton("হ্যাঁ, এখনই ডিপ্লয় করুন") { _, _ ->
                        runAsyncRaw(activity) {
                            val result = ProjectDeployer(activity, projectRoot)
                                .deployToGitHubPages(
                                    owner = owner,
                                    repo = repo,
                                    branch = branch,
                                    sourceSubdir = subdir,
                                    createRepoIfMissing = createRepo.isChecked,
                                    confirmPublicRepo = publicRepo.isChecked,
                                    confirmReplaceDefaultBranch =
                                        replaceDefault.isChecked,
                                    confirmExecutableConfig =
                                        executable.isChecked,
                                )
                            if (result is DeployResult.GitHubPagesDeployed) {
                                runCatching {
                                    store.setGitHubTarget(
                                        sessionId,
                                        GitHubDeployTarget(owner, repo, branch),
                                    )
                                }
                            }
                            showDeployResult(activity, "GitHub Pages", result)
                        }
                    }
                    .setNegativeButton("না", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderDialog(
        activity: Activity,
        sessionId: String,
        projectRoot: File,
    ) {
        val store = DeploySettingsStore(activity)
        val saved = runCatching { store.renderHook(sessionId) }.getOrNull()
        val input = editText(activity, "Render deploy hook URL").apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (saved != null) setText(saved)
        }
        AlertDialog.Builder(activity)
            .setTitle("Deploy with Render hook")
            .setMessage(
                "Paste the deploy hook from Render → your service → " +
                    "Settings → Deploy Hook. It is stored encrypted " +
                    "on this phone only.\n\nImportant: the hook only " +
                    "tells Render to rebuild the repo it is connected " +
                    "to — it does not upload files from this phone. " +
                    "Push the project to that repo first.",
            )
            .setView(padded(activity, input))
            .setPositiveButton("Save & trigger deploy") { _, _ ->
                val hook = input.text.toString().trim()
                val error = if (hook.isBlank()) {
                    null // deployer reports NeedsSetup honestly
                } else {
                    ProjectDeployer.validateRenderHookUrl(hook)
                }
                if (error != null) {
                    AlertDialog.Builder(activity)
                        .setTitle("Render hook")
                        .setMessage(error)
                        .setPositiveButton("OK", null)
                        .show()
                    return@setPositiveButton
                }
                runAsyncRaw(activity) {
                    if (hook.isNotBlank()) {
                        runCatching { store.setRenderHook(sessionId, hook) }
                    }
                    val result = ProjectDeployer(activity, projectRoot)
                        .triggerRenderDeployHook(
                            hook.ifBlank { store.renderHook(sessionId) },
                        )
                    showDeployResult(activity, "Render deploy", result)
                }
            }
            .setNeutralButton("সেভ করা হুক ডিলিট করুন") { _, _ ->
                // Destructive: Bengali card before the saved
                // hook is deleted (owner order).
                AlertDialog.Builder(activity)
                    .setTitle("সেভ করা Render হুক ডিলিট করবেন?")
                    .setMessage(
                        "এতে এই প্রজেক্টের সেভ করা Render ডিপ্লয় " +
                            "হুকটি ডিলিট হয়ে যাবে। আবার ডিপ্লয় " +
                            "করতে হলে হুকটি নতুন করে সেভ করতে হবে।",
                    )
                    .setPositiveButton("হ্যাঁ, ডিলিট করুন") { _, _ ->
                        runAsync(activity, "Clearing…") {
                            store.setRenderHook(sessionId, null)
                            "Saved Render hook cleared."
                        }
                    }
                    .setNegativeButton("না", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ helpers

    private fun showDeployResult(
        activity: Activity,
        title: String,
        result: DeployResult,
    ) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            val message = buildString {
                append(result.message)
                when (result) {
                    is DeployResult.NeedsSetup ->
                        append("\n\n").append(result.setupHint)
                    is DeployResult.GitHubPagesDeployed ->
                        result.warnings.forEach {
                            append("\n\n• ").append(it)
                        }
                    else -> Unit
                }
            }
            val builder = AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
            if (result is DeployResult.GitHubPagesDeployed) {
                builder.setNeutralButton("Open site") { _, _ ->
                    runCatching {
                        activity.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(result.url)),
                        )
                    }.onFailure { toast(activity, "No browser available.") }
                }
            }
            builder.show()
        }
    }

    /** Run [block] on the export thread; show its message / failure. */
    private fun runAsync(
        activity: Activity,
        progress: String,
        block: () -> String,
    ) {
        toast(activity, progress)
        runAsyncRaw(activity) {
            val outcome = runCatching(block)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                outcome.fold(
                    onSuccess = { message ->
                        AlertDialog.Builder(activity)
                            .setMessage(message)
                            .setPositiveButton("OK", null)
                            .show()
                    },
                    onFailure = { e ->
                        AlertDialog.Builder(activity)
                            .setTitle("Something went wrong")
                            .setMessage(
                                redactSecrets(
                                    e.message ?: "Unknown error.",
                                ),
                            )
                            .setPositiveButton("OK", null)
                            .show()
                    },
                )
            }
        }
    }

    private fun runAsyncRaw(activity: Activity, block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle("Something went wrong")
                            .setMessage(
                                redactSecrets(e.message ?: "Unknown error."),
                            )
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun editText(activity: Activity, hint: String): EditText =
        EditText(activity).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }

    private fun padded(activity: Activity, view: android.view.View): LinearLayout {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(view)
        }
    }

    private fun skippedNote(secretPaths: Int, skippedDirs: Set<String>): String {
        val parts = ArrayList<String>()
        if (secretPaths > 0) parts.add("$secretPaths secret file(s) excluded")
        if (skippedDirs.isNotEmpty()) {
            parts.add("skipped ${skippedDirs.sorted().joinToString(", ")}")
        }
        return if (parts.isEmpty()) "." else " (${parts.joinToString("; ")})."
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }
}

/** Human byte size for dialogs (also unit-tested via export results). */
internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(
        java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0),
    )
}
