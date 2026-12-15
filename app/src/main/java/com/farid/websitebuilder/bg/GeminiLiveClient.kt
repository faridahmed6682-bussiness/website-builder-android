package com.farid.websitebuilder.bg

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One leased own-Gemini key for a Live session. Value never logged. */
class LiveKeyLease(
    val id: String,
    val value: String,
    val isStillValid: () -> Boolean,
    val recordSuccess: () -> Unit,
    val recordFailure: (Int) -> Unit,
)

/** How one connect attempt ended; decides whether its key may be reused. */
/** SETUP_FAILED = explicit model/setup rejection (next model);
 *  TRANSIENT_FAILED = timeout/network/unknown (next key, same model). */
enum class LiveConnectOutcome {
    CONNECTED, KEY_REJECTED, SETUP_FAILED, TRANSIENT_FAILED
}

/** Pure helpers (JVM-testable, no org.json). */
object GeminiLiveProtocol {
    const val INPUT_RATE = 16000
    const val OUTPUT_RATE = 24000

    // Memory caps (H2): every server-controlled size below was
    // unbounded — one hostile/buggy frame could OOM the call.
    /** Max chars in one server frame, checked BEFORE JSONObject
     *  parsing. ~15 s of base64 audio at [OUTPUT_RATE] is ~1M
     *  chars; real chunks are far smaller. */
    const val MAX_MESSAGE_CHARS = 1_000_000
    /** Per-turn transcript buffer cap (input and output each). */
    const val MAX_TRANSCRIPT_CHARS = 16_000
    /** modelTurn parts processed per frame; the rest are dropped. */
    const val MAX_PARTS_PER_FRAME = 32
    /** functionCalls executed per frame (only 2 tools exist);
     *  excess calls get an honest refusal, then are dropped. */
    const val MAX_FUNCTION_CALLS_PER_FRAME = 4
    /** toolCallCancellation ids processed per frame. */
    const val MAX_CANCELLATION_IDS_PER_FRAME = 64
    /** Tool jobs running+queued on the serial tool mutex. */
    const val MAX_QUEUED_TOOL_JOBS = 4
    /** Queued+playing PCM ceiling: ~8 s at 24 kHz/16-bit/mono.
     *  Chunks past it are dropped, never queued unbounded. */
    const val MAX_QUEUED_PCM_BYTES = OUTPUT_RATE * 2 * 8
    /** One part's base64 audio ceiling (~4 s); larger parts are
     *  dropped before Base64.decode allocates for them. */
    const val MAX_PCM_BASE64_CHARS = 256 * 1024

    /**
     * Append at most up to [cap] total chars (head kept, tail
     * dropped). Returns false when the buffer was already full.
     * Only the room-sized slice of [chunk] is copied, so a huge
     * chunk inside a capped frame cannot blow the buffer, and
     * the per-chunk `toString()` the listener needs stays
     * bounded instead of quadratic in an unbounded transcript.
     */
    fun appendCapped(
        buf: StringBuilder,
        chunk: String,
        cap: Int = MAX_TRANSCRIPT_CHARS,
    ): Boolean {
        val room = cap - buf.length
        if (room <= 0 || chunk.isEmpty()) return false
        buf.append(chunk, 0, minOf(room, chunk.length))
        return true
    }

    /**
     * Atomically reserve [amount] against [cap] on [counter];
     * false (nothing reserved) when it would exceed the cap.
     * Used for queued PCM bytes and queued tool jobs so racing
     * OkHttp callback threads cannot overshoot either bound.
     */
    fun tryReserve(
        counter: AtomicInteger,
        amount: Int,
        cap: Int,
    ): Boolean {
        if (amount <= 0 || amount > cap) return false
        while (true) {
            val cur = counter.get()
            if (cur > cap - amount) return false
            if (counter.compareAndSet(cur, cur + amount)) return true
        }
    }

    /** "models/gemini-3.8-live" and stray characters must not break setup. */
    fun normalizeModel(model: String): String =
        model.trim().removePrefix("models/")
            .filter { it.isLetterOrDigit() || it == '-' || it == '.' || it == '_' }

    /**
     * JSON string escaping that cannot produce invalid JSON: control
     * characters are escaped, and truncation happens BEFORE escaping
     * (the old escape-then-take cut `\n`/`\"` pairs in half and left
     * raw tabs/control bytes in tool responses, so the server
     * rejected the toolResponse and the model never spoke the result).
     */
    fun escapeJson(text: String, maxChars: Int = 6000): String {
        var raw = text.take(maxChars)
        if (raw.isNotEmpty() && raw.last().isHighSurrogate()) {
            raw = raw.dropLast(1)
        }
        val out = StringBuilder(raw.length + 16)
        for (c in raw) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ') {
                    out.append("\\u%04x".format(c.code))
                } else {
                    out.append(c)
                }
            }
        }
        return out.toString()
    }

    fun setupJson(model: String): String {
        val m = normalizeModel(model)
        return """{"setup":{"model":"models/$m","generationConfig":{"responseModalities":["AUDIO"]},"systemInstruction":{"parts":[{"text":"You are the Website Builder assistant in a live voice call. Reply in the user's language, Bengali first. For any task that needs tools, files, browsing, building a website, or actions, call run_agent_task with the full request, then speak its result briefly. If the user asks to end or hang up the call, call end_call. Keep spoken replies short."}]},"inputAudioTranscription":{},"outputAudioTranscription":{},"tools":[{"functionDeclarations":[{"name":"run_agent_task","description":"Run the full agent with all tools/skills to do a task (build website, browse, files, GitHub, etc.) and return its result.","parameters":{"type":"OBJECT","properties":{"request":{"type":"STRING","description":"The user's full request"}},"required":["request"]}},{"name":"end_call","description":"Hang up the live call when the user asks to end it.","parameters":{"type":"OBJECT","properties":{}}}]}]}}"""
    }

    fun audioJson(base64Pcm: String): String =
        """{"realtimeInput":{"audio":{"data":"$base64Pcm","mimeType":"audio/pcm;rate=$INPUT_RATE"}}}"""

    fun toolResponseJson(id: String, name: String, result: String): String =
        """{"toolResponse":{"functionResponses":[{"id":"${escapeJson(id, 200)}","name":"${escapeJson(name, 200)}","response":{"result":"${escapeJson(result)}"}}]}}"""

    /** Attempt order: models outer, keys inner, bounded. */
    fun attemptPlan(models: List<String>, maxKeysPerModel: Int): List<Pair<String, Int>> =
        models.flatMap { m -> (0 until maxKeysPerModel).map { m to it } }

    /**
     * Only an auth/quota rejection burns the key for the remaining
     * models. A setup failure (e.g. gemini-4-live not existing yet)
     * says nothing about the key: excluding those keys globally meant
     * a pool of <=3 keys never got to try the working fallback model.
     */
    fun keyStaysExcluded(outcome: LiveConnectOutcome): Boolean =
        outcome == LiveConnectOutcome.KEY_REJECTED

    /** Classify a pre-setup socket close; returns outcome + HTTP-ish code. */
    fun closeOutcome(reason: String): Pair<LiveConnectOutcome, Int> {
        val r = reason.lowercase()
        return when {
            "quota" in r || "rate limit" in r || "resource_exhausted" in r ->
                LiveConnectOutcome.KEY_REJECTED to 429
            "api key" in r || "permission" in r || "unauthenticated" in r ||
                "unauthorized" in r ->
                LiveConnectOutcome.KEY_REJECTED to 403
            // Only an EXPLICIT model/setup rejection breaks to the
            // next model. A bare/generic close (network drop, server
            // restart, goAway) says nothing about the model: treating
            // it as SETUP_FAILED skipped every remaining key AND the
            // model on a transient blip.
            "invalid argument" in r || "invalid_argument" in r ||
                "not found" in r || "not_found" in r ||
                "unsupported" in r ->
                LiveConnectOutcome.SETUP_FAILED to 0
            else -> LiveConnectOutcome.TRANSIENT_FAILED to 0
        }
    }

    /**
     * Classify a transport failure (no setupComplete). Auth/quota
     * HTTP codes burn the key; 400/404 are the explicit model/setup
     * rejection; everything else — no response at all (code 0,
     * DNS/socket/timeout), 5xx — is transient: next key, same model.
     */
    fun failureOutcome(code: Int): Pair<LiveConnectOutcome, Int> = when {
        code == 401 || code == 403 || code == 429 ->
            LiveConnectOutcome.KEY_REJECTED to code
        code == 400 || code == 404 ->
            LiveConnectOutcome.SETUP_FAILED to code
        else -> LiveConnectOutcome.TRANSIENT_FAILED to code
    }

    /**
     * Classify a server `error` frame (pre-setup). The old code
     * completed every error frame as SETUP_FAILED to 0, discarding
     * the code/status/message: a quota/auth rejection was never
     * recorded against the key (recordFailure), the dead key stayed
     * in rotation, and — once SETUP_FAILED breaks to the next model
     * immediately — one quota-dead key would skip the remaining
     * healthy keys for a perfectly good model. Auth/quota frames
     * are KEY_REJECTED with their code so the caller records the
     * failure and tries the NEXT KEY on the same model; anything
     * else is classified below. Only an explicit model/setup
     * rejection (400/404, INVALID_ARGUMENT, NOT_FOUND) is
     * SETUP_FAILED (next model); anything else (500 INTERNAL,
     * UNAVAILABLE, unknown) is TRANSIENT_FAILED — next key on the
     * same model, because a server blip must not skip a working
     * model.
     */
    fun errorFrameOutcome(
        code: Int,
        status: String?,
        message: String?,
    ): Pair<LiveConnectOutcome, Int> {
        val text = "${status.orEmpty()} ${message.orEmpty()}".lowercase()
        return when {
            code == 429 || "resource_exhausted" in text ||
                "quota" in text || "rate limit" in text ->
                LiveConnectOutcome.KEY_REJECTED to 429
            code == 401 || code == 403 ||
                "permission_denied" in text || "unauthenticated" in text ||
                "api key" in text || "permission" in text ||
                "unauthorized" in text ->
                LiveConnectOutcome.KEY_REJECTED to
                    if (code == 401 || code == 403) code else 403
            code == 400 || code == 404 ||
                "invalid_argument" in text || "not_found" in text ||
                "failed_precondition" in text ->
                LiveConnectOutcome.SETUP_FAILED to 0
            else -> LiveConnectOutcome.TRANSIENT_FAILED to 0
        }
    }

    /**
     * A setup failure is about the MODEL (missing/unsupported/bad
     * setup), not the key: retrying the remaining keys against the
     * same model only delays the working fallback model by up to
     * MAX_KEYS_PER_MODEL setup timeouts. Break to the next model
     * immediately; the keys stay usable there. KEY_REJECTED is the
     * opposite: same model, next key.
     */
    fun breakToNextModelImmediately(outcome: LiveConnectOutcome): Boolean =
        outcome == LiveConnectOutcome.SETUP_FAILED
}
/**
 * Atomic socket claim with a generation counter (concurrency H2).
 *
 * The old `@Volatile var activeSocket` made every claim/clear a
 * check-then-act pair on OkHttp callback threads racing the
 * connect coroutine: a timed-out attempt's late `onOpen` could
 * re-claim its dead socket after the timeout cleared it (blocking
 * the next attempt's claim, whose frames then dropped as stale),
 * a stale `onFailure` could clear a newer attempt's socket, and
 * `stop()` could miss a socket claimed just after it read the
 * field. Here (generation, socket) is ONE [AtomicReference] state
 * and every transition is a CAS on the whole state:
 *  - [beginAttempt] bumps the generation and clears the slot, so
 *    every callback from earlier attempts is stale by construction;
 *  - [claim] only succeeds for the current generation into an
 *    empty (or own) slot, and never once [isStopped];
 *  - [invalidateAttempt] / [invalidateCurrent] bump the generation
 *    while clearing, so a late claim from the invalidated attempt
 *    can never resurrect its socket, and a stale attempt cannot
 *    clear a newer attempt's claim.
 * Generic over the socket type so it is JVM-unit-testable without
 * OkHttp/Android.
 */
internal class AtomicSocketClaim<T : Any>(
    private val isStopped: () -> Boolean = { false },
) {
    private data class State<T : Any>(val generation: Int, val socket: T?)

    private val state = AtomicReference(State<T>(0, null))

    /** The currently claimed socket, if any. */
    fun current(): T? = state.get().socket

    /** True when [socket] is the claimed one (frame gate). */
    fun isCurrent(socket: T): Boolean = state.get().socket === socket

    /**
     * Start a new attempt: bump the generation, clear the slot.
     * Returns the new generation and the evicted socket (caller
     * cancels it; normally null — the previous attempt already
     * cleaned up, this is the belt-and-braces path).
     */
    fun beginAttempt(): Pair<Int, T?> {
        while (true) {
            val cur = state.get()
            val next = State<T>(cur.generation + 1, null)
            if (state.compareAndSet(cur, next)) {
                return next.generation to cur.socket
            }
        }
    }

    /**
     * Claim [socket] for attempt [generation]. Idempotent for the
     * same socket (post-creation claim + `onOpen` claim); false
     * when the generation is stale, another socket holds the slot,
     * or the client is stopping.
     */
    fun claim(socket: T, generation: Int): Boolean {
        while (true) {
            if (isStopped()) return false
            val cur = state.get()
            if (cur.generation != generation) return false
            if (cur.socket === socket) return true
            if (cur.socket != null) return false
            if (state.compareAndSet(cur, State(generation, socket))) {
                return true
            }
        }
    }

    /**
     * Invalidate attempt [generation] (timeout / failure / close /
     * non-connected cleanup): bump the generation and clear the
     * slot, but only if that attempt is still the current
     * generation — a stale attempt must not clear a newer claim.
     * Returns true when [socket] was the claimed one (the caller
     * may surface a session error); false when it never claimed
     * or a newer attempt already owns the slot.
     */
    fun invalidateAttempt(socket: T, generation: Int): Boolean {
        while (true) {
            val cur = state.get()
            if (cur.generation != generation) return false
            val wasClaimed = cur.socket === socket
            if (state.compareAndSet(
                    cur, State<T>(cur.generation + 1, null),
                )
            ) {
                return wasClaimed
            }
        }
    }

    /**
     * Invalidate whatever session is current (stop / goAway /
     * capture failure / post-setup error): bump the generation,
     * clear the slot, return the evicted socket for the caller to
     * close. A claim racing this either lands first (and is the
     * socket returned/closed here) or fails its CAS / generation
     * recheck afterwards — it can never slip in after the clear.
     */
    fun invalidateCurrent(): T? {
        while (true) {
            val cur = state.get()
            if (state.compareAndSet(
                    cur, State<T>(cur.generation + 1, null),
                )
            ) {
                return cur.socket
            }
        }
    }

    /**
     * Invalidate only if [socket] is still the claimed one (a
     * delayed error/goAway frame from a dead attempt must not
     * tear down the newer session). Returns the socket to close,
     * or null when it was no longer current.
     */
    fun invalidateIfCurrent(socket: T): T? {
        while (true) {
            val cur = state.get()
            if (cur.socket !== socket) return null
            if (state.compareAndSet(
                    cur, State<T>(cur.generation + 1, null),
                )
            ) {
                return socket
            }
        }
    }
}


/**
 * Real Gemini Live transport: WebSocket BidiGenerateContent, 16k PCM in,
 * 24k PCM out, setupComplete-gated, gemini-4-live first then
 * gemini-3.8-live (order supplied by caller), own-key lease rotation.
 * Tool calls route to [agentRunner] (full agent/tools), result returned
 * as toolResponse so spoken actions actually execute, incl. background
 * (hosted by the mic FGS service). [agentRunner] receives
 * (modelRequest, userTranscript, progress): the run_agent_task
 * request arg is authored by the Live model, so browser intent
 * must be detected on the user's final input transcript alone —
 * a model paraphrase like "open GitHub in the browser" must not
 * unlock browse_* the user never explicitly asked for.
 */
class GeminiLiveClient(
    context: Context,
    private val models: List<String>,
    private val keyProvider: (excludeIds: Set<String>) -> LiveKeyLease?,
    private val agentRunner:
        suspend (String, String, (String) -> Unit) -> String,
) : GeminiLiveTransport {

    @Suppress("unused")
    private val appContext = context.applicationContext
    override val isAvailable: Boolean =
        models.any { GeminiLiveProtocol.normalizeModel(it).isNotEmpty() }

    // Last line of defence: an uncaught throw in a launched job
    // (e.g. AudioRecord read/state when the mic is taken/released)
    // must surface as a call error, never crash the process.
    private val crashGuard = CoroutineExceptionHandler { _, e ->
        if (e !is CancellationException && !stopped.get()) {
            runCatching {
                listener?.onError("Live call hit an error — tap to restart.")
            }
        }
    }
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + crashGuard)
    // Playback writes must stay in chunk order: scope (IO) launched one
    // job per chunk, so writes raced/reordered and audio garbled.
    private val playbackDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "live-playback").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val playbackScope =
        CoroutineScope(SupervisorJob() + playbackDispatcher + crashGuard)
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /**
     * The one claimed socket + attempt generation (H2, see
     * [AtomicSocketClaim]). Read via [activeSocket]; every claim /
     * clear goes through the claim object, never a bare assignment.
     */
    private val socketClaim = AtomicSocketClaim<WebSocket> { stopped.get() }
    private val activeSocket: WebSocket? get() = socketClaim.current()
    /** Lease of the CONNECTED session, for recording a post-setup
     *  quota/auth error frame against its key (cleared once used). */
    @Volatile private var connectedLease: LiveKeyLease? = null
    @Volatile private var listener: LiveCallListener? = null
    @Volatile private var muted = false
    @Volatile private var suspended = false
    @Volatile private var ducked = false
    @Volatile private var toolRunning = false
    @Volatile private var toolResultMirroredThisTurn = false
    private val stopped = AtomicBoolean(false)
    private val captureFailed = AtomicBoolean(false)
    private val playbackGeneration = AtomicInteger(0)
    private val trackLock = Any()
    private val captureLock = Any()
    private val toolMutex = Mutex()
    private val toolJobsById = mutableMapOf<String, Job>()
    /** Running+queued tool jobs (H2 cap, incl. empty-id calls). */
    private val toolJobCount = AtomicInteger(0)
    /** Queued+playing PCM bytes (H2 bounded playback queue). */
    private val queuedPcmBytes = AtomicInteger(0)
    private val seenToolCallIds = LinkedHashSet<String>()
    private var recordJob: Job? = null
    private var recorder: AudioRecord? = null
    private var effects: List<AudioEffect> = emptyList()
    private var track: AudioTrack? = null
    private val inputBuf = StringBuilder()
    private val outputBuf = StringBuilder()

    override suspend fun start(listener: LiveCallListener) {
        this.listener = listener
        // Keys rejected for auth/quota stay out for every model; keys
        // that merely failed setup on one model are retried on the next.
        val authExcluded = mutableSetOf<String>()
        var sawLease = false
        var lastError = "no usable Gemini key — add one in Keys"
        val orderedModels = models
            .map { GeminiLiveProtocol.normalizeModel(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        for (model in orderedModels) {
            val excludedForModel = authExcluded.toMutableSet()
            for (attempt in 0 until MAX_KEYS_PER_MODEL) {
                if (stopped.get()) return
                val lease = withContext(Dispatchers.IO) {
                    keyProvider(excludedForModel)
                } ?: break // no key left for THIS model; try next
                sawLease = true
                excludedForModel += lease.id
                if (!lease.isStillValid()) {
                    lastError = "key session changed"
                    continue
                }
                when (val outcome = connectOnce(model, lease)) {
                    LiveConnectOutcome.CONNECTED -> {
                        connectedLease = lease
                        lease.recordSuccess()
                        listener.onCallStatus("Live call", "Connected · $model")
                        listener.onPhase(LiveCallPhase.LISTENING)
                        startCapture()
                        // Stay alive until stop() / socket death.
                        while (!stopped.get() && activeSocket != null) delay(500)
                        if (!stopped.get()) {
                            // Release mic/playback BEFORE LiveCall
                            // falls back to tap-to-talk, or capture
                            // keeps the microphone against the
                            // recognizer for the rest of the call.
                            shutdownCaptureAndPlayback()
                            throw IllegalStateException("Live connection closed")
                        }
                        return
                    }
                    LiveConnectOutcome.KEY_REJECTED -> {
                        if (GeminiLiveProtocol.keyStaysExcluded(outcome)) {
                            authExcluded += lease.id
                        }
                        lastError = "Gemini key rejected for $model"
                    }
                    LiveConnectOutcome.TRANSIENT_FAILED -> {
                        // Timeout/network/unknown: not the model's
                        // fault and not the key's — try the NEXT
                        // KEY on this same model (the lease is
                        // already in excludedForModel, so rotation
                        // moves on; it stays usable on later models).
                        lastError = "connection failed for $model"
                    }
                    LiveConnectOutcome.SETUP_FAILED -> {
                        lastError = "setup failed for $model"
                        // Model-level failure: do not burn the
                        // remaining keys (and setup timeouts) on
                        // this model — next model immediately.
                        if (GeminiLiveProtocol
                                .breakToNextModelImmediately(outcome)
                        ) {
                            break
                        }
                    }
                }
            }
        }
        if (!sawLease) lastError = "no usable Gemini key — add one in Keys"
        throw IllegalStateException(lastError)
    }

    private suspend fun connectOnce(
        model: String,
        lease: LiveKeyLease,
    ): LiveConnectOutcome {
        val done = CompletableDeferred<Pair<LiveConnectOutcome, Int>>()
        // New generation (H2): every callback from earlier attempts
        // is stale from here on and can neither claim the slot nor
        // clear this attempt's claim.
        val (generation, evicted) = socketClaim.beginAttempt()
        evicted?.let { runCatching { it.cancel() } }
        val req = Request.Builder()
            .url(WS_URL)
            .header("x-goog-api-key", lease.value)
            .build()
        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Atomic claim for THIS generation (H2): a timed-out
                // attempt's late onOpen fails the generation check
                // instead of resurrecting its dead socket over (or
                // ahead of) a newer attempt's claim.
                if (done.isCompleted) return
                if (!socketClaim.claim(webSocket, generation)) return
                if (!webSocket.send(GeminiLiveProtocol.setupJson(model))) {
                    // Socket already dead: transient, next key.
                    done.complete(LiveConnectOutcome.TRANSIENT_FAILED to 0)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // A cancelled attempt's late frames must not drive the
                // live session (transcripts, tool calls, phases).
                if (!socketClaim.isCurrent(webSocket)) return
                handleMessage(text, done, webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!socketClaim.isCurrent(webSocket)) return
                // Size gate BEFORE utf8() copies the frame (H2).
                if (bytes.size > GeminiLiveProtocol.MAX_MESSAGE_CHARS) {
                    rejectOversizeMessage(done, webSocket)
                    return
                }
                handleMessage(bytes.utf8(), done, webSocket)
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                val code = response?.code ?: 0
                // Invalidate this generation atomically (H2): a
                // stale socket's late failure neither clears nor
                // errors over a newer live session, and this
                // attempt's late onOpen can no longer claim.
                val wasActive =
                    socketClaim.invalidateAttempt(webSocket, generation)
                if (!done.isCompleted) {
                    done.complete(GeminiLiveProtocol.failureOutcome(code))
                } else if (!stopped.get() && wasActive) {
                    listener?.onError("Live connection lost — tap to restart.")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socketClaim.invalidateAttempt(webSocket, generation)
                if (!done.isCompleted) {
                    done.complete(GeminiLiveProtocol.closeOutcome(reason))
                }
            }
        })
        // onOpen may not have fired yet; claim the socket so its
        // first frames are not dropped as stale. The claim is
        // atomic for this generation (H2): it fails only when the
        // attempt already died (failure/close invalidated the
        // generation) or stop() landed meanwhile — then cancel at
        // once instead of leaking an unclaimed socket until the
        // setup timeout. (Cancelling completes done via onFailure
        // when it was not already completed.)
        if (!socketClaim.claim(socket, generation)) {
            runCatching { socket.cancel() }
        }
        val awaited = withTimeoutOrNull(SETUP_TIMEOUT_MS) { done.await() }
        val (outcome, code) = awaited ?: run {
            // Setup timeout: invalidate the generation + cancel
            // first, then complete done, so late callbacks
            // (onOpen/onMessage/onFailure) see a stale generation
            // and a completed deferred and are ignored instead of
            // resurrecting this socket over the next attempt.
            socketClaim.invalidateAttempt(socket, generation)
            runCatching { socket.cancel() }
            // A setup TIMEOUT is transient (slow network/server),
            // never proof the model is bad: next key, same model.
            done.complete(LiveConnectOutcome.TRANSIENT_FAILED to 0)
            LiveConnectOutcome.TRANSIENT_FAILED to 0
        }
        if (outcome == LiveConnectOutcome.KEY_REJECTED && code != 0) {
            lease.recordFailure(code)
        }
        if (outcome != LiveConnectOutcome.CONNECTED) {
            // Invalidate before cancelling (H2) so the cancel's
            // callbacks already see a stale generation.
            socketClaim.invalidateAttempt(socket, generation)
            runCatching { socket.cancel() }
        }
        return outcome
    }

    private fun handleMessage(
        text: String,
        setupDone: CompletableDeferred<Pair<LiveConnectOutcome, Int>>? = null,
        // Socket the frame arrived on, so error/goAway teardown
        // only ever invalidates THAT socket (H2) — a delayed frame
        // from a dead attempt must not close the newer session.
        sourceSocket: WebSocket? = null,
    ) {
        // Frame-size gate BEFORE JSONObject parses it (H2): an
        // oversized frame is never parsed, retained or mirrored.
        if (text.length > GeminiLiveProtocol.MAX_MESSAGE_CHARS) {
            rejectOversizeMessage(setupDone, sourceSocket)
            return
        }
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (obj.has("setupComplete")) {
            setupDone?.complete(LiveConnectOutcome.CONNECTED to 0)
            return
        }
        if (obj.has("error")) {
            // Classify + record: quota/auth frames complete as
            // KEY_REJECTED with their code, so connectOnce records
            // the failure against the lease and start() tries the
            // next key on this model instead of breaking models.
            val err = obj.optJSONObject("error")
            val outcome = GeminiLiveProtocol.errorFrameOutcome(
                code = err?.optInt("code", 0) ?: 0,
                status = err?.optString("status"),
                message = err?.optString("message")
                    ?: obj.optString("error"),
            )
            if (setupDone != null && !setupDone.isCompleted) {
                setupDone.complete(outcome)
            } else if (!stopped.get() &&
                (sourceSocket == null ||
                    socketClaim.isCurrent(sourceSocket))
            ) {
                if (outcome.first == LiveConnectOutcome.KEY_REJECTED) {
                    // Post-setup quota/auth death: record it
                    // against the connected key (cooldown) and
                    // close now so start() throws and the call
                    // falls back instead of sitting on a dead
                    // session. Invalidate the SOURCE socket first
                    // (H2): if a newer session already claimed the
                    // slot, this delayed frame must not record
                    // against its lease or close its socket.
                    val socket = if (sourceSocket != null) {
                        socketClaim.invalidateIfCurrent(sourceSocket)
                    } else {
                        socketClaim.invalidateCurrent()
                    }
                    if (sourceSocket != null && socket == null) return
                    // Once only: lease cleared first.
                    val lease = connectedLease
                    connectedLease = null
                    if (outcome.second != 0) {
                        runCatching { lease?.recordFailure(outcome.second) }
                    }
                    listener?.onError(
                        "Live session error — continuing in tap-to-talk mode."
                    )
                    runCatching { socket?.close(1011, "live error") }
                } else {
                    listener?.onError(
                        "Live session error — tap to restart if it stops."
                    )
                }
            }
            return
        }
        obj.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) {
                flushPlayback()
                // The interrupted reply must not prefix the next one,
                // nor suppress the next turn's reply mirror.
                outputBuf.setLength(0)
                toolResultMirroredThisTurn = false
                listener?.onPhase(
                    if (toolRunning) LiveCallPhase.THINKING
                    else LiveCallPhase.LISTENING,
                )
            }
            sc.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let {
                    // Capped append (H2): past the cap the head is
                    // kept and further chunks dropped, so neither
                    // the buffer nor the per-chunk toString() copy
                    // grows without bound over a long turn.
                    if (GeminiLiveProtocol.appendCapped(inputBuf, it)) {
                        listener?.onTranscript(inputBuf.toString(), false)
                    }
                }
            sc.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let {
                    if (GeminiLiveProtocol.appendCapped(outputBuf, it)) {
                        listener?.onSpokenReply(outputBuf.toString())
                    }
                }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                var hasAudio = false
                // Parts per frame capped (H2); excess parts in the
                // same frame are dropped, not decoded/queued.
                val partCount = minOf(
                    parts.length(),
                    GeminiLiveProtocol.MAX_PARTS_PER_FRAME,
                )
                for (i in 0 until partCount) {
                    val inline = parts.optJSONObject(i)
                        ?.optJSONObject("inlineData") ?: continue
                    val data = inline.optString("data")
                    if (data.isNotBlank() &&
                        data.length <=
                        GeminiLiveProtocol.MAX_PCM_BASE64_CHARS
                    ) {
                        runCatching { Base64.decode(data, Base64.DEFAULT) }
                            .getOrNull()?.let {
                                if (playPcm(it)) hasAudio = true
                            }
                    }
                }
                if (hasAudio) listener?.onPhase(LiveCallPhase.SPEAKING)
            }
            if (sc.optBoolean("turnComplete")) {
                val user = inputBuf.toString().trim()
                val reply = outputBuf.toString().trim()
                inputBuf.setLength(0); outputBuf.setLength(0)
                if (user.isNotBlank()) listener?.onUserTurn(user)
                // A tool result was already mirrored in full; mirroring
                // the spoken summary too duplicated the assistant bubble.
                if (reply.isNotBlank() && !toolResultMirroredThisTurn) {
                    listener?.onReply(reply)
                }
                toolResultMirroredThisTurn = false
                listener?.onPhase(
                    if (toolRunning) LiveCallPhase.THINKING
                    else LiveCallPhase.LISTENING,
                )
            }
        }
        obj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            // Calls per frame capped (H2): only the first few run;
            // a bounded number of excess calls get an honest
            // refusal so the model is not left waiting on them,
            // and anything beyond that is dropped unread.
            val callCap = GeminiLiveProtocol.MAX_FUNCTION_CALLS_PER_FRAME
            for (i in callCap until minOf(calls.length(), callCap * 2)) {
                val excess = calls.optJSONObject(i) ?: continue
                sendToolResponse(
                    excess.optString("id").take(200),
                    excess.optString("name").take(200),
                    "Too many tool calls in one message — dropped.",
                )
            }
            for (i in 0 until minOf(calls.length(), callCap)) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id").take(200)
                val name = call.optString("name").take(200)
                val request = call.optJSONObject("args")?.optString("request")
                    ?.takeIf { it.isNotBlank() }
                    ?.take(GeminiLiveProtocol.MAX_TRANSCRIPT_CHARS)
                    ?: inputBuf.toString()
                // Snapshot the final user transcript NOW, alongside
                // the model-authored request: it is the only text
                // browser intent may be detected on downstream
                // (blank = no explicit browser ask = no browse_*).
                val userTranscript = inputBuf.toString().trim()
                // A resent functionCall must not run the agent twice.
                val duplicate = id.isNotEmpty() && synchronized(seenToolCallIds) {
                    val seen = !seenToolCallIds.add(id)
                    while (seenToolCallIds.size > 64) {
                        seenToolCallIds.remove(seenToolCallIds.first())
                    }
                    seen
                }
                if (!duplicate) {
                    handleToolCall(id, name, request, userTranscript)
                }
            }
        }
        obj.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val idCount = minOf(
                ids.length(),
                GeminiLiveProtocol.MAX_CANCELLATION_IDS_PER_FRAME,
            )
            for (i in 0 until idCount) {
                val id = ids.optString(i).take(200)
                synchronized(toolJobsById) { toolJobsById.remove(id) }?.cancel()
            }
        }
        if (obj.has("goAway")) {
            // The server is ending this session. Close the socket
            // and clear activeSocket NOW so start()'s wait loop
            // exits and LiveCall falls back (tap-to-talk) at once;
            // the old code only painted IDLE and left the socket
            // open, so the call sat dead-but-connected until the
            // server eventually closed it. No IDLE phase: the
            // fallback owns the phase from here.
            if (setupDone != null && !setupDone.isCompleted) {
                // Pre-setup goAway: complete the setup wait NOW
                // (transient — next key/model retry) instead of
                // leaving connectOnce parked until the socket close
                // callback or the full setup timeout.
                setupDone.complete(
                    LiveConnectOutcome.TRANSIENT_FAILED to 0
                )
            } else if (!stopped.get() &&
                (sourceSocket == null ||
                    socketClaim.isCurrent(sourceSocket))
            ) {
                listener?.onError(
                    "Live session ending — continuing in tap-to-talk mode."
                )
            }
            // Invalidate only the source socket (H2): a delayed
            // goAway from a dead attempt must not clear/close the
            // newer session that claimed the slot meanwhile.
            val socket = if (sourceSocket != null) {
                socketClaim.invalidateIfCurrent(sourceSocket)
            } else {
                socketClaim.invalidateCurrent()
            }
            runCatching { socket?.close(1000, "goAway") }
        }
    }

    /**
     * Oversized server frame (H2): pre-setup it fails the attempt
     * as transient (next key/model); post-setup the session is
     * closed honestly (1009) so the call falls back instead of
     * sitting on a peer that sends unbounded frames. Only the
     * source socket is invalidated — a delayed oversized frame
     * from a dead attempt must not close a newer session.
     */
    private fun rejectOversizeMessage(
        setupDone: CompletableDeferred<Pair<LiveConnectOutcome, Int>>?,
        sourceSocket: WebSocket?,
    ) {
        if (setupDone != null && !setupDone.isCompleted) {
            setupDone.complete(LiveConnectOutcome.TRANSIENT_FAILED to 0)
            return
        }
        if (stopped.get()) return
        val socket = if (sourceSocket != null) {
            socketClaim.invalidateIfCurrent(sourceSocket)
        } else {
            socketClaim.invalidateCurrent()
        }
        if (sourceSocket != null && socket == null) return
        listener?.onError(
            "Live session sent an oversized message — " +
                "continuing in tap-to-talk mode."
        )
        runCatching { socket?.close(1009, "message too big") }
    }

    private fun sendToolResponse(id: String, name: String, result: String): Boolean =
        activeSocket?.send(
            GeminiLiveProtocol.toolResponseJson(id, name, result),
        ) == true

    private fun handleToolCall(
        id: String,
        name: String,
        request: String,
        userTranscript: String,
    ) {
        val intent = VoiceCommands.classify(request)
        when {
            name == "end_call" || intent == VoiceIntent.END_CALL -> {
                sendToolResponse(id, name, "Ending the call.")
                listener?.onEndCallRequested()
                return
            }
            intent == VoiceIntent.STOP -> {
                // থামো/stop cancels the running agent task locally; it
                // must never queue as a new agent turn.
                flushPlayback()
                val jobs = synchronized(toolJobsById) {
                    toolJobsById.values.toList().also { toolJobsById.clear() }
                }
                jobs.forEach { it.cancel() }
                sendToolResponse(id, name, "Stopped.")
                listener?.onPhase(LiveCallPhase.LISTENING)
                return
            }
        }
        // Queued-job cap (H2): tool jobs serialize on toolMutex,
        // so unbounded calls queued unbounded coroutines (each
        // retaining its request) behind one long build. Past the
        // cap the call is refused honestly, never queued.
        if (!GeminiLiveProtocol.tryReserve(
                toolJobCount, 1,
                GeminiLiveProtocol.MAX_QUEUED_TOOL_JOBS,
            )
        ) {
            sendToolResponse(
                id, name,
                "Too many tasks already queued — try again shortly.",
            )
            return
        }
        listener?.onPhase(LiveCallPhase.THINKING)
        listener?.onCallStatus("Live call", "Working on it…")
        // Serialized: parallel functionCalls (or a second spoken task
        // mid-build) ran concurrent agent turns on the same chat.
        val job = scope.launch {
            var responseSent = false
            try {
              toolMutex.withLock {
                toolRunning = true
                try {
                    val result = agentRunner(
                        request, userTranscript,
                    ) { progress ->
                        if (!stopped.get()) {
                            listener?.onCallStatus(
                                "Live call",
                                VoiceCommands.truncateGraphemeSafe(progress, 120),
                            )
                        }
                    }
                    if (stopped.get()) return@withLock
                    toolResultMirroredThisTurn = true
                    listener?.onReply(result)
                    responseSent = sendToolResponse(id, name, result)
                    if (!responseSent) {
                        listener?.onError(
                            "Live connection lost — the result is in the chat.",
                        )
                    }
                } catch (e: CancellationException) {
                    if (!stopped.get() && !responseSent) {
                        responseSent = sendToolResponse(
                            id, name, "Stopped by user.",
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    val result = "Task failed: ${e.message ?: "error"}"
                    if (!stopped.get()) {
                        toolResultMirroredThisTurn = true
                        listener?.onReply(result)
                        responseSent = sendToolResponse(id, name, result)
                    }
                } finally {
                    toolRunning = false
                }
              }
            } catch (e: CancellationException) {
                // Cancelled while QUEUED on the mutex: still answer
                // the functionCall or the model waits on it forever.
                if (!stopped.get() && !responseSent) {
                    sendToolResponse(id, name, "Stopped by user.")
                }
                throw e
            }
        }
        if (id.isNotEmpty()) {
            synchronized(toolJobsById) { toolJobsById[id] = job }
        }
        // Always release the queue reservation (H2), even for
        // empty-id calls and jobs cancelled before they start.
        job.invokeOnCompletion {
            toolJobCount.decrementAndGet()
            if (id.isNotEmpty()) {
                synchronized(toolJobsById) {
                    if (toolJobsById[id] === job) toolJobsById.remove(id)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        recordJob?.cancel()
        recordJob = scope.launch {
            val minBuf = AudioRecord.getMinBufferSize(
                GeminiLiveProtocol.INPUT_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    GeminiLiveProtocol.INPUT_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 8192),
                )
            }.getOrNull()
            if (rec == null ||
                runCatching { rec.state }.getOrNull() !=
                AudioRecord.STATE_INITIALIZED
            ) {
                rec?.let { runCatching { it.release() } }
                failCapture("Microphone could not start.")
                return@launch
            }
            synchronized(captureLock) {
                recorder = rec
                effects = listOfNotNull(
                    runCatching {
                        if (AcousticEchoCanceler.isAvailable()) {
                            AcousticEchoCanceler.create(rec.audioSessionId)
                                ?.apply { enabled = true }
                        } else {
                            null
                        }
                    }.getOrNull(),
                    runCatching {
                        if (NoiseSuppressor.isAvailable()) {
                            NoiseSuppressor.create(rec.audioSessionId)
                                ?.apply { enabled = true }
                        } else {
                            null
                        }
                    }.getOrNull(),
                    runCatching {
                        if (AutomaticGainControl.isAvailable()) {
                            AutomaticGainControl.create(rec.audioSessionId)
                                ?.apply { enabled = true }
                        } else {
                            null
                        }
                    }.getOrNull(),
                )
            }
            val buf = ByteArray(3200) // 100ms @16k PCM16
            val silenceJson = GeminiLiveProtocol.audioJson(
                Base64.encodeToString(ByteArray(buf.size), Base64.NO_WRAP),
            )
            var recording = false
            var readErrors = 0
            try {
                while (isActive && !stopped.get()) {
                    if (muted || suspended) {
                        // Mic really off while muted/suspended (it used
                        // to keep capturing and merely discard), but
                        // silence frames keep the session/VAD alive and
                        // let a mid-utterance mute end the turn.
                        if (recording) {
                            runCatching { rec.stop() }
                            recording = false
                        }
                        activeSocket?.send(silenceJson)
                        delay(100)
                        continue
                    }
                    if (!recording) {
                        runCatching { rec.startRecording() }
                        // recordingState throws IllegalStateException
                        // if the mic was taken/released under us.
                        recording = runCatching { rec.recordingState }
                            .getOrNull() ==
                            AudioRecord.RECORDSTATE_RECORDING
                        if (!recording) {
                            if (++readErrors >= MAX_READ_ERRORS) {
                                failCapture("Microphone could not start.")
                                break
                            }
                            delay(200)
                            continue
                        }
                    }
                    // read() throws IllegalStateException when the
                    // recorder is stopped/released mid-flight (mic
                    // taken by another app / shutdown race); treat
                    // it as a read error, never an uncaught crash.
                    val n = runCatching { rec.read(buf, 0, buf.size) }
                        .getOrElse { AudioRecord.ERROR }
                    when {
                        n > 0 -> {
                            readErrors = 0
                            if (!muted && !suspended) {
                                val b64 = Base64.encodeToString(
                                    buf.copyOf(n), Base64.NO_WRAP,
                                )
                                activeSocket?.send(
                                    GeminiLiveProtocol.audioJson(b64),
                                )
                            }
                        }
                        n == 0 -> delay(10)
                        else -> {
                            // A revoked/broken mic returns errors
                            // forever; the old loop spun hot on them
                            // with the call pretending to listen.
                            if (++readErrors >= MAX_READ_ERRORS) {
                                failCapture("Microphone stopped working.")
                                break
                            }
                            delay(50)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Anything else escaping the loop (mic taken/
                // released under us) ends capture cleanly via the
                // tap-to-talk fallback, never as an uncaught crash.
                failCapture("Microphone stopped working.")
            } finally {
                if (recording) runCatching { rec.stop() }
                // Sole release site for a started recorder:
                // shutdown only stop()s (see below), so a read()
                // blocked in flight is never released under itself
                // and release can never happen twice.
                releaseRecorder(rec)
            }
        }
    }

    /**
     * Capture is dead but the socket is up: close the session so
     * [start] throws and LiveCall falls back to tap-to-talk instead of
     * sitting in LISTENING deaf forever.
     */
    private fun failCapture(message: String) {
        // Once only: repeated read errors / a racing shutdown must
        // not re-error or re-close. Never touches the recorder —
        // release stays with the capture loop's finally.
        if (stopped.get() ||
            !captureFailed.compareAndSet(false, true)
        ) {
            return
        }
        listener?.onError("$message Continuing in tap-to-talk mode.")
        // Atomic invalidate (H2): generation bump means no late
        // claim from this session can resurrect the slot.
        val socket = socketClaim.invalidateCurrent()
        runCatching { socket?.close(1011, "microphone failed") }
    }

    private fun releaseRecorder(rec: AudioRecord) {
        synchronized(captureLock) {
            if (recorder !== rec) return
            recorder = null
            effects.forEach { runCatching { it.release() } }
            effects = emptyList()
        }
        runCatching { rec.release() }
    }

    private fun ensureTrack(): AudioTrack = synchronized(trackLock) {
        track?.let { return it }
        val minBuf = AudioTrack.getMinBufferSize(
            GeminiLiveProtocol.OUTPUT_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(GeminiLiveProtocol.OUTPUT_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.setVolume(if (ducked) DUCK_VOLUME else 1f)
        t.play()
        track = t
        t
    }

    /**
     * Queue one PCM chunk on the bounded playback queue (H2).
     * The old code launched one coroutine per chunk with no
     * bound: a fast/hostile server queued unbounded heap while
     * AudioTrack.write drained in real time. Past
     * [GeminiLiveProtocol.MAX_QUEUED_PCM_BYTES] (~8 s) the chunk
     * is dropped (returns false) instead of queued.
     */
    private fun playPcm(pcm: ByteArray): Boolean {
        if (suspended || stopped.get()) return false
        if (!GeminiLiveProtocol.tryReserve(
                queuedPcmBytes, pcm.size,
                GeminiLiveProtocol.MAX_QUEUED_PCM_BYTES,
            )
        ) {
            return false
        }
        val generation = playbackGeneration.get()
        val job = playbackScope.launch {
            // Queued chunks from before an interrupt/suspend/stop are
            // dropped, not played after the flush.
            if (generation != playbackGeneration.get() ||
                suspended || stopped.get()
            ) {
                return@launch
            }
            runCatching { ensureTrack().write(pcm, 0, pcm.size) }
        }
        // Release the reservation on completion — including a job
        // cancelled before its body ever ran.
        job.invokeOnCompletion {
            queuedPcmBytes.addAndGet(-pcm.size)
        }
        return true
    }

    private fun flushPlayback() {
        playbackGeneration.incrementAndGet()
        synchronized(trackLock) {
            runCatching { track?.pause(); track?.flush(); track?.play() }
        }
    }

    override suspend fun sendAudio(pcm16: ByteArray) {
        if (stopped.get() || muted || suspended) return
        val b64 = Base64.encodeToString(pcm16, Base64.NO_WRAP)
        activeSocket?.send(GeminiLiveProtocol.audioJson(b64))
    }

    override fun setMuted(value: Boolean) { muted = value }

    override fun setSuspended(value: Boolean) {
        suspended = value
        if (value) flushPlayback()
    }

    override fun setDucked(value: Boolean) {
        ducked = value
        synchronized(trackLock) {
            runCatching { track?.setVolume(if (value) DUCK_VOLUME else 1f) }
        }
    }

    override fun interrupt() { flushPlayback() }

    private fun shutdownCaptureAndPlayback() {
        playbackGeneration.incrementAndGet()
        recordJob?.cancel()
        // stop() only: it unblocks a read() in flight so the loop
        // exits and its finally releases the recorder. Releasing
        // here raced that blocked read (IllegalStateException /
        // native crash) and could double-release with the finally.
        synchronized(captureLock) { recorder }?.let { rec ->
            runCatching { rec.stop() }
        }
        synchronized(trackLock) {
            runCatching { track?.stop(); track?.release() }
            track = null
        }
    }

    override suspend fun stop() {
        stopped.set(true)
        connectedLease = null
        shutdownCaptureAndPlayback()
        // Atomic invalidate (H2): a socket claimed concurrently
        // with stop() is either the one returned here (closed) or
        // fails its claim on the bumped generation / stopped flag
        // and is cancelled by connectOnce — never left open.
        val socket = socketClaim.invalidateCurrent()
        runCatching { socket?.close(1000, "end") }
        synchronized(toolJobsById) { toolJobsById.clear() }
        scope.cancel()
        playbackScope.cancel()
        playbackDispatcher.close()
        // One client per call: its dispatcher threads must not linger.
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private companion object {
        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val SETUP_TIMEOUT_MS = 12_000L
        const val MAX_KEYS_PER_MODEL = 3
        const val MAX_READ_ERRORS = 50
        const val DUCK_VOLUME = 0.3f
    }
}
