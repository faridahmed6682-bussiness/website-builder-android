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
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * API health status screen: Bengali, built in code like the Keys screen
 * so this slice needs no layout resources.
 *
 * Shows the last stored snapshot immediately, auto-rechecks when it is
 * stale (never checked, or older than the 6-hour worker period), and
 * offers a manual recheck button with live progress. Only masked key
 * hints are ever shown — the full key never reaches this file.
 *
 * COORDINATOR HOOK: open it next to the Keys screen, e.g.
 * `HealthUi.showDialog(supportFragmentManager)` from a drawer/button, or
 * host [HealthUi.newFragment] in a tab. Opening it also arms the
 * periodic worker, but App.onCreate should still call
 * `HealthScheduler.schedule(context)` so checks run even if the user
 * never opens this screen.
 */
object HealthUi {
    fun newFragment(): Fragment = HealthFragment()

    fun showDialog(fragmentManager: FragmentManager) {
        HealthDialogFragment().show(fragmentManager, "wba_health")
    }
}

class HealthFragment : Fragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = HealthPanel(requireContext(), lifecycleScope).root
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

        column.addView(text(context, "API স্বাস্থ্য পরীক্ষা", 20f, bold = true))
        column.addView(
            text(
                context,
                "আপনার সব কী আর ফ্রি লেন ঠিক আছে কিনা নিজে নিজে পরীক্ষা করা হয় " +
                    "(প্রতি ৬ ঘণ্টায় একবার, আর এখানে বোতাম টিপলেই)। মৃত বা " +
                    "লিমিটে আটকে থাকা লেন সাময়িকভাবে বাদ দিয়ে চলা হয়। " +
                    "পরীক্ষায় শুধু মডেলের তালিকা চাওয়া হয় — কোনো উত্তর তৈরি " +
                    "হয় না, তাই quota খরচ হয় না বললেই চলে।",
                14f,
            ),
            matchWrap(topMargin = dp(8)),
        )

        summaryText = text(context, "", 14f)
        column.addView(summaryText, matchWrap(topMargin = dp(12)))

        recheckButton = Button(context).apply {
            text = "আবার পরীক্ষা করুন"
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
        recheckButton.text = "পরীক্ষা চলছে…"
        progressText.text = "শুরু হচ্ছে…"
        scope.launch {
            try {
                val result = checker.checkAll(force = manual) { done, total, entry ->
                    progressText.text =
                        "পরীক্ষা চলছে: $done/$total — ${entry.providerName} " +
                            entry.maskedLabel
                }
                render(result.snapshot)
                progressText.text = buildString {
                    if (result.alreadyRunning) {
                        append("আরেকটি পরীক্ষা ইতিমধ্যে চলছে — শেষ হলে ফল এখানে দেখা যাবে।")
                    } else {
                        append("পরীক্ষা শেষ: " + result.probed + "টি দেখা হয়েছে।")
                    }
                    if (result.partial) {
                        append(" সময়সীমার কারণে পরীক্ষা মাঝপথে থেমেছে; বাকিটা পরের পরীক্ষায় হবে।")
                    }
                    if (result.deferredKeys > 0) {
                        append(
                            " বাকি ${result.deferredKeys}টি কী পরের পরীক্ষায় " +
                                "দেখা হবে (একবারে সবগুলোতে চাপ দেওয়া হয় না)।",
                        )
                    }
                }
            } catch (e: CancellationException) {
                // Screen closed mid-check: partial results were saved.
                throw e
            } catch (e: Exception) {
                progressText.text = "পরীক্ষা শেষ করা যায়নি। আবার চেষ্টা করুন।"
                Toast.makeText(
                    appContext,
                    "পরীক্ষা শেষ করা যায়নি। আবার চেষ্টা করুন।",
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                running = false
                recheckButton.isEnabled = true
                recheckButton.text = "আবার পরীক্ষা করুন"
            }
        }
    }

    private fun render(snapshot: HealthSnapshot) {
        val context = listContainer.context
        val now = System.currentTimeMillis()
        summaryText.text = if (snapshot.checkedAtMs == 0L) {
            "এখনো কোনো পরীক্ষা হয়নি।"
        } else {
            "শেষ পরীক্ষা: ${formatTime(snapshot.checkedAtMs)} " +
                "(${relativeBn(snapshot.checkedAtMs, now)})\n" +
                "✅ ঠিক আছে ${snapshot.okCount}টি  •  " +
                "⚠️ লিমিটে ${snapshot.quotaCount}টি  •  " +
                "❌ মৃত ${snapshot.deadCount}টি  •  " +
                "সমস্যা মোট ${snapshot.problemCount}টি"
        }

        listContainer.removeAllViews()
        val keys = snapshot.entries.filter { it.kind == HealthKind.KEY }
        val lanes = snapshot.entries.filter { it.kind == HealthKind.LANE }

        listContainer.addView(
            text(context, "আপনার কী", 16f, bold = true),
            matchWrap(topMargin = dp(12)),
        )
        if (keys.isEmpty()) {
            listContainer.addView(
                text(
                    context,
                    "এখনো কোনো কী রাখা হয়নি — Keys পর্দা থেকে কী যোগ করুন। " +
                        "কী ছাড়া ফ্রি লেন দিয়েই চলবে।",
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
            text(context, "ফ্রি লেন (কী ছাড়া)", 16f, bold = true),
            matchWrap(topMargin = dp(20)),
        )
        if (lanes.isEmpty()) {
            listContainer.addView(
                text(context, "এখনো পরীক্ষা হয়নি।", 14f),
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
                if (entry.group.isNotBlank()) append("  •  গ্রুপ: ").append(entry.group)
            }
        }
        row.addView(text(context, title, 15f, bold = true))
        row.addView(text(context, statusLine(entry, nowMs), 13f))
        return row
    }

    private fun statusLine(entry: HealthEntry, nowMs: Long): String {
        val parts = mutableListOf(statusLabelBn(entry))
        entry.httpStatus?.let { parts += "HTTP $it" }
        if (entry.checkedAtMs > 0L) {
            parts += "সাড়া ${entry.latencyMs} ms"
            parts += "দেখা হয়েছে ${formatTime(entry.checkedAtMs)}"
        }
        entry.modelCount?.let { parts += "মডেল ${it}টি" }
        entry.limitRemainingUsd?.let {
            parts += "বাকি ব্যালান্স \$${"%.2f".format(Locale.US, it)}"
        }
        if (entry.disabled && entry.status == HealthStatus.OK) {
            parts += "কীটি বন্ধ রাখা আছে (নিজে চালু না করলে ব্যবহার হবে না)"
        }
        if (entry.isSkipped(nowMs)) {
            parts += "সাময়িক বাদ দেওয়া হচ্ছে ${formatTime(entry.skipUntilMs)} পর্যন্ত"
        }
        return parts.joinToString("  •  ")
    }

    private fun statusLabelBn(entry: HealthEntry): String = when (entry.status) {
        HealthStatus.OK -> "✅ ঠিক আছে"
        HealthStatus.QUOTA_429 ->
            if (entry.dailyQuota) {
                "⚠️ দৈনিক লিমিট শেষ"
            } else {
                "⚠️ লিমিটে আটকে আছে (কিছুক্ষণ পর ঠিক হবে)"
            }
        HealthStatus.DEAD_401 -> "❌ কী গ্রহণ করা হয়নি — মৃত/ভুল কী"
        HealthStatus.FORBIDDEN_403 -> "❌ অনুমতি মেলেনি"
        HealthStatus.SERVER_5XX -> "⚠️ সার্ভারের সমস্যা"
        HealthStatus.TIMEOUT -> "⚠️ সাড়া মেলেনি (সময় শেষ)"
        HealthStatus.NETWORK -> "⚠️ ইন্টারনেটে পৌঁছানো যায়নি"
        HealthStatus.UNKNOWN -> "❔ বোঝা যায়নি"
        HealthStatus.UNCHECKABLE -> "— এই কী পরীক্ষা করা যায় না"
        HealthStatus.NOT_CHECKED -> "— এখনো পরীক্ষা হয়নি"
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()).format(Date(ms))

    private fun relativeBn(thenMs: Long, nowMs: Long): String {
        val minutes = (nowMs - thenMs).coerceAtLeast(0) / 60_000L
        return when {
            minutes < 1 -> "এইমাত্র"
            minutes < 60 -> "$minutes মিনিট আগে"
            minutes < 24 * 60 -> "${minutes / 60} ঘণ্টা আগে"
            else -> "${minutes / (24 * 60)} দিন আগে"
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
