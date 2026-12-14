package com.farid.websitebuilder.net

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume

/**
 * Render wake-on-open.
 *
 * Both Render free instances (the API and the heavy worker) sleep after
 * ~15 min idle and take tens of seconds to boot. The moment the app
 * opens we ping both health endpoints in parallel, in the background,
 * and keep retrying with backoff for up to [RenderWake.TIMEOUT_MS], so
 * by the time the user sends the first message the servers are usually
 * already up. Nothing here blocks the chat: the ping loop runs on its
 * own IO scope, carries no keys/tokens, and the UI only observes
 * [RenderWake.state] to show a small chip.
 *
 * "Ready" means the instance answered at all with a non-5xx status:
 * a 404/401/403 from the worker's `/internal/health` still proves the
 * instance is awake (the route may not be public), so it counts as
 * ready. 502/503/504 (Render edge while booting), 408 and IO errors
 * (timeout/refused/DNS) count as still waking and are retried.
 *
 * ## Coordinator wiring (exact hook lines; MainActivity not edited here)
 *
 * Call `start()` from `MainActivity.onCreate` — deliberately NOT from
 * `App.onCreate`, so a background process start (FCM push, boot
 * receiver) does not wake Render and burn free hours when nobody is
 * looking at the app. `start()` is idempotent: rotation/re-entry while
 * waking, or within 5 min of a successful wake, is a no-op.
 *
 * Imports to add to MainActivity (Gravity, ViewGroup, FrameLayout,
 * TextView, ContextCompat, lifecycleScope, delay, launch already there):
 * ```kotlin
 * import com.farid.websitebuilder.net.RenderWake
 * import com.farid.websitebuilder.net.RenderWakeState
 * ```
 *
 * In `onCreate`, after `observeServiceStates()`:
 * ```kotlin
 * RenderWake.start() // background ping; chat is usable immediately
 * val wakeChip = TextView(this).apply {
 *     visibility = View.GONE
 *     textSize = 12f
 *     setPadding(28, 12, 28, 12)
 *     setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
 *     background = android.graphics.drawable.GradientDrawable().apply {
 *         cornerRadius = 40f
 *         setColor(ContextCompat.getColor(this@MainActivity, R.color.surface))
 *     }
 * }
 * (findViewById<View>(android.R.id.content) as ViewGroup).addView(
 *     wakeChip,
 *     FrameLayout.LayoutParams(
 *         ViewGroup.LayoutParams.WRAP_CONTENT,
 *         ViewGroup.LayoutParams.WRAP_CONTENT,
 *         Gravity.TOP or Gravity.CENTER_HORIZONTAL,
 *     ).apply { topMargin = (56 * resources.displayMetrics.density).toInt() },
 * )
 * lifecycleScope.launch {
 *     RenderWake.state.collect { s ->
 *         val text = s.chipText
 *         wakeChip.text = text ?: ""
 *         wakeChip.visibility = if (text == null) View.GONE else View.VISIBLE
 *         if (s is RenderWakeState.Ready) {
 *             delay(3_000)
 *             if (RenderWake.state.value == s) wakeChip.visibility = View.GONE
 *         }
 *     }
 * }
 * ```
 */
sealed interface RenderWakeState {

    /** Chip label, or null to hide the chip. */
    val chipText: String?

    /** Legacy alias for [chipText]. */
    val chipTextBn: String? get() = chipText

    /** Never started, or stopped. Chip hidden. */
    data object Idle : RenderWakeState {
        override val chipText: String? = null
    }

    /** Pinging; [attempt] is the 1-based round, flags fill in as each side answers. */
    data class Waking(
        val attempt: Int,
        val elapsedMs: Long,
        val apiReady: Boolean,
        val workerReady: Boolean,
    ) : RenderWakeState {
        override val chipText: String
            get() = if (elapsedMs < 10_000) {
                "Server waking up…"
            } else {
                "Server waking up… ${elapsedMs / 1000}s"
            }
    }

    /** Both instances answered. [apiCode]/[workerCode] are the last HTTP codes seen. */
    data class Ready(
        val elapsedMs: Long,
        val apiCode: Int?,
        val workerCode: Int?,
    ) : RenderWakeState {
        override val chipText: String = "Server ready ✓"
    }

    /**
     * Gave up after the timeout. Chat still works (the first real
     * request will wake the server the slow way); the next app open
     * retries. [apiReady]/[workerReady] say which side did answer.
     */
    data class Failed(
        val elapsedMs: Long,
        val apiReady: Boolean,
        val workerReady: Boolean,
        val lastApiCode: Int?,
        val lastWorkerCode: Int?,
    ) : RenderWakeState {
        override val chipText: String = "Server slow — chat can still be used"
    }
}

/**
 * The retry loop, separated from the [RenderWake] singleton so unit
 * tests can drive it with a fake [ping] and a test scope.
 *
 * @param ping returns the HTTP status code for [url], or null on any
 *   IO failure (timeout, refused, DNS). Must be cancellation-cooperative.
 * @param nowMs clock for elapsed/freshness bookkeeping. Defaults to
 *   a monotonic clock: the wall clock can jump backwards (NTP, user
 *   change), which made elapsed negative and stretched the wake
 *   budget far past [timeoutMs].
 */
class RenderWakePinger(
    private val ping: suspend (url: String) -> Int?,
    private val scope: CoroutineScope,
    private val timeoutMs: Long = RenderWake.TIMEOUT_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val _state = MutableStateFlow<RenderWakeState>(RenderWakeState.Idle)
    val state: StateFlow<RenderWakeState> = _state.asStateFlow()

    private val lock = Any()
    private var job: Job? = null
    private var lastFinishedAtMs: Long = 0L

    // Generation guard (L8): stop()+start() must not let the old
    // loop's final state write land on top of the new loop's chip.
    private var generation: Long = 0L

    /**
     * Start waking (no-op if already waking, freshly ready, or in the
     * post-failure cooldown). [force] bypasses the freshness/cooldown
     * checks but never runs two loops at once. Returns immediately.
     */
    fun start(force: Boolean = false) {
        synchronized(lock) {
            if (job?.isActive == true) {
                // Pass-5 L10: Ready/Failed already published but the
                // loop has not quite exited — a forced start must
                // not be swallowed by that finishing window.
                val finishing = _state.value is RenderWakeState.Ready ||
                    _state.value is RenderWakeState.Failed
                if (!force || !finishing) return
                generation++ // invalidate the finishing loop's writes
                job?.cancel()
                job = null
            }
            if (!force) {
                val ageMs = nowMs() - lastFinishedAtMs
                when (_state.value) {
                    is RenderWakeState.Ready ->
                        if (ageMs < READY_FRESH_MS) return
                    is RenderWakeState.Failed ->
                        if (ageMs < FAILED_COOLDOWN_MS) return
                    else -> Unit
                }
            }
            val gen = ++generation
            job = scope.launch { runLoop(gen) }
        }
    }

    /** Cancel the loop (in-flight pings are cancelled too) and hide the chip. */
    fun stop() {
        synchronized(lock) {
            generation++ // invalidate the old loop's pending writes
            job?.cancel()
            job = null
            // Pass-4 L5: stop() also clears Ready/Failed, or an
            // immediate start() is a freshness-window no-op despite
            // the explicit stop.
            _state.value = RenderWakeState.Idle
            lastFinishedAtMs = 0L
        }
    }

    private fun publish(gen: Long, next: RenderWakeState) {
        synchronized(lock) {
            if (gen == generation) _state.value = next
        }
    }

    /**
     * Ticker elapsed update as a CAS on the CURRENT state under the
     * lock (pass-3 L3): copying a state read outside the lock could
     * republish a stale attempt/flags over a newer Waking value.
     */
    private fun publishElapsed(gen: Long, startedAtMs: Long) {
        synchronized(lock) {
            if (gen != generation) return
            val current = _state.value
            if (current is RenderWakeState.Waking) {
                _state.value = current.copy(
                    elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L),
                )
            }
        }
    }

    private suspend fun runLoop(gen: Long) {
        val startedAtMs = nowMs()
        var apiCode: Int? = null
        var workerCode: Int? = null
        var apiReady = false
        var workerReady = false
        var attempt = 0
        // Tick the chip's elapsed seconds while a round/backoff waits
        // (L8): without this the counter jumps once per round.
        // Child SupervisorJob: the ticker is cosmetic, so its
        // failure must never cancel the wake loop it merely
        // annotates (a plain child launch propagates failure to
        // the parent), while parent cancellation still stops it.
        val ticker = CoroutineScope(
            currentCoroutineContext() +
                SupervisorJob(currentCoroutineContext()[Job]),
        ).launch {
            while (isActive) {
                delay(1_000L)
                runCatching { publishElapsed(gen, startedAtMs) }
            }
        }
        try {
            while (true) {
                attempt++
                publish(gen, RenderWakeState.Waking(
                    attempt = attempt,
                    elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L),
                    apiReady = apiReady,
                    workerReady = workerReady,
                ))
                // Both sides in parallel; a side that already answered
                // is not pinged again. The round is capped at the time
                // left in the budget so we never run past ~timeoutMs.
                val remainingMs = timeoutMs - (nowMs() - startedAtMs)
                if (remainingMs <= 0) break
                val round = withTimeoutOrNull(remainingMs) {
                    coroutineScope {
                        // Pass-4 L5: a non-IO ping exception must
                        // not escape runLoop leaving the chip stuck
                        // in Waking; it is just a failed round.
                        val api = if (apiReady) null else async {
                            try {
                                ping(RenderWake.API_HEALTH_URL)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: VirtualMachineError) {
                                throw e
                            } catch (e: Throwable) {
                                // Pass-5 L10: an Error from ping is a
                                // failed round, not a stuck Waking.
                                null
                            }
                        }
                        val worker = if (workerReady) null else async {
                            try {
                                ping(RenderWake.WORKER_HEALTH_URL)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: VirtualMachineError) {
                                throw e
                            } catch (e: Throwable) {
                                // Pass-5 L10: an Error from ping is a
                                // failed round, not a stuck Waking.
                                null
                            }
                        }
                        (api?.await() to worker?.await())
                    }
                } ?: break
                round.first?.let { apiCode = it }
                round.second?.let { workerCode = it }
                if (!apiReady) apiReady = isAwake(apiCode)
                if (!workerReady) workerReady = isAwake(workerCode)
                if (apiReady && workerReady) {
                    publish(
                        gen,
                        RenderWakeState.Ready(
                            elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L),
                            apiCode = apiCode,
                            workerCode = workerCode,
                        ),
                    )
                    return
                }
                val leftMs = timeoutMs - (nowMs() - startedAtMs)
                if (leftMs <= 0) break
                delay(minOf(backoffMs(attempt), leftMs))
            }
            publish(
                gen,
                RenderWakeState.Failed(
                    elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L),
                    apiReady = apiReady,
                    workerReady = workerReady,
                    lastApiCode = apiCode,
                    lastWorkerCode = workerCode,
                ),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            // Ping failures are already per-round, but anything
            // else escaping the loop (clock, publish, backoff)
            // left the chip stuck in Waking forever. Land on
            // Failed instead; the next start() can retry after
            // the cooldown.
            publish(
                gen,
                RenderWakeState.Failed(
                    elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L),
                    apiReady = apiReady,
                    workerReady = workerReady,
                    lastApiCode = apiCode,
                    lastWorkerCode = workerCode,
                ),
            )
        } finally {
            ticker.cancel()
            synchronized(lock) {
                if (gen == generation) lastFinishedAtMs = nowMs()
            }
        }
    }

    companion object {
        /** A Ready result is trusted this long (Render sleeps at ~15 min idle). */
        const val READY_FRESH_MS = 5 * 60_000L

        /** After a failure, plain start() waits this long before retrying. */
        const val FAILED_COOLDOWN_MS = 20_000L

        /**
         * Any non-5xx answer proves the instance is up — including a
         * worker 404/401 on `/internal/health`. 408/5xx/null = waking.
         */
        fun isAwake(code: Int?): Boolean =
            code != null && code in 200..499 && code != 408

        /** Delay after round [attempt]: 2s, 3s, 5s, 8s, then 10s flat. */
        fun backoffMs(attempt: Int): Long = when (attempt) {
            1 -> 2_000L
            2 -> 3_000L
            3 -> 5_000L
            4 -> 8_000L
            else -> 10_000L
        }
    }
}

/** App-wide singleton the UI talks to. See the file doc for wiring. */
object RenderWake {

    const val API_HEALTH_URL =
        "https://website-builder-agent-1vp3.onrender.com/api/health"
    const val WORKER_HEALTH_URL =
        "https://website-builder-worker-de86.onrender.com/internal/health"

    /** Total wake budget: Render cold boots are usually well under this. */
    const val TIMEOUT_MS = 90_000L

    private val pinger = RenderWakePinger(
        ping = ::okHttpPing,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    val state: StateFlow<RenderWakeState> = pinger.state

    /** Fire-and-forget; safe to call on every app open / rotation. */
    fun start(force: Boolean = false) = pinger.start(force)

    fun stop() = pinger.stop()

    /**
     * One health GET on the shared discovery client (8 s call timeout,
     * https-only guard, app User-Agent; no auth headers ever). Async
     * enqueue so no thread blocks, and coroutine cancellation cancels
     * the OkHttp call.
     */
    private suspend fun okHttpPing(url: String): Int? =
        suspendCancellableCoroutine { cont ->
            val call = Http.discovery.newCall(
                Request.Builder().url(url).get().build(),
            )
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    // use{}: close even if reading the code throws,
                    // or the connection leaks out of the shared pool.
                    val code = response.use { it.code }
                    if (cont.isActive) cont.resume(code)
                }
            })
        }
}
