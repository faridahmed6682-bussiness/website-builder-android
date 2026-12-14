package com.farid.websitebuilder.browser

import android.content.Context

/**
 * Approvals history (owner order, Muse-style): every direct
 * connection / always-allow decision is recorded per signed-in uid
 * and shown newest-first, e.g.
 * "Direct connection to ::ffff:127.0.0.1 — Site always allowed · now".
 * History is display/audit only; the standing allowance itself lives
 * in [AllowedSites]. Revoking there stops future always-allowed use.
 */
class ApprovalsHistory(context: Context, uid: String) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val key = KEY_PREFIX + uid.ifBlank { "local" }

    data class Entry(
        val origin: String,
        val label: String,
        val alwaysAllowed: Boolean,
        val atMs: Long,
    ) {
        fun display(nowMs: Long): String =
            "$label\n${if (alwaysAllowed) "Site always allowed" else "Allowed once"} · ${relative(nowMs, atMs)}"
    }

    fun list(): List<Entry> = synchronized(LOCK) {
        (prefs.getString(key, null) ?: "").lineSequence()
            .mapNotNull { decode(it) }.toList()
    }

    fun record(origin: String, label: String, alwaysAllowed: Boolean, atMs: Long = System.currentTimeMillis()) {
        val cleanOrigin = origin.trim().take(300)
        if (cleanOrigin.isEmpty()) return
        synchronized(LOCK) {
            val existing = list()
            val newest = existing.firstOrNull()
            if (newest != null && newest.origin == cleanOrigin &&
                newest.alwaysAllowed == alwaysAllowed &&
                atMs - newest.atMs in 0 until 60_000
            ) return
            val next = (listOf(Entry(cleanOrigin, label.trim().take(200), alwaysAllowed, atMs)) + existing)
                .take(MAX_ENTRIES)
            prefs.edit().putString(key, next.joinToString("\n") { encode(it) }).commit()
        }
    }

    fun clear(): Boolean = synchronized(LOCK) { prefs.edit().remove(key).commit() }

    companion object {
        private val LOCK = Any()
        private const val PREFS = "browser_approvals_history"
        private const val KEY_PREFIX = "history_"
        const val MAX_ENTRIES = 100

        internal fun encode(e: Entry): String =
            listOf(e.atMs.toString(), if (e.alwaysAllowed) "1" else "0",
                e.origin.replace("\t", " ").replace("\n", " ").replace("\r", " "),
                e.label.replace("\t", " ").replace("\n", " ").replace("\r", " ")).joinToString("\t")

        internal fun decode(line: String): Entry? {
            val p = line.split("\t")
            if (p.size != 4) return null
            val at = p[0].toLongOrNull() ?: return null
            if (p[2].isBlank()) return null
            return Entry(p[2], p[3], p[1] == "1", at)
        }

        internal fun relative(nowMs: Long, atMs: Long): String {
            val diff = (nowMs - atMs).coerceAtLeast(0)
            return when {
                diff < 60_000 -> "now"
                diff < 3_600_000 -> "${diff / 60_000}m ago"
                diff < 86_400_000 -> "${diff / 3_600_000}h ago"
                else -> "${diff / 86_400_000}d ago"
            }
        }

        /** "Direct connection to <host>" label for a loopback origin. */
        internal fun directLabel(origin: String): String {
            val host = origin.substringAfter("://").substringBefore("/")
            return "Direct connection to $host"
        }
    }
}
