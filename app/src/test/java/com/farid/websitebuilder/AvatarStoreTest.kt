package com.farid.websitebuilder

import com.farid.websitebuilder.ui.AvatarStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the generated default avatar (initial + gradient).
 * The Android-touching parts of AvatarStore (picker, decode, storage) need
 * a device/emulator; these cover the name handling every surface shares.
 */
class AvatarStoreTest {

    @Test
    fun `blank name falls back to the English default initial`() {
        // Default name is "Assistant" (English UI).
        assertEquals("A", AvatarStore.initialFor(null))
        assertEquals("A", AvatarStore.initialFor(""))
        assertEquals("A", AvatarStore.initialFor("   "))
        assertEquals("A", AvatarStore.initialFor("Assistant"))
        // A Bengali name still yields its own initial.
        assertEquals("স", AvatarStore.initialFor("সহকারী"))
    }

    @Test
    fun `latin initial is upper-cased`() {
        assertEquals("M", AvatarStore.initialFor("millie"))
        assertEquals("N", AvatarStore.initialFor("  Nexus"))
    }

    @Test
    fun `bengali initial keeps the whole grapheme cluster`() {
        // "মিলি" must not be cut into a bare "ম" + dangling vowel sign;
        // the first cluster is "মি".
        assertEquals("মি", AvatarStore.initialFor("মিলি"))
        assertTrue(AvatarStore.initialFor("ফরিদ").startsWith("ফ"))
    }

    @Test
    fun `bengali conjunct initial is not split`() {
        // ক্ষ = ক + virama + ষ must stay whole, not a dangling ক্.
        assertEquals("ক্ষ", AvatarStore.initialFor("ক্ষমা"))
        assertEquals("স্ত্রী", AvatarStore.initialFor("স্ত্রী"))
    }

    @Test
    fun `flag and skin tone initials stay whole`() {
        assertEquals("🇧🇩", AvatarStore.initialFor("🇧🇩 Bangladesh"))
        assertEquals("👍🏽", AvatarStore.initialFor("👍🏽ok"))
    }

    @Test
    fun `leading combining mark does not yield invisible initial`() {
        assertEquals("মি", AvatarStore.initialFor("িমিলি"))
    }

    @Test
    fun `gradient array is a copy`() {
        val first = AvatarStore.gradientColorsFor("মিলি")
        val original = first[0]
        first[0] = 0
        assertEquals(original, AvatarStore.gradientColorsFor("মিলি")[0])
    }

    @Test
    fun `gradient is deterministic per name`() {
        val first = AvatarStore.gradientColorsFor("মিলি")
        val second = AvatarStore.gradientColorsFor("মিলি")
        assertEquals(first.toList(), second.toList())
        assertEquals(2, first.size)
        // Blank and the default name agree, so header/notification match.
        assertEquals(
            AvatarStore.gradientColorsFor(null).toList(),
            AvatarStore.gradientColorsFor("Assistant").toList(),
        )
    }
}
