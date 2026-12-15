package com.farid.websitebuilder.chat

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** Showable file-tool failure; the message goes back to the model verbatim. */
class ProjectFileException(message: String) : Exception(message)

data class ProjectFileInfo(
    /** Project-relative, `/`-separated. */
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
)

/** List result with explicit truncation signal (pass 5 L3). */
data class ProjectListResult(
    val entries: List<ProjectFileInfo>,
    val truncated: Boolean,
)

/** Search result with explicit truncation signal (pass 5 L3). */
data class ProjectSearchResult(
    val matches: List<SearchMatch>,
    val truncated: Boolean,
)

/** Size / line count / content hash of one project file. */
data class ProjectFileStats(
    val path: String,
    val sizeBytes: Long,
    val lineCount: Int,
    /** Full lowercase SHA-256 hex of the file bytes. */
    val sha256: String,
)

/**
 * Result of [ProjectFiles.append]: the file after the call plus
 * whether this exact chunk had already landed (idempotent retry —
 * nothing was appended twice). [created] distinguishes a call
 * that brought the file into existence — including an empty
 * first chunk creating an empty file, which is real progress,
 * not an already-applied duplicate — from one that appended
 * to (or no-oped on) a file that already existed.
 */
data class ProjectAppendResult(
    val info: ProjectFileInfo,
    val stats: ProjectFileStats,
    val appendedBytes: Int,
    val alreadyApplied: Boolean,
    val created: Boolean = false,
)

data class SearchMatch(
    val path: String,
    /** 1-based. */
    val line: Int,
    val text: String,
)

/**
 * One project's files inside the app sandbox
 * (`filesDir/projects/<projectId>/`), the only place the agent's file
 * tools may touch.
 *
 * Path-traversal guard: every incoming path is normalised and resolved
 * against the canonical root; absolute paths, `..` escapes, NUL bytes
 * and symlink escapes (canonical path outside the root) are refused
 * before any IO. The root itself can never be deleted or overwritten.
 *
 * Secret files (`.env*`, `*.key`/`*.pem` and friends, credentials
 * files/folders, SSH/cloud credential dirs — see [isSecretSegments])
 * are refused by [read] and hidden from [list]/[search], including
 * when reached through an innocently-named symlink inside the project:
 * a generated site may contain real keys, and file-tool results go
 * straight back to the model. They are likewise refused by [edit],
 * [delete] and [write] over an existing file, so the model can neither
 * destroy nor silently replace a secret it cannot read; only creating
 * a brand-new secret file (e.g. writing a first `.env`) is allowed.
 * `.git/` is blocked the same way (its config can embed credential
 * URLs, and hooks must never be planted), including new files in it.
 * Deleting a symlink unlinks the link itself, never its target.
 *
 * Caps keep a runaway model from filling the phone: writes ≤
 * [MAX_WRITE_BYTES], reads/search skip files over [MAX_READ_BYTES],
 * listings and searches are result-capped with an explicit truncation
 * note in the tool result text built by [AgentEngine].
 *
 * All operations are synchronised on a lock striped by canonical
 * root (process-wide): instances are created per call all over the
 * app, and a per-instance lock would let two of them interleave
 * writes to the same project. Pure `java.io` (plus a [Context]
 * factory) so it is JVM-unit-testable.
 */
class ProjectFiles(rootDir: File, createRoot: Boolean = true) {

    /** Canonical project root; created on first use unless read-only. */
    val root: File = rootDir.canonicalFile

    private val lock: Any = lockFor(root)

    init {
        // A symlinked root would silently operate on the TARGET
        // folder — for a per-chat project that is another chat's
        // files (pass 3 H5). Refuse; the workspace layer unlinks
        // a symlinked stem and recreates a real folder.
        if (Files.isSymbolicLink(rootDir.toPath())) {
            throw ProjectFileException(
                "Project root is a symlink; refusing to follow it: ${rootDir.path}",
            )
        }
        if (!root.exists() && createRoot) root.mkdirs()
        if (root.exists() && !root.isDirectory) {
            throw ProjectFileException("Project root is not a folder: ${root.path}")
        }
        if (!root.exists() && createRoot) {
            throw ProjectFileException("Project root is not a folder: ${root.path}")
        }
    }

    /**
     * Refuse a mutation when the root was deleted after this
     * instance was created: a retained reference must not recreate
     * a deleted chat's project folder and write into it (M9).
     */
    private fun requireLiveRoot() {
        if (!root.isDirectory) {
            throw ProjectFileException(
                "Project folder no longer exists (chat deleted?).",
            )
        }
    }

    // ------------------------------------------------------------- resolve

    /**
     * Normalised segments of a model-supplied path: NUL bytes, absolute
     * paths and `..` escapes are refused before any IO.
     */
    private fun segmentsOf(rawPath: String): List<String> {
        if (rawPath.contains('\u0000')) {
            throw ProjectFileException("Path contains a NUL byte.")
        }
        // Windows separators / drive letters never mean anything here;
        // normalise so "..\x" cannot sneak past as one odd filename.
        val cleaned = rawPath.trim().replace('\\', '/')
        if (cleaned.startsWith("/") || DRIVE_PATTERN.containsMatchIn(cleaned)) {
            throw ProjectFileException(
                "Absolute paths are not allowed; use a project-relative path: $rawPath",
            )
        }
        val segments = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw ProjectFileException("Path escapes the project folder: $rawPath")
        }
        return segments
    }

    /**
     * Resolve a model-supplied path to a file guaranteed inside [root].
     * [allowRoot] permits "." / "" (list/search the root); file-mutating
     * operations pass false.
     */
    fun resolve(rawPath: String, allowRoot: Boolean = false): File {
        val segments = segmentsOf(rawPath)
        if (segments.isEmpty()) {
            if (allowRoot) return root
            throw ProjectFileException("Path must name a file inside the project.")
        }
        // Canonicalising resolves symlinks in existing components, so a
        // symlinked folder pointing outside the sandbox is caught here.
        val target = File(root, segments.joinToString("/")).canonicalFile
        val rootPath = root.path
        if (target.path != rootPath && !target.path.startsWith(rootPath + File.separator)) {
            throw ProjectFileException("Path escapes the project folder: $rawPath")
        }
        return target
    }

    /** Project-relative `/`-separated path for display / tool results. */
    fun relative(file: File): String {
        val rel = file.canonicalFile.path.removePrefix(root.path)
            .trimStart(File.separatorChar)
        return if (rel.isEmpty()) "." else rel.replace(File.separatorChar, '/')
    }

    // ------------------------------------------------------- secret files

    /**
     * Refuse [read]/[list]/[search] on a secret file or folder. Both the
     * model-supplied [rawPath] and the canonical target are checked, so
     * neither a secret name pointing at an innocent file nor an innocent
     * symlink pointing at a secret file slips through. The message names
     * only what the model already asked for, never file contents.
     */
    private fun throwIfSecret(rawPath: String, file: File) {
        val rawSegments = rawPath.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        if (isSecretSegments(rawSegments) ||
            isSecretSegments(relative(file).split('/'))
        ) {
            throw ProjectFileException(
                "Access to secret files (.env, key and credentials files) " +
                    "is not allowed: $rawPath",
            )
        }
    }

    /**
     * Refuse any write inside `.git/` (raw or canonical/symlink-target
     * path), even for a brand-new file: `.git/config` can embed
     * credential URLs and a planted hook in `.git/hooks/` would run on the
     * next git command. Reads/edits/deletes there are already refused
     * via [throwIfSecret] (`.git` is a secret dir).
     */
    /**
     * Refuse a write whose path (or a parent component) is a symlink
     * pointing at a secret name — including a DANGLING link, whose
     * canonical path does not resolve to the target, so the
     * canonical checks alone would miss creating the secret file
     * through an innocent name.
     */
    private fun throwIfSymlinkToSecret(rawPath: String) {
        val segments = segmentsOf(rawPath)
        var lexical = root
        for (segment in segments) {
            lexical = File(lexical, segment)
            if (!Files.isSymbolicLink(lexical.toPath())) continue
            val target = runCatching {
                Files.readSymbolicLink(lexical.toPath()).toFile()
            }.getOrNull() ?: continue
            val targetFile = if (target.isAbsolute) {
                target
            } else {
                File(lexical.parentFile, target.path)
            }
            if (isSecretSegments(listOf(targetFile.name)) ||
                isSecretSegments(relative(targetFile).split('/'))
            ) {
                throw ProjectFileException(
                    "Access to secret files (.env, key and credentials " +
                        "files) is not allowed: $rawPath",
                )
            }
        }
    }

    /**
     * Refuse a write through any symlinked component. The
     * canonical target is what [write] renames over, so writing
     * `PLAN.md` when PLAN.md -> src/App.tsx silently destroyed
     * App.tsx with plan text (same for an innocent link to any
     * in-project file). ExtraBuildTools already refused this;
     * the base file tools did not. Delete the link first, then
     * write a real file.
     */
    private fun throwIfSymlinkComponent(rawPath: String) {
        var lexical = root
        for (segment in segmentsOf(rawPath)) {
            lexical = File(lexical, segment)
            if (Files.isSymbolicLink(lexical.toPath())) {
                throw ProjectFileException(
                    "Path goes through a symlink, which is not " +
                        "allowed for writing: $rawPath " +
                        "(delete the link first, then write).",
                )
            }
        }
    }

    private fun throwIfGitPath(rawPath: String, file: File) {
        val rawSegments = rawPath.trim().replace('\\', '/')
            .split('/').filter { it.isNotEmpty() && it != "." }
        fun hasGit(segments: List<String>): Boolean = segments.any {
            it.trim().lowercase().trimEnd('.', ' ') == ".git"
        }
        if (hasGit(rawSegments) || hasGit(relative(file).split('/'))) {
            throw ProjectFileException(
                "Access to secret files (.env, key and credentials files) " +
                    "is not allowed: $rawPath",
            )
        }
    }

    /** Env-style file at the project root: the one new-secret allowance. */
    private fun isAllowedNewEnvFile(rawPath: String): Boolean {
        val segments = segmentsOf(rawPath)
        if (segments.size != 1) return false
        val name = segments[0].trim().lowercase().trimEnd('.', ' ')
        return isEnvName(name) || name.endsWith(".env")
    }

    // ---------------------------------------------------------------- read

    /**
     * Read [path] as UTF-8 text, lines [offset]..[offset]+[limit]-1
     * (1-based). Returns the text plus a header line the model can use
     * to page further. Binary-looking content is refused, not mangled.
     */
    fun read(path: String, offset: Int = 1, limit: Int = DEFAULT_READ_LINES): String =
        synchronized(lock) {
            val file = resolve(path)
            // Before the exists check, so the refusal cannot be used as
            // an existence oracle for secret files.
            throwIfSecret(path, file)
            if (!file.exists()) throw ProjectFileException("No such file: $path")
            if (file.isDirectory) {
                throw ProjectFileException("$path is a folder; use list_files.")
            }
            if (file.length() > MAX_READ_BYTES) {
                throw ProjectFileException(
                    "$path is ${file.length()} bytes (limit $MAX_READ_BYTES); " +
                        "search_files can still find lines in smaller files only.",
                )
            }
            val bytes = readBytesCapped(file)
                ?: throw ProjectFileException(
                    "$path grew past the read limit ($MAX_READ_BYTES bytes).",
                )
            if (bytes.contains(0.toByte())) {
                throw ProjectFileException("$path looks binary; only text files can be read.")
            }
            val lines = decodeUtf8Strict(bytes, path).split('\n')
            val from = (offset - 1).coerceIn(0, lines.size)
            val to = (from + limit.coerceIn(1, MAX_READ_LINES)).coerceAtMost(lines.size)
            buildString {
                append("# ").append(relative(file))
                if (from >= lines.size) {
                    // Offset past EOF (pass 4 L5): never print an
                    // inverted range like "lines 101-100".
                    append(" (offset past end; ").append(lines.size)
                    append(" lines total)\n")
                } else {
                    append(" (lines ").append(from + 1).append('-').append(to)
                    append(" of ").append(lines.size).append(")\n")
                }
                for (i in from until to) {
                    append(i + 1).append('\t').append(lines[i]).append('\n')
                }
                if (to < lines.size) {
                    append("# … ").append(lines.size - to)
                        .append(" more lines; read again with offset=").append(to + 1)
                }
            }
        }

    /**
     * Read at most [MAX_READ_BYTES]+1 bytes (pass 5 L3 growth
     * race): length check then readBytes() could read unbounded
     * if the file grew between check and read. Null = too large.
     */
    private fun readBytesCapped(
        file: File,
        capBytes: Int = MAX_READ_BYTES,
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > capBytes) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    /** Strict UTF-8: refuse instead of mangling (pass 3 L5). */
    private fun decodeUtf8Strict(bytes: ByteArray, path: String): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw ProjectFileException(
                "$path is not valid UTF-8 text; refusing to read it.",
            )
        }

    // --------------------------------------------------------------- write

    /**
     * Create [path], or overwrite it atomically (temp file + rename in
     * place). Overwriting an existing secret file is refused (the model
     * must not replace what it cannot read); creating a brand-new one
     * is allowed. Writing anywhere inside `.git/` is always refused,
     * new file or not, so hooks/config can never be planted.
     */
    fun write(path: String, content: String): ProjectFileInfo =
        writeBytes(path, content.toByteArray(Charsets.UTF_8))

    /**
     * Binary twin of [write] (screenshots, zipball import): same
     * secret/symlink/quota/atomic-rename guards, same per-file cap.
     */
    fun writeBytes(path: String, bytes: ByteArray): ProjectFileInfo =
        synchronized(lock) {
        requireLiveRoot()
        if (bytes.size > MAX_WRITE_BYTES) {
            throw ProjectFileException(
                "Content is ${bytes.size} bytes (limit $MAX_WRITE_BYTES); split the file.",
            )
        }
        val file = resolve(path)
        throwIfGitPath(path, file)
        throwIfSymlinkToSecret(path)
        throwIfSymlinkComponent(path)
        // Existing secret: refused. Canonical target differing from
        // the supplied path means a symlink is involved — a dangling
        // link to a secret name must not create the secret target
        // through an innocent name, so check regardless of existence.
        // The ONLY brand-new secret allowed is an env-style file at
        // the project root (pass 4 M5): `.ssh/authorized_keys`,
        // `credentials/x`, `.aws/credentials` etc. are refused even
        // when new — planting credential material is what the fence
        // exists to prevent.
        if (file.exists() || relative(file) != segmentsOf(path).joinToString("/") ||
            !isAllowedNewEnvFile(path)
        ) {
            throwIfSecret(path, file)
        }
        if (file.isDirectory) throw ProjectFileException("$path is a folder.")
        val parent = file.parentFile
            ?: throw ProjectFileException("Cannot write at the project root itself: $path")
        if (!parent.exists() && !parent.mkdirs()) {
            throw ProjectFileException("Could not create folder ${relative(parent)}")
        }
        // Re-check after mkdirs: a parent created through a symlink race
        // must still land inside the root, and must not have turned the
        // target into an existing secret / `.git` file meanwhile.
        val checked = resolve(path)
        throwIfGitPath(path, checked)
        throwIfSymlinkToSecret(path)
        throwIfSymlinkComponent(path)
        if (checked.exists() ||
            relative(checked) != segmentsOf(path).joinToString("/") ||
            !isAllowedNewEnvFile(path)
        ) {
            throwIfSecret(path, checked)
        }
        // Identical rewrite short-circuit: the file already holds
        // exactly these bytes, so renaming a copy over it would
        // only churn mtime and read as progress when nothing
        // changed. All secret/symlink/.git guards above have
        // already run, so this never blesses a secret target.
        if (checked.isFile && checked.length() == bytes.size.toLong()) {
            val current = readBytesCapped(checked, MAX_WRITE_BYTES)
            if (current != null && current.contentEquals(bytes)) {
                return infoOf(checked)
            }
        }
        // Total-project quota (M9): unbounded 2 MB files must not
        // fill the phone. Replacing a file only pays the growth.
        val existingBytes = if (checked.isFile) checked.length() else 0L
        // Exclude the replaced file from the walk (pass 5 L3: the
        // early-exit total undercounted when replacing a huge file
        // in an already-over-quota project).
        if (totalBytesLocked(exclude = checked) + bytes.size >
            MAX_PROJECT_BYTES
        ) {
            throw ProjectFileException(
                "Project folder is full (limit $MAX_PROJECT_BYTES bytes); " +
                    "delete files before writing more.",
            )
        }
        val temp = createTempFileNoFollow(parent, ".${checked.name}.tmp-")
        val tmp = temp.file
        try {
            // fsync file + folder, same durability discipline as the
            // stores: rename alone can lose/tear on power loss (M9).
            temp.writeBytes(bytes)
            temp.close()
            if (!tmp.renameTo(checked)) {
                // Rename-over refused: move-replace, never truncate
                // the live file in place (a crash would tear it).
                Files.move(
                    tmp.toPath(), checked.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            fsyncDir(parent)
        } catch (e: IOException) {
            temp.close()
            tmp.delete()
            throw ProjectFileException("Write failed for $path: ${e.message}")
        }
        // Keep the quota cache warm for the next write (M10).
        TOTAL_CACHE[root.path]?.let { (total, at) ->
            TOTAL_CACHE[root.path] =
                (total - existingBytes + bytes.size) to at
        }
        infoOf(checked)
    }

    /**
     * SHA-256 hex of [path]'s current bytes, or null when the file
     * is missing, a folder, secret-shaped, or larger than a write
     * could have produced. Never an existence/content oracle for
     * secret files: those read as null exactly like a missing file,
     * and the caller's write then hits the normal secret refusal.
     * The loop guard compares this against a write_file payload
     * hash: equal means the write is a no-op, different means the
     * write is real disk progress (an A-B-A revert included).
     */
    fun contentHash(path: String): String? = synchronized(lock) {
        val file = runCatching { resolve(path) }.getOrNull()
            ?: return null
        val rawSegments = runCatching { segmentsOf(path) }.getOrNull()
            ?: return null
        if (isSecretSegments(rawSegments) ||
            isSecretSegments(relative(file).split('/'))
        ) {
            return null
        }
        if (!file.isFile || file.length() > MAX_WRITE_BYTES) {
            return null
        }
        runCatching {
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_WRITE_BYTES) return null
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    /**
     * Size, line count and SHA-256 of [path], or null when it is
     * missing / a folder / secret-shaped / larger than a write
     * could have produced (capped like [contentHash], so a huge
     * planted file is never hashed whole for a tool result).
     * Tool results carry these so the model can see exactly what
     * landed (and chain the next append chunk's expected_bytes)
     * without re-reading the file.
     */
    fun stats(path: String): ProjectFileStats? = synchronized(lock) {
        val file = runCatching { resolve(path) }.getOrNull()
            ?: return null
        val rawSegments = runCatching { segmentsOf(path) }.getOrNull()
            ?: return null
        if (isSecretSegments(rawSegments) ||
            isSecretSegments(relative(file).split('/'))
        ) {
            return null
        }
        if (!file.isFile || file.length() > MAX_WRITE_BYTES) {
            return null
        }
        runCatching {
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
            var size = 0L
            var newlines = 0L
            var lastByte = -1
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    size += read
                    if (size > MAX_WRITE_BYTES) return null
                    digest.update(buffer, 0, read)
                    for (i in 0 until read) {
                        if (buffer[i] == '\n'.code.toByte()) newlines++
                    }
                    if (read > 0) lastByte = buffer[read - 1].toInt()
                }
            }
            ProjectFileStats(
                path = relative(file),
                sizeBytes = size,
                lineCount = lineCountOf(size, newlines, lastByte),
                sha256 = digest.digest()
                    .joinToString("") { "%02x".format(it) },
            )
        }.getOrNull()
    }

    /**
     * Append one chunk to [path] (creating it when absent and
     * [expectedBytes] is 0), for building a large file in pieces
     * instead of one giant write_file the model then rewrites
     * whole. [expectedBytes] is a precondition: the file's current
     * size must equal it, so chunks land strictly in order and a
     * lost/duplicated round is caught instead of corrupting the
     * file. The one exception is an exact duplicate of the last
     * chunk (current size == expected + chunk size and the tail
     * matches): that is an idempotent retry of a chunk that
     * already landed, reported as already-applied with nothing
     * appended twice. The result is written atomically through
     * [write] (temp file + rename), so every secret / symlink /
     * .git / quota guard of a normal write applies; secret files
     * are refused outright here (appending to one, or creating
     * one in chunks, is never legitimate — a first `.env` goes
     * through write_file). The whole file stays within
     * [MAX_WRITE_BYTES]: past that, split into components/files.
     */
    fun append(
        path: String,
        content: String,
        expectedBytes: Long,
    ): ProjectAppendResult = synchronized(lock) {
        requireLiveRoot()
        if (expectedBytes < 0L) {
            throw ProjectFileException(
                "expected_bytes must be 0 or more, got $expectedBytes.",
            )
        }
        val chunkBytes = content.toByteArray(Charsets.UTF_8)
        if (chunkBytes.size > MAX_WRITE_BYTES) {
            throw ProjectFileException(
                "Chunk is ${chunkBytes.size} bytes " +
                    "(limit $MAX_WRITE_BYTES); send smaller chunks " +
                    "(about 12,000 chars per append_file call).",
            )
        }
        val file = resolve(path)
        throwIfGitPath(path, file)
        throwIfSymlinkToSecret(path)
        throwIfSymlinkComponent(path)
        // Before the exists check (no existence oracle), and with
        // no new-secret allowance: see the doc above.
        throwIfSecret(path, file)
        if (file.isDirectory) throw ProjectFileException("$path is a folder.")
        val currentBytes = if (file.isFile) file.length() else 0L
        if (currentBytes > MAX_WRITE_BYTES) {
            throw ProjectFileException(
                "$path is already $currentBytes bytes " +
                    "(limit $MAX_WRITE_BYTES); split it into " +
                    "smaller files/components instead of appending.",
            )
        }
        val existing = if (file.isFile) {
            readBytesCapped(file, MAX_WRITE_BYTES)
                ?: throw ProjectFileException(
                    "$path grew past the append limit " +
                        "($MAX_WRITE_BYTES bytes).",
                )
        } else {
            ByteArray(0)
        }
        // Idempotent duplicate chunk: this exact chunk is already
        // the file's tail at exactly the expected offset.
        if (chunkBytes.isNotEmpty() &&
            currentBytes == expectedBytes + chunkBytes.size &&
            existing.copyOfRange(
                expectedBytes.toInt(), existing.size,
            ).contentEquals(chunkBytes)
        ) {
            val stats = statsOfBytes(relative(file), existing)
            return ProjectAppendResult(
                info = infoOf(file),
                stats = stats,
                appendedBytes = 0,
                alreadyApplied = true,
            )
        }
        if (currentBytes != expectedBytes) {
            throw ProjectFileException(
                "append_file expected_bytes mismatch for $path: " +
                    "the file is currently $currentBytes bytes, " +
                    "but expected_bytes was $expectedBytes, so " +
                    "nothing was appended. Chunks must land in " +
                    "order: if your last chunk already landed, do " +
                    "not resend it; send the NEXT chunk with " +
                    "expected_bytes=$currentBytes. If unsure what " +
                    "is in the file, read_file it first.",
            )
        }
        if (currentBytes + chunkBytes.size > MAX_WRITE_BYTES) {
            throw ProjectFileException(
                "Appending ${chunkBytes.size} bytes would make " +
                    "$path ${currentBytes + chunkBytes.size} bytes " +
                    "(limit $MAX_WRITE_BYTES); split the rest " +
                    "into another file/component.",
            )
        }
        if (chunkBytes.isEmpty()) {
            // Empty chunk at the right offset on an EXISTING
            // file: a no-op success so a model that sends a
            // final empty chunk is not punished; it reports the
            // current stats as already-applied. On an ABSENT
            // file the same call CREATES the empty file: that
            // is progress (a coder slice's empty-only assigned
            // file must merge), never a duplicate — distinguish
            // it via created + alreadyApplied=false.
            val existed = file.isFile
            val info = if (existed) {
                infoOf(file)
            } else {
                write(path, "")
            }
            return ProjectAppendResult(
                info = info,
                stats = statsOfBytes(relative(file), existing),
                appendedBytes = 0,
                alreadyApplied = existed,
                created = !existed,
            )
        }
        val existed = file.isFile
        val existingText = decodeUtf8Strict(existing, path)
        val info = write(path, existingText + content)
        ProjectAppendResult(
            info = info,
            stats = statsOfBytes(
                info.path, existing + chunkBytes,
            ),
            appendedBytes = chunkBytes.size,
            alreadyApplied = false,
            created = !existed,
        )
    }

    private fun statsOfBytes(
        path: String,
        bytes: ByteArray,
    ): ProjectFileStats {
        val digest = java.security.MessageDigest
            .getInstance("SHA-256").digest(bytes)
        var newlines = 0L
        for (byte in bytes) {
            if (byte == '\n'.code.toByte()) newlines++
        }
        return ProjectFileStats(
            path = path,
            sizeBytes = bytes.size.toLong(),
            lineCount = lineCountOf(
                bytes.size.toLong(), newlines,
                if (bytes.isEmpty()) -1 else bytes.last().toInt(),
            ),
            sha256 = digest.joinToString("") { "%02x".format(it) },
        )
    }

    private fun lineCountOf(
        sizeBytes: Long,
        newlines: Long,
        lastByte: Int,
    ): Int = when {
        sizeBytes == 0L -> 0
        lastByte == '\n'.code -> newlines.toInt()
        else -> (newlines + 1).toInt()
    }

    /**
     * Replace exact [oldText] with [newText]. Refuses a missing snippet
     * and (unless [replaceAll]) an ambiguous one, so an edit never
     * silently lands in the wrong place.
     */
    fun edit(
        path: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean = false,
    ): ProjectFileInfo = synchronized(lock) {
        requireLiveRoot()
        if (oldText.isEmpty()) throw ProjectFileException("old_text must not be empty.")
        val file = resolve(path)
        // Before the exists check (no existence oracle), and before
        // reading the contents to search for oldText: editing a secret
        // would both leak it via match/no-match and let the model
        // rewrite what it cannot read. Covers `.git/` too.
        throwIfSecret(path, file)
        if (!file.isFile) throw ProjectFileException("No such file: $path")
        if (file.length() > MAX_READ_BYTES) {
            throw ProjectFileException("$path is too large to edit (${file.length()} bytes).")
        }
        // Size failure must not be masked as a UTF-8 failure
        // (it was: the throw sat inside the decode try).
        val bytes = readBytesCapped(file)
            ?: throw ProjectFileException("$path is too large to edit.")
        val original = decodeUtf8Strict(bytes, path)
        // CRLF file + LF old_text (what read_file shows and the
        // model copies back) never matched, so every edit of an
        // imported/Windows-authored file failed "not found".
        // Retry with the snippet converted to the file's line
        // endings, preserving CRLF in the result.
        var effectiveOld = oldText
        var effectiveNew = newText
        if (oldText !in original && "\r\n" in original &&
            '\n' in oldText && "\r\n" !in oldText
        ) {
            effectiveOld = oldText.replace("\n", "\r\n")
            effectiveNew = newText.replace("\r\n", "\n")
                .replace("\n", "\r\n")
        }
        val occurrences = countOccurrences(original, effectiveOld)
        if (occurrences == 0) {
            throw ProjectFileException(
                "old_text not found in $path; read the file and copy the exact text.",
            )
        }
        if (occurrences > 1 && !replaceAll) {
            throw ProjectFileException(
                "old_text occurs $occurrences times in $path; add surrounding " +
                    "context to make it unique, or set replace_all=true.",
            )
        }
        val updated = if (replaceAll) {
            original.replace(effectiveOld, effectiveNew)
        } else {
            original.replaceFirst(effectiveOld, effectiveNew)
        }
        // write() re-enters the same lock (synchronized is reentrant).
        write(path, updated)
    }

    // ---------------------------------------------------------------- list

    fun list(
        path: String = ".",
        recursive: Boolean = true,
        maxEntries: Int = MAX_LIST_ENTRIES,
    ): List<ProjectFileInfo> = listWithTruncation(path, recursive, maxEntries).entries

    /** [list] with an explicit truncated flag (pass 5 L3). */
    fun listWithTruncation(
        path: String = ".",
        recursive: Boolean = true,
        maxEntries: Int = MAX_LIST_ENTRIES,
    ): ProjectListResult = synchronized(lock) {
        val start = resolve(path, allowRoot = true)
        throwIfSecret(path, start)
        if (!start.exists()) throw ProjectFileException("No such folder: $path")
        if (start.isFile) {
            return ProjectListResult(listOf(infoOf(start)), truncated = false)
        }
        var truncated = false
        val out = ArrayList<ProjectFileInfo>()
        val stack = ArrayDeque<File>()
        val visitedDirs = HashSet<String>()
        var childrenScanned = 0
        stack.addLast(start)
        // Streaming directory reads with the cap applied DURING
        // iteration (pass 4 M6): one folder with 100k entries is
        // never fully materialised/canonicalised before a cap
        // bites. Canonicalisation is paid only for symlinks and
        // for entries actually listed/descended into.
        while (stack.isNotEmpty() && out.size < maxEntries &&
            visitedDirs.size < MAX_LIST_DIRS &&
            childrenScanned < MAX_LIST_CHILDREN
        ) {
            val dir = stack.removeLast()
            if (!visitedDirs.add(dir.canonicalFile.path)) continue
            val children = ArrayList<File>()
            runCatching {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        if (++childrenScanned > MAX_LIST_CHILDREN) break
                        val child = path.toFile()
                        if (isSecretSegments(listOf(child.name))) continue
                        if (child.name == ChatWorkspaceStore.PROJECT_MARKER_FILE) {
                            continue
                        }
                        // Lexical relative path (no canonicalise):
                        // dir is already inside the root.
                        val rel = child.path.removePrefix(root.path)
                            .trimStart(File.separatorChar)
                            .replace(File.separatorChar, '/')
                        if (isSecretSegments(rel.split('/'))) continue
                        if (Files.isSymbolicLink(child.toPath())) {
                            val canonical = child.canonicalFile
                            if (canonical.path != root.path &&
                                !canonical.path.startsWith(
                                    root.path + File.separator,
                                )
                            ) {
                                continue
                            }
                            if (isSecretSegments(
                                    relative(child).split('/'),
                                )
                            ) {
                                continue
                            }
                        }
                        children.add(child)
                        if (children.size >=
                            maxEntries + MAX_LIST_DIRS
                        ) {
                            truncated = true
                            break
                        }
                    }
                }
            }
            children.sortBy { it.name.lowercase() }
            for (child in children.asReversed()) {
                if (child.name in SKIPPED_DIRS && child.isDirectory) continue
                if (child.isDirectory && recursive &&
                    !Files.isSymbolicLink(child.toPath())
                ) {
                    stack.addLast(child)
                }
            }
            for (child in children) {
                if (child.name in SKIPPED_DIRS && child.isDirectory) continue
                if (out.size >= maxEntries) {
                    truncated = true
                    break
                }
                out.add(infoOf(child))
            }
        }
        // Exactly-at-cap with nothing left is complete, not
        // truncated (childrenScanned only exceeds the cap when
        // a further child was actually seen and dropped).
        if (stack.isNotEmpty() ||
            childrenScanned > MAX_LIST_CHILDREN
        ) {
            truncated = true
        }
        ProjectListResult(out.sortedBy { it.path }, truncated)
    }

    // -------------------------------------------------------------- search

    fun search(
        query: String,
        path: String = ".",
        isRegex: Boolean = false,
        maxResults: Int = DEFAULT_SEARCH_RESULTS,
    ): List<SearchMatch> =
        searchWithTruncation(query, path, isRegex, maxResults).matches

    /** [search] with an explicit truncated flag (pass 5 L3). */
    fun searchWithTruncation(
        query: String,
        path: String = ".",
        isRegex: Boolean = false,
        maxResults: Int = DEFAULT_SEARCH_RESULTS,
    ): ProjectSearchResult = synchronized(lock) {
        if (query.isBlank()) throw ProjectFileException("query must not be empty.")
        if (isRegex && query.length > MAX_REGEX_CHARS) {
            throw ProjectFileException(
                "Regex is too long (limit $MAX_REGEX_CHARS characters).",
            )
        }
        val pattern = if (isRegex) {
            try {
                Regex(query)
            } catch (e: Exception) {
                throw ProjectFileException("Invalid regex: ${e.message}")
            }
        } else {
            null
        }
        // Hard deadline for the whole search (pass 3 H9): a crafted
        // regex (catastrophic backtracking) is interrupted via the
        // deadline-checking CharSequence below instead of hanging
        // the turn and every project sharing this lock stripe.
        val deadlineNs = System.nanoTime() + SEARCH_DEADLINE_MS * 1_000_000L
        val start = resolve(path, allowRoot = true)
        throwIfSecret(path, start)
        if (!start.exists()) throw ProjectFileException("No such folder: $path")
        val cap = maxResults.coerceIn(1, MAX_SEARCH_RESULTS)
        val matches = ArrayList<SearchMatch>()
        var filesScanned = 0
        // Manual stack walk: symlinked folders are never descended
        // into and each canonical folder is entered once, so a
        // symlink cycle (a/link -> ..) terminates instead of hanging
        // the turn. Every file candidate counts toward the scan cap
        // BEFORE secret/containment filtering, so a tree of outside
        // or secret files cannot keep the walk alive forever either.
        val candidates = ArrayList<File>()
        var walkTruncated = false
        if (start.isFile) {
            candidates.add(start)
        } else {
            val visitedDirs = HashSet<String>()
            val stack = ArrayDeque<File>()
            stack.addLast(start)
            var walked = 0
            while (stack.isNotEmpty() && candidates.size < MAX_SEARCH_FILES &&
                visitedDirs.size < MAX_SEARCH_FILES
            ) {
                // Deadline applies to the walk too (pass 4 M6), not
                // only to per-file regex matching.
                if (System.nanoTime() > deadlineNs) {
                    throw ProjectFileException(
                        "Search timed out; narrow the path or simplify the query.",
                    )
                }
                val dir = stack.removeLast()
                if (!visitedDirs.add(dir.canonicalFile.path)) continue
                val children = ArrayList<File>()
                var walkTimedOut = false
                runCatching {
                    Files.newDirectoryStream(dir.toPath()).use { stream ->
                        for (path in stream) {
                            if (++walked % 512 == 0 &&
                                System.nanoTime() > deadlineNs
                            ) {
                                walkTimedOut = true
                                break
                            }
                            children.add(path.toFile())
                            if (children.size >= MAX_SEARCH_FILES * 2) {
                                walkTruncated = true
                                break
                            }
                        }
                    }
                }
                if (walkTimedOut) {
                    throw ProjectFileException(
                        "Search timed out; narrow the path or simplify the query.",
                    )
                }
                children.sortBy { it.name.lowercase() }
                for (child in children.asReversed()) {
                    if (child.isDirectory &&
                        !Files.isSymbolicLink(child.toPath()) &&
                        child.name !in SKIPPED_DIRS &&
                        !isSecretSegments(listOf(child.name)) &&
                        child.name != ChatWorkspaceStore.PROJECT_MARKER_FILE
                    ) {
                        val rel = child.path.removePrefix(root.path)
                            .trimStart(File.separatorChar)
                            .replace(File.separatorChar, '/')
                        if (!isSecretSegments(rel.split('/'))) {
                            stack.addLast(child)
                        }
                    }
                }
                for ((childIndex, child) in children.withIndex()) {
                    if (child.isFile &&
                        child.name != ChatWorkspaceStore.PROJECT_MARKER_FILE
                    ) {
                        candidates.add(child)
                    }
                    if (candidates.size >= MAX_SEARCH_FILES) {
                        if (childIndex < children.lastIndex) {
                            walkTruncated = true
                        }
                        break
                    }
                }
            }
            if (stack.isNotEmpty()) walkTruncated = true
        }
        // Exact-cap honesty: reaching the cap does not by itself
        // mean truncation (the remaining lines/files may hold no
        // further match — e.g. only the empty line after a final
        // newline). Keep scanning, without collecting, until one
        // more match proves truncation or everything is scanned.
        // Bounded by the same file cap and deadline as collecting.
        var moreMatchesExist = false
        for (file in candidates) {
            if (moreMatchesExist || filesScanned >= MAX_SEARCH_FILES) break
            filesScanned++
            // Never scan secret files, whether named as such or reached
            // through an innocently-named symlink (canonical check).
            if (isSecretSegments(listOf(file.name)) ||
                isSecretSegments(relative(file).split('/'))
            ) {
                continue
            }
            if (file.length() > MAX_READ_BYTES) continue
            // A symlinked file could point outside; never read through it.
            val canonical = file.canonicalFile
            if (!canonical.path.startsWith(root.path + File.separator)) continue
            val bytes = try {
                readBytesCapped(file) ?: continue
            } catch (e: IOException) {
                continue
            }
            if (bytes.contains(0.toByte())) continue
            if (System.nanoTime() > deadlineNs) {
                throw ProjectFileException(
                    "Search timed out; narrow the path or simplify the query.",
                )
            }
            // Non-UTF-8 files are skipped, never lossily mangled (L5).
            val text = runCatching { decodeUtf8Strict(bytes, relative(file)) }
                .getOrNull() ?: continue
            if (System.nanoTime() > deadlineNs) {
                throw ProjectFileException(
                    "Search timed out; narrow the path or simplify the query.",
                )
            }
            val lines = text.split('\n')
            for ((index, rawLine) in lines.withIndex()) {
                if (index % 1024 == 0 && System.nanoTime() > deadlineNs) {
                    throw ProjectFileException(
                        "Search timed out; narrow the path or simplify the query.",
                    )
                }
                val line = rawLine.take(MAX_SEARCH_LINE_CHARS)
                val hit = if (pattern != null) {
                    try {
                        pattern.containsMatchIn(
                            DeadlineCharSequence(line, deadlineNs),
                        )
                    } catch (e: SearchTimeoutException) {
                        throw ProjectFileException(
                            "Search timed out; simplify the regex.",
                        )
                    }
                } else {
                    line.contains(query, ignoreCase = true)
                }
                if (hit) {
                    if (matches.size >= cap) {
                        moreMatchesExist = true
                        break
                    }
                    matches.add(
                        SearchMatch(
                            path = relative(file),
                            line = index + 1,
                            text = line.trim().take(MAX_MATCH_LINE_CHARS),
                        ),
                    )
                }
            }
        }
        // Exactly-at-cap with everything scanned is complete,
        // not truncated: only a proven further match, unscanned
        // candidates (file cap), or an unfinished walk count.
        ProjectSearchResult(
            matches,
            truncated = walkTruncated ||
                filesScanned < candidates.size ||
                moreMatchesExist,
        )
    }

    // -------------------------------------------------------------- delete

    /**
     * Delete a file, or a folder when [recursive]. Root is refused.
     * Secret files/folders (incl. `.git/`) are refused, as is a
     * recursive delete whose tree contains one — deleting the parent
     * must not be a way around the ban. A symlink is unlinked itself;
     * its target is never deleted, even with [recursive] and even when
     * the target lies outside the project (unlinking touches nothing
     * at the target), so this works on the lexical path rather than
     * [resolve]'s canonical one — but the parent folder must still
     * canonically lie inside the root.
     */
    fun delete(path: String, recursive: Boolean = false): String = synchronized(lock) {
        requireLiveRoot()
        val segments = segmentsOf(path)
        if (segments.isEmpty()) {
            throw ProjectFileException("Refusing to delete the project root.")
        }
        val file = File(root, segments.joinToString("/"))
        val parent = file.parentFile?.canonicalFile
            ?: throw ProjectFileException("Refusing to delete the project root.")
        if (parent.path != root.path &&
            !parent.path.startsWith(root.path + File.separator)
        ) {
            throw ProjectFileException("Path escapes the project folder: $path")
        }
        // Before the exists check (no existence oracle). The canonical
        // target is checked too, so an innocent symlink to `.env`
        // cannot be used to delete (or probe) the secret.
        throwIfSecret(path, file)
        // NOFOLLOW: a dangling symlink still exists as a link to unlink.
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw ProjectFileException("No such path: $path")
        }
        val rel = segments.joinToString("/")
        val ok = when {
            Files.isSymbolicLink(file.toPath()) -> file.delete()
            file.isDirectory -> {
                if (!recursive) {
                    throw ProjectFileException(
                        "$path is a folder; pass recursive=true to delete it and its contents.",
                    )
                }
                if (treeContainsSecret(file)) {
                    throw ProjectFileException(
                        "Access to secret files (.env, key and credentials files) " +
                            "is not allowed: $path",
                    )
                }
                deleteTreeNoFollow(file)
            }
            else -> file.delete()
        }
        if (!ok) throw ProjectFileException("Delete failed for $path")
        TOTAL_CACHE.remove(root.path)
        rel
    }

    /**
     * True when the tree under [dir] contains a secret file/folder
     * (by name, or a symlink whose canonical target is one). Symlinks
     * are never descended into. Fails closed: an unreadable folder
     * counts as containing one.
     */
    private fun treeContainsSecret(dir: File): Boolean {
        // Iterative (pass 3 H9): a very deep tree must not overflow
        // the stack; past the node cap fail closed.
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        var visited = 0
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = ArrayList<File>()
            val readOk = runCatching {
                Files.newDirectoryStream(current.toPath()).use { stream ->
                    for (path in stream) {
                        children.add(path.toFile())
                        if (children.size > MAX_TREE_NODES) break
                    }
                }
            }.isSuccess
            if (!readOk) return true
            for (child in children) {
                if (++visited > MAX_TREE_NODES) return true
                if (isSecretSegments(listOf(child.name)) ||
                    isSecretSegments(relative(child).split('/'))
                ) {
                    return true
                }
                if (child.isDirectory &&
                    !Files.isSymbolicLink(child.toPath())
                ) {
                    stack.addLast(child)
                }
            }
        }
        return false
    }

    /**
     * Recursive delete that never follows symlinks: a symlinked folder
     * inside the project is unlinked itself, its target's contents are
     * never touched (File.deleteRecursively follows them — audit A5).
     */
    private fun deleteTreeNoFollow(file: File): Boolean {
        // Iterative post-order (H9): deep trees cannot overflow.
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            return file.delete()
        }
        var ok = true
        val stack = ArrayDeque<Pair<File, Boolean>>()
        stack.addLast(file to false)
        while (stack.isNotEmpty()) {
            val (current, expanded) = stack.removeLast()
            if (Files.isSymbolicLink(current.toPath()) ||
                !current.isDirectory
            ) {
                if (!current.delete()) ok = false
                continue
            }
            if (!expanded) {
                stack.addLast(current to true)
                current.listFiles()?.forEach { stack.addLast(it to false) }
            } else if (!current.delete()) {
                ok = false
            }
        }
        return ok
    }

    /** False for secret paths too: existence itself must not leak. */
    fun exists(path: String): Boolean = synchronized(lock) {
        val file = runCatching { resolve(path, allowRoot = true) }.getOrNull()
            ?: return false
        val rawSegments = runCatching { segmentsOf(path) }.getOrNull()
            ?: return false
        if (isSecretSegments(rawSegments) ||
            isSecretSegments(relative(file).split('/'))
        ) {
            false
        } else {
            file.exists()
        }
    }

    /** Null for secret paths too: size/mtime must not leak. */
    fun info(path: String): ProjectFileInfo? = synchronized(lock) {
        val file = runCatching { resolve(path, allowRoot = true) }.getOrNull()
            ?: return null
        val rawSegments = runCatching { segmentsOf(path) }.getOrNull()
            ?: return null
        if (isSecretSegments(rawSegments) ||
            isSecretSegments(relative(file).split('/'))
        ) {
            return null
        }
        if (!file.exists()) null else infoOf(file)
    }

    /**
     * Total bytes under the project, skipped dirs INCLUDED
     * (pass 4 M5: `dist/`/`node_modules/` must not bypass the
     * quota). Past the node cap this fails closed by throwing
     * instead of returning a partial total that reads as room left.
     * Returns early once over [MAX_PROJECT_BYTES].
     */
    fun totalBytes(): Long = synchronized(lock) { totalBytesLocked() }

    private fun totalBytesLocked(exclude: File? = null): Long {
        if (!root.isDirectory) return 0L
        // Short-lived quota cache (pass 5 M10): sequential agent
        // writes otherwise walk the whole tree every time. Writes
        // through ProjectFiles update it; deletes invalidate it;
        // it expires quickly so external changes are re-counted.
        val cached = TOTAL_CACHE[root.path]
        if (cached != null &&
            System.currentTimeMillis() - cached.second < TOTAL_CACHE_MS &&
            cached.first <= MAX_PROJECT_BYTES
        ) {
            val excluded = if (exclude != null && exclude.isFile) {
                exclude.length()
            } else {
                0L
            }
            return cached.first - excluded
        }
        var total = 0L
        var visited = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            runCatching {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        if (++visited > MAX_TREE_NODES) {
                            throw ProjectFileException(
                                "Project folder has too many files; " +
                                    "delete files before writing more.",
                            )
                        }
                        val child = path.toFile()
                        if (Files.isSymbolicLink(child.toPath())) continue
                        if (child.isDirectory) {
                            stack.addLast(child)
                        } else if (child.isFile) {
                            if (exclude == null ||
                                child.canonicalFile.path !=
                                exclude.canonicalFile.path
                            ) {
                                total += child.length()
                            }
                            if (total > MAX_PROJECT_BYTES) return total
                        }
                    }
                }
            }.getOrElse { e ->
                if (e is ProjectFileException) throw e
            }
        }
        if (exclude == null) {
            TOTAL_CACHE[root.path] =
                total to System.currentTimeMillis()
        } else {
            val excluded = if (exclude.isFile) exclude.length() else 0L
            TOTAL_CACHE[root.path] =
                (total + excluded) to System.currentTimeMillis()
        }
        return total
    }

    private fun fsyncDir(dir: File) {
        runCatching {
            java.nio.channels.FileChannel.open(
                dir.toPath(), java.nio.file.StandardOpenOption.READ,
            ).use { it.force(true) }
        }
    }

    private fun infoOf(file: File): ProjectFileInfo = ProjectFileInfo(
        path = relative(file),
        isDirectory = file.isDirectory,
        sizeBytes = if (file.isFile) file.length() else 0L,
        modifiedAtMs = file.lastModified(),
    )

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    companion object {
        /** Striped process-wide locks, keyed by canonical root path. */
        private val LOCKS: Array<Any> = Array(64) { Any() }

        /** root path -> (total bytes, cached at ms); see M10. */
        private val TOTAL_CACHE =
            java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
        private const val TOTAL_CACHE_MS = 5_000L

        private fun lockFor(root: File): Any =
            LOCKS[(root.path.hashCode() and Int.MAX_VALUE) % LOCKS.size]

        const val MAX_WRITE_BYTES = 2 * 1024 * 1024
        const val MAX_READ_BYTES = 512 * 1024
        const val DEFAULT_READ_LINES = 400
        const val MAX_READ_LINES = 2_000
        const val MAX_LIST_ENTRIES = 500
        const val DEFAULT_SEARCH_RESULTS = 50
        const val MAX_SEARCH_RESULTS = 200
        const val MAX_SEARCH_FILES = 1_000
        const val MAX_MATCH_LINE_CHARS = 240
        const val MAX_PROJECT_BYTES = 200L * 1024 * 1024
        const val MAX_REGEX_CHARS = 200
        const val MAX_SEARCH_LINE_CHARS = 10_000
        const val SEARCH_DEADLINE_MS = 2_000L
        const val MAX_LIST_DIRS = 2_000
        const val MAX_LIST_CHILDREN = 20_000
        const val MAX_TREE_NODES = 100_000

        /**
         * Never listed/searched/exported/snapshotted: build output,
         * VCS internals, and browser screenshots (a signed-in page
         * capture must not ride along in a ZIP, deploy, version
         * snapshot or GitHub push manifest).
         */
        val SKIPPED_DIRS: Set<String> = setOf(
            ".git", "node_modules", "dist", ".gradle",
            ".browser-screenshots",
        )

        /**
         * Folders whose whole contents are credential material.
         * `.git` is here too: `.git/config` can embed credential URLs,
         * so no file-tool operation may read or modify anything in it.
         */
        private val SECRET_DIRS: Set<String> = setOf(
            ".ssh", ".aws", ".gnupg", ".azure", ".kube", ".docker",
            "credentials", ".credentials", "secrets",
            ".git", ".terraform", "terraform.tfstate.d",
        )

        /** Exact file names that hold secrets whatever their content. */
        private val SECRET_BASENAMES: Set<String> = setOf(
            "credentials", ".credentials", ".netrc", ".npmrc", ".pypirc",
            ".git-credentials", ".dockercfg", "auth.json",
            // Yarn config can carry an npm auth token.
            ".yarnrc", ".yarnrc.yml", ".yarnrc.yaml",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
            "id_ecdsa_sk", "id_ed25519_sk", "private_key", "private-key",
            // Firebase/Google client config carries a real API key;
            // wp-config.php holds DB credentials; the rest are
            // well-known credential dotfiles.
            "google-services.json", "googleservice-info.plist",
            "wp-config.php", ".pgpass", ".my.cnf", ".flaskenv",
            "access_key.json", "access-key.json",
        )

        /**
         * Private-key / keystore / env-file extensions (public certs
         * stay readable). `.env` here also catches `prod.env`, not
         * just the `.env` dotfile.
         */
        private val SECRET_EXTENSIONS: List<String> = listOf(
            ".env", ".key", ".pem", ".p12", ".pfx", ".keystore", ".jks",
            ".ppk", ".keytab", ".kdbx", ".p8", ".credentials", ".secret",
            // `*.properties` routinely holds passwords/API keys
            // (application.properties, gradle.properties, local.properties);
            // Terraform vars/state embed plaintext secrets and outputs.
            ".properties", ".tfvars", ".tfstate",
        )

        /**
         * Name stems that mark a data file as a secret store:
         * `token.json`, `my-password.txt`, `auth.yaml`,
         * `access-token.json`, `api-key.toml`, … (data/no extension
         * only, so `Token.tsx` / `author.json` stay readable).
         */
        private val SECRET_STEMS: List<String> = listOf(
            "credentials", "credential", "secrets", "secret",
            "token", "tokens", "password", "passwords", "passwd",
            "auth", "apikey", "api-key", "api_key", "tfstate",
            "access-key", "access_key", "accesskey",
        )

        /** Extensions for which a `credentials*` name is a secret store. */
        private val SECRET_DATA_EXTENSIONS: Set<String> = setOf(
            "json", "json5", "yaml", "yml", "toml", "ini", "cfg", "conf",
            "config", "properties", "txt", "csv", "xml", "env", "plist",
        )

        private val BACKUP_SUFFIXES: List<String> = listOf(
            ".bak", ".backup", ".old", ".orig", ".save", "~",
        )

        private val DRIVE_PATTERN = Regex("^[A-Za-z]:")

        /**
         * True when a project-relative path names a secret file or passes
         * through a secret folder. Matching is case-insensitive (`.ENV`,
         * `PRIVATE.KEY`, `Credentials.JSON` are all refused) and ignores
         * trailing dots/spaces in a segment. `.env.example` and friends are
         * refused too: templates in real projects routinely contain copied
         * live values, so this fails closed.
         */
        private fun isSecretSegments(segments: List<String>): Boolean {
            val cleaned = segments
                .map { it.trim().lowercase().trimEnd('.', ' ') }
                .filter { it.isNotEmpty() && it != "." }
            if (cleaned.isEmpty()) return false
            // Any secret folder on the way down taints everything under it.
            if (cleaned.dropLast(1).any { it in SECRET_DIRS || isEnvName(it) }) {
                return true
            }
            var name = cleaned.last()
            // A backup copy is just as secret as the original
            // (`private.key.bak`, `.env~`, `credentials.json.old`).
            var stripped = true
            while (stripped) {
                stripped = false
                for (suffix in BACKUP_SUFFIXES) {
                    if (name.length > suffix.length && name.endsWith(suffix)) {
                        name = name.removeSuffix(suffix).trimEnd('.', ' ')
                        stripped = true
                    }
                }
            }
            if (name in SECRET_DIRS || name in SECRET_BASENAMES || isEnvName(name)) {
                return true
            }
            // The workspace ownership marker is private state, not
            // project content: never listed/read/edited/deleted.
            if (name == ChatWorkspaceStore.PROJECT_MARKER_FILE) return true
            if (SECRET_EXTENSIONS.any { name.endsWith(it) }) return true
            // Terraform variable files in JSON form (`prod.tfvars.json`);
            // plain `*.tfvars` / `*.tfstate` are in SECRET_EXTENSIONS.
            if (name.contains(".tfvars.") || name.contains(".tfstate.")) return true
            // Firebase Admin SDK service-account keys:
            // `firebase-adminsdk-<id>.json` (and the bare name).
            if (name.startsWith("firebase-adminsdk") &&
                name.substringAfterLast('.', "") == "json"
            ) {
                return true
            }
            // Credentials/secrets data files: credentials.json,
            // google-credentials.yaml, credentials-prod.txt, secrets.yml, …
            // A code file such as Credentials.tsx is a page component, not a
            // secret store, so only data/no extensions count here.
            val extension = name.substringAfterLast('.', "")
            val stem = if (extension.isEmpty()) name else name.removeSuffix(".$extension")
            if ((extension.isEmpty() || extension in SECRET_DATA_EXTENSIONS) &&
                SECRET_STEMS.any { word ->
                    stem == word || stem == ".${word}" ||
                        stem.endsWith("-${word}") || stem.endsWith("_${word}") ||
                        stem.endsWith(".${word}") ||
                        stem.startsWith("${word}-") || stem.startsWith(word + "_") ||
                        stem.startsWith("${word}.")
                }
            ) {
                return true
            }
            // Cloud service-account keys are JSON with innocuous names.
            if (extension == "json" &&
                (name.contains("service-account") || name.contains("service_account") ||
                    name == "serviceaccountkey.json")
            ) {
                return true
            }
            return false
        }

        private fun isEnvName(name: String): Boolean =
            name == ".env" || name.startsWith(".env.") || name == ".envrc"

        /**
         * True when a project-relative [path] names a secret file or
         * passes through a secret folder (incl. `.git/`), by name only.
         * For callers that enumerate the project themselves — e.g. the
         * ChatWorkspace file manifest — so secret files can be excluded
         * with exactly the same rules the file tools enforce.
         */
        fun isSecretPath(path: String): Boolean = isSecretSegments(
            path.trim().replace('\\', '/')
                .split('/').filter { it.isNotEmpty() && it != "." },
        )

        /**
         * The project folder for one chat, via its [ChatWorkspace]:
         * `filesDir/projects/<stem>/` where the stem is
         * [ChatWorkspaceStore.stemFor] (verbatim for UUID /
         * `local-<uuid>` ids, hashed otherwise). The old lossy
         * sanitisation mapped distinct ids (`a/b`, `a_b`) onto ONE
         * folder, so two chats could share/overwrite a project;
         * routing through ensureWorkspace also adopts a pre-workspace
         * folder at the old sanitised path (claimed once) and refuses
         * a folder whose marker names another chat.
         */
        fun forProject(context: Context, projectId: String): ProjectFiles {
            // Blank id must fail, not share a "default" workspace
            // with every other blank caller (pass 5 L4).
            require(projectId.isNotBlank()) { "projectId must not be blank" }
            return ChatWorkspaceStore(context)
                .ensureWorkspace(projectId)
                .files
        }
    }
}

/** Thrown by [DeadlineCharSequence] when a regex search overruns. */
private class SearchTimeoutException : RuntimeException()

/**
 * CharSequence that throws [SearchTimeoutException] once [deadlineNs]
 * passes. The regex engine reads input through charAt/length, so a
 * catastrophic-backtracking pattern is interrupted instead of
 * hanging the turn (pass 3 H9).
 */
private class DeadlineCharSequence(
    private val text: String,
    private val deadlineNs: Long,
) : CharSequence {
    private var checks = 0

    private fun checkDeadline() {
        // Check periodically, not on every char (hot loop).
        if (++checks % 1024 == 0 && System.nanoTime() > deadlineNs) {
            throw SearchTimeoutException()
        }
    }

    override val length: Int
        get() {
            checkDeadline()
            return text.length
        }

    override fun get(index: Int): Char {
        checkDeadline()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        DeadlineCharSequence(text.subSequence(startIndex, endIndex).toString(), deadlineNs)

    override fun toString(): String = text
}
