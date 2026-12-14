package com.farid.websitebuilder

import com.farid.websitebuilder.auth.AuthRestoreTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restoring-session guard: while a persisted session scopes on
 * IO, AuthState still reads SignedOut, so duplicate listener
 * fires / panel refreshes must not re-mark scope pending or
 * launch a second scoping, and a stale job must not release a
 * newer account's guard.
 */
class AuthRestoreGuardTest {

    @Test
    fun duplicateRestoreOfSameUidIsRefused() {
        val tracker = AuthRestoreTracker()
        assertNull(tracker.restoringUid())
        assertTrue(tracker.begin("uid-a"))
        assertEquals("uid-a", tracker.restoringUid())
        // Duplicate listener fire / refresh for the same uid.
        assertFalse(tracker.begin("uid-a"))
        tracker.finish("uid-a")
        assertNull(tracker.restoringUid())
        // After finish, a fresh restore may begin again.
        assertTrue(tracker.begin("uid-a"))
    }

    @Test
    fun differentUidSupersedesAndStaleFinishIsNoOp() {
        val tracker = AuthRestoreTracker()
        assertTrue(tracker.begin("uid-a"))
        // Account switch mid-restore supersedes.
        assertTrue(tracker.begin("uid-b"))
        assertEquals("uid-b", tracker.restoringUid())
        // The stale uid-a job finishing must not release uid-b.
        tracker.finish("uid-a")
        assertEquals("uid-b", tracker.restoringUid())
        assertFalse(tracker.begin("uid-b"))
        tracker.finish("uid-b")
        assertNull(tracker.restoringUid())
    }

    @Test
    fun clearReleasesGuard() {
        val tracker = AuthRestoreTracker()
        assertTrue(tracker.begin("uid-a"))
        // Sign-out / close.
        tracker.clear()
        assertNull(tracker.restoringUid())
        assertTrue(tracker.begin("uid-a"))
    }
}
