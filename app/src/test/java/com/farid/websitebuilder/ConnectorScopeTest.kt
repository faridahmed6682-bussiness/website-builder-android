package com.farid.websitebuilder

import android.content.SharedPreferences
import com.farid.websitebuilder.connectors.ConnectorScopeResult
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.Connectors
import com.farid.websitebuilder.keys.MemoryPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice C: connector credentials are bound to the Firebase account,
 * mirroring the key pool — quarantine on account switch (never
 * delete), restore on return, claim unbound, fail closed.
 */
class ConnectorScopeTest {

    private val prefs = MemoryPrefs()
    private val store = ConnectorStore { prefs }
    private val github = Connectors.GITHUB.id
    private val gmail = Connectors.GMAIL.id

    @After
    fun clearScopeBlock() {
        // The scope block is process-wide; never leak it to other tests.
        store.noteSignedOut(null)
    }

    @Test
    fun `legacy unbound connection is claimed by first sign-in`() {
        assertTrue(store.saveToken(github, "tok-legacy", verified = true))
        val result = store.scopeToAccount("uid-a")
        assertTrue(result.isBound)
        assertEquals(1, result.claimedUnbound)
        assertEquals(0, result.quarantined)
        assertEquals("tok-legacy", store.tokenFor(github))
        assertNotNull(result.noticeBn())
    }

    @Test
    fun `account switch quarantines and return restores`() {
        store.scopeToAccount("uid-a")
        assertTrue(
            store.saveToken(
                github, "tok-a", accountLabel = "alice", verified = true,
                refreshToken = "refresh-a",
            ),
        )
        assertTrue(store.saveToken(gmail, "tok-gmail-a", verified = true))

        val switched = store.scopeToAccount("uid-b")
        assertTrue(switched.isBound)
        assertEquals(2, switched.quarantined)
        // B inherits nothing: disconnected, no token, no refresh token.
        assertFalse(store.status(github).connected)
        assertNull(store.tokenFor(github))
        assertNull(store.refreshTokenFor(github))
        assertNull(store.tokenFor(gmail))
        assertEquals(2, store.quarantinedCount())
        assertNotNull(switched.noticeBn())

        val back = store.scopeToAccount("uid-a")
        assertTrue(back.isBound)
        assertEquals(2, back.restored)
        assertEquals("tok-a", store.tokenFor(github))
        assertEquals("refresh-a", store.refreshTokenFor(github))
        assertEquals("alice", store.status(github).accountLabel)
        assertTrue(store.status(github).verified)
        assertEquals(0, store.quarantinedCount())
    }

    @Test
    fun `signed-out connection is claimed by next sign-in, then quarantined for another`() {
        store.scopeToAccount("uid-a")
        assertTrue(store.saveToken(github, "tok-a", verified = true))
        store.noteSignedOut("uid-a")
        // Signed out: still usable on this device (key-pool model).
        assertEquals("tok-a", store.tokenFor(github))
        // Connected while signed out: unbound.
        assertTrue(store.saveToken(gmail, "tok-signed-out", verified = true))

        val b = store.scopeToAccount("uid-b")
        assertEquals(1, b.quarantined) // uid-a's GitHub
        assertEquals(1, b.claimedUnbound) // signed-out Gmail
        assertNull(store.tokenFor(github))
        assertEquals("tok-signed-out", store.tokenFor(gmail))

        val a = store.scopeToAccount("uid-a")
        assertEquals(1, a.restored)
        assertEquals(1, a.quarantined) // Gmail now belongs to uid-b
        assertEquals("tok-a", store.tokenFor(github))
        assertNull(store.tokenFor(gmail))
    }

    @Test
    fun `pending handshake does not survive account switch or sign-out`() {
        store.scopeToAccount("uid-a")
        assertTrue(
            store.saveOAuthHandshake(gmail, "state-1", "verifier-1"),
        )
        store.scopeToAccount("uid-b")
        assertNull(store.peekOAuthHandshake(gmail))

        assertTrue(
            store.saveOAuthHandshake(gmail, "state-2", "verifier-2"),
        )
        store.noteSignedOut("uid-b")
        assertNull(store.peekOAuthHandshake(gmail))
    }

    @Test
    fun `restore conflict keeps active connection and reports skipped`() {
        store.scopeToAccount("uid-a")
        assertTrue(store.saveToken(github, "tok-old-a", verified = true))
        store.scopeToAccount("uid-b") // quarantines tok-old-a
        store.noteSignedOut("uid-b")
        // A different GitHub connection made while signed out.
        assertTrue(store.saveToken(github, "tok-new", verified = true))

        val a = store.scopeToAccount("uid-a")
        assertEquals(1, a.claimedUnbound)
        assertEquals(1, a.restoreSkipped)
        assertEquals("tok-new", store.tokenFor(github))
        assertEquals(1, store.quarantinedCount())

        // Disconnecting the active one lets the quarantined copy back.
        assertTrue(store.disconnect(github))
        val again = store.scopeToAccount("uid-a")
        assertEquals(1, again.restored)
        assertEquals("tok-old-a", store.tokenFor(github))
    }

    @Test
    fun `failed scope blocks token use and saves until a scope succeeds`() {
        val flaky = FlakyPrefs()
        val flakyStore = ConnectorStore { flaky }
        flakyStore.scopeToAccount("uid-a")
        assertTrue(flakyStore.saveToken(github, "tok-a", verified = true))

        flaky.failCommits = true
        val failed = flakyStore.scopeToAccount("uid-b")
        assertEquals(
            ConnectorScopeResult.Outcome.FAILED, failed.outcome,
        )
        assertNotNull(failed.noticeBn())
        // Fail closed: uid-b must not use uid-a's token, the card
        // must not show verified, and no new credential may land.
        assertNull(flakyStore.tokenFor(github))
        assertFalse(flakyStore.status(github).verified)
        assertNotNull(flakyStore.status(github).verifyErrorBn)
        assertFalse(flakyStore.saveToken(gmail, "tok-b"))
        assertFalse(
            flakyStore.saveOAuthHandshake(gmail, "s", "v"),
        )
        // Disconnect (erase) stays possible while blocked.
        // (Not exercised here: the row must survive for the retry.)

        flaky.failCommits = false
        val retried = flakyStore.scopeToAccount("uid-b")
        assertTrue(retried.isBound)
        assertEquals(1, retried.quarantined)
        assertNull(flakyStore.tokenFor(github))
        val back = flakyStore.scopeToAccount("uid-a")
        assertEquals(1, back.restored)
        assertEquals("tok-a", flakyStore.tokenFor(github))
    }

    @Test
    fun `purge deletes quarantined connections only`() {
        store.scopeToAccount("uid-a")
        assertTrue(store.saveToken(github, "tok-a", verified = true))
        store.scopeToAccount("uid-b")
        assertTrue(store.saveToken(gmail, "tok-b", verified = true))
        assertEquals(1, store.purgeQuarantined())
        assertEquals(0, store.quarantinedCount())
        assertEquals("tok-b", store.tokenFor(gmail))
        val back = store.scopeToAccount("uid-a")
        assertEquals(0, back.restored)
        assertNull(store.tokenFor(github))
    }

    /** MemoryPrefs whose editor commits can be made to fail. */
    private class FlakyPrefs : SharedPreferences {
        private val backing = MemoryPrefs()
        var failCommits = false

        override fun getAll(): Map<String, *> = backing.all
        override fun getString(key: String, defValue: String?): String? =
            backing.getString(key, defValue)
        override fun getStringSet(
            key: String,
            defValues: Set<String>?,
        ): Set<String>? = backing.getStringSet(key, defValues)
        override fun getInt(key: String, defValue: Int): Int =
            backing.getInt(key, defValue)
        override fun getLong(key: String, defValue: Long): Long =
            backing.getLong(key, defValue)
        override fun getFloat(key: String, defValue: Float): Float =
            backing.getFloat(key, defValue)
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            backing.getBoolean(key, defValue)
        override fun contains(key: String): Boolean = backing.contains(key)
        override fun edit(): SharedPreferences.Editor {
            val delegate = backing.edit()
            return object : SharedPreferences.Editor by delegate {
                override fun commit(): Boolean =
                    if (failCommits) false else delegate.commit()
            }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = backing.registerOnSharedPreferenceChangeListener(listener)
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = backing.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
