package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.HealthStore
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyPoolRules
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Usage dashboard (hamburger menu → Usage): per-key and total API
 * usage from the stores the app already keeps.
 *
 * What is real here, and what is honestly unknown:
 *  - Requests used today per key come from [KeyPool.statuses]
 *    (Pacific-day counters, health probes included — the same
 *    counters rotation enforces). Remaining requests are computed
 *    with the exact daily budgets [KeyPool] enforces pre-send:
 *    Gemini 500/day per key/project, so a Gmail group of N project
 *    keys has N×500/day (shown per Gmail under each provider),
 *    Groq 1,000/day and OpenRouter 50/day shared across all keys
 *    of the provider. Custom/Jina keys have no
 *    assumed budget, so their remaining count is unknown.
 *  - Token usage is NOT recorded per key anywhere in the app
 *    (chat/subagent token counts are per-turn, in memory only),
 *    and Gemini/Groq/custom providers report no remaining-token
 *    figure to the app. Those rows say "Unknown" rather than
 *    inventing a number. The one provider-reported remainder is
 *    OpenRouter's remaining credit (USD) from the last API health
 *    check ([HealthEntry.limitRemainingUsd]); it is shown with
 *    its check time, and is unknown until a check reports it.
 *  - Keyless free lanes have no per-user quota figure either;
 *    only their last health verdict counts are shown.
 *
 * Only masked key hints are ever shown — no key value reaches
 * this file. Opened via [UsageUi.show]; the side menu calls it
 * directly when the host wires no `onOpenUsage` hook, so the row
 * is reachable without extra host wiring.
 */
object UsageUi {

    fun show(context: Context) {
        val activity = context as? Activity
        if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
            return
        }
        runCatching { UsageDialog(context).show() }
            .onFailure {
                Toast.makeText(
                    context,
                    "Usage could not be opened.",
                    Toast.LENGTH_SHORT,
                ).show()
            }
    }
}

/** One key's dashboard row (pure; built by [buildUsageReport]). */
internal data class UsageKeyRow(
    val status: KeyStatus,
    /** Requests left in this key's budget scope; null = unknown. */
    val remainingRequests: Int?,
    /** Human scope for [remainingRequests], e.g. "shared by all Groq keys". */
    val remainingScope: String?,
    /** Provider-reported remaining credit (OpenRouter health probe). */
    val limitRemainingUsd: Double?,
    val health: HealthEntry?,
    /** Leasable right now: not disabled/parked and budget not spent. */
    val usableNow: Boolean,
)

/** One provider's totals (pure; built by [buildUsageReport]). */
internal data class UsageProviderTotal(
    val provider: KeyProvider,
    val rows: List<UsageKeyRow>,
    /** Per-Gmail/group totals for this provider. */
    val groups: List<KeyPoolRules.GroupUsage>,
    val usesToday: Int,
    /** Budget left provider-wide; null when no budget is assumed. */
    val remainingRequests: Int?,
    val usableNow: Int,
)

/** Whole-dashboard totals (pure; built by [buildUsageReport]). */
internal data class UsageReport(
    val providers: List<UsageProviderTotal>,
    val totalKeys: Int,
    /** Usable model keys (Jina reader keys excluded). */
    val usableModelKeys: Int,
    val totalUsesToday: Int,
    /**
     * Requests left across providers that HAVE a known budget.
     * Providers with no assumed budget contribute nothing here —
     * see [unknownRemainingProviders] — so this is a floor, never
     * presented as the whole remaining quota.
     */
    val knownRemainingRequests: Int,
    /** Providers with keys but no assumed daily budget. */
    val unknownRemainingProviders: List<KeyProvider>,
    /** Keyless free-lane health entries from the last check. */
    val freeLanes: List<HealthEntry>,
    val healthLastRunMs: Long,
)

/**
 * Whether a key's remaining budget can actually be spent today:
 * disabled keys are never leased — including a pool DISABLED
 * verdict whose store row still reads enabled (no cooldown, so
 * it is not "parked"; [KeyStatus.isUsable] blocks it all the
 * same) — and a daily-limit (RPD) park lasts until the
 * Pacific-midnight reset, so counting either in "requests left
 * today" promised quota rotation would refuse. A per-minute
 * (RPM) park lifts within the day and still counts.
 */
internal fun usageCountsTowardRemaining(
    status: KeyStatus,
    nowMs: Long,
): Boolean = !status.key.disabled &&
    status.limitKind != KeyLimitKind.DISABLED &&
    !(status.isParked(nowMs) &&
        status.limitKind == KeyLimitKind.RPD)

/** Key cards rendered per provider before "show all" (300-key pools). */
internal const val USAGE_KEY_ROW_LIMIT: Int = 15

/** Rows to render for one provider; expanded shows every key. */
internal fun <T> usageRowsToShow(
    rows: List<T>,
    expanded: Boolean,
    limit: Int = USAGE_KEY_ROW_LIMIT,
): List<T> = if (expanded || rows.size <= limit) {
    rows
} else {
    rows.take(limit.coerceAtLeast(0))
}

/**
 * Provider-reported remaining credit, or null when it cannot be
 * shown honestly (slice M): NaN/Infinity/negative values from a
 * corrupt health store or a misbehaving provider rendered as
 * "$NaN" / "$-5.00" before. Zero is a real reported balance.
 * Pure; unit-tested.
 */
internal fun sanitizeLimitRemainingUsd(value: Double?): Double? =
    value?.takeIf { it.isFinite() && it >= 0.0 }

/**
 * Pure aggregation over the existing stores' snapshots, mirroring
 * [KeyPool.acquire]/[KeyPool.hasUsable] budget semantics exactly so
 * the dashboard can never promise requests rotation would refuse:
 * Gemini budget is 500/day per key/project (a Gmail group's
 * remaining is the sum of its keys' remainders), Groq/OpenRouter
 * budgets are shared provider-wide (per-key remaining repeats the
 * shared figure and is labelled as shared — provider totals count
 * it once).
 */
internal fun buildUsageReport(
    statuses: List<KeyStatus>,
    health: HealthSnapshot,
    nowMs: Long,
): UsageReport {
    val healthById = health.entries
        .filter { it.kind == HealthKind.KEY }
        .associateBy { it.id }

    val providers = KeyProvider.entries.mapNotNull { provider ->
        val keys = statuses.filter { it.key.provider == provider }
        if (keys.isEmpty()) return@mapNotNull null
        val totalUses = keys.sumOf { it.usesToday.coerceAtLeast(0) }

        // Budget scope per key + provider-wide remaining.
        // Group remaining is recomputed over keys that can still
        // spend today (see usageCountsTowardRemaining); the raw
        // groupUsage sum includes disabled/daily-parked keys.
        val groups = KeyPoolRules.groupUsage(keys, nowMs).map { raw ->
            // Negative counts from a corrupt store must never render
            // as negative usage (slice M).
            val g = raw.copy(
                keyCount = raw.keyCount.coerceAtLeast(0),
                usableCount = raw.usableCount.coerceAtLeast(0),
                disabledCount = raw.disabledCount.coerceAtLeast(0),
                parkedCount = raw.parkedCount.coerceAtLeast(0),
                usesToday = raw.usesToday.coerceAtLeast(0),
                remainingToday = raw.remainingToday?.coerceAtLeast(0),
            )
            if (provider != KeyProvider.GEMINI) {
                g
            } else {
                g.copy(
                    remainingToday = keys
                        .filter {
                            it.key.group.trim()
                                .equals(g.group, ignoreCase = true) &&
                                usageCountsTowardRemaining(it, nowMs)
                        }
                        .sumOf {
                            (KeyPoolRules.GEMINI_DAILY_BUDGET_PER_KEY -
                                it.usesToday.coerceAtLeast(0))
                                .coerceAtLeast(0)
                        },
                )
            }
        }
        val (remainingByKeyId, providerRemaining, scopeByKeyId) =
            when (provider) {
            KeyProvider.GEMINI -> {
                // Per-key/project remainder; the scope label also
                // carries the whole Gmail group's remainder.
                val groupRemaining = groups.associate {
                    it.group.trim().lowercase(Locale.ROOT) to
                        (it.remainingToday ?: 0)
                }
                val byKey = keys.associate { status ->
                    status.key.id to if (
                        usageCountsTowardRemaining(status, nowMs)
                    ) {
                        (
                            KeyPoolRules.GEMINI_DAILY_BUDGET_PER_KEY -
                                status.usesToday.coerceAtLeast(0)
                            ).coerceAtLeast(0)
                    } else {
                        0
                    }
                }
                val scopes = keys.associate { status ->
                    val label = status.key.group.trim()
                    status.key.id to if (label.isBlank()) {
                        "for this key today"
                    } else {
                        val left = groupRemaining[
                            label.lowercase(Locale.ROOT)
                        ] ?: 0
                        "for this key today; $label group has " +
                            "$left left today"
                    }
                }
                Triple(byKey, byKey.values.sum(), scopes)
            }
            KeyProvider.GROQ, KeyProvider.OPENROUTER -> {
                val budget = if (provider == KeyProvider.GROQ) {
                    KeyPoolRules.GROQ_DAILY_BUDGET_SHARED
                } else {
                    KeyPoolRules.OPENROUTER_DAILY_BUDGET_SHARED
                }
                val sharedLeft = (budget - totalUses).coerceAtLeast(0)
                val anySpendable = keys.any {
                    usageCountsTowardRemaining(it, nowMs)
                }
                val remaining = if (anySpendable) sharedLeft else 0
                Triple(
                    keys.associate { status ->
                        status.key.id to if (
                            usageCountsTowardRemaining(status, nowMs)
                        ) {
                            remaining
                        } else {
                            0
                        }
                    },
                    remaining,
                    keys.associate {
                        it.key.id to
                            "shared by all ${provider.displayName} " +
                            "keys today"
                    },
                )
            }
            // No assumed budget: remaining is unknown, not zero.
            KeyProvider.CUSTOM, KeyProvider.JINA ->
                Triple(
                    emptyMap<String, Int>(),
                    null,
                    emptyMap<String, String>(),
                )
        }

        val rows = keys
            .sortedWith(
                compareByDescending<KeyStatus> { it.usesToday }
                    .thenBy { it.key.group.lowercase(Locale.ROOT) }
                    .thenBy { it.key.label.lowercase(Locale.ROOT) }
                    .thenBy { it.key.id },
            )
            .map { status ->
                val remaining = remainingByKeyId[status.key.id]
                UsageKeyRow(
                    status = status,
                    remainingRequests = remaining,
                    remainingScope = scopeByKeyId[status.key.id],
                    limitRemainingUsd = sanitizeLimitRemainingUsd(
                        healthById[status.key.id]?.limitRemainingUsd,
                    ),
                    health = healthById[status.key.id],
                    usableNow = status.isUsable(nowMs) &&
                        (remaining == null || remaining > 0),
                )
            }
        UsageProviderTotal(
            provider = provider,
            rows = rows,
            groups = groups,
            usesToday = totalUses,
            remainingRequests = providerRemaining,
            usableNow = rows.count { it.usableNow },
        )
    }

    return UsageReport(
        providers = providers,
        totalKeys = statuses.size,
        usableModelKeys = providers
            .filter { it.provider != KeyProvider.JINA }
            .sumOf { it.usableNow },
        totalUsesToday = providers.sumOf { it.usesToday },
        knownRemainingRequests =
            providers.sumOf { it.remainingRequests ?: 0 },
        unknownRemainingProviders = providers
            .filter { it.remainingRequests == null }
            .map { it.provider },
        freeLanes = health.entries.filter { it.kind == HealthKind.LANE },
        healthLastRunMs = maxOf(
            health.lastRunAtMs, health.checkedAtMs,
        ).coerceAtLeast(0L),
    )
}

private class UsageDialog(private val context: Context) {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "usage-dashboard").apply { isDaemon = true }
    }
    private var dialog: AlertDialog? = null
    private var loading = false
    private var lastReport: UsageReport? = null
    private val expandedProviders = mutableSetOf<KeyProvider>()

    private fun color(resId: Int): Int = ContextCompat.getColor(context, resId)
    private val textPrimary get() = color(R.color.text_primary)
    private val textSecondary get() = color(R.color.text_secondary)
    private val surfaceContainer get() = color(R.color.surface_container)
    private val success get() = color(R.color.success)
    private val warning get() = color(R.color.warning)
    private val error get() = color(R.color.error)

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(8))
    }

    fun show() {
        val scroll = ScrollView(context).apply { addView(content) }
        dialog = AlertDialog.Builder(context)
            .setTitle("Usage")
            .setView(scroll)
            .setPositiveButton("Refresh", null)
            .setNegativeButton("Close", null)
            .setOnDismissListener { executor.shutdown() }
            .show()
        // Refresh reloads in place instead of dismissing.
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener { load() }
        load()
    }

    /** statuses() decrypts every key: always off the main thread. */
    private fun load() {
        if (loading) return
        loading = true
        renderLoading()
        executor.execute {
            val result = runCatching {
                val pool = KeyPool(appContext, KeyStore(appContext))
                buildUsageReport(
                    statuses = pool.statuses(),
                    health = HealthStore(appContext).load(),
                    nowMs = System.currentTimeMillis(),
                )
            }
            mainHandler.post {
                loading = false
                if (dialog?.isShowing != true) return@post
                result.fold(
                    onSuccess = { render(it) },
                    onFailure = { renderError() },
                )
            }
        }
    }

    private fun renderLoading() {
        content.removeAllViews()
        content.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(ProgressBar(context))
                addView(
                    label("Loading usage…", 14f, textSecondary).apply {
                        setPaddingRelative(dp(12), 0, 0, 0)
                    },
                )
            },
        )
    }

    private fun renderError() {
        content.removeAllViews()
        content.addView(
            label(
                "Usage could not be loaded. Your keys are unchanged — " +
                    "tap Refresh to try again.",
                14f,
                textPrimary,
            ),
        )
    }

    private fun render(report: UsageReport) {
        lastReport = report
        content.removeAllViews()
        val now = System.currentTimeMillis()

        content.addView(
            label(
                "Requests are counted for today (Pacific day — the " +
                    "daily limit resets at midnight Pacific). Token " +
                    "totals are not recorded per key, so they show " +
                    "as Unknown unless the provider itself reports a " +
                    "remaining balance.",
                13f,
                textSecondary,
            ),
            matchWrap(),
        )

        // ---- Grand total card -------------------------------------
        val knownLeft = if (report.providers.any {
                it.remainingRequests != null
            }
        ) {
            fmt(report.knownRemainingRequests)
        } else {
            "Unknown"
        }
        val unknownNote = if (report.unknownRemainingProviders.isEmpty()) {
            ""
        } else {
            " (+ unknown for " + report.unknownRemainingProviders
                .joinToString(", ") { it.displayName } + ")"
        }
        content.addView(
            card(
                title = "Total",
                lines = listOf(
                    "Keys: ${report.totalKeys}  •  " +
                        "Usable now: ${report.usableModelKeys}",
                    "Requests used today: ${fmt(report.totalUsesToday)}",
                    "Usable requests left today: $knownLeft$unknownNote" +
                        " (disabled / daily-limited keys excluded)",
                    "Token usage / remaining: Unknown " +
                        "(not reported per key — see each key below)",
                ),
                titleColor = color(R.color.primary),
            ),
            matchWrap(topDp = 12),
        )

        if (report.totalKeys == 0) {
            content.addView(
                label(
                    "No API keys saved yet — add keys from the Keys " +
                        "screen. Until then, free lanes are used and " +
                        "their token usage is unknown.",
                    14f,
                    textPrimary,
                ),
                matchWrap(topDp = 14),
            )
        }

        // ---- Per-provider + per-key -------------------------------
        for (providerTotal in report.providers) {
            content.addView(
                label(
                    "${providerTotal.provider.displayName} — " +
                        "${providerTotal.rows.size} key(s), " +
                        "${fmt(providerTotal.usesToday)} used today, " +
                        if (providerTotal.remainingRequests != null) {
                            "${fmt(providerTotal.remainingRequests)} left today"
                        } else {
                            "remaining unknown (no assumed daily limit)"
                        },
                    15f,
                    textPrimary,
                    bold = true,
                ),
                matchWrap(topDp = 18),
            )
            // Per-Gmail totals: the at-a-glance view of a 300+-key
            // pool (which Gmail is spent, which still has quota).
            val labelledGroups = providerTotal.groups.filter {
                it.group.isNotBlank()
            }
            if (labelledGroups.isNotEmpty()) {
                val lines = providerTotal.groups.joinToString("\n") { g ->
                    val name = g.group.ifBlank { "No Gmail/group" }
                    val left = g.remainingToday?.let {
                        ", ${fmt(it)} left today"
                    } ?: ""
                    val parked = if (g.parkedCount > 0) {
                        ", ${g.parkedCount} waiting"
                    } else {
                        ""
                    }
                    val disabled = if (g.disabledCount > 0) {
                        ", ${g.disabledCount} disabled"
                    } else {
                        ""
                    }
                    "$name — ${g.keyCount} key(s), " +
                        "${g.usableCount} usable, " +
                        "${fmt(g.usesToday)} used today$left" +
                        "$parked$disabled"
                }
                content.addView(
                    label(lines, 13f, textSecondary),
                    matchWrap(topDp = 4),
                )
            }
            // A 200-300 key pool must not build 300 cards into one
            // ScrollView: first rows + an explicit show-all tap.
            val expanded =
                providerTotal.provider in expandedProviders
            for (row in usageRowsToShow(providerTotal.rows, expanded)) {
                content.addView(keyCard(row, now), matchWrap(topDp = 8))
            }
            if (providerTotal.rows.size > USAGE_KEY_ROW_LIMIT) {
                val hidden = providerTotal.rows.size -
                    USAGE_KEY_ROW_LIMIT
                content.addView(
                    label(
                        if (expanded) {
                            "Show fewer keys"
                        } else {
                            "Show all ${providerTotal.rows.size} keys" +
                                " ($hidden more)"
                        },
                        14f,
                        color(R.color.primary),
                        bold = true,
                    ).apply {
                        gravity = android.view.Gravity.CENTER
                        minimumHeight = dp(48)
                        isClickable = true
                        isFocusable = true
                        contentDescription = text
                        setOnClickListener {
                            if (expanded) {
                                expandedProviders.remove(
                                    providerTotal.provider,
                                )
                            } else {
                                expandedProviders.add(
                                    providerTotal.provider,
                                )
                            }
                            lastReport?.let { render(it) }
                        }
                    },
                    matchWrap(topDp = 6),
                )
            }
        }

        // ---- Free lanes -------------------------------------------
        content.addView(
            label("Free lanes (no key needed)", 15f, textPrimary, bold = true),
            matchWrap(topDp = 18),
        )
        content.addView(
            label(freeLaneLine(report), 13f, textSecondary),
            matchWrap(topDp = 4),
        )
    }

    private fun keyCard(row: UsageKeyRow, nowMs: Long): View {
        val key = row.status.key
        val name = buildString {
            append(key.masked)
            if (key.label.isNotBlank()) append("  •  ").append(key.label)
            if (key.group.isNotBlank()) append("  •  ").append(key.group)
        }
        val remainingLine = if (row.remainingRequests != null) {
            "Requests left today: ${fmt(row.remainingRequests)}" +
                (row.remainingScope?.let { " ($it)" } ?: "")
        } else {
            "Requests left today: Unknown (no assumed daily limit)"
        }
        val tokenLine = when {
            row.limitRemainingUsd != null ->
                "Remaining credit: $" +
                    "%.2f".format(Locale.US, row.limitRemainingUsd) +
                    " (reported by OpenRouter" +
                    (row.health?.checkedAtMs?.takeIf { it > 0L }
                        ?.let { ", checked ${formatTime(it)}" } ?: "") +
                    ")  •  Token total: Unknown"
            key.provider == KeyProvider.OPENROUTER ->
                "Token usage / remaining credit: Unknown — run the " +
                    "API health check and OpenRouter can report it"
            key.provider == KeyProvider.JINA ->
                "Token usage / remaining: Unknown (reader key, " +
                    "not a model key)"
            else ->
                "Token usage / remaining: Unknown — " +
                    "${key.provider.displayName} does not report it " +
                    "to the app"
        }
        val lines = mutableListOf(
            "Used today: ${fmt(row.status.usesToday)} request(s)",
            remainingLine,
            tokenLine,
            statusLine(row, nowMs),
        )
        if (row.status.lastUsedAtMs > 0L) {
            lines += "Last used: ${formatTime(row.status.lastUsedAtMs)}"
        }
        return card(
            title = name,
            lines = lines,
            titleColor = when {
                key.disabled ||
                    row.status.limitKind == KeyLimitKind.DISABLED -> error
                row.usableNow -> success
                else -> warning
            },
        )
    }

    private fun statusLine(row: UsageKeyRow, nowMs: Long): String {
        val status = row.status
        val base = when {
            status.key.disabled ||
                status.limitKind == KeyLimitKind.DISABLED ->
                "Status: Disabled (will not be used)"
            status.isParked(nowMs) -> when (status.limitKind) {
                KeyLimitKind.RPD ->
                    "Status: Daily limit reached — back " +
                        formatTime(status.cooldownUntilMs)
                KeyLimitKind.RPM ->
                    "Status: Rate-limited — back " +
                        formatTime(status.cooldownUntilMs)
                else ->
                    "Status: Paused after an error — back " +
                        formatTime(status.cooldownUntilMs)
            }
            row.remainingRequests == 0 ->
                "Status: Today's budget is used up"
            else -> "Status: Usable now"
        }
        val health = row.health ?: return "$base  •  Health: not checked yet"
        val healthLabel = when (health.status) {
            HealthStatus.OK -> "OK"
            HealthStatus.QUOTA_429 ->
                if (health.dailyQuota) "daily limit" else "rate-limited"
            HealthStatus.DEAD_401 -> "key not accepted"
            HealthStatus.FORBIDDEN_403 -> "permission denied"
            HealthStatus.SERVER_5XX -> "server problem"
            HealthStatus.TIMEOUT -> "timed out"
            HealthStatus.NETWORK -> "unreachable"
            HealthStatus.UNKNOWN -> "unknown"
            HealthStatus.UNCHECKABLE -> "cannot be checked"
            HealthStatus.NOT_CHECKED -> "not checked yet"
        }
        val checked = health.checkedAtMs.takeIf { it > 0L }
            ?.let { " (${formatTime(it)})" } ?: ""
        return "$base  •  Health: $healthLabel$checked"
    }

    private fun freeLaneLine(report: UsageReport): String {
        if (report.freeLanes.isEmpty()) {
            return "Not checked yet. Token usage / remaining for " +
                "free lanes: Unknown — they report no per-user quota."
        }
        val ok = report.freeLanes.count { it.status == HealthStatus.OK }
        val limited = report.freeLanes.count {
            it.status == HealthStatus.QUOTA_429
        }
        val problems = report.freeLanes.count {
            it.status != HealthStatus.OK &&
                it.status != HealthStatus.QUOTA_429 &&
                it.status != HealthStatus.NOT_CHECKED &&
                it.status != HealthStatus.UNCHECKABLE
        }
        val checked = report.healthLastRunMs.takeIf { it > 0L }
            ?.let { " Last check: ${formatTime(it)}." } ?: ""
        return "${report.freeLanes.size} lane(s): $ok OK, " +
            "$limited rate-limited, $problems with problems.$checked " +
            "Token usage / remaining: Unknown — free lanes report " +
            "no per-user quota."
    }

    // ------------------------------------------------------------ views

    private fun card(
        title: String,
        lines: List<String>,
        titleColor: Int,
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(surfaceContainer)
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(label(title, 14f, titleColor, bold = true))
        for (line in lines) {
            addView(
                label(line, 13f, textSecondary),
                matchWrap(topDp = 3),
            )
        }
    }

    private fun label(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun fmt(value: Int): String =
        String.format(Locale.US, "%,d", value.coerceAtLeast(0))

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("dd MMM, HH:mm", Locale.US).format(Date(ms))

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun matchWrap(topDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topDp) }
}
