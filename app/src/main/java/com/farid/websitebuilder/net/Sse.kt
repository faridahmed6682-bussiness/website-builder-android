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
                // +1 for the '\n' joiner dispatch() will insert
                // BETWEEN lines: the first line has no joiner, so
                // a joined payload of exactly MAX_SSE_EVENT_CHARS
                // passes (exact cap, like the line cap).
                val joiner = if (dataLines.isEmpty()) 0 else 1
                if (dataLines.size >= MAX_SSE_DATA_LINES ||
                    dataChars + joiner + value.length >
                    MAX_SSE_EVENT_CHARS
                ) {
                    throw IOException(
                        "SSE event exceeds $MAX_SSE_EVENT_CHARS chars; " +
                            "refusing stream.",
                    )
                }
                dataLines.add(value)
                dataChars += joiner + value.length
            }
            "event" -> if (value.length <= MAX_SSE_FIELD_CHARS) event = value
            // Length first: contains() must not scan a line-sized
            // value that is going to be dropped anyway.
            "id" -> if (value.length <= MAX_SSE_FIELD_CHARS &&
                !value.contains('\u0000')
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

/** Max buffered bytes scanned for a terminator per step (one okio segment). */
private const val SSE_SCAN_WINDOW_BYTES = 8_192L

/**
 * Stateful capped line reader (pass-3 M12). A CR terminator returns
 * the line immediately and remembers a possible pending LF to
 * swallow on the next read — it never blocks waiting for the byte
 * after CR, so a CR-only stream flushed per event (`data: {...}\r\r`)
 * dispatches on the blank line instead of stalling until the next
 * chunk. Lines longer than [MAX_SSE_LINE_BYTES] throw instead of
 * buffering without bound; a final unterminated line at EOF
 * (Gemini-native shape) is still returned if it fits the cap.
 */
private class CappedLineReader(
    private val source: BufferedSource,
    private val onActivity: () -> Unit = {},
) {
    private var pendingLf = false

    /** Next line without terminator, or null at clean EOF. */
    fun readLine(): String? {
        if (pendingLf) {
            pendingLf = false
            // Swallow the LF of a CRLF pair. Blocking here is fine:
            // the previous line (possibly the dispatching blank
            // line) has already been returned to the caller.
            if (!source.request(1)) return null // EOF right after CR
            if (source.buffer[0] == '\n'.code.toByte()) source.skip(1)
        }
        // Bulk-scan only the already-buffered bytes for CR/LF
        // (pass-4 L1): searching with indexOf() would block on the
        // first search when only the other terminator has arrived
        // (the live CR-only stall), and skip(1)+writeByte per byte
        // made a 1 MiB line millions of okio operations. request(1)
        // returns immediately while bytes are buffered and blocks
        // only when the buffer is drained.
        val line = okio.Buffer()
        while (true) {
            if (!source.request(1)) {
                // EOF: a final unterminated line, or clean end.
                return if (line.size == 0L) null else line.readUtf8()
            }
            // Pass-5 L6: bytes arriving mid-line are activity, or a
            // lane dripping one very long line is idle-killed.
            onActivity()
            val buffered = source.buffer.size
            // Scan at most cap+1 bytes (pass-5 L6): a huge buffered
            // line is refused without scanning it all, and indexOf
            // walks okio segments instead of per-byte indexing.
            // The bound must be passed TO indexOf (FIX2): the
            // unbounded overload scans the whole buffer, so on a
            // pre-buffered LF-only stream the CR search rescanned
            // every remaining byte for every line (quadratic), and
            // a line past the cap was scanned in full before being
            // refused. The extra window cap keeps each byte scanned
            // O(1) times even when the buffer holds far more than
            // one line: no terminator in the window means those
            // bytes are safe to move into [line] and scan the next
            // window, instead of rescanning the buffered remainder
            // on the next line.
            val scanLimit = minOf(
                buffered,
                MAX_SSE_LINE_BYTES + 1L - line.size,
                SSE_SCAN_WINDOW_BYTES,
            ).coerceAtLeast(0L)
            val lf = source.buffer.indexOf('\n'.code.toByte(), 0L, scanLimit)
            val cr = source.buffer.indexOf('\r'.code.toByte(), 0L, scanLimit)
            val termAt = listOf(lf, cr).filter { it >= 0 }.minOrNull()
            var i = 0L
            var terminator: Byte? = null
            if (termAt != null && termAt < scanLimit) {
                i = termAt
                terminator = source.buffer[i]
            } else {
                i = scanLimit
            }
            if (line.size + i > MAX_SSE_LINE_BYTES) {
                throw IOException(
                    "SSE line exceeds $MAX_SSE_LINE_BYTES bytes; " +
                        "refusing stream.",
                )
            }
            if (i > 0) line.write(source.buffer, i)
            if (terminator != null) {
                source.skip(1)
                if (terminator == '\r'.code.toByte()) pendingLf = true
                return line.readUtf8()
            }
            // No terminator buffered yet: loop to await more bytes.
        }
    }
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
    onActivity: () -> Unit = {},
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

    val reader = CappedLineReader(source, onActivity)
    while (!isCancelled()) {
        val line = reader.readLine() ?: break // EOF: Gemini-native terminator
        // Any wire line (incl. keepalive comments) is stream
        // activity for idle-deadline purposes (pass-3 M3).
        onActivity()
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
