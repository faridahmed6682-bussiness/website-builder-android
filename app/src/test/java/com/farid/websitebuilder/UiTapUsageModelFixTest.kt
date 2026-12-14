package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.keys.KeyLimitKind
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.KeyStatus
import com.farid.websitebuilder.keys.MaskedKey
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelChoice
import com.farid.websitebuilder.net.ModelChoiceKind
import com.farid.websitebuilder.net.ModelRef
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.ui.buildModelSelectorRows
import com.farid.websitebuilder.ui.buildUsageReport
import com.farid.websitebuilder.ui.usageRowsToShow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UI fix round: searchable/sectioned model selector rows,
 * Usage remaining that excludes keys which cannot spend today,
 * and the per-provider key-card cap for 200-300 key pools.
 * Tap-only activity rendering itself is pinned by
 * [ChatActivityVisibilityTest].
 */
class UiTapUsageModelFixTest {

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

    // ---- model selector rows ------------------------------------

    @Test
    fun selectorRowsAreSectionedWithPinSelected() {
        val rows = buildModelSelectorRows(
            ModelCatalog.choices(), "",
            Providers.GEMINI.id, "gemini-4-hydrogen",
        )
        val sections = rows.mapNotNull { it.section }
        assertEquals("Auto", sections.first())
        assertTrue(sections.any { it.startsWith("Free lanes") })
        assertTrue(sections.any { it == "Your keys · Gemini" })
        assertEquals("Live call models", sections.last())
        // Every catalog choice appears exactly once.
        assertEquals(
            ModelCatalog.choices().size,
            rows.count { it.choice != null },
        )
        val selected = rows.filter { it.selected }
        assertEquals(1, selected.size)
        assertEquals(
            "gemini-4-hydrogen", selected.single().choice?.ref?.model,
        )
    }

    @Test
    fun selectorSearchMatchesTitleModelAndProvider() {
        val choices = ModelCatalog.choices()
        val hydrogen = buildModelSelectorRows(
            choices, "hydrogen", "", "",
        ).mapNotNull { it.choice }
        assertTrue(hydrogen.isNotEmpty())
        assertTrue(
            hydrogen.all {
                "hydrogen" in it.title.lowercase() ||
                    "hydrogen" in (it.ref?.model ?: "")
            },
        )
        // Multi-token: provider + kind narrows to live rows only.
        val live = buildModelSelectorRows(
            choices, "gemini live", "", "",
        ).mapNotNull { it.choice }
        assertTrue(live.isNotEmpty())
        assertTrue(live.all { it.kind == ModelChoiceKind.LIVE })
        // No match: no rows at all (dialog shows its empty label).
        assertTrue(
            buildModelSelectorRows(choices, "zzz-nope", "", "")
                .none { it.choice != null },
        )
    }

    @Test
    fun selectorStalePinSelectsAuto() {
        val rows = buildModelSelectorRows(
            ModelCatalog.choices(), "",
            Providers.GEMINI.id, "gemini-9-nope",
        )
        val selected = rows.filter { it.selected }
        assertEquals(1, selected.size)
        assertEquals(
            ModelChoiceKind.AUTO, selected.single().choice?.kind,
        )
    }

    @Test
    fun selectorOwnKeySectionsSplitByProvider() {
        val choices = listOf(
            ModelChoice(null, ModelChoiceKind.AUTO, "Auto", "d"),
            ModelChoice(
                ModelRef("gemini", "m1"), ModelChoiceKind.OWN,
                "G1", "Own key · Gemini",
            ),
            ModelChoice(
                ModelRef("groq", "m2"), ModelChoiceKind.OWN,
                "Q1", "Own key · Groq",
            ),
        )
        val rows = buildModelSelectorRows(choices, "", "groq", "m2")
        assertEquals(
            listOf("Auto", "Your keys · Gemini", "Your keys · Groq"),
            rows.mapNotNull { it.section },
        )
        assertEquals(
            "Q1", rows.single { it.selected }.choice?.title,
        )
    }

    // ---- Usage remaining ----------------------------------------

    @Test
    fun usageRemainingExcludesDisabledAndDailyParkedKeys() {
        val report = buildUsageReport(
            statuses = listOf(
                status("g1", KeyProvider.GEMINI, 100, group = "Gmail1"),
                status(
                    "g2", KeyProvider.GEMINI, 0,
                    group = "Gmail1", disabled = true,
                ),
                status(
                    "g3", KeyProvider.GEMINI, 10,
                    group = "Gmail1",
                    cooldownUntilMs = now + 3_600_000L,
                    limitKind = KeyLimitKind.RPD,
                ),
                // Per-minute park lifts today: still counts.
                status(
                    "g4", KeyProvider.GEMINI, 0,
                    cooldownUntilMs = now + 60_000L,
                    limitKind = KeyLimitKind.RPM,
                ),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        val gemini = report.providers.single()
        val byId = gemini.rows.associateBy { it.status.key.id }
        assertEquals(400, byId.getValue("g1").remainingRequests)
        assertEquals(0, byId.getValue("g2").remainingRequests)
        assertEquals(0, byId.getValue("g3").remainingRequests)
        assertEquals(500, byId.getValue("g4").remainingRequests)
        assertEquals(900, gemini.remainingRequests)
        assertEquals(900, report.knownRemainingRequests)
        // Gmail1 group remainder matches the spendable sum.
        val gmail1 = gemini.groups.single { it.group == "Gmail1" }
        assertEquals(400, gmail1.remainingToday)
        assertTrue(
            byId.getValue("g1").remainingScope!!.contains("400"),
        )
    }

    @Test
    fun usageSharedRemainingIsZeroWhenNoKeyCanSpendIt() {
        val report = buildUsageReport(
            statuses = listOf(
                status("q1", KeyProvider.GROQ, 0, disabled = true),
                status("q2", KeyProvider.GROQ, 0, disabled = true),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        val groq = report.providers.single()
        assertEquals(0, groq.remainingRequests)
        assertTrue(groq.rows.all { it.remainingRequests == 0 })
        assertEquals(0, report.knownRemainingRequests)
    }

    @Test
    fun usageRemainingExcludesPoolDisabledVerdictKeys() {
        // Pool DISABLED verdict with the store row still enabled
        // and no cooldown (not parked): isUsable blocks it, so its
        // budget must not count toward remaining anywhere.
        val report = buildUsageReport(
            statuses = listOf(
                status("g1", KeyProvider.GEMINI, 100, group = "Gmail1"),
                status(
                    "g2", KeyProvider.GEMINI, 0,
                    group = "Gmail1",
                    limitKind = KeyLimitKind.DISABLED,
                ),
                status(
                    "q1", KeyProvider.GROQ, 0,
                    limitKind = KeyLimitKind.DISABLED,
                ),
                status("q2", KeyProvider.GROQ, 0),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        val gemini = report.providers.single {
            it.provider == KeyProvider.GEMINI
        }
        val geminiById = gemini.rows.associateBy { it.status.key.id }
        assertEquals(400, geminiById.getValue("g1").remainingRequests)
        assertEquals(0, geminiById.getValue("g2").remainingRequests)
        assertFalse(geminiById.getValue("g2").usableNow)
        assertEquals(400, gemini.remainingRequests)
        assertEquals(
            400,
            gemini.groups.single { it.group == "Gmail1" }
                .remainingToday,
        )
        // Shared budget: disabled key shows 0, usable key keeps
        // the whole shared remainder, counted once in the total.
        val groq = report.providers.single {
            it.provider == KeyProvider.GROQ
        }
        val groqById = groq.rows.associateBy { it.status.key.id }
        assertEquals(0, groqById.getValue("q1").remainingRequests)
        assertEquals(1_000, groqById.getValue("q2").remainingRequests)
        assertEquals(1_000, groq.remainingRequests)
        assertEquals(1_400, report.knownRemainingRequests)

        // No spendable key at all: shared remaining is 0, not the
        // untouched budget.
        val allDisabled = buildUsageReport(
            statuses = listOf(
                status(
                    "q1", KeyProvider.GROQ, 0,
                    limitKind = KeyLimitKind.DISABLED,
                ),
            ),
            health = HealthSnapshot(),
            nowMs = now,
        )
        assertEquals(
            0, allDisabled.providers.single().remainingRequests,
        )
        assertEquals(0, allDisabled.knownRemainingRequests)
    }

    @Test
    fun usageKeyCardsAreCappedUntilExpanded() {
        val rows = (1..300).toList()
        assertEquals(15, usageRowsToShow(rows, expanded = false).size)
        assertEquals(300, usageRowsToShow(rows, expanded = true).size)
        assertEquals(
            3, usageRowsToShow(listOf(1, 2, 3), expanded = false).size,
        )
        assertFalse(usageRowsToShow(rows, false).contains(300))
    }
}
