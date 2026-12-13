package com.farid.websitebuilder.bg

/**
 * S13 — Voice command classification + spoken-text shaping (pure Kotlin).
 *
 * No Android imports on purpose: this file (and [VoiceToolBridge]) is unit
 * testable on the JVM, and the foreground service (slice S7,
 * `bg/LiveCallService.kt`) owns everything Android — microphone, speech
 * recognition, TTS engine and the call notification. The bridge only ever
 * sees final transcript strings and hands back text to speak / show.
 *
 * Language rule: Bengali script (U+0980–U+09FF) anywhere meaningful in the
 * utterance means the reply is spoken in Bengali, otherwise English. Mixed
 * Bengali + English tool words ("website বানাও") therefore stay Bengali,
 * which matches how the owner actually speaks.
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
    // recognizers sometimes return "thamo" for থামো.
    private val STOP_PHRASES = setOf(
        "থামো", "থাম", "থামুন", "থামাও", "থামো তো", "একটু থামো",
        "বন্ধ করো", "বন্ধ করুন", "বন্ধ", "কাজ বন্ধ করো",
        "বাতিল করো", "বাতিল করুন", "বাতিল", "ক্যানসেল", "ক্যান্সেল",
        "চুপ করো", "চুপ", "আর বলো না", "থাক", "থাক আর লাগবে না",
        "stop", "stop it", "cancel", "cancel it", "wait", "hold on",
        "pause", "quiet", "be quiet", "enough", "thamo", "bondho koro",
        "batil koro",
    )

    private val REPEAT_PHRASES = setOf(
        "আবার বলো", "আবার বলুন", "আবার শোনাও", "কী বললে", "কি বললে",
        "শুনতে পাইনি", "আবার", "repeat", "say it again", "say again",
        "what did you say", "pardon",
    )

    private val STATUS_PHRASES = setOf(
        "কী হচ্ছে", "কি হচ্ছে", "কতদূর", "কাজ কতদূর", "কী করছো",
        "কি করছো", "হয়েছে", "হয়েছে কি", "status", "what is happening",
        "what are you doing", "how far", "are you done", "is it done",
    )

    private val HELP_PHRASES = setOf(
        "সাহায্য", "সাহায্য করো", "কী বলতে পারি", "কি বলতে পারি",
        "help", "what can i say", "what can you do",
    )

    private val END_CALL_PHRASES = setOf(
        "কল শেষ করো", "কল শেষ", "কল কেটে দাও", "ফোন রাখো", "রাখছি",
        "বিদায়", "আল্লাহ হাফেজ", "end call", "hang up", "bye",
        "goodbye", "disconnect",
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

    /** Lower-case, strip punctuation, collapse whitespace. Keeps Bengali. */
    fun normalize(transcript: String): String =
        transcript.lowercase()
            .replace(Regex("[\\p{Punct}।,;:!?\"'()\\[\\]{}<>|/\\\\@#\$%^&*_+=~`]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Bengali if any Bengali-script letter is present, else English. */
    fun detectLanguage(transcript: String): VoiceLanguage =
        if (transcript.any { it in '\u0980'..'\u09FF' }) VoiceLanguage.BENGALI
        else VoiceLanguage.ENGLISH

    /**
     * Classify a FINAL transcript. [isSpeaking]/[isRunning] do not change
     * the classification today — a stop word means stop in both cases —
     * they are accepted so callers (and future rules, e.g. "wait" only
     * pausing speech) do not need a signature change.
     */
    fun classify(
        transcript: String,
        @Suppress("UNUSED_PARAMETER") isSpeaking: Boolean = false,
        @Suppress("UNUSED_PARAMETER") isRunning: Boolean = false,
    ): VoiceIntent {
        val core = stripFillers(normalize(transcript))
        if (core.isEmpty()) return VoiceIntent.AGENT_TURN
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
    fun isBargeIn(partialTranscript: String): Boolean =
        stripFillers(normalize(partialTranscript)) in STOP_PHRASES

    private fun stripFillers(normalized: String): String {
        if (normalized.isEmpty()) return normalized
        val words = normalized.split(' ').toMutableList()
        while (words.size > 1 && words.first() in FILLERS) words.removeAt(0)
        while (words.size > 1 && words.last() in FILLERS) words.removeAt(words.lastIndex)
        return words.joinToString(" ")
    }

    // ------------------------------------------------------------------
    // Spoken summaries
    // ------------------------------------------------------------------

    /**
     * Shorten an agent reply into something worth hearing. The full reply
     * still goes to the chat UI (the bridge mirrors it via its listener);
     * only the spoken form is trimmed: code fences, markdown, URLs and
     * file paths are dropped, then the first sentences up to [maxChars].
     * If the agent already supplied a spoken summary, prefer that and pass
     * it here only for the same cleanup.
     */
    fun spokenSummary(reply: String, language: VoiceLanguage, maxChars: Int = 320): String {
        var text = reply
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("`[^`]*`"), " ")
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
            .replace(Regex("[*_>#|]"), " ")
            .replace(Regex("\\[[^\\]]*]\\([^)]*\\)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) {
            return if (language == VoiceLanguage.BENGALI) "কাজ শেষ হয়েছে।"
            else "Done."
        }
        if (text.length > maxChars) {
            // Cut at the last sentence end inside the budget, else last space.
            val window = text.substring(0, maxChars)
            val sentenceCut = maxOf(
                window.lastIndexOf('।'), window.lastIndexOf('.'),
                window.lastIndexOf('!'), window.lastIndexOf('?'),
            )
            text = if (sentenceCut >= maxChars / 3) {
                window.substring(0, sentenceCut + 1)
            } else {
                window.substringBeforeLast(' ').ifEmpty { window } + "…"
            }
        }
        return text.trim()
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
