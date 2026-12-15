package com.farid.websitebuilder.agents

import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

/**
 * Subagent slice engine (R6 §2): the coordinator's one batch tool,
 * `delegate_slices`. Parallelism is an optimisation inside one coordinator
 * turn, never a second conversation — if validation, keys or memory do not
 * allow it, the batch is rejected with reasons and the coordinator does the
 * work serially (site fail-soft, R6 §7).
 *
 * Guarantees:
 *  - 2–6 slices per call; coder write-sets pairwise disjoint after path
 *    canonicalisation (case/alias spellings of one file = overlap).
 *  - `depends_on` must be a DAG; slices run in topological waves, bounded by
 *    a semaphore (default [DEFAULT_MAX_CONCURRENT] = 2, the 4 GB-phone cap).
 *  - `supervisorScope` = Promise.allSettled: one slice failing, timing out or
 *    being stopped never kills its siblings.
 *  - Per-slice timeout by role; timeout is `failed: timeout`, user-stop is
 *    `cancelled`, and the two are never confused (only transient failures and
 *    timeouts are retryable, user-cancel never is).
 *  - Coders write staging only. After each wave the engine merges finished
 *    coder slices sequentially in original slice order via [SliceMerger];
 *    merge is idempotent per delegate call (applied slice ids are ledgered).
 *    Only a slice that ended [StopReason.COMPLETED] is DONE or merged: a
 *    round-cap / loop / error outcome is FAILED, its partial staging is
 *    kept for inspection, and it never counts towards `allDone`. A coder
 *    must write ALL its assigned files, or write none and declare the
 *    exact [NO_CHANGE_NEEDED_MARKER] first summary line; a partial write
 *    set is FAILED ([StopReason.MISSING_ASSIGNED_FILES]), never merged.
 *    Merger reports are intersected with the written set, and a written
 *    file the merger does not account for settles held back.
 *  - One batch token budget ([DEFAULT_BATCH_TOKEN_BUDGET], in+out, retries
 *    included) caps delegate spend; a slice reserves worst-case output
 *    PLUS an estimated input allowance per round before starting (input
 *    re-sent every round is the larger term), reconciles to reported
 *    actuals at settle, and rounds with no reported usage are charged
 *    an estimated per-round floor instead of zero. A retry must fit a
 *    FULL fresh reservation on top of the first attempt's actuals
 *    (M-6). Slices that would start over budget fail without running
 *    instead of draining the key pool.
 *  - Cancelling the calling coroutine cancels every slice, including ones
 *    still queued on the semaphore. [stopSlice] cancels one slice only.
 *  - A slice receives its settled dependencies' results (summary +
 *    merged/held-back files, capped) in its prompt, so the default
 *    build batch planner -> parallel coders -> tester hands work over
 *    instead of each wave starting blind.
 *  - Every batch/slice/merge transition is a [DelegateEvent]: collected
 *    on [DelegateResult.events], streamed to the optional `onEvent`
 *    callback (the wiring layer logs them), and summarised in
 *    [DelegateResult.toCoordinatorText].
 *
 * The engine owns no LLM, key-pool or filesystem policy: the coordinator
 * injects a [SliceRunner] (one subagent loop; the wiring layer pins
 * each parallel coder to a distinct Gmail key group when the pool has
 * one — see Wiring's delegate handler) and a [SliceMerger] (staging →
 * workspace with base-hash hold-back). Persistence (Room
 * runs/slices/events, R6 §5) observes [states] and [DelegateResult].
 */

// ---------------------------------------------------------------------------
// Contract types (the delegate_slices JSON shape, R6 §2.2)
// ---------------------------------------------------------------------------

data class SliceSpec(
    val id: String,
    val role: AgentRole,
    val title: String,
    /**
     * Coder: its disjoint write set. Research/reviewer/tester: files it may read.
     * Planner: empty. Paths are sandbox-relative, `/`-separated.
     */
    val files: List<String> = emptyList(),
    val dependsOn: List<String> = emptyList(),
    val prompt: String,
    val acceptance: String? = null,
    /** Optional per-slice timeout override; clamped to [MAX_TIMEOUT_MS]. */
    val timeoutMs: Long? = null,
)

data class DelegateRequest(
    val goal: String,
    /** Shared contracts every slice sees. ≤ [MAX_ARCHITECTURE_CHARS]. */
    val architecture: String = "",
    val slices: List<SliceSpec>,
)

enum class SliceStatus {
    QUEUED, RUNNING, MERGING, DONE, FAILED, CANCELLED,
    // DEFERRED/INTERRUPTED are never set by this engine; they exist
    // only so persisted/restored rows map through ui/ActivityFeed.
    // Removing them is an integration change (ActivityFeed), L-3.
    DEFERRED, INTERRUPTED;

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == CANCELLED || this == INTERRUPTED
}

enum class StopReason {
    COMPLETED, MAX_ROUNDS, TIMEOUT, CANCELLED, ERROR,
    DEPENDENCY_FAILED, MERGE_ERROR, BUDGET_EXCEEDED,
    /** Coder reported completion but wrote none of its assigned files. */
    NO_FILES_WRITTEN,
    /** Coder reported completion but wrote only some assigned files. */
    MISSING_ASSIGNED_FILES,
}

/** Immutable UI/persistence snapshot of one slice; keyed by stable [id]. */
data class SliceState(
    val id: String,
    val role: AgentRole,
    val title: String,
    val status: SliceStatus = SliceStatus.QUEUED,
    /** Last action line, e.g. current tool or heartbeat detail. */
    val detail: String = "",
    val currentTool: String? = null,
    val filesTotal: Int = 0,
    val filesDone: Int = 0,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val summary: String? = null,
    val error: String? = null,
    val stopReason: StopReason? = null,
    /** Any call for this slice hit a trains-on-prompts lane. */
    val trainsOnPrompts: Boolean = false,
    /**
     * Batch identity (M-5): slice ids are model-chosen and only
     * unique within one batch, so UI rows / stop requests must use
     * [qualifiedId], never the bare [id].
     */
    val batchId: String = "",
    /**
     * Chat (session) this slice belongs to, stamped by the engine /
     * publisher. The activity feed filters on it so one chat's batch
     * never renders in another chat, and persistence keys on it.
     * Blank only for engine-only tests that never publish.
     */
    val sessionId: String = "",
    /**
     * Coder finished running but its staging has NOT merged yet
     * (pass-5 H-1). Status stays RUNNING (non-terminal) while this
     * is true, so per-slice stop, stop-all, the panel stop button
     * and the terminal-linger timer all treat it as live work —
     * a DONE state here let stop-all merge it anyway.
     */
    val mergePending: Boolean = false,
) {
    /** Session/batch-qualified identity: `"<batchId>/<sliceId>"`. */
    val qualifiedId: String get() = if (batchId.isBlank()) id else "$batchId/$id"

    fun elapsedMs(nowMs: Long): Long =
        ((finishedAtMs ?: nowMs) - (startedAtMs ?: nowMs)).coerceAtLeast(0L)
}

data class SliceResult(
    val id: String,
    val role: AgentRole,
    val status: SliceStatus,
    val stopReason: StopReason,
    val summary: String = "",
    /** Staging-relative paths the slice actually wrote (coders). */
    val filesWritten: List<String> = emptyList(),
    /** Files the sequential merge applied to the workspace. */
    val filesMerged: List<String> = emptyList(),
    /** Files held back at merge (base changed meanwhile) — reported, never overwritten. */
    val filesHeldBack: List<String> = emptyList(),
    val error: String? = null,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val elapsedMs: Long = 0L,
    val attempts: Int = 1,
    /** Any call for this slice hit a trains-on-prompts lane. */
    val trainsOnPrompts: Boolean = false,
) {
    /**
     * Fully successful: DONE/COMPLETED with nothing held back at merge.
     * A held-back slice keeps status DONE (part of it merged) but is NOT
     * complete — dependents must not run against the stale workspace
     * copy of a held-back file, and the batch is not all-done.
     */
    val isComplete: Boolean
        get() = status == SliceStatus.DONE &&
            stopReason == StopReason.COMPLETED &&
            filesHeldBack.isEmpty()
}

/** One batch/slice/merge transition, for the activity log. */
enum class DelegateEventKind {
    BATCH_STARTED, BATCH_REJECTED, BATCH_DONE,
    SLICE_STARTED, SLICE_DONE, SLICE_FAILED, SLICE_CANCELLED,
    MERGE_STARTED, MERGE_APPLIED, MERGE_HELD_BACK, MERGE_FAILED,
}

/**
 * Structured delegate log event. [detail] carries slice ids, roles and
 * file paths only — never prompts, summaries or key material — so the
 * wiring layer can log it verbatim.
 */
data class DelegateEvent(
    val kind: DelegateEventKind,
    val sliceId: String? = null,
    val role: AgentRole? = null,
    val detail: String = "",
    val atMs: Long = 0L,
) {
    fun toLogLine(): String = buildString {
        append("delegate ").append(kind.name.lowercase())
        sliceId?.let { append(" slice=").append(it) }
        role?.let { append(" role=").append(it.id) }
        if (detail.isNotBlank()) append(" ").append(detail)
    }
}

data class DelegateResult(
    /** One entry per requested slice, in request order. Empty when rejected. */
    val slices: List<SliceResult>,
    /** Non-empty ⇒ nothing spawned; coordinator falls back to serial work. */
    val validationErrors: List<String> = emptyList(),
    /** Batch/slice/merge log events in emission order. */
    val events: List<DelegateEvent> = emptyList(),
) {
    val rejected: Boolean get() = validationErrors.isNotEmpty()
    val allDone: Boolean
        get() = !rejected && slices.isNotEmpty() && slices.all { it.isComplete }
    val anyDone: Boolean get() = slices.any { it.status == SliceStatus.DONE }

    /** True when any slice call hit a trains-on-prompts lane: label the turn. */
    val trainsOnPrompts: Boolean get() = slices.any { it.trainsOnPrompts }

    /**
     * Coordinator tool-result text, ordered so truncation can
     * never hide the outcome: merge ledger first, then every
     * slice header (status/files/error), and only then the
     * summaries, sharing whatever of [COORDINATOR_TEXT_BUDGET_CHARS]
     * the ledger+headers left over. A full batch is 6 slices x
     * 4,000-char summaries, so summaries-first ordering under a
     * generic tool cap cut the ledger off entirely and the
     * coordinator never learned which files were held back.
     * Oversize summaries are fair-share truncated with an
     * explicit truncation marker, never silently dropped.
     */
    fun toCoordinatorText(): String {
        if (rejected) {
            return "delegate_slices rejected; nothing was run. " +
                "Fix the slices and re-issue delegate_slices, " +
                "or do the work serially:\n" +
                validationErrors.joinToString("\n") { "- $it" }
        }
        // Merge ledger first-class AND first: the coordinator
        // must verify exactly the merged set and finish held-back
        // files itself, never assume the whole batch landed.
        val merged = slices.flatMap { it.filesMerged }.distinct()
        val heldBack = slices.flatMap { it.filesHeldBack }.distinct()
        val ledger = buildString {
            if (merged.isNotEmpty() || heldBack.isNotEmpty()) {
                append("Merged into workspace: $merged")
            }
            if (heldBack.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(
                    "Held back (workspace changed underneath; finish " +
                        "these yourself): $heldBack",
                )
            }
            if (trainsOnPrompts) {
                if (isNotEmpty()) append("\n")
                append(
                    "Note: at least one slice ran on a " +
                        "trains-on-prompts lane.",
                )
            }
        }
        val headers = slices.joinToString("\n") { s ->
            buildString {
                append("[${s.id}] ${s.role.id} ${s.status.name.lowercase()}")
                append(" (${s.stopReason.name.lowercase()})")
                if (s.filesMerged.isNotEmpty()) append(" merged=${s.filesMerged}")
                else if (s.filesWritten.isNotEmpty()) append(" wrote=${s.filesWritten}")
                if (s.filesHeldBack.isNotEmpty()) append(" held_back=${s.filesHeldBack}")
                // Bounded: an unbounded provider error must not
                // push the summaries (or later headers) off-wire.
                s.error?.let { append(" error=${it.take(500)}") }
            }
        }
        val head = listOf(ledger, headers)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val entries = slices.filter { it.summary.isNotBlank() }
        if (entries.isEmpty()) return head
        val section = "\nSummaries:\n"
        val prefixes = entries.map { "[${it.id}] " }
        // Reserve the truncation marker for every entry up front
        // so the budgeted total below is a hard bound, not a
        // hope; unused reservation just leaves slack.
        val markerReserve = entries.size * summaryTruncationMarker().length
        var remaining = COORDINATOR_TEXT_BUDGET_CHARS -
            head.length - section.length -
            prefixes.sumOf { it.length + 1 } - markerReserve
        if (remaining <= 0) {
            return head +
                "\nSummaries omitted: ledger/headers filled the " +
                "coordinator budget."
        }
        // Fair-share (water-filling) allocation: short summaries
        // keep their whole text and hand their unused share to
        // the long ones, so no slice starves behind an earlier
        // slice's 4,000 chars.
        val allocations = IntArray(entries.size)
        val pending = entries.indices.toMutableList()
        while (remaining > 0 && pending.isNotEmpty()) {
            val share = (remaining / pending.size).coerceAtLeast(1)
            for (i in pending.toList()) {
                if (remaining <= 0) break
                val need = entries[i].summary.length - allocations[i]
                val grant = minOf(need, share, remaining)
                allocations[i] += grant
                remaining -= grant
                if (allocations[i] >= entries[i].summary.length) {
                    pending.remove(i)
                }
            }
        }
        val body = entries.indices.joinToString("\n") { i ->
            val summary = entries[i].summary
            buildString {
                append(prefixes[i])
                append(summary.take(allocations[i]))
                if (allocations[i] < summary.length) {
                    append(summaryTruncationMarker())
                }
            }
        }
        return head + section + body
    }

    private fun summaryTruncationMarker(): String =
        "\n  …[summary truncated to fit the coordinator budget]"

    companion object {
        /**
         * Hard budget for [toCoordinatorText]: 6 slices x 4,000
         * summary chars (24,000) + 2,000 for the ledger/headers.
         * AgentEngine.toolResultCap gives delegate_slices a
         * 28,000 wire cap so this text (plus the wiring's
         * staging line) reaches the coordinator whole.
         */
        const val COORDINATOR_TEXT_BUDGET_CHARS = 26_000
    }
}

// ---------------------------------------------------------------------------
// Injected collaborators
// ---------------------------------------------------------------------------

/** Everything one subagent loop needs; built by the engine per attempt. */
class SliceContext internal constructor(
    val request: DelegateRequest,
    /** Slice with canonicalised file paths. */
    val slice: SliceSpec,
    val systemPrompt: String,
    /** `filesDir/staging/<runId>/<sliceId>` when the caller provides one. */
    val stagingDir: File?,
    val attempt: Int,
    /**
     * Settled `depends_on` results (planner plan / coder merge
     * outcome), already folded into [systemPrompt] by the engine;
     * exposed for runners/tests that want it separately.
     */
    val dependencyContext: String = "",
    private val progress: (
        detail: String, currentTool: String?, filesDone: Int?,
        trainsOnPrompts: Boolean,
        tokensIn: Int?, tokensOut: Int?,
        roundsRun: Int?, roundsWithUsage: Int?,
    ) -> Unit,
) {
    val role: AgentRole get() = slice.role

    /** Tool gate the runner's dispatcher must consult before executing. */
    fun isToolAllowed(toolName: String): Boolean = isToolAllowed(slice.role, toolName)

    /**
     * Write gate for coders: [path] must canonicalise inside this slice's
     * assigned file set. Returns the ASSIGNED spelling (never the
     * model-typed casing, which would stage/merge a case-variant duplicate
     * and miss the base-hash hold-back), or null to refuse.
     */
    fun allowedWritePath(path: String): String? {
        if (!slice.role.writesAllowed) return null
        val canonical = canonicalisePath(path) ?: return null
        return slice.files.firstOrNull { it.equals(canonical, ignoreCase = true) }
    }

    /**
     * Read scope, enforced by the runner's tool dispatcher for
     * read_file / list_files / search_files:
     *  - coder/reviewer/tester: only their assigned [SliceSpec.files] (a
     *    reviewer with no files assigned reads nothing; assign the files
     *    to review/test);
     *  - research: any project path (wide read is explicit for this role —
     *    it is how it investigates; the trains-on-prompts label still
     *    applies via [SliceOutcome.trainsOnPrompts]);
     *  - planner: nothing.
     * List/search results must be filtered through this per entry path, so
     * a coder never even sees sibling file names or match lines.
     */
    fun isPathReadable(path: String): Boolean {
        val canonical = canonicalisePath(path) ?: return false
        return when (slice.role) {
            AgentRole.RESEARCH -> true
            AgentRole.CODER, AgentRole.REVIEWER, AgentRole.TESTER ->
                slice.files.any { it.equals(canonical, ignoreCase = true) }
            AgentRole.PLANNER -> false
        }
    }

    /**
     * Assigned-spelling read path for coder/reviewer/tester, the canonical path
     * for research, or null to refuse the read.
     */
    fun allowedReadPath(path: String): String? {
        val canonical = canonicalisePath(path) ?: return null
        return when (slice.role) {
            AgentRole.RESEARCH -> canonical
            AgentRole.CODER, AgentRole.REVIEWER, AgentRole.TESTER ->
                slice.files.firstOrNull { it.equals(canonical, ignoreCase = true) }
            AgentRole.PLANNER -> null
        }
    }

    /**
     * Progress at round/tool boundaries only — never per token
     * (R6 §2.3). Report [trainsOnPrompts] as soon as a round returns
     * from a trains lane (M-4) — ideally before/at send via the
     * Router attempt callback (pass-5 M-1) — and report cumulative
     * attempt [tokensIn]/[tokensOut]/[roundsRun]/[roundsWithUsage]
     * after every round: if the slice is then stopped/times out
     * mid-call, the label AND the spend are already in the engine
     * ledger instead of being lost with the never-returned outcome
     * (which released the whole budget reservation uncharged).
     * Token/round values are cumulative for THIS attempt.
     */
    fun reportProgress(
        detail: String,
        currentTool: String? = null,
        filesDone: Int? = null,
        trainsOnPrompts: Boolean = false,
        tokensIn: Int? = null,
        tokensOut: Int? = null,
        roundsRun: Int? = null,
        roundsWithUsage: Int? = null,
    ) = progress(
        detail, currentTool, filesDone, trainsOnPrompts,
        tokensIn, tokensOut, roundsRun, roundsWithUsage,
    )
}

data class SliceOutcome(
    val summary: String,
    val filesWritten: List<String> = emptyList(),
    /** Reported usage; 0+0 means "provider reported none" (floored). */
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val stopReason: StopReason = StopReason.COMPLETED,
    /** Runner MUST set this when any routed call trains on prompts. */
    val trainsOnPrompts: Boolean = false,
    /**
     * Coder verified its assigned files need no change (M-8): settles
     * DONE with zero writes instead of NO_FILES_WRITTEN. The engine
     * also accepts the [NO_CHANGE_NEEDED_MARKER] summary marker the
     * coder prompt documents, for runners that only pass text back.
     */
    val noChangeNeeded: Boolean = false,
    /** Rounds actually run / rounds that reported usage (M-6 floor). */
    val roundsRun: Int = 0,
    val roundsWithUsage: Int = 0,
)

/** Summary marker a coder uses to declare "verified, no change" (M-8). */
const val NO_CHANGE_NEEDED_MARKER = "NO_CHANGE_NEEDED"

/**
 * Throw for a retryable failure (429 / 5xx / zero output): retried once,
 * after backoff, inside the same slice timeout + batch token budget.
 * Carry the tokens already spent so the retry is charged for them.
 */
class TransientSliceException(
    message: String,
    cause: Throwable? = null,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val trainsOnPrompts: Boolean = false,
    val roundsRun: Int = 0,
    val roundsWithUsage: Int = 0,
) : Exception(message, cause)

/**
 * Non-retryable runner failure carrying what the attempt already
 * spent / sent (M-4): a bare rethrow from the runner discarded
 * accumulated tokens and the trains-on-prompts label from earlier
 * rounds. Runners should wrap every non-cancellation exit in this
 * (or [TransientSliceException] when retryable).
 */
class SliceFailureException(
    message: String,
    cause: Throwable? = null,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val trainsOnPrompts: Boolean = false,
    val filesWritten: List<String> = emptyList(),
    val roundsRun: Int = 0,
    val roundsWithUsage: Int = 0,
) : Exception(message, cause)

/**
 * Runs one subagent to completion. Implementations normally share the
 * coordinator's Router/key pool; the wiring layer additionally pins
 * each parallel coder to a distinct Gmail key group (first key tried,
 * failover still rotates) when the pool has enough groups. The pool's
 * RPM/daily caps at send time remain the authority that keeps any
 * sharing safe. Honour coroutine cancellation by cancelling the HTTP call, gate
 * every tool through [SliceContext.isToolAllowed] plus
 * [SliceContext.allowedWritePath] / [SliceContext.isPathReadable], set
 * [SliceOutcome.trainsOnPrompts] from the routed result, and throw
 * [TransientSliceException] only for failures worth one retry.
 */
fun interface SliceRunner {
    suspend fun run(context: SliceContext): SliceOutcome
}

data class MergeOutcome(
    val applied: List<String> = emptyList(),
    val heldBack: List<String> = emptyList(),
)

/**
 * Applies one finished coder slice's staging files to the workspace.
 * Called sequentially, in slice order, never concurrently. Must write each
 * file atomically (tmp + rename), hold back files whose current hash differs
 * from the slice-start base hash, and stop between files when cancelled —
 * never mid-file (R6 §6).
 *
 * Implementations SHOULD override the three-arg [merge] and call
 * `onApplied(path)` immediately after each file lands (pass-5 M-2):
 * if cancellation then arrives, the engine settles with the true
 * applied/held-back split instead of reporting every written file
 * held back. The default delegates to the two-arg form, so existing
 * SAM-lambda mergers keep working (with the old all-held-back
 * report on a cancelled merge until they adopt the callback).
 */
fun interface SliceMerger {
    suspend fun merge(slice: SliceSpec, result: SliceResult): MergeOutcome

    suspend fun merge(
        slice: SliceSpec,
        result: SliceResult,
        onApplied: (String) -> Unit,
    ): MergeOutcome = merge(slice, result)
}

/** One round's usage accounting (pass-5 M-3); see [accountUsageRound]. */
data class UsageRoundAccounting(
    val tokensIn: Int,
    val tokensOut: Int,
    /** True only when the provider reported a usable token count. */
    val hasUsage: Boolean,
)

/**
 * Account one routed round's usage (pass-5 M-3). A usage object
 * that is present but empty (`"usage": {}`), all-zero, or carries
 * only `total_tokens` must not count as a usage-reporting round
 * while contributing 0 tokens — that evaded the per-round floor.
 * Split counts win when present; a total-only report is charged
 * as input; no usable count ⇒ [UsageRoundAccounting.hasUsage]
 * false, so the engine floors the round.
 */
/**
 * Per-report token clamp (slice K): a provider/lane reporting
 * Int.MAX_VALUE (or a runner summing rounds in Int until it wraps
 * negative) must not overflow the batch ledger into a negative
 * spend that bypasses the budget. No real round reports more
 * than this; anything above is a broken/hostile report and is
 * charged at the cap, which still blows any sane batch budget.
 */
const val MAX_REPORTED_TOKENS = 10_000_000

/** Clamp one reported token count into [0, MAX_REPORTED_TOKENS]. */
internal fun clampReportedTokens(value: Int): Int =
    value.coerceIn(0, MAX_REPORTED_TOKENS)

/** Saturating token addition via Long: never wraps negative. */
internal fun saturatingAddTokens(a: Int, b: Int): Int =
    (a.toLong() + b.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

/** Saturating Long addition for budget projection. */
internal fun saturatingAddLong(a: Long, b: Long): Long = when {
    b > 0L && a > Long.MAX_VALUE - b -> Long.MAX_VALUE
    b < 0L && a < Long.MIN_VALUE - b -> Long.MIN_VALUE
    else -> a + b
}

fun accountUsageRound(
    promptTokens: Int?,
    completionTokens: Int?,
    totalTokens: Int?,
): UsageRoundAccounting {
    val prompt = promptTokens?.let { clampReportedTokens(it) }
    val completion = completionTokens?.let { clampReportedTokens(it) }
    val total = totalTokens?.let { clampReportedTokens(it) }
    if ((prompt ?: 0).toLong() + (completion ?: 0).toLong() > 0L) {
        return UsageRoundAccounting(prompt ?: 0, completion ?: 0, true)
    }
    if ((total ?: 0) > 0) {
        return UsageRoundAccounting(total ?: 0, 0, true)
    }
    // Fields present but all zero/null: no usable report.
    return UsageRoundAccounting(0, 0, false)
}

/**
 * Trains-on-prompts label carried by a runner/Router exception
 * (pass-5 M-1): `PartialStreamException` / `NoProviderAvailableException`
 * expose a `trainsOnPrompts` property, but a bare rethrow through
 * the runner discarded it. Read it (and the cause chain) without
 * an agents→net dependency. Never throws.
 */
internal fun trainsOnPromptsFromThrowable(error: Throwable?): Boolean {
    var current = error
    var depth = 0
    while (current != null && depth < 8) {
        val carried = runCatching {
            current.javaClass.getMethod("getTrainsOnPrompts")
                .invoke(current) as? Boolean
        }.getOrNull()
        if (carried == true) return true
        current = current.cause
        depth++
    }
    return false
}

// ---------------------------------------------------------------------------
// Validation (deterministic, cheap, before anything spawns — R6 §2.2)
// ---------------------------------------------------------------------------

/**
 * Delegate caps — the single source of truth. The advertised
 * `delegate_slices` schema (chat/ToolDefs) and the wiring parser read
 * these same constants, so schema, parser and engine validation can
 * never drift apart again (the tester-role / 1-8-slices mismatch).
 */
const val MIN_SLICES = 2
const val MAX_SLICES = 6
const val MAX_GOAL_CHARS = 4_000
const val MAX_ARCHITECTURE_CHARS = 2_000
const val MAX_SLICE_PROMPT_CHARS = 4_000
const val MAX_SLICE_TITLE_CHARS = 120
const val MAX_SLICE_ID_CHARS = 64
const val MAX_ACCEPTANCE_CHARS = 1_000
const val MAX_FILES_PER_SLICE = 20
const val MAX_FILE_PATH_CHARS = 512
const val MAX_DEPENDS_ON = MAX_SLICES - 1
const val MAX_SUMMARY_CHARS = 4_000
const val MAX_DEPENDENCY_CONTEXT_CHARS = 6_000
const val MAX_TIMEOUT_MS = 180_000L
private val SLICE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
const val DEFAULT_MAX_CONCURRENT = 2

/**
 * Default per-batch token budget (in+out). A coder slice reserves
 * 8 rounds x (8k output + [ESTIMATED_INPUT_TOKENS_PER_ROUND] input)
 * = 160k, so the budget admits the site's parallel-coder shape
 * (planner + up to 4 coders + tester, reservations reconciled to
 * actual spend as slices settle) instead of budget-failing the
 * third/fourth coder of a default build batch. A retry must fit a
 * full fresh reservation on top of the first attempt's actuals.
 * Wave width stays [DEFAULT_MAX_CONCURRENT] (phone + provider lane
 * caps); the budget is per batch, not a per-turn spend guard — the
 * coordinator could always call delegate again.
 */
const val DEFAULT_BATCH_TOKEN_BUDGET = 640_000L

/**
 * Estimated input tokens charged per round in a slice's reservation.
 * The slice wire (system prompt + slice prompt + tool results) is
 * re-sent every round and grows as tool results accumulate, so
 * reserving output alone understated a coder's spend several-fold.
 * 12k/round is a mid-wire estimate (the coordinator caps the wire
 * well above this; a slice that actually spends more is reconciled
 * to its reported actuals at settle and blocks later waves/retries).
 */
const val ESTIMATED_INPUT_TOKENS_PER_ROUND = 12_000

/**
 * Floor charged (as input) per round that reports no usage: some
 * providers/lanes return no usage object, and counting that as
 * zero fully released the reservation, letting later waves start
 * uncharged. See [unknownUsageFloorTokens].
 */
const val UNKNOWN_USAGE_FLOOR_TOKENS = ESTIMATED_INPUT_TOKENS_PER_ROUND

/** Runner-reported round counts are clamped to this (slice K). */
const val MAX_REPORTED_ROUNDS = 64

/** Worst-case reservation for one slice: output + estimated input. */
internal fun sliceTokenReservation(role: AgentRole): Long =
    role.maxRounds.toLong() *
        (role.maxOutputTokens.toLong() + ESTIMATED_INPUT_TOKENS_PER_ROUND)

/**
 * Pre-retry budget check (M-6). [ledger] holds settled actuals +
 * active reservations including this slice's own [reservation].
 * The retry is a FRESH attempt that can spend up to a whole new
 * reservation, so it is projected at full reservation on top of
 * the first attempt's [actualSpent] — projecting only the unspent
 * remainder let a 150k-of-160k first attempt retry and spend
 * another ~150k past the documented batch cap.
 */
internal fun retryExceedsBudget(
    ledger: Long,
    reservation: Long,
    actualSpent: Long,
    budget: Long,
): Boolean {
    if (budget <= 0L) return false
    // Saturating: a clamped-but-huge actualSpent must read as
    // over budget, never wrap the projection negative.
    val settled = saturatingAddLong(ledger, -reservation)
        .coerceAtLeast(0L)
    val projected = saturatingAddLong(
        saturatingAddLong(settled, actualSpent.coerceAtLeast(0L)),
        reservation.coerceAtLeast(0L),
    )
    return projected > budget
}

/**
 * Estimated input floor for rounds that reported no usage (M-6):
 * charged per missing round, not per attempt — an 8-round attempt
 * with usage on one round (or 1 token total) was previously
 * charged almost nothing. Legacy runners reporting no round
 * counts ([roundsRun] = 0) keep the old behaviour: one round's
 * floor when total usage is zero, none otherwise.
 */
internal fun unknownUsageFloorTokens(
    reportedTotal: Int,
    roundsRun: Int,
    roundsWithUsage: Int,
): Int {
    if (roundsRun <= 0) {
        return if (reportedTotal == 0) UNKNOWN_USAGE_FLOOR_TOKENS else 0
    }
    // Rounds are runner-reported too: clamp before multiplying
    // so a bogus Int.MAX_VALUE round count cannot overflow the
    // floor negative (no role runs anywhere near this many).
    val rounds = roundsRun.coerceAtMost(MAX_REPORTED_ROUNDS)
    val missing = (rounds - roundsWithUsage.coerceIn(0, rounds))
        .coerceAtLeast(0)
    return (missing.toLong() * UNKNOWN_USAGE_FLOOR_TOKENS)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/** Base delay before the single transient retry (+ up to 1 s jitter). */
const val DEFAULT_RETRY_BACKOFF_MS = 2_000L

/**
 * Canonical sandbox-relative path, or null when the path is unsafe:
 * absolute, drive-qualified, escaping via `..`, empty, or containing NUL.
 * Collapses `.`/`..` segments and duplicate separators; `\` becomes `/`.
 */
fun canonicalisePath(raw: String): String? {
    if (raw.isBlank() || raw.contains('\u0000')) return null
    val unified = raw.trim().replace('\\', '/')
    if (unified.startsWith("/") || unified.matches(Regex("^[A-Za-z]:.*"))) return null
    val out = ArrayDeque<String>()
    for (segment in unified.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (out.isEmpty()) return null else out.removeLast()
            else -> out.addLast(segment)
        }
    }
    return out.joinToString("/").ifEmpty { null }
}

data class ValidationResult(
    val errors: List<String>,
    /** Request with canonicalised paths; only meaningful when [errors] is empty. */
    val normalised: DelegateRequest,
)

/** Pure validation; also usable by the coordinator before it calls the tool. */
fun validateDelegateRequest(request: DelegateRequest): ValidationResult {
    val errors = mutableListOf<String>()
    if (request.goal.isBlank()) errors += "goal is blank"
    if (request.goal.length > MAX_GOAL_CHARS) {
        errors += "goal is ${request.goal.length} chars (max $MAX_GOAL_CHARS)"
    }
    if (request.architecture.length > MAX_ARCHITECTURE_CHARS) {
        errors += "architecture is ${request.architecture.length} chars (max $MAX_ARCHITECTURE_CHARS)"
    }
    if (request.slices.size !in MIN_SLICES..MAX_SLICES) {
        errors += "need $MIN_SLICES-$MAX_SLICES slices, got ${request.slices.size} " +
            "(1 slice = do it inline; >$MAX_SLICES = regroup)"
    }

    val ids = request.slices.map { it.id.trim() }
    ids.filter { it.isBlank() }.forEach { errors += "a slice id is blank" }
    // Slice ids become staging folder names (File(stagingRoot, slice.id)):
    // a model-supplied id like "../../x" must never be a path (audit A5).
    ids.filter { it.isNotBlank() && !SLICE_ID.matches(it) }.forEach {
        errors += "slice id '$it' is invalid (letters, digits, '-' and '_' only)"
    }
    ids.groupBy { it }.filterValues { it.size > 1 }.keys
        .forEach { errors += "duplicate slice id '$it'" }
    val knownIds = ids.toSet()

    val normalisedSlices = request.slices.map { slice ->
        val label = "slice '${slice.id.ifBlank { "?" }}'"
        if (slice.title.isBlank()) errors += "$label: title is blank"
        if (slice.title.trim().length > MAX_SLICE_TITLE_CHARS) {
            errors += "$label: title is ${slice.title.trim().length} chars " +
                "(max $MAX_SLICE_TITLE_CHARS)"
        }
        if (slice.prompt.isBlank()) errors += "$label: prompt is blank"
        if (slice.prompt.length > MAX_SLICE_PROMPT_CHARS) {
            errors += "$label: prompt is ${slice.prompt.length} chars (max $MAX_SLICE_PROMPT_CHARS)"
        }
        // Acceptance is interpolated into every slice system prompt.
        val acceptanceChars = slice.acceptance?.trim()?.length ?: 0
        if (acceptanceChars > MAX_ACCEPTANCE_CHARS) {
            errors += "$label: acceptance is $acceptanceChars chars " +
                "(max $MAX_ACCEPTANCE_CHARS)"
        }
        if (slice.files.size > MAX_FILES_PER_SLICE) {
            errors += "$label: ${slice.files.size} files listed " +
                "(max $MAX_FILES_PER_SLICE per slice)"
        }
        slice.files.filter { it.length > MAX_FILE_PATH_CHARS }.forEach {
            errors += "$label: file path is ${it.length} chars " +
                "(max $MAX_FILE_PATH_CHARS)"
        }
        if (slice.dependsOn.size > MAX_DEPENDS_ON) {
            errors += "$label: ${slice.dependsOn.size} dependencies " +
                "(max $MAX_DEPENDS_ON)"
        }
        slice.timeoutMs?.let {
            if (it <= 0) errors += "$label: timeoutMs must be positive"
        }
        val canonicalFiles = slice.files.map { path ->
            canonicalisePath(path).also {
                if (it == null) errors += "$label: unsafe or empty file path '$path'"
            }
        }.filterNotNull()
        canonicalFiles.groupBy { it.lowercase() }.filterValues { it.size > 1 }.keys
            .forEach { errors += "$label: file '$it' listed more than once" }
        if (slice.role.writesAllowed && canonicalFiles.isEmpty()) {
            errors += "$label: coder slice needs a non-empty file set; " +
                "re-issue delegate_slices with explicit slices and " +
                "disjoint assigned files for every coder " +
                "(omo_coordinate cannot assign files)"
        }
        if (slice.role == AgentRole.TESTER && canonicalFiles.isEmpty()) {
            errors += "$label: tester slice needs the files to verify; " +
                "re-issue delegate_slices assigning the tester the " +
                "merged coder files (coder write sets disjoint), " +
                "depends_on the coders"
        }
        if (slice.role == AgentRole.PLANNER && canonicalFiles.isNotEmpty()) {
            errors += "$label: planner slice takes no files"
        }
        val trimmedDeps = slice.dependsOn.map { it.trim() }
            .filter { it.isNotEmpty() }.distinct()
        trimmedDeps.forEach { dep ->
            when {
                dep == slice.id.trim() -> errors += "$label: depends on itself"
                dep !in knownIds -> errors += "$label: unknown dependency '$dep'"
            }
        }
        slice.copy(
            id = slice.id.trim(),
            title = slice.title.trim(),
            acceptance = slice.acceptance?.trim()?.takeIf { it.isNotEmpty() },
            files = canonicalFiles.distinctBy { it.lowercase() },
            dependsOn = trimmedDeps,
        )
    }

    // Coder write-sets pairwise disjoint, case-insensitively (site bug M9:
    // alias spellings of one file racing each other).
    val ownerByPath = mutableMapOf<String, String>()
    for (slice in normalisedSlices) {
        if (!slice.role.writesAllowed) continue
        for (path in slice.files) {
            val key = path.lowercase()
            val owner = ownerByPath.putIfAbsent(key, slice.id)
            if (owner != null && owner != slice.id) {
                errors += "file '$path' is in both slice '$owner' and slice '${slice.id}' " +
                    "(write sets must be disjoint)"
            }
        }
    }

    // depends_on must be a DAG.
    if (errors.none { it.contains("dependency") || it.contains("itself") }) {
        val byId = normalisedSlices.associateBy { it.id }
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun dfs(id: String): Boolean { // true = cycle found
            if (id in visited) return false
            if (!visiting.add(id)) return true
            val cycle = byId[id]?.dependsOn?.any { dfs(it) } == true
            visiting.remove(id)
            visited.add(id)
            return cycle
        }
        if (normalisedSlices.any { dfs(it.id) }) {
            errors += "depends_on contains a cycle"
        }
    }

    return ValidationResult(
        errors = errors,
        normalised = request.copy(slices = normalisedSlices),
    )
}

/** Topological waves: wave N = slices whose dependencies settled in earlier waves. */
internal fun topologicalWaves(slices: List<SliceSpec>): List<List<SliceSpec>> {
    val done = mutableSetOf<String>()
    val remaining = slices.toMutableList()
    val waves = mutableListOf<List<SliceSpec>>()
    while (remaining.isNotEmpty()) {
        val wave = remaining.filter { s -> s.dependsOn.all { it in done } }
        check(wave.isNotEmpty()) { "dependency cycle slipped past validation" }
        waves += wave
        done += wave.map { it.id }
        remaining -= wave.toSet()
    }
    return waves
}

// ---------------------------------------------------------------------------
// Engine
// ---------------------------------------------------------------------------

class SubagentEngine(
    private val runner: SliceRunner,
    private val merger: SliceMerger? = null,
    /** Wave width. 2 on a 4 GB phone (R6 §4); clamped to 1..[MAX_SLICES]. */
    maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val stagingRoot: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Aggregate in+out token budget for ONE delegate batch, retries
     * included. A slice reserves worst-case output plus estimated
     * input ([sliceTokenReservation]) before starting and reconciles
     * to actual spend when it settles; a slice that cannot reserve
     * inside the budget fails without running. 0 or negative disables
     * the cap (not recommended on free-tier keys).
     */
    private val batchTokenBudget: Long = DEFAULT_BATCH_TOKEN_BUDGET,
    /** Delay before the single transient retry; jitter is added on top. */
    private val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    /**
     * Batch identity stamped on every [SliceState] (M-5). Callers
     * should pass a session-scoped value (e.g. session + staging
     * run id) so [stopSlice] can be qualified end-to-end.
     */
    val batchId: String = UUID.randomUUID().toString(),
    /** Chat (session) owning this batch; stamped on every state. */
    val sessionId: String = "",
    /**
     * Live delegate log sink (batch/slice/merge events). The wiring
     * layer logs each event; a throwing sink never breaks the batch.
     */
    private val onEvent: (DelegateEvent) -> Unit = {},
) {
    private val maxConcurrent = maxConcurrent.coerceIn(1, MAX_SLICES)

    init {
        // Qualified ids split on the first '/' (pass-5 L-3): a
        // caller batchId containing one would misroute every stop.
        require(batchId.isNotBlank() && '/' !in batchId) {
            "batchId must be non-blank and contain no '/'"
        }
    }

    private val _states = MutableStateFlow<List<SliceState>>(emptyList())

    /** Live slice snapshots for the team strip / slice list / persistence. */
    val states: StateFlow<List<SliceState>> = _states.asStateFlow()

    /**
     * Stop-registration lock (concurrency H1). Every transition a
     * stop can race is decided under this one monitor, so a stop is
     * never lost between two individually-atomic steps:
     *  - [stopSlice] checking [_states] / recording the stop /
     *    capturing the job to cancel;
     *  - job registration (slice + merge) putting into [activeJobs]
     *    and rechecking [individuallyStopped] before starting;
     *  - [delegate] claiming the engine and marking the batch
     *    unsettled with no live states yet;
     *  - batch setup consuming [pendingStopped] / [stopAllRequested]
     *    and publishing [_states] (until then [_states] may still
     *    hold the PREVIOUS batch's terminal rows, which must not
     *    make a stop for the starting batch read as "terminal").
     * Cancellation itself happens outside the lock: cancelling a
     * job can run completion handlers that call back in here.
     */
    private val stopLock = Any()

    private val activeJobs = ConcurrentHashMap<String, Deferred<SliceResult>>()
    private val individuallyStopped = ConcurrentHashMap.newKeySet<String>()

    /**
     * One batch at a time per engine instance. A second concurrent
     * [delegate] used to overwrite [_states], clear the first
     * batch's stop set and reset its token ledger mid-flight, so
     * both batches settled against each other's bookkeeping. The
     * wiring layer creates one engine per batch; a concurrent call
     * is a caller bug and is rejected fail-soft (serial fallback),
     * never interleaved. Sequential reuse after settlement is fine
     * and starts from clean per-batch state. Guarded by [stopLock]
     * (not a bare CAS): claiming the engine and flipping
     * [delegateSettled]/[statesLive] must be one atomic step, or a
     * stop landing between them still reads the previous batch as
     * settled/terminal and is dropped.
     */
    private var delegateActive = false

    /** Collected [DelegateEvent]s for [DelegateResult.events]. */
    private val events: MutableList<DelegateEvent> =
        java.util.Collections.synchronizedList(mutableListOf())

    private fun emit(
        kind: DelegateEventKind,
        slice: SliceSpec? = null,
        detail: String = "",
    ) {
        val event = DelegateEvent(
            kind = kind,
            sliceId = slice?.id,
            role = slice?.role,
            detail = detail.take(500),
            atMs = clock(),
        )
        events += event
        runCatching { onEvent(event) }
    }

    private fun eventsSnapshot(): List<DelegateEvent> =
        synchronized(events) { events.toList() }

    /**
     * Settled dependency results for [slice]'s prompt: planner plan
     * for coders, coder merge outcome for tester/reviewer. Summaries
     * are capped per dependency and in total; merged/held-back file
     * lists are exact (the tester must know what actually landed).
     */
    private fun dependencyContextFor(
        slice: SliceSpec,
        results: Map<String, SliceResult>,
    ): String {
        if (slice.dependsOn.isEmpty()) return ""
        val perDep = (MAX_DEPENDENCY_CONTEXT_CHARS /
            slice.dependsOn.size).coerceAtLeast(500)
        return slice.dependsOn.mapNotNull { depId ->
            val dep = results[depId] ?: return@mapNotNull null
            buildString {
                append("[${dep.id}] ${dep.role.id} ")
                append(dep.status.name.lowercase())
                if (dep.filesMerged.isNotEmpty()) {
                    append(" merged=").append(dep.filesMerged)
                } else if (dep.filesWritten.isNotEmpty()) {
                    append(" wrote=").append(dep.filesWritten)
                }
                if (dep.filesHeldBack.isNotEmpty()) {
                    append(" held_back=").append(dep.filesHeldBack)
                }
                dep.error?.let { append(" error=").append(it) }
                if (dep.summary.isNotBlank()) {
                    append("\n").append(dep.summary.take(perDep))
                }
            }
        }.joinToString("\n\n").take(MAX_DEPENDENCY_CONTEXT_CHARS)
    }

    /** Reserved-then-reconciled token spend of the current batch. */
    private val batchTokensUsed = AtomicLong(0L)

    /**
     * Stop requested before [delegate] published any states
     * (pass-5 M-6): an engine registered early (before staging
     * prune/mkdirs) can be stopped in that window; delegate()
     * honours these at start instead of running to completion.
     */
    private val pendingStopped = ConcurrentHashMap.newKeySet<String>()

    /** Guarded by [stopLock]. */
    private var stopAllRequested = false

    /** Guarded by [stopLock]. */
    private var delegateSettled = false

    /**
     * Guarded by [stopLock]: [_states] currently holds THIS batch's
     * rows. False before the first batch and during batch setup
     * (when [_states] is empty or still the previous batch's
     * terminal rows), so [stopSlice] records a pending stop instead
     * of reading a stale terminal row and dropping the request.
     */
    private var statesLive = false

    /**
     * Register [deferred] for [sliceId] and recheck the stop set
     * atomically (H1): a stop recorded before registration is seen
     * here (returns false — caller cancels instead of starting); a
     * stop recorded after registration captures the job in
     * [stopSlice] and cancels it, even if [Deferred.start] has not
     * run yet (cancelling a lazy deferred prevents its body).
     */
    private fun registerJob(
        sliceId: String,
        deferred: Deferred<SliceResult>,
    ): Boolean = synchronized(stopLock) {
        activeJobs[sliceId] = deferred
        sliceId !in individuallyStopped
    }

    /** Current-attempt spend reported via progress (pass-5 M-1). */
    private data class AttemptLedger(
        /** Prior attempts + this attempt's reported tokens. */
        val totalIn: Int,
        val totalOut: Int,
        val reportedIn: Int,
        val reportedOut: Int,
        val roundsRun: Int,
        val roundsWithUsage: Int,
    )

    private val attemptLedgers =
        ConcurrentHashMap<String, AttemptLedger>()

    /**
     * Stop one slice; siblings and the coordinator continue (R6 §6.2).
     * Works for a slice queued in a later wave too: it settles CANCELLED
     * without running when its wave arrives. Unknown or already-terminal
     * ids return false and record nothing, so a stray stop can never
     * poison a later slice's timeout classification.
     *
     * [sliceId] may be batch-qualified (`"<batchId>/<sliceId>"`, M-5):
     * a qualified id for a different batch never matches this engine.
     * A bare id still matches (legacy callers), so the coordinator
     * must only route bare ids when exactly one live batch has that
     * slice — see [hasStoppableSlice].
     */
    fun stopSlice(sliceId: String): Boolean {
        val raw = sliceId.trim()
        val id = if ('/' in raw) {
            if (raw.substringBefore('/') != batchId) return false
            raw.substringAfter('/')
        } else {
            raw
        }
        // Decide + record + capture under stopLock (H1): batch
        // setup consuming pending stops / publishing states, and
        // job registration, take the same lock, so this stop is
        // either seen by setup/registration or captures the
        // registered job — never falls between the two.
        val jobToCancel: Deferred<SliceResult>?
        synchronized(stopLock) {
            if (!statesLive) {
                // Pre-delegate / batch-setup window (M-6): only a
                // batch-qualified id proves this engine is the
                // target; record it and let delegate() settle that
                // slice CANCELLED without running. [_states] here
                // is empty or the previous batch's terminal rows —
                // neither may swallow the stop.
                if ('/' in raw && !delegateSettled && id.isNotBlank()) {
                    pendingStopped += id
                    return true
                }
                return false
            }
            val state = _states.value.firstOrNull { it.id == id }
                ?: return false
            // Merge-pending coders are RUNNING, not DONE (H-1), so
            // this also stops a finished-but-unmerged slice.
            if (state.status.isTerminal) return false
            individuallyStopped += id
            jobToCancel = activeJobs[id]
        }
        // Outside the lock: cancellation can run handlers that
        // call back into stopSlice/requestStopAll.
        jobToCancel?.cancel()
        return true
    }

    /** Live (non-terminal, merge-pending included) slice count. */
    fun stoppableCount(): Int =
        _states.value.count { !it.status.isTerminal }

    /**
     * Stop every live slice in this batch, including merge-pending
     * coders (H-1) and — when called before [delegate] publishes
     * states (M-6) — the whole batch once it starts. Returns how
     * many published slices were stopped; a pre-delegate request
     * returns 0 but is still honoured. Coordinators should derive
     * any confirm-dialog count from [stoppableCount] summed over
     * the same engines this acts on.
     */
    fun requestStopAll(): Int {
        // Flag + snapshot under stopLock (H1): if setup has not
        // consumed the flag/published states yet, the flag alone
        // stops the whole batch at setup; if it has, the snapshot
        // is this batch's live rows. The old shape set the flag,
        // then read possibly-stale states, and setup — having
        // already checked the flag — ran the batch anyway.
        val liveStates = synchronized(stopLock) {
            if (!delegateSettled) stopAllRequested = true
            if (statesLive) _states.value else emptyList()
        }
        var stopped = 0
        for (state in liveStates) {
            if (!state.status.isTerminal &&
                stopSlice(state.qualifiedId)
            ) {
                stopped++
            }
        }
        return stopped
    }

    /** True when [sliceId] (bare or qualified) names a live slice here. */
    fun hasStoppableSlice(sliceId: String): Boolean {
        val raw = sliceId.trim()
        val id = if ('/' in raw) {
            if (raw.substringBefore('/') != batchId) return false
            raw.substringAfter('/')
        } else {
            raw
        }
        return _states.value.any { it.id == id && !it.status.isTerminal }
    }

    /**
     * Run one `delegate_slices` batch to settlement. Validation failure
     * spawns nothing and returns [DelegateResult.validationErrors].
     * Cancellation of the caller cancels all slices and propagates.
     * A second concurrent call on the same engine is rejected (see
     * [delegateActive]) instead of corrupting the running batch.
     */
    suspend fun delegate(request: DelegateRequest): DelegateResult {
        // Claim + unsettled + no-live-states in one locked step
        // (H1): from here on, a qualified stopSlice records a
        // pending stop and requestStopAll sets the flag setup
        // will consume, instead of either reading the previous
        // batch's settled/terminal state and being dropped.
        val claimed = synchronized(stopLock) {
            if (delegateActive) {
                false
            } else {
                delegateActive = true
                delegateSettled = false
                statesLive = false
                true
            }
        }
        if (!claimed) {
            return DelegateResult(
                slices = emptyList(),
                validationErrors = listOf(
                    "a delegate batch is already running on this " +
                        "engine; do the work serially or re-plan",
                ),
            )
        }
        try {
            return delegateInternal(request)
        } finally {
            synchronized(stopLock) { delegateActive = false }
        }
    }

    private suspend fun delegateInternal(
        request: DelegateRequest,
    ): DelegateResult {
        val validation = validateDelegateRequest(request)
        if (validation.errors.isNotEmpty()) {
            // Nothing spawned: pre-delegate stops recorded for this
            // batch are moot. Clearing them (and marking settled)
            // stops a rejected batch's stop-all from silently
            // cancelling every slice of a later sequential reuse.
            // Under stopLock (H1) so a stop racing the rejection
            // is either cleared here or sees settled/live states
            // and records nothing — never lands in pendingStopped
            // after the clear and poisons the next batch.
            synchronized(stopLock) {
                delegateSettled = true
                statesLive = true
                pendingStopped.clear()
                stopAllRequested = false
            }
            synchronized(events) { events.clear() }
            emit(
                DelegateEventKind.BATCH_REJECTED,
                detail = "errors=" + validation.errors.size,
            )
            return DelegateResult(
                slices = emptyList(),
                validationErrors = validation.errors,
                events = eventsSnapshot(),
            )
        }
        val normalised = validation.normalised
        // Sequential reuse: the result must carry THIS batch's
        // events only, not the previous batch's log as well.
        synchronized(events) { events.clear() }
        attemptLedgers.clear()
        batchTokensUsed.set(0L)
        emit(
            DelegateEventKind.BATCH_STARTED,
            detail = "slices=" + normalised.slices.joinToString(",") {
                it.id + ":" + it.role.id
            },
        )
        // Consume pre-delegate/setup stops and publish states in
        // ONE locked step (H1). The old order — copy pending,
        // clear it, check stop-all, then publish — lost any stop
        // landing after the copy/check but before publication:
        // it went into the just-cleared pending set (poisoning a
        // later batch) or set a flag nobody rechecked, and the
        // slice ran in full. Now a stop either lands before this
        // block (pending/flag, consumed here) or after it (live
        // states, recorded + job captured in stopSlice).
        synchronized(stopLock) {
            individuallyStopped.clear()
            // Honour stops recorded before states existed (M-6).
            individuallyStopped += pendingStopped
            pendingStopped.clear()
            if (stopAllRequested) {
                individuallyStopped += normalised.slices.map { it.id }
            }
            _states.value = normalised.slices.map { slice ->
                SliceState(
                    id = slice.id,
                    role = slice.role,
                    title = slice.title,
                    filesTotal = slice.files.size,
                    batchId = batchId,
                    sessionId = sessionId,
                )
            }
            statesLive = true
        }
        try {
            val results = LinkedHashMap<String, SliceResult>()
            val appliedSliceIds = mutableSetOf<String>() // merge ledger (idempotent)
            for (wave in topologicalWaves(normalised.slices)) {
                currentCoroutineContext().ensureActive()
                val runnable = wave.filter { slice ->
                    if (slice.id in individuallyStopped) {
                        // Stopped while queued in an earlier wave: settle
                        // CANCELLED here, never run it in full later.
                        results[slice.id] = cancelledResult(slice)
                        false
                    } else {
                        // isComplete, not just DONE: a dependency whose
                        // merge held files back left the workspace copy
                        // stale, so dependents must not build on it.
                        val failedDep = slice.dependsOn.firstOrNull { dep ->
                            results[dep]?.isComplete != true
                        }
                        if (failedDep == null) {
                            true
                        } else {
                            val heldBack = results[failedDep]
                                ?.filesHeldBack.orEmpty()
                            val result = SliceResult(
                                id = slice.id,
                                role = slice.role,
                                status = SliceStatus.FAILED,
                                stopReason = StopReason.DEPENDENCY_FAILED,
                                error = if (heldBack.isEmpty()) {
                                    "dependency '$failedDep' did not finish"
                                } else {
                                    "dependency '$failedDep' merge held " +
                                        "back $heldBack; workspace copy is stale"
                                },
                            )
                            results[slice.id] = result
                            emit(
                                DelegateEventKind.SLICE_FAILED, slice,
                                "dependency_failed dep=" + failedDep,
                            )
                            updateState(slice.id) {
                                it.copy(
                                    status = SliceStatus.FAILED,
                                    error = result.error,
                                    stopReason = result.stopReason,
                                    finishedAtMs = clock(),
                                )
                            }
                            false
                        }
                    }
                }
                // allSettled wave: supervisorScope + per-slice catch below.
                val waveResults = supervisorScope {
                    val gate = Semaphore(permits = maxConcurrent)
                    val deferreds = runnable.map { slice ->
                        // LAZY + register + recheck (slice K): an
                        // eager async could start (and pass the
                        // stopped check in runSliceWithRetry)
                        // before .also registered it, so a stopSlice
                        // landing in that window found no job to
                        // cancel and the slice ran in full. Register
                        // first, then recheck the stop set: a stop
                        // before registration is seen here, a stop
                        // after it cancels the registered job.
                        async(dispatcher, start = CoroutineStart.LAZY) {
                            gate.withPermit {
                                runSliceWithRetry(
                                    normalised, slice,
                                    dependencyContextFor(slice, results),
                                )
                            }
                        }.also { deferred ->
                            // Register + recheck under stopLock
                            // (H1, see registerJob).
                            if (registerJob(slice.id, deferred)) {
                                deferred.start()
                            } else {
                                deferred.cancel()
                            }
                        }
                    }
                    // runSliceWithRetry returns a result for every outcome
                    // except whole-run cancel. But cancelling one slice's
                    // Deferred makes its await() throw even when the slice
                    // caught the cancellation and settled cleanly, so an
                    // individually stopped slice is settled here instead.
                    runnable.zip(deferreds).map { (slice, deferred) ->
                        try {
                            deferred.await()
                        } catch (e: CancellationException) {
                            if (slice.id in individuallyStopped) {
                                cancelledResult(slice)
                            } else {
                                throw e // whole-run cancel propagates
                            }
                        }
                    }
                }
                waveResults.forEach { results[it.id] = it }
                runnable.forEach { activeJobs.remove(it.id) }

                // Sequential merge in original slice order (R6 §2.4).
                if (merger != null) {
                    for (slice in normalised.slices) {
                        if (slice !in wave) continue
                        val result = results[slice.id] ?: continue
                        if (result.status != SliceStatus.DONE ||
                            result.stopReason != StopReason.COMPLETED ||
                            !slice.role.writesAllowed ||
                            slice.id in appliedSliceIds
                        ) continue
                        currentCoroutineContext().ensureActive()
                        if (slice.id in individuallyStopped) {
                            // Stopped after running, before merge:
                            // nothing is applied (M-5).
                            results[slice.id] =
                                mergeStoppedResult(slice, result)
                            appliedSliceIds += slice.id
                            continue
                        }
                        // Merge runs as a registered job so stopSlice
                        // during MERGING actually cancels it; the
                        // merger must stop between files when
                        // cancelled (SliceMerger contract), and the
                        // unapplied remainder settles held back.
                        // Await INSIDE the supervisorScope (pass-5
                        // M-2): the old shape only assigned the
                        // Deferred after the merge had finished, so
                        // stop worked solely via the activeJobs
                        // registration side effect. Applied files are
                        // ledgered incrementally via onApplied.
                        val appliedLedger =
                            java.util.Collections.synchronizedList(
                                mutableListOf<String>(),
                            )
                        results[slice.id] = supervisorScope {
                            // LAZY + register + recheck, as for
                            // slices: an eager merge could apply
                            // files before registration, so a stop
                            // in that window merged anyway.
                            val mergeDeferred = async(
                                dispatcher,
                                start = CoroutineStart.LAZY,
                            ) {
                                mergeOne(slice, result, appliedLedger)
                            }
                            // Register + recheck under stopLock
                            // (H1, see registerJob).
                            if (registerJob(slice.id, mergeDeferred)) {
                                mergeDeferred.start()
                            } else {
                                mergeDeferred.cancel()
                            }
                            try {
                                mergeDeferred.await()
                            } catch (e: CancellationException) {
                                if (slice.id in individuallyStopped) {
                                    mergeStoppedResult(
                                        slice, result,
                                        appliedSoFar(appliedLedger, result),
                                    )
                                } else {
                                    throw e
                                }
                            } finally {
                                activeJobs.remove(slice.id, mergeDeferred)
                            }
                        }
                        appliedSliceIds += slice.id
                    }
                }
            }
            val settled = normalised.slices.map { results.getValue(it.id) }
            emit(
                DelegateEventKind.BATCH_DONE,
                detail = "done=" + settled.count { it.isComplete } +
                    "/" + settled.size +
                    " merged=" + settled.sumOf { it.filesMerged.size } +
                    " held_back=" +
                    settled.sumOf { it.filesHeldBack.size },
            )
            return DelegateResult(
                slices = settled,
                events = eventsSnapshot(),
            )
        } catch (e: CancellationException) {
            // Whole-run cancel: mark everything unsettled, then propagate —
            // never swallow cancellation (R6 §6).
            _states.value = _states.value.map { state ->
                if (state.status.isTerminal) state else state.copy(
                    status = SliceStatus.CANCELLED,
                    stopReason = StopReason.CANCELLED,
                    finishedAtMs = clock(),
                    mergePending = false,
                )
            }
            throw e
        } finally {
            // Under stopLock (H1): a stop racing settlement either
            // records + captures its job before this clear, or
            // sees settled/terminal state after it and records
            // nothing for a later batch.
            synchronized(stopLock) {
                activeJobs.clear()
                delegateSettled = true
                stopAllRequested = false
            }
        }
    }

    /**
     * [paths] intersected with the files the coder actually wrote,
     * in written order with assigned spelling. Merger reports are
     * never trusted verbatim: an unassigned, unwritten, duplicate
     * or case-variant path must not enter the merge ledger.
     */
    private fun intersectWritten(
        paths: List<String>,
        result: SliceResult,
    ): List<String> {
        val canonical = paths.mapNotNull { canonicalisePath(it) }
        return result.filesWritten.filter { written ->
            canonical.any { it.equals(written, ignoreCase = true) }
        }
    }

    /** Applied files from the incremental ledger, assigned spelling. */
    private fun appliedSoFar(
        ledger: List<String>,
        result: SliceResult,
    ): List<String> {
        val snapshot = synchronized(ledger) { ledger.toList() }
        return intersectWritten(snapshot, result)
    }

    /**
     * Slice stopped at/before/during merge (pass-5 M-2): files the
     * merger already applied are reported merged — they cannot be
     * unapplied — and only the remainder is held back. Status stays
     * CANCELLED / not complete, so dependents do not run.
     */
    private fun mergeStoppedResult(
        slice: SliceSpec,
        result: SliceResult,
        applied: List<String> = emptyList(),
    ): SliceResult {
        val merged = intersectWritten(applied, result)
        val heldBack = result.filesWritten.filter { it !in merged }
        emit(
            DelegateEventKind.SLICE_CANCELLED, slice,
            "merge_stopped merged=" + merged + " held_back=" + heldBack,
        )
        updateState(slice.id) {
            it.copy(
                status = SliceStatus.CANCELLED,
                detail = "Stopped",
                currentTool = null,
                finishedAtMs = clock(),
                filesDone = merged.size,
                stopReason = StopReason.CANCELLED,
                mergePending = false,
                trainsOnPrompts = it.trainsOnPrompts ||
                    result.trainsOnPrompts,
            )
        }
        return result.copy(
            status = SliceStatus.CANCELLED,
            stopReason = StopReason.CANCELLED,
            filesMerged = merged,
            filesHeldBack = heldBack,
        )
    }

    private suspend fun mergeOne(
        slice: SliceSpec,
        result: SliceResult,
        appliedLedger: MutableList<String>,
    ): SliceResult {
        emit(
            DelegateEventKind.MERGE_STARTED, slice,
            "files=" + result.filesWritten,
        )
        updateState(slice.id) {
            it.copy(
                status = SliceStatus.MERGING,
                detail = "Merging…",
                mergePending = false,
            )
        }
        return try {
            val outcome = merger!!.merge(slice, result) { path ->
                appliedLedger += path
                // Only a written file can land: a merger reporting
                // an unassigned/unwritten path must not put it in
                // the merge ledger or the event log.
                intersectWritten(listOf(path), result)
                    .firstOrNull()?.let { assigned ->
                        emit(
                            DelegateEventKind.MERGE_APPLIED, slice,
                            "file=" + assigned,
                        )
                    }
            }
            // Intersect the merger's report with what the coder
            // actually wrote (assigned spelling, written order):
            // bogus, duplicate or case-variant paths in the outcome
            // must not count as merged/held back, and every written
            // file must end up accounted for — merged XOR held
            // back. A written file the merger neither applied nor
            // held back is held back, never silently complete
            // (an empty outcome used to settle DONE/isComplete
            // with nothing in the workspace).
            val applied = intersectWritten(
                outcome.applied + appliedSoFar(appliedLedger, result),
                result,
            )
            val heldBack = result.filesWritten.filter { written ->
                written !in applied
            }
            heldBack.forEach { path ->
                emit(
                    DelegateEventKind.MERGE_HELD_BACK, slice,
                    "file=" + path,
                )
            }
            if (slice.id in individuallyStopped) {
                // Stop landed during the last file's blocking write,
                // which completed anyway (M-2): settle CANCELLED
                // with the merger's true applied/held-back split.
                emit(
                    DelegateEventKind.SLICE_CANCELLED, slice,
                    "merge_stopped merged=" + applied +
                        " held_back=" + heldBack,
                )
                updateState(slice.id) {
                    it.copy(
                        status = SliceStatus.CANCELLED,
                        detail = "Stopped",
                        currentTool = null,
                        finishedAtMs = clock(),
                        filesDone = applied.size,
                        stopReason = StopReason.CANCELLED,
                        mergePending = false,
                    )
                }
                return result.copy(
                    status = SliceStatus.CANCELLED,
                    stopReason = StopReason.CANCELLED,
                    filesMerged = applied,
                    filesHeldBack = heldBack,
                )
            }
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.DONE,
                    detail = if (heldBack.isEmpty()) "Done" else
                        heldBack.size.toString() + " file(s) held back",
                    filesDone = applied.size,
                    finishedAtMs = clock(),
                    mergePending = false,
                )
            }
            result.copy(filesMerged = applied, filesHeldBack = heldBack)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Partial apply before the failure is real (M-2): report
            // it merged, only the remainder held back.
            emit(
                DelegateEventKind.MERGE_FAILED, slice,
                "error=" + (e.message ?: e.javaClass.simpleName),
            )
            val applied = appliedSoFar(appliedLedger, result)
            val message = "merge failed: ${e.message ?: e.javaClass.simpleName}"
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.FAILED,
                    error = message,
                    stopReason = StopReason.MERGE_ERROR,
                    finishedAtMs = clock(),
                    filesDone = applied.size,
                    mergePending = false,
                )
            }
            result.copy(
                status = SliceStatus.FAILED,
                stopReason = StopReason.MERGE_ERROR,
                error = message,
                filesMerged = applied,
                filesHeldBack = result.filesWritten.filter { written ->
                    applied.none { it.equals(written, ignoreCase = true) }
                },
            )
        }
    }

    /**
     * One slice, with the single allowed retry (transient failure only,
     * R6 §4). The retry waits with backoff+jitter and shares the slice's
     * one timeout budget and batch-token reservation — it never doubles
     * either. Only [StopReason.COMPLETED] settles DONE; a round-cap or
     * other non-completed outcome settles FAILED with its partial files
     * reported but never merged. Returns a result for every outcome
     * except whole-run cancellation, which propagates.
     */
    private suspend fun runSliceWithRetry(
        request: DelegateRequest,
        slice: SliceSpec,
        dependencyContext: String = "",
    ): SliceResult {
        val startedAt = clock()
        // Stopped while queued on the semaphore / in a later wave.
        if (slice.id in individuallyStopped) return cancelledResult(slice)

        // Batch token budget: reserve worst-case output PLUS estimated
        // input up front so parallel slices cannot each pass a
        // check-then-spend race, then reconcile to actual in+out spend
        // in the finally below.
        val reservation = if (batchTokenBudget > 0L) {
            sliceTokenReservation(slice.role)
        } else {
            0L
        }
        if (reservation > 0L) {
            while (true) {
                val used = batchTokensUsed.get()
                if (used > batchTokenBudget - reservation) {
                    return settleFailed(
                        slice, startedAt, attempt = 0,
                        status = SliceStatus.FAILED,
                        stopReason = StopReason.BUDGET_EXCEEDED,
                        error = "batch token budget exceeded (" + used +
                            " of " + batchTokenBudget +
                            " tokens already reserved/spent); slice not run",
                    )
                }
                if (batchTokensUsed.compareAndSet(used, used + reservation)) break
            }
        }

        var tokensInTotal = 0
        var tokensOutTotal = 0
        var trainsOnPrompts = false
        // Fold progress-reported current-attempt spend into the
        // totals (pass-5 M-1): max(), never add, so an outcome /
        // exception carrying the same spend cannot double-charge.
        // The per-round floor applies to the ledger's rounds too.
        fun incorporateLedger() {
            val ledger = attemptLedgers[slice.id] ?: return
            val floor = if (reservation > 0L) {
                unknownUsageFloorTokens(
                    saturatingAddTokens(
                        ledger.reportedIn, ledger.reportedOut,
                    ),
                    ledger.roundsRun, ledger.roundsWithUsage,
                )
            } else {
                0
            }
            tokensInTotal = maxOf(
                tokensInTotal,
                saturatingAddTokens(ledger.totalIn, floor),
            )
            tokensOutTotal = maxOf(tokensOutTotal, ledger.totalOut)
        }
        try {
            emit(DelegateEventKind.SLICE_STARTED, slice)
            updateState(slice.id) {
                it.copy(status = SliceStatus.RUNNING, startedAtMs = startedAt, detail = "Running…")
            }
            val timeoutMs = (slice.timeoutMs ?: slice.role.timeoutMs)
                .coerceIn(1L, MAX_TIMEOUT_MS)
            // One monotonic deadline for all attempts + backoff.
            val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
            var attempt = 0
            while (true) {
                attempt++
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) {
                    return settleFailed(
                        slice, startedAt, attempt - 1,
                        status = if (slice.id in individuallyStopped) {
                            SliceStatus.CANCELLED
                        } else {
                            SliceStatus.FAILED
                        },
                        stopReason = if (slice.id in individuallyStopped) {
                            StopReason.CANCELLED
                        } else {
                            StopReason.TIMEOUT
                        },
                        error = if (slice.id in individuallyStopped) null else "timeout",
                        tokensIn = tokensInTotal,
                        tokensOut = tokensOutTotal,
                        trainsOnPrompts = trainsOnPrompts ||
                            stateTrainsOnPrompts(slice.id),
                    )
                }
                val attemptBaseIn = tokensInTotal
                val attemptBaseOut = tokensOutTotal
                try {
                    val outcome = withTimeout(remainingMs) {
                        runner.run(
                            SliceContext(
                                request = request,
                                slice = slice,
                                systemPrompt = systemPromptFor(
                                    role = slice.role,
                                    goal = request.goal,
                                    architecture = request.architecture,
                                    slice = slice,
                                    dependencyContext = dependencyContext,
                                ),
                                stagingDir = stagingRoot?.let { staging ->
                                    // Defence in depth if validation was bypassed:
                                    // staging must stay a direct child of the root.
                                    val rootCanonical = staging.canonicalFile
                                    val dir = File(rootCanonical, slice.id).canonicalFile
                                    dir.takeIf { it.parentFile == rootCanonical }
                                },
                                attempt = attempt,
                                dependencyContext = dependencyContext,
                                progress = { detail, tool, filesDone, trains,
                                    progIn, progOut, progRounds,
                                    progRoundsUsage ->
                                    if (progIn != null || progOut != null ||
                                        progRounds != null
                                    ) {
                                        val prev = attemptLedgers[slice.id]
                                        val reportedIn = maxOf(
                                            prev?.reportedIn ?: 0,
                                            clampReportedTokens(progIn ?: 0),
                                        )
                                        val reportedOut = maxOf(
                                            prev?.reportedOut ?: 0,
                                            clampReportedTokens(progOut ?: 0),
                                        )
                                        attemptLedgers[slice.id] =
                                            AttemptLedger(
                                                totalIn = saturatingAddTokens(
                                                    attemptBaseIn, reportedIn,
                                                ),
                                                totalOut = saturatingAddTokens(
                                                    attemptBaseOut, reportedOut,
                                                ),
                                                reportedIn = reportedIn,
                                                reportedOut = reportedOut,
                                                roundsRun = maxOf(
                                                    prev?.roundsRun ?: 0,
                                                    (progRounds ?: 0).coerceIn(
                                                        0, MAX_REPORTED_ROUNDS,
                                                    ),
                                                ),
                                                roundsWithUsage = maxOf(
                                                    prev?.roundsWithUsage
                                                        ?: 0,
                                                    (progRoundsUsage ?: 0)
                                                        .coerceIn(
                                                            0,
                                                            MAX_REPORTED_ROUNDS,
                                                        ),
                                                ),
                                            )
                                    }
                                    updateState(slice.id) { state ->
                                        state.copy(
                                            detail = detail,
                                            currentTool = tool ?: state.currentTool,
                                            filesDone = filesDone ?: state.filesDone,
                                            trainsOnPrompts =
                                                state.trainsOnPrompts || trains,
                                            tokensIn = maxOf(
                                                state.tokensIn,
                                                saturatingAddTokens(
                                                    attemptBaseIn,
                                                    clampReportedTokens(
                                                        progIn ?: 0,
                                                    ),
                                                ),
                                            ),
                                            tokensOut = maxOf(
                                                state.tokensOut,
                                                saturatingAddTokens(
                                                    attemptBaseOut,
                                                    clampReportedTokens(
                                                        progOut ?: 0,
                                                    ),
                                                ),
                                            ),
                                        )
                                    }
                                },
                            ),
                        )
                    }
                    val reportedIn = clampReportedTokens(outcome.tokensIn)
                    val reportedOut = clampReportedTokens(outcome.tokensOut)
                    tokensInTotal = saturatingAddTokens(
                        tokensInTotal, reportedIn,
                    )
                    tokensOutTotal = saturatingAddTokens(
                        tokensOutTotal, reportedOut,
                    )
                    if (reservation > 0L) {
                        // Per-round floor for usage-less rounds (M-6).
                        tokensInTotal = saturatingAddTokens(
                            tokensInTotal,
                            unknownUsageFloorTokens(
                                saturatingAddTokens(
                                    reportedIn, reportedOut,
                                ),
                                outcome.roundsRun,
                                outcome.roundsWithUsage,
                            ),
                        )
                    }
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    trainsOnPrompts = trainsOnPrompts || outcome.trainsOnPrompts ||
                        stateTrainsOnPrompts(slice.id)
                    // Intersect with the assigned set (M-8): a runner
                    // returning an unassigned path must not count as
                    // "wrote something"; keep assigned spelling.
                    val written = outcome.filesWritten
                        .mapNotNull { canonicalisePath(it) }
                        .mapNotNull { path ->
                            slice.files.firstOrNull {
                                it.equals(path, ignoreCase = true)
                            } ?: if (slice.role.writesAllowed) null else path
                        }
                        .distinctBy { it.lowercase() }
                    val summary = outcome.summary.take(MAX_SUMMARY_CHARS)
                    // The coder prompt documents the marker as a
                    // summary first line containing EXACTLY the
                    // marker. Accepting it anywhere — or with a
                    // suffix ("NO_CHANGE_NEEDED: …", "…_NEEDED.") —
                    // let a summary that merely quoted/discussed it
                    // settle DONE with zero writes.
                    val firstSummaryLine = outcome.summary
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() }
                    val noChange = outcome.noChangeNeeded ||
                        firstSummaryLine == NO_CHANGE_NEEDED_MARKER
                    if (outcome.stopReason == StopReason.COMPLETED &&
                        slice.role.writesAllowed && written.isNotEmpty() &&
                        written.size < slice.files.size
                    ) {
                        // Partial write set is not complete: the
                        // unwritten assigned files were never
                        // verified no-change (the marker is only
                        // for writing nothing), so dependents must
                        // not build on them and the partial staging
                        // must not merge as if the slice landed.
                        val missing = slice.files.filter {
                            it !in written
                        }
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason =
                                StopReason.MISSING_ASSIGNED_FILES,
                            error = "coder slice completed but did " +
                                "not write assigned file(s) " +
                                missing.toString() +
                                "; partial files kept in staging, " +
                                "not merged",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                            summary = summary,
                            filesWritten = written,
                        )
                    }
                    if (outcome.stopReason == StopReason.COMPLETED &&
                        slice.role.writesAllowed && written.isEmpty() &&
                        !noChange
                    ) {
                        // A coder that only replied with summary text
                        // did none of its assigned work: FAILED, never
                        // DONE, so dependents do not build on files
                        // that were never written.
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason = StopReason.NO_FILES_WRITTEN,
                            error = "coder slice completed without " +
                                "writing any assigned file " +
                                slice.files.toString(),
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                            summary = summary,
                            filesWritten = written,
                        )
                    }
                    if (outcome.stopReason != StopReason.COMPLETED) {
                        // Round cap / loop / runner-reported error: partial
                        // work is reported, kept in staging, never merged,
                        // and never counted as done.
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason = outcome.stopReason,
                            error = "slice did not complete (" +
                                outcome.stopReason.name.lowercase() +
                                "); partial files kept in staging, not merged",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                            summary = summary,
                            filesWritten = written,
                        )
                    }
                    // Pass-5 H-1: a coder with a merger is NOT done
                    // until its staging merges. Keep it RUNNING +
                    // mergePending (stoppable, counted by stop-all,
                    // no terminal linger) until merge settles;
                    // mergeOne flips it DONE/CANCELLED/FAILED.
                    val awaitingMerge = merger != null &&
                        slice.role.writesAllowed
                    updateState(slice.id) {
                        it.copy(
                            status = if (awaitingMerge) {
                                SliceStatus.RUNNING
                            } else {
                                SliceStatus.DONE
                            },
                            detail = if (awaitingMerge) {
                                "Waiting to merge…"
                            } else {
                                "Done"
                            },
                            currentTool = null,
                            filesDone = if (slice.role.writesAllowed) {
                                written.size
                            } else {
                                it.filesDone
                            },
                            finishedAtMs = if (awaitingMerge) {
                                null
                            } else {
                                clock()
                            },
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            summary = summary,
                            stopReason = outcome.stopReason,
                            trainsOnPrompts = trainsOnPrompts,
                            mergePending = awaitingMerge,
                        )
                    }
                    emit(
                        DelegateEventKind.SLICE_DONE, slice,
                        "files_written=" + written.size +
                            " tokens=" + (tokensInTotal.toLong() +
                            tokensOutTotal.toLong()),
                    )
                    return SliceResult(
                        id = slice.id,
                        role = slice.role,
                        status = SliceStatus.DONE,
                        stopReason = outcome.stopReason,
                        summary = summary,
                        filesWritten = written,
                        tokensIn = tokensInTotal,
                        tokensOut = tokensOutTotal,
                        elapsedMs = clock() - startedAt,
                        attempts = attempt,
                        trainsOnPrompts = trainsOnPrompts,
                    )
                } catch (e: TimeoutCancellationException) {
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    // withTimeout fired (whole-run cancel arrives as a plain
                    // CancellationException and propagates below; if both race,
                    // the cancelled Deferred's await() still propagates it).
                    return settleFailed(
                        slice, startedAt, attempt,
                        status = if (slice.id in individuallyStopped) {
                            SliceStatus.CANCELLED
                        } else {
                            SliceStatus.FAILED
                        },
                        stopReason = if (slice.id in individuallyStopped) {
                            StopReason.CANCELLED
                        } else {
                            StopReason.TIMEOUT
                        },
                        error = if (slice.id in individuallyStopped) null else "timeout",
                        tokensIn = tokensInTotal,
                        tokensOut = tokensOutTotal,
                        trainsOnPrompts = trainsOnPrompts ||
                            stateTrainsOnPrompts(slice.id),
                    )
                } catch (e: CancellationException) {
                    // Charge progress-reported spend even on whole-run
                    // cancel, or the finally reconcile releases the
                    // reservation for rounds already spent (M-1).
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    if (slice.id in individuallyStopped) {
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.CANCELLED,
                            stopReason = StopReason.CANCELLED,
                            error = null,
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts ||
                                stateTrainsOnPrompts(slice.id),
                        )
                    }
                    throw e // whole-run cancel: propagate, never swallow
                } catch (e: TransientSliceException) {
                    val transientIn = clampReportedTokens(e.tokensIn)
                    val transientOut = clampReportedTokens(e.tokensOut)
                    tokensInTotal = saturatingAddTokens(
                        tokensInTotal, transientIn,
                    )
                    tokensOutTotal = saturatingAddTokens(
                        tokensOutTotal, transientOut,
                    )
                    if (reservation > 0L) {
                        tokensInTotal = saturatingAddTokens(
                            tokensInTotal,
                            unknownUsageFloorTokens(
                                saturatingAddTokens(
                                    transientIn, transientOut,
                                ),
                                e.roundsRun, e.roundsWithUsage,
                            ),
                        )
                    }
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    trainsOnPrompts = trainsOnPrompts || e.trainsOnPrompts ||
                        trainsOnPromptsFromThrowable(e) ||
                        stateTrainsOnPrompts(slice.id)
                    if (attempt >= 2) {
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason = StopReason.ERROR,
                            error = e.message ?: "transient failure",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                        )
                    }
                    if (retryExceedsBudget(
                            ledger = batchTokensUsed.get(),
                            reservation = reservation,
                            actualSpent = tokensInTotal.toLong() +
                                tokensOutTotal.toLong(),
                            budget = batchTokenBudget,
                        )
                    ) {
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason = StopReason.BUDGET_EXCEEDED,
                            error = "batch token budget exceeded; retry not run",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                        )
                    }
                    // Backoff + jitter, charged to the same slice deadline.
                    val backoffMs = retryBackoffMs.coerceAtLeast(0L) +
                        Random.nextLong(0L, 1_001L)
                    val remainingAfterMs =
                        (deadlineNanos - System.nanoTime()) / 1_000_000L
                    if (remainingAfterMs <= backoffMs) {
                        return settleFailed(
                            slice, startedAt, attempt,
                            status = SliceStatus.FAILED,
                            stopReason = StopReason.TIMEOUT,
                            error = "timeout (no time left to retry: " +
                                (e.message ?: "transient failure") + ")",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                        )
                    }
                    updateState(slice.id) {
                        it.copy(
                            detail = "Retrying… (" +
                                (e.message ?: "transient") + ")",
                            tokensIn = tokensInTotal,
                            tokensOut = tokensOutTotal,
                            trainsOnPrompts = trainsOnPrompts,
                        )
                    }
                    // Cancellation here (stopSlice / whole-run) propagates;
                    // the await side settles the individually stopped slice.
                    delay(backoffMs)
                } catch (e: SliceFailureException) {
                    // Non-retryable failure carrying spend + label (M-4).
                    val failureIn = clampReportedTokens(e.tokensIn)
                    val failureOut = clampReportedTokens(e.tokensOut)
                    tokensInTotal = saturatingAddTokens(
                        tokensInTotal, failureIn,
                    )
                    tokensOutTotal = saturatingAddTokens(
                        tokensOutTotal, failureOut,
                    )
                    if (reservation > 0L) {
                        tokensInTotal = saturatingAddTokens(
                            tokensInTotal,
                            unknownUsageFloorTokens(
                                saturatingAddTokens(failureIn, failureOut),
                                e.roundsRun, e.roundsWithUsage,
                            ),
                        )
                    }
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    return settleFailed(
                        slice, startedAt, attempt,
                        status = SliceStatus.FAILED,
                        stopReason = StopReason.ERROR,
                        error = (e.message ?: e.javaClass.simpleName).take(500),
                        tokensIn = tokensInTotal,
                        tokensOut = tokensOutTotal,
                        trainsOnPrompts = trainsOnPrompts ||
                            e.trainsOnPrompts ||
                            trainsOnPromptsFromThrowable(e) ||
                            stateTrainsOnPrompts(slice.id),
                        filesWritten = e.filesWritten
                            .mapNotNull { canonicalisePath(it) }
                            .mapNotNull { path ->
                                slice.files.firstOrNull {
                                    it.equals(path, ignoreCase = true)
                                }
                            },
                    )
                } catch (e: Exception) {
                    // Bare runner/Router throw (M-1): progress ledger
                    // spend + any trains label on the exception chain
                    // (PartialStreamException etc.) still count.
                    incorporateLedger()
                    attemptLedgers.remove(slice.id)
                    return settleFailed(
                        slice, startedAt, attempt,
                        status = SliceStatus.FAILED,
                        stopReason = StopReason.ERROR,
                        error = (e.message ?: e.javaClass.simpleName).take(500),
                        tokensIn = tokensInTotal,
                        tokensOut = tokensOutTotal,
                        trainsOnPrompts = trainsOnPrompts ||
                            trainsOnPromptsFromThrowable(e) ||
                            stateTrainsOnPrompts(slice.id),
                    )
                }
            }
        } finally {
            if (reservation > 0L) {
                batchTokensUsed.addAndGet(
                    tokensInTotal.toLong() + tokensOutTotal.toLong() - reservation,
                )
            }
        }
    }

    /** Label already reported via progress (M-4), if any. */
    private fun stateTrainsOnPrompts(sliceId: String): Boolean =
        _states.value.firstOrNull { it.id == sliceId }
            ?.trainsOnPrompts == true

    /** Settles a slice whose Deferred was cancelled by [stopSlice]. */
    private fun cancelledResult(slice: SliceSpec): SliceResult {
        val state = _states.value.firstOrNull { it.id == slice.id }
        // A slice that caught the cancellation itself already
        // settled (and emitted) via settleFailed; its cancelled
        // Deferred still throws at await(), landing here. Emit
        // only when this call is the one settling it, so the log
        // never carries the same cancellation twice.
        if (state?.status != SliceStatus.CANCELLED) {
            emit(DelegateEventKind.SLICE_CANCELLED, slice)
        }
        // Progress ledger (M-1): state tokens carry reported spend;
        // add the per-round floor for usage-less rounds run.
        val ledger = attemptLedgers.remove(slice.id)
        val floor = if (ledger != null && batchTokenBudget > 0L) {
            unknownUsageFloorTokens(
                saturatingAddTokens(
                    ledger.reportedIn, ledger.reportedOut,
                ),
                ledger.roundsRun, ledger.roundsWithUsage,
            )
        } else {
            0
        }
        val tokensIn = maxOf(
            state?.tokensIn ?: 0,
            saturatingAddTokens(ledger?.totalIn ?: 0, floor),
        )
        val tokensOut = maxOf(
            state?.tokensOut ?: 0,
            ledger?.totalOut ?: 0,
        )
        if (state?.status != SliceStatus.CANCELLED) {
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.CANCELLED,
                    detail = "Stopped",
                    currentTool = null,
                    finishedAtMs = clock(),
                    stopReason = StopReason.CANCELLED,
                    mergePending = false,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                )
            }
        }
        return SliceResult(
            id = slice.id,
            role = slice.role,
            status = SliceStatus.CANCELLED,
            stopReason = StopReason.CANCELLED,
            tokensIn = tokensIn,
            tokensOut = tokensOut,
            elapsedMs = state?.elapsedMs(clock()) ?: 0L,
            trainsOnPrompts = state?.trainsOnPrompts ?: false,
        )
    }

    private fun settleFailed(
        slice: SliceSpec,
        startedAt: Long,
        attempt: Int,
        status: SliceStatus,
        stopReason: StopReason,
        error: String?,
        tokensIn: Int = 0,
        tokensOut: Int = 0,
        trainsOnPrompts: Boolean = false,
        summary: String = "",
        filesWritten: List<String> = emptyList(),
    ): SliceResult {
        emit(
            if (status == SliceStatus.CANCELLED) {
                DelegateEventKind.SLICE_CANCELLED
            } else {
                DelegateEventKind.SLICE_FAILED
            },
            slice,
            "reason=" + stopReason.name.lowercase() +
                (error?.let { " error=" + it } ?: ""),
        )
        updateState(slice.id) {
            it.copy(
                status = status,
                detail = when (status) {
                    SliceStatus.CANCELLED -> "Stopped"
                    else -> error ?: "Failed"
                },
                currentTool = null,
                finishedAtMs = clock(),
                tokensIn = tokensIn,
                tokensOut = tokensOut,
                summary = summary.takeIf { text -> text.isNotBlank() } ?: it.summary,
                error = error,
                stopReason = stopReason,
                mergePending = false,
                trainsOnPrompts = it.trainsOnPrompts || trainsOnPrompts,
            )
        }
        return SliceResult(
            id = slice.id,
            role = slice.role,
            status = status,
            stopReason = stopReason,
            summary = summary,
            filesWritten = filesWritten,
            error = error,
            tokensIn = tokensIn,
            tokensOut = tokensOut,
            elapsedMs = clock() - startedAt,
            attempts = attempt,
            trainsOnPrompts = trainsOnPrompts ||
                stateTrainsOnPrompts(slice.id),
        )
    }

    private fun updateState(id: String, transform: (SliceState) -> SliceState) {
        // CAS loop: slices update concurrently from IO threads.
        while (true) {
            val current = _states.value
            val next = current.map { if (it.id == id) transform(it) else it }
            if (_states.compareAndSet(current, next)) return
        }
    }

}
