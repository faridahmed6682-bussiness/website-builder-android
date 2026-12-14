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
 */

enum class ActivityStepStatus(val labelBn: String) {
    QUEUED("Queued"),
    RUNNING("Running"),
    DONE("Done"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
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
) {
    fun elapsedMs(nowMs: Long): Long? {
        val start = startedAtMs ?: return null
        return ((finishedAtMs ?: nowMs) - start).coerceAtLeast(0L)
    }

    val hasExpandable: Boolean get() = detail.isNotBlank() || !error.isNullOrBlank()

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
 * Header ("Work progress" + "x/y done" + progress bar) over the checklist.
 * Safe to embed inside a scrolling chat column: the inner list is
 * capped at 360dp and scrolls on its own past that (nested
 * scrolling), so a 50-agent feed never binds every row at once.
 */
class ActivityFeedView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val titleView: TextView
    private val progressLabel: TextView
    private val progressBar: ProgressBar
    private val emptyView: TextView
    private val listView: RecyclerView
    private val adapter = ActivityFeedAdapter()

    /** Optional row tap callback (expand/collapse still happens internally). */
    var onStepClick: ((ActivityStep) -> Unit)? = null
        set(value) {
            field = value
            adapter.onStepClick = value
        }

    init {
        orientation = VERTICAL
        val pad = dp(12)
        setPadding(pad, dp(8), pad, dp(8))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            text = "Work progress"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        progressLabel = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_secondary))
        }
        header.addView(titleView)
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
        renderHeader(emptyList())
    }

    fun submitSteps(steps: List<ActivityStep>) {
        adapter.submit(steps)
        renderHeader(steps)
    }

    /** Convenience: render subagent engine snapshots directly. */
    fun submitSlices(states: List<SliceState>) =
        submitSteps(states.map { ActivityStep.fromSlice(it) })

    /** Advance running rows' elapsed labels. Call ~1×/s while active. */
    fun tick(nowMs: Long = System.currentTimeMillis()) = adapter.tick(nowMs)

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
            agentView.text = when {
                step.trainsOnPrompts && !step.agentLabel.isNullOrBlank() ->
                    ActivityStep.TRAINS_LABEL_BN + " • " + step.agentLabel
                step.trainsOnPrompts -> ActivityStep.TRAINS_LABEL_BN
                else -> step.agentLabel.orEmpty()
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
                ActivityStepStatus.QUEUED -> "○"
                ActivityStepStatus.RUNNING -> ""
            }
            iconView.setTextColor(statusColor)

            val expanded = step.id in expandedIds
            detailView.text = step.detail
            detailView.visibility =
                if (expanded && step.detail.isNotBlank()) View.VISIBLE else View.GONE
            errorView.text = step.error.orEmpty()
            errorView.visibility =
                if (expanded && !step.error.isNullOrBlank()) View.VISIBLE else View.GONE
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
private fun formatElapsed(elapsedMs: Long): String {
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
