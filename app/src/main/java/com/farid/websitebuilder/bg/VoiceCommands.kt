package com.farid.websitebuilder.bg

import java.text.BreakIterator
import java.util.Locale

/**
 * S13 — Voice command classification + spoken-text shaping (pure Kotlin).
 *
 * No Android imports on purpose: this file (and [VoiceToolBridge]) is unit
 * testable on the JVM, and the foreground service (slice S7,
 * `bg/LiveCallService.kt`) owns everything Android — microphone, speech
 * recognition, TTS engine and the call notification. The bridge only ever
 * sees final transcript strings and hands back text to speak / show.
 *
 * Language rule (pass-2 H7): the language is detected from the text that
 * will actually be SPOKEN, by letter majority — Bengali script letters vs
 * Latin letters. A Bengali reply to a romanized-Bengali request
 * ("website banao") is therefore spoken by the Bengali voice, and an
 * English reply that merely mentions one Bengali word stays English.
 * Mixed speech with a meaningful Bengali share ("website বানাও") stays
 * Bengali, which matches how the owner actually speaks.
 */

enum class VoiceLanguage { BENGALI, ENGLISH }

/** What a final transcript means to the call, before any agent turn runs. */
enum class VoiceIntent {
    /** Ordinary request — route through the chat agent (same tools). */
    AGENT_TURN,

    /** থামো / stop — interrupt speech and cancel the running turn + queue. */
    STOP,

    /** আবার বলো / repeat — re-speak the last summary, no agent turn. */
    REPEAT,

    /** কী হচ্ছে / status — speak what the agent is doing right now. */
    STATUS,

    /** সাহায্য / help — speak the short list of voice commands. */
    HELP,

    /** কল শেষ করো / end call — ask the service to hang up. */
    END_CALL,
}

object VoiceCommands {

    // Command phrases, already normalized (see [normalize]): lower-case,
    // punctuation stripped, whitespace collapsed. Bengali variants include
    // the forms speech recognizers commonly produce (থামো/থাম/থামুন/থামাও,
    // বন্ধ করো, বাতিল, ক্যানসেল) plus romanized Bengali, because on-device
    // recognizers sometimes return "thamo" for থামো. Colloquial forms the
    // owner actually says (বন্ধ কর, কলটা শেষ করো, আবার বল, কতদূর হলো,
    // শুনতে পেলাম না) are included too (pass-2 M7): "বন্ধ কর" during a
    // build must stop it, not queue a new agent turn.
    private val STOP_PHRASES = setOf(
        "থামো", "থাম", "থামুন", "থামাও", "থামো তো", "একটু থামো",
        "থামিয়ে দাও", "কাজ থামাও", "কাজটা থামাও",
        "বন্ধ করো", "বন্ধ করুন", "বন্ধ কর", "বন্ধ করে দাও", "বন্ধ",
        "কাজ বন্ধ করো", "কাজ বন্ধ কর",
        "বাতিল করো", "বাতিল করুন", "বাতিল কর", "বাতিল", "ক্যানসেল", "ক্যান্সেল",
        "চুপ করো", "চুপ", "আর বলো না", "থাক", "থাক আর লাগবে না",
        "stop", "stop it", "cancel", "cancel it", "wait", "hold on",
        "pause", "quiet", "be quiet", "enough", "thamo", "bondho koro",
        "bondho kor", "batil koro",
    )

    private val REPEAT_PHRASES = setOf(
        "আবার বলো", "আবার বলুন", "আবার বল", "আবার শোনাও", "কী বললে", "কি বললে",
        "শুনতে পাইনি", "শুনতে পেলাম না", "শুনতে পাই নাই", "আবার", "repeat",
        "say it again", "say again", "what did you say", "pardon",
    )

    private val STATUS_PHRASES = setOf(
        "কী হচ্ছে", "কি হচ্ছে", "কতদূর", "কতদূর হলো", "কাজ কতদূর",
        "কাজ কতদূর হলো", "কী করছো", "কি করছো", "হয়েছে", "হয়েছে কি",
        "হয়েছে নাকি", "status", "what is happening",
        "what are you doing", "how far", "are you done", "is it done",
    )

    private val HELP_PHRASES = setOf(
        "সাহায্য", "সাহায্য করো", "কী বলতে পারি", "কি বলতে পারি",
        "help", "what can i say", "what can you do",
    )

    private val END_CALL_PHRASES = setOf(
        "কল শেষ করো", "কল শেষ করুন", "কলটা শেষ করো", "কল শেষ",
        "কল কেটে দাও", "কলটা কেটে দাও", "ফোন রাখো", "রাখছি",
        "বিদায়", "আল্লাহ হাফেজ", "end call", "hang up", "bye",
        "goodbye", "disconnect",
    )

    /**
     * Single ambiguous words that are plausible ANSWERS to a pending
     * agent question ("বন্ধ", "আবার", "হয়েছে", "বিদায়", "wait", "bye"…).
     * When a question is pending these are answers, not commands
     * (pass-2 M7); only explicit stop/end/repeat/status phrases act.
     */
    private val WEAK_PHRASES = setOf(
        "বন্ধ", "থাক", "চুপ", "বাতিল", "আবার", "হয়েছে", "হয়েছে কি",
        "হয়েছে নাকি", "কতদূর", "বিদায়", "রাখছি", "সাহায্য", "কল শেষ",
        "wait", "enough", "pause", "quiet", "bye", "pardon", "help",
        "status",
    )

    /**
     * A command only counts as a command when it is (almost) the whole
     * utterance. "থামো" cancels, but "স্টপ সাইনসহ ওয়েবসাইট বানাও" and
     * "cancel button যোগ করো" are build requests and must reach the agent.
     * Short fillers around a command ("আচ্ছা থামো", "please stop") are
     * tolerated via [FILLERS] stripping before the exact-phrase lookup.
     */
    private val FILLERS = setOf(
        "আচ্ছা", "ঠিক আছে", "এই", "শোনো", "শুনুন", "please", "ok",
        "okay", "hey", "now", "এখন", "তো",
    )

    // Hoisted (pass-2 L5): normalize/classify run on every partial, so no
    // Regex compilation per call.
    private val PUNCT_REGEX =
        Regex("[\\p{Punct}।,;:!?\"'()\\[\\]{}<>|/\\\\@#\$%^&*_+=~`]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val CODE_FENCE_REGEX = Regex("```[\\s\\S]*?```")
    private val INLINE_CODE_REGEX = Regex("`([^`]*)`")
    private val LINK_REGEX = Regex("\\[([^\\]]*)]\\([^)]*\\)")
    private val URL_REGEX = Regex("https?://\\S+")
    private val HEADING_REGEX = Regex("(?m)^\\s{0,3}#{1,6}\\s*")
    private val MARKDOWN_REGEX = Regex("[*_>#|`]")

    /** Lower-case, strip punctuation, collapse whitespace. Keeps Bengali. */
    fun normalize(transcript: String): String =
        transcript.lowercase()
            .replace(PUNCT_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    /**
     * Language of [text] itself, by letter share: Bengali when Bengali
     * letters are at least a third of the Latin count (mixed speech),
     * English when Latin clearly dominates. No letters at all (digits,
     * punctuation) defaults to Bengali — the owner's language.
     */
    fun detectLanguage(text: String): VoiceLanguage {
        var bengali = 0
        var latin = 0
        for (c in text) {
            when {
                c in '\u0980'..'\u09FF' -> if (c.isLetter()) bengali++
                c in 'a'..'z' || c in 'A'..'Z' -> latin++
            }
        }
        return when {
            bengali == 0 && latin == 0 -> VoiceLanguage.BENGALI
            bengali == 0 -> VoiceLanguage.ENGLISH
            latin == 0 -> VoiceLanguage.BENGALI
            bengali * 3 >= latin -> VoiceLanguage.BENGALI
            else -> VoiceLanguage.ENGLISH
        }
    }

    /**
     * Classify a FINAL transcript. [isSpeaking]/[isRunning] do not change
     * the classification today — a stop word means stop in both cases —
     * they are accepted so callers do not need a signature change.
     * [questionPending] (the agent asked something and awaits the answer)
     * demotes ambiguous one-word phrases to answers (see [WEAK_PHRASES]).
     */
    fun classify(
        transcript: String,
        @Suppress("UNUSED_PARAMETER") isSpeaking: Boolean = false,
        @Suppress("UNUSED_PARAMETER") isRunning: Boolean = false,
        questionPending: Boolean = false,
    ): VoiceIntent {
        val core = collapseRepeats(stripFillers(normalize(transcript)))
        if (core.isEmpty()) return VoiceIntent.AGENT_TURN
        if (questionPending && core in WEAK_PHRASES) {
            return VoiceIntent.AGENT_TURN
        }
        return when (core) {
            in STOP_PHRASES -> VoiceIntent.STOP
            in REPEAT_PHRASES -> VoiceIntent.REPEAT
            in STATUS_PHRASES -> VoiceIntent.STATUS
            in HELP_PHRASES -> VoiceIntent.HELP
            in END_CALL_PHRASES -> VoiceIntent.END_CALL
            else -> VoiceIntent.AGENT_TURN
        }
    }

    /**
     * Barge-in check for PARTIAL transcripts while TTS is speaking: the
     * user should not have to wait for a final result to cut the voice
     * off. True only when the partial is exactly a stop phrase (after
     * filler stripping), so starting a new sentence over the TTS does not
     * kill speech on its first word unless that word is a stop word.
     */
    fun isBargeIn(
        partialTranscript: String,
        questionPending: Boolean = false,
    ): Boolean {
        val core = collapseRepeats(stripFillers(normalize(partialTranscript)))
        // Pass-4 M2: weak answer words (বন্ধ/থাক/wait…) must not cut the
        // question+options speech at the partial, exactly as classify()
        // demotes them for finals. Strong stops (থামো/stop/বন্ধ করো)
        // still barge in.
        if (questionPending && core in WEAK_PHRASES) return false
        return core in STOP_PHRASES
    }

    private fun stripFillers(normalized: String): String {
        if (normalized.isEmpty()) return normalized
        val words = normalized.split(' ').toMutableList()
        // Interleave multi-word ("ঠিক আছে", pass-4 L11) and single-word
        // fillers until stable (pass-5 L8): "please ঠিক আছে থামো" used
        // to miss because the two-word check ran before "please" went.
        var changed = true
        while (changed && words.size > 1) {
            changed = false
            if (words.size > 2 &&
                "${words[0]} ${words[1]}" in FILLERS
            ) {
                words.removeAt(0); words.removeAt(0); changed = true
            } else if (words.first() in FILLERS) {
                words.removeAt(0); changed = true
            }
            if (words.size > 2 &&
                "${words[words.lastIndex - 1]} ${words.last()}" in FILLERS
            ) {
                words.removeAt(words.lastIndex)
                words.removeAt(words.lastIndex)
                changed = true
            } else if (words.size > 1 && words.last() in FILLERS) {
                words.removeAt(words.lastIndex); changed = true
            }
        }
        return words.joinToString(" ")
    }

    /**
     * "থামো থামো" / "আবার বলো আবার বলো" are one command said twice
     * (pass-2 M7): collapse consecutive duplicate words, then a whole
     * repeated phrase, before the exact-phrase lookup.
     */
    private fun collapseRepeats(normalized: String): String {
        if (normalized.isEmpty()) return normalized
        var words = normalized.split(' ')
            .fold(mutableListOf<String>()) { acc, word ->
                if (acc.lastOrNull() != word) acc.add(word)
                acc
            }
        // Any exact repetition count (pass-4 L11: triple repeats missed
        // the old half-only check): smallest period that tiles the list.
        for (period in 1..words.size / 2) {
            if (words.size % period != 0) continue
            val unit = words.subList(0, period)
            val tiles = (period until words.size step period).all { start ->
                words.subList(start, start + period) == unit
            }
            if (tiles) {
                words = unit.toMutableList()
                break
            }
        }
        return words.joinToString(" ")
    }

    // ------------------------------------------------------------------
    // Spoken summaries
    // ------------------------------------------------------------------

    /**
     * Shorten an agent reply into something worth hearing. The full reply
     * still goes to the chat UI (the bridge mirrors it via its listener);
     * only the spoken form is trimmed: code fences and URLs are dropped,
     * inline code and link labels keep their TEXT (pass-2 H6 — deleting
     * "`MainActivity.kt` ঠিক করেছি" removed the subject), markdown is
     * stripped, and a long reply is spoken as head + tail sentences with
     * a spoken "বিস্তারিত চ্যাটে আছে" marker, so the result at the end is
     * heard instead of only the preamble. If the agent already supplied a
     * spoken summary, prefer that and pass it here only for the same
     * cleanup.
     */
    fun spokenSummary(reply: String, language: VoiceLanguage, maxChars: Int = 320): String {
        var text = reply.replace(CODE_FENCE_REGEX, " ")
        // Unclosed fence (truncated reply): everything after it is code.
        // Drop it unless that would leave nothing to say at all.
        val fenceAt = text.indexOf("```")
        if (fenceAt >= 0) {
            val before = text.substring(0, fenceAt)
            text = if (before.isNotBlank()) before else text.replace("```", " ")
        }
        text = text
            .replace(INLINE_CODE_REGEX, "$1")
            .replace(LINK_REGEX, "$1")
            .replace(URL_REGEX, " ")
            .replace(HEADING_REGEX, "")
            .replace(MARKDOWN_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (text.isEmpty()) {
            return if (language == VoiceLanguage.BENGALI) "কাজ শেষ হয়েছে।"
            else "Done."
        }
        if (text.length <= maxChars) return text

        val marker =
            if (language == VoiceLanguage.BENGALI) " বিস্তারিত চ্যাটে আছে।"
            else " More in chat."
        val budget = (maxChars - marker.length).coerceAtLeast(40)
        val sentences = splitSentences(text)
        val body = when {
            sentences.size >= 2 -> headAndTail(sentences, budget)
            else -> cutAtWord(text, budget) + "…"
        }
        return (body.trim() + marker).trim()
    }

    /**
     * First sentence(s) (context) + last sentence(s) (the result),
     * joined with an ellipsis, within [budget] chars. The tail gets the
     * larger share: the end of a reply is where the outcome lives.
     */
    private fun headAndTail(sentences: List<String>, budget: Int): String {
        val headBudget = budget * 2 / 5
        val head = mutableListOf<String>()
        var headLen = 0
        for (sentence in sentences) {
            val extra = sentence.length + if (head.isEmpty()) 0 else 1
            if (head.isNotEmpty() && headLen + extra > headBudget) break
            // Pass-4 L5: a first sentence between headBudget and budget
            // used to be taken whole and crowd out the result tail.
            if (head.isEmpty() && sentence.length > headBudget) break
            head.add(sentence)
            headLen += extra
        }
        if (head.isEmpty()) {
            // Even the first sentence overflows: speak its start, then
            // the very end of the reply if any room remains.
            val first = cutAtWord(sentences.first(), headBudget) + "…"
            val tailRoom = budget - first.length - 3
            if (tailRoom < 30) return cutAtWord(sentences.first(), budget) + "…"
            return first + " " + tailCut(sentences.last(), tailRoom)
        }
        val tailBudget = budget - headLen - 3 // " … " joiner
        if (tailBudget < 20 || head.size >= sentences.size) {
            return cutAtWord(sentences.joinToString(" "), budget) + "…"
        }
        val tail = mutableListOf<String>()
        var tailLen = 0
        for (index in sentences.lastIndex downTo head.size) {
            val sentence = sentences[index]
            val extra = sentence.length + if (tail.isEmpty()) 0 else 1
            if (tail.isNotEmpty() && tailLen + extra > tailBudget) break
            if (tail.isEmpty() && sentence.length > tailBudget) {
                tail.add(tailCut(sentence, tailBudget))
                tailLen = tailBudget
                break
            }
            tail.add(0, sentence)
            tailLen += extra
        }
        if (tail.isEmpty()) return head.joinToString(" ") + "…"
        return head.joinToString(" ") + " … " + tail.joinToString(" ")
    }

    /** Last [budget] chars of [text], cut at a word/grapheme boundary. */
    private fun tailCut(text: String, budget: Int): String {
        if (text.length <= budget) return text
        if (budget <= 1) return "…".take(budget.coerceAtLeast(0))
        // Pass-5 L8: the leading "…" counts against the budget; taking
        // a full-budget window first returned budget+1 chars.
        val window = text.substring(text.length - (budget - 1))
        val space = window.indexOf(' ')
        val cut = if (space in 1 until budget / 2) {
            window.substring(space + 1)
        } else {
            graphemeSafeStart(window)
        }
        return "…" + cut.trim()
    }

    /** First [budget] chars of [text], cut at a word/grapheme boundary. */
    private fun cutAtWord(text: String, budget: Int): String {
        if (text.length <= budget) return text
        val window = text.substring(0, budget)
        val space = window.lastIndexOf(' ')
        return if (space >= budget / 3) {
            window.substring(0, space).trim()
        } else {
            graphemeSafeEnd(window)
        }
    }

    /** Trim a trailing partial grapheme/surrogate (pass-2 L5). */
    private fun graphemeSafeEnd(text: String): String {
        if (text.isEmpty()) return text
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var end = iterator.preceding(text.length)
        if (end <= 0) end = text.length
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end).trim()
    }

    /** Trim a leading partial grapheme/surrogate (pass-2 L5). */
    private fun graphemeSafeStart(text: String): String {
        if (text.isEmpty()) return text
        var start = 0
        if (text[0].isLowSurrogate()) start = 1
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val boundary = iterator.following(start)
        if (boundary > start && boundary < text.length) start = boundary
        return text.substring(start).trim()
    }

    /** Sentence pieces, delimiter kept. A '.' only ends a sentence when
     *  followed by whitespace/end, so decimals like 3.5 stay intact. */
    internal fun splitSentences(text: String): List<String> {
        val sentences = mutableListOf<String>()
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            val boundary = c == '\n' ||
                ((c == '.' || c == '!' || c == '?' || c == '।') &&
                    (i == text.lastIndex || text[i + 1].isWhitespace()))
            if (boundary) {
                text.substring(start, i + 1).trim()
                    .takeIf { it.isNotEmpty() }?.let { sentences.add(it) }
                start = i + 1
            }
        }
        if (start < text.length) {
            text.substring(start).trim()
                .takeIf { it.isNotEmpty() }?.let { sentences.add(it) }
        }
        return sentences
    }

    /**
     * Split [text] into chunks of at most [maxChars] (under the 4000-char
     * TTS input limit), preferring sentence boundaries. A single sentence
     * longer than the limit is split at the last whitespace before the
     * limit, or grapheme-safely hard-cut if there is none. Chunks are
     * trimmed and never empty. Pure Kotlin so it is unit-testable
     * (pass-2 L6); LiveCall delegates here.
     */
    fun chunkForSpeech(text: String, maxChars: Int = 3_900): List<String> {
        val trimmed = text.trim()
        // Pass-4 L11: blank input is no chunks, not one empty chunk
        // (an empty utterance id would hang the speech waiter).
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= maxChars) return listOf(trimmed)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        fun flushCurrent() {
            if (current.isNotEmpty()) {
                chunks.add(current.toString())
                current.setLength(0)
            }
        }
        for (sentence in splitSentences(trimmed)) {
            if (sentence.length > maxChars) {
                flushCurrent()
                var rest = sentence
                while (rest.length > maxChars) {
                    val space = rest.lastIndexOf(' ', maxChars)
                    val cut = when {
                        // Word boundary, unless it would leave a tiny
                        // piece (e.g. one short word then a huge URL).
                        space >= maxChars / 2 -> space
                        else -> graphemeSafeEnd(rest.substring(0, maxChars)).length
                            .coerceAtLeast(1)
                    }
                    chunks.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trimStart()
                }
                current.append(rest)
            } else if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= maxChars) {
                current.append(' ').append(sentence)
            } else {
                flushCurrent()
                current.append(sentence)
            }
        }
        flushCurrent()
        return chunks.ifEmpty { listOf(graphemeSafeEnd(trimmed.take(maxChars))) }
    }

    /**
     * Spoken form of a pending question's options (pass-3 M1): the
     * options used to be dropped entirely on the voice path, so the
     * user heard the question but never the choices. Numbered, each
     * option kept whole (pass-4 M7); null when there is nothing
     * speakable. [language] should follow the question text.
     */
    fun pendingOptionsLine(
        options: List<String>,
        language: VoiceLanguage,
    ): String? {
        val clean = options.map { it.trim() }.filter { it.isNotEmpty() }
            .take(4)
        if (clean.isEmpty()) return null
        val digits = if (language == VoiceLanguage.BENGALI) {
            listOf("১", "২", "৩", "৪")
        } else {
            listOf("1", "2", "3", "4")
        }
        // Pass-4 M7: upstream allows 4x80-char options; the old
        // 60-per-option + 200-whole-line caps silently cut the 4th
        // option mid-text. Keep every option whole up to the upstream
        // 80 and let the line exceed the old cap — TTS chunking
        // already handles length, and a heard choice beats a short line.
        val parts = clean.mapIndexed { index, option ->
            val capped = if (option.length > 80) {
                cutAtWord(option, 80) + "…"
            } else {
                option
            }
            "${digits[index]}. $capped"
        }
        return if (language == VoiceLanguage.BENGALI) {
            "বিকল্পগুলো হলো: " + parts.joinToString(", ") + "।"
        } else {
            "The options are: " + parts.joinToString(", ") + "."
        }
    }

    // ------------------------------------------------------------------
    // Focus / echo decisions (pure, pass-4 H1/M3)
    // ------------------------------------------------------------------

    /**
     * Pass-4 H1: AUDIOFOCUS_GAIN after a mere duck (nav prompt) must
     * only unduck — re-speaking the current summary from the start was
     * the regression. Re-speak only speech that a real suspension (or
     * noisy-route hold) actually cut/held, and never into a mute or a
     * still-held route; the held speech stays for unmute instead.
     */
    fun shouldRespeakHeldSpeech(
        wasFocusSuspended: Boolean,
        speechInterrupted: Boolean,
        muted: Boolean,
        routeHeld: Boolean,
    ): Boolean =
        wasFocusSuspended && speechInterrupted && !muted && !routeHeld

    /** What the service should do when audio focus is lost. */
    enum class FocusLossAction { IGNORE_SELF, SUSPEND, DUCK }

    /**
     * Focus-loss decision. The out-of-process SpeechRecognizer/TTS
     * engines request audio focus themselves, so starting our own
     * recognizer/TTS can look exactly like another app stealing focus.
     * Treating that as a GSM call suspended/cancelled the recognizer,
     * stole focus back, and restarted it — a repeated
     * "paused for another call" loop. A real telephony call always
     * suspends (even inside the self-audio window); a duckable loss
     * only ducks; a loss while our own STT/TTS is active, or within
     * 2.5 s of it starting, is our own engine and is ignored. Three
     * rapid loss cycles trip the circuit breaker the same way, so a
     * focus fight can never churn the recognizer/TTS indefinitely.
     */
    fun focusLossAction(
        canDuck: Boolean,
        selfAudioActive: Boolean,
        msSinceSelfAudioStart: Long,
        telephonyActive: Boolean,
        rapidLossCycles: Int,
    ): FocusLossAction = when {
        telephonyActive -> FocusLossAction.SUSPEND
        canDuck -> FocusLossAction.DUCK
        selfAudioActive || msSinceSelfAudioStart in 0L..2_500L ->
            FocusLossAction.IGNORE_SELF
        rapidLossCycles >= 3 -> FocusLossAction.IGNORE_SELF
        else -> FocusLossAction.SUSPEND
    }

    /**
     * Capped backoff before automatically re-requesting audio focus
     * after a suspension; null from attempt 4 on means no more
     * automatic retries (a tap / delayed GAIN can still resume), so
     * focus recovery cannot spin against another app either.
     */
    fun focusRetryDelayMs(attempt: Int): Long? = when (attempt) {
        0 -> 4_000L
        1 -> 15_000L
        2 -> 30_000L
        3 -> 60_000L
        else -> null
    }

    /** True when [heard] mostly overlaps the summary being spoken. */
    fun isLikelyEcho(heard: String, spoken: String?): Boolean {
        if (spoken == null) return false
        val heardWords = normalize(heard)
            .split(' ').filter { it.length > 1 }.toSet()
        if (heardWords.isEmpty()) return true
        val spokenWords = normalize(spoken)
            .split(' ').filter { it.length > 1 }.toSet()
        val overlap = heardWords.count { it in spokenWords }
        return overlap * 5 >= heardWords.size * 3 // >= 60% shared words
    }

    /**
     * Pass-4 M3(b): a short final while a question is pending is an
     * answer, UNLESS it is recognizably an echo slice of the spoken
     * options line itself — numbered ("১ হ্যাঁ"), the intro
     * ("বিকল্পগুলো হলো…"), or a >=2-word verbatim run from the line
     * (pass-5 M5b). A bare one-word answer ("হ্যাঁ") stays an answer
     * even though the options contain that word.
     */
    fun isOptionsEcho(heard: String, optionsLine: String?): Boolean {
        if (optionsLine.isNullOrBlank()) return false
        val heardTokens = normalize(heard).split(' ').filter { it.isNotEmpty() }
        if (heardTokens.size < 2) return false
        val optionTokens = normalize(optionsLine)
            .split(' ').filter { it.isNotEmpty() }
        if (heardTokens.first() in OPTION_INTRO_TOKENS) return true
        val firstIsNumber = heardTokens.first().all {
            it.isDigit() || it in '০'..'৯'
        }
        if (firstIsNumber &&
            heardTokens.drop(1).all { it in optionTokens }
        ) {
            return true
        }
        // Contiguous verbatim run inside the options line. Pass-5 M5(b):
        // a two-word verbatim option ("চালু রাখো") heard while the
        // options are still speaking is echo, not the answer — the old
        // <3-token exemption submitted it and cleared questionPending.
        // (Callers only ask while speech is playing; a genuine answer
        // repeated after speech ends is not checked here.) Single-word
        // answers stay exempt above: "হ্যাঁ" is too likely genuine.
        if (heardTokens.size > optionTokens.size) return false
        return (0..optionTokens.size - heardTokens.size).any { start ->
            optionTokens.subList(start, start + heardTokens.size) == heardTokens
        }
    }

    private val OPTION_INTRO_TOKENS = setOf("বিকল্পগুলো", "options")

    /**
     * Pass-5 M5(a): a command final/partial that is an exact-phrase
     * slice of the speech currently playing is TTS echo, not the user —
     * the help line itself contains থামো/আবার বলো/কল শেষ করো, and its
     * echo used to stop/repeat/end the call. Containment is on the
     * filler-stripped, repeat-collapsed command core, token-wise.
     * Callers only ask while speaking; the same words after speech
     * ends are genuine commands again.
     */
    fun isCommandEcho(heard: String, spoken: String?): Boolean {
        if (spoken.isNullOrBlank()) return false
        val core = collapseRepeats(stripFillers(normalize(heard)))
        if (core.isEmpty()) return false
        if (classify(core) == VoiceIntent.AGENT_TURN) return false
        val coreTokens = core.split(' ').filter { it.isNotEmpty() }
        val spokenTokens = normalize(spoken)
            .split(' ').filter { it.isNotEmpty() }
        if (coreTokens.size > spokenTokens.size) return false
        return (0..spokenTokens.size - coreTokens.size).any { start ->
            spokenTokens.subList(start, start + coreTokens.size) == coreTokens
        }
    }

    /**
     * Pass-5 M5(c): a long (>8-word) answer to a pending question that
     * merely overlaps the question is genuine unless it is near-verbatim
     * echo (>=90% shared words) or an options-line slice. The old
     * 60%-overlap drop lost exactly these answers.
     */
    fun isLongPendingAnswerExempt(
        heard: String,
        spoken: String?,
        optionsLine: String?,
    ): Boolean {
        val words = normalize(heard).split(' ').filter { it.isNotEmpty() }
        if (words.size <= 8) return false
        if (isOptionsEcho(heard, optionsLine)) return false
        if (spoken.isNullOrBlank()) return true
        val heardWords = words.filter { it.length > 1 }.toSet()
        if (heardWords.isEmpty()) return false
        val spokenWords = normalize(spoken)
            .split(' ').filter { it.length > 1 }.toSet()
        val overlap = heardWords.count { it in spokenWords }
        return overlap * 10 < heardWords.size * 9 // < 90% shared
    }

    // ------------------------------------------------------------------
    // Pass-5 pure decisions (M1/M2/M3, unit-tested)
    // ------------------------------------------------------------------

    enum class RouteHoldAction { NONE, WARN, DROP }

    /** Noisy-route held speech: warn once, then drop stale speech. */
    fun routeHoldAction(
        heldElapsedMs: Long,
        alreadyWarned: Boolean,
        warnMs: Long,
        maxMs: Long,
    ): RouteHoldAction = when {
        heldElapsedMs > maxMs -> RouteHoldAction.DROP
        heldElapsedMs > warnMs && !alreadyWarned -> RouteHoldAction.WARN
        else -> RouteHoldAction.NONE
    }

    /** Only hold the route when speech exists or is on its way (M1). */
    fun shouldSetRouteHold(
        hasCurrentSpeech: Boolean,
        bridgeSpeaking: Boolean,
        runningTurn: Boolean,
        queuedTurns: Int,
    ): Boolean =
        hasCurrentSpeech || bridgeSpeaking || runningTurn || queuedTurns > 0

    /**
     * Watchdog activity (M1): a running turn counts even route-held
     * (the build is progressing), but held-not-playing speech does not
     * — it used to defeat the muted idle timeout forever.
     */
    fun isWatchdogActivity(
        runningTurn: Boolean,
        speaking: Boolean,
        routeHeld: Boolean,
    ): Boolean = runningTurn || (speaking && !routeHeld)

    /**
     * A running realtime transport counts as watchdog activity only
     * while it can actually hear/be heard: muted or focus-suspended
     * Live audio used to touch the idle clock every tick, defeating
     * the muted-idle and focus-suspension bounds indefinitely.
     */
    fun transportCountsAsWatchdogActivity(
        transportRunning: Boolean,
        muted: Boolean,
        focusSuspended: Boolean,
    ): Boolean = transportRunning && !muted && !focusSuspended

    enum class TapAction { UNMUTE_ONLY, FORWARD_TO_SERVICE }

    /**
     * Panel tap routing (M3): muted unmutes only; everything else —
     * including THINKING and focus-suspended — forwards to the service,
     * which owns suspended re-request and thinking feedback. The old
     * panel THINKING early-return blocked both recoveries.
     */
    /**
     * STT language fallback chain. bn-BD is what the owner speaks, but
     * some OEM recognition services (Samsung's default among them)
     * report ERROR_LANGUAGE_NOT_SUPPORTED / _UNAVAILABLE for bn-BD even
     * though generic bn or the device language works — treating that
     * first error as fatal ended every call at once on such phones.
     * LiveCall walks this chain before giving up, and says so on the
     * panel when it leaves Bengali.
     */
    /**
     * DONE-stop final resolution: OEM recognizers often answer a manual
     * stop with NO_MATCH/SPEECH_TIMEOUT/CLIENT and no final, losing the
     * spoken words. Submit the last partial once in that case.
     * Error codes: NO_MATCH=7, SPEECH_TIMEOUT=6, CLIENT=5.
     */
    fun resolveFinal(
        final: String,
        lastPartial: String,
        finalizing: Boolean,
        error: Int,
    ): String? {
        if (final.isNotBlank()) return final.trim()
        if (!finalizing) return null
        if (error !in setOf(5, 6, 7)) return null
        return lastPartial.trim().takeIf { it.isNotBlank() }
    }

    fun recognitionLanguageChain(defaultTag: String): List<String> =
        listOf("bn-BD", "bn", defaultTag.trim())
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }

    /**
     * Only a LANGUAGE_* recognizer error may advance the language
     * chain. Silence (NO_MATCH/SPEECH_TIMEOUT), network, busy and
     * client errors say nothing about the language pack: advancing
     * on repeated zero-partial errors of ANY kind walked the call
     * off bn-BD after two silent seconds (or a network blip) and
     * never came back, so Bengali speech stopped being understood
     * for the rest of the call. Codes: ERROR_LANGUAGE_NOT_SUPPORTED
     * = 12, ERROR_LANGUAGE_UNAVAILABLE = 13.
     */
    fun shouldAdvanceRecognitionLanguage(error: Int): Boolean =
        error == 12 || error == 13

    // AudioManager mode values (kept as ints: this file is pure).
    // MODE_NORMAL = 0, MODE_RINGTONE = 1, MODE_IN_CALL = 2,
    // MODE_IN_COMMUNICATION = 3.

    /** True while a GSM/telephony call owns the audio mode. */
    fun isTelephonyAudioMode(mode: Int): Boolean = mode == 1 || mode == 2

    /**
     * Setting MODE_IN_COMMUNICATION is safe only when telephony
     * does not own the mode: overwriting MODE_IN_CALL/MODE_RINGTONE
     * stomped a live/ringing GSM call's routing (and the later
     * restore then stomped it again). When unsafe the caller must
     * leave the mode alone (focus will be denied/delayed and the
     * call ends honestly / suspends) and must not restore either.
     */
    fun shouldSetCommunicationMode(currentMode: Int): Boolean =
        !isTelephonyAudioMode(currentMode)

    /**
     * Restore the previous mode only if we set it AND the mode is
     * still exactly what we set (MODE_IN_COMMUNICATION). If it has
     * moved since — a GSM call took MODE_IN_CALL/RINGTONE, or the
     * system/another app already reset it — someone else owns the
     * mode now and restoring our stale previous value would stomp
     * them. Already back at [previousMode] needs no write either.
     */
    fun shouldRestoreAudioMode(
        modeSetByUs: Boolean,
        currentMode: Int,
        previousMode: Int,
    ): Boolean =
        modeSetByUs && currentMode == 3 && currentMode != previousMode

    /** How long MainActivity waits for the service to confirm a call
     *  start (inCall=true) before treating the optimistic UI state as
     *  a failed start. Past the system's ~5 s FGS promotion deadline:
     *  a start not confirmed by then was refused/killed. */
    const val CALL_START_CONFIRM_TIMEOUT_MS = 6_000L

    /**
     * Unconfirmed-start latch guard: MainActivity paints callActive=true
     * optimistically when it fires startForegroundService. If promotion
     * is then refused (while-in-use mic rule, focus denied, permission
     * revoked), the service never enters inCall and — before the
     * terminal-state emission in LiveCallService — no state change ever
     * arrived to clear the optimistic flag, so every later phone-icon
     * tap only reopened the panel and never retried the call. Clear the
     * optimistic state once the confirm window passes with the service
     * still not in a call.
     */
    fun shouldClearUnconfirmedCall(
        optimisticActive: Boolean,
        serviceInCall: Boolean,
        startedAtMs: Long,
        nowMs: Long,
        timeoutMs: Long = CALL_START_CONFIRM_TIMEOUT_MS,
    ): Boolean =
        optimisticActive && !serviceInCall && startedAtMs > 0L &&
            nowMs - startedAtMs >= timeoutMs

    fun tapAction(muted: Boolean, focusSuspended: Boolean): TapAction =
        if (muted && !focusSuspended) {
            TapAction.UNMUTE_ONLY
        } else {
            // Muted+suspended forwards too: the service tap handler
            // unmutes AND re-requests focus; a plain unmute would
            // leave the call suspended with the mic open.
            TapAction.FORWARD_TO_SERVICE
        }

    /**
     * Notification status guard (M2): bridge progress/summary lines
     * must not overwrite the focus-suspended notice while suspended.
     */
    fun shouldReplaceCallStatus(
        focusSuspended: Boolean,
        incomingIsSuspensionNotice: Boolean,
    ): Boolean = !focusSuspended || incomingIsSuspensionNotice

    /**
     * Truncate without splitting a surrogate pair / grapheme (L8):
     * status activity `take(80)` could leave a lone high surrogate.
     */
    fun truncateGraphemeSafe(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        return graphemeSafeEnd(text.substring(0, maxChars))
    }

    /** Fixed spoken lines, in the language of the user's last utterance. */
    fun line(kind: VoiceLine, language: VoiceLanguage): String = when (language) {
        VoiceLanguage.BENGALI -> when (kind) {
            VoiceLine.WORKING -> "ঠিক আছে, কাজ শুরু করছি।"
            VoiceLine.QUEUED -> "ঠিক আছে, এরপরেই করছি।"
            VoiceLine.QUEUE_FULL -> "একটু অপেক্ষা করুন, আগের কাজগুলো শেষ হোক।"
            VoiceLine.STOPPED -> "ঠিক আছে, থামলাম।"
            VoiceLine.NOTHING_TO_REPEAT -> "আগে কিছু বলিনি।"
            VoiceLine.IDLE -> "আমি শুনছি, বলুন কী করতে হবে।"
            VoiceLine.ERROR -> "দুঃখিত, কাজটা করা যায়নি। আবার বলুন।"
            VoiceLine.HELP ->
                "যা বানাতে বা জানতে চান, সরাসরি বলুন। থামাতে বলুন থামো, " +
                    "আবার শুনতে বলুন আবার বলো, কল শেষ করতে বলুন কল শেষ করো।"
        }
        VoiceLanguage.ENGLISH -> when (kind) {
            VoiceLine.WORKING -> "Okay, starting now."
            VoiceLine.QUEUED -> "Okay, I will do that next."
            VoiceLine.QUEUE_FULL -> "Please wait for the current work to finish."
            VoiceLine.STOPPED -> "Okay, stopped."
            VoiceLine.NOTHING_TO_REPEAT -> "I have not said anything yet."
            VoiceLine.IDLE -> "I am listening. Tell me what to do."
            VoiceLine.ERROR -> "Sorry, that did not work. Please say it again."
            VoiceLine.HELP ->
                "Just say what to build or ask. Say stop to cancel, " +
                    "repeat to hear it again, or end call to hang up."
        }
    }
}

enum class VoiceLine { WORKING, QUEUED, QUEUE_FULL, STOPPED, NOTHING_TO_REPEAT, IDLE, ERROR, HELP }
