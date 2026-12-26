package com.farid.websitebuilder.features

import kotlin.coroutines.cancellation.CancellationException

/**
 * Broadcast / compare core logic.
 *
 * One prompt is sent to 2-4 user-chosen targets (models, the user's own
 * signed-in accounts, or API-key lanes) and the answers are compared
 * side by side. This is a comparison feature only: it never rotates
 * accounts/Gmails to evade a limit and never proxies traffic. When an
 * account's own limit ends, that target simply reports its error and
 * the user may pick an API-key target instead.
 *
 * Pure Kotlin stdlib, no Android APIs, no org.json — JVM unit-testable.
 * The actual network send is injected as [BroadcastCompare.runBroadcast]'s
 * sender lambda by the UI layer.
 */

/** What kind of destination a broadcast target is. [labelBn] is UI-facing. */
enum class BroadcastKind(val labelBn: String) {
    MODEL("মডেল"),
    ACCOUNT("অ্যাকাউন্ট"),
    API_KEY("API কী"),
}

/** One destination the prompt is broadcast to. */
data class BroadcastTarget(
    val id: String,
    val label: String,
    val kind: BroadcastKind = BroadcastKind.MODEL,
)

/** The outcome for one target. [error] is non-null only when [ok] is false. */
data class BroadcastResult(
    val targetId: String,
    val label: String,
    val text: String,
    val ok: Boolean,
    val error: String?,
    val latencyMs: Long,
)

/** Result of validating/cleaning a target list before a broadcast. */
data class BroadcastValidation(
    val ok: Boolean,
    /** Bengali, UI-facing; null when [ok]. */
    val errorBn: String?,
    /** Cleaned targets (trimmed, blanks dropped, deduped by id). */
    val targets: List<BroadcastTarget>,
)

/** Side-by-side comparison of a finished broadcast. */
data class CompareSummary(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
    /** Longest successful answer, or null when none succeeded. */
    val longest: BroadcastResult?,
    /** Shortest successful answer, or null when none succeeded. */
    val shortest: BroadcastResult?,
    /** Fastest successful answer, or null when none succeeded. */
    val fastest: BroadcastResult?,
    /** True when every successful answer is the same after normalising. */
    val allSame: Boolean,
    /** Average character count of successful answers (0 when none). */
    val averageChars: Int,
    /** Bengali, UI-facing note on how much the answers agree. */
    val agreementNoteBn: String,
)

object BroadcastCompare {

    const val MIN_TARGETS = 2
    const val MAX_TARGETS = 4
    const val MAX_PROMPT_CHARS = 8_000
    const val MAX_LABEL_CHARS = 80

    /** Targets with a longer id are dropped by [validateTargets]. */
    const val MAX_ID_CHARS = 128

    /** Per-target error text is capped to this many characters. */
    const val MAX_ERROR_CHARS = 300

    /** Per-target answer text is capped to this many characters. */
    const val MAX_ANSWER_CHARS = 100_000

    /**
     * Clean and validate a chosen target list: trims ids/labels, drops
     * blank or over-[MAX_ID_CHARS] ids (dropped, never truncated, so
     * distinct ids cannot collide), dedupes by id (first occurrence
     * wins, order kept), caps label length, then requires
     * [MIN_TARGETS]..[MAX_TARGETS].
     */
    fun validateTargets(targets: List<BroadcastTarget>): BroadcastValidation {
        val seen = HashSet<String>()
        val cleaned = ArrayList<BroadcastTarget>()
        for (raw in targets) {
            val id = raw.id.trim()
            if (id.isEmpty() || id.length > MAX_ID_CHARS) continue
            if (!seen.add(id)) continue
            val label = raw.label.trim().take(MAX_LABEL_CHARS)
                .ifEmpty { id.take(MAX_LABEL_CHARS) }
            cleaned.add(BroadcastTarget(id = id, label = label, kind = raw.kind))
        }
        if (cleaned.size < MIN_TARGETS) {
            return BroadcastValidation(
                ok = false,
                errorBn = "তুলনা করতে কমপক্ষে ${MIN_TARGETS}টি গন্তব্য বেছে নিন।",
                targets = cleaned,
            )
        }
        if (cleaned.size > MAX_TARGETS) {
            return BroadcastValidation(
                ok = false,
                errorBn = "একবারে সর্বোচ্চ ${MAX_TARGETS}টি গন্তব্যে পাঠানো যাবে।",
                targets = cleaned,
            )
        }
        return BroadcastValidation(ok = true, errorBn = null, targets = cleaned)
    }

    /** Trim and cap a prompt to [MAX_PROMPT_CHARS] characters. */
    fun capPrompt(prompt: String): String = prompt.trim().take(MAX_PROMPT_CHARS)

    /**
     * True for cancellation from any layer: the stdlib
     * [CancellationException] directly, and — matched by class name so
     * this file stays stdlib-only — the `java.util.concurrent` /
     * kotlinx-coroutines forms (and subclasses of them).
     */
    private fun isCancellation(e: Throwable): Boolean {
        if (e is CancellationException) return true
        var type: Class<*>? = e.javaClass
        while (type != null) {
            if (type.name == "java.util.concurrent.CancellationException" ||
                type.name == "kotlinx.coroutines.CancellationException"
            ) {
                return true
            }
            type = type.superclass
        }
        return false
    }

    /** Bengali error for an unusable prompt, or null when it can be sent. */
    fun promptErrorBn(prompt: String): String? {
        if (prompt.isBlank()) return "প্রশ্ন লিখুন, তারপর পাঠান।"
        return null
    }

    /**
     * Send [prompt] to each target sequentially via [sender] and collect
     * one [BroadcastResult] per target, in target order.
     *
     * Error isolation: a sender that returns a failure [Result] or throws
     * an [Exception] only fails its own target; the remaining targets
     * still run. Cancellation is never swallowed — a
     * [CancellationException] (thrown, or returned as a failure) is
     * rethrown — and serious [Error]s propagate too. A successful but
     * blank answer counts as a failure ("খালি উত্তর"). Answer text is
     * capped at [MAX_ANSWER_CHARS] and error text at [MAX_ERROR_CHARS].
     *
     * @throws IllegalArgumentException when the prompt is blank or the
     * target list does not validate (see [validateTargets]).
     * [clock] is injectable for tests; latency is clamped to >= 0.
     */
    fun runBroadcast(
        prompt: String,
        targets: List<BroadcastTarget>,
        clock: () -> Long = { System.currentTimeMillis() },
        sender: (target: BroadcastTarget, prompt: String) -> Result<String>,
    ): List<BroadcastResult> {
        promptErrorBn(prompt)?.let { throw IllegalArgumentException(it) }
        val validation = validateTargets(targets)
        if (!validation.ok) {
            throw IllegalArgumentException(validation.errorBn ?: "গন্তব্য ঠিক নেই।")
        }
        val capped = capPrompt(prompt)
        val results = ArrayList<BroadcastResult>(validation.targets.size)
        for (target in validation.targets) {
            val startedAt = clock()
            var text = ""
            var error: String? = null
            try {
                val outcome = sender(target, capped)
                val value = outcome.getOrNull()
                if (value != null) {
                    text = value.take(MAX_ANSWER_CHARS)
                } else {
                    val cause = outcome.exceptionOrNull()
                    if (cause != null && isCancellation(cause)) throw cause
                    error = cause?.message?.trim()?.take(MAX_ERROR_CHARS)
                        ?.takeIf { it.isNotEmpty() }
                        ?: "উত্তর পাওয়া যায়নি।"
                }
            } catch (e: CancellationException) {
                // Cancellation must never be turned into a per-target error.
                throw e
            } catch (e: Exception) {
                if (isCancellation(e)) throw e
                // One target blowing up must not kill the rest.
                error = e.message?.trim()?.take(MAX_ERROR_CHARS)
                    ?.takeIf { it.isNotEmpty() }
                    ?: "উত্তর পাওয়া যায়নি।"
            }
            if (error == null && text.isBlank()) {
                error = "খালি উত্তর এসেছে।"
                text = ""
            }
            val latency = (clock() - startedAt).coerceAtLeast(0L)
            results.add(
                BroadcastResult(
                    targetId = target.id,
                    label = target.label,
                    text = if (error == null) text else "",
                    ok = error == null,
                    error = error,
                    latencyMs = latency,
                ),
            )
        }
        return results
    }

    /** Normalise an answer for agreement comparison. */
    fun normalizeForCompare(text: String): String =
        text.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * Compare finished [results]: longest/shortest/fastest successful
     * answer, success/failure counts, and a Bengali agreement note
     * (all same / a majority agree / all different / none succeeded).
     */
    fun summarize(results: List<BroadcastResult>): CompareSummary {
        val okResults = results.filter { it.ok }
        val failed = results.size - okResults.size
        if (okResults.isEmpty()) {
            return CompareSummary(
                total = results.size,
                succeeded = 0,
                failed = failed,
                longest = null,
                shortest = null,
                fastest = null,
                allSame = false,
                averageChars = 0,
                agreementNoteBn = "কোনো গন্তব্য থেকেই উত্তর আসেনি।",
            )
        }
        val longest = okResults.maxByOrNull { it.text.length }
        val shortest = okResults.minByOrNull { it.text.length }
        val fastest = okResults.minByOrNull { it.latencyMs }
        val average = okResults.sumOf { it.text.length } / okResults.size

        val normalized = okResults.map { normalizeForCompare(it.text) }
        val distinct = normalized.toSet()
        val allSame = distinct.size == 1
        val biggestGroup = normalized.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        val note = when {
            okResults.size == 1 -> "শুধু একটি উত্তর এসেছে, তুলনা করা যাচ্ছে না।"
            allSame -> "সব উত্তর একই রকম।"
            biggestGroup * 2 > okResults.size ->
                "বেশিরভাগ উত্তর ($biggestGroup/${okResults.size}) একই রকম।"
            // e.g. 2 of 4 agree: partial agreement, not "all different".
            biggestGroup >= 2 ->
                "কিছু উত্তর ($biggestGroup/${okResults.size}) একই রকম, বাকিগুলো আলাদা।"
            else -> "উত্তরগুলো একে অপরের থেকে আলাদা।"
        }
        return CompareSummary(
            total = results.size,
            succeeded = okResults.size,
            failed = failed,
            longest = longest,
            shortest = shortest,
            fastest = fastest,
            allSame = allSame,
            averageChars = average,
            agreementNoteBn = note,
        )
    }

    /** Short Bengali summary block for the compare screen. */
    fun formatSummaryBn(summary: CompareSummary): String {
        val lines = ArrayList<String>()
        lines.add("মোট ${summary.total}টির মধ্যে ${summary.succeeded}টি উত্তর এসেছে।")
        if (summary.failed > 0) lines.add("${summary.failed}টি ব্যর্থ হয়েছে।")
        summary.longest?.let {
            lines.add("সবচেয়ে লম্বা উত্তর: ${it.label} (${it.text.length} অক্ষর)")
        }
        summary.shortest?.let {
            if (summary.succeeded > 1) {
                lines.add("সবচেয়ে ছোট উত্তর: ${it.label} (${it.text.length} অক্ষর)")
            }
        }
        summary.fastest?.let {
            lines.add("সবচেয়ে দ্রুত উত্তর: ${it.label} (${it.latencyMs} মিলিসেকেন্ড)")
        }
        lines.add(summary.agreementNoteBn)
        return lines.joinToString("\n")
    }
}
