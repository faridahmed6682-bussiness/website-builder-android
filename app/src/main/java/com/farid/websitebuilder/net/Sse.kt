package com.farid.websitebuilder.net

import java.io.IOException
import okio.BufferedSource

/** One dispatched Server-Sent Event. [data] is the joined `data:` payload. */
data class SseEvent(
    val data: String,
    val event: String? = null,
    val id: String? = null,
) {
    /** OpenAI-compat stream terminator. Gemini-native has none (EOF ends it). */
    val isDone: Boolean get() = data.trim() == "[DONE]"
}

/*
 * Hard caps for untrusted provider streams (audit HIGH: unbounded SSE
 * reads). A buggy/hostile lane must not OOM a 4 GB phone with one
 * endless line, an event that never dispatches, or an infinite drip of
 * tiny events. Every cap is far above a legitimate chunk: a whole
 * non-streaming-shaped reply at the 8k-token default is tens of KB of
 * JSON, not megabytes. Exceeding a cap fails the stream with an
 * [IOException] instead of truncating silently (truncated tool-call
 * arguments would be corrupt, not merely short).
 */
internal const val MAX_SSE_LINE_BYTES = 1_048_576 // 1 MiB per wire line
internal const val MAX_SSE_EVENT_CHARS = 1_048_576 // joined data: payload
internal const val MAX_SSE_DATA_LINES = 4_096 // data: lines per event
internal const val MAX_SSE_FIELD_CHARS = 1_024 // event:/id: values kept
internal const val MAX_SSE_EVENTS = 200_000 // dispatched events per stream
internal const val MAX_SSE_LINES = 500_000 // wire lines per stream (incl. keepalives)
internal const val MAX_SSE_TOTAL_DATA_CHARS = 16_777_216 // 16 MiChars per stream

/**
 * Pure, line-fed SSE parser (no Android, no org.json — unit-testable).
 *
 * Handles the wire quirks that actually occur (R8 §3.2):
 *  - keepalive comment lines (`: OPENROUTER PROCESSING`) are ignored;
 *  - multi-line `data:` fields join with `\n`;
 *  - `event:` / `id:` / `retry:` fields, unknown fields ignored;
 *  - a single leading space after the colon is stripped, per spec;
 *  - blank line dispatches; [finish] flushes a trailing event at EOF
 *    (Gemini-native streams end by closing the body, with no [DONE]).
 *
 * Buffered state is capped (see the MAX_SSE_* constants): [feed] throws
 * [IOException] when a line or the buffered event grows past its cap,
 * so the caller fails the stream instead of accumulating without bound.
 * Overlong `event:`/`id:` values are dropped rather than stored; they
 * carry no payload and must not kill an otherwise healthy stream.
 */
class SseParser {
    private var firstLine = true
    private val dataLines = mutableListOf<String>()
    private var dataChars = 0
    private var event: String? = null
    private var id: String? = null

    /** Feed one line (without its terminator). Returns an event on dispatch. */
    fun feed(rawLine: String): SseEvent? {
        // A UTF-8 BOM would make the first field "\uFEFFdata" and
        // silently drop the first chunk (L4).
        val line = if (firstLine) {
            firstLine = false
            rawLine.removePrefix("\uFEFF")
        } else {
            rawLine
        }
        if (line.length > MAX_SSE_LINE_BYTES) {
            throw IOException(
                "SSE line exceeds $MAX_SSE_LINE_BYTES chars; refusing stream.",
            )
        }
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(":")) return null // comment / keepalive
        val colon = line.indexOf(':')
        val field: String
        val value: String
        if (colon < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colon)
            value = line.substring(colon + 1).removePrefix(" ")
        }
        when (field) {
            "data" -> {
                // +1 for the '\n' joiner dispatch() will insert.
                if (dataLines.size >= MAX_SSE_DATA_LINES ||
                    dataChars + value.length + 1 > MAX_SSE_EVENT_CHARS
                ) {
                    throw IOException(
                        "SSE event exceeds $MAX_SSE_EVENT_CHARS chars; " +
                            "refusing stream.",
                    )
                }
                dataLines.add(value)
                dataChars += value.length + 1
            }
            "event" -> if (value.length <= MAX_SSE_FIELD_CHARS) event = value
            "id" -> if (!value.contains('\u0000') &&
                value.length <= MAX_SSE_FIELD_CHARS
            ) {
                id = value
            }
            // "retry" and unknown fields: ignored by design.
        }
        return null
    }

    /** Flush any buffered event at end-of-stream. */
    fun finish(): SseEvent? = dispatch()

    private fun dispatch(): SseEvent? {
        if (dataLines.isEmpty()) {
            event = null
            return null
        }
        val out = SseEvent(dataLines.joinToString("\n"), event, id)
        dataLines.clear()
        dataChars = 0
        event = null
        // id persists across events per spec; keep it.
        return out
    }
}

/** Parse a whole in-memory SSE payload. Convenience for tests/fixtures. */
fun parseSse(text: String): List<SseEvent> {
    val parser = SseParser()
    val out = mutableListOf<SseEvent>()
    // Split on LF, CRLF and CR-only endings alike (L4).
    text.split(Regex("\r\n|\r|\n")).forEach { line ->
        parser.feed(line)?.let(out::add)
    }
    parser.finish()?.let(out::add)
    return out
}

/**
 * Read one line (without terminator) from [source], or null at clean
 * EOF. Unlike `readUtf8Line()`, a line longer than [MAX_SSE_LINE_BYTES]
 * throws instead of buffering without bound until the process dies.
 * A final line with no trailing newline (Gemini-native EOF shape) is
 * still returned, provided it fits the cap.
 */
private fun readCappedLine(source: BufferedSource): String? {
    // Search only the first cap+1 bytes for the newline: finding it at
    // index <= cap means the line fits; not finding it means either a
    // short unterminated tail at EOF or an overlong line.
    // CR-only endings are legal SSE (L4): split on the earliest of
    // LF / CR, consuming CRLF as one terminator.
    val lfAt = source.indexOf('\n'.code.toByte(), 0, MAX_SSE_LINE_BYTES + 1L)
    val crAt = source.indexOf('\r'.code.toByte(), 0, MAX_SSE_LINE_BYTES + 1L)
    val termAt = listOf(lfAt, crAt).filter { it >= 0 }.minOrNull()
    if (termAt != null) {
        val line = source.readUtf8(termAt)
        // Buffer now starts at the terminator. Consume it, plus the LF
        // of a CRLF pair (request() first: the LF may not have arrived
        // in the same network chunk as the CR).
        val isCrLf = crAt == termAt && source.request(2) &&
            source.buffer[1] == '\n'.code.toByte()
        source.skip(if (isCrLf) 2 else 1)
        return line
    }
    if (!source.request(MAX_SSE_LINE_BYTES + 1L)) {
        // EOF before cap+1 bytes: everything left is the final line.
        val remaining = source.buffer.size
        if (remaining == 0L) return null
        // remaining <= cap here (request() just proved fewer than
        // cap+1 bytes exist), so this read is bounded.
        return source.readUtf8(remaining).removeSuffix("\r") // trailing CR at EOF
    }
    throw IOException(
        "SSE line exceeds $MAX_SSE_LINE_BYTES bytes; refusing stream.",
    )
}

/**
 * Read SSE events from a live response body, line by line.
 * Network chunks do not align with events, so this buffers via [SseParser]
 * until a blank line. Stops early when [isCancelled] turns true or the
 * handler returns false. Returns true if a `[DONE]` event was seen.
 *
 * Line, event, and whole-stream sizes are capped (MAX_SSE_*): a lane
 * that drips keepalives or tiny events forever, or never terminates a
 * line/event, fails with [IOException] instead of hanging/OOMing.
 *
 * @throws IOException on transport failure (including Call.cancel())
 *   or when a size cap is exceeded.
 */
fun readSseEvents(
    source: BufferedSource,
    isCancelled: () -> Boolean = { false },
    onEvent: (SseEvent) -> Boolean,
): Boolean {
    val parser = SseParser()
    var sawDone = false
    var lines = 0
    var events = 0
    var totalDataChars = 0L

    fun account(event: SseEvent) {
        events++
        totalDataChars += event.data.length
        if (events > MAX_SSE_EVENTS ||
            totalDataChars > MAX_SSE_TOTAL_DATA_CHARS
        ) {
            throw IOException(
                "SSE stream exceeds size caps ($MAX_SSE_EVENTS events / " +
                    "$MAX_SSE_TOTAL_DATA_CHARS data chars); refusing stream.",
            )
        }
    }

    while (!isCancelled()) {
        val line = readCappedLine(source) ?: break // EOF: Gemini-native terminator
        if (++lines > MAX_SSE_LINES) {
            throw IOException(
                "SSE stream exceeds $MAX_SSE_LINES lines; refusing stream.",
            )
        }
        val event = parser.feed(line) ?: continue
        account(event)
        if (event.isDone) {
            sawDone = true
            break
        }
        if (!onEvent(event)) return sawDone
    }
    if (!sawDone && !isCancelled()) {
        parser.finish()?.let { event ->
            account(event)
            if (event.isDone) sawDone = true else onEvent(event)
        }
    }
    return sawDone
}
