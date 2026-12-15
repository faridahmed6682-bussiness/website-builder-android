package com.farid.websitebuilder.core

/**
 * Key shapes every redactor in the app must know, in ONE place so
 * the per-surface pattern lists (AgentToolPolicy, GitHubFence,
 * MemoryTools, ActivityFeed scrub) cannot drift apart again:
 *
 *  - Gemini `AQ.…` keys (the newer Gemini API-key shape, alongside
 *    the older `AIza…` shape each list already had).
 *  - Jina AI `jina_…` keys (the optional web-reader key this app
 *    itself stores, see KeyCodec.detectProvider).
 *
 * Bare shape only: no assignment context is needed, so a key echoed
 * alone in a tool result, file, issue or console line is still
 * caught — including glued to a preceding word character, like
 * the `AIza…` patterns in each list (no word boundary: a missed
 * key is worse than masking part of a lookalike identifier).
 * Pure Kotlin, no Android deps, so JVM unit tests exercise the
 * exact patterns.
 */
internal object SecretShapes {

    val GEMINI_AQ_KEY: Regex = Regex("""AQ\.[A-Za-z0-9_-]{10,}""")

    val JINA_KEY: Regex = Regex("""jina_[A-Za-z0-9_-]{10,}""")

    /** Every shared shape; append to a surface's own pattern list. */
    val ALL: List<Regex> = listOf(GEMINI_AQ_KEY, JINA_KEY)
}
