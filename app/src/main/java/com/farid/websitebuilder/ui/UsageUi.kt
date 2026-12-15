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
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.usage.UsageAggregation
import com.farid.websitebuilder.usage.UsageSnapshot
import com.farid.websitebuilder.usage.UsageStore
import com.farid.websitebuilder.usage.UsageTotals
import com.farid.websitebuilder.usage.aggregateUsage
import com.farid.websitebuilder.usage.sanitizeUsageId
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
 *  - Token usage today (slice S10, hardened in F10) comes from
 *    the encrypted usage store the Router records every chat
 *    attempt into: per provider (site-free decoded to its
 *    upstream lane), per model and per key, scoped to the
 *    current account (another account's buckets quarantine,
 *    never merge or show), with a coverage figure (recorded
 *    chat attempts that reported tokens / recorded chat
 *    attempts made). Only chat attempts are recorded — health
 *    probes, discovery and live-call turns are not — so the
 *    totals are always a floor for all usage and are labelled
 *    "recorded chat attempts" as such; below 100% coverage,
 *    with partial token reports, or with attempts dropped at
 *    the storage cap, they are a floor even for chat usage. A
 *    corrupt usage blob reads Unknown and is left untouched.
 *  - Remaining tokens are still "Unknown": no provider
 *    reports a remaining-token figure to the app, and a
 *    remainder is never invented from the usage totals. The
 *    one provider-reported remainder is OpenRouter's remaining
 *    credit (USD) from the last API health check
 *    ([HealthEntry.limitRemainingUsd]); it is shown with its
 *    check time, and is unknown until a check reports it.
 *  - Remaining requests are estimates from the assumed daily
 *    budgets above and are labelled "Estimated" — a provider
 *    on a different tier may allow more or fewer.
 *  - Keyless free lanes have no per-user quota figure either;
 *    their recorded tokens show with the other providers and
 *    their remaining quota stays unknown.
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
    /** Recorded tokens today for this key; null if none recorded. */
    val tokens: UsageTotals? = null,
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
    /** Recorded tokens today on this provider's keys. */
    val tokens: UsageTotals? = null,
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
    /**
     * Recorded tokens today grouped per provider/model/key
     * (all lanes, keyless included); null when no usage
     * snapshot was supplied to the report builder.
     */
    val tokenUsage: UsageAggregation? = null,
    /** The encrypted usage store could not be read: tokens unknown. */
    val tokenLoadFailed: Boolean = false,
    /** The stored usage blob is corrupt (left untouched). */
    val tokenCorrupt: Boolean = false,
    /**
     * Recorded chat attempts today evicted at the storage cap;
     * their tokens are missing, so totals are a floor.
     */
    val tokenDroppedAttempts: Long = 0L,
    /** Dropped attempts may exist beyond the surviving tally. */
    val tokenDroppedUnknown: Boolean = false,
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

/** Model rows rendered per provider in the tokens section. */
internal const val TOKEN_MODEL_ROW_LIMIT: Int = 15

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

/** Thousands-separated count; negatives render as zero. Pure. */
internal fun formatUsageCount(value: Long): String =
    String.format(Locale.US, "%,d", value.coerceAtLeast(0L))

/**
 * One totals row as a dashboard line, e.g.
 * "12,300 recorded-chat tokens today (10,000 in / 2,300 out) •
 * reported by 8/10 recorded chat attempts (80% coverage —
 * totals are a floor)". Only Router chat attempts are recorded,
 * so even at 100% coverage the line stays a floor for all
 * usage (health probes, discovery and live-call turns are not
 * recorded) and says so. Remaining tokens are never part of
 * this line: they are Unknown and labelled separately.
 * Pure; unit-tested.
 */
internal fun usageTokenLine(totals: UsageTotals): String {
    val base = "${formatUsageCount(totals.totalTokens)} " +
        "recorded-chat tokens today " +
        "(${formatUsageCount(totals.promptTokens)} in / " +
        "${formatUsageCount(totals.completionTokens)} out)"
    val coverage = totals.coveragePercent
        ?: return "$base — a floor for all usage: only chat " +
            "attempts are recorded, and none are recorded yet"
    val reported = "reported by " +
        "${formatUsageCount(totals.reportedAttempts)}/" +
        "${formatUsageCount(totals.attempts)} recorded chat " +
        "attempts ($coverage% coverage"
    val partial = if (totals.partialAttempts > 0L) {
        "; ${formatUsageCount(totals.partialAttempts)} reported " +
            "only partial token counts"
    } else {
        ""
    }
    return when {
        totals.isComplete ->
            "$base • $reported of recorded chat attempts — " +
                "still a floor for all usage: health checks " +
                "and other non-chat sends are not recorded)"
        totals.unreportedAttempts > 0L ->
            "$base • $reported$partial — totals are a floor, " +
                "some recorded chat attempts reported no tokens)"
        else ->
            "$base • $reported$partial — totals are a floor)"
    }
}

/**
 * Display name for a recorded provider id: own-key/keyless
 * providers by their config name, decoded site-free lanes by
 * their lane name ("Z.ai (free)"), anything else as-is. Pure.
 */
internal fun usageProviderLabel(providerId: String): String =
    Providers.byId(providerId)?.displayName
        ?: Providers.serverFreeLanes
            .firstOrNull { it.first == providerId }?.second
        // Raw fallback ids are untrusted text: safe charset only.
        ?: sanitizeUsageId(providerId, 64).ifBlank { "unknown" }

/**
 * Display name for a recorded model row. A site-free row whose
 * upstream model was never reported keeps its `free:<lane>` id,
 * labelled with the lane name; a blank model is honestly
 * "(model not reported)". Pure.
 */
internal fun usageModelLabel(providerId: String, model: String): String {
    // Stored models are already charset-restricted; sanitise
    // again so a hand-built or legacy row cannot smuggle bidi
    // or control characters into the dashboard.
    val safeModel = sanitizeUsageId(model, 256)
    return when {
        safeModel.isBlank() -> "(model not reported)"
        safeModel.startsWith("free:") ->
            Providers.modelLabel(Providers.SITE_FREE.id, safeModel)
        else -> Providers.modelLabel(providerId, safeModel)
    }
}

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
    tokenUsage: UsageSnapshot? = null,
): UsageReport {
    val tokenAggregation = tokenUsage
        ?.takeUnless { it.loadFailed }
        ?.let { aggregateUsage(it.buckets) }
    val tokensByKeyId = tokenAggregation?.byKey
        ?.associate { it.keyId to it.totals }
        ?: emptyMap()
    val tokensByProviderId = tokenAggregation?.byProvider
        ?.associate { it.providerId to it.totals }
        ?: emptyMap()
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
                    tokens = tokensByKeyId[status.key.id],
                )
            }
        UsageProviderTotal(
            provider = provider,
            rows = rows,
            groups = groups,
            usesToday = totalUses,
            remainingRequests = providerRemaining,
            usableNow = rows.count { it.usableNow },
            tokens = tokensByProviderId[provider.id],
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
        tokenUsage = tokenAggregation,
        tokenLoadFailed = tokenUsage?.loadFailed == true,
        tokenCorrupt = tokenUsage?.corrupt == true,
        tokenDroppedAttempts = tokenUsage?.droppedAttempts ?: 0L,
        tokenDroppedUnknown = tokenUsage?.droppedUnknown == true,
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
    private val surface get() = color(R.color.surface)
    private val surfaceContainer get() = color(R.color.surface_container)
    private val outlineVariant get() = color(R.color.outline_variant)
    private val primaryContainer get() = color(R.color.primary_container)
    private val onPrimaryContainer get() = color(R.color.on_primary_container)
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
                val nowMs = System.currentTimeMillis()
                buildUsageReport(
                    statuses = pool.statuses(),
                    health = HealthStore(appContext).load(),
                    nowMs = nowMs,
                    tokenUsage = UsageStore(appContext)
                        .loadToday(nowMs),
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
                "Requests and tokens are counted for today " +
                    "(Pacific day — daily limits reset at midnight " +
                    "Pacific), for the current account only. " +
                    "Token totals cover recorded chat attempts " +
                    "only — health checks, model discovery and " +
                    "live-call turns are not recorded — so they " +
                    "are a floor for all usage. Remaining " +
                    "requests are estimates from the daily " +
                    "limits the app assumes; remaining tokens " +
                    "are Unknown — no provider reports them " +
                    "to the app.",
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
                    "Estimated usable requests left today: " +
                        "$knownLeft$unknownNote (estimate from " +
                        "assumed daily limits; disabled / " +
                        "daily-limited keys excluded)",
                    totalTokenLine(report),
                    "Remaining tokens: Unknown (no provider " +
                        "reports a remaining-token figure)",
                ),
                titleColor = color(R.color.primary),
            ),
            matchWrap(topDp = 12),
        )

        if (report.totalKeys == 0) {
            content.addView(
                label(
                    "No API keys saved yet — add keys from the Keys " +
                        "screen. Until then, free lanes are used; " +
                        "their recorded chat tokens show below and " +
                        "their remaining quota is unknown.",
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
                            "estimated " +
                                "${fmt(providerTotal.remainingRequests)} " +
                                "left today"
                        } else {
                            "remaining unknown (no assumed daily limit)"
                        },
                    15f,
                    textPrimary,
                    bold = true,
                ),
                matchWrap(topDp = 18),
            )
            providerTotal.tokens?.let { tokens ->
                content.addView(
                    label(
                        usageTokenLine(tokens) +
                            "  •  Remaining tokens: Unknown",
                        13f,
                        textSecondary,
                    ),
                    matchWrap(topDp = 4),
                )
            }
            // Per-Gmail totals: the at-a-glance view of a 300+-key
            // pool (which Gmail is spent, which still has quota).
            val labelledGroups = providerTotal.groups.filter {
                it.group.isNotBlank()
            }
            if (labelledGroups.isNotEmpty()) {
                val lines = providerTotal.groups.joinToString("\n") { g ->
                    val name = g.group.ifBlank { "No Gmail/group" }
                    val left = g.remainingToday?.let {
                        ", estimated ${fmt(it)} left today"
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
                        13f,
                        onPrimaryContainer,
                        bold = true,
                    ).apply {
                        gravity = android.view.Gravity.CENTER
                        minimumHeight = dp(48)
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(12).toFloat()
                            setColor(primaryContainer)
                        }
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
                    matchWrap(topDp = 8),
                )
            }
        }

        // ---- Tokens by provider / model ---------------------------
        content.addView(
            label(
                "Recorded chat tokens today by provider and model",
                15f, textPrimary, bold = true,
            ),
            matchWrap(topDp = 18),
        )
        content.addView(
            label(tokenSectionText(report), 13f, textSecondary),
            matchWrap(topDp = 4),
        )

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

    private fun totalTokenLine(report: UsageReport): String {
        val droppedNote = when {
            report.tokenDroppedAttempts > 0L ->
                " • ${formatUsageCount(report.tokenDroppedAttempts)} " +
                    "recorded chat attempt(s) were evicted at " +
                    "the storage cap, so totals are a floor"
            report.tokenDroppedUnknown ->
                " • some earlier recorded chat attempts may " +
                    "have been dropped at the storage cap, so " +
                    "totals are a floor"
            else -> ""
        }
        return when {
            report.tokenCorrupt ->
                "Recorded chat tokens today: Unknown (the " +
                    "recorded usage history is corrupt and was " +
                    "left untouched)"
            report.tokenLoadFailed ->
                "Recorded chat tokens today: Unknown (usage " +
                    "history could not be read)"
            report.tokenUsage == null ->
                "Recorded chat tokens today: Unknown (not loaded)"
            report.tokenUsage.total.attempts == 0L ->
                "Recorded chat tokens today: none recorded " +
                    "yet — a floor for all usage, non-chat " +
                    "sends are not recorded$droppedNote"
            else -> usageTokenLine(report.tokenUsage.total) +
                droppedNote
        }
    }

    /**
     * Per-provider rows with their per-model rows indented
     * under them (capped per provider so a discovery lane's
     * rotating models cannot flood the dialog).
     */
    private fun tokenSectionText(report: UsageReport): String {
        if (report.tokenCorrupt) {
            return "Unknown — the recorded usage history is " +
                "corrupt and was left untouched. Remaining " +
                "tokens: Unknown."
        }
        if (report.tokenLoadFailed) {
            return "Unknown — the recorded usage history could " +
                "not be read. Remaining tokens: Unknown."
        }
        val aggregation = report.tokenUsage
            ?: return "Unknown — token usage was not loaded. " +
                "Remaining tokens: Unknown."
        if (aggregation.byProvider.isEmpty()) {
            return "No chat attempts recorded yet today. " +
                "Tokens are recorded as the app makes chat " +
                "requests and are a floor for all usage; " +
                "remaining tokens stay Unknown." +
                droppedNote(report)
        }
        return buildString {
            for (providerRow in aggregation.byProvider) {
                append(usageProviderLabel(providerRow.providerId))
                append(" — ")
                append(usageTokenLine(providerRow.totals))
                append('\n')
                val models = aggregation.byModel.filter {
                    it.providerId == providerRow.providerId
                }
                for (modelRow in models.take(TOKEN_MODEL_ROW_LIMIT)) {
                    append("    ")
                    append(
                        usageModelLabel(
                            modelRow.providerId,
                            modelRow.model ?: "",
                        ),
                    )
                    append(" — ")
                    append(usageTokenLine(modelRow.totals))
                    append('\n')
                }
                if (models.size > TOKEN_MODEL_ROW_LIMIT) {
                    append("    …and ")
                    append(models.size - TOKEN_MODEL_ROW_LIMIT)
                    append(" more model(s)\n")
                }
            }
            append("Remaining tokens: Unknown for every provider.")
            append(droppedNote(report))
        }.trimEnd()
    }

    /** Storage-cap loss note for the token sections. */
    private fun droppedNote(report: UsageReport): String = when {
        report.tokenDroppedAttempts > 0L ->
            "\n${formatUsageCount(report.tokenDroppedAttempts)} " +
                "recorded chat attempt(s) were evicted at the " +
                "storage cap; their tokens are missing, so " +
                "these totals are a floor."
        report.tokenDroppedUnknown ->
            "\nSome earlier recorded chat attempts may have " +
                "been dropped at the storage cap, so these " +
                "totals are a floor."
        else -> ""
    }

    private fun keyCard(row: UsageKeyRow, nowMs: Long): View {
        val key = row.status.key
        val name = buildString {
            append(key.masked)
            if (key.label.isNotBlank()) append("  •  ").append(key.label)
            if (key.group.isNotBlank()) append("  •  ").append(key.group)
        }
        val remainingLine = if (row.remainingRequests != null) {
            "Estimated requests left today: " +
                fmt(row.remainingRequests) +
                (row.remainingScope?.let { " ($it)" } ?: "") +
                " — estimate from the assumed daily limit"
        } else {
            "Estimated requests left today: Unknown " +
                "(no assumed daily limit)"
        }
        val tokenLine = when {
            key.provider == KeyProvider.JINA ->
                "Recorded chat tokens today: not recorded " +
                    "(reader key, not a model key)  •  " +
                    "Remaining: Unknown"
            row.tokens != null ->
                usageTokenLine(row.tokens) +
                    "  •  Remaining tokens: Unknown"
            else ->
                "Recorded chat tokens today: none recorded " +
                    "yet on this key — a floor for all usage" +
                    "  •  Remaining tokens: Unknown"
        }
        val lines = mutableListOf(
            "Used today: ${fmt(row.status.usesToday)} request(s)",
            remainingLine,
            tokenLine,
        )
        if (row.limitRemainingUsd != null) {
            lines += "Remaining credit: $" +
                "%.2f".format(Locale.US, row.limitRemainingUsd) +
                " (reported by OpenRouter" +
                (row.health?.checkedAtMs?.takeIf { it > 0L }
                    ?.let { ", checked ${formatTime(it)}" } ?: "") +
                ")"
        } else if (key.provider == KeyProvider.OPENROUTER) {
            lines += "Remaining credit: Unknown — run the API " +
                "health check and OpenRouter can report it"
        }
        lines += statusLine(row, nowMs)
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
            return "Not checked yet. Recorded free-lane chat " +
                "tokens show above; remaining quota: Unknown " +
                "— free lanes report no per-user quota."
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
            "Recorded free-lane chat tokens show above; " +
            "remaining quota: Unknown — free lanes report " +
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
            cornerRadius = dp(14).toFloat()
            setColor(surface)
            setStroke(dp(1), outlineVariant)
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addView(label(title, 14f, titleColor, bold = true))
        for (line in lines) {
            addView(
                label(line, 13f, textSecondary),
                matchWrap(topDp = 4),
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
