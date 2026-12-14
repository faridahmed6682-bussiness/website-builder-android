package com.farid.websitebuilder.agents

import java.io.File
import java.nio.file.Files

/**
 * Prunes delegate staging runs so failed / cancelled / held-back batches
 * cannot accumulate staged copies of project files forever.
 *
 * Layout owned by the coordinator (Wiring):
 * `filesDir/staging/<session>/<run-uuid>/<sliceId>/...`
 *
 * Policy: a run directory is deleted when it is older than [maxAgeMs]
 * (by the newest last-modified time anywhere inside it, so a batch
 * still writing staged files never looks stale just because its run
 * directory stopped advancing), and each session keeps at most
 * [maxRunsPerSession] newest runs regardless of age. Two exemptions:
 *  - [activeRunDirs] (batches still running/merging) are never
 *    deleted and do not consume a cap slot — prune runs at every
 *    delegate start, and a parallel chat starting newer batches in
 *    the same session must not delete a live batch's staging;
 *  - [heldBackRunDirs] (kept for inspection of held-back files) are
 *    exempt from the count cap and do not consume a cap slot; only
 *    the age TTL still applies to them. A run carrying a
 *    [HELD_BACK_MARKER] file (see [markHeldBack]) gets the same
 *    exemption with no registry entry, so it survives process
 *    restart — the in-memory registry alone lost it (M-7).
 * The coordinator registers both sets (it owns the staging roots)
 * and calls [markHeldBack] when it keeps a run for inspection.
 * Empty session directories are removed. Only direct children of
 * session directories directly under [stagingRoot] are ever deleted,
 * canonical-path checked so a symlinked run/session can never
 * redirect deletion outside the staging tree. The root itself is
 * never deleted.
 *
 * Call at app start and/or delegate start. The mtime walk is
 * bounded ([MAX_WALK_ENTRIES], no symlink following, L-4).
 * Returns how many run
 * directories were deleted. Never throws: a failed delete is skipped
 * and retried on the next prune.
 */
object StagingCleanup {

    const val DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60_000L // 7 days
    const val DEFAULT_MAX_RUNS_PER_SESSION = 5

    /** Marker file inside a kept-for-inspection run dir (M-7). */
    const val HELD_BACK_MARKER = ".held-back"

    /** Bound on the newest-mtime walk per run tree (L-4). */
    const val MAX_WALK_ENTRIES = 2_000

    /**
     * Persist the held-back exemption in the run dir itself, so it
     * survives restart and registry races. Call BEFORE removing the
     * run from the active registry. Never throws.
     */
    fun markHeldBack(runDir: File) {
        runCatching {
            // Never write through a symlink: a linked run dir (or a
            // linked marker) would stamp a file outside staging.
            if (Files.isSymbolicLink(runDir.toPath())) return@runCatching
            // An empty run (rejected delegate) has nothing to keep
            // for inspection; marking it held it for the full TTL
            // (pass-5 L-4).
            if (runDir.isDirectory && hasStagedContent(runDir)) {
                File(runDir, HELD_BACK_MARKER).apply {
                    if (Files.isSymbolicLink(toPath())) return@runCatching
                    if (!exists()) createNewFile()
                    setLastModified(System.currentTimeMillis())
                }
            }
        }
    }

    fun isMarkedHeldBack(runDir: File): Boolean =
        File(runDir, HELD_BACK_MARKER).isFile

    fun prune(
        stagingRoot: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        maxRunsPerSession: Int = DEFAULT_MAX_RUNS_PER_SESSION,
        activeRunDirs: Set<File> = emptySet(),
        heldBackRunDirs: Set<File> = emptySet(),
    ): Int {
        val root = runCatching { stagingRoot.canonicalFile }.getOrNull()
            ?: return 0
        if (!root.isDirectory) return 0
        val active = canonicalPaths(activeRunDirs)
        val heldBack = canonicalPaths(heldBackRunDirs)
        var deleted = 0
        val sessions = root.listFiles()?.filter { it.isDirectory } ?: return 0
        for (session in sessions) {
            // A symlinked session dir must not pull deletion outside
            // root — nor alias a sibling session inside root, which
            // the canonical-parent check alone allowed (the sibling
            // was then pruned twice under two names).
            if (Files.isSymbolicLink(session.toPath())) continue
            val sessionCanonical =
                runCatching { session.canonicalFile }.getOrNull() ?: continue
            if (sessionCanonical.parentFile != root) continue
            val runs = sessionCanonical.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { run ->
                    // Same aliasing guard for runs: a symlinked run
                    // is left alone entirely (the link itself is
                    // tiny; its target is pruned under its own name).
                    if (Files.isSymbolicLink(run.toPath())) {
                        return@mapNotNull null
                    }
                    val runCanonical =
                        runCatching { run.canonicalFile }.getOrNull()
                            ?: return@mapNotNull null
                    if (runCanonical.parentFile != sessionCanonical) {
                        return@mapNotNull null
                    }
                    runCanonical to newestModifiedMs(runCanonical, nowMs)
                }
                ?.sortedByDescending { it.second }
                ?: continue
            // Cap slots are consumed only by runs the cap applies to:
            // active and held-back runs neither get cap-deleted nor
            // push other runs over the cap.
            var capIndex = 0
            for ((runCanonical, newestMs) in runs) {
                val path = runCanonical.path
                if (path in active) continue
                // Empty non-active run (rejected delegate / marker
                // only): nothing to inspect, delete now instead of
                // holding a cap slot / TTL (pass-5 L-4).
                if (!hasStagedContent(runCanonical)) {
                    if (runCatching { deleteTreeNoFollow(runCanonical) }
                            .getOrDefault(false)
                    ) {
                        deleted++
                    }
                    continue
                }
                val tooOld = maxAgeMs >= 0L && nowMs - newestMs > maxAgeMs
                val overCap = if (path in heldBack ||
                    isMarkedHeldBack(runCanonical)
                ) {
                    false
                } else {
                    val index = capIndex++
                    maxRunsPerSession >= 0 && index >= maxRunsPerSession
                }
                if ((tooOld || overCap) &&
                    runCatching { deleteTreeNoFollow(runCanonical) }
                        .getOrDefault(false)
                ) {
                    deleted++
                }
            }
            // Drop the session shell once its last run is gone.
            if (sessionCanonical.listFiles().isNullOrEmpty()) {
                runCatching { sessionCanonical.delete() }
            }
        }
        return deleted
    }

    /**
     * Recursive delete that never follows symlinks. The stdlib
     * `deleteRecursively()` descends into a symlinked directory and
     * deletes the TARGET's contents, so one link planted inside a
     * staged run could redirect prune's deletion anywhere the app
     * can write — the canonical checks on the run/session dirs do
     * not cover links deeper in the tree. Here a symlink is deleted
     * as a link, and only real directories are descended into.
     * True only when everything was removed.
     */
    private fun deleteTreeNoFollow(file: File): Boolean {
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            return file.delete() || !file.exists()
        }
        var allDeleted = true
        val children = file.listFiles()
        if (children == null) {
            allDeleted = false
        } else {
            for (child in children) {
                if (!deleteTreeNoFollow(child)) allDeleted = false
            }
        }
        return file.delete() && allDeleted
    }

    private fun canonicalPaths(dirs: Set<File>): Set<String> =
        dirs.mapNotNullTo(mutableSetOf()) { dir ->
            runCatching { dir.canonicalFile.path }.getOrNull()
        }

    /**
     * Newest mtime in the run tree. A running batch's run-dir mtime
     * stops advancing once slice dirs exist, but staged writes and
     * merges keep touching files inside; age/order must use those.
     * Bounded iterative walk (L-4): at most [MAX_WALK_ENTRIES]
     * entries, symlinks are never followed (a symlink cycle in a
     * user-touchable staging tree must not spin prune forever), and
     * the walk stops early once a future/fresh-enough mtime is seen.
     */
    /** Any real staged file (marker excluded), bounded walk. */
    internal fun hasStagedContent(runDir: File): Boolean {
        val stack = ArrayDeque<File>()
        stack.addLast(runDir)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_WALK_ENTRIES) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull()
                ?: continue
            for (child in children) {
                if (++visited >= MAX_WALK_ENTRIES) return true
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.name != HELD_BACK_MARKER ||
                    child.parentFile != runDir
                ) {
                    return true
                }
            }
        }
        return false
    }

    /** Clock-skew allowance for mtimes slightly ahead of now. */
    private const val FUTURE_SKEW_MS = 5L * 60_000L

    private fun newestModifiedMs(runDir: File, nowMs: Long): Long {
        // A far-future mtime (clock moved / crafted file) must not
        // make the run permanently newest and un-ageable (L-4):
        // mtimes beyond the skew allowance are ignored for age.
        var newest = runDir.lastModified()
            .takeIf { it <= nowMs + FUTURE_SKEW_MS }
            ?.coerceAtMost(nowMs) ?: 0L
        val stack = ArrayDeque<File>()
        stack.addLast(runDir)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_WALK_ENTRIES) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull()
                ?: continue
            for (child in children) {
                if (++visited >= MAX_WALK_ENTRIES) break
                // Never follow symlinks: neither into the walk nor
                // for their target's mtime.
                if (Files.isSymbolicLink(child.toPath())) continue
                val modified = child.lastModified()
                if (modified <= nowMs + FUTURE_SKEW_MS &&
                    modified > newest
                ) {
                    newest = modified.coerceAtMost(nowMs)
                }
                if (newest >= nowMs) return newest
                if (child.isDirectory) stack.addLast(child)
            }
        }
        return newest
    }
}
