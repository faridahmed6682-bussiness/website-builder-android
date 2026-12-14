package com.farid.websitebuilder.health

import java.time.Instant
import java.time.ZoneId
import java.util.Base64

/**
 * Self API-check: shared models + classification (pure, JVM-testable).
 *
 * What a check proves — and what it does not:
 * a models-list (or OpenRouter auth/key) probe proves the key is accepted
 * and the endpoint is reachable, and surfaces a 429 when the provider
 * returns one. It does NOT prove remaining generation quota: Gemini's
 * models list does not consume RPD, so a key parked for daily quota by
 * [com.farid.websitebuilder.keys.KeyPool] can still probe OK. Quota truth
 * stays with KeyPool's counters and the Router's real-call outcomes; this
 * slice only adds validity/reachability plus lane skipping.
 *
 * No type in this file ever carries a key value, a response body, or an
 * error message — only masked hints, status codes and timings — so a
 * snapshot is safe to persist, display and include in a bug report.
 */

enum class HealthStatus {
    /** Probe succeeded (HTTP 2xx). */
    OK,

    /** HTTP 429 — rate limit / quota. See [HealthEntry.dailyQuota]. */
    QUOTA_429,

    /** HTTP 401, or Gemini's 400 API_KEY_INVALID: the key is dead. */
    DEAD_401,

    /** HTTP 403 — key/lane refused (permission, region, abuse gate). */
    FORBIDDEN_403,

    /** HTTP 5xx — provider-side failure. */
    SERVER_5XX,

    /** No response inside the probe timeout. */
    TIMEOUT,

    /** Transport failure (DNS, connection reset, TLS, offline). */
    NETWORK,

    /** Unexpected HTTP status, or a 2xx with an empty model list. */
    UNKNOWN,

    /** No known probe endpoint (custom keys). Never probed. */
    UNCHECKABLE,

    /** Present in the pool/lane list but not probed yet. */
    NOT_CHECKED,
}

enum class HealthKind { KEY, LANE }

/**
 * One checked key or keyless lane. [id] is the KeyStore key id
 * (`key-<sha256 prefix>`) for keys, or `lane:<providerId>` for lanes —
 * the same lane id shape the Router parks on. [maskedLabel] is the
 * first-4 hint + bullets for keys, the provider display name for lanes.
 */
data class HealthEntry(
    val id: String,
    val kind: HealthKind,
    val providerId: String,
    val providerName: String,
    val maskedLabel: String,
    /** Gmail/account group label for keys; blank for lanes. */
    val group: String = "",
    val status: HealthStatus = HealthStatus.NOT_CHECKED,
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
    /** Models returned by the probe, when it was a models list. */
    val modelCount: Int? = null,
    /** 429 looked like a daily (RPD) limit, not per-minute. */
    val dailyQuota: Boolean = false,
    /** OpenRouter auth/key `limit_remaining` (USD), when reported. */
    val limitRemainingUsd: Double? = null,
    /** Key was disabled in the store at check time (manual or 401). */
    val disabled: Boolean = false,
    val checkedAtMs: Long = 0L,
    /**
     * Auto-skip deadline: while `now < skipUntilMs` the Router hook
     * should not try this lane/key. 0 = do not skip.
     */
    val skipUntilMs: Long = 0L,
) {
    fun isSkipped(nowMs: Long): Boolean = skipUntilMs > nowMs

    companion object {
        fun laneId(providerId: String): String = "lane:$providerId"
    }
}

/** A whole check run (merged across partial runs; entries keep own times). */
data class HealthSnapshot(
    val entries: List<HealthEntry> = emptyList(),
    /** When the most recent run started; 0 = never checked. */
    val checkedAtMs: Long = 0L,
) {
    fun entry(id: String): HealthEntry? = entries.firstOrNull { it.id == id }

    /** Keyless lanes the Router should skip right now. */
    fun skippedLaneIds(nowMs: Long): Set<String> = entries
        .filter { it.kind == HealthKind.LANE && it.isSkipped(nowMs) }
        .map { it.providerId }
        .toSet()

    /** Own keys the Router/KeySource should skip right now. */
    fun skippedKeyIds(nowMs: Long): Set<String> = entries
        .filter { it.kind == HealthKind.KEY && it.isSkipped(nowMs) }
        .map { it.id }
        .toSet()

    val okCount: Int get() = entries.count { it.status == HealthStatus.OK }
    val quotaCount: Int get() = entries.count { it.status == HealthStatus.QUOTA_429 }
    val deadCount: Int get() = entries.count { it.status == HealthStatus.DEAD_401 }
    val problemCount: Int
        get() = entries.count {
            it.status != HealthStatus.OK &&
                it.status != HealthStatus.NOT_CHECKED &&
                it.status != HealthStatus.UNCHECKABLE
        }
}

/**
 * Classification + skip-window rules. Pure: the probe layer supplies the
 * HTTP status / transport kind and a *scrubbed, in-memory-only* error
 * snippet for the daily-vs-minute and invalid-key marker checks; the
 * snippet is never stored on the entry.
 */
object HealthClassifier {

    // Skip windows. A models-endpoint verdict does not prove the chat
    // endpoint is dead, so no lane window may strand a lane for long:
    // the Router must also fail open when every candidate is skipped
    // (net slice), and these windows are the second line of defence.
    // Lane DEAD is capped at 1 h (rechecks run every 6 h and a real-call
    // 401 parks 15 min in Router; the old 24 h window could strand a
    // lane whose models path merely started auth-gating).
    const val LANE_AUTH_SKIP_MS = 15 * 60_000L // mirrors Router KEYLESS_AUTH_PARK
    const val LANE_DEAD_SKIP_MS = 60 * 60_000L
    const val LANE_ERROR_SKIP_MS = 10 * 60_000L // 5xx / timeout / network
    const val QUOTA_MIN_SKIP_MS = 5 * 60_000L
    const val QUOTA_MAX_SKIP_MS = 60 * 60_000L
    // Key windows mirror the KeyPool park that applyKeyVerdict actually
    // sets (403 parks 15 min there). Key verdicts with no pool feedback
    // (transient 5xx/timeout/network, DEAD = disabled in the store)
    // persist NO skip window: an unconsulted window is misleading state.
    const val KEY_FORBIDDEN_SKIP_MS = 15 * 60_000L

    // Gemini reports a bad key as 400 API_KEY_INVALID (see Wiring's
    // recording interceptor, which applies the same rule to real calls).
    private val INVALID_KEY_MARKERS = listOf(
        "api_key_invalid", "api key not valid", "invalid api key",
        "incorrect api key", "invalid_api_key",
    )

    // Strong daily markers only. Bare "daily"/"rpd" substrings matched
    // incidental mentions (docs URLs, "daily limit is X; retry in 60s")
    // and parked keys to Pacific midnight on a per-minute 429.
    private val DAILY_MARKERS = listOf(
        "per_day", "per day", "requests per day",
        "quota exceeded for metric", "generaterequestsperday",
        "daily quota exceeded", "daily limit exceeded",
    )

    fun isDailyQuota(httpStatus: Int?, retryAfterSec: Long?, errorSnippet: String?): Boolean {
        if (httpStatus != 429) return false
        // A concrete Retry-After decides alone: small means per-minute
        // whatever the body mentions; over an hour means daily-scale.
        if (retryAfterSec != null) return retryAfterSec > 3600
        val text = errorSnippet ?: return false
        return DAILY_MARKERS.any { text.contains(it, ignoreCase = true) }
    }

    fun isInvalidKey400(httpStatus: Int?, errorSnippet: String?): Boolean {
        if (httpStatus != 400) return false
        val text = errorSnippet ?: return false
        return INVALID_KEY_MARKERS.any { text.contains(it, ignoreCase = true) }
    }

    /**
     * @param httpStatus null when no HTTP response arrived.
     * @param timedOut transport failure was a socket/call timeout.
     * @param modelCount models in a 2xx list; null when not a list probe
     *   (OpenRouter auth/key) or the body did not parse.
     */
    fun classify(
        httpStatus: Int?,
        errorSnippet: String? = null,
        timedOut: Boolean = false,
        modelCount: Int? = null,
    ): HealthStatus = when {
        httpStatus == null ->
            if (timedOut) HealthStatus.TIMEOUT else HealthStatus.NETWORK
        httpStatus in 200..299 ->
            // A discovery lane with zero models has nothing to call.
            if (modelCount == 0) HealthStatus.UNKNOWN else HealthStatus.OK
        httpStatus == 401 || isInvalidKey400(httpStatus, errorSnippet) ->
            HealthStatus.DEAD_401
        httpStatus == 403 -> HealthStatus.FORBIDDEN_403
        httpStatus == 429 -> HealthStatus.QUOTA_429
        httpStatus >= 500 -> HealthStatus.SERVER_5XX
        else -> HealthStatus.UNKNOWN
    }

    /**
     * Auto-skip deadline for a verdict. UNKNOWN (e.g. a 404 models path —
     * an endpoint-shape problem, not proof the lane is dead) and OK never
     * skip; the Router's own discovery/failure parks cover those.
     */
    fun skipUntilMs(
        status: HealthStatus,
        kind: HealthKind,
        nowMs: Long,
        retryAfterSec: Long? = null,
        dailyQuota: Boolean = false,
    ): Long = when (status) {
        HealthStatus.OK,
        HealthStatus.UNKNOWN,
        HealthStatus.UNCHECKABLE,
        HealthStatus.NOT_CHECKED -> 0L

        // Lane: capped at 1 h (see constants). Key: the store disables
        // it, which is the real mechanism — no window to persist.
        HealthStatus.DEAD_401 -> if (kind == HealthKind.LANE) {
            nowMs + LANE_DEAD_SKIP_MS
        } else {
            0L
        }

        HealthStatus.QUOTA_429 -> if (dailyQuota) {
            nextPacificMidnightMs(nowMs)
        } else {
            nowMs + ((retryAfterSec ?: 0L) * 1000L)
                .coerceIn(QUOTA_MIN_SKIP_MS, QUOTA_MAX_SKIP_MS)
        }

        HealthStatus.FORBIDDEN_403 -> nowMs + if (kind == HealthKind.LANE) {
            LANE_AUTH_SKIP_MS
        } else {
            KEY_FORBIDDEN_SKIP_MS
        }

        // Transient key verdicts get no pool park, so no window either.
        HealthStatus.SERVER_5XX,
        HealthStatus.TIMEOUT,
        HealthStatus.NETWORK -> if (kind == HealthKind.LANE) {
            nowMs + LANE_ERROR_SKIP_MS
        } else {
            0L
        }
    }

    private val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

    /** RPD resets at midnight Pacific (same rule as Router/KeyPool). */
    fun nextPacificMidnightMs(nowMs: Long): Long =
        Instant.ofEpochMilli(nowMs).atZone(PACIFIC)
            .toLocalDate().plusDays(1).atStartOfDay(PACIFIC)
            .toInstant().toEpochMilli()
}

/**
 * Snapshot codec: one line per entry, pipe-separated, free-text fields
 * Base64url (same approach as keys/KeyCodec) so a group label can never
 * corrupt a record. Pure and unit-testable; no org.json.
 *
 * Line: v1|id|kind|providerId|providerName|maskedLabel|group|status|
 *       httpStatus|latencyMs|modelCount|dailyQuota|limitRemainingUsd|
 *       disabled|checkedAtMs|skipUntilMs   (text fields Base64url,
 *       empty numeric = null)
 */
internal object HealthCodec {
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()

    private fun enc(s: String): String =
        encoder.encodeToString(s.toByteArray(Charsets.UTF_8))

    private fun dec(s: String): String =
        String(decoder.decode(s), Charsets.UTF_8)

    fun encode(snapshot: HealthSnapshot): String = buildString {
        append("v1|").append(snapshot.checkedAtMs)
        for (e in snapshot.entries) {
            append('\n')
            append(
                listOf(
                    "v1",
                    enc(e.id),
                    e.kind.name,
                    enc(e.providerId),
                    enc(e.providerName),
                    enc(e.maskedLabel),
                    enc(e.group),
                    e.status.name,
                    e.httpStatus?.toString().orEmpty(),
                    e.latencyMs.toString(),
                    e.modelCount?.toString().orEmpty(),
                    if (e.dailyQuota) "1" else "0",
                    e.limitRemainingUsd?.toString().orEmpty(),
                    if (e.disabled) "1" else "0",
                    e.checkedAtMs.toString(),
                    e.skipUntilMs.toString(),
                ).joinToString("|"),
            )
        }
    }

    /** Tolerant: a corrupt line is dropped, never crashes the caller. */
    fun decode(text: String?): HealthSnapshot {
        if (text.isNullOrBlank()) return HealthSnapshot()
        val lines = text.split('\n')
        val header = lines.first().split("|")
        if (header.size != 2 || header[0] != "v1") return HealthSnapshot()
        val checkedAt = header[1].toLongOrNull() ?: 0L
        val entries = lines.drop(1).mapNotNull { decodeEntry(it) }
        return HealthSnapshot(entries = entries, checkedAtMs = checkedAt)
    }

    private fun decodeEntry(line: String): HealthEntry? = runCatching {
        val p = line.split("|")
        if (p.size != 16 || p[0] != "v1") return null
        HealthEntry(
            id = dec(p[1]),
            kind = HealthKind.valueOf(p[2]),
            providerId = dec(p[3]),
            providerName = dec(p[4]),
            maskedLabel = dec(p[5]),
            group = dec(p[6]),
            status = HealthStatus.valueOf(p[7]),
            httpStatus = p[8].toIntOrNull(),
            latencyMs = p[9].toLong(),
            modelCount = p[10].toIntOrNull(),
            dailyQuota = p[11] == "1",
            limitRemainingUsd = p[12].toDoubleOrNull(),
            disabled = p[13] == "1",
            checkedAtMs = p[14].toLong(),
            skipUntilMs = p[15].toLong(),
        )
    }.getOrNull()
}
