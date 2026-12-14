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
 * (by last-modified time), and each session keeps at most
 * [maxRunsPerSession] newest runs regardless of age. Empty session
 * directories are removed. Only direct children of session directories
 * directly under [stagingRoot] are ever deleted, canonical-path checked
 * so a symlinked run/session can never redirect deletion outside the
 * staging tree. The root itself is never deleted.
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
    ): Int {
        val root = runCatching { stagingRoot.canonicalFile }.getOrNull()
            ?: return 0
        if (!root.isDirectory) return 0
        var deleted = 0
        val sessions = root.listFiles()?.filter { it.isDirectory } ?: return 0
        for (session in sessions) {
            val sessionCanonical =
                runCatching { session.canonicalFile }.getOrNull() ?: continue
            // A symlinked session dir must not pull deletion outside root.
            if (sessionCanonical.parentFile != root) continue
            val runs = sessionCanonical.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?: continue
            runs.forEachIndexed { index, run ->
                val runCanonical =
                    runCatching { run.canonicalFile }.getOrNull() ?: return@forEachIndexed
                if (runCanonical.parentFile != sessionCanonical) {
                    return@forEachIndexed
                }
                val tooOld = maxAgeMs >= 0L &&
                    nowMs - runCanonical.lastModified() > maxAgeMs
                val overCap = maxRunsPerSession >= 0 && index >= maxRunsPerSession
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
}
