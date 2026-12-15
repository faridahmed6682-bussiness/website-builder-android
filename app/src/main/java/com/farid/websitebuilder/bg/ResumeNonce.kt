package com.farid.websitebuilder.bg

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Unguessable per-prompt nonce binding a resume tap to a notification
 * THIS app posted.
 *
 * MainActivity is exported (launcher + OAuth redirects), so any app
 * can launch it with `bg_resume_job=true` and a guessed/known
 * `bg_job_id`. Before this, App.handleResumeIntent trusted that flag
 * alone and restarted agent work — including a turn persisted with
 * `preAuthorizedProjectEdits` — with no user tap at all.
 *
 * Now [Notifications.openAppPendingIntent] mints a fresh 256-bit
 * nonce whenever it builds a resume PendingIntent (local resume
 * prompt and interrupted-type push alike: the mint happens app-side
 * at notification-build time, never from sender payload), stores
 * only its SHA-256 hash here, and puts the nonce itself in the
 * FLAG_IMMUTABLE PendingIntent's extras, which no other app can read
 * or forge. App.handleResumeIntent verifies the presented nonce
 * against the stored hashes for that exact job id before touching
 * the checkpoint; a missing/wrong/expired nonce fails closed and
 * does NOT clear the stored hashes, so a forged intent cannot DoS
 * the real prompt.
 *
 * Several hashes per job are kept (capped): a local resume prompt
 * and a push prompt for the same job are different PendingIntents,
 * so minting one must not invalidate the other's tap. Hashes are
 * cleared when a resume succeeds or reaches a terminal state, which
 * makes every outstanding prompt for that job one-shot.
 */
internal object ResumeNonceStore {

    private const val PREFS = "resume_nonces"
    private const val KEY_PREFIX = "nonce_"
    private const val NONCE_BYTES = 32
    private const val MAX_HASHES_PER_JOB = 4
    private const val MAX_JOBS = 64

    /** A prompt tapped long after posting still resumes; beyond this, fail closed. */
    internal const val TTL_MS = 30L * 24 * 60 * 60 * 1000

    private val random = SecureRandom()

    /** Mint + persist a nonce for [jobId]; returns the nonce for the intent extra. */
    fun mint(context: Context, jobId: String?, nowMs: Long = System.currentTimeMillis()): String {
        val bytes = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val nonce = hex(bytes)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = keyFor(jobId)
        // Keep unexpired hashes (other live prompts for this job),
        // newest last, capped so re-posts cannot grow the entry.
        val kept = entries(prefs.getString(key, null))
            .filter { nowMs - it.first in 0..TTL_MS }
            .takeLast(MAX_HASHES_PER_JOB - 1)
        val editor = prefs.edit()
            .putString(key, encode(kept + (nowMs to hash(nonce))))
        // Bound total jobs: drop the oldest entries beyond the cap.
        val all = prefs.all
        if (all.size >= MAX_JOBS && !all.containsKey(key)) {
            all.entries
                .sortedBy { oldestIssuedMs(it.value as? String) }
                .take(all.size - MAX_JOBS + 1)
                .forEach { editor.remove(it.key) }
        }
        // commit(), not apply(): the process may be killed right
        // after the prompt posts, and the tap must still verify
        // after process death / reboot.
        editor.commit()
        return nonce
    }

    /** True only for a nonce this app minted for exactly [jobId], unexpired. */
    fun verify(
        context: Context,
        jobId: String?,
        presented: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (presented.isNullOrBlank()) return false
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(keyFor(jobId), null)
        return matches(stored, presented, nowMs)
    }

    /** One-shot: drop every outstanding prompt nonce for [jobId]. */
    fun clear(context: Context, jobId: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(keyFor(jobId)).commit()
    }

    // ------------------------------------------------------------ pure

    internal fun hash(nonce: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray(Charsets.UTF_8)))

    internal fun encode(entries: List<Pair<Long, String>>): String =
        entries.joinToString("\n") { "${it.first}:${it.second}" }

    internal fun entries(stored: String?): List<Pair<Long, String>> =
        stored?.lineSequence()?.mapNotNull { line ->
            val sep = line.indexOf(':')
            if (sep <= 0) return@mapNotNull null
            val issued = line.substring(0, sep).toLongOrNull()
                ?: return@mapNotNull null
            val hash = line.substring(sep + 1)
            if (hash.isBlank()) null else issued to hash
        }?.toList() ?: emptyList()

    internal fun matches(stored: String?, presented: String?, nowMs: Long): Boolean {
        if (presented.isNullOrBlank()) return false
        val presentedHash = hash(presented).toByteArray(Charsets.UTF_8)
        return entries(stored).any { (issuedMs, storedHash) ->
            nowMs - issuedMs in 0..TTL_MS &&
                MessageDigest.isEqual(
                    storedHash.toByteArray(Charsets.UTF_8), presentedHash,
                )
        }
    }

    private fun oldestIssuedMs(stored: String?): Long =
        entries(stored).minOfOrNull { it.first } ?: 0L

    /** Job ids are arbitrary strings; key by hash so prefs keys stay bounded/safe. */
    private fun keyFor(jobId: String?): String =
        KEY_PREFIX + hash(jobId ?: "")

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xFF
                append(digits[value shr 4])
                append(digits[value and 0x0F])
            }
        }
    }
}
