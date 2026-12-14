package com.farid.websitebuilder

import com.farid.websitebuilder.health.HealthEntry
import com.farid.websitebuilder.health.HealthKind
import com.farid.websitebuilder.health.HealthSnapshot
import com.farid.websitebuilder.health.HealthStatus
import com.farid.websitebuilder.health.selectHealthKeysForRun
import com.farid.websitebuilder.keys.KeyProvider
import com.farid.websitebuilder.keys.MaskedKey
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Slice E: a normal health run reserves a quarter of its key slots
 * for dead-due keys, so a pool with at least as many enabled keys
 * as the per-run cap cannot starve the daily dead recheck forever.
 * Pure selection logic; no network, no Android.
 */
class HealthSliceETest {

    private fun masked(id: String, disabled: Boolean, addedAtMs: Long) =
        MaskedKey(
            id = id,
            provider = KeyProvider.GEMINI,
            hint = "AIza",
            group = "",
            label = "",
            addedAtMs = addedAtMs,
            disabled = disabled,
        )

    private fun enabled(count: Int): List<MaskedKey> =
        (1..count).map { masked("enabled$it", disabled = false, it.toLong()) }

    private fun dead(count: Int): List<MaskedKey> =
        (1..count).map { masked("dead$it", disabled = true, it.toLong()) }

    private fun previousWithDead(count: Int): HealthSnapshot =
        HealthSnapshot(
            entries = (1..count).map { i ->
                HealthEntry(
                    id = "dead$i",
                    kind = HealthKind.KEY,
                    providerId = "gemini",
                    providerName = "Gemini",
                    maskedLabel = "x",
                    status = HealthStatus.DEAD_401,
                    disabled = true,
                    checkedAtMs = i.toLong(),
                )
            },
        )

    @Test
    fun deadDueKeysGetReservedSlotsWhenEnabledFillTheCap() {
        // 50 enabled + 20 dead-due, cap 40: 30 enabled + 10 dead,
        // oldest first in each band — not 40 enabled + 0 dead.
        val selected = selectHealthKeysForRun(
            keys = enabled(50) + dead(20),
            previous = previousWithDead(20),
            force = false,
            maxKeysPerRun = 40,
        ).map { it.id }
        assertEquals(
            (1..30).map { "enabled$it" } + (1..10).map { "dead$it" },
            selected,
        )
    }

    @Test
    fun unusedDeadReserveFlowsBackToEnabled() {
        // Only 3 dead-due: enabled keys take the other 37 slots.
        val selected = selectHealthKeysForRun(
            keys = enabled(50) + dead(3),
            previous = previousWithDead(3),
            force = false,
            maxKeysPerRun = 40,
        ).map { it.id }
        assertEquals(
            (1..37).map { "enabled$it" } + (1..3).map { "dead$it" },
            selected,
        )
    }

    @Test
    fun deadDueFillTheRunWhenFewEnabled() {
        // 5 enabled + 50 dead-due: dead keys fill past the reserve
        // instead of the run probing only 5 + 10.
        val selected = selectHealthKeysForRun(
            keys = enabled(5) + dead(50),
            previous = previousWithDead(50),
            force = false,
            maxKeysPerRun = 40,
        ).map { it.id }
        assertEquals(
            (1..5).map { "enabled$it" } + (1..35).map { "dead$it" },
            selected,
        )
    }

    @Test
    fun forceIgnoresCapAndZeroCapProbesNothing() {
        val keys = enabled(50) + dead(20)
        val previous = previousWithDead(20)
        assertEquals(
            70,
            selectHealthKeysForRun(keys, previous, force = true, 40).size,
        )
        assertEquals(
            emptyList<String>(),
            selectHealthKeysForRun(keys, previous, force = false, 0)
                .map { it.id },
        )
    }
}
