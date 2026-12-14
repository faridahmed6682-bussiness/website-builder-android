package com.farid.websitebuilder.health

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
        HealthDialogFragment().show(fragmentManager, "wba_health")
    }
}

class HealthDialogFragment : DialogFragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = HealthPanel(requireContext(), lifecycleScope).root

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
}

private class HealthPanel(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext: Context = context.applicationContext
    private val store = HealthStore(appContext)
    private val checker = ApiHealthChecker(appContext)

    private val summaryText: TextView
    private val progressText: TextView
    private val recheckButton: Button
    private val listContainer: LinearLayout

    val root: View
    private var running = false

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
                14f,
            ),
            matchWrap(topMargin = dp(8)),
        )

        summaryText = text(context, "", 14f)
        column.addView(summaryText, matchWrap(topMargin = dp(12)))

        recheckButton = Button(context).apply {
            text = "Check again"
            setOnClickListener { runCheck(manual = true) }
        }
        column.addView(recheckButton, matchWrap(topMargin = dp(8)))

        progressText = text(context, "", 13f)
        column.addView(progressText, matchWrap(topMargin = dp(4)))

        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(listContainer, matchWrap(topMargin = dp(8)))

        root = ScrollView(context).apply { addView(column) }

        val snapshot = store.load()
        render(snapshot)
        if (ApiHealthChecker.isStale(snapshot, System.currentTimeMillis())) {
            runCheck(manual = false)
        }
    }

    /**
     * [manual] (button) forces dead/parked/disabled keys to be probed
     * too; the stale-on-open auto-check respects the dead-key throttle
     * and per-run cap. Overlapping runs never double-probe — the
     * checker returns `alreadyRunning` and we just show the snapshot.
     */
    private fun runCheck(manual: Boolean) {
        if (running) return
        running = true
        recheckButton.isEnabled = false
        recheckButton.text = "Checking…"
        progressText.text = "Starting…"
        scope.launch {
            try {
                val result = checker.checkAll(force = manual) { done, total, entry ->
                    progressText.text =
                        "Checking: $done/$total — ${entry.providerName} " +
                            entry.maskedLabel
                }
                render(result.snapshot)
                progressText.text = buildString {
                    if (result.alreadyRunning) {
                        append("Another check is already running — results will appear here when it finishes.")
                    } else {
                        append("Check complete: " + result.probed + " checked.")
                    }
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
                running = false
                recheckButton.isEnabled = true
                recheckButton.text = "Check again"
            }
        }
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
                "Total problems: ${snapshot.problemCount}"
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

    private fun entryRow(context: Context, entry: HealthEntry, nowMs: Long): View {
        val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val title = buildString {
            append(entry.providerName)
            if (entry.kind == HealthKind.KEY) {
                append("  ").append(entry.maskedLabel)
                if (entry.group.isNotBlank()) append("  •  Group: ").append(entry.group)
            }
        }
        row.addView(text(context, title, 15f, bold = true))
        row.addView(text(context, statusLine(entry, nowMs), 13f))
        return row
    }

    private fun statusLine(entry: HealthEntry, nowMs: Long): String {
        val parts = mutableListOf(statusLabel(entry))
        entry.httpStatus?.let { parts += "HTTP $it" }
        if (entry.checkedAtMs > 0L) {
            parts += "Response ${entry.latencyMs} ms"
            parts += "Checked ${formatTime(entry.checkedAtMs)}"
        }
        entry.modelCount?.let { parts += "Models: $it" }
        entry.limitRemainingUsd?.let {
            parts += "Remaining balance \$${"%.2f".format(Locale.US, it)}"
        }
        if (entry.disabled && entry.status == HealthStatus.OK) {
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

    private fun text(
        context: Context,
        value: String,
        sizeSp: Float,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        textSize = sizeSp
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { this.topMargin = topMargin }
}
