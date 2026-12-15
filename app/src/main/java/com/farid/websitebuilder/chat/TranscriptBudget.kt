package com.farid.websitebuilder.chat

import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.MessageRole
import java.io.Reader

/**
 * The one stored-transcript budget every writer and reader agrees
 * on (memory/OOM H1). Before this, [SessionStore] appended without
 * any size budget (~1 MB per build turn) while the JSON parser
 * refuses inputs over 4M chars, so a chat that grew past the parse
 * cap read back as "corrupt" and could never be opened again; the
 * cloud copy meanwhile allowed ~35 MB of chunks that could never
 * land locally. Now:
 *
 * - a stored transcript serialises to at most [MAX_TRANSCRIPT_CHARS]
 *   chars — safely under the parser's 4M-char cap, so anything
 *   written can always be read back;
 * - oversized fields are shrunk first (tool arguments/results to a
 *   stub naming the original size, long content truncated with a
 *   marker), then the OLDEST messages are pruned, leaving one
 *   honest marker message saying how many were omitted;
 * - an already-oversized file on disk is recovered by streaming it
 *   element by element ([scanArrayElements]) and keeping the
 *   newest window that fits, never by loading it whole.
 */
internal object TranscriptBudget {

    /**
     * Serialised transcript cap in chars. The parser cap is
     * 4 * 1024 * 1024 chars; the headroom absorbs the marker and
     * separators, and 5 cloud chunks of 700_000 bytes align with
     * it (see ChatSyncCodec.MAX_CHUNKS).
     */
    const val MAX_TRANSCRIPT_CHARS = 3_500_000

    /** Stored messages per chat, marker included. */
    const val MAX_MESSAGES = 5_000

    /** Per-message content cap in the stored copy. */
    const val MAX_CONTENT_CHARS = 200_000

    /** Per tool-call arguments/result cap; beyond it a stub. */
    const val MAX_TOOL_JSON_CHARS = 64_000

    /**
     * Cumulative tool JSON kept verbatim per message (newest calls
     * first); older calls keep name/status/summary with stubbed
     * arguments/results, so one huge build turn cannot eat the
     * whole transcript budget by itself.
     */
    const val MAX_TOOL_JSON_PER_MESSAGE = 1_000_000

    const val MARKER_ID = "transcript-budget-pruned-marker"

    private const val MAX_SUMMARY_CHARS = 2_000
    private const val MAX_EXTRA_CONTENT_JSON_CHARS = 16_384

    /**
     * Aligned with SessionStore's read cap (the engine's config
     * maximum): a lower cap here silently dropped tool calls
     * 1001+ of a long turn on the next write. Payload is
     * degraded to fit instead (see [shrink]).
     */
    private const val MAX_TOOL_CALLS_PER_MESSAGE = 5_000

    /** Serialised keys/punctuation/status/timestamps per call. */
    private const val TOOL_CALL_OVERHEAD_CHARS = 224
    private const val MAX_ATTACHMENTS_PER_MESSAGE = 20
    private const val MARKER_RESERVE_CHARS = 512

    private val MARKER_COUNT = Regex("""^(\d+) older message""")
    private val TRUNCATED_CONTENT_SUFFIX =
        Regex("""\n\[truncated in stored copy — original was \d+ chars\]$""")

    data class Result(
        val messages: List<ChatMessage>,
        /** Messages pruned by this call (marker excluded). */
        val prunedCount: Int,
        /** Messages whose fields were shrunk by this call. */
        val shrunkCount: Int,
    )

    fun isMarker(message: ChatMessage): Boolean =
        message.id == MARKER_ID &&
            MARKER_COUNT.containsMatchIn(message.content)

    fun markerMessage(
        sessionId: String,
        omittedCount: Int,
        createdAtMs: Long,
    ): ChatMessage = ChatMessage(
        id = MARKER_ID,
        sessionId = sessionId,
        role = MessageRole.ASSISTANT,
        content = "$omittedCount older message" +
            (if (omittedCount == 1) " was" else "s were") +
            " omitted from this chat's stored history to keep it " +
            "within the size limit. The newest messages below " +
            "are complete as stored.",
        createdAtMs = createdAtMs,
    )

    /**
     * Shrink + prune [messages] to the budget. [encodeChars] is
     * the caller's exact serialised size for one message, so the
     * write cap and the parse cap agree by construction.
     * [alreadyOmitted] counts messages a recovery scan dropped
     * before this call; they join the marker total. An existing
     * marker is folded into the new total, never duplicated.
     */
    fun enforce(
        messages: List<ChatMessage>,
        alreadyOmitted: Int = 0,
        encodeChars: (ChatMessage) -> Int,
    ): Result {
        var previousOmitted = 0
        val real = ArrayList<ChatMessage>(messages.size)
        for (message in messages) {
            if (isMarker(message)) {
                val count = MARKER_COUNT.find(message.content)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                previousOmitted = maxOf(previousOmitted, count)
            } else {
                real += message
            }
        }
        var shrunk = 0
        val capped = real.map { message ->
            val out = shrink(message)
            if (out != message) shrunk++
            out
        }.toMutableList()
        // The newest message is never pruned for size alone:
        // if it does not fit even by itself (escaping expanded
        // it past shrink's raw-length accounting), degrade its
        // payload — extra content, tool JSON, summaries, then
        // content — until it fits exactly. Dropping the user's
        // latest turn while keeping a marker is the last resort
        // this replaces.
        if (capped.isNotEmpty()) {
            val limit = MAX_TRANSCRIPT_CHARS - 2 - MARKER_RESERVE_CHARS
            val newest = capped.last()
            if (encodeChars(newest) + 1 > limit) {
                val degraded = degradeToFit(newest, limit, encodeChars)
                if (degraded != newest) shrunk++
                capped[capped.lastIndex] = degraded
            }
        }
        val sizes = capped.map { encodeChars(it).coerceAtLeast(1) + 1 }
        val omittedBefore = previousOmitted + alreadyOmitted
        // Always reserve room for the marker: pruning decided
        // below may need one even when nothing was omitted before.
        var total = 2 + MARKER_RESERVE_CHARS
        var keepFrom = capped.size
        while (keepFrom > 0) {
            val size = sizes[keepFrom - 1]
            val countAfter = capped.size - keepFrom + 1
            if (countAfter > MAX_MESSAGES - 1) break
            if (total + size > MAX_TRANSCRIPT_CHARS &&
                keepFrom < capped.size
            ) {
                break
            }
            total += size
            keepFrom--
        }
        // Safety net only: degradeToFit above bounds the newest
        // message, so this fires only if encodeChars still
        // disagrees — prune rather than write unreadable.
        if (keepFrom == capped.size - 1 &&
            total > MAX_TRANSCRIPT_CHARS
        ) {
            keepFrom = capped.size
        }
        val pruned = keepFrom
        val kept = capped.drop(keepFrom)
        val omitted = omittedBefore + pruned
        val out = if (omitted > 0) {
            listOf(
                markerMessage(
                    sessionId = kept.firstOrNull()?.sessionId
                        ?: real.firstOrNull()?.sessionId ?: "",
                    omittedCount = omitted,
                    createdAtMs = kept.firstOrNull()?.createdAtMs
                        ?: System.currentTimeMillis(),
                ),
            ) + kept
        } else {
            kept
        }
        return Result(out, pruned, shrunk)
    }

    /**
     * Cap one message's fields; identity and order preserved.
     * The per-message tool budget counts EVERY serialised field
     * — arguments, result, extra content, summary, id/name and
     * per-call overhead — not just arguments/result: 300 calls
     * carrying 16k of extra content each used to sail through
     * shrink at ~5M chars and then get the whole (newest)
     * message pruned by [enforce]. Degradation is graduated,
     * newest calls first: keep verbatim, else drop only the
     * extra content, else stub arguments/results and shrink
     * the summary to whatever budget remains. Tool calls
     * themselves are kept up to the store cap; only payload
     * degrades.
     */
    fun shrink(message: ChatMessage): ChatMessage {
        val content = when {
            message.content.length <= MAX_CONTENT_CHARS -> message.content
            TRUNCATED_CONTENT_SUFFIX.containsMatchIn(message.content) &&
                message.content.length <= MAX_CONTENT_CHARS + 128 ->
                message.content
            else -> message.content.take(MAX_CONTENT_CHARS) +
                "\n[truncated in stored copy — original was " +
                "${message.content.length} chars]"
        }
        // Newest tool calls keep verbatim JSON first.
        var toolBudget = MAX_TOOL_JSON_PER_MESSAGE
        val calls = message.toolCalls
            .takeLast(MAX_TOOL_CALLS_PER_MESSAGE)
            .asReversed().map { call ->
                val id = call.id.take(500)
                val name = call.name.take(200)
                val summary = call.summary.take(MAX_SUMMARY_CHARS)
                val args = capToolJson(call.argumentsJson)
                val result = call.resultJson?.let { capToolJson(it) }
                val extra = call.extraContentJson
                    ?.takeIf { it.length <= MAX_EXTRA_CONTENT_JSON_CHARS }
                val skeleton = TOOL_CALL_OVERHEAD_CHARS + id.length +
                    name.length
                val payload = args.length + (result?.length ?: 0)
                val fullCost = skeleton + summary.length + payload +
                    (extra?.length ?: 0)
                when {
                    fullCost <= toolBudget -> {
                        toolBudget -= fullCost
                        call.copy(
                            id = id, name = name,
                            argumentsJson = args, resultJson = result,
                            summary = summary, extraContentJson = extra,
                        )
                    }
                    extra != null &&
                        fullCost - extra.length <= toolBudget -> {
                        // Drop only the echo payload; the call's
                        // arguments/result/summary survive.
                        toolBudget -= fullCost - extra.length
                        call.copy(
                            id = id, name = name,
                            argumentsJson = args, resultJson = result,
                            summary = summary, extraContentJson = null,
                        )
                    }
                    else -> {
                        val stubArgs = stubJson(call.argumentsJson.length)
                        val stubResult = call.resultJson?.let {
                            stubJson(it.length)
                        }
                        // Skeleton ids/names are capped tighter
                        // once stubbing: 5,000 stubbed calls must
                        // still fit the transcript by themselves.
                        val stubId = id.take(64)
                        val stubName = name.take(64)
                        val stubSkeleton = TOOL_CALL_OVERHEAD_CHARS +
                            stubId.length + stubName.length +
                            stubArgs.length + (stubResult?.length ?: 0)
                        val summaryRoom = (toolBudget - stubSkeleton)
                            .coerceIn(0, 200)
                        val stubSummary = summary.take(summaryRoom)
                        toolBudget -= stubSkeleton + stubSummary.length
                        call.copy(
                            id = stubId, name = stubName,
                            argumentsJson = stubArgs,
                            resultJson = stubResult,
                            summary = stubSummary,
                            extraContentJson = null,
                        )
                    }
                }
            }.asReversed()
        return message.copy(
            id = message.id.take(500),
            content = content,
            model = message.model.take(200),
            toolCalls = calls,
            attachments = message.attachments
                .take(MAX_ATTACHMENTS_PER_MESSAGE).map { a ->
                    a.copy(
                        id = a.id.take(500),
                        name = a.name.take(200),
                        mimeType = a.mimeType.take(200),
                        uri = a.uri.take(2_048),
                    )
                },
            checkpointId = message.checkpointId?.take(500),
        )
    }

    /**
     * Exact-size degradation for a message that must survive
     * (the newest): apply payload cuts in order, re-measuring
     * with the caller's exact encoder after each, until it
     * fits [limit]. The final skeleton (no content, no calls)
     * always fits, so this never returns an over-limit copy
     * unless the encoder itself disagrees with that.
     */
    private fun degradeToFit(
        message: ChatMessage,
        limit: Int,
        encodeChars: (ChatMessage) -> Int,
    ): ChatMessage {
        var out = message
        fun fits() = encodeChars(out) + 1 <= limit
        if (fits()) return out
        out = out.copy(toolCalls = out.toolCalls.map {
            it.copy(extraContentJson = null)
        })
        if (fits()) return out
        out = out.copy(toolCalls = out.toolCalls.map {
            it.copy(
                argumentsJson = stubJson(it.argumentsJson.length),
                resultJson = it.resultJson?.let { r -> stubJson(r.length) },
            )
        })
        if (fits()) return out
        out = out.copy(toolCalls = out.toolCalls.map {
            it.copy(summary = it.summary.take(200))
        })
        if (fits()) return out
        out = out.copy(
            attachments = emptyList(),
            toolCalls = out.toolCalls.map {
                it.copy(
                    id = it.id.take(64), name = it.name.take(64),
                    summary = "",
                )
            },
        )
        if (fits()) return out
        if (out.content.length > 10_000) {
            out = out.copy(
                content = out.content.take(10_000) +
                    "\n[truncated in stored copy — original was " +
                    "${message.content.length} chars]",
            )
            if (fits()) return out
        }
        while (out.toolCalls.isNotEmpty() && !fits()) {
            out = out.copy(
                toolCalls = out.toolCalls.drop(
                    maxOf(1, out.toolCalls.size / 2),
                ),
            )
        }
        if (fits()) return out
        return out.copy(content = "", toolCalls = emptyList())
    }

    private fun capToolJson(json: String): String =
        if (json.length <= MAX_TOOL_JSON_CHARS) json
        else stubJson(json.length)

    private fun stubJson(originalChars: Int): String =
        "{\"truncated\":true,\"originalChars\":$originalChars}"

    // ------------------------------------------------------ recovery scan

    data class ScanResult(
        /** Top-level elements handed to the callback. */
        val elements: Int,
        /** Elements over the element cap (prefix handed over). */
        val oversizeElements: Int,
        /** True when a `[` array start was seen. */
        val sawArray: Boolean,
        /** True when EOF arrived mid-element / before `]`. */
        val truncatedTail: Boolean,
    )

    /**
     * Stream a JSON array's top-level elements without loading
     * the whole file: each element's text is handed to [onElement]
     * (at most [maxElementChars] chars buffered; a longer element
     * is reported via [onOversizeElement] with its first
     * [prefixChars] chars and the rest scanned past, structure
     * tracked so string contents cannot fake a boundary). This
     * recovers the readable window of an oversized transcript
     * file instead of bricking the chat.
     */
    fun scanArrayElements(
        reader: Reader,
        maxElementChars: Int = MAX_TRANSCRIPT_CHARS,
        prefixChars: Int = 4_096,
        onElement: (String) -> Unit,
        onOversizeElement: (prefix: String) -> Unit,
    ): ScanResult {
        val buf = CharArray(8_192)
        var elements = 0
        var oversize = 0
        var sawArray = false
        var closed = false
        // Element accumulation state.
        var inElement = false
        var depth = 0
        var inString = false
        var escaped = false
        var element = StringBuilder()
        var elementOversize = false
        var elementPrefix = ""

        fun finishElement() {
            if (!inElement) return
            val text = element.toString().trim()
            if (elementOversize) {
                oversize++
                onOversizeElement(elementPrefix)
            } else if (text.isNotEmpty()) {
                elements++
                onElement(text)
            }
            inElement = false
            depth = 0
            inString = false
            escaped = false
            element = StringBuilder()
            elementOversize = false
            elementPrefix = ""
        }

        fun appendChar(c: Char) {
            if (elementOversize) return
            if (element.length >= maxElementChars) {
                elementOversize = true
                elementPrefix = element.substring(
                    0, minOf(prefixChars, element.length),
                )
                element = StringBuilder()
                return
            }
            element.append(c)
        }

        while (true) {
            val read = reader.read(buf)
            if (read < 0) break
            for (i in 0 until read) {
                val c = buf[i]
                if (!sawArray) {
                    if (c == '[') sawArray = true
                    continue
                }
                if (closed) break
                if (!inElement) {
                    when {
                        c == ']' -> closed = true
                        c == ',' || c.isWhitespace() -> Unit
                        else -> {
                            inElement = true
                            depth = 0
                            inString = false
                            escaped = false
                            // fall through to consume c below
                            if (c == '"') {
                                inString = true
                            } else if (c == '{' || c == '[') {
                                depth++
                            }
                            appendChar(c)
                        }
                    }
                    continue
                }
                if (inString) {
                    appendChar(c)
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                    continue
                }
                when (c) {
                    '"' -> {
                        inString = true
                        appendChar(c)
                    }
                    '{', '[' -> {
                        depth++
                        appendChar(c)
                    }
                    '}', ']' -> {
                        if (depth == 0) {
                            // `]` closing the outer array ends a
                            // primitive element; a stray `}` is
                            // corrupt tail, kept in the element so
                            // it fails parsing and is counted.
                            if (c == ']') {
                                finishElement()
                                closed = true
                            } else {
                                appendChar(c)
                            }
                        } else {
                            depth--
                            appendChar(c)
                            if (depth == 0) finishElement()
                        }
                    }
                    ',' -> {
                        if (depth == 0) finishElement()
                        else appendChar(c)
                    }
                    else -> appendChar(c)
                }
            }
            if (closed) break
        }
        val truncatedTail = sawArray && !closed
        if (inElement) {
            // Torn tail: a complete-looking element at EOF is
            // still handed over (its parse decides); anything
            // else counts as one more omitted element via the
            // oversize/invalid path of the caller.
            finishElement()
        }
        return ScanResult(elements, oversize, sawArray, truncatedTail)
    }
}
