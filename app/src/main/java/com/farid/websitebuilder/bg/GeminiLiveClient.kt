package com.farid.websitebuilder.bg

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One leased own-Gemini key for a Live session. Value never logged. */
class LiveKeyLease(
    val id: String,
    val value: String,
    val isStillValid: () -> Boolean,
    val recordSuccess: () -> Unit,
    val recordFailure: (Int) -> Unit,
)

/** Pure helpers (JVM-testable, no org.json). */
object GeminiLiveProtocol {
    const val INPUT_RATE = 16000
    const val OUTPUT_RATE = 24000

    fun setupJson(model: String): String {
        val m = model.replace("\\", "").replace("\"", "")
        return """{"setup":{"model":"models/$m","generationConfig":{"responseModalities":["AUDIO"]},"systemInstruction":{"parts":[{"text":"You are the Website Builder assistant in a live voice call. Reply in the user's language, Bengali first. For any task that needs tools, files, browsing, building a website, or actions, call run_agent_task with the full request, then speak its result briefly. Keep spoken replies short."}]},"inputAudioTranscription":{},"outputAudioTranscription":{},"tools":[{"functionDeclarations":[{"name":"run_agent_task","description":"Run the full agent with all tools/skills to do a task (build website, browse, files, GitHub, etc.) and return its result.","parameters":{"type":"OBJECT","properties":{"request":{"type":"STRING","description":"The user's full request"}},"required":["request"]}}]}]}}"""
    }

    fun audioJson(base64Pcm: String): String =
        """{"realtimeInput":{"audio":{"data":"$base64Pcm","mimeType":"audio/pcm;rate=$INPUT_RATE"}}}"""

    fun toolResponseJson(id: String, name: String, result: String): String {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").take(6000)
        return """{"toolResponse":{"functionResponses":[{"id":"${esc(id)}","name":"${esc(name)}","response":{"result":"${esc(result)}"}}]}}"""
    }

    /** Attempt order: models outer, keys inner, bounded. */
    fun attemptPlan(models: List<String>, maxKeysPerModel: Int): List<Pair<String, Int>> =
        models.flatMap { m -> (0 until maxKeysPerModel).map { m to it } }
}

/**
 * Real Gemini Live transport: WebSocket BidiGenerateContent, 16k PCM in,
 * 24k PCM out, setupComplete-gated, gemini-4-live first then
 * gemini-3.8-live (order supplied by caller), own-key lease rotation.
 * Tool calls route to [agentRunner] (full agent/tools), result returned
 * as toolResponse so spoken actions actually execute, incl. background
 * (hosted by the mic FGS service).
 */
class GeminiLiveClient(
    context: Context,
    private val models: List<String>,
    private val keyProvider: (excludeIds: Set<String>) -> LiveKeyLease?,
    private val agentRunner: suspend (String) -> String,
) : GeminiLiveTransport {

    private val appContext = context.applicationContext
    override val isAvailable: Boolean = models.isNotEmpty()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var listener: LiveCallListener? = null
    @Volatile private var muted = false
    @Volatile private var suspended = false
    private val stopped = AtomicBoolean(false)
    private var recordJob: Job? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private val inputBuf = StringBuilder()
    private val outputBuf = StringBuilder()

    override suspend fun start(listener: LiveCallListener) {
        this.listener = listener
        val excluded = mutableSetOf<String>()
        var lastError = "no usable Gemini key"
        for ((model, _) in GeminiLiveProtocol.attemptPlan(models, MAX_KEYS_PER_MODEL)) {
            if (stopped.get()) return
            val lease = withContext(Dispatchers.IO) { keyProvider(excluded) }
                ?: run { lastError = "no usable Gemini key — add one in Keys"; break }
            excluded += lease.id
            if (!lease.isStillValid()) { lastError = "key session changed"; continue }
            val ok = connectOnce(model, lease)
            if (ok) {
                lease.recordSuccess()
                listener.onCallStatus("Live call", "Connected · $model")
                listener.onPhase(LiveCallPhase.LISTENING)
                startCapture()
                // Stay alive until stop() / socket death.
                while (!stopped.get() && ws != null) delay(500)
                if (!stopped.get()) throw IllegalStateException("Live connection closed")
                return
            }
            lastError = "setup failed for $model"
        }
        throw IllegalStateException(lastError)
    }

    private suspend fun connectOnce(model: String, lease: LiveKeyLease): Boolean {
        val done = CompletableDeferred<Boolean>()
        val req = Request.Builder()
            .url(WS_URL)
            .header("x-goog-api-key", lease.value)
            .build()
        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(GeminiLiveProtocol.setupJson(model))
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text, done)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8(), done)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                if (!done.isCompleted) {
                    if (code == 401 || code == 403 || code == 429) lease.recordFailure(code)
                    done.complete(false)
                } else if (!stopped.get()) {
                    ws = null
                    listener?.onError("Live connection lost — tap to restart.")
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) done.complete(false)
                else if (!stopped.get()) ws = null
            }
        })
        ws = socket
        val ok = withTimeoutOrNull(SETUP_TIMEOUT_MS) { done.await() } ?: false
        if (!ok) { runCatching { socket.cancel() }; if (ws === socket) ws = null }
        return ok
    }

    private fun handleMessage(text: String, setupDone: CompletableDeferred<Boolean>? = null) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (obj.has("setupComplete")) { setupDone?.complete(true); return }
        obj.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) flushPlayback()
            sc.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let {
                    inputBuf.append(it)
                    listener?.onTranscript(inputBuf.toString(), false)
                }
            sc.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.let {
                    outputBuf.append(it)
                    listener?.onSpokenReply(outputBuf.toString())
                }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                listener?.onPhase(LiveCallPhase.SPEAKING)
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val data = inline.optString("data")
                    if (data.isNotBlank()) playPcm(Base64.decode(data, Base64.DEFAULT))
                }
            }
            if (sc.optBoolean("turnComplete")) {
                val user = inputBuf.toString().trim()
                val reply = outputBuf.toString().trim()
                inputBuf.setLength(0); outputBuf.setLength(0)
                if (user.isNotBlank()) listener?.onUserTurn(user)
                if (reply.isNotBlank()) listener?.onReply(reply)
                listener?.onPhase(LiveCallPhase.LISTENING)
            }
        }
        obj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id")
                val name = call.optString("name")
                val request = call.optJSONObject("args")?.optString("request")
                    ?.takeIf { it.isNotBlank() } ?: inputBuf.toString()
                listener?.onPhase(LiveCallPhase.THINKING)
                listener?.onCallStatus("Live call", "Working on it…")
                scope.launch {
                    val result = runCatching { agentRunner(request) }
                        .getOrElse { "Task failed: ${it.message ?: "error"}" }
                    ws?.send(GeminiLiveProtocol.toolResponseJson(id, name, result))
                    listener?.onReply(result)
                }
            }
        }
        if (obj.has("goAway")) {
            listener?.onError("Live session ending — tap to restart if it stops.")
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
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                GeminiLiveProtocol.INPUT_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 8192),
            )
            recorder = rec
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
                }
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(rec.audioSessionId)?.enabled = true
                }
                if (AutomaticGainControl.isAvailable()) {
                    AutomaticGainControl.create(rec.audioSessionId)?.enabled = true
                }
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                listener?.onError("Microphone could not start.")
                return@launch
            }
            rec.startRecording()
            val buf = ByteArray(3200) // 100ms @16k PCM16
            while (isActive && !stopped.get()) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0 && !muted && !suspended) {
                    val b64 = Base64.encodeToString(buf.copyOf(n), Base64.NO_WRAP)
                    ws?.send(GeminiLiveProtocol.audioJson(b64))
                }
            }
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun ensureTrack(): AudioTrack {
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
        t.play()
        track = t
        return t
    }

    private fun playPcm(pcm: ByteArray) {
        if (suspended) return
        scope.launch { runCatching { ensureTrack().write(pcm, 0, pcm.size) } }
    }

    private fun flushPlayback() {
        runCatching { track?.pause(); track?.flush(); track?.play() }
    }

    override suspend fun sendAudio(pcm16: ByteArray) {
        val b64 = Base64.encodeToString(pcm16, Base64.NO_WRAP)
        ws?.send(GeminiLiveProtocol.audioJson(b64))
    }

    override fun setMuted(value: Boolean) { muted = value }
    override fun setSuspended(value: Boolean) {
        suspended = value
        if (value) flushPlayback()
    }
    override fun interrupt() { flushPlayback() }

    override suspend fun stop() {
        stopped.set(true)
        recordJob?.cancel()
        runCatching { recorder?.stop() }
        runCatching { track?.stop(); track?.release() }
        track = null
        runCatching { ws?.close(1000, "end") }
        ws = null
        scope.cancel()
    }

    private companion object {
        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val SETUP_TIMEOUT_MS = 12_000L
        const val MAX_KEYS_PER_MODEL = 3
    }
}
