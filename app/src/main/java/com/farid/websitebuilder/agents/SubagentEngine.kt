package com.farid.websitebuilder.agents

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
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
 *  - Cancelling the calling coroutine cancels every slice, including ones
 *    still queued on the semaphore. [stopSlice] cancels one slice only.
 *
 * The engine owns no LLM, key-pool or filesystem policy: the coordinator
 * injects a [SliceRunner] (one subagent loop on its own leased key) and a
 * [SliceMerger] (staging → workspace with base-hash hold-back). Persistence
 * (Room runs/slices/events, R6 §5) observes [states] and [DelegateResult].
 */

// ---------------------------------------------------------------------------
// Contract types (the delegate_slices JSON shape, R6 §2.2)
// ---------------------------------------------------------------------------

data class SliceSpec(
    val id: String,
    val role: AgentRole,
    val title: String,
    /**
     * Coder: its disjoint write set. Research/reviewer: files it may read.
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
    QUEUED, RUNNING, MERGING, DONE, FAILED, CANCELLED, DEFERRED, INTERRUPTED;

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == CANCELLED || this == INTERRUPTED
}

enum class StopReason {
    COMPLETED, MAX_ROUNDS, LOOP_DETECTED, TIMEOUT, CANCELLED, ERROR,
    DEPENDENCY_FAILED, MERGE_ERROR, VALIDATION_REJECTED,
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
) {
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
)

data class DelegateResult(
    /** One entry per requested slice, in request order. Empty when rejected. */
    val slices: List<SliceResult>,
    /** Non-empty ⇒ nothing spawned; coordinator falls back to serial work. */
    val validationErrors: List<String> = emptyList(),
) {
    val rejected: Boolean get() = validationErrors.isNotEmpty()
    val allDone: Boolean
        get() = !rejected && slices.isNotEmpty() && slices.all { it.status == SliceStatus.DONE }
    val anyDone: Boolean get() = slices.any { it.status == SliceStatus.DONE }

    /** Compact JSON-shaped summary for the coordinator's tool result. */
    fun toCoordinatorText(): String {
        if (rejected) {
            return "delegate_slices rejected (do the work serially or re-plan):\n" +
                validationErrors.joinToString("\n") { "- $it" }
        }
        return slices.joinToString("\n") { s ->
            buildString {
                append("[${s.id}] ${s.role.id} ${s.status.name.lowercase()}")
                append(" (${s.stopReason.name.lowercase()})")
                if (s.filesMerged.isNotEmpty()) append(" merged=${s.filesMerged}")
                else if (s.filesWritten.isNotEmpty()) append(" wrote=${s.filesWritten}")
                if (s.filesHeldBack.isNotEmpty()) append(" held_back=${s.filesHeldBack}")
                s.error?.let { append(" error=$it") }
                if (s.summary.isNotBlank()) append("\n  ${s.summary.replace("\n", "\n  ")}")
            }
        }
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
    private val progress: (detail: String, currentTool: String?, filesDone: Int?) -> Unit,
) {
    val role: AgentRole get() = slice.role

    /** Tool gate the runner's dispatcher must consult before executing. */
    fun isToolAllowed(toolName: String): Boolean = isToolAllowed(slice.role, toolName)

    /**
     * Write gate for coders: [path] must canonicalise inside this slice's
     * assigned file set. Returns the canonical path, or null to refuse.
     */
    fun allowedWritePath(path: String): String? {
        if (!slice.role.writesAllowed) return null
        val canonical = canonicalisePath(path) ?: return null
        return canonical.takeIf { c -> slice.files.any { it.equals(c, ignoreCase = true) } }
    }

    /** Progress at round/tool boundaries only — never per token (R6 §2.3). */
    fun reportProgress(detail: String, currentTool: String? = null, filesDone: Int? = null) =
        progress(detail, currentTool, filesDone)
}

data class SliceOutcome(
    val summary: String,
    val filesWritten: List<String> = emptyList(),
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val stopReason: StopReason = StopReason.COMPLETED,
)

/** Throw for a retryable failure (429 / 5xx / zero output): retried once. */
class TransientSliceException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Runs one subagent to completion. Implementations lease their own API key
 * (never two concurrent slices on one key), honour coroutine cancellation by
 * cancelling the HTTP call, and throw [TransientSliceException] only for
 * failures worth one retry on a different key.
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
 */
fun interface SliceMerger {
    suspend fun merge(slice: SliceSpec, result: SliceResult): MergeOutcome
}

// ---------------------------------------------------------------------------
// Validation (deterministic, cheap, before anything spawns — R6 §2.2)
// ---------------------------------------------------------------------------

const val MIN_SLICES = 2
const val MAX_SLICES = 6
const val MAX_ARCHITECTURE_CHARS = 2_000
const val MAX_SLICE_PROMPT_CHARS = 4_000
const val MAX_SUMMARY_CHARS = 4_000
const val MAX_TIMEOUT_MS = 180_000L
private val SLICE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
const val DEFAULT_MAX_CONCURRENT = 2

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
        if (slice.prompt.isBlank()) errors += "$label: prompt is blank"
        if (slice.prompt.length > MAX_SLICE_PROMPT_CHARS) {
            errors += "$label: prompt is ${slice.prompt.length} chars (max $MAX_SLICE_PROMPT_CHARS)"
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
            errors += "$label: coder slice needs a non-empty file set"
        }
        if (slice.role == AgentRole.PLANNER && canonicalFiles.isNotEmpty()) {
            errors += "$label: planner slice takes no files"
        }
        slice.dependsOn.forEach { dep ->
            when {
                dep == slice.id -> errors += "$label: depends on itself"
                dep !in knownIds -> errors += "$label: unknown dependency '$dep'"
            }
        }
        slice.copy(
            id = slice.id.trim(),
            files = canonicalFiles.distinctBy { it.lowercase() },
            dependsOn = slice.dependsOn.distinct(),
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
) {
    private val maxConcurrent = maxConcurrent.coerceIn(1, MAX_SLICES)

    private val _states = MutableStateFlow<List<SliceState>>(emptyList())

    /** Live slice snapshots for the team strip / slice list / persistence. */
    val states: StateFlow<List<SliceState>> = _states.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Deferred<SliceResult>>()
    private val individuallyStopped = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var runJob: Job? = null

    val isRunning: Boolean get() = runJob?.isActive == true

    /** Stop one slice; siblings and the coordinator continue (R6 §6.2). */
    fun stopSlice(sliceId: String): Boolean {
        individuallyStopped += sliceId
        val job = activeJobs[sliceId] ?: return false
        job.cancel()
        return true
    }

    /**
     * Stop the whole batch. The caller persists `cancel_requested` BEFORE
     * calling this, so a restart never resurrects a cancelled run (R6 §6.1).
     * [delegate] then throws CancellationException to the coordinator.
     */
    fun stopAll() {
        runJob?.cancel()
    }

    /**
     * Run one `delegate_slices` batch to settlement. Validation failure
     * spawns nothing and returns [DelegateResult.validationErrors].
     * Cancellation of the caller cancels all slices and propagates.
     */
    suspend fun delegate(request: DelegateRequest): DelegateResult {
        val validation = validateDelegateRequest(request)
        if (validation.errors.isNotEmpty()) {
            return DelegateResult(slices = emptyList(), validationErrors = validation.errors)
        }
        val normalised = validation.normalised
        individuallyStopped.clear()
        _states.value = normalised.slices.map { slice ->
            SliceState(
                id = slice.id,
                role = slice.role,
                title = slice.title,
                filesTotal = slice.files.size,
            )
        }
        runJob = currentCoroutineContext()[Job]
        try {
            val results = LinkedHashMap<String, SliceResult>()
            val appliedSliceIds = mutableSetOf<String>() // merge ledger (idempotent)
            for (wave in topologicalWaves(normalised.slices)) {
                currentCoroutineContext().ensureActive()
                val runnable = wave.filter { slice ->
                    val failedDep = slice.dependsOn.firstOrNull { dep ->
                        results[dep]?.status != SliceStatus.DONE
                    }
                    if (failedDep == null) {
                        true
                    } else {
                        val result = SliceResult(
                            id = slice.id,
                            role = slice.role,
                            status = SliceStatus.FAILED,
                            stopReason = StopReason.DEPENDENCY_FAILED,
                            error = "dependency '$failedDep' did not finish",
                        )
                        results[slice.id] = result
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
                // allSettled wave: supervisorScope + per-slice catch below.
                val waveResults = supervisorScope {
                    val gate = Semaphore(permits = maxConcurrent)
                    val deferreds = runnable.map { slice ->
                        async(dispatcher) {
                            gate.withPermit { runSliceWithRetry(normalised, slice) }
                        }.also { activeJobs[slice.id] = it }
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
                            !slice.role.writesAllowed ||
                            slice.id in appliedSliceIds
                        ) continue
                        currentCoroutineContext().ensureActive()
                        results[slice.id] = mergeOne(slice, result)
                        appliedSliceIds += slice.id
                    }
                }
            }
            return DelegateResult(
                slices = normalised.slices.map { results.getValue(it.id) },
            )
        } catch (e: CancellationException) {
            // Whole-run cancel: mark everything unsettled, then propagate —
            // never swallow cancellation (R6 §6).
            _states.value = _states.value.map { state ->
                if (state.status.isTerminal) state else state.copy(
                    status = SliceStatus.CANCELLED,
                    stopReason = StopReason.CANCELLED,
                    finishedAtMs = clock(),
                )
            }
            throw e
        } finally {
            activeJobs.clear()
            if (runJob === currentCoroutineContext()[Job]) runJob = null
        }
    }

    private suspend fun mergeOne(slice: SliceSpec, result: SliceResult): SliceResult {
        updateState(slice.id) {
            it.copy(status = SliceStatus.MERGING, detail = "মার্জ হচ্ছে…")
        }
        return try {
            val outcome = merger!!.merge(slice, result)
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.DONE,
                    detail = if (outcome.heldBack.isEmpty()) "শেষ" else
                        "${outcome.heldBack.size}টি ফাইল আটকে আছে",
                    filesDone = outcome.applied.size,
                )
            }
            result.copy(filesMerged = outcome.applied, filesHeldBack = outcome.heldBack)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = "merge failed: ${e.message ?: e.javaClass.simpleName}"
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.FAILED,
                    error = message,
                    stopReason = StopReason.MERGE_ERROR,
                    finishedAtMs = clock(),
                )
            }
            result.copy(
                status = SliceStatus.FAILED,
                stopReason = StopReason.MERGE_ERROR,
                error = message,
                filesHeldBack = result.filesWritten,
            )
        }
    }

    /**
     * One slice, with the single allowed retry (transient failure only,
     * R6 §4). Returns a result for every outcome except whole-run
     * cancellation, which propagates.
     */
    private suspend fun runSliceWithRetry(
        request: DelegateRequest,
        slice: SliceSpec,
    ): SliceResult {
        val startedAt = clock()
        updateState(slice.id) {
            it.copy(status = SliceStatus.RUNNING, startedAtMs = startedAt, detail = "চলছে…")
        }
        var attempt = 0
        while (true) {
            attempt++
            try {
                val timeoutMs = (slice.timeoutMs ?: slice.role.timeoutMs)
                    .coerceIn(1L, MAX_TIMEOUT_MS)
                val outcome = withTimeout(timeoutMs) {
                    runner.run(
                        SliceContext(
                            request = request,
                            slice = slice,
                            systemPrompt = systemPromptFor(
                                role = slice.role,
                                goal = request.goal,
                                architecture = request.architecture,
                                slice = slice,
                            ),
                            stagingDir = stagingRoot?.let { staging ->
                                // Defence in depth if validation was bypassed:
                                // staging must stay a direct child of the root.
                                val rootCanonical = staging.canonicalFile
                                val dir = File(rootCanonical, slice.id).canonicalFile
                                dir.takeIf { it.parentFile == rootCanonical }
                            },
                            attempt = attempt,
                            progress = { detail, tool, filesDone ->
                                updateState(slice.id) { state ->
                                    state.copy(
                                        detail = detail,
                                        currentTool = tool ?: state.currentTool,
                                        filesDone = filesDone ?: state.filesDone,
                                    )
                                }
                            },
                        ),
                    )
                }
                val written = outcome.filesWritten
                    .mapNotNull { canonicalisePath(it) }
                    .distinctBy { it.lowercase() }
                val summary = outcome.summary.take(MAX_SUMMARY_CHARS)
                updateState(slice.id) {
                    it.copy(
                        status = SliceStatus.DONE,
                        detail = "শেষ",
                        currentTool = null,
                        filesDone = if (slice.role.writesAllowed) written.size else it.filesDone,
                        finishedAtMs = clock(),
                        tokensIn = outcome.tokensIn,
                        tokensOut = outcome.tokensOut,
                        summary = summary,
                        stopReason = outcome.stopReason,
                    )
                }
                return SliceResult(
                    id = slice.id,
                    role = slice.role,
                    status = SliceStatus.DONE,
                    stopReason = outcome.stopReason,
                    summary = summary,
                    filesWritten = written,
                    tokensIn = outcome.tokensIn,
                    tokensOut = outcome.tokensOut,
                    elapsedMs = clock() - startedAt,
                    attempts = attempt,
                )
            } catch (e: TimeoutCancellationException) {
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
                )
            } catch (e: CancellationException) {
                if (slice.id in individuallyStopped) {
                    return settleFailed(
                        slice, startedAt, attempt,
                        status = SliceStatus.CANCELLED,
                        stopReason = StopReason.CANCELLED,
                        error = null,
                    )
                }
                throw e // whole-run cancel: propagate, never swallow
            } catch (e: TransientSliceException) {
                if (attempt < 2) {
                    updateState(slice.id) {
                        it.copy(detail = "আবার চেষ্টা হচ্ছে… (${e.message ?: "transient"})")
                    }
                    continue
                }
                return settleFailed(
                    slice, startedAt, attempt,
                    status = SliceStatus.FAILED,
                    stopReason = StopReason.ERROR,
                    error = e.message ?: "transient failure",
                )
            } catch (e: Exception) {
                return settleFailed(
                    slice, startedAt, attempt,
                    status = SliceStatus.FAILED,
                    stopReason = StopReason.ERROR,
                    error = (e.message ?: e.javaClass.simpleName).take(500),
                )
            }
        }
    }

    /** Settles a slice whose Deferred was cancelled by [stopSlice]. */
    private fun cancelledResult(slice: SliceSpec): SliceResult {
        val state = _states.value.firstOrNull { it.id == slice.id }
        if (state?.status != SliceStatus.CANCELLED) {
            updateState(slice.id) {
                it.copy(
                    status = SliceStatus.CANCELLED,
                    detail = "বন্ধ করা হয়েছে",
                    currentTool = null,
                    finishedAtMs = clock(),
                    stopReason = StopReason.CANCELLED,
                )
            }
        }
        return SliceResult(
            id = slice.id,
            role = slice.role,
            status = SliceStatus.CANCELLED,
            stopReason = StopReason.CANCELLED,
            elapsedMs = state?.elapsedMs(clock()) ?: 0L,
        )
    }

    private fun settleFailed(
        slice: SliceSpec,
        startedAt: Long,
        attempt: Int,
        status: SliceStatus,
        stopReason: StopReason,
        error: String?,
    ): SliceResult {
        updateState(slice.id) {
            it.copy(
                status = status,
                detail = when (status) {
                    SliceStatus.CANCELLED -> "বন্ধ করা হয়েছে"
                    else -> error ?: "ব্যর্থ"
                },
                currentTool = null,
                finishedAtMs = clock(),
                error = error,
                stopReason = stopReason,
            )
        }
        return SliceResult(
            id = slice.id,
            role = slice.role,
            status = status,
            stopReason = stopReason,
            error = error,
            elapsedMs = clock() - startedAt,
            attempts = attempt,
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

    companion object {
        /**
         * JSON schema for registering `delegate_slices` with the coordinator
         * model (depth 0 only — never offered to subagents).
         */
        const val DELEGATE_SLICES_TOOL_NAME = "delegate_slices"

        val DELEGATE_SLICES_TOOL_SCHEMA: String = """
            {
              "name": "delegate_slices",
              "description": "Delegate 2-6 independent slices to background subagents running in parallel waves (max 2 at once). Coder slices must own disjoint file sets. Returns after all slices settle, with per-slice status, merged files and summary. Use only when the work splits cleanly; otherwise do it yourself.",
              "parameters": {
                "type": "object",
                "properties": {
                  "goal": {"type": "string"},
                  "architecture": {"type": "string", "description": "Shared contracts every slice must follow, max 2000 chars."},
                  "slices": {
                    "type": "array", "minItems": 2, "maxItems": 6,
                    "items": {
                      "type": "object",
                      "properties": {
                        "id": {"type": "string"},
                        "role": {"type": "string", "enum": ["research", "coder", "reviewer"]},
                        "title": {"type": "string"},
                        "files": {"type": "array", "items": {"type": "string"}},
                        "depends_on": {"type": "array", "items": {"type": "string"}},
                        "prompt": {"type": "string", "maxLength": 4000},
                        "acceptance": {"type": "string"}
                      },
                      "required": ["id", "role", "title", "prompt"]
                    }
                  }
                },
                "required": ["goal", "slices"]
              }
            }
        """.trimIndent()
    }
}
