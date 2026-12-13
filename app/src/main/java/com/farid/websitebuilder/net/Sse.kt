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
 */
class SseParser {
    private val dataLines = mutableListOf<String>()
    private var event: String? = null
    private var id: String? = null

    /** Feed one line (without its terminator). Returns an event on dispatch. */
    fun feed(line: String): SseEvent? {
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
            "data" -> dataLines.add(value)
            "event" -> event = value
            "id" -> if (!value.contains('\u0000')) id = value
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
        event = null
        // id persists across events per spec; keep it.
        return out
    }
}

/** Parse a whole in-memory SSE payload. Convenience for tests/fixtures. */
fun parseSse(text: String): List<SseEvent> {
    val parser = SseParser()
    val out = mutableListOf<SseEvent>()
    text.lineSequence().forEach { line -> parser.feed(line.trimEnd('\r'))?.let(out::add) }
    parser.finish()?.let(out::add)
    return out
}

/**
 * Read SSE events from a live response body, line by line.
 * Network chunks do not align with events, so this buffers via [SseParser]
 * until a blank line. Stops early when [isCancelled] turns true or the
 * handler returns false. Returns true if a `[DONE]` event was seen.
 *
 * @throws IOException on transport failure (including Call.cancel()).
 */
fun readSseEvents(
    source: BufferedSource,
    isCancelled: () -> Boolean = { false },
    onEvent: (SseEvent) -> Boolean,
): Boolean {
    val parser = SseParser()
    var sawDone = false
    while (!isCancelled()) {
        val line = source.readUtf8Line() ?: break // EOF: Gemini-native terminator
        val event = parser.feed(line) ?: continue
        if (event.isDone) {
            sawDone = true
            break
        }
        if (!onEvent(event)) return sawDone
    }
    if (!sawDone && !isCancelled()) {
        parser.finish()?.let { event ->
            if (event.isDone) sawDone = true else onEvent(event)
        }
    }
    return sawDone
}
