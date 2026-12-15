package com.farid.websitebuilder.health

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * API health status screen: English, built in code like the Keys screen
 * so this slice needs no layout resources.
 *
 * Shows the last stored snapshot immediately, auto-rechecks when it is
 * stale (never checked, or older than the 6-hour worker period), and
 * offers a manual recheck button with live progress. Only masked key
 * hints are ever shown — the full key never reaches this file.
 *
 * Opened via `HealthUi.showDialog(supportFragmentManager)`; opening
 * it also arms the periodic worker (idempotent).
 */
object HealthUi {
    fun showDialog(fragmentManager: FragmentManager) {
        // Double-tap must not stack two dialogs (two panels, the
        // second stuck on alreadyRunning), and showing after
        // onSaveInstanceState throws IllegalStateException.
        if (fragmentManager.isStateSaved) return
        if (fragmentManager.findFragmentByTag("wba_health") != null) return
        HealthDialogFragment().show(fragmentManager, "wba_health")
    }
}

class HealthDialogFragment : DialogFragment() {
    private var panel: HealthPanel? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = HealthPanel(requireContext()).also { panel = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // viewLifecycleOwner, NOT the fragment's lifecycleScope:
        // on rotation the old view is destroyed while the fragment
        // lives on, and a fragment-scoped check kept updating the
        // detached panel while the new panel only saw
        // alreadyRunning and never refreshed.
        panel?.start(viewLifecycleOwner.lifecycleScope)
    }

    override fun onDestroyView() {
        panel = null
        super.onDestroyView()
    }

    override fun onStart() {
        super.onStart()
        // Fixed 90%-of-screen height, not WRAP_CONTENT: with a
        // 200-300 key pool the ScrollView measured its full content
        // height, the dialog grew past the screen, and the list
        // could not actually be scrolled.
        val height = (resources.displayMetrics.heightPixels * 0.9f).toInt()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            height,
        )
    }
}

private class HealthPanel(context: Context) {
    private val uiContext: Context = context
    private val appContext: Context = context.applicationContext
    private val store = HealthStore(appContext)
    private val checker = ApiHealthChecker(appContext)

    private val summaryText: TextView
    private val progressText: TextView
    private val recheckButton: Button
    private val listContainer: LinearLayout

    val root: View
    private var scope: CoroutineScope? = null
    private var running = false
    private var polling = false
    private var checkJob: Job? = null
    // Generation guard: a cancelled poll's finally must not reset
    // the state of the manual check that replaced it.
    private var runGeneration = 0

    init {
        // Self-arm the periodic check (idempotent) even before the
        // App.onCreate hook is wired by the coordinator.
        HealthScheduler.schedule(appContext)

        val pad = dp(16)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        column.addView(text(context, "API Health Check", 20f, bold = true))
        column.addView(
            text(
                context,
                "All your keys and free lanes are checked automatically " +
                    "(once every 6 hours, and whenever you tap the button here). Dead or " +
                    "rate-limited lanes are temporarily skipped. " +
                    "A check only requests the model list — no response is " +
                    "generated; even so, each check counts toward that key's usage " +
                    "for today, so limit tracking stays accurate.",
                13f,
                colorRes = R.color.text_secondary,
            ),
            matchWrap(topMargin = dp(6)),
        )

        summaryText = text(context, "", 14f).apply {
            background = cardDrawable(R.color.surface_container, R.color.outline_variant, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setLineSpacing(0f, 1.25f)
        }
        column.addView(summaryText, matchWrap(topMargin = dp(12)))

        recheckButton = Button(context).apply {
            text = "Check again"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            minimumHeight = dp(48)
            setTextColor(color(R.color.on_primary))
            background = cardDrawable(R.color.primary, R.color.primary, 12)
            // Enabled once the stored snapshot has loaded, so a
            // tap cannot race the initial render.
            isEnabled = false
            setOnClickListener {
                if (polling) {
                    // Waiting on another run: a tap means "retry
                    // now" — cancel the poll and probe directly
                    // (the other run may have finished, or died
                    // without stamping a snapshot).
                    checkJob?.cancel()
                    polling = false
                    running = false
                }
                runCheck(manual = true)
            }
        }
        column.addView(recheckButton, matchWrap(topMargin = dp(10)))

        progressText = text(context, "", 13f, colorRes = R.color.text_secondary)
        column.addView(progressText, matchWrap(topMargin = dp(6)))

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(listContainer, matchWrap(topMargin = dp(8)))

        root = ScrollView(context).apply { addView(column) }
        summaryText.text = "Loading…"
    }

    /**
     * Bind to the view lifecycle and load the stored snapshot.
     * The load (encrypted-prefs decrypt + decode of up to ~300
     * entries) runs on IO: doing it in init blocked the main
     * thread on every dialog open.
     */
    fun start(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) { store.load() }
            render(snapshot)
            recheckButton.isEnabled = true
            if (ApiHealthChecker.isStale(
                    snapshot, System.currentTimeMillis(),
                )
            ) {
                runCheck(manual = false)
            }
        }
    }

    /**
     * [manual] (button) forces dead/parked/disabled keys to be probed
     * too; the stale-on-open auto-check respects the dead-key throttle
     * and per-run cap. Overlapping runs never double-probe — the
     * checker returns `alreadyRunning` and we just show the snapshot.
     */
    private fun runCheck(manual: Boolean) {
        val scope = scope ?: return
        if (running) return
        running = true
        val generation = ++runGeneration
        recheckButton.isEnabled = false
        recheckButton.text = "Checking…"
        progressText.text = "Starting…"
        checkJob = scope.launch {
            try {
                val result = checker.checkAll(force = manual) { done, total, entry ->
                    progressText.text =
                        "Checking: $done/$total — ${entry.providerName} " +
                            entry.maskedLabel
                }
                render(result.snapshot)
                if (result.alreadyRunning) {
                    // Another run (worker / startup lanes / previous
                    // view) holds the checker. The old text promised
                    // "results will appear here" but nothing ever
                    // reloaded the snapshot. Poll until that run's
                    // save lands, bounded by the checker's own
                    // 8-minute run budget plus slack.
                    polling = true
                    recheckButton.isEnabled = true
                    recheckButton.text = "Check again"
                    progressText.text =
                        "Another check is already running — waiting for it to finish…"
                    val landed = pollForOtherRun(result.snapshot)
                    progressText.text = if (landed) {
                        "Check complete."
                    } else {
                        "The other check is taking unusually long. " +
                            "Tap Check again to retry."
                    }
                } else {
                    progressText.text = buildString {
                        append("Check complete: " + result.probed + " checked.")
                        if (result.partial) {
                            append(" The check stopped early due to the time limit; the rest will be checked next time.")
                        }
                        if (result.deferredKeys > 0) {
                            append(
                                " Remaining keys to check next time: ${result.deferredKeys} " +
                                    "(they are not all checked at once).",
                            )
                        }
                        if (result.skippedKeys > 0) {
                            append(
                                " Keys skipped in this check because they are " +
                                    "rate-limited/disabled: ${result.skippedKeys}.",
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Screen closed mid-check: partial results were saved.
                throw e
            } catch (e: Exception) {
                progressText.text = "The check could not be completed. Try again."
                Toast.makeText(
                    appContext,
                    "The check could not be completed. Try again.",
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                if (generation == runGeneration) {
                    running = false
                    polling = false
                    recheckButton.isEnabled = true
                    recheckButton.text = "Check again"
                }
            }
        }
    }

    /**
     * Wait for the in-flight run's save to land in the store.
     * Completion is detected by the snapshot stamp or any entry's
     * checked-at advancing past [baseline] (a lanes-only run over a
     * snapshot with key verdicts earns no lastRun stamp, but its
     * lane entries still advance). Returns false on timeout — e.g.
     * the other run probed nothing new, so nothing ever changes.
     */
    private suspend fun pollForOtherRun(baseline: HealthSnapshot): Boolean {
        fun stamp(snapshot: HealthSnapshot): Long = maxOf(
            snapshot.lastRunAtMs,
            snapshot.checkedAtMs,
            snapshot.entries.maxOfOrNull { it.checkedAtMs } ?: 0L,
        )
        val baselineStamp = stamp(baseline)
        val deadlineMs = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadlineMs) {
            delay(POLL_INTERVAL_MS)
            val snapshot = withContext(Dispatchers.IO) { store.load() }
            if (stamp(snapshot) > baselineStamp) {
                render(snapshot)
                return true
            }
        }
        return false
    }

    private fun render(snapshot: HealthSnapshot) {
        val context = listContainer.context
        val now = System.currentTimeMillis()
        // Last RUN, not last full sweep (M-3): a cap-deferred run
        // over a large pool is a real check.
        val lastRunMs = maxOf(snapshot.lastRunAtMs, snapshot.checkedAtMs)
        summaryText.text = if (lastRunMs == 0L) {
            "No check has run yet."
        } else {
            "Last check: ${formatTime(lastRunMs)} " +
                "(${relativeTime(lastRunMs, now)})\n" +
                "✅ OK: ${snapshot.okCount}  •  " +
                "⚠️ Rate-limited: ${snapshot.quotaCount}  •  " +
                "❌ Dead: ${snapshot.deadCount}  •  " +
                "Total problems: ${snapshot.problemCount}" +
                notCheckedSuffix(snapshot)
        }

        listContainer.removeAllViews()
        val keys = snapshot.entries.filter { it.kind == HealthKind.KEY }
        val lanes = snapshot.entries.filter { it.kind == HealthKind.LANE }

        listContainer.addView(
            text(context, "Your Keys", 16f, bold = true),
            matchWrap(topMargin = dp(12)),
        )
        if (keys.isEmpty()) {
            listContainer.addView(
                text(
                    context,
                    "No keys saved yet — add keys from the Keys screen. " +
                        "Without keys, free lanes will be used.",
                    14f,
                ),
                matchWrap(topMargin = dp(8)),
            )
        } else {
            for (entry in keys) {
                listContainer.addView(entryRow(context, entry, now), matchWrap(topMargin = dp(12)))
            }
        }

        listContainer.addView(
            text(context, "Free lanes (no key needed)", 16f, bold = true),
            matchWrap(topMargin = dp(20)),
        )
        if (lanes.isEmpty()) {
            listContainer.addView(
                text(context, "Not checked yet.", 14f),
                matchWrap(topMargin = dp(8)),
            )
        } else {
            for (entry in lanes) {
                listContainer.addView(entryRow(context, entry, now), matchWrap(topMargin = dp(12)))
            }
        }
    }

    private fun notCheckedSuffix(snapshot: HealthSnapshot): String {
        val count = snapshot.entries.count {
            it.status == HealthStatus.NOT_CHECKED ||
                it.status == HealthStatus.UNCHECKABLE
        }
        return if (count > 0) "\n— Not checked: $count" else ""
    }

    private fun entryRow(context: Context, entry: HealthEntry, nowMs: Long): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(R.color.surface, R.color.outline_variant, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val title = buildString {
            append(entry.providerName)
            if (entry.kind == HealthKind.KEY) {
                append("  ").append(entry.maskedLabel)
                if (entry.group.isNotBlank()) append("  •  Group: ").append(entry.group)
            }
        }
        val statusColor = when (entry.status) {
            HealthStatus.OK -> R.color.success
            HealthStatus.DEAD_401, HealthStatus.FORBIDDEN_403 -> R.color.error
            HealthStatus.QUOTA_429, HealthStatus.SERVER_5XX, HealthStatus.TIMEOUT, HealthStatus.NETWORK -> R.color.warning
            else -> R.color.text_secondary
        }
        row.addView(text(context, title, 15f, bold = true))
        row.addView(
            text(context, statusLine(entry, nowMs), 13f, colorRes = statusColor),
            matchWrap(topMargin = dp(4)),
        )
        return row
    }

    private fun statusLine(entry: HealthEntry, nowMs: Long): String {
        val parts = mutableListOf(statusLabel(entry))
        entry.httpStatus?.let { parts += "HTTP $it" }
        // Latency only when a probe actually ran: UNCHECKABLE keys
        // carry a checked-at stamp with latency 0, which rendered
        // as a fake "Response 0 ms".
        if (entry.httpStatus != null) {
            parts += "Response ${entry.latencyMs} ms"
        }
        if (entry.checkedAtMs > 0L &&
            entry.status != HealthStatus.UNCHECKABLE
        ) {
            parts += "Checked ${formatTime(entry.checkedAtMs)}"
        }
        entry.modelCount?.let { parts += "Models: $it" }
        entry.limitRemainingUsd?.let {
            parts += "Remaining balance \$${"%.2f".format(Locale.US, it)}"
        }
        if (entry.disabled && entry.status != HealthStatus.DEAD_401) {
            // Not only on OK: a manually disabled key that probed
            // quota/forbidden still will not be used, and the row
            // must say so. DEAD already says it via the status.
            parts += "Key is disabled (it will not be used unless you enable it)"
        }
        if (entry.isSkipped(nowMs)) {
            parts += "Temporarily skipped until ${formatTime(entry.skipUntilMs)}"
        }
        return parts.joinToString("  •  ")
    }

    private fun statusLabel(entry: HealthEntry): String = when (entry.status) {
        HealthStatus.OK -> "✅ OK"
        HealthStatus.QUOTA_429 ->
            if (entry.dailyQuota) {
                "⚠️ Daily limit reached"
            } else {
                "⚠️ Rate-limited (should recover soon)"
            }
        HealthStatus.DEAD_401 -> "❌ Key not accepted — dead/invalid key"
        HealthStatus.FORBIDDEN_403 -> "❌ Permission denied"
        HealthStatus.SERVER_5XX -> "⚠️ Server problem"
        HealthStatus.TIMEOUT -> "⚠️ No response (timed out)"
        HealthStatus.NETWORK -> "⚠️ Could not reach the internet"
        HealthStatus.UNKNOWN -> "❔ Unknown"
        HealthStatus.UNCHECKABLE -> "— This key cannot be checked"
        HealthStatus.NOT_CHECKED -> "— Not checked yet"
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("dd MMM, HH:mm", Locale.US).format(Date(ms))

    private fun relativeTime(thenMs: Long, nowMs: Long): String {
        val minutes = (nowMs - thenMs).coerceAtLeast(0) / 60_000L
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "$minutes min ago"
            minutes < 24 * 60 -> "${minutes / 60} hr ago"
            else -> "${minutes / (24 * 60)} d ago"
        }
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(uiContext, resId)

    private fun cardDrawable(
        fillColorRes: Int,
        strokeColorRes: Int,
        radiusDp: Int,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color(fillColorRes))
        setStroke(dp(1), color(strokeColorRes))
    }

    private fun text(
        context: Context,
        value: String,
        sizeSp: Float,
        bold: Boolean = false,
        colorRes: Int? = null,
    ): TextView = TextView(context).apply {
        text = value
        textSize = sizeSp
        setTextColor(ContextCompat.getColor(context, colorRes ?: R.color.text_primary))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { this.topMargin = topMargin }

    private companion object {
        // Checker run budget is 8 min; poll a little past it.
        const val POLL_TIMEOUT_MS = 9 * 60_000L
        const val POLL_INTERVAL_MS = 5_000L
    }
}
