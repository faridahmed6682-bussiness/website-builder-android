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
    private const val MAX_TOOL_CALLS_PER_MESSAGE = 1_000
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
        // A single newest message larger than the whole budget
        // (encodeChars disagrees with shrink's caps) is kept only
        // if it fits with the marker; otherwise it is pruned too
        // rather than written unreadable.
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

    /** Cap one message's fields; identity and order preserved. */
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
                val args = capToolJson(call.argumentsJson)
                val result = call.resultJson?.let { capToolJson(it) }
                val cost = args.length + (result?.length ?: 0)
                if (cost <= toolBudget) {
                    toolBudget -= cost
                    call.copy(
                        id = call.id.take(500),
                        name = call.name.take(200),
                        argumentsJson = args,
                        resultJson = result,
                        summary = call.summary.take(MAX_SUMMARY_CHARS),
                        extraContentJson = call.extraContentJson
                            ?.takeIf {
                                it.length <= MAX_EXTRA_CONTENT_JSON_CHARS
                            },
                    )
                } else {
                    call.copy(
                        id = call.id.take(500),
                        name = call.name.take(200),
                        argumentsJson = stubJson(call.argumentsJson.length),
                        resultJson = call.resultJson?.let {
                            stubJson(it.length)
                        },
                        summary = call.summary.take(MAX_SUMMARY_CHARS),
                        extraContentJson = null,
                    )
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
     * Cheap serialised-size estimate for read paths (the exact
     * size is enforced again on write): field lengths plus fixed
     * per-message overhead. Escaping can expand the stored form
     * beyond this, which the write-side exact check then prunes.
     */
    fun approxChars(message: ChatMessage): Int {
        var total = 512 + message.content.length + message.id.length +
            message.model.length
        for (call in message.toolCalls) {
            total += 256 + call.argumentsJson.length +
                (call.resultJson?.length ?: 0) + call.summary.length +
                (call.extraContentJson?.length ?: 0) + call.name.length
        }
        for (a in message.attachments) {
            total += 128 + a.name.length + a.uri.length
        }
        return total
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
                elementPrefix = element.take(prefixChars)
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
