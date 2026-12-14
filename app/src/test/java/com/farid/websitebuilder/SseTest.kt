package com.farid.websitebuilder

import com.farid.websitebuilder.net.SseEvent
import com.farid.websitebuilder.net.SseParser
import com.farid.websitebuilder.net.parseSse
import com.farid.websitebuilder.net.readSseEvents
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the pure SSE parser / reader (net/Sse.kt).
 * No network: [readSseEvents] is fed an in-memory okio [Buffer].
 */

class SseParserTest {

    @Test
    fun `single data line dispatches only on blank line`() {
        val parser = SseParser()
        assertNull(parser.feed("data: hello"))
        assertEquals(SseEvent("hello"), parser.feed(""))
        // Nothing buffered afterwards.
        assertNull(parser.feed(""))
        assertNull(parser.finish())
    }

    @Test
    fun `multi line data joins with newline`() {
        val parser = SseParser()
        parser.feed("data: {\"a\":")
        parser.feed("data: 1}")
        assertEquals(SseEvent("{\"a\":\n1}"), parser.feed(""))
    }

    @Test
    fun `keepalive comments are ignored and do not dispatch or reset`() {
        val parser = SseParser()
        assertNull(parser.feed(": OPENROUTER PROCESSING"))
        parser.feed("data: a")
        assertNull(parser.feed(":ping"))
        parser.feed("data: b")
        assertEquals(SseEvent("a\nb"), parser.feed(""))
        assertNull(parser.feed(": OPENROUTER PROCESSING"))
        assertNull(parser.finish())
    }

    @Test
    fun `event and id fields attach, id persists and event resets`() {
        val parser = SseParser()
        parser.feed("event: message")
        parser.feed("id: 42")
        parser.feed("data: first")
        assertEquals(SseEvent("first", event = "message", id = "42"), parser.feed(""))

        parser.feed("data: second")
        // Per spec the last event id carries over; the event name does not.
        assertEquals(SseEvent("second", event = null, id = "42"), parser.feed(""))

        parser.feed("id: 43")
        parser.feed("data: third")
        assertEquals(SseEvent("third", id = "43"), parser.feed(""))
    }

    @Test
    fun `only one leading space after the colon is stripped`() {
        val parser = SseParser()
        parser.feed("data:  two-spaces")
        parser.feed("data:no-space")
        parser.feed("data: one-space ")
        assertEquals(
            SseEvent(" two-spaces\nno-space\none-space "),
            parser.feed(""),
        )
    }

    @Test
    fun `empty data and bare data field both dispatch an empty payload`() {
        val parser = SseParser()
        parser.feed("data:")
        assertEquals(SseEvent(""), parser.feed(""))

        parser.feed("data")
        assertEquals(SseEvent(""), parser.feed(""))

        // An empty first line still counts when joining.
        parser.feed("data:")
        parser.feed("data: x")
        assertEquals(SseEvent("\nx"), parser.feed(""))
    }

    @Test
    fun `retry and unknown fields are ignored`() {
        val parser = SseParser()
        parser.feed("retry: 3000")
        parser.feed("foo: bar")
        parser.feed("data : not-a-data-field")
        // A block with no data lines dispatches nothing.
        assertNull(parser.feed(""))
        parser.feed("retry: 1000")
        parser.feed("data: real")
        assertEquals(SseEvent("real"), parser.feed(""))
    }

    @Test
    fun `event-only block dispatches nothing and clears the event name`() {
        val parser = SseParser()
        parser.feed("event: ping")
        parser.feed("id: 7")
        assertNull(parser.feed(""))
        parser.feed("data: after")
        assertEquals(SseEvent("after", event = null, id = "7"), parser.feed(""))
    }

    @Test
    fun `id containing NUL is ignored, previous id kept`() {
        val parser = SseParser()
        parser.feed("id: good")
        parser.feed("id: bad\u0000id")
        parser.feed("data: x")
        assertEquals(SseEvent("x", id = "good"), parser.feed(""))
    }

    @Test
    fun `colons inside the value are preserved`() {
        val parser = SseParser()
        parser.feed("data: {\"url\":\"https://example.invalid/a:b\"}")
        assertEquals(
            SseEvent("{\"url\":\"https://example.invalid/a:b\"}"),
            parser.feed(""),
        )
    }

    @Test
    fun `finish flushes a trailing event at EOF exactly once`() {
        val parser = SseParser()
        parser.feed("event: tail")
        parser.feed("data: no-blank-line")
        assertEquals(SseEvent("no-blank-line", event = "tail"), parser.finish())
        assertNull(parser.finish())
    }

    @Test
    fun `finish with nothing buffered returns null`() {
        val parser = SseParser()
        assertNull(parser.finish())
        parser.feed(": only a comment")
        assertNull(parser.finish())
    }

    @Test
    fun `isDone matches only the DONE terminator`() {
        assertTrue(SseEvent("[DONE]").isDone)
        assertTrue(SseEvent("  [DONE]  ").isDone)
        assertFalse(SseEvent("[DONE]x").isDone)
        assertFalse(SseEvent("[done]").isDone)
        assertFalse(SseEvent("").isDone)
        assertFalse(SseEvent("{\"choices\":[]}").isDone)
    }
}

class SseParseWholeTest {

    @Test
    fun `parses multiple events and the DONE terminator`() {
        val events = parseSse(
            "data: {\"n\":1}\n\n" +
                ": keepalive\n\n" +
                "event: msg\ndata: {\"n\":2}\n\n" +
                "data: [DONE]\n\n",
        )
        assertEquals(
            listOf(
                SseEvent("{\"n\":1}"),
                SseEvent("{\"n\":2}", event = "msg"),
                SseEvent("[DONE]"),
            ),
            events,
        )
        assertTrue(events.last().isDone)
    }

    @Test
    fun `handles CRLF line endings`() {
        val events = parseSse("data: a\r\n\r\ndata: b\r\n\r\n")
        assertEquals(listOf(SseEvent("a"), SseEvent("b")), events)
    }

    @Test
    fun `flushes a trailing event with no blank line`() {
        assertEquals(
            listOf(SseEvent("a"), SseEvent("tail")),
            parseSse("data: a\n\ndata: tail"),
        )
        assertEquals(listOf(SseEvent("tail")), parseSse("data: tail\n"))
    }

    @Test
    fun `empty and comment-only payloads yield no events`() {
        assertEquals(emptyList<SseEvent>(), parseSse(""))
        assertEquals(emptyList<SseEvent>(), parseSse("\n\n\n"))
        assertEquals(emptyList<SseEvent>(), parseSse(": ping\n: pong\n\n"))
    }
}

class SseReadEventsTest {

    private fun bufferOf(text: String): Buffer = Buffer().writeUtf8(text)

    @Test
    fun `stops at DONE and reports it, ignoring anything after`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: [DONE]\n\ndata: after\n\n"),
        ) { seen.add(it); true }
        assertTrue(sawDone)
        assertEquals(listOf(SseEvent("one")), seen)
    }

    @Test
    fun `EOF without DONE flushes the trailing event and reports false`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: tail"),
        ) { seen.add(it); true }
        assertFalse(sawDone)
        assertEquals(listOf(SseEvent("one"), SseEvent("tail")), seen)
    }

    @Test
    fun `DONE flushed at EOF counts and is not delivered to the handler`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: [DONE]"),
        ) { seen.add(it); true }
        assertTrue(sawDone)
        assertEquals(listOf(SseEvent("one")), seen)
    }

    @Test
    fun `handler returning false stops reading early`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: two\n\ndata: [DONE]\n\n"),
        ) { seen.add(it); false }
        assertFalse(sawDone)
        assertEquals(listOf(SseEvent("one")), seen)
    }

    @Test
    fun `already cancelled reads nothing and does not flush`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: [DONE]\n\n"),
            isCancelled = { true },
        ) { seen.add(it); true }
        assertFalse(sawDone)
        assertEquals(emptyList<SseEvent>(), seen)
    }

    @Test
    fun `cancellation mid-stream stops before later events and the EOF flush`() {
        var cancelled = false
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf("data: one\n\ndata: two\n\ndata: tail"),
            isCancelled = { cancelled },
        ) { seen.add(it); cancelled = true; true }
        assertFalse(sawDone)
        assertEquals(listOf(SseEvent("one")), seen)
    }

    @Test
    fun `keepalives and multi-line data survive the reader`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            bufferOf(": OPENROUTER PROCESSING\n\ndata: a\ndata: b\n\ndata: [DONE]\n\n"),
        ) { seen.add(it); true }
        assertTrue(sawDone)
        assertEquals(listOf(SseEvent("a\nb")), seen)
    }

    @Test
    fun `empty body yields no events and no DONE`() {
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(bufferOf("")) { seen.add(it); true }
        assertFalse(sawDone)
        assertEquals(emptyList<SseEvent>(), seen)
    }
}

class SsePass2Test {

    @Test
    fun `bom prefixed stream keeps its first chunk`() {
        val events = parseSse("\uFEFFdata: first\n\ndata: [DONE]\n\n")
        assertEquals(
            listOf(SseEvent("first"), SseEvent("[DONE]")),
            events,
        )
        val seen = mutableListOf<SseEvent>()
        readSseEvents(Buffer().writeUtf8("\uFEFFdata: first\n\ndata: [DONE]\n\n")) {
            seen.add(it); true
        }
        assertEquals(listOf(SseEvent("first")), seen)
    }

    @Test
    fun `cr-only line endings parse`() {
        assertEquals(
            listOf(SseEvent("a"), SseEvent("b")),
            parseSse("data: a\r\rdata: b\r\r"),
        )
        val seen = mutableListOf<SseEvent>()
        val sawDone = readSseEvents(
            Buffer().writeUtf8("data: a\r\rdata: [DONE]\r\r"),
        ) { seen.add(it); true }
        assertTrue(sawDone)
        assertEquals(listOf(SseEvent("a")), seen)
    }

    @Test
    fun `overlong line fails instead of buffering forever`() {
        val parser = SseParser()
        var threw = false
        try {
            parser.feed("data: " + "x".repeat(1_100_000))
        } catch (e: java.io.IOException) {
            threw = true
        }
        assertTrue(threw)
    }
}

class SsePass3Test {

    @Test
    fun `cr-only event dispatches without waiting for next chunk`() {
        val pipe = okio.Pipe(8_192)
        val seen = java.util.concurrent.CopyOnWriteArrayList<SseEvent>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val reader = Thread {
            readSseEvents(pipe.source.buffer()) { event ->
                seen.add(event)
                latch.countDown()
                true
            }
        }
        reader.isDaemon = true
        reader.start()
        val sink = okio.Buffer()
        sink.writeUtf8("data: a\r\r")
        pipe.sink.write(sink, sink.size)
        pipe.sink.flush()
        // The blank CR line must dispatch even though no further
        // byte has arrived (pass-3 M12).
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf(SseEvent("a")), seen.toList())
        val done = okio.Buffer()
        done.writeUtf8("data: [DONE]\r\r")
        pipe.sink.write(done, done.size)
        pipe.sink.flush()
        pipe.sink.close()
        reader.join(5_000)
        assertFalse(reader.isAlive)
    }

    @Test
    fun `activity callback fires for keepalive lines`() {
        var activity = 0
        val seen = mutableListOf<SseEvent>()
        readSseEvents(
            Buffer().writeUtf8(": PROCESSING\n\ndata: a\n\ndata: [DONE]\n\n"),
            onActivity = { activity++ },
        ) { seen.add(it); true }
        assertEquals(listOf(SseEvent("a")), seen)
        assertTrue("activity=$activity", activity >= 3)
    }
}

class SsePass5Test {

    @Test
    fun `activity fires while a long line is still dripping`() {
        val pipe = okio.Pipe(8_192)
        val seen = java.util.concurrent.CopyOnWriteArrayList<SseEvent>()
        val activity = java.util.concurrent.atomic.AtomicInteger(0)
        val reader = Thread {
            readSseEvents(
                pipe.source.buffer(),
                onActivity = { activity.incrementAndGet() },
            ) { event -> seen.add(event); true }
        }
        reader.isDaemon = true
        reader.start()
        val sink = pipe.sink.buffer()
        sink.writeUtf8("data: partial-without-newline")
        sink.flush()
        // No complete line yet, but bytes arrived: activity must fire
        // (pass-5 L6) or the idle deadline kills a dripping lane.
        val deadline = System.currentTimeMillis() + 5_000
        while (activity.get() == 0 &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        assertTrue("activity=${activity.get()}", activity.get() > 0)
        assertTrue(seen.isEmpty())
        sink.writeUtf8("\n\ndata: [DONE]\n\n")
        sink.flush()
        sink.close()
        reader.join(5_000)
        assertFalse(reader.isAlive)
        assertEquals(listOf(SseEvent("partial-without-newline")), seen.toList())
    }

    @Test
    fun `line at exactly cap passes and cap plus one fails`() {
        val atCap = "data: " + "x".repeat(1_048_576 - 6)
        val seen = mutableListOf<SseEvent>()
        readSseEvents(Buffer().writeUtf8(atCap + "\n\n")) {
            seen.add(it); true
        }
        assertEquals(1, seen.size)
        var threw = false
        try {
            readSseEvents(
                Buffer().writeUtf8(atCap + "y\n\n"),
            ) { true }
        } catch (e: java.io.IOException) {
            threw = true
        }
        assertTrue(threw)
    }
}
