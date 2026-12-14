package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.ui.buildUsageReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Usage dashboard aggregation ([buildUsageReport]): remaining
 * requests must mirror KeyPool's enforced budgets (Gemini per
 * key/project, summed per Gmail group; Groq/OpenRouter shared),
 * unknown-budget providers stay
 * unknown (never zero), and provider-reported credit is carried
 * through from the health snapshot. Fixtures are masked hints
 * only — no key values anywhere.
 */
class UsageDashboardTest {

    private val now = 1_800_000_000_000L

    private fun status(
        id: String,
        provider: KeyProvider,
        usesToday: Int,
        group: String = "",
        disabled: Boolean = false,
        cooldownUntilMs: Long = 0L,
        limitKind: KeyLimitKind = KeyLimitKind.NONE,
    ): KeyStatus = KeyStatus(
        key = MaskedKey(
            id = id,
            provider = provider,
            hint = "hint",
            group = group,
            label = "",
            addedAtMs = 1L,
            disabled = disabled,
        ),
        usesToday = usesToday,
        cooldownUntilMs = cooldownUntilMs,
        limitKind = limitKind,
        lastUsedAtMs = 0L,
    )

    @Test
    fun `gemini remaining is per key, summed per gmail group`() {
        val report = buildUsageReport(
            statuses = listOf(
                status("g1", KeyProvider.GEMINI, usesToday = 120, group = "Gmail1"),
                status("g2", KeyProvider.GEMINI, usesToday = 30, group = "gmail1"),
                status("g3", KeyProvider.GEMINI, usesToday = 500),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        val gemini = report.providers.single()
        // Per key/project: g1 has 380 left, g2 has 470 left; the
        // Gmail1 group (2 project keys, 1,000/day) has 850 left.
        val byId = gemini.rows.associateBy { it.status.key.id }
        assertEquals(380, byId.getValue("g1").remainingRequests)
        assertEquals(470, byId.getValue("g2").remainingRequests)
        assertTrue(
            byId.getValue("g1").remainingScope!!.contains("850"),
        )
        // Unlabelled key spent its own 500: nothing left, not usable.
        assertEquals(0, byId.getValue("g3").remainingRequests)
        assertFalse(byId.getValue("g3").usableNow)
        assertTrue(byId.getValue("g1").usableNow)
        // Provider total is the sum of per-key remainders: 850 + 0.
        assertEquals(850, gemini.remainingRequests)
        assertEquals(650, gemini.usesToday)
        assertEquals(850, report.knownRemainingRequests)
        // Per-Gmail totals: Gmail1 (case-insensitive) + unlabelled.
        val gmail1 = gemini.groups.single { it.group == "Gmail1" }
        assertEquals(2, gmail1.keyCount)
        assertEquals(150, gmail1.usesToday)
        assertEquals(850, gmail1.remainingToday)
        assertEquals(2, gmail1.usableCount)
        assertTrue(report.unknownRemainingProviders.isEmpty())
    }

    @Test
    fun `groq and openrouter remaining is shared and counted once`() {
        val report = buildUsageReport(
            statuses = listOf(
                status("q1", KeyProvider.GROQ, usesToday = 400),
                status("q2", KeyProvider.GROQ, usesToday = 250),
                status("o1", KeyProvider.OPENROUTER, usesToday = 60),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        val groq = report.providers.first { it.provider == KeyProvider.GROQ }
        // Shared 1,000 budget: 350 left, same figure on each key,
        // but the provider total is 350 — not 700.
        assertTrue(groq.rows.all { it.remainingRequests == 350 })
        assertEquals(350, groq.remainingRequests)
        val openRouter =
            report.providers.first { it.provider == KeyProvider.OPENROUTER }
        // Over the shared 50: clamped at zero, key not usable.
        assertEquals(0, openRouter.remainingRequests)
        assertFalse(openRouter.rows.single().usableNow)
        assertEquals(350, report.knownRemainingRequests)
        assertEquals(710, report.totalUsesToday)
    }

    @Test
    fun `custom and jina remaining stays unknown, never zero`() {
        val report = buildUsageReport(
            statuses = listOf(
                status("c1", KeyProvider.CUSTOM, usesToday = 9),
                status("j1", KeyProvider.JINA, usesToday = 3),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        for (provider in report.providers) {
            assertNull(provider.remainingRequests)
            assertNull(provider.rows.single().remainingRequests)
            assertNull(provider.rows.single().remainingScope)
        }
        assertEquals(
            listOf(KeyProvider.JINA, KeyProvider.CUSTOM),
            report.unknownRemainingProviders,
        )
        assertEquals(0, report.knownRemainingRequests)
        // Jina is a reader key: excluded from usable model keys.
        assertEquals(1, report.usableModelKeys)
    }

    @Test
    fun `disabled and parked keys are not usable now`() {
        val report = buildUsageReport(
            statuses = listOf(
                status("g1", KeyProvider.GEMINI, usesToday = 1, disabled = true),
                status(
                    "g2", KeyProvider.GEMINI, usesToday = 1,
                    cooldownUntilMs = now + 60_000L,
                    limitKind = KeyLimitKind.RPD,
                ),
                status("g3", KeyProvider.GEMINI, usesToday = 1),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        assertEquals(1, report.usableModelKeys)
        assertEquals(3, report.totalKeys)
    }

    @Test
    fun `openrouter credit and free lanes come from health snapshot`() {
        val health = HealthSnapshot(
            entries = listOf(
                HealthEntry(
                    id = "o1",
                    kind = HealthKind.KEY,
                    providerId = "openrouter",
                    providerName = "OpenRouter",
                    maskedLabel = "sk-or-••••••••",
                    status = HealthStatus.OK,
                    limitRemainingUsd = 4.25,
                    checkedAtMs = now - 1_000L,
                ),
                HealthEntry(
                    id = HealthEntry.laneId("groq-free"),
                    kind = HealthKind.LANE,
                    providerId = "groq-free",
                    providerName = "Groq Free",
                    maskedLabel = "Groq Free",
                    status = HealthStatus.OK,
                    checkedAtMs = now - 1_000L,
                ),
            ),
            lastRunAtMs = now - 1_000L,
        )
        val report = buildUsageReport(
            statuses = listOf(status("o1", KeyProvider.OPENROUTER, usesToday = 2)),
            health = health,
            nowMs = now,
        )
        val row = report.providers.single().rows.single()
        assertEquals(4.25, row.limitRemainingUsd!!, 0.0001)
        assertEquals(HealthStatus.OK, row.health?.status)
        assertEquals(1, report.freeLanes.size)
        assertEquals(now - 1_000L, report.healthLastRunMs)
    }

    @Test
    fun `empty pool reports zeroes and no providers`() {
        val report = buildUsageReport(
            statuses = emptyList(),
            health = HealthSnapshot(),
            nowMs = now,
        )
        assertEquals(0, report.totalKeys)
        assertEquals(0, report.totalUsesToday)
        assertEquals(0, report.knownRemainingRequests)
        assertTrue(report.providers.isEmpty())
        assertTrue(report.freeLanes.isEmpty())
    }
}
