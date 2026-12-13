package com.farid.websitebuilder.chat

import android.content.Context
import android.content.SharedPreferences
import com.farid.websitebuilder.core.AgentEvent
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.Router
import com.farid.websitebuilder.net.TaskClass
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.farid.websitebuilder.net.ChatMessage as WireMessage
import com.farid.websitebuilder.net.ToolCall as WireToolCall

/**
 * Handlers for tools the engine does not execute itself. The wiring
 * layer adapts the real slices (browser/BrowserController,
 * agents/SubagentEngine, UI question card, search backend) to these
 * one-method ports, so chat/ compiles without depending on them and
 * each can land independently. Return value = tool-result text for
 * the model; throw with a showable message on failure.
 */
fun interface BrowserToolHandler {
    suspend fun execute(toolName: String, args: JsonValue.Obj): String
}

fun interface DelegateToolHandler {
    /** Receives the raw `delegate_slices` arguments object. */
    suspend fun delegate(args: JsonValue.Obj): String
}

fun interface QuestionHandler {
    /**
     * Show the question and suspend until the user answers; return the
     * answer text, or null if dismissed (turn then ends with
     * [TurnResult.pendingQuestion] set instead of blocking forever).
     */
    suspend fun ask(question: String, options: List<String>): String?
}

fun interface WebSearchHandler {
    /** Handles both `web_search` and `web_fetch`. */
    suspend fun execute(toolName: String, args: JsonValue.Obj): String
}

data class AgentEngineConfig(
    /** Hard cap on model rounds per turn (site parity: generous, finite). */
    val maxRounds: Int = 50,
    /** Tool results longer than this are truncated before re-sending. */
    val maxToolResultChars: Int = 24_000,
    /** History messages replayed to the model (newest kept). */
    val maxHistoryMessages: Int = 40,
    val taskClass: TaskClass = TaskClass.CODING,
    /** Signed-in free-lane toggle / keyless visitor: prefer free lanes. */
    val preferFree: Boolean = false,
    val allowKeyless: Boolean = true,
    /** User's explicit model pick; router still falls back from it. */
    val explicitModel: ModelRef? = null,
    val maxTokens: Int? = null,
    val systemPrompt: String = AgentEngine.DEFAULT_SYSTEM_PROMPT,
)

data class TurnRequest(
    val sessionId: String,
    val userText: String,
    /** Prior messages (oldest first), excluding [userText]. */
    val history: List<ChatMessage> = emptyList(),
    val mode: AgentMode = AgentMode.CODER,
    /** Overrides [AgentEngineConfig.systemPrompt] for this turn. */
    val systemPrompt: String? = null,
    /** Persist user+assistant messages into the SessionStore. */
    val persist: Boolean = true,
)

data class TurnResult(
    val turnId: String,
    /** Final assistant text (all rounds' visible text concatenated). */
    val text: String,
    val rounds: Int,
    val toolCalls: List<ToolCall>,
    /** stop | max_rounds | loop_detected | question_pending | error */
    val finishReason: String,
    val providerId: String = "",
    val model: String = "",
    val usedKeylessLane: Boolean = false,
    /** Set when the turn paused on ask_question with no answer yet. */
    val pendingQuestion: String? = null,
    val pendingOptions: List<String> = emptyList(),
)

/** Last turn checkpoint, for resume-after-process-death offers. */
data class TurnCheckpoint(
    val sessionId: String,
    val turnId: String,
    val round: Int,
    /** running | interrupted | question_pending */
    val state: String,
    val updatedAtMs: Long,
    /** Tail of the visible text so far (display only, not replayed). */
    val partialTextTail: String,
)

/**
 * The chat/agent turn loop (S5, R3): stream from [Router], execute
 * tool calls, feed results back, repeat until the model stops, the
 * round cap hits, a tool loop is detected, the user is asked a
 * question, or [cancel] is pressed.
 *
 * Deliberate choices:
 *  - Tools execute **sequentially** in call order. Parallel file writes
 *    from one model reply are how projects get corrupted; parallelism
 *    belongs to `delegate_slices`, which owns disjoint file sets.
 *  - A failing tool is a tool *result*, not a crashed turn: the model
 *    sees the error and can correct itself. Only transport/provider
 *    failure (router throws) ends the turn with an error event.
 *  - Cancellation propagates as [CancellationException] (structured
 *    concurrency); [cancel] cancels the running turn's job. A
 *    checkpoint is left in prefs either way.
 *  - Checkpoint (session/turn/round/state/partial tail) is written to
 *    SharedPreferences every round and cleared on clean completion,
 *    so a killed process can offer resume (R5 §4). No secrets, no
 *    full transcript — [SessionStore] owns that.
 *  - Events are core [AgentEvent]s via a plain callback; the UI/bg
 *    wiring maps them to broadcasts/notifications as it likes.
 *
 * Key handling is entirely the router's: this class never sees an API
 * key (keys/KeyPool feeds net.KeySource at wiring time).
 */
class AgentEngine(
    private val router: Router,
    private val files: ProjectFiles,
    private val sessions: SessionStore? = null,
    private val checkpointPrefs: SharedPreferences? = null,
    private val browser: BrowserToolHandler? = null,
    private val delegate: DelegateToolHandler? = null,
    private val questions: QuestionHandler? = null,
    private val webSearch: WebSearchHandler? = null,
    private val config: AgentEngineConfig = AgentEngineConfig(),
) {

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeTurnId: String = ""

    val isRunning: Boolean get() = activeJob?.isActive == true

    /** Stop the running turn (no-op when idle). */
    fun cancel() {
        activeJob?.cancel(CancellationException("Stopped by user"))
    }

    fun loadCheckpoint(): TurnCheckpoint? {
        val prefs = checkpointPrefs ?: return null
        val sessionId = prefs.getString(KEY_CP_SESSION, null) ?: return null
        return TurnCheckpoint(
            sessionId = sessionId,
            turnId = prefs.getString(KEY_CP_TURN, "") ?: "",
            round = prefs.getInt(KEY_CP_ROUND, 0),
            state = prefs.getString(KEY_CP_STATE, STATE_INTERRUPTED) ?: STATE_INTERRUPTED,
            updatedAtMs = prefs.getLong(KEY_CP_UPDATED, 0L),
            partialTextTail = prefs.getString(KEY_CP_PARTIAL, "") ?: "",
        )
    }

    fun clearCheckpoint() {
        checkpointPrefs?.edit()?.clear()?.apply()
    }

    /**
     * Run one turn to completion. [onEvent] is called from IO/main
     * mixed threads (stream deltas arrive on OkHttp threads): keep it
     * cheap and thread-safe; hop to Main inside if touching views.
     */
    suspend fun runTurn(
        request: TurnRequest,
        onEvent: (AgentEvent) -> Unit = {},
    ): TurnResult {
        val turnId = "turn-" + UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        activeJob = currentCoroutineContext()[Job]
        activeTurnId = turnId
        val executed = ArrayList<ToolCall>()
        val visibleText = StringBuilder()
        var providerId = ""
        var model = ""
        var usedKeyless = false
        var round = 0

        fun emit(event: AgentEvent) {
            runCatching { onEvent(event) }
        }

        try {
            emit(
                AgentEvent(
                    AgentEvent.Type.TURN_STARTED,
                    sessionId = request.sessionId, turnId = turnId,
                ),
            )
            if (request.persist) {
                sessions?.appendMessage(
                    ChatMessage(
                        id = "local-" + UUID.randomUUID().toString(),
                        sessionId = request.sessionId,
                        role = MessageRole.USER,
                        content = request.userText,
                    ),
                )
                sessions?.setRunning(request.sessionId, true)
            }

            val tools = ToolDefs.all(
                includeBrowser = browser != null,
                includeDelegate = delegate != null,
                includeWebSearch = true, // placeholder answers honestly
            )
            val wire = ArrayList<WireMessage>()
            wire.add(
                WireMessage.system(
                    request.systemPrompt ?: config.systemPrompt,
                ),
            )
            wire.addAll(historyToWire(request.history))
            wire.add(WireMessage.user(request.userText))

            var lastCallSignature = ""
            var repeatCount = 0

            while (round < config.maxRounds) {
                currentCoroutineContext().ensureActive()
                round++
                saveCheckpoint(request.sessionId, turnId, round, STATE_RUNNING, visibleText)

                val routed = router.chat(
                    task = config.taskClass,
                    messages = wire.toList(),
                    tools = tools,
                    maxTokens = config.maxTokens,
                    explicit = config.explicitModel,
                    preferFree = config.preferFree,
                    allowKeyless = config.allowKeyless,
                    onDelta = { delta ->
                        visibleText.append(delta)
                        emit(AgentEvent.textDelta(request.sessionId, turnId, delta))
                    },
                    onAttempt = { provider, attemptModel ->
                        emit(
                            AgentEvent.status(
                                request.sessionId, turnId,
                                "$provider/$attemptModel",
                            ),
                        )
                    },
                )
                providerId = routed.providerId
                model = routed.model
                usedKeyless = routed.usedKeylessLane
                val result = routed.result

                if (result.toolCalls.isEmpty()) {
                    // Some lanes return content without streaming deltas.
                    if (visibleText.isEmpty() && result.content.isNotEmpty()) {
                        visibleText.append(result.content)
                        emit(
                            AgentEvent.textDelta(
                                request.sessionId, turnId, result.content,
                            ),
                        )
                    }
                    return finish(
                        request, turnId, visibleText.toString(), round, executed,
                        finishReason = "stop",
                        providerId = providerId, model = model,
                        usedKeyless = usedKeyless,
                        startedAt = startedAt, emit = ::emit,
                    )
                }

                // Echo the assistant tool-call message verbatim, then
                // answer every call with a tool result, in order.
                wire.add(WireMessage.assistant(result.content.ifEmpty { null }, result.toolCalls))

                for (call in result.toolCalls) {
                    currentCoroutineContext().ensureActive()

                    val signature = call.name + "\n" + call.argumentsJson
                    if (signature == lastCallSignature) {
                        repeatCount++
                    } else {
                        lastCallSignature = signature
                        repeatCount = 1
                    }
                    if (repeatCount >= MAX_IDENTICAL_CALLS) {
                        val note = "\n\n[Stopped: the same tool call " +
                            "(${call.name}) repeated $repeatCount times without progress.]"
                        visibleText.append(note)
                        emit(AgentEvent.textDelta(request.sessionId, turnId, note))
                        return finish(
                            request, turnId, visibleText.toString(), round, executed,
                            finishReason = "loop_detected",
                            providerId = providerId, model = model,
                            usedKeyless = usedKeyless,
                            startedAt = startedAt, emit = ::emit,
                        )
                    }

                    val record = executeTool(request, turnId, call, ::emit)
                    executed.add(record.toolCall)
                    wire.add(
                        WireMessage.toolResult(
                            call.id.ifBlank { record.toolCall.id },
                            record.resultText.take(config.maxToolResultChars),
                        ),
                    )

                    if (record.pendingQuestion != null) {
                        saveCheckpoint(
                            request.sessionId, turnId, round,
                            STATE_QUESTION, visibleText,
                        )
                        return finish(
                            request, turnId, visibleText.toString(), round, executed,
                            finishReason = "question_pending",
                            providerId = providerId, model = model,
                            usedKeyless = usedKeyless,
                            startedAt = startedAt, emit = ::emit,
                            pendingQuestion = record.pendingQuestion,
                            pendingOptions = record.pendingOptions,
                            clearCheckpoint = false,
                        )
                    }
                }
            }

            val note = "\n\n[Stopped after ${config.maxRounds} rounds. " +
                "Send another message to continue.]"
            visibleText.append(note)
            emit(AgentEvent.textDelta(request.sessionId, turnId, note))
            return finish(
                request, turnId, visibleText.toString(), round, executed,
                finishReason = "max_rounds",
                providerId = providerId, model = model,
                usedKeyless = usedKeyless,
                startedAt = startedAt, emit = ::emit,
            )
        } catch (e: CancellationException) {
            saveCheckpoint(request.sessionId, turnId, round, STATE_INTERRUPTED, visibleText)
            emit(AgentEvent.error(request.sessionId, turnId, "Stopped."))
            throw e
        } catch (e: Exception) {
            saveCheckpoint(request.sessionId, turnId, round, STATE_INTERRUPTED, visibleText)
            val message = e.message ?: e.javaClass.simpleName
            emit(AgentEvent.error(request.sessionId, turnId, message))
            if (request.persist) {
                sessions?.appendMessage(
                    ChatMessage(
                        id = "local-" + UUID.randomUUID().toString(),
                        sessionId = request.sessionId,
                        role = MessageRole.ASSISTANT,
                        content = visibleText.toString().ifBlank { message },
                        model = model,
                        toolCalls = executed.toList(),
                        isError = true,
                        durationMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            }
            return TurnResult(
                turnId = turnId,
                text = visibleText.toString(),
                rounds = round,
                toolCalls = executed.toList(),
                finishReason = "error",
                providerId = providerId,
                model = model,
                usedKeylessLane = usedKeyless,
                pendingQuestion = null,
            )
        } finally {
            if (activeTurnId == turnId) {
                activeJob = null
                activeTurnId = ""
            }
            if (request.persist) {
                runCatching { sessions?.setRunning(request.sessionId, false) }
            }
        }
    }

    // ------------------------------------------------------------ finishing

    private fun finish(
        request: TurnRequest,
        turnId: String,
        text: String,
        rounds: Int,
        executed: List<ToolCall>,
        finishReason: String,
        providerId: String,
        model: String,
        usedKeyless: Boolean,
        startedAt: Long,
        emit: (AgentEvent) -> Unit,
        pendingQuestion: String? = null,
        pendingOptions: List<String> = emptyList(),
        clearCheckpoint: Boolean = true,
    ): TurnResult {
        if (clearCheckpoint) clearCheckpoint()
        if (request.persist) {
            sessions?.appendMessage(
                ChatMessage(
                    id = "local-" + UUID.randomUUID().toString(),
                    sessionId = request.sessionId,
                    role = MessageRole.ASSISTANT,
                    content = text,
                    model = model,
                    toolCalls = executed.toList(),
                    durationMs = System.currentTimeMillis() - startedAt,
                ),
            )
        }
        emit(AgentEvent.done(request.sessionId, turnId))
        return TurnResult(
            turnId = turnId,
            text = text,
            rounds = rounds,
            toolCalls = executed.toList(),
            finishReason = finishReason,
            providerId = providerId,
            model = model,
            usedKeylessLane = usedKeyless,
            pendingQuestion = pendingQuestion,
            pendingOptions = pendingOptions,
        )
    }

    private fun saveCheckpoint(
        sessionId: String,
        turnId: String,
        round: Int,
        state: String,
        visibleText: StringBuilder,
    ) {
        val prefs = checkpointPrefs ?: return
        prefs.edit()
            .putString(KEY_CP_SESSION, sessionId)
            .putString(KEY_CP_TURN, turnId)
            .putInt(KEY_CP_ROUND, round)
            .putString(KEY_CP_STATE, state)
            .putLong(KEY_CP_UPDATED, System.currentTimeMillis())
            .putString(KEY_CP_PARTIAL, visibleText.toString().takeLast(MAX_PARTIAL_TAIL_CHARS))
            .apply()
    }

    // ---------------------------------------------------------------- tools

    private data class ToolOutcome(
        val toolCall: ToolCall,
        val resultText: String,
        val pendingQuestion: String? = null,
        val pendingOptions: List<String> = emptyList(),
    )

    private suspend fun executeTool(
        request: TurnRequest,
        turnId: String,
        call: WireToolCall,
        emit: (AgentEvent) -> Unit,
    ): ToolOutcome {
        val callId = call.id.ifBlank { "call-" + UUID.randomUUID().toString() }
        val startedAt = System.currentTimeMillis()
        val running = ToolCall(
            id = callId,
            name = call.name,
            // Stored/displayed copy: browse_type text (may be a password or
            // OTP the model was told) and URL query strings (may carry
            // tokens) never persist in plain session history (audit A5).
            argumentsJson = redactArgumentsForStorage(call.name, call.argumentsJson),
            status = ToolCallStatus.RUNNING,
            summary = summaryFor(call.name, call.argumentsJson),
            startedAtMs = startedAt,
        )
        emit(
            AgentEvent(
                AgentEvent.Type.TOOL_STARTED,
                sessionId = request.sessionId, turnId = turnId,
                text = running.summary, toolCall = running,
            ),
        )

        var pendingQuestion: String? = null
        var pendingOptions: List<String> = emptyList()
        var failed = false
        val resultText: String = try {
            val args = Json.parseOrNull(call.argumentsJson)?.asObject()
                ?: throw ProjectFileException(
                    "Tool arguments were not a JSON object: " +
                        call.argumentsJson.take(200),
                )
            when (call.name) {
                in ToolDefs.LOCAL_FILE_TOOLS -> withContext(Dispatchers.IO) {
                    executeFileTool(call.name, args)
                }
                in ToolDefs.BROWSER_TOOLS -> browser?.execute(call.name, args)
                    ?: throw ProjectFileException(
                        "Browser is not available right now (no browser tab wired).",
                    )
                ToolDefs.DELEGATE_SLICES -> delegate?.delegate(args)
                    ?: throw ProjectFileException(
                        "Subagents are not available right now; do the work serially.",
                    )
                ToolDefs.ASK_QUESTION -> {
                    val question = args.optString("question")
                    val options = (args["options"]?.asArray()?.items ?: emptyList())
                        .mapNotNull { it.asStringOrNull() }
                    if (question.isBlank()) {
                        throw ProjectFileException("ask_question needs a question.")
                    }
                    emit(
                        AgentEvent(
                            AgentEvent.Type.QUESTION,
                            sessionId = request.sessionId, turnId = turnId,
                            text = question,
                            rawJson = Json.stringify(
                                mapOf("question" to question, "options" to options),
                            ),
                        ),
                    )
                    val answer = questions?.ask(question, options)
                    if (answer == null) {
                        pendingQuestion = question
                        pendingOptions = options
                        "QUESTION_PENDING: waiting for the user to answer: $question"
                    } else {
                        "User answered: $answer"
                    }
                }
                ToolDefs.WEB_SEARCH, ToolDefs.WEB_FETCH -> webSearch?.execute(call.name, args)
                    ?: throw ProjectFileException(
                        "Web search is not available yet on this device. " +
                            "Say so honestly; do not invent search results. " +
                            "browse_navigate can open a known URL.",
                    )
                else -> throw ProjectFileException("Unknown tool: ${call.name}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            "ERROR: ${e.message ?: e.javaClass.simpleName}"
        }

        val finished = running.copy(
            status = if (failed) ToolCallStatus.FAILED else ToolCallStatus.SUCCEEDED,
            resultJson = Json.stringify(mapOf("result" to resultText.take(4_000))),
            finishedAtMs = System.currentTimeMillis(),
        )
        emit(
            AgentEvent(
                AgentEvent.Type.TOOL_FINISHED,
                sessionId = request.sessionId, turnId = turnId,
                text = finished.summary, toolCall = finished,
            ),
        )
        return ToolOutcome(finished, resultText, pendingQuestion, pendingOptions)
    }

    /** Local file tools; runs on IO. Throws showable [ProjectFileException]. */
    private fun executeFileTool(name: String, args: JsonValue.Obj): String = when (name) {
        ToolDefs.READ_FILE -> files.read(
            path = args.requireString("path"),
            offset = args.optInt("offset", 1),
            limit = args.optInt("limit", ProjectFiles.DEFAULT_READ_LINES),
        )
        ToolDefs.WRITE_FILE -> {
            val info = files.write(
                path = args.requireString("path"),
                content = args["content"]?.asStringOrNull()
                    ?: throw ProjectFileException("write_file needs string content."),
            )
            "Wrote ${info.path} (${info.sizeBytes} bytes)."
        }
        ToolDefs.EDIT_FILE -> {
            val info = files.edit(
                path = args.requireString("path"),
                oldText = args.requireString("old_text"),
                newText = args["new_text"]?.asStringOrNull()
                    ?: throw ProjectFileException("edit_file needs string new_text."),
                replaceAll = args.optBoolean("replace_all", false),
            )
            "Edited ${info.path} (${info.sizeBytes} bytes)."
        }
        ToolDefs.LIST_FILES -> {
            val entries = files.list(
                path = args.optString("path", ".").ifBlank { "." },
                recursive = args.optBoolean("recursive", true),
            )
            if (entries.isEmpty()) {
                "(empty project)"
            } else {
                buildString {
                    for (entry in entries) {
                        append(entry.path)
                        if (entry.isDirectory) append('/') else append(" (")
                            .append(entry.sizeBytes).append(" B)")
                        append('\n')
                    }
                    if (entries.size >= ProjectFiles.MAX_LIST_ENTRIES) {
                        append("# … listing capped at ")
                            .append(ProjectFiles.MAX_LIST_ENTRIES).append(" entries")
                    }
                }
            }
        }
        ToolDefs.SEARCH_FILES, "grep" -> {
            val matches = files.search(
                query = args.requireString("query"),
                path = args.optString("path", ".").ifBlank { "." },
                isRegex = args.optBoolean("is_regex", false),
                maxResults = args.optInt(
                    "max_results", ProjectFiles.DEFAULT_SEARCH_RESULTS,
                ),
            )
            if (matches.isEmpty()) {
                "No matches."
            } else {
                matches.joinToString("\n") { "${it.path}:${it.line}: ${it.text}" }
            }
        }
        ToolDefs.DELETE_FILE -> {
            val deleted = files.delete(
                path = args.requireString("path"),
                recursive = args.optBoolean("recursive", false),
            )
            "Deleted $deleted."
        }
        else -> throw ProjectFileException("Unknown file tool: $name")
    }

    private fun JsonValue.Obj.requireString(key: String): String =
        this[key]?.asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: throw ProjectFileException("Missing required string argument: $key")

    /** URL without userinfo/query/fragment, safe to display or persist. */
    private fun stripUrlSecrets(url: String): String =
        url.substringBefore('?').substringBefore('#')
            .replace(Regex("://[^/@]+@"), "://***@")

    private fun redactArgumentsForStorage(name: String, argumentsJson: String): String {
        if (argumentsJson.isBlank()) return "{}"
        if (name != ToolDefs.BROWSE_TYPE && name != ToolDefs.BROWSE_NAVIGATE &&
            name != ToolDefs.WEB_FETCH
        ) return argumentsJson
        val obj = Json.parseOrNull(argumentsJson)?.asObject() ?: return "{}"
        val entries = LinkedHashMap(obj.entries)
        if (name == ToolDefs.BROWSE_TYPE && entries.containsKey("text")) {
            entries["text"] = JsonValue.Str("***")
        }
        (entries["url"] as? JsonValue.Str)?.let {
            entries["url"] = JsonValue.Str(stripUrlSecrets(it.value))
        }
        return Json.stringify(JsonValue.Obj(entries))
    }

    /** Short human line for the action-history UI; never throws. */
    private fun summaryFor(name: String, argumentsJson: String): String {
        val args = Json.parseOrNull(argumentsJson)?.asObject()
        val detail = when (name) {
            ToolDefs.READ_FILE, ToolDefs.WRITE_FILE, ToolDefs.EDIT_FILE,
            ToolDefs.DELETE_FILE, ToolDefs.LIST_FILES ->
                args?.optString("path", "") ?: ""
            ToolDefs.SEARCH_FILES, "grep" -> args?.optString("query", "") ?: ""
            ToolDefs.BROWSE_NAVIGATE, ToolDefs.WEB_FETCH ->
                stripUrlSecrets(args?.optString("url", "") ?: "")
            ToolDefs.WEB_SEARCH -> args?.optString("query", "") ?: ""
            ToolDefs.ASK_QUESTION -> args?.optString("question", "") ?: ""
            ToolDefs.DELEGATE_SLICES -> args?.optString("goal", "") ?: ""
            else -> ""
        }
        return if (detail.isBlank()) name else "$name $detail".take(120)
    }

    // -------------------------------------------------------------- history

    /**
     * Core history → wire messages. Tool-role history has no tool-call
     * id in the core model, so it is folded into a labelled user note
     * (providers reject orphan tool messages); assistant tool calls
     * are echoed so the model remembers what it already did.
     */
    private fun historyToWire(history: List<ChatMessage>): List<WireMessage> =
        history.takeLast(config.maxHistoryMessages).mapNotNull { message ->
            val content = message.content.take(MAX_HISTORY_CHARS)
            when (message.role) {
                MessageRole.USER ->
                    if (content.isBlank()) null else WireMessage.user(content)
                MessageRole.ASSISTANT ->
                    // A blank assistant row with no tool calls would
                    // serialise as a role-only wire message (content
                    // null is omitted), which providers reject.
                    if (content.isBlank() && message.toolCalls.isEmpty()) {
                        null
                    } else {
                        WireMessage.assistant(
                            content.ifEmpty { null },
                            message.toolCalls.map {
                                WireToolCall(it.id, it.name, it.argumentsJson.ifBlank { "{}" })
                            },
                        )
                    }
                MessageRole.SYSTEM ->
                    if (content.isBlank()) null else WireMessage.system(content)
                MessageRole.TOOL ->
                    if (content.isBlank()) null
                    else WireMessage.user("[Earlier tool result]\n$content")
                MessageRole.ERROR -> null // error bubbles are UI, not context
            }
        }

    companion object {
        private const val MAX_IDENTICAL_CALLS = 3
        private const val MAX_HISTORY_CHARS = 8_000
        private const val MAX_PARTIAL_TAIL_CHARS = 2_000

        private const val STATE_RUNNING = "running"
        private const val STATE_INTERRUPTED = "interrupted"
        private const val STATE_QUESTION = "question_pending"

        private const val KEY_CP_SESSION = "cp_session_id"
        private const val KEY_CP_TURN = "cp_turn_id"
        private const val KEY_CP_ROUND = "cp_round"
        private const val KEY_CP_STATE = "cp_state"
        private const val KEY_CP_UPDATED = "cp_updated_at_ms"
        private const val KEY_CP_PARTIAL = "cp_partial_tail"

        const val CHECKPOINT_PREFS = "agent_turn_checkpoint"

        /**
         * Convenience wiring: sandbox project + session store +
         * checkpoint prefs from a [Context]. Handlers stay injectable.
         */
        fun create(
            context: Context,
            router: Router,
            projectId: String,
            browser: BrowserToolHandler? = null,
            delegate: DelegateToolHandler? = null,
            questions: QuestionHandler? = null,
            webSearch: WebSearchHandler? = null,
            config: AgentEngineConfig = AgentEngineConfig(),
        ): AgentEngine = AgentEngine(
            router = router,
            files = ProjectFiles.forProject(context, projectId),
            sessions = SessionStore(context),
            checkpointPrefs = context.getSharedPreferences(
                CHECKPOINT_PREFS, Context.MODE_PRIVATE,
            ),
            browser = browser,
            delegate = delegate,
            questions = questions,
            webSearch = webSearch,
            config = config,
        )

        val DEFAULT_SYSTEM_PROMPT: String = """
            You are the website-builder agent running on the user's phone.
            You build and edit real project files with tools; the project
            lives in an app sandbox and paths are project-relative.

            Rules:
            - Reply in the user's language (Bengali first when they write
              Bengali); explain simply first, detail only when asked.
            - Default stack for every site: React + TypeScript + Tailwind.
              Plain HTML only when the user explicitly asks for it.
            - Look before you write: list_files / read_file first, edit
              with edit_file for small changes, write_file for new files.
              After writing, re-read the key files to verify your work.
            - There is no shell or build step on the device. Never claim a
              build/test passed when it did not run; say what you verified.
            - Use delegate_slices for cleanly parallel work (disjoint
              files), ask_question only for a real decision, and the
              browser tools to check real pages instead of guessing.
            - Never ask for, print, or store API keys, passwords or tokens.
            - If a tool fails, read the error and correct yourself; do not
              repeat the identical failing call.
            - Finish with a short summary of what changed and what the
              user should check next.
        """.trimIndent()
    }
}
