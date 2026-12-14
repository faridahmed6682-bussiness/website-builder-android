package com.farid.websitebuilder.agents

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors

/**
 * Team progress UI (R6 §3), built with plain Views — this app has no Compose
 * dependency. Two components, both fed from [SubagentEngine.states]:
 *
 *  - [TeamStripView]: one horizontally scrollable row of chips (coordinator
 *    + one per slice), status dot + role + short title. Never wraps.
 *  - [SliceListView]: header with overall progress ("2/4 অংশ শেষ") plus one
 *    row per slice — title, Bengali status, elapsed, files x/y, current
 *    tool / last action, tokens, and a per-slice Stop button while the
 *    slice is queued or running.
 *
 * Rendering rebuilds at most 6 chips/rows, so callers may render on every
 * StateFlow emission; throttle to ~4/s and tick elapsed locally (R6 §3)
 * rather than writing to the DB. Bengali-first labels, TalkBack content
 * descriptions on every chip and row, sized for a ~360 px phone.
 */

object TeamUi {

    fun statusLabelBn(status: SliceStatus): String = when (status) {
        SliceStatus.QUEUED -> "অপেক্ষায়"
        SliceStatus.RUNNING -> "চলছে"
        SliceStatus.MERGING -> "মার্জ হচ্ছে"
        SliceStatus.DONE -> "শেষ"
        SliceStatus.FAILED -> "ব্যর্থ"
        SliceStatus.CANCELLED -> "বন্ধ"
        SliceStatus.DEFERRED -> "পরে হবে"
        SliceStatus.INTERRUPTED -> "মাঝপথে থেমেছে"
    }

    fun statusSymbol(status: SliceStatus): String = when (status) {
        SliceStatus.QUEUED, SliceStatus.DEFERRED -> "○"
        SliceStatus.RUNNING, SliceStatus.MERGING -> "●"
        SliceStatus.DONE -> "✓"
        SliceStatus.FAILED -> "✕"
        SliceStatus.CANCELLED -> "⊘"
        SliceStatus.INTERRUPTED -> "!"
    }

    /**
     * Status colours from res/values/colors.xml (+ values-night twin):
     * each name resolves to its light/dark value, so status text and
     * chip strokes stay AA-legible in both modes. The old fixed
     * mid-tone hexes were too pale on light surfaces / too dark on
     * dark ones.
     */
    fun statusColor(context: Context, status: SliceStatus): Int =
        ContextCompat.getColor(
            context,
            when (status) {
                SliceStatus.QUEUED, SliceStatus.DEFERRED ->
                    R.color.text_secondary
                SliceStatus.RUNNING, SliceStatus.MERGING -> R.color.info
                SliceStatus.DONE -> R.color.success
                SliceStatus.FAILED -> R.color.error
                SliceStatus.CANCELLED -> R.color.warning
                SliceStatus.INTERRUPTED -> R.color.primary
            },
        )

    fun formatElapsed(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return if (minutes > 0) "%d:%02d".format(minutes, seconds) else "${seconds}s"
    }

    /** "2/4 অংশ শেষ" plus a running hint while anything is still active. */
    fun progressText(states: List<SliceState>): String {
        if (states.isEmpty()) return ""
        val done = states.count { it.status == SliceStatus.DONE }
        val active = states.any {
            it.status == SliceStatus.RUNNING || it.status == SliceStatus.MERGING ||
                it.status == SliceStatus.QUEUED
        }
        val base = done.toString() + "/" + states.size + " অংশ শেষ"
        return if (active) "⚡ " + base + " — সাব-এজেন্ট চলছে…" else base
    }

    internal fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    internal fun chipBackground(context: Context, status: SliceStatus?): GradientDrawable {
        val surface = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSurfaceVariant,
            ContextCompat.getColor(context, R.color.surface_variant),
        )
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 16).toFloat()
            setColor(surface)
            if (status != null) {
                setStroke(dp(context, 1), statusColor(context, status))
            }
        }
    }

    internal fun onSurfaceColor(context: Context): Int = MaterialColors.getColor(
        context,
        com.google.android.material.R.attr.colorOnSurface,
        ContextCompat.getColor(context, R.color.text_primary),
    )

    internal fun onSurfaceVariantColor(context: Context): Int = MaterialColors.getColor(
        context,
        com.google.android.material.R.attr.colorOnSurfaceVariant,
        ContextCompat.getColor(context, R.color.text_secondary),
    )
}

/**
 * Horizontally scrollable chip strip: coordinator chip first, then one chip
 * per slice. Tap a slice chip for its detail (caller shows the slice list).
 */
class TeamStripView(context: Context) : HorizontalScrollView(context) {

    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(TeamUi.dp(context, 8), TeamUi.dp(context, 6),
            TeamUi.dp(context, 8), TeamUi.dp(context, 6))
    }

    init {
        isHorizontalScrollBarEnabled = false
        addView(row)
    }

    fun render(
        states: List<SliceState>,
        coordinatorRunning: Boolean = true,
        onSliceClick: ((SliceState) -> Unit)? = null,
    ) {
        row.removeAllViews()
        row.addView(chip(
            text = if (coordinatorRunning) "● মূল এজেন্ট" else "✓ মূল এজেন্ট",
            status = if (coordinatorRunning) SliceStatus.RUNNING else SliceStatus.DONE,
            description = if (coordinatorRunning) "মূল এজেন্ট চলছে" else "মূল এজেন্ট শেষ",
            onClick = null,
        ))
        for (state in states) {
            row.addView(chip(
                text = "${TeamUi.statusSymbol(state.status)} ${state.role.labelBn}: ${state.title}",
                status = state.status,
                description = "${state.role.labelBn} ${state.title}, " +
                    TeamUi.statusLabelBn(state.status),
                onClick = onSliceClick?.let { handler -> { handler(state) } },
            ))
        }
        visibility = if (states.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun chip(
        text: String,
        status: SliceStatus,
        description: String,
        onClick: (() -> Unit)?,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(TeamUi.onSurfaceColor(context))
        background = TeamUi.chipBackground(context, status)
        contentDescription = description
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = TeamUi.dp(context, 180)
        setPadding(TeamUi.dp(context, 10), TeamUi.dp(context, 5),
            TeamUi.dp(context, 10), TeamUi.dp(context, 5))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = TeamUi.dp(context, 6) }
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
}

/**
 * Slice list with overall progress header and per-slice Stop. [nowMs] is
 * supplied by the caller so elapsed time ticks locally without DB writes.
 */
class SliceListView(context: Context) : LinearLayout(context) {

    init {
        orientation = VERTICAL
    }

    fun render(
        states: List<SliceState>,
        nowMs: Long = System.currentTimeMillis(),
        onStopSlice: ((String) -> Unit)? = null,
        onSliceClick: ((SliceState) -> Unit)? = null,
    ) {
        removeAllViews()
        visibility = if (states.isEmpty()) View.GONE else View.VISIBLE
        if (states.isEmpty()) return

        // Header: progress text + determinate bar (done / total).
        addView(TextView(context).apply {
            text = TeamUi.progressText(states)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TeamUi.onSurfaceColor(context))
            setPadding(TeamUi.dp(context, 12), TeamUi.dp(context, 8),
                TeamUi.dp(context, 12), TeamUi.dp(context, 2))
        })
        addView(ProgressBar(
            context, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = states.size
            progress = states.count { it.status == SliceStatus.DONE }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply {
                    marginStart = TeamUi.dp(context, 12)
                    marginEnd = TeamUi.dp(context, 12)
                    bottomMargin = TeamUi.dp(context, 6)
                }
        })

        for (state in states) {
            addView(sliceRow(state, nowMs, onStopSlice, onSliceClick))
        }
    }

    private fun sliceRow(
        state: SliceState,
        nowMs: Long,
        onStopSlice: ((String) -> Unit)?,
        onSliceClick: ((SliceState) -> Unit)?,
    ): View {
        val context = context
        val stoppable = state.status == SliceStatus.RUNNING ||
            state.status == SliceStatus.QUEUED

        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(context).apply {
            text = "${TeamUi.statusSymbol(state.status)} ${state.title}"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TeamUi.onSurfaceColor(context))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val meta = buildString {
            append(state.role.labelBn)
            append(" · ").append(TeamUi.statusLabelBn(state.status))
            if (state.startedAtMs != null) {
                append(" · ").append(TeamUi.formatElapsed(state.elapsedMs(nowMs)))
            }
            if (state.filesTotal > 0) {
                append(" · ফাইল ${state.filesDone}/${state.filesTotal}")
            }
            val tokens = state.tokensIn + state.tokensOut
            if (tokens > 0) append(" · $tokens টোকেন")
        }
        texts.addView(TextView(context).apply {
            text = meta
            textSize = 12f
            setTextColor(TeamUi.statusColor(context, state.status))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val detail = state.error ?: state.currentTool?.let { "টুল: $it" }
            ?: state.detail.takeIf { it.isNotBlank() }
        if (detail != null) {
            texts.addView(TextView(context).apply {
                text = detail
                textSize = 12f
                setTextColor(TeamUi.onSurfaceVariantColor(context))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        if (state.status == SliceStatus.RUNNING || state.status == SliceStatus.MERGING) {
            texts.addView(ProgressBar(
                context, null, android.R.attr.progressBarStyleHorizontal,
            ).apply {
                isIndeterminate = state.filesTotal == 0
                if (!isIndeterminate) {
                    max = state.filesTotal
                    progress = state.filesDone.coerceAtMost(state.filesTotal)
                }
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = TeamUi.dp(context, 4) }
            })
        }

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(TeamUi.dp(context, 12), TeamUi.dp(context, 8),
                TeamUi.dp(context, 8), TeamUi.dp(context, 8))
            contentDescription = "${state.role.labelBn} ${state.title}, " +
                TeamUi.statusLabelBn(state.status) +
                (detail?.let { ", $it" } ?: "")
            if (onSliceClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onSliceClick(state) }
            }
        }
        row.addView(texts)
        if (stoppable && onStopSlice != null) {
            row.addView(MaterialButton(
                context, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = "বন্ধ"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                contentDescription = "${state.title} বন্ধ করুন"
                layoutParams = LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = TeamUi.dp(context, 8) }
                setOnClickListener {
                    // Immediate CANCELLING feedback; engine state confirms.
                    isEnabled = false
                    text = "বন্ধ হচ্ছে…"
                    onStopSlice(state.id)
                }
            })
        }
        return row
    }
}
