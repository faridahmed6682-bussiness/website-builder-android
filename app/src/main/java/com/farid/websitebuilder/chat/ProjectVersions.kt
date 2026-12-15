package com.farid.websitebuilder.chat

import android.content.Context
import com.farid.websitebuilder.core.Json
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

/** Showable failure for snapshot / export / deploy tree work. */
class ProjectTreeException(message: String) : Exception(message)

/**
 * A freshly created atomic-write temp file (slice J). The name is
 * unguessable AND the file is opened CREATE_NEW + NOFOLLOW_LINKS:
 * a pre-planted symlink (or any existing file) at the temp path is
 * never followed/truncated — creation retries under a new name.
 * The old predictable `.name.tmp-<nanoTime>` + FileOutputStream
 * pattern followed a planted link and wrote through it.
 */
internal class TempFileNoFollow(
    val file: File,
    private val channel: FileChannel,
) {
    fun writeBytes(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
        channel.force(true)
    }

    /** Streaming write; [force] before the stream closes the channel. */
    fun outputStream(): OutputStream = Channels.newOutputStream(channel)

    fun force() {
        channel.force(true)
    }

    fun close() {
        runCatching { channel.close() }
    }
}

internal fun createTempFileNoFollow(
    parent: File,
    prefix: String,
): TempFileNoFollow {
    repeat(16) {
        val tmp = File(parent, prefix + UUID.randomUUID())
        try {
            val channel = FileChannel.open(
                tmp.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            )
            return TempFileNoFollow(tmp, channel)
        } catch (e: FileAlreadyExistsException) {
            // Planted link/file at that name: never follow it.
        }
    }
    throw IOException("Could not create a temp file in ${parent.name}")
}

/**
 * Fresh staging directory under [parent], CREATE_NEW semantics via
 * [Files.createDirectory]: a pre-planted symlink/dir at the name
 * fails instead of being written through (slice J).
 */
internal fun createTempDirNoFollow(parent: File, prefix: String): File {
    repeat(16) {
        val dir = File(parent, prefix + UUID.randomUUID())
        try {
            Files.createDirectory(dir.toPath())
            return dir
        } catch (e: FileAlreadyExistsException) {
            // Retry under a new unguessable name.
        }
    }
    throw IOException("Could not create a staging folder in ${parent.name}")
}

/** One regular file found by [scanProjectTree]. */
internal data class ProjectTreeEntry(
    /** Project-relative, `/`-separated. */
    val relPath: String,
    val file: File,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val executable: Boolean,
)

/** Result of [scanProjectTree]; skipped things are counted, never silent. */
internal data class ProjectTreeScan(
    val entries: List<ProjectTreeEntry>,
    val totalBytes: Long,
    /** Secret-path files/folders left out (only when secrets excluded). */
    val skippedSecretPaths: Int,
    /** Symlinks are never followed or copied. */
    val skippedSymlinks: Int,
    /** Skipped directory names actually seen (e.g. `node_modules`). */
    val skippedDirs: Set<String>,
    /** Atomic-write temp files left out. */
    val skippedTempFiles: Int,
)

/**
 * Walk a project tree without following symlinks, for snapshots, ZIP
 * export and deploy. Pure `java.io` so it is JVM-unit-testable.
 *
 * Rules (shared by every caller so a snapshot, a ZIP and a deploy of
 * the same project always agree on what "the project" is):
 *  - symlinks (file, folder or dangling) are skipped and counted,
 *    never followed — a link must not pull another chat's files, or
 *    the sandbox itself, into an export;
 *  - the workspace ownership marker is never included;
 *  - atomic-write temp files (`.name.tmp-…`) are left out;
 *  - directories named in [skippedDirNames] are pruned at any depth;
 *  - when [includeSecrets] is false, anything
 *    [ProjectFiles.isSecretPath] flags (`.env*`, key/credential
 *    files, `.git/`, …) is left out and counted. Snapshots pass true
 *    (local, app-private, restore must be faithful); ZIP export and
 *    deploy pass false by default;
 *  - caps fail closed: exceeding [maxFiles] / [maxTotalBytes], an
 *    unreadable folder, or a tree past the node/depth caps throws
 *    [ProjectTreeException] instead of silently producing a partial
 *    snapshot/export/deploy.
 */
internal fun scanProjectTree(
    rootDir: File,
    includeSecrets: Boolean,
    skippedDirNames: Set<String>,
    maxFiles: Int,
    maxTotalBytes: Long,
): ProjectTreeScan {
    if (Files.isSymbolicLink(rootDir.toPath())) {
        throw ProjectTreeException(
            "Project folder is a symlink; refusing to follow it.",
        )
    }
    val root = rootDir.canonicalFile
    if (!root.isDirectory) {
        throw ProjectTreeException("Project folder does not exist: ${root.name}")
    }
    val entries = ArrayList<ProjectTreeEntry>()
    var totalBytes = 0L
    var skippedSecrets = 0
    var skippedSymlinks = 0
    var skippedTemps = 0
    val skippedDirs = LinkedHashSet<String>()
    var visited = 0
    // Iterative walk (deep trees must not overflow the stack), children
    // sorted so scans, ZIPs and manifest hashes are deterministic.
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.addLast(root to 0)
    while (stack.isNotEmpty()) {
        val (dir, depth) = stack.removeLast()
        if (depth > MAX_TREE_DEPTH) {
            throw ProjectTreeException(
                "Project folder is nested too deeply (over $MAX_TREE_DEPTH levels).",
            )
        }
        val children = ArrayList<File>()
        try {
            Files.newDirectoryStream(dir.toPath()).use { stream ->
                for (path in stream) {
                    if (++visited > MAX_TREE_NODES) {
                        throw ProjectTreeException(
                            "Project folder has too many files (over $MAX_TREE_NODES).",
                        )
                    }
                    children.add(path.toFile())
                }
            }
        } catch (e: ProjectTreeException) {
            throw e
        } catch (e: IOException) {
            throw ProjectTreeException(
                "Could not read folder ${relativeTo(root, dir)}: ${e.message}",
            )
        }
        children.sortBy { it.name.lowercase() }
        // Push subfolders reversed so traversal order stays sorted.
        val subDirs = ArrayList<File>()
        for (child in children) {
            val rel = relativeTo(root, child)
            if (Files.isSymbolicLink(child.toPath())) {
                skippedSymlinks++
                continue
            }
            if (child.name == ChatWorkspaceStore.PROJECT_MARKER_FILE) continue
            if (child.isDirectory) {
                if (child.name in skippedDirNames) {
                    skippedDirs.add(child.name)
                    continue
                }
                if (!includeSecrets && ProjectFiles.isSecretPath(rel)) {
                    skippedSecrets++
                    continue
                }
                subDirs.add(child)
            } else if (child.isFile) {
                if (isAtomicTempName(child.name)) {
                    skippedTemps++
                    continue
                }
                if (!includeSecrets && ProjectFiles.isSecretPath(rel)) {
                    skippedSecrets++
                    continue
                }
                val size = child.length()
                if (entries.size >= maxFiles) {
                    throw ProjectTreeException(
                        "Project has more than $maxFiles files; " +
                            "this operation is capped at $maxFiles.",
                    )
                }
                totalBytes += size
                if (totalBytes > maxTotalBytes) {
                    throw ProjectTreeException(
                        "Project files total more than " +
                            "${maxTotalBytes / (1024 * 1024)} MB; " +
                            "this operation is capped there.",
                    )
                }
                entries.add(
                    ProjectTreeEntry(
                        relPath = rel,
                        file = child,
                        sizeBytes = size,
                        modifiedAtMs = child.lastModified(),
                        executable = child.canExecute(),
                    ),
                )
            }
            // Anything else (fifo/socket/device) is not project content.
        }
        for (sub in subDirs.asReversed()) stack.addLast(sub to depth + 1)
    }
    entries.sortBy { it.relPath }
    return ProjectTreeScan(
        entries = entries,
        totalBytes = totalBytes,
        skippedSecretPaths = skippedSecrets,
        skippedSymlinks = skippedSymlinks,
        skippedDirs = skippedDirs,
        skippedTempFiles = skippedTemps,
    )
}

private fun relativeTo(root: File, file: File): String {
    val rel = file.path.removePrefix(root.path)
        .trimStart(File.separatorChar)
        .replace(File.separatorChar, '/')
    return if (rel.isEmpty()) "." else rel
}

private fun isAtomicTempName(name: String): Boolean =
    name.startsWith(".") && ".tmp-" in name

private const val MAX_TREE_DEPTH = 32
private const val MAX_TREE_NODES = 100_000

/** SHA-256 hex of one file, streamed. */
internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Content hash of a whole scan: path + size + per-file SHA-256, so
 * "nothing changed since the last snapshot" is exact, not mtime-based.
 */
internal fun manifestHashOf(scan: ProjectTreeScan): String =
    manifestHashOf(scan, includeExecutable = true)

/**
 * Pre-executable-bit manifest hash. Snapshots written by older builds
 * carry this form; restore accepts either so an upgrade does not
 * declare every existing snapshot damaged. New snapshots always store
 * the executable-aware hash, so a chmod-only change is no longer
 * deduped away and then lost on restore.
 */
internal fun legacyManifestHashOf(scan: ProjectTreeScan): String =
    manifestHashOf(scan, includeExecutable = false)

private fun manifestHashOf(
    scan: ProjectTreeScan,
    includeExecutable: Boolean,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (entry in scan.entries) {
        digest.update(entry.relPath.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(entry.sizeBytes.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(sha256Hex(entry.file).toByteArray(Charsets.UTF_8))
        if (includeExecutable) {
            digest.update(0)
            digest.update(if (entry.executable) 1 else 0)
        }
        digest.update('\n'.code.toByte())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Copy [source] to [dest] via a temp file in the destination folder +
 * rename, fsync'd, preserving the executable bit. Verifies the byte
 * count so a file that changed size mid-copy is reported, not
 * silently snapshotted/exported torn.
 */
internal fun copyFileAtomic(source: File, dest: File, expectedBytes: Long) {
    val parent = dest.parentFile
        ?: throw ProjectTreeException("No destination folder for ${dest.name}")
    if (!parent.exists() && !parent.mkdirs()) {
        throw ProjectTreeException("Could not create folder ${parent.name}")
    }
    val temp = createTempFileNoFollow(parent, ".${dest.name}.tmp-")
    val tmp = temp.file
    try {
        var copied = 0L
        source.inputStream().use { input ->
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    copied += read
                }
                out.flush()
                temp.force()
            }
        }
        if (copied != expectedBytes) {
            throw ProjectTreeException(
                "${source.name} changed while it was being copied; " +
                    "wait for the current work to finish and try again.",
            )
        }
        if (source.canExecute()) tmp.setExecutable(true, false)
        if (!tmp.renameTo(dest)) {
            Files.move(
                tmp.toPath(), dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        fsyncDir(parent)
    } catch (e: Exception) {
        temp.close()
        tmp.delete()
        if (e is ProjectTreeException) throw e
        throw ProjectTreeException("Copy failed for ${source.name}: ${e.message}")
    }
}

internal fun fsyncDir(dir: File) {
    runCatching {
        java.nio.channels.FileChannel.open(
            dir.toPath(), java.nio.file.StandardOpenOption.READ,
        ).use { it.force(true) }
    }
}

/** Recursive delete that never follows symlinks. */
internal fun deleteTreeNoFollow(file: File): Boolean {
    if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
        return file.delete()
    }
    var ok = true
    val stack = ArrayDeque<Pair<File, Boolean>>()
    stack.addLast(file to false)
    while (stack.isNotEmpty()) {
        val (current, expanded) = stack.removeLast()
        if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) {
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

/** One saved version of a project. Files live under the store, not here. */
data class ProjectVersion(
    val id: String,
    val label: String,
    val createdAtMs: Long,
    val fileCount: Int,
    val totalBytes: Long,
    val manifestHash: String,
    /** True when secret-path files (e.g. `.env`) are part of the snapshot. */
    val includesSecrets: Boolean,
)

/** Outcome of [ProjectVersions.createSnapshot]. */
data class SnapshotResult(
    val version: ProjectVersion,
    /** False when nothing changed since the newest snapshot (deduped). */
    val createdNew: Boolean,
    val skippedSymlinks: Int,
    val skippedDirs: Set<String>,
    /** Older versions pruned to stay within the retention cap. */
    val prunedCount: Int,
)

/** Outcome of [ProjectVersions.restore]. */
data class RestoreResult(
    val restored: ProjectVersion,
    /** Snapshot of the pre-restore state, when one was taken. */
    val backup: ProjectVersion?,
    val fileCount: Int,
    val totalBytes: Long,
)

/**
 * Local version snapshots for one chat's project.
 *
 * Snapshots live OUTSIDE the project folder — in the chat's private
 * meta folder (`chat-workspaces/<stem>/versions/<id>/`, see
 * [forSession]) — so the agent's file tools can never read, edit or
 * delete them, a ZIP export never recurses into old versions, and
 * deleting the chat deletes its versions with the workspace.
 *
 * A snapshot is a plain file copy (`<id>/files/…`) plus `meta.json`.
 * Secret-path files (`.env`, keys) ARE included: the snapshot never
 * leaves the app sandbox, the project folder already holds them in
 * plaintext, and a restore that silently dropped `.env` would break
 * the site it claims to restore. ZIP export and deploy exclude them.
 *
 * Excluded from snapshots, and preserved untouched by restore, at any
 * depth: `.git/`, `node_modules/`, `dist/`, `.gradle/`
 * ([ProjectFiles.SKIPPED_DIRS]) — build/VCS state, not source. The
 * workspace marker is likewise preserved. Symlinks are neither
 * snapshotted nor restored (counted in [SnapshotResult]); restore
 * unlinks symlinks in the project so the tree matches the snapshot.
 * Empty folders are not recorded.
 *
 * Restore is guarded: by default the current state is snapshotted
 * first ("Before restore: …", deduped when unchanged), the target
 * version is protected from retention pruning during that backup, the
 * snapshot is staged and verified before the project is touched, and
 * if applying it fails midway a rollback to the backup is attempted
 * and the outcome is named in the thrown [ProjectTreeException].
 *
 * Retention: at most [maxVersions] snapshots (oldest pruned on
 * create). Caps fail closed — see [scanProjectTree].
 *
 * All operations are synchronised on a lock striped by the versions
 * root, so UI/engine/service instances cannot interleave.
 */
class ProjectVersions(
    projectRoot: File,
    versionsRoot: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxVersions: Int = DEFAULT_MAX_VERSIONS,
) {
    private val projectRoot: File = projectRoot.canonicalFile
    private val versionsRoot: File = versionsRoot.canonicalFile
    private val lock: Any = lockFor(this.versionsRoot)

    init {
        require(maxVersions >= 1) { "maxVersions must be at least 1" }
        if (Files.isSymbolicLink(projectRoot.toPath()) ||
            Files.isSymbolicLink(versionsRoot.toPath())
        ) {
            throw ProjectTreeException(
                "Project/versions folder is a symlink; refusing to follow it.",
            )
        }
        // Nesting either way would make snapshots recurse into
        // themselves or a restore delete its own store.
        val project = this.projectRoot.path
        val versions = this.versionsRoot.path
        if (project == versions ||
            project.startsWith(versions + File.separator) ||
            versions.startsWith(project + File.separator)
        ) {
            throw ProjectTreeException(
                "Versions folder must live outside the project folder.",
            )
        }
    }

    /** Newest first. Corrupt/foreign entries are skipped, never fatal. */
    fun list(): List<ProjectVersion> = synchronized(lock) { listLocked() }

    fun get(id: String): ProjectVersion? = synchronized(lock) {
        if (!ID_REGEX.matches(id)) return null
        readMeta(File(versionsRoot, id))
    }

    /** Total bytes held by all snapshots of this project. */
    fun totalStoredBytes(): Long = list().sumOf { it.totalBytes }

    /**
     * Snapshot the current project. When the newest snapshot already
     * has identical content, returns it with `createdNew = false`
     * instead of storing a duplicate.
     */
    fun createSnapshot(label: String = ""): SnapshotResult =
        synchronized(lock) { createSnapshotLocked(label, protectIds = emptySet()) }

    /**
     * Take an automatic pre-turn checkpoint in a separate `.checkpoints`
     * store so automatic turn backups never evict the user's explicit
     * [list] snapshots or pollute `list_versions`.
     */
    fun createCheckpoint(label: String = ""): SnapshotResult {
        val dir = checkpointRootDir()
        if (Files.isSymbolicLink(dir.toPath())) {
            throw ProjectTreeException(
                "Checkpoints folder is a symlink; refusing to follow it.",
            )
        }
        return ProjectVersions(
            projectRoot = projectRoot,
            versionsRoot = dir,
            clock = clock,
            maxVersions = maxVersions,
        ).createSnapshot(label)
    }

    fun getCheckpoint(id: String): ProjectVersion? {
        if (!ID_REGEX.matches(id)) return null
        val dir = checkpointRootDir()
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return null
        return ProjectVersions(
            projectRoot = projectRoot,
            versionsRoot = dir,
            clock = clock,
            maxVersions = maxVersions,
        ).get(id)
    }

    /**
     * Replace the project files with version [id]'s. See the class
     * doc for the backup/staging/rollback discipline. Excluded dirs
     * (`.git`, `node_modules`, `dist`, `.gradle`) and the workspace
     * marker survive untouched.
     */
    fun restore(id: String, backupCurrent: Boolean = true): RestoreResult {
        if (get(id) != null) {
            return synchronized(lock) {
                restoreLocked(id, backupCurrent, isRollback = false)
            }
        }
        val cp = getCheckpoint(id)
            ?: throw ProjectTreeException("Saved version \"$id\" no longer exists.")
        val backup = if (backupCurrent) {
            createSnapshot("Before restore: ${cp.label}").version
        } else {
            null
        }
        val cpResult = ProjectVersions(
            projectRoot = projectRoot,
            versionsRoot = checkpointRootDir(),
            clock = clock,
            maxVersions = maxVersions,
        ).restore(id, backupCurrent = false)
        return cpResult.copy(backup = backup)
    }

    private fun checkpointRootDir(): File = File(versionsRoot, ".checkpoints")

    /** Delete one snapshot. False when it did not exist. */
    fun delete(id: String): Boolean = synchronized(lock) {
        if (!ID_REGEX.matches(id)) return false
        val dir = File(versionsRoot, id)
        if (!dir.exists() && !Files.isSymbolicLink(dir.toPath())) return false
        // Never delete through a planted symlink.
        if (Files.isSymbolicLink(dir.toPath())) return dir.delete()
        deleteTreeNoFollow(dir)
    }

    // ------------------------------------------------------------- internals

    private fun listLocked(): List<ProjectVersion> {
        sweepStaleStagingLocked()
        if (!versionsRoot.isDirectory) return emptyList()
        val children = versionsRoot.listFiles() ?: return emptyList()
        return children
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            .mapNotNull { readMeta(it) }
            .sortedWith(
                compareByDescending<ProjectVersion> { it.createdAtMs }
                    .thenByDescending { it.id },
            )
    }

    private fun readMeta(versionDir: File): ProjectVersion? {
        if (!ID_REGEX.matches(versionDir.name)) return null
        // get()/restore() reach here directly (list() filters first):
        // a planted symlinked version dir or meta file must not let
        // a restore read a tree outside the versions root.
        if (Files.isSymbolicLink(versionDir.toPath())) return null
        val metaFile = File(versionDir, META_FILE)
        if (Files.isSymbolicLink(metaFile.toPath())) return null
        if (!metaFile.isFile || metaFile.length() > MAX_META_BYTES) return null
        val map = runCatching {
            Json.parseObjectOrNull(metaFile.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        val id = map["id"] as? String ?: return null
        if (id != versionDir.name) return null
        val createdAtMs = (map["createdAtMs"] as? Number)?.toLong() ?: 0L
        val fileCount = (map["fileCount"] as? Number)?.toLong() ?: 0L
        val totalBytes = (map["totalBytes"] as? Number)?.toLong() ?: 0L
        // Negative/overflowing counts are a damaged record, not a
        // version: they poison list order, dedupe and stored-bytes.
        if (createdAtMs < 0L || fileCount !in 0..MAX_SNAPSHOT_FILES.toLong() ||
            totalBytes !in 0..MAX_SNAPSHOT_BYTES
        ) {
            return null
        }
        // A malformed/missing manifestHash is a damaged record, not
        // a version with the integrity check waived: coercing it to
        // "" let restore skip the content-hash comparison entirely,
        // so tampered/corrupt meta restored unverified files.
        val manifestHash = (map["manifestHash"] as? String)
            ?.takeIf { it.matches(MANIFEST_HASH_REGEX) } ?: return null
        return ProjectVersion(
            id = id,
            label = (map["label"] as? String)?.take(MAX_LABEL_CHARS) ?: "",
            createdAtMs = createdAtMs,
            fileCount = fileCount.toInt(),
            totalBytes = totalBytes,
            manifestHash = manifestHash,
            includesSecrets = map["includesSecrets"] as? Boolean ?: false,
        )
    }

    /**
     * Remove snapshot/restore staging dirs orphaned by a killed
     * process. They can hold secret-path copies (.env), so they must
     * not linger forever; age-gated so another process's in-flight
     * snapshot (same-process work holds [lock]) is never swept.
     */
    private fun sweepStaleStagingLocked() {
        if (!versionsRoot.isDirectory) return
        val cutoff = System.currentTimeMillis() - STALE_STAGING_MS
        versionsRoot.listFiles()?.forEach { child ->
            if ((child.name.startsWith(".tmp-") ||
                    child.name.startsWith(".restore-")) &&
                child.lastModified() in 1 until cutoff
            ) {
                deleteTreeNoFollow(child)
            }
        }
    }

    private fun createSnapshotLocked(
        label: String,
        protectIds: Set<String>,
    ): SnapshotResult {
        requireLiveProject()
        val scan = scanProjectTree(
            rootDir = projectRoot,
            includeSecrets = true,
            skippedDirNames = ProjectFiles.SKIPPED_DIRS,
            maxFiles = MAX_SNAPSHOT_FILES,
            maxTotalBytes = MAX_SNAPSHOT_BYTES,
        )
        val hash = manifestHashOf(scan)
        val existing = listLocked()
        val newest = existing.firstOrNull()
        if (newest != null && newest.manifestHash == hash) {
            return SnapshotResult(
                version = newest,
                createdNew = false,
                skippedSymlinks = scan.skippedSymlinks,
                skippedDirs = scan.skippedDirs,
                prunedCount = 0,
            )
        }
        if (!versionsRoot.exists() && !versionsRoot.mkdirs()) {
            throw ProjectTreeException("Could not create the versions folder.")
        }
        // Monotonic stamp: a clock set backwards (or two snapshots
        // in one millisecond) must not make the newest snapshot sort
        // as older than its predecessor — dedupe and retention both
        // key off that order and would prune the fresh snapshot.
        val createdAt = maxOf(
            clock(),
            (newest?.createdAtMs ?: 0L) + if (newest == null) 0L else 1L,
        )
        var id = "v$createdAt-${hash.take(8)}"
        var suffix = 2
        while (File(versionsRoot, id).exists() ||
            Files.isSymbolicLink(File(versionsRoot, id).toPath())
        ) {
            id = "v$createdAt-${hash.take(8)}-${suffix++}"
        }
        val version = ProjectVersion(
            id = id,
            label = sanitizeLabel(label).ifBlank { "Snapshot" },
            createdAtMs = createdAt,
            fileCount = scan.entries.size,
            totalBytes = scan.totalBytes,
            manifestHash = hash,
            includesSecrets = true,
        )
        val tmpDir = createTempDirNoFollow(versionsRoot, ".tmp-$id-")
        try {
            val filesDir = File(tmpDir, FILES_DIR)
            if (!filesDir.mkdirs()) {
                throw ProjectTreeException("Could not create the snapshot folder.")
            }
            for (entry in scan.entries) {
                copyFileAtomic(
                    entry.file,
                    File(filesDir, entry.relPath),
                    entry.sizeBytes,
                )
            }
            // Re-verify: a file edited during the copy must not leave
            // a snapshot whose meta hash describes other content.
            val verifyScan = scanProjectTree(
                rootDir = filesDir,
                includeSecrets = true,
                skippedDirNames = emptySet(),
                maxFiles = MAX_SNAPSHOT_FILES,
                maxTotalBytes = MAX_SNAPSHOT_BYTES,
            )
            if (manifestHashOf(verifyScan) != hash) {
                throw ProjectTreeException(
                    "Project files changed while the snapshot was being " +
                        "taken; wait for the current work to finish and retry.",
                )
            }
            writeMeta(File(tmpDir, META_FILE), version)
            val dest = File(versionsRoot, id)
            if (!tmpDir.renameTo(dest)) {
                Files.move(tmpDir.toPath(), dest.toPath())
            }
            fsyncDir(versionsRoot)
        } catch (e: Exception) {
            deleteTreeNoFollow(tmpDir)
            if (e is ProjectTreeException) throw e
            throw ProjectTreeException("Snapshot failed: ${e.message}")
        }
        val pruned = pruneLocked(protectIds + id)
        return SnapshotResult(
            version = version,
            createdNew = true,
            skippedSymlinks = scan.skippedSymlinks,
            skippedDirs = scan.skippedDirs,
            prunedCount = pruned,
        )
    }

    /** Prune oldest snapshots beyond [maxVersions]; protected ids stay. */
    private fun pruneLocked(protectIds: Set<String>): Int {
        val all = listLocked() // newest first
        var pruned = 0
        var kept = 0
        for (version in all) {
            kept++
            if (kept <= maxVersions || version.id in protectIds) continue
            if (deleteTreeNoFollow(File(versionsRoot, version.id))) {
                pruned++
                kept--
            }
        }
        return pruned
    }

    private fun restoreLocked(
        id: String,
        backupCurrent: Boolean,
        isRollback: Boolean,
    ): RestoreResult {
        if (!ID_REGEX.matches(id)) {
            throw ProjectTreeException("Unknown version: $id")
        }
        requireLiveProject()
        val version = readMeta(File(versionsRoot, id))
            ?: throw ProjectTreeException("Unknown version: $id")
        val snapshotFiles = File(File(versionsRoot, id), FILES_DIR)
        if (!snapshotFiles.isDirectory ||
            Files.isSymbolicLink(snapshotFiles.toPath())
        ) {
            throw ProjectTreeException(
                "Version ${version.label} is damaged (files missing).",
            )
        }
        // Scan the snapshot exactly as stored: no dir-name skipping
        // (a snapshot never contains excluded dirs), secrets included.
        val scan = scanProjectTree(
            rootDir = snapshotFiles,
            includeSecrets = true,
            skippedDirNames = emptySet(),
            maxFiles = MAX_SNAPSHOT_FILES,
            maxTotalBytes = MAX_SNAPSHOT_BYTES,
        )
        if (manifestHashOf(scan) != version.manifestHash &&
            legacyManifestHashOf(scan) != version.manifestHash
        ) {
            throw ProjectTreeException(
                "Version ${version.label} is damaged (content does not " +
                    "match its record); refusing to restore it.",
            )
        }
        for (entry in scan.entries) {
            // Any segment, not just the top: snapshots exclude
            // skipped dirs and the marker at every depth, so a
            // crafted snapshot naming src/node_modules/… or a nested
            // marker would otherwise write into the preserved tree
            // (possibly through a symlink inside it) on restore.
            val segments = entry.relPath.split('/')
            if (segments.any { it in ProjectFiles.SKIPPED_DIRS } ||
                segments.last() == ChatWorkspaceStore.PROJECT_MARKER_FILE
            ) {
                throw ProjectTreeException(
                    "Version ${version.label} contains a path that must " +
                        "never be restored: ${entry.relPath}",
                )
            }
        }

        var backup: ProjectVersion? = null
        if (backupCurrent) {
            // Protect the restore target: retention pruning during
            // the backup must never delete the version being restored.
            val result = createSnapshotLocked(
                label = "Before restore: ${version.label}",
                protectIds = setOf(id),
            )
            // Deduped backup == current state already snapshotted.
            // When it is the target itself, we are already there.
            if (result.version.id == id) {
                return RestoreResult(version, backup = null, scan.entries.size, scan.totalBytes)
            }
            backup = result.version
        }

        // Stage + verify outside the project before touching it.
        val stageDir = createTempDirNoFollow(versionsRoot, ".restore-")
        try {
            for (entry in scan.entries) {
                copyFileAtomic(
                    entry.file,
                    File(stageDir, entry.relPath),
                    entry.sizeBytes,
                )
            }
            deleteProjectContentPreservingExcluded()
            for (entry in scan.entries) {
                copyFileAtomic(
                    File(stageDir, entry.relPath),
                    File(projectRoot, entry.relPath),
                    entry.sizeBytes,
                )
            }
        } catch (e: Exception) {
            val failure = if (e is ProjectTreeException) {
                e
            } else {
                ProjectTreeException("Restore failed: ${e.message}")
            }
            // Best-effort rollback to the pre-restore backup; the
            // outcome is named either way, never hidden.
            if (backup != null && !isRollback) {
                val rollback = runCatching {
                    restoreLocked(backup.id, backupCurrent = false, isRollback = true)
                }
                throw ProjectTreeException(
                    failure.message + if (rollback.isSuccess) {
                        " The project was rolled back to the pre-restore " +
                            "snapshot (${backup.label})."
                    } else {
                        " Rollback also failed; restore snapshot " +
                            "${backup.id} (${backup.label}) manually."
                    },
                )
            }
            throw failure
        } finally {
            deleteTreeNoFollow(stageDir)
        }
        return RestoreResult(
            restored = version,
            backup = backup,
            fileCount = scan.entries.size,
            totalBytes = scan.totalBytes,
        )
    }

    /**
     * Delete everything in the project except the workspace marker and
     * excluded-dir subtrees (`.git`, `node_modules`, `dist`, `.gradle`
     * at any depth), which snapshots never capture and restore must
     * never destroy. Symlinks are unlinked, never followed.
     */
    private fun deleteProjectContentPreservingExcluded() {
        // Post-order iterative walk; a directory is removed only when
        // nothing preserved remains inside it.
        val stack = ArrayDeque<Pair<File, Boolean>>()
        stack.addLast(projectRoot to false)
        while (stack.isNotEmpty()) {
            val (current, expanded) = stack.removeLast()
            val isRoot = current.path == projectRoot.path
            if (!isRoot && current.isDirectory &&
                !Files.isSymbolicLink(current.toPath()) &&
                current.name in ProjectFiles.SKIPPED_DIRS
            ) {
                continue // preserved subtree
            }
            if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) {
                // Only the ROOT marker is preserved; a nested file
                // with the marker name is ordinary project content
                // the snapshot does not contain, so restore must
                // remove it or the tree never matches the snapshot.
                val isRootMarker = current.parentFile?.path ==
                    projectRoot.path &&
                    current.name == ChatWorkspaceStore.PROJECT_MARKER_FILE
                if (!isRoot && !isRootMarker) {
                    if (!current.delete() &&
                        Files.exists(current.toPath(), LinkOption.NOFOLLOW_LINKS)
                    ) {
                        throw ProjectTreeException(
                            "Could not delete ${relativeTo(projectRoot, current)} " +
                                "while restoring.",
                        )
                    }
                }
                continue
            }
            if (!expanded) {
                stack.addLast(current to true)
                val children = current.listFiles()
                    ?: throw ProjectTreeException(
                        "Could not read folder " +
                            "${relativeTo(projectRoot, current)} while restoring.",
                    )
                for (child in children) stack.addLast(child to false)
            } else if (!isRoot) {
                // Remove only if empty now (preserved content keeps it).
                val remaining = current.listFiles()
                if (remaining != null && remaining.isEmpty()) {
                    current.delete()
                }
            }
        }
    }

    private fun requireLiveProject() {
        if (!projectRoot.isDirectory) {
            throw ProjectTreeException(
                "Project folder no longer exists (chat deleted?).",
            )
        }
    }

    private fun writeMeta(file: File, version: ProjectVersion) {
        val json = Json.stringify(
            linkedMapOf<String, Any?>(
                "schema" to 1,
                "id" to version.id,
                "label" to version.label,
                "createdAtMs" to version.createdAtMs,
                "fileCount" to version.fileCount,
                "totalBytes" to version.totalBytes,
                "manifestHash" to version.manifestHash,
                "includesSecrets" to version.includesSecrets,
            ),
        )
        val temp = createTempFileNoFollow(
            file.parentFile, ".${file.name}.tmp-",
        )
        val tmp = temp.file
        try {
            temp.writeBytes(json.toByteArray(Charsets.UTF_8))
            temp.close()
            if (!tmp.renameTo(file)) {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            file.parentFile?.let { fsyncDir(it) }
        } catch (e: IOException) {
            temp.close()
            tmp.delete()
            throw ProjectTreeException("Could not write snapshot record: ${e.message}")
        }
    }

    companion object {
        const val DEFAULT_MAX_VERSIONS = 20
        const val MAX_SNAPSHOT_FILES = 5_000
        const val MAX_SNAPSHOT_BYTES = 100L * 1024 * 1024
        const val MAX_LABEL_CHARS = 120

        private const val META_FILE = "meta.json"
        private const val FILES_DIR = "files"
        private const val MAX_META_BYTES = 64L * 1024
        private const val STALE_STAGING_MS = 24L * 60 * 60 * 1000
        private val ID_REGEX = Regex("^v[0-9]{10,}-[0-9a-f]{8}(-[0-9]+)?$")
        private val MANIFEST_HASH_REGEX = Regex("[0-9a-f]{64}")

        /** Striped process-wide locks, keyed by versions-root path. */
        private val LOCKS: Array<Any> = Array(64) { Any() }

        private fun lockFor(root: File): Any =
            LOCKS[(root.path.hashCode() and Int.MAX_VALUE) % LOCKS.size]

        internal fun sanitizeLabel(label: String): String =
            label.replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
                .trim()
                .take(MAX_LABEL_CHARS)

        /**
         * Versions store for one chat: project from its workspace,
         * snapshots under the chat's private meta folder. Creates the
         * workspace folders if needed (same as opening the chat).
         */
        fun forSession(context: Context, sessionId: String): ProjectVersions {
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            val workspace = ChatWorkspaceStore(context).ensureWorkspace(sessionId)
            return ProjectVersions(
                projectRoot = workspace.projectDir,
                versionsRoot = File(workspace.metaDir, "versions"),
            )
        }
    }
}
