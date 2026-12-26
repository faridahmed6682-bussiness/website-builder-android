package com.farid.websitebuilder.features

/**
 * Notes core logic: add / update / delete / search / pin, Markdown
 * export, and a self-contained JSON serialization for backup.
 *
 * Pure Kotlin stdlib, no Android APIs, and deliberately no org.json
 * (its JVM unit-test stubs throw). The encoder/decoder below are a
 * small hand-written JSON writer + recursive-descent parser, so the
 * round-trip is fully testable on the JVM and preserves Bengali text,
 * quotes, backslashes and newlines exactly.
 *
 * Persistence (file/SharedPreferences) is the caller's job: store
 * [NotesStore.serialize] output, restore with [NotesStore.deserialize]
 * (or [NotesStore.deserializeStrict] before mutating/re-encoding).
 * Encryption of the backup file is layered on top by the backup code;
 * this file only produces/consumes the plain JSON text.
 */

/** One note. Timestamps are epoch millis, supplied by the caller. */
data class Note(
    val id: String,
    val title: String,
    val body: String,
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

class NotesStore(initial: List<Note> = emptyList()) {

    private val notes = LinkedHashMap<String, Note>()

    init {
        for (note in initial) {
            val clean = normalize(note) ?: continue
            if (notes.size >= MAX_NOTES) break
            // First note with a given id wins, matching add().
            if (!notes.containsKey(clean.id)) notes[clean.id] = clean
        }
    }

    val size: Int get() = notes.size

    fun get(id: String): Note? = notes[id.trim()]

    /** All notes: pinned first, then most recently updated first. */
    fun all(): List<Note> = notes.values.sortedWith(NOTE_ORDER)

    /**
     * Add [note] (normalised first). Returns false when the id is blank
     * or over [MAX_ID_CHARS] characters, already exists, or the store
     * is at [MAX_NOTES].
     */
    fun add(note: Note): Boolean {
        val clean = normalize(note) ?: return false
        if (notes.containsKey(clean.id)) return false
        if (notes.size >= MAX_NOTES) return false
        notes[clean.id] = clean
        return true
    }

    /** Convenience creator; returns the stored note or null if rejected. */
    fun create(
        id: String,
        title: String,
        body: String,
        tags: List<String> = emptyList(),
        pinned: Boolean = false,
        now: Long,
    ): Note? {
        val note = Note(
            id = id,
            title = title,
            body = body,
            tags = tags,
            pinned = pinned,
            createdAt = now,
            updatedAt = now,
        )
        return if (add(note)) get(id) else null
    }

    /**
     * Update fields of an existing note; null arguments keep the old
     * value. [now] becomes the new updatedAt. Returns the updated note,
     * or null when no note has [id].
     */
    fun update(
        id: String,
        title: String? = null,
        body: String? = null,
        tags: List<String>? = null,
        pinned: Boolean? = null,
        now: Long,
    ): Note? {
        val existing = notes[id.trim()] ?: return null
        val updated = normalize(
            existing.copy(
                title = title ?: existing.title,
                body = body ?: existing.body,
                tags = tags ?: existing.tags,
                pinned = pinned ?: existing.pinned,
                updatedAt = now,
            ),
        ) ?: return null
        notes[updated.id] = updated
        return updated
    }

    /** Flip the pinned flag; returns the updated note or null. */
    fun togglePin(id: String, now: Long): Note? {
        val existing = notes[id.trim()] ?: return null
        return update(id = existing.id, pinned = !existing.pinned, now = now)
    }

    fun delete(id: String): Boolean = notes.remove(id.trim()) != null

    /**
     * Search by free text (title, body and tags, case-insensitive) and/or
     * an exact [tag] (a leading '#' and case are ignored). Blank query
     * and blank tag return everything. Results keep [all] ordering.
     */
    fun search(query: String = "", tag: String? = null): List<Note> {
        val q = query.trim().lowercase()
        val wantedTag = tag?.let { normalizeTag(it).lowercase() }
            ?.takeIf { it.isNotEmpty() }
        return all().filter { note ->
            val tagOk = wantedTag == null ||
                note.tags.any { normalizeTag(it).lowercase() == wantedTag }
            val textOk = q.isEmpty() ||
                note.title.lowercase().contains(q) ||
                note.body.lowercase().contains(q) ||
                note.tags.any { it.lowercase().contains(q) }
            tagOk && textOk
        }
    }

    /** Every distinct tag in use, sorted alphabetically (case-insensitive). */
    fun allTags(): List<String> =
        notes.values.flatMap { it.tags }
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }

    /**
     * Markdown export of [export] (default: all notes in display order),
     * suitable for sharing or saving as a .md file.
     */
    fun exportMarkdown(export: List<Note> = all()): String {
        val sb = StringBuilder()
        sb.append("# আমার নোট\n")
        if (export.isEmpty()) {
            sb.append("\n(কোনো নোট নেই)\n")
            return sb.toString()
        }
        for (note in export) {
            sb.append("\n## ")
            sb.append(note.title.ifBlank { "(শিরোনাম নেই)" })
            if (note.pinned) sb.append(" (পিন করা)")
            sb.append("\n")
            if (note.tags.isNotEmpty()) {
                sb.append("\nট্যাগ: ")
                sb.append(note.tags.joinToString(", ") { "#$it" })
                sb.append("\n")
            }
            if (note.body.isNotBlank()) {
                sb.append("\n")
                sb.append(note.body.trim())
                sb.append("\n")
            }
        }
        return sb.toString()
    }

    /** Serialize all notes (display order) to a JSON array string. */
    fun serialize(): String = NoteJson.encodeNotes(all())

    companion object {
        const val MAX_NOTES = 500
        const val MAX_TITLE_CHARS = 200
        const val MAX_BODY_CHARS = 20_000
        const val MAX_TAGS_PER_NOTE = 10
        const val MAX_TAG_CHARS = 40
        const val MAX_ID_CHARS = 128

        /** Largest serialized text [deserialize] will parse, in characters. */
        const val MAX_SERIALIZED_CHARS = 16_000_000

        /** Pinned first, then updatedAt desc, createdAt desc, id asc. */
        val NOTE_ORDER: Comparator<Note> =
            compareByDescending<Note> { it.pinned }
                .thenByDescending { it.updatedAt }
                .thenByDescending { it.createdAt }
                .thenBy { it.id }

        /**
         * Restore a store from [serialize] output. Returns null when the
         * text is not a well-formed notes JSON array (corrupt backup),
         * so the caller can keep the existing notes untouched.
         */
        fun deserialize(text: String): NotesStore? {
            if (text.length > MAX_SERIALIZED_CHARS) return null
            val parsed = NoteJson.decodeNotes(text) ?: return null
            return NotesStore(parsed)
        }

        /**
         * Strict restore for mutations (mirrors decodeSpacesStrict):
         * null when [text] holds any row the lenient [deserialize]
         * would drop, truncate or merge — blank/over-long id,
         * duplicate ids, more than [MAX_NOTES] rows, a title/body/
         * tag that [normalize] would trim, cap, clean or dedupe,
         * or a field of the wrong JSON type (which lenient decode
         * silently defaults). Re-encoding such a store would
         * permanently lose those rows/fields, so the caller must
         * refuse to overwrite the stored value instead. Anything
         * [serialize] produced round-trips unchanged.
         */
        fun deserializeStrict(text: String): NotesStore? {
            if (text.length > MAX_SERIALIZED_CHARS) return null
            val parsed = NoteJson.decodeNotesStrict(text) ?: return null
            if (parsed.size > MAX_NOTES) return null
            val seenIds = HashSet<String>()
            for (note in parsed) {
                if (!seenIds.add(note.id)) return null
                // normalize() is the exact lossy step lenient decode
                // applies (id/title trim, title/body/tag caps, tag
                // cleaning + case-insensitive dedupe + per-note tag
                // cap, blank/over-long id rejection): any change it
                // would make means strict decode must refuse.
                if (normalize(note) != note) return null
            }
            return NotesStore(parsed)
        }

        /**
         * Trim/cap fields and clean tags; null when the id is unusable
         * (blank, or longer than [MAX_ID_CHARS] — an over-long id is
         * rejected outright, never silently truncated, so two distinct
         * ids sharing a 128-char prefix cannot collide into one note).
         */
        fun normalize(note: Note): Note? {
            val id = note.id.trim()
            if (id.isEmpty() || id.length > MAX_ID_CHARS) return null
            val tags = ArrayList<String>()
            val seenTags = HashSet<String>()
            for (raw in note.tags) {
                val tag = normalizeTag(raw)
                if (tag.isEmpty()) continue
                if (!seenTags.add(tag.lowercase())) continue
                tags.add(tag)
                if (tags.size >= MAX_TAGS_PER_NOTE) break
            }
            return note.copy(
                id = id,
                title = note.title.trim().take(MAX_TITLE_CHARS),
                body = note.body.take(MAX_BODY_CHARS),
                tags = tags,
            )
        }

        /** Trim, drop a leading '#', collapse inner whitespace, cap length. */
        fun normalizeTag(raw: String): String =
            raw.trim().removePrefix("#").trim()
                .replace(Regex("\\s+"), " ")
                .take(MAX_TAG_CHARS)
    }
}

/**
 * Minimal pure JSON writer/parser for the notes backup format.
 * Only the shapes [encodeNotes] produces need to round-trip, but the
 * parser accepts general JSON values so a hand-edited backup still loads.
 */
internal object NoteJson {

    /** Maximum JSON nesting depth the parser accepts. */
    const val MAX_DEPTH = 32

    fun encodeNotes(notes: List<Note>): String {
        val sb = StringBuilder()
        sb.append('[')
        notes.forEachIndexed { index, note ->
            if (index > 0) sb.append(',')
            sb.append('{')
            appendField(sb, "id", note.id); sb.append(',')
            appendField(sb, "title", note.title); sb.append(',')
            appendField(sb, "body", note.body); sb.append(',')
            sb.append("\"tags\":[")
            note.tags.forEachIndexed { tagIndex, tag ->
                if (tagIndex > 0) sb.append(',')
                appendString(sb, tag)
            }
            sb.append("],")
            sb.append("\"pinned\":").append(if (note.pinned) "true" else "false").append(',')
            sb.append("\"createdAt\":").append(note.createdAt).append(',')
            sb.append("\"updatedAt\":").append(note.updatedAt)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun appendField(sb: StringBuilder, name: String, value: String) {
        appendString(sb, name)
        sb.append(':')
        appendString(sb, value)
    }

    /** JSON string escaping; non-ASCII (e.g. Bengali) is kept as-is. */
    private fun appendString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        sb.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }

    /** Parse the JSON document; null on any malformed input. */
    private fun parseRoot(text: String): Any? {
        if (text.length > NotesStore.MAX_SERIALIZED_CHARS) return null
        return try {
            Parser(text).parseDocument()
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: StackOverflowError) {
            // Belt and braces behind the parser's depth cap: deeply
            // nested input is malformed input, never a crash.
            null
        }
    }

    /** Parse a notes JSON array; null on any malformed input. */
    fun decodeNotes(text: String): List<Note>? {
        val array = parseRoot(text) as? List<*> ?: return null
        val notes = ArrayList<Note>(array.size)
        for (item in array) {
            val obj = item as? Map<*, *> ?: return null
            val id = obj["id"] as? String ?: return null
            val tagsRaw = obj["tags"] as? List<*> ?: emptyList<Any?>()
            val tags = tagsRaw.map { it as? String ?: return null }
            notes.add(
                Note(
                    id = id,
                    title = obj["title"] as? String ?: "",
                    body = obj["body"] as? String ?: "",
                    tags = tags,
                    pinned = obj["pinned"] as? Boolean ?: false,
                    createdAt = (obj["createdAt"] as? Number)?.toLong() ?: 0L,
                    updatedAt = (obj["updatedAt"] as? Number)?.toLong() ?: 0L,
                ),
            )
        }
        return notes
    }

    /**
     * Strict twin of [decodeNotes]: a present field of the wrong
     * JSON type is null here, never silently defaulted (a numeric
     * title, a string `pinned`, a fractional timestamp the lenient
     * decode would truncate via toLong, `tags` that is not an
     * array of strings, ...). Absent optional fields keep their
     * lenient defaults — nothing is lost by re-encoding those.
     * Row-level loss (caps, duplicates, count) is checked by
     * [NotesStore.deserializeStrict] on top of this.
     */
    fun decodeNotesStrict(text: String): List<Note>? {
        val array = parseRoot(text) as? List<*> ?: return null
        val notes = ArrayList<Note>(array.size)
        for (item in array) {
            val obj = item as? Map<*, *> ?: return null
            val id = obj["id"] as? String ?: return null
            val title = if ("title" in obj) {
                obj["title"] as? String ?: return null
            } else {
                ""
            }
            val body = if ("body" in obj) {
                obj["body"] as? String ?: return null
            } else {
                ""
            }
            val tags = if ("tags" in obj) {
                val tagsRaw = obj["tags"] as? List<*> ?: return null
                tagsRaw.map { it as? String ?: return null }
            } else {
                emptyList()
            }
            val pinned = if ("pinned" in obj) {
                obj["pinned"] as? Boolean ?: return null
            } else {
                false
            }
            // Timestamps must be integral: the parser yields Long
            // for integer literals and Double for anything with a
            // fraction/exponent, so a Double here would be silently
            // truncated by the lenient toLong().
            val createdAt = if ("createdAt" in obj) {
                obj["createdAt"] as? Long ?: return null
            } else {
                0L
            }
            val updatedAt = if ("updatedAt" in obj) {
                obj["updatedAt"] as? Long ?: return null
            } else {
                0L
            }
            notes.add(
                Note(
                    id = id,
                    title = title,
                    body = body,
                    tags = tags,
                    pinned = pinned,
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                ),
            )
        }
        return notes
    }

    /** Recursive-descent JSON parser producing Map/List/String/Long/Double/Boolean/null. */
    private class Parser(private val text: String) {
        private var pos = 0

        fun parseDocument(): Any? {
            val value = parseValue(depth = 0)
            skipWhitespace()
            if (pos != text.length) fail()
            return value
        }

        private fun fail(): Nothing =
            throw IllegalArgumentException("Invalid JSON at $pos")

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        private fun peek(): Char {
            skipWhitespace()
            if (pos >= text.length) fail()
            return text[pos]
        }

        private fun parseValue(depth: Int): Any? {
            // Depth cap: notes JSON nests ~3 deep; anything far beyond
            // that is hostile/corrupt and must not recurse unboundedly.
            if (depth > MAX_DEPTH) fail()
            return when (peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) fail()
            pos += word.length
            return value
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                if (peek() != '"') fail()
                val key = parseString()
                if (peek() != ':') fail()
                pos++
                map[key] = parseValue(depth + 1)
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail()
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth + 1))
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail()
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) fail()
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) fail()
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail()
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: fail()
                                // Appending each UTF-16 unit keeps surrogate
                                // pairs intact when both halves are present.
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> fail()
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            var sawDigit = false
            var isDouble = false
            while (pos < text.length) {
                val c = text[pos]
                when {
                    c.isDigit() -> {
                        sawDigit = true
                        pos++
                    }
                    c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-' -> {
                        isDouble = true
                        pos++
                    }
                    else -> break
                }
            }
            if (!sawDigit) fail()
            val raw = text.substring(start, pos)
            return if (isDouble) {
                raw.toDoubleOrNull() ?: fail()
            } else {
                raw.toLongOrNull() ?: fail()
            }
        }
    }
}
