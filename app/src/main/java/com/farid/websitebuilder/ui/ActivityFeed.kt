package com.farid.websitebuilder.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.agents.SliceStatus

/**
 * S14 — Activity feed: per-subagent checklist, Claude-Code style.
 *
 * One row per subagent/step: green ✓ when done, a spinner while running,
 * red ✕ when failed, ○ while queued — with the agent's Bengali role label,
 * live elapsed time, and tap-to-expand detail (last action / summary /
 * error). Bengali labels throughout; colours come from the app palette
 * (success/error/warning/text_*) so it matches the dark-first theme.
 *
 * Feed it either generic [ActivityStep]s ([ActivityFeedView.submitSteps])
 * or engine snapshots directly ([ActivityFeedView.submitSlices], mapped
 * from [SliceState]). Call [ActivityFeedView.tick] about once a second
 * while anything runs so elapsed times advance without new emissions;
 * expanded rows survive updates (DiffUtil by step id).
 *
 * Unified "is working" surface: the header carries the assistant avatar
 * plus a live working/idle line ([ActivityFeedView.setAssistantState]),
 * one list mixes thinking rows, main-agent tool rows and subagent rows
 * ([ActivityFeedView.submitUnified]), filter tabs (All / Thinking /
 * Tools / Subagents) appear when more than one kind is present, and
 * tool rows expand into labelled Arguments / Result / Error sections.
 * The view ticks its own elapsed labels while attached and anything is
 * running, so a host that forgets [ActivityFeedView.tick] still shows
 * advancing times.
 *
 * Hidden from chat by default: [ActivityFeedView.showInlineActivity]
 * defaults to false, so the pinned feed above the transcript takes
 * no space and shows nothing — work activity is visible only in
 * the working panel (assistant avatar / header tap). Steps are
 * still stored on submit, so flipping the flag on renders the
 * current checklist immediately. Hosts should simply stop
 * pinning this view over the chat; the default exists so an
 * un-updated host cannot leak activity into the transcript.
 */

enum class ActivityStepStatus(val labelBn: String) {
    QUEUED("Queued"),
    RUNNING("Running"),
    DONE("Done"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),

    /** Neutral note row (never rendered as a green ✓ Done). */
    INFO("Info"),
}

/** Which lane a row belongs to; drives the filter tabs. */
enum class ActivityStepKind(val tabLabel: String) {
    THINKING("Thinking"),
    TOOL("Tools"),
    SUBAGENT("Subagents"),
    MAIN("Main agent"),
}

data class ActivityStep(
    val id: String,
    val title: String,
    /** Role/agent label, e.g. "Coder" or "Coder • S2". */
    val agentLabel: String? = null,
    val status: ActivityStepStatus = ActivityStepStatus.QUEUED,
    /** Expandable detail: last action while running, summary when done. */
    val detail: String = "",
    val error: String? = null,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    /** Pass-5 M3: disclosure must be visible collapsed, not only in detail. */
    val trainsOnPrompts: Boolean = false,
    /** Lane for the filter tabs; slices default to [ActivityStepKind.SUBAGENT]. */
    val kind: ActivityStepKind = ActivityStepKind.SUBAGENT,
    /** Raw tool name (e.g. `write_file`) when [kind] is TOOL. */
    val toolName: String = "",
    /**
     * Redacted arguments summary/JSON for the expandable section.
     * Callers must pass already-redacted text (the engine's
     * `redactArgumentsForStorage` output); the row additionally
     * scrubs obvious secret shapes at bind time as defence in depth.
     */
    val argumentsSummary: String = "",
    /** Redacted, capped tool result for the expandable section. */
    val resultSummary: String = "",
    /**
     * Provider thinking summary/reasoning text, only where the
     * provider actually emits one; blank means "no summary given",
     * never invented text.
     */
    val thinkingSummary: String = "",
) {
    fun elapsedMs(nowMs: Long): Long? {
        val start = startedAtMs ?: return null
        return ((finishedAtMs ?: nowMs) - start).coerceAtLeast(0L)
    }

    val hasExpandable: Boolean
        get() = detail.isNotBlank() || !error.isNullOrBlank() ||
            argumentsSummary.isNotBlank() || resultSummary.isNotBlank() ||
            thinkingSummary.isNotBlank()

    companion object {
        /** Map one engine slice snapshot onto a checklist row. */
        fun fromSlice(state: SliceState): ActivityStep = ActivityStep(
            // Batch-qualified identity (duplicate slice ids across
            // batches must not collide in the feed).
            id = state.qualifiedId,
            title = capText(state.title, 200),
            agentLabel = state.role.labelBn,
            status = when (state.status) {
                SliceStatus.QUEUED, SliceStatus.DEFERRED -> ActivityStepStatus.QUEUED
                SliceStatus.RUNNING, SliceStatus.MERGING -> ActivityStepStatus.RUNNING
                SliceStatus.DONE -> ActivityStepStatus.DONE
                SliceStatus.FAILED, SliceStatus.INTERRUPTED -> ActivityStepStatus.FAILED
                SliceStatus.CANCELLED -> ActivityStepStatus.CANCELLED
            },
            detail = listOfNotNull(
                // Pass-5 M3: label first so the 2,000-char cap can
                // never truncate the disclosure away.
                if (state.trainsOnPrompts) TRAINS_LABEL_BN else null,
                state.summary?.takeIf { it.isNotBlank() },
                state.currentTool?.takeIf { it.isNotBlank() }?.let { "Tool: $it" },
                state.detail.takeIf { it.isNotBlank() },
                if (state.filesTotal > 0) {
                    "Files: " + state.filesDone + "/" + state.filesTotal
                } else {
                    null
                },
            ).joinToString("\n").let { capText(it, 2_000) },
            error = state.error?.takeIf { it.isNotBlank() }
                ?.let { capText(it, 2_000) },
            startedAtMs = state.startedAtMs,
            finishedAtMs = state.finishedAtMs,
            trainsOnPrompts = state.trainsOnPrompts,
            kind = ActivityStepKind.SUBAGENT,
            toolName = state.currentTool.orEmpty(),
        )

        /**
         * Map one main-agent chat tool card onto a feed row, keeping
         * name/args/result/error/timestamps so the row expands and
         * ticks exactly like a subagent row (audit A1/A2/A6). Hosts
         * should prefer this over hand-mapping fields in MainActivity.
         */
        fun fromToolStep(step: ChatItem.ToolStep): ActivityStep {
            val failed = step.status == ChatItem.ToolStatus.FAILED
            return ActivityStep(
                id = "tool-" + step.id,
                title = capText(step.title, 200),
                agentLabel = step.agentLabel.takeIf { it.isNotBlank() }
                    ?: "Main agent",
                status = when {
                    step.cancelled -> ActivityStepStatus.CANCELLED
                    step.status == ChatItem.ToolStatus.RUNNING ->
                        ActivityStepStatus.RUNNING
                    failed -> ActivityStepStatus.FAILED
                    step.status == ChatItem.ToolStatus.INFO ->
                        ActivityStepStatus.INFO
                    else -> ActivityStepStatus.DONE
                },
                // Legacy detail stays visible; on failure it is the
                // error text unless a dedicated error was supplied.
                detail = if (failed && step.errorSummary.isBlank()) {
                    ""
                } else {
                    capText(step.detail, 2_000)
                },
                error = step.errorSummary.takeIf { it.isNotBlank() }
                    ?.let { capText(it, 2_000) }
                    ?: if (failed) {
                        step.detail.takeIf { it.isNotBlank() }
                            ?.let { capText(it, 2_000) }
                    } else {
                        null
                    },
                startedAtMs = step.startedAtMs,
                finishedAtMs = step.finishedAtMs,
                trainsOnPrompts = step.trainsOnPrompts,
                kind = ActivityStepKind.TOOL,
                toolName = step.toolName,
                argumentsSummary = capText(step.argumentsSummary, 2_000),
                resultSummary = capText(step.resultSummary, 2_000),
            )
        }

        /** Map one in-chat thinking row onto a feed row. */
        fun fromThinking(thinking: ChatItem.Thinking): ActivityStep =
            ActivityStep(
                id = "thinking-" + thinking.id,
                title = capText(thinking.label, 200),
                agentLabel = thinking.modelLabel.takeIf { it.isNotBlank() }
                    ?: "Main agent",
                status = when {
                    thinking.cancelled -> ActivityStepStatus.CANCELLED
                    thinking.failed -> ActivityStepStatus.FAILED
                    thinking.isRunning -> ActivityStepStatus.RUNNING
                    else -> ActivityStepStatus.DONE
                },
                detail = "",
                error = thinking.errorSummary.takeIf { it.isNotBlank() }
                    ?.let { capText(it, 2_000) },
                startedAtMs = thinking.startedAtMs,
                finishedAtMs = thinking.finishedAtMs,
                trainsOnPrompts = thinking.trainsOnPrompts,
                kind = ActivityStepKind.THINKING,
                thinkingSummary = capText(thinking.summary, 4_000),
            )

        /** Trains-on-prompts disclosure (pass-5 M3), shared wording. */
        const val TRAINS_LABEL_BN =
            "⚠ Lane may train on prompts"

        /**
         * Cap without splitting a grapheme cluster at the cut
         * (pass-5 L8): a Bengali virama/vowel-sign cluster cut in
         * half renders as a broken glyph. BreakIterator backs the
         * cut off to the last cluster boundary at or before the cap.
         */
        internal fun capText(text: String, maxChars: Int): String {
            if (text.length <= maxChars) return text
            if (maxChars <= 0) return "…"
            val iterator = java.text.BreakIterator.getCharacterInstance(
                java.util.Locale.forLanguageTag("bn-BD"),
            )
            iterator.setText(text)
            val boundary = iterator.preceding(maxChars)
            // Cap smaller than the first cluster: ellipsis only,
            // never half a cluster/surrogate pair.
            if (boundary == java.text.BreakIterator.DONE || boundary <= 0) {
                return "…"
            }
            return text.substring(0, boundary) + "…"
        }
    }
}

/**
 * Defence-in-depth scrub for activity text shown expanded (args /
 * result / thinking summary). The engine already redacts before
 * storage/broadcast; this only masks obvious secret shapes that a
 * tool result could echo back, so expanding a row can never paint a
 * live key on screen. Pure; shared by ChatAdapter / WorkingPanel.
 */
internal fun scrubActivityText(text: String): String {
    if (text.isEmpty()) return text
    var out = text
    // Bearer first: "Authorization: Bearer <token>" must lose the
    // token, not just the word Bearer (assignment value stops at
    // the space and would leave the credential behind).
    out = BEARER_REGEX.replace(out, "Bearer •••")
    out = SECRET_ASSIGNMENT_REGEX.replace(out) { match ->
        match.groupValues[1] + ": •••"
    }
    out = KNOWN_KEY_REGEX.replace(out, "•••")
    return out
}

private val SECRET_ASSIGNMENT_REGEX = Regex(
    "(?i)\\b(api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|" +
        "password|passwd|secret|client[_-]?secret|authorization|cookie)" +
        "\\b\\s*[:=]\\s*\"?[^\",\\s}]+",
)
private val BEARER_REGEX = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}")
private val KNOWN_KEY_REGEX = Regex(
    "\\b(AIza[0-9A-Za-z_-]{10,}|sk-[A-Za-z0-9_-]{10,}|" +
        "ghp_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,}|" +
        "xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{12,})\\b",
)

/**
 * Labelled expandable sections ("Arguments:\n…\n\nResult:\n…"),
 * scrubbed and capped per section. Blank sections are omitted, so
 * the result is "" exactly when there is nothing to expand.
 */
internal fun activitySectionsText(
    sections: List<Pair<String, String>>,
    maxCharsPerSection: Int = 2_000,
): String = sections
    .filter { it.second.isNotBlank() }
    .joinToString("\n\n") { (label, body) ->
        label + ":\n" +
            ActivityStep.capText(scrubActivityText(body.trim()), maxCharsPerSection)
    }

/**
 * Header ("Work progress" + "x/y done" + progress bar) over the checklist.
 * Inner list is capped at 360dp and scrolls on its own past that
 * (nested scrolling), so a 50-agent feed never binds every row at
 * once. GONE (with its ScrollView wrapper) unless
 * [showInlineActivity] is turned on.
 */
class ActivityFeedView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val avatarView: AvatarView
    private val titleView: TextView
    private val workingView: TextView
    private val progressLabel: TextView
    private val progressBar: ProgressBar
    private val tabScroll: HorizontalScrollView
    private val tabRow: LinearLayout
    private val emptyView: TextView
    private val listView: RecyclerView
    private val adapter = ActivityFeedAdapter()

    /** Every submitted row, before the tab filter is applied. */
    private var allSteps: List<ActivityStep> = emptyList()
    /** Selected filter tab; null = All. */
    private var selectedKind: ActivityStepKind? = null
    private var assistantName: String = ""
    private var assistantWorking: Boolean = false
    private var assistantStatus: String = ""

    /** Optional row tap callback (expand/collapse still happens internally). */
    var onStepClick: ((ActivityStep) -> Unit)? = null
        set(value) {
            field = value
            adapter.onStepClick = value
        }

    /** Avatar tap (host opens the full is-working panel). */
    var onAvatarClick: (() -> Unit)? = null

    /**
     * Show the checklist inline (pinned over the chat). Default
     * false: tool/subagent activity is working-panel-only, seen
     * by tapping the assistant avatar/header. While false the
     * view and a direct ScrollView parent (the chat pin wrapper)
     * are GONE, so the transcript keeps the full height even if
     * the host still flips the wrapper VISIBLE on every render.
     */
    var showInlineActivity: Boolean = false
        set(value) {
            field = value
            applyInlineVisibility()
            if (value) {
                renderTabs()
                adapter.submit(visibleSteps())
                renderHeader(allSteps)
                renderWorkingLine()
                scheduleSelfTick()
            }
        }

    /** Steps currently stored, inline-visible or not (panel/tests). */
    fun storedSteps(): List<ActivityStep> = allSteps

    private fun applyInlineVisibility() {
        visibility = if (showInlineActivity) VISIBLE else GONE
        // Collapse the pin wrapper too: a fixed-height ScrollView
        // parent would otherwise leave a blank band over the chat.
        (parent as? android.widget.ScrollView)?.visibility =
            if (showInlineActivity) VISIBLE else GONE
    }

    init {
        orientation = VERTICAL
        val pad = dp(12)
        setPadding(pad, dp(8), pad, dp(8))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        // Avatar + working dot: the same identity the chat bubbles
        // and the is-working panel show, visible without a tap.
        avatarView = AvatarView(context).apply {
            showStatusDot = true
            isWorking = false
            contentDescription = "Assistant — tap to see what it is doing"
            isClickable = true
            isFocusable = true
            setOnClickListener { onAvatarClick?.invoke() }
            layoutParams = LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(10)
            }
        }
        header.addView(avatarView)
        val titleColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = TextView(context).apply {
            text = "Work progress"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        workingView = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = GONE
        }
        titleColumn.addView(titleView)
        titleColumn.addView(workingView)
        header.addView(titleColumn)
        progressLabel = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
        }
        header.addView(progressLabel)
        addView(header)

        progressBar = ProgressBar(
            context, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(color(R.color.success))
            progressBackgroundTintList =
                ColorStateList.valueOf(color(R.color.surface_container_highest))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(4)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }
        addView(progressBar)

        // Filter tabs (All / Thinking / Tools / Subagents), shown
        // only when the unified list actually mixes lanes.
        tabRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        tabScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = GONE
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
            addView(tabRow)
        }
        addView(tabScroll)

        emptyView = TextView(context).apply {
            text = "No work has started yet"
            textSize = 12f
            setTextColor(color(R.color.text_hint))
            setPadding(0, dp(6), 0, dp(6))
        }
        addView(emptyView)

        // Cap height + own scrolling: WRAP_CONTENT inside the chat
        // ScrollView bound every row (50-agent mode = 50 holders).
        // The cap must go INTO super.onMeasure as an AT_MOST spec
        // (pass-3 M6): clamping the measured height afterwards still
        // measured/bound every row under the UNSPECIFIED spec the
        // outer ScrollView passes.
        listView = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val cap = this@ActivityFeedView.dp(360)
                val mode = MeasureSpec.getMode(heightSpec)
                val size = MeasureSpec.getSize(heightSpec)
                val cappedSpec = when {
                    // Pass-4 L5: honour EXACTLY (measure contract);
                    // the 360dp cap applies to AT_MOST/UNSPECIFIED,
                    // which is what the ScrollView embedding passes.
                    mode == MeasureSpec.EXACTLY -> heightSpec
                    mode == MeasureSpec.AT_MOST && size <= cap -> heightSpec
                    else -> MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                }
                super.onMeasure(widthSpec, cappedSpec)
            }
        }.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@ActivityFeedView.adapter
            isNestedScrollingEnabled = true
            itemAnimator = null // rows update in place; no flicker on tick
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        addView(listView)
        // Default identity from the store so the avatar/name show
        // even before the host calls setAssistantState.
        assistantName = AvatarStore.assistantDisplayName(context)
        avatarView.avatarName = assistantName
        renderHeader(emptyList())
        renderWorkingLine()
        applyInlineVisibility()
    }

    /**
     * Header identity + live state: avatar, "<name> is working…"
     * (or the host's exact status text) while a turn runs, idle
     * otherwise. Safe to call on every status emission.
     */
    fun setAssistantState(
        name: String,
        isWorking: Boolean,
        statusText: String = "",
    ) {
        assistantName = name.trim()
        assistantWorking = isWorking
        assistantStatus = statusText.trim()
        avatarView.isWorking = isWorking
        if (assistantName.isNotBlank()) avatarView.avatarName = assistantName
        renderWorkingLine()
    }

    /** Re-read the avatar photo/name (after the avatar picker). */
    fun refreshAvatar() {
        avatarView.refresh(assistantName.takeIf { it.isNotBlank() })
    }

    private fun renderWorkingLine() {
        val anyRunning = allSteps.any {
            it.status == ActivityStepStatus.RUNNING
        }
        val working = assistantWorking || anyRunning
        avatarView.isWorking = working
        val name = assistantName.ifBlank { "Assistant" }
        workingView.text = when {
            assistantStatus.isNotBlank() -> assistantStatus
            working -> "● $name is working…"
            allSteps.isEmpty() -> ""
            else -> "○ $name is idle"
        }
        workingView.setTextColor(
            color(if (working) R.color.success else R.color.text_secondary),
        )
        workingView.visibility =
            if (workingView.text.isNullOrBlank()) GONE else VISIBLE
        titleView.text = if (assistantName.isBlank()) {
            "Work progress"
        } else {
            "$assistantName — work progress"
        }
    }

    fun submitSteps(steps: List<ActivityStep>) {
        allSteps = steps
        if (!showInlineActivity) {
            // Store only. Post the collapse: hosts flip the pin
            // wrapper VISIBLE synchronously around this call, so
            // applying now would be overwritten in the same frame.
            post { applyInlineVisibility() }
            return
        }
        // A tab whose lane vanished falls back to All instead of
        // showing an empty list under a stale selection.
        if (selectedKind != null && steps.none { it.kind == selectedKind }) {
            selectedKind = null
        }
        renderTabs()
        adapter.submit(visibleSteps())
        renderHeader(steps)
        renderWorkingLine()
        scheduleSelfTick()
    }

    /** Convenience: render subagent engine snapshots directly. */
    fun submitSlices(states: List<SliceState>) =
        submitSteps(states.map { ActivityStep.fromSlice(it) })

    /**
     * The unified list: thinking rows first (what it is doing now),
     * then main-agent tool rows, then subagent rows — one surface
     * instead of feed-vs-inline duplication (audit A8). Any lane may
     * be empty; tabs appear only when lanes actually mix.
     */
    fun submitUnified(
        thinking: List<ChatItem.Thinking> = emptyList(),
        toolSteps: List<ChatItem.ToolStep> = emptyList(),
        slices: List<SliceState> = emptyList(),
    ) {
        submitSteps(
            thinking.map { ActivityStep.fromThinking(it) } +
                toolSteps.map { ActivityStep.fromToolStep(it) } +
                slices.map { ActivityStep.fromSlice(it) },
        )
    }

    /** Advance running rows' elapsed labels. Call ~1×/s while active. */
    fun tick(nowMs: Long = System.currentTimeMillis()) = adapter.tick(nowMs)

    private fun visibleSteps(): List<ActivityStep> {
        val kind = selectedKind ?: return allSteps
        return allSteps.filter { it.kind == kind }
    }

    private fun renderTabs() {
        val kinds = ActivityStepKind.entries.filter { kind ->
            allSteps.any { it.kind == kind }
        }
        tabScroll.visibility = if (kinds.size > 1) VISIBLE else GONE
        if (kinds.size <= 1) {
            selectedKind = null
            tabRow.removeAllViews()
            return
        }
        tabRow.removeAllViews()
        tabRow.addView(tabChip(null, "All", allSteps.size))
        for (kind in kinds) {
            tabRow.addView(
                tabChip(
                    kind,
                    kind.tabLabel,
                    allSteps.count { it.kind == kind },
                ),
            )
        }
    }

    private fun tabChip(
        kind: ActivityStepKind?,
        label: String,
        count: Int,
    ): TextView {
        val selected = selectedKind == kind
        return TextView(context).apply {
            text = "$label $count"
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextColor(
                color(
                    if (selected) R.color.on_primary
                    else R.color.text_secondary,
                ),
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(
                    color(
                        if (selected) R.color.primary
                        else R.color.surface_container,
                    ),
                )
            }
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            isClickable = true
            isFocusable = true
            contentDescription = "Show $label activity"
            setOnClickListener {
                selectedKind = kind
                renderTabs()
                adapter.submit(visibleSteps())
            }
        }
    }

    // Self-tick: elapsed labels advance while attached + running,
    // even if the host never calls tick(). Stops on detach/idle so
    // it is never a perpetual wakeup.
    private var selfTickPosted = false
    private val selfTick = object : Runnable {
        override fun run() {
            selfTickPosted = false
            if (!isAttachedToWindow) return
            adapter.tick()
            scheduleSelfTick()
        }
    }

    private fun scheduleSelfTick() {
        if (!showInlineActivity) return
        if (selfTickPosted || !isAttachedToWindow) return
        if (allSteps.none { it.status == ActivityStepStatus.RUNNING }) return
        selfTickPosted = true
        postDelayed(selfTick, 1_000L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyInlineVisibility()
        scheduleSelfTick()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(selfTick)
        selfTickPosted = false
        super.onDetachedFromWindow()
    }

    private fun renderHeader(steps: List<ActivityStep>) {
        val done = steps.count { it.status == ActivityStepStatus.DONE }
        val running = steps.any { it.status == ActivityStepStatus.RUNNING }
        val failed = steps.count { it.status == ActivityStepStatus.FAILED }
        val cancelled = steps.count { it.status == ActivityStepStatus.CANCELLED }
        progressLabel.text = activityProgressLabelBn(
            done = done,
            total = steps.size,
            running = running,
            failed = failed,
            cancelled = cancelled,
        )
        // Terminal rows (done+failed+cancelled) drive the bar so a
        // finished batch with failures still reaches 100%.
        val terminal = done + failed + cancelled
        progressBar.progress =
            if (steps.isEmpty()) 0 else (terminal * 100 / steps.size)
        progressBar.visibility = if (steps.isEmpty()) GONE else VISIBLE
        emptyView.visibility = if (steps.isEmpty()) VISIBLE else GONE
        listView.visibility = if (steps.isEmpty()) GONE else VISIBLE
        contentDescription = "Work progress: ${progressLabel.text}"
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(context, resId)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}

/** Checklist adapter over `res/layout/item_activity_step.xml`. */
class ActivityFeedAdapter :
    RecyclerView.Adapter<ActivityFeedAdapter.StepViewHolder>() {

    var onStepClick: ((ActivityStep) -> Unit)? = null

    private var steps: List<ActivityStep> = emptyList()
    private val expandedIds = mutableSetOf<String>()
    private var nowMs: Long = System.currentTimeMillis()

    fun submit(newSteps: List<ActivityStep>) {
        nowMs = System.currentTimeMillis()
        expandedIds.retainAll(newSteps.map { it.id }.toSet())
        val old = steps
        // Failed rows open themselves so the error is never hidden —
        // only on the transition, else a user-collapsed failed row
        // would re-open on every subsequent submit.
        val oldById = old.associateBy { it.id }
        newSteps.filter {
            it.status == ActivityStepStatus.FAILED &&
                oldById[it.id]?.status != ActivityStepStatus.FAILED
        }.forEach { expandedIds.add(it.id) }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = newSteps.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].id == newSteps[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == newSteps[newPos]
        })
        steps = newSteps
        diff.dispatchUpdatesTo(this)
    }

    /** Refresh only the elapsed labels of running rows (payload update). */
    fun tick(nowMs: Long = System.currentTimeMillis()) {
        this.nowMs = nowMs
        steps.forEachIndexed { index, step ->
            if (step.status == ActivityStepStatus.RUNNING) {
                notifyItemChanged(index, PAYLOAD_ELAPSED)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StepViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_activity_step, parent, false)
        return StepViewHolder(view)
    }

    override fun getItemCount(): Int = steps.size

    override fun onBindViewHolder(holder: StepViewHolder, position: Int) =
        holder.bind(steps[position])

    override fun onBindViewHolder(
        holder: StepViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PAYLOAD_ELAPSED)) {
            holder.bindMeta(steps[position])
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class StepViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val iconFrame: FrameLayout = itemView.findViewById(R.id.flStepIcon)
        private val iconView: TextView = itemView.findViewById(R.id.tvStepIcon)
        private val spinner: ProgressBar = itemView.findViewById(R.id.pbStepSpinner)
        private val titleView: TextView = itemView.findViewById(R.id.tvStepTitle)
        private val agentView: TextView = itemView.findViewById(R.id.tvStepAgent)
        private val metaView: TextView = itemView.findViewById(R.id.tvStepMeta)
        private val chevronView: TextView = itemView.findViewById(R.id.tvStepChevron)
        private val detailView: TextView = itemView.findViewById(R.id.tvStepDetail)
        private val errorView: TextView = itemView.findViewById(R.id.tvStepError)

        // Labelled Arguments / Result / Thinking-summary sections,
        // added in code so this slice needs no layout edit. Sits
        // under detail/error inside the card's column, indented to
        // align with them (38dp = icon frame + gap).
        private val sectionsView: TextView = TextView(itemView.context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(color(context, R.color.text_secondary))
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
        }

        init {
            val column = (itemView as? ViewGroup)?.getChildAt(0)
                as? LinearLayout
            column?.addView(
                sectionsView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(itemView.context, 38)
                    topMargin = dp(itemView.context, 6)
                },
            )
        }

        fun bind(step: ActivityStep) {
            val context = itemView.context
            titleView.text = step.title
            titleView.setTextColor(
                color(
                    context,
                    if (step.status == ActivityStepStatus.QUEUED) {
                        R.color.text_secondary
                    } else {
                        R.color.text_primary
                    },
                ),
            )
            // Pass-5 M3: disclosure first on the always-visible
            // agent line; ellipsise may eat the role, never the label.
            // Tool rows also name the raw tool here, so the tool is
            // identifiable collapsed, not only in the expansion.
            val agentLine = listOfNotNull(
                step.agentLabel?.takeIf { it.isNotBlank() },
                step.toolName.takeIf { it.isNotBlank() },
            ).joinToString(" • ")
            agentView.text = when {
                step.trainsOnPrompts && agentLine.isNotBlank() ->
                    ActivityStep.TRAINS_LABEL_BN + " • " + agentLine
                step.trainsOnPrompts -> ActivityStep.TRAINS_LABEL_BN
                else -> agentLine
            }
            agentView.visibility =
                if (agentView.text.isNullOrBlank()) View.GONE else View.VISIBLE

            val statusColor = color(
                context,
                when (step.status) {
                    ActivityStepStatus.DONE -> R.color.success
                    ActivityStepStatus.FAILED -> R.color.error
                    ActivityStepStatus.RUNNING -> R.color.info
                    ActivityStepStatus.CANCELLED -> R.color.warning
                    ActivityStepStatus.INFO -> R.color.info
                    ActivityStepStatus.QUEUED -> R.color.text_hint
                },
            )
            iconFrame.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(withAlpha(statusColor, 0x26)) // soft tinted disc
                setStroke(dp(context, 1), withAlpha(statusColor, 0x66))
            }
            val running = step.status == ActivityStepStatus.RUNNING
            spinner.visibility = if (running) View.VISIBLE else View.GONE
            spinner.indeterminateTintList = ColorStateList.valueOf(statusColor)
            iconView.visibility = if (running) View.GONE else View.VISIBLE
            iconView.text = when (step.status) {
                ActivityStepStatus.DONE -> "✓"
                ActivityStepStatus.FAILED -> "✕"
                ActivityStepStatus.CANCELLED -> "⊘"
                ActivityStepStatus.INFO -> "•"
                ActivityStepStatus.QUEUED -> "○"
                ActivityStepStatus.RUNNING -> ""
            }
            iconView.setTextColor(statusColor)

            val expanded = step.id in expandedIds
            detailView.text = scrubActivityText(step.detail)
            detailView.visibility =
                if (expanded && step.detail.isNotBlank()) View.VISIBLE else View.GONE
            errorView.text = scrubActivityText(step.error.orEmpty())
            errorView.visibility =
                if (expanded && !step.error.isNullOrBlank()) View.VISIBLE else View.GONE
            val sections = activitySectionsText(
                listOf(
                    "Thinking summary" to step.thinkingSummary,
                    "Arguments" to step.argumentsSummary,
                    "Result" to step.resultSummary,
                ),
            )
            sectionsView.text = sections
            sectionsView.visibility =
                if (expanded && sections.isNotBlank()) View.VISIBLE else View.GONE
            chevronView.visibility =
                if (step.hasExpandable) View.VISIBLE else View.GONE
            chevronView.text = if (expanded) "▾" else "▸"

            bindMeta(step)

            itemView.isClickable = step.hasExpandable || onStepClick != null
            itemView.isFocusable = itemView.isClickable
            itemView.setOnClickListener {
                if (step.hasExpandable) {
                    // Read live state, not the bind-time capture.
                    if (step.id in expandedIds) {
                        expandedIds.remove(step.id)
                    } else {
                        expandedIds.add(step.id)
                    }
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
                }
                onStepClick?.invoke(step)
            }
            itemView.contentDescription = buildString {
                if (step.trainsOnPrompts) {
                    append(ActivityStep.TRAINS_LABEL_BN).append(", ")
                }
                step.agentLabel?.let { append(it).append(": ") }
                append(step.title).append(", ").append(step.status.labelBn)
                step.elapsedMs(nowMs)?.let {
                    append(", ").append(formatElapsed(it))
                }
                if (step.hasExpandable) {
                    append(if (expanded) ", details expanded" else ", tap to see details")
                }
            }
        }

        /** Status + elapsed line, e.g. "Running • 0:12" / "Done • 1:05". */
        fun bindMeta(step: ActivityStep) {
            val elapsed = step.elapsedMs(nowMs)
            metaView.text = if (elapsed != null && step.status != ActivityStepStatus.QUEUED) {
                step.status.labelBn + " • " + formatElapsed(elapsed)
            } else {
                step.status.labelBn
            }
            metaView.setTextColor(
                color(
                    itemView.context,
                    when (step.status) {
                        ActivityStepStatus.DONE -> R.color.success
                        ActivityStepStatus.FAILED -> R.color.error
                        ActivityStepStatus.RUNNING -> R.color.info
                        else -> R.color.text_secondary
                    },
                ),
            )
        }
    }

    private fun color(context: Context, resId: Int): Int =
        ContextCompat.getColor(context, resId)

    private fun withAlpha(color: Int, alpha: Int): Int =
        (alpha shl 24) or (color and 0x00FFFFFF)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        const val PAYLOAD_ELAPSED = "elapsed"
    }
}

/** Elapsed "0:12" / "1:05:09" for a running row. */
internal fun formatElapsed(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    val mm = if (minutes < 10 && hours > 0) "0$minutes" else minutes.toString()
    val ss = if (seconds < 10) "0$seconds" else seconds.toString()
    return if (hours > 0) "$hours:$mm:$ss" else "$minutes:$ss"
}

/**
 * Header progress label (pass-5 L8): cancelled is mentioned whenever
 * any row was cancelled, not only when nothing finished — a stopped
 * batch must not read as plain "x/y done".
 */
internal fun activityProgressLabelBn(
    done: Int,
    total: Int,
    running: Boolean,
    failed: Int,
    cancelled: Int,
): String {
    if (total <= 0) return ""
    return buildString {
        append(done).append("/")
            .append(total).append(" done")
        if (failed > 0) {
            append(", ").append(failed)
                .append(" failed")
        }
        if (cancelled > 0) {
            append(", ").append(cancelled)
                .append(" cancelled")
        }
        if (running) append(" — running…")
    }
}
