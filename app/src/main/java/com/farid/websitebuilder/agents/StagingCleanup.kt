package com.farid.websitebuilder.agents

import java.io.File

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
 *    the age TTL still applies to them.
 * The coordinator registers both sets (it owns the staging roots).
 * Empty session directories are removed. Only direct children of
 * session directories directly under [stagingRoot] are ever deleted,
 * canonical-path checked so a symlinked run/session can never
 * redirect deletion outside the staging tree. The root itself is
 * never deleted.
 *
 * Call at app start and/or delegate start (cheap directory listing;
 * deletion of a few staged text files). Returns how many run
 * directories were deleted. Never throws: a failed delete is skipped
 * and retried on the next prune.
 */
object StagingCleanup {

    const val DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60_000L // 7 days
    const val DEFAULT_MAX_RUNS_PER_SESSION = 5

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
            val sessionCanonical =
                runCatching { session.canonicalFile }.getOrNull() ?: continue
            // A symlinked session dir must not pull deletion outside root.
            if (sessionCanonical.parentFile != root) continue
            val runs = sessionCanonical.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { run ->
                    val runCanonical =
                        runCatching { run.canonicalFile }.getOrNull()
                            ?: return@mapNotNull null
                    if (runCanonical.parentFile != sessionCanonical) {
                        return@mapNotNull null
                    }
                    runCanonical to newestModifiedMs(runCanonical)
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
                val tooOld = maxAgeMs >= 0L && nowMs - newestMs > maxAgeMs
                val overCap = if (path in heldBack) {
                    false
                } else {
                    val index = capIndex++
                    maxRunsPerSession >= 0 && index >= maxRunsPerSession
                }
                if ((tooOld || overCap) &&
                    runCatching { runCanonical.deleteRecursively() }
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

    private fun canonicalPaths(dirs: Set<File>): Set<String> =
        dirs.mapNotNullTo(mutableSetOf()) { dir ->
            runCatching { dir.canonicalFile.path }.getOrNull()
        }

    /**
     * Newest mtime in the run tree. A running batch's run-dir mtime
     * stops advancing once slice dirs exist, but staged writes and
     * merges keep touching files inside; age/order must use those.
     */
    private fun newestModifiedMs(runDir: File): Long {
        var newest = runDir.lastModified()
        runCatching {
            runDir.walkTopDown().forEach { file ->
                val modified = file.lastModified()
                if (modified > newest) newest = modified
            }
        }
        return newest
    }
}
