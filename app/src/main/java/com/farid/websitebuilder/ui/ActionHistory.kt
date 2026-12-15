package com.farid.websitebuilder.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure model for the in-chat "Action history" card (site parity):
 * one grouped card per contiguous run of tool/thinking activity
 * in the transcript, instead of one row per step.
 *
 * Header (two lines, so the title never truncates at 360dp):
 * "Action history" + an "N steps" pill, then a Show/Hide
 * details pill and the run's elapsed time.
 * Expanded: "Here are key actions taken for the app:" then each
 * step with its icon, title, status check, `type: command|thought`
 * and an `HH:mm:ss` clock, plus labelled detail boxes —
 * INPUT / PARAMETERS for tools, THINKING PROCESS & PLAN for
 * thinking (RESULT / ERROR boxes only when the step actually
 * carries that text; nothing is invented).
 *
 * Expanded by default while the run is still running; once it
 * finishes it collapses unless the user explicitly expanded it.
 * The user's toggle is an override keyed by [ActionHistoryGroup.id]
 * (anchored on the run's first step, so appending steps to a live
 * run keeps the same card identity and its expanded state across
 * rebinds). All detail text is scrubbed + capped here, at model
 * build time, via [scrubActivityText] / [activitySectionsText] —
 * the holder only paints what this model hands it.
 */
enum class ActionHistoryStepType(val label: String, val icon: String) {
    COMMAND("command", ">_"),
    THOUGHT("thought", "✦"),
}

enum class ActionHistoryStepStatus {
    RUNNING, DONE, FAILED, CANCELLED, INFO,
}

/** Colour family for a detail box; the holder maps it to palette. */
enum class ActionHistoryBoxTone { INPUT, THINKING, RESULT, DIFF, ERROR }

/** One labelled detail box under a step (body already scrubbed). */
data class ActionHistoryBox(
    val label: String,
    val body: String,
    val tone: ActionHistoryBoxTone,
)

data class ActionHistoryStep(
    /** Store key of the source item ("t:"/"k:" + id). */
    val id: String,
    val type: ActionHistoryStepType,
    val title: String,
    val status: ActionHistoryStepStatus,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    /** Agent / tool / model / trains-on-prompts line; may be blank. */
    val subtitle: String = "",
    val boxes: List<ActionHistoryBox> = emptyList(),
) {
    val typeLabel: String get() = "type: " + type.label

    /** Clock stamp for the meta line: start, else finish, else "". */
    fun clockLabel(
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = ActionHistory.formatClock(
        startedAtMs?.takeIf { it > 0L }
            ?: finishedAtMs?.takeIf { it > 0L },
        timeZone,
    )

    val isRunning: Boolean
        get() = status == ActionHistoryStepStatus.RUNNING
}

/** One contiguous activity run = one Action history card. */
data class ActionHistoryGroup(
    val id: String,
    val steps: List<ActionHistoryStep>,
) {
    val stepCount: Int get() = steps.size

    /** Pill text: "1 step" / "3 steps". */
    val stepsLabel: String
        get() = if (stepCount == 1) "1 step" else "$stepCount steps"

    val isRunning: Boolean get() = steps.any { it.isRunning }

    val hasFailed: Boolean
        get() = steps.any {
            it.status == ActionHistoryStepStatus.FAILED
        }

    /** Earliest real stamp in the run (start preferred). */
    val startedAtMs: Long?
        get() = steps.mapNotNull { step ->
            step.startedAtMs?.takeIf { it > 0L }
                ?: step.finishedAtMs?.takeIf { it > 0L }
        }.minOrNull()

    /** Latest finish stamp; null while any step still runs. */
    val finishedAtMs: Long?
        get() = if (isRunning) {
            null
        } else {
            steps.mapNotNull { step ->
                step.finishedAtMs?.takeIf { it > 0L }
                    ?: step.startedAtMs?.takeIf { it > 0L }
            }.maxOrNull()
        }

    /**
     * Run duration: finish − start once done, now − start while
     * running. Null when the run carries no stamps at all (the
     * header then shows no elapsed rather than a fake 0s).
     */
    fun elapsedMs(nowMs: Long): Long? {
        val start = startedAtMs ?: return null
        val end = (finishedAtMs ?: nowMs).coerceAtMost(nowMs)
        return (end - start).coerceAtLeast(0L)
    }

    /** Header elapsed, site style: "4s", "1m 5s", "1h 2m". */
    fun elapsedLabel(nowMs: Long): String =
        elapsedMs(nowMs)?.let { ActionHistory.formatElapsed(it) }
            .orEmpty()

    /**
     * Steps actually painted when expanded: the latest
     * [ActionHistory.MAX_RENDERED_STEPS], so a huge build run
     * cannot bind hundreds of boxes in one card. The pill still
     * counts every step; [omittedStepCount] drives the
     * "earlier steps in the assistant panel" note.
     */
    val renderedSteps: List<ActionHistoryStep>
        get() = steps.takeLast(ActionHistory.MAX_RENDERED_STEPS)

    val omittedStepCount: Int
        get() = (stepCount - renderedSteps.size).coerceAtLeast(0)
}

/** One transcript row: a message bubble or an Action history card. */
sealed class ActionHistoryRow {
    abstract val rowKey: String

    data class Message(val item: ChatItem.Message) : ActionHistoryRow() {
        override val rowKey: String get() = "m:" + item.id
    }

    data class Group(val group: ActionHistoryGroup) : ActionHistoryRow() {
        override val rowKey: String get() = group.id
    }
}

object ActionHistory {
    const val TITLE: String = "Action history"
    const val INTRO: String = "Here are key actions taken for the app:"
    const val SHOW_DETAILS: String = "Show details"
    const val HIDE_DETAILS: String = "Hide details"
    const val INPUT_LABEL: String = "INPUT / PARAMETERS"
    const val THINKING_LABEL: String = "THINKING PROCESS & PLAN"
    const val RESULT_LABEL: String = "RESULT"
    const val DIFF_LABEL: String = "CODE DIFF"
    const val ERROR_LABEL: String = "ERROR"
    const val THINKING_TITLE: String = "Model thinking & plan"

    const val MAX_TITLE_CHARS: Int = 200
    const val MAX_BOX_CHARS: Int = 2_000
    const val MAX_THINKING_BOX_CHARS: Int = 4_000
    /**
     * Painted-step cap for an expanded card. Kept small (a build
     * run can hold hundreds of steps, each with selectable-text
     * boxes): the holder also reuses unchanged step views across
     * rebinds, so a live append rebuilds only the changed step.
     */
    const val MAX_RENDERED_STEPS: Int = 18

    private val WHITESPACE = Regex("\\s+")

    /** Store key of an activity item; also the step's identity. */
    fun stepKey(item: ChatItem): String = when (item) {
        is ChatItem.Message -> "m:" + item.id
        is ChatItem.ToolStep -> "t:" + item.id
        is ChatItem.Thinking -> "k:" + item.id
    }

    fun isActivity(item: ChatItem): Boolean =
        item is ChatItem.ToolStep || item is ChatItem.Thinking

    /**
     * Project the full store onto transcript rows: messages stay
     * bubbles; each maximal contiguous run of tool/thinking items
     * becomes ONE [ActionHistoryRow.Group]. With [showActivity]
     * false the activity contributes no rows at all (working
     * panel only — the kill-switch the host can still flip).
     */
    fun project(
        items: List<ChatItem>,
        showActivity: Boolean = true,
        // Injectable so the adapter can cache step mapping per
        // store-item instance: scrubbing every historical step
        // again on each streaming thinking delta would jank.
        stepMapper: (ChatItem) -> ActionHistoryStep = ::stepOf,
    ): List<ActionHistoryRow> {
        val rows = mutableListOf<ActionHistoryRow>()
        val run = mutableListOf<ChatItem>()
        fun flushRun() {
            if (run.isEmpty()) return
            val steps = run.map { stepMapper(it) }
            rows += ActionHistoryRow.Group(
                ActionHistoryGroup(
                    id = "action-history:" + steps.first().id,
                    steps = steps,
                ),
            )
            run.clear()
        }
        for (item in items) {
            when {
                item is ChatItem.Message -> {
                    flushRun()
                    rows += ActionHistoryRow.Message(item)
                }
                showActivity -> run += item
            }
        }
        flushRun()
        return rows
    }

    /** Chronological stamp of an item, or null when it has none. */
    fun timestampOf(item: ChatItem): Long? = when (item) {
        is ChatItem.Message -> item.timestampMs.takeIf { it > 0L }
        is ChatItem.ToolStep ->
            item.startedAtMs?.takeIf { it > 0L }
                ?: item.finishedAtMs?.takeIf { it > 0L }
        is ChatItem.Thinking ->
            item.startedAtMs?.takeIf { it > 0L }
                ?: item.finishedAtMs?.takeIf { it > 0L }
    }

    /**
     * Interleave stamped activity into the transcript by time.
     *
     * Reload / chat-switch submits arrive as messages with every
     * turn's steps + thinking tail-appended after the last bubble;
     * grouping that as-is merges all turns into one card at the
     * bottom. Here messages keep their given (chronological)
     * order, stamped tool/thinking items are re-inserted at their
     * timestamp — after the user bubble that started the turn,
     * before the assistant/error bubble that ended it (ties go
     * that way too) — so each turn groups into its own card.
     * Unstamped activity has no honest position, so it keeps its
     * given place in the skeleton instead of being moved.
     * Idempotent on an already-interleaved transcript.
     */
    fun interleaveByTimestamp(items: List<ChatItem>): List<ChatItem> {
        val stamped = items
            .filter { isActivity(it) && timestampOf(it) != null }
            .sortedWith(
                compareBy<ChatItem> { timestampOf(it) ?: Long.MAX_VALUE }
                    // A thought and a tool stamped in the same
                    // millisecond: the thought opened the turn.
                    .thenBy { if (it is ChatItem.Thinking) 0 else 1 },
            )
        if (stamped.isEmpty()) return items
        val skeleton = items.filter {
            it is ChatItem.Message || timestampOf(it) == null
        }
        val out = mutableListOf<ChatItem>()
        var next = 0
        for (item in skeleton) {
            if (item is ChatItem.Message) {
                val messageTs = item.timestampMs
                while (next < stamped.size) {
                    val activityTs = timestampOf(stamped[next])!!
                    val beforeMessage = activityTs < messageTs ||
                        (activityTs == messageTs &&
                            item.role != ChatItem.Role.USER)
                    if (!beforeMessage) break
                    out += stamped[next]
                    next++
                }
            }
            out += item
        }
        while (next < stamped.size) {
            out += stamped[next]
            next++
        }
        return out
    }

    /**
     * Expanded-state overrides for [newGroups] after a submit
     * replaced the store: direct card identity first, then carry
     * by shared step ids when a card re-anchored (its first step
     * was removed/preserved under a new id), split (interleave
     * separated merged turns — every part inherits the choice) or
     * merged (an explicit expand wins over a collapse). A card
     * with a failed step and no user choice auto-expands, so a
     * failure arriving via reload/switch is never hidden behind
     * Show details. Overrides for vanished cards are pruned.
     */
    fun resolveOverrides(
        oldGroups: List<ActionHistoryGroup>,
        newGroups: List<ActionHistoryGroup>,
        overrides: Map<String, Boolean>,
    ): Map<String, Boolean> {
        if (newGroups.isEmpty()) return emptyMap()
        val resolved = mutableMapOf<String, Boolean>()
        for (group in newGroups) {
            overrides[group.id]?.let { resolved[group.id] = it }
        }
        val oldByStepId = mutableMapOf<String, MutableList<Boolean>>()
        for (old in oldGroups) {
            val override = overrides[old.id] ?: continue
            for (step in old.steps) {
                oldByStepId.getOrPut(step.id) { mutableListOf() } +=
                    override
            }
        }
        for (group in newGroups) {
            if (group.id in resolved) continue
            val carried = group.steps.flatMap {
                oldByStepId[it.id].orEmpty()
            }
            when {
                carried.isNotEmpty() ->
                    resolved[group.id] = carried.any { it }
                group.hasFailed -> resolved[group.id] = true
            }
        }
        return resolved
    }

    /**
     * Identity for a finished working row preserved as history
     * when the next turn starts: the live row keeps its per-chat
     * id, the previous thought stays in its own turn's card under
     * a unique derived id instead of being deleted.
     */
    fun preservedThinkingId(
        workingId: String,
        finishedAtMs: Long?,
        takenIds: Set<String>,
    ): String {
        val base = workingId + "-done-" +
            (finishedAtMs?.takeIf { it > 0L } ?: 0L)
        if (base !in takenIds) return base
        var n = 2
        while ("$base-$n" in takenIds) n++
        return "$base-$n"
    }

    /**
     * Effective expanded state: the user's explicit toggle
     * ([override], keyed by group id in the adapter) wins;
     * otherwise expanded while running, collapsed once finished.
     */
    fun isExpanded(
        group: ActionHistoryGroup,
        override: Boolean?,
    ): Boolean = override ?: group.isRunning

    /** The override value a Show/Hide tap should store. */
    fun toggledExpanded(
        group: ActionHistoryGroup,
        override: Boolean?,
    ): Boolean = !isExpanded(group, override)

    fun detailsButtonLabel(expanded: Boolean): String =
        if (expanded) HIDE_DETAILS else SHOW_DETAILS

    /** "4s" / "1m 5s" / "1h 2m" (site header style). */
    fun formatElapsed(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    /** "HH:mm:ss" in [timeZone]; "" for a missing/unknown stamp. */
    fun formatClock(
        epochMs: Long?,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val ms = epochMs?.takeIf { it > 0L } ?: return ""
        return SimpleDateFormat("HH:mm:ss", Locale.US)
            .apply { this.timeZone = timeZone }
            .format(Date(ms))
    }

    /** Map one store activity item onto a card step. */
    fun stepOf(item: ChatItem): ActionHistoryStep = when (item) {
        is ChatItem.ToolStep -> toolStep(item)
        is ChatItem.Thinking -> thinkingStep(item)
        is ChatItem.Message -> ActionHistoryStep(
            id = stepKey(item),
            type = ActionHistoryStepType.COMMAND,
            title = cleanTitle(item.text).ifBlank { "Message" },
            status = ActionHistoryStepStatus.INFO,
            startedAtMs = item.timestampMs.takeIf { it > 0L },
        )
    }

    private fun toolStep(item: ChatItem.ToolStep): ActionHistoryStep {
        val failed = !item.cancelled &&
            item.status == ChatItem.ToolStatus.FAILED
        // INPUT / PARAMETERS is the arguments summary; the legacy
        // single-string detail stands in for it only when nothing
        // richer exists (e.g. a "connected lane" note whose detail
        // IS the parameters line). A detail alongside arguments is
        // the outcome, so it lands in RESULT (or ERROR on failure)
        // instead of being mislabelled as input or dropped.
        // The broadcast detail is the step summary, which is also
        // the title: painting it again as a box would duplicate
        // the header line under INPUT/RESULT/ERROR.
        val legacyDetail = item.detail.takeIf {
            it.isNotBlank() && it.trim() != item.title.trim()
        }.orEmpty()
        val inputRaw = item.argumentsSummary.ifBlank {
            if (item.resultSummary.isBlank() &&
                item.errorSummary.isBlank() && !failed
            ) {
                legacyDetail
            } else {
                ""
            }
        }
        val resultRaw = item.resultSummary.ifBlank {
            if (!failed && legacyDetail != inputRaw) {
                legacyDetail
            } else {
                ""
            }
        }
        val errorRaw = item.errorSummary.ifBlank {
            if (failed) legacyDetail else ""
        }
        val inputBox = box(INPUT_LABEL, inputRaw, ActionHistoryBoxTone.INPUT)
        val errorBox = box(ERROR_LABEL, errorRaw, ActionHistoryBoxTone.ERROR)
            ?.takeIf { it.body != inputBox?.body }
        val diffBox = box(DIFF_LABEL, item.diffSummary, ActionHistoryBoxTone.DIFF)
        // Dedupe by scrubbed body across ALL boxes: the same text
        // arriving as arguments + result, or result + error, is
        // painted once — under INPUT, else ERROR (a failure must
        // not be relabelled a result), else RESULT.
        val boxes = listOfNotNull(
            inputBox,
            diffBox,
            box(RESULT_LABEL, resultRaw, ActionHistoryBoxTone.RESULT)
                ?.takeIf {
                    it.body != inputBox?.body && it.body != errorBox?.body
                },
            errorBox,
        )
        return ActionHistoryStep(
            id = stepKey(item),
            type = ActionHistoryStepType.COMMAND,
            title = cleanTitle(item.title).ifBlank {
                cleanTitle(item.toolName).ifBlank { "Tool call" }
            },
            status = when {
                item.cancelled -> ActionHistoryStepStatus.CANCELLED
                item.status == ChatItem.ToolStatus.RUNNING ->
                    ActionHistoryStepStatus.RUNNING
                failed -> ActionHistoryStepStatus.FAILED
                item.status == ChatItem.ToolStatus.INFO ->
                    ActionHistoryStepStatus.INFO
                else -> ActionHistoryStepStatus.DONE
            },
            startedAtMs = item.startedAtMs?.takeIf { it > 0L },
            finishedAtMs = item.finishedAtMs?.takeIf { it > 0L },
            subtitle = subtitleOf(
                item.agentLabel,
                item.toolName.takeIf {
                    it.isNotBlank() && !item.title.contains(it)
                }.orEmpty(),
                item.trainsOnPrompts,
            ),
            boxes = boxes,
        )
    }

    /** Generic phase wording; anything else is a real label. */
    private val GENERIC_THINKING_LABELS: Set<String> =
        ChatItem.ThinkingPhase.entries.map { it.label }.toSet() +
            "Thinking…"

    private fun thinkingStep(
        item: ChatItem.Thinking,
    ): ActionHistoryStep {
        val thinkingBox = box(
            THINKING_LABEL,
            item.summary,
            ActionHistoryBoxTone.THINKING,
            MAX_THINKING_BOX_CHARS,
        )
        val boxes = listOfNotNull(
            thinkingBox,
            // Same text as summary + error paints once.
            box(ERROR_LABEL, item.errorSummary, ActionHistoryBoxTone.ERROR)
                ?.takeIf { it.body != thinkingBox?.body },
        )
        // Preserve a meaningful label ("Queued…", the live tool
        // title) as the step title instead of flattening every
        // thought to the generic site title; generic phase wording
        // keeps the site title, with a non-thinking phase (waiting
        // / writing / working) kept in the subtitle.
        val label = cleanTitle(item.label)
        val title = if (label.isNotBlank() &&
            label !in GENERIC_THINKING_LABELS
        ) {
            label
        } else {
            THINKING_TITLE
        }
        val phaseLabel = item.phase.label.takeIf {
            item.phase != ChatItem.ThinkingPhase.THINKING &&
                title != it
        }.orEmpty()
        return ActionHistoryStep(
            id = stepKey(item),
            type = ActionHistoryStepType.THOUGHT,
            title = title,
            status = when {
                item.cancelled -> ActionHistoryStepStatus.CANCELLED
                item.failed -> ActionHistoryStepStatus.FAILED
                item.isRunning -> ActionHistoryStepStatus.RUNNING
                else -> ActionHistoryStepStatus.DONE
            },
            startedAtMs = item.startedAtMs?.takeIf { it > 0L },
            finishedAtMs = item.finishedAtMs?.takeIf { it > 0L },
            subtitle = subtitleOf(
                listOf(phaseLabel, item.agentLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" • "),
                item.modelLabel,
                item.trainsOnPrompts,
            ),
            boxes = boxes,
        )
    }

    /** Scrubbed + capped box, or null when there is no real text. */
    private fun box(
        label: String,
        raw: String,
        tone: ActionHistoryBoxTone,
        maxChars: Int = MAX_BOX_CHARS,
    ): ActionHistoryBox? {
        if (raw.isBlank()) return null
        // activitySectionsText scrubs secret shapes and caps per
        // section; a blank label yields the body alone, because
        // the holder paints the label as the box header.
        val body = activitySectionsText(
            listOf("" to raw),
            maxCharsPerSection = maxChars,
        )
        if (body.isBlank()) return null
        return ActionHistoryBox(label, body, tone)
    }

    /** Generic status wording that is not a plan line. */
    private val GENERIC_STATUS_LINES: Set<String> = setOf(
        "Working…", "Thinking…", "Waiting…", "Writing…",
        "Queued…", "Ready", "Done", "Stopping…",
    )

    /**
     * Delta to append to a thinking row's summary for one live
     * status line, or "" when the line adds nothing: blank,
     * generic phase wording, or a line the summary already
     * carries (status repeats every round/retry — the summary
     * must not fill with the same model label). The host feeds
     * engine status events through this so the THINKING PROCESS
     * box shows the turn's real progress lines instead of
     * staying empty until a provider emits reasoning text.
     * Lines are capped; the box scrubs + caps again at render.
     */
    fun thinkingSummaryDelta(existing: String, line: String): String {
        val clean = scrubActivityText(
            line.trim().replace(WHITESPACE, " "),
        )
        if (clean.isBlank() || clean in GENERIC_STATUS_LINES) {
            return ""
        }
        val capped = ActivityStep.capText(clean, MAX_TITLE_CHARS)
        val already = existing.lineSequence()
            .map { it.removePrefix("• ").trim() }
            .any { it == capped }
        if (already) return ""
        val bullet = "• $capped"
        return if (existing.isBlank()) bullet else "\n$bullet"
    }

    private fun cleanTitle(raw: String): String =
        ActivityStep.capText(
            scrubActivityText(raw.trim().replace(WHITESPACE, " ")),
            MAX_TITLE_CHARS,
        )

    private fun subtitleOf(
        first: String,
        second: String,
        trainsOnPrompts: Boolean,
    ): String = listOfNotNull(
        if (trainsOnPrompts) ActivityStep.TRAINS_LABEL_BN else null,
        first.takeIf { it.isNotBlank() },
        second.takeIf { it.isNotBlank() },
    ).joinToString(" • ") { part ->
        ActivityStep.capText(
            scrubActivityText(part.trim().replace(WHITESPACE, " ")),
            120,
        )
    }
}
