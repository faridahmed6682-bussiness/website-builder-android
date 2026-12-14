package com.farid.websitebuilder.connectors

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * S10 — Encrypted connector token storage.
 *
 * Tokens live ONLY in [EncryptedSharedPreferences] (AES-256, key in the
 * Android Keystore). If encrypted storage cannot be opened, saving fails
 * loudly — there is deliberately NO plaintext fallback.
 *
 * The token value is never exposed to the UI: [ConnectorStatus] carries no
 * secret, and [tokenFor] is for API clients only. Nothing here logs tokens.
 */

/** Non-secret connection state, safe to render. */
data class ConnectorStatus(
    val connectorId: String,
    val connected: Boolean,
    /** e.g. the GitHub login, when known. Never the token. */
    val accountLabel: String? = null,
    val connectedAtEpochMs: Long = 0L,
    /** True only after the token was checked against the provider. */
    val verified: Boolean = false,
    /** OAuth access-token expiry; 0 = unknown / PAT (no expiry known). */
    val expiresAtEpochMs: Long = 0L,
    /** A refresh token is stored (never its value): expiry is recoverable. */
    val hasRefreshToken: Boolean = false,
    /** Scopes the provider actually granted (pass-2 M2); empty = unknown. */
    val grantedScopes: List<String> = emptyList(),
    /**
     * Why the last verification failed / must be re-run (pass-3 M5/L5),
     * Bengali, token-free. Shown on the card; null when verified or
     * never attempted. Tools are not advertised while unverified.
     */
    val verifyErrorBn: String? = null,
) {
    val expired: Boolean
        get() = connected && expiresAtEpochMs in 1 until System.currentTimeMillis()

    /** Expired access token, but a refresh token can mint a new one. */
    val expiredButRefreshable: Boolean get() = expired && hasRefreshToken
}

/**
 * Pending OAuth handshake. [redirectUri] and [clientId] pin the exact
 * values sent to the provider, so the code exchange repeats them
 * byte-for-byte even if the configured client id changes while the
 * browser is open (pass-2 M3).
 */
data class OAuthHandshake(
    val state: String,
    val codeVerifier: String,
    val redirectUri: String?,
    val clientId: String? = null,
)

class ConnectorStore(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy { openEncryptedPrefs(appContext) }

    // Shared across ALL ConnectorStore instances in this process: callers
    // legitimately create short-lived stores (e.g. MainActivity handling an
    // OAuth redirect while ConnectorsFragment holds its own store), and a
    // save/disconnect through any of them must update every collector.
    val statuses: StateFlow<Map<String, ConnectorStatus>> = sharedStatuses.asStateFlow()

    init {
        refresh()
    }

    fun status(connectorId: String): ConnectorStatus =
        sharedStatuses.value[connectorId] ?: ConnectorStatus(connectorId, connected = false)

    fun isConnected(connectorId: String): Boolean = status(connectorId).connected

    /**
     * Save a token. Throws if encrypted storage is unavailable or the token
     * is blank — callers must surface that, never retry in plaintext.
     */
    fun saveToken(
        connectorId: String,
        token: String,
        accountLabel: String? = null,
        verified: Boolean = false,
        expiresAtEpochMs: Long = 0L,
        refreshToken: String? = null,
        grantedScopes: List<String> = emptyList(),
        expectedGeneration: Long? = null,
    ): Boolean = synchronized(credentialLock) {
        // Pass-4 M3: a callback that captured the generation before
        // its network exchange must not resurrect a connection the
        // user disconnected (or clobber a reconnect) meanwhile.
        // Check + write are atomic under credentialLock.
        if (expectedGeneration != null &&
            generation(connectorId) != expectedGeneration
        ) {
            return@synchronized false
        }
        require(token.isNotBlank()) { "Token must not be blank" }
        // Bump BEFORE the write: any in-flight refresh/callback for
        // the previous credential is stale from this moment, even if
        // the commit below fails.
        bumpGeneration(connectorId)
        val editor = prefs.edit()
            .putString(key(connectorId, SUFFIX_TOKEN), token.trim())
            .putString(key(connectorId, SUFFIX_LABEL), accountLabel)
            .putLong(key(connectorId, SUFFIX_CONNECTED_AT), System.currentTimeMillis())
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), verified)
            .putLong(key(connectorId, SUFFIX_EXPIRES_AT), expiresAtEpochMs)
            .putString(key(connectorId, SUFFIX_GRANTED_SCOPES), grantedScopes.joinToString(" "))
            .remove(key(connectorId, SUFFIX_VERIFY_ERROR))
            .apply {
                if (!refreshToken.isNullOrBlank()) {
                    putString(key(connectorId, SUFFIX_REFRESH), refreshToken)
                } else {
                    remove(key(connectorId, SUFFIX_REFRESH))
                }
                // A saved credential supersedes any pending OAuth handshake;
                // a stale verifier must not let a later redirect overwrite it.
                for (suffix in OAUTH_SUFFIXES) remove(key(connectorId, suffix))
            }
        // commit(), not apply(): the process may be killed right after an
        // OAuth redirect returns, and an async write could lose the token.
        check(editor.commit()) { "Could not save token to encrypted storage" }
        refresh()
        true
    }

    /**
     * Mark an already-saved token verified (e.g. after a successful call).
     * Returns false when there is nothing to mark or the write failed —
     * the caller must not claim verification it could not persist (L4).
     */
    fun markVerified(
        connectorId: String,
        accountLabel: String? = null,
        expectedGeneration: Long? = null,
        // Pass-4 (GitHub M6): scopes learned during verification
        // persist with it, so the excess-scope warning can fire.
        // Null = leave stored scopes untouched.
        grantedScopes: List<String>? = null,
    ): Boolean = synchronized(credentialLock) {
        // Pass-4 M3: a verify that started against a previous
        // credential must not verify its replacement.
        if (expectedGeneration != null &&
            generation(connectorId) != expectedGeneration
        ) {
            return@synchronized false
        }
        if (tokenFor(connectorId) == null) return@synchronized false
        val editor = prefs.edit()
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), true)
            .remove(key(connectorId, SUFFIX_VERIFY_ERROR))
        if (accountLabel != null) {
            editor.putString(key(connectorId, SUFFIX_LABEL), accountLabel)
        }
        if (grantedScopes != null) {
            editor.putString(
                key(connectorId, SUFFIX_GRANTED_SCOPES),
                grantedScopes.joinToString(" "),
            )
        }
        val ok = editor.commit()
        if (ok) refresh()
        ok
    }

    /**
     * Mark a stored credential unverified with the reason (pass-3
     * M5/L5): verify failed after connect, or a sibling Google revoke
     * may have killed this grant too. The credential is kept (it may
     * still work / re-verify), but tools stop being advertised and
     * the card shows [reasonBn] with a re-verify action. Returns the
     * commit result; false when nothing is stored.
     */
    fun markUnverified(
        connectorId: String,
        reasonBn: String,
        expectedGeneration: Long? = null,
    ): Boolean = synchronized(credentialLock) {
        if (expectedGeneration != null &&
            generation(connectorId) != expectedGeneration
        ) {
            return@synchronized false
        }
        if (tokenFor(connectorId) == null) return@synchronized false
        val ok = prefs.edit()
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), false)
            .putString(key(connectorId, SUFFIX_VERIFY_ERROR), reasonBn)
            .commit()
        if (ok) refresh()
        ok
    }

    /**
     * Replace ONLY the access token after a refresh-token grant.
     *
     * Deliberately separate from [saveToken]: Google's refresh response
     * normally contains NO new refresh_token, and [saveToken] treats a
     * null refresh token as "erase it" (correct for a fresh connect,
     * fatal here — the first refresh would destroy the credential that
     * made it possible). This keeps the stored refresh token, account
     * label, verified flag and connected-at unless the provider rotated
     * the refresh token ([rotatedRefreshToken] non-blank).
     *
     * Pass-4 M2: the verified flag / verify error are PRESERVED, never
     * set here. A refresh proves the grant, not that the API is
     * enabled or the granted scopes suffice — only markVerified after
     * a real API call may flip verified, or a connected-but-unverified
     * credential would silently become tool-advertised mid-verify.
     *
     * Pass-4 M3: when [expectedGeneration]/[expectedRefreshToken] are
     * given (captured before the refresh network call), a mismatch
     * means disconnect/reconnect/client-ID change won meanwhile:
     * nothing is written and false is returned.
     */
    fun updateOAuthAccessToken(
        connectorId: String,
        accessToken: String,
        expiresAtEpochMs: Long,
        rotatedRefreshToken: String? = null,
        grantedScopes: List<String>? = null,
        expectedGeneration: Long? = null,
        expectedRefreshToken: String? = null,
    ): Boolean = synchronized(credentialLock) {
        require(accessToken.isNotBlank()) { "Access token must not be blank" }
        if (!refreshWriteAllowed(
                expectedGeneration = expectedGeneration,
                currentGeneration = generation(connectorId),
                expectedRefreshToken = expectedRefreshToken,
                currentRefreshToken = refreshTokenFor(connectorId),
            )
        ) {
            return@synchronized false
        }
        check(tokenFor(connectorId) != null || refreshTokenFor(connectorId) != null) {
            "No stored credential to refresh for $connectorId"
        }
        val editor = prefs.edit()
            .putString(key(connectorId, SUFFIX_TOKEN), accessToken.trim())
            .putLong(key(connectorId, SUFFIX_EXPIRES_AT), expiresAtEpochMs)
        if (!rotatedRefreshToken.isNullOrBlank()) {
            editor.putString(key(connectorId, SUFFIX_REFRESH), rotatedRefreshToken)
        }
        if (!grantedScopes.isNullOrEmpty()) {
            editor.putString(
                key(connectorId, SUFFIX_GRANTED_SCOPES),
                grantedScopes.joinToString(" "),
            )
        }
        check(editor.commit()) { "Could not save refreshed token to encrypted storage" }
        refresh()
        true
    }

    /**
     * Disconnect: erase token, refresh token and all metadata.
     * Returns the commit result so the UI never toasts success for an
     * erase that never hit disk (pass-2 L4). Provider-side revocation
     * is the caller's job BEFORE this (see GoogleOAuth.revoke).
     */
    fun disconnect(connectorId: String): Boolean =
        synchronized(credentialLock) { disconnectLocked(connectorId) }

    /**
     * Disconnect only if the credential is still the one
     * [expectedGeneration] captured (pass-4 M3): a stale refresh that
     * learned its grant is dead must not erase a newer reconnect.
     * Returns false (nothing erased) on a generation mismatch.
     */
    fun disconnectIfGeneration(
        connectorId: String,
        expectedGeneration: Long,
    ): Boolean = synchronized(credentialLock) {
        if (generation(connectorId) != expectedGeneration) {
            false
        } else {
            disconnectLocked(connectorId)
        }
    }

    private fun disconnectLocked(connectorId: String): Boolean {
        // Bump FIRST (pass-4 M3): in-flight refresh/callback work for
        // this credential is stale even if the erase commit fails.
        bumpGeneration(connectorId)
        // commit(): a disconnect must not be undone by process death
        // before an async apply() flush reaches disk.
        val editor = prefs.edit()
        for (suffix in ALL_SUFFIXES) editor.remove(key(connectorId, suffix))
        val ok = editor.commit()
        refresh()
        return ok
    }

    /** Current connect generation for [connectorId] (pass-4 M3). */
    fun generation(connectorId: String): Long =
        generations.computeIfAbsent(connectorId) { AtomicLong(0L) }.get()

    /**
     * The stored token, for API clients ONLY. Never render, log, copy to the
     * clipboard, or put in an intent extra.
     */
    fun tokenFor(connectorId: String): String? =
        prefs.getString(key(connectorId, SUFFIX_TOKEN), null)?.takeIf { it.isNotBlank() }

    /** OAuth refresh token, same handling rules as [tokenFor]. */
    fun refreshTokenFor(connectorId: String): String? =
        prefs.getString(key(connectorId, SUFFIX_REFRESH), null)?.takeIf { it.isNotBlank() }

    // --- Transient OAuth handshake state (state nonce + PKCE verifier) ---
    // Stored encrypted alongside tokens; cleared as soon as it is consumed.

    /**
     * Persist the pending handshake. Returns the commit result: if it
     * did not hit disk, launching the browser would strand the sign-in,
     * so the caller must refuse to launch (pass-2 L4).
     */
    fun saveOAuthHandshake(
        connectorId: String,
        state: String,
        codeVerifier: String,
        redirectUri: String? = null,
        clientId: String? = null,
    ): Boolean = synchronized(handshakeLock) { saveOAuthHandshakeLocked(
        connectorId, state, codeVerifier, redirectUri, clientId,
    ) }

    private fun saveOAuthHandshakeLocked(
        connectorId: String,
        state: String,
        codeVerifier: String,
        redirectUri: String? = null,
        clientId: String? = null,
    ): Boolean {
        // commit(): the user now leaves for the browser and Android may kill
        // this process; the verifier must already be on disk when the
        // redirect comes back, or the sign-in can never complete.
        val editor = prefs.edit()
            .putString(key(connectorId, SUFFIX_OAUTH_STATE), state)
            .putString(key(connectorId, SUFFIX_OAUTH_VERIFIER), codeVerifier)
            .putLong(key(connectorId, SUFFIX_OAUTH_AT), System.currentTimeMillis())
        if (redirectUri.isNullOrBlank()) {
            editor.remove(key(connectorId, SUFFIX_OAUTH_REDIRECT))
        } else {
            editor.putString(key(connectorId, SUFFIX_OAUTH_REDIRECT), redirectUri)
        }
        if (clientId.isNullOrBlank()) {
            editor.remove(key(connectorId, SUFFIX_OAUTH_CLIENT_ID))
        } else {
            editor.putString(key(connectorId, SUFFIX_OAUTH_CLIENT_ID), clientId)
        }
        return editor.commit()
    }

    /**
     * The pending handshake WITHOUT consuming it, or null when none is
     * pending/fresh. The callback peeks first and only consumes after
     * the state matches, so a bogus redirect fired by another app
     * cannot kill a legitimate in-progress sign-in (pass-2 L1).
     */
    fun peekOAuthHandshake(connectorId: String): OAuthHandshake? =
        synchronized(handshakeLock) { peekOAuthHandshakeLocked(connectorId) }

    private fun peekOAuthHandshakeLocked(connectorId: String): OAuthHandshake? {
        val state = prefs.getString(key(connectorId, SUFFIX_OAUTH_STATE), null)
        val verifier = prefs.getString(key(connectorId, SUFFIX_OAUTH_VERIFIER), null)
        val redirectUri = prefs.getString(key(connectorId, SUFFIX_OAUTH_REDIRECT), null)
        val clientId = prefs.getString(key(connectorId, SUFFIX_OAUTH_CLIENT_ID), null)
        val startedAt = prefs.getLong(key(connectorId, SUFFIX_OAUTH_AT), 0L)
        // An abandoned handshake must not stay valid forever: without an
        // expiry, anyone who later obtains a code for this client could
        // inject it with the still-pending state (account-linking CSRF).
        val fresh = startedAt > 0L &&
            System.currentTimeMillis() - startedAt in 0..OAUTH_HANDSHAKE_MAX_AGE_MS
        return if (!fresh || state.isNullOrBlank() || verifier.isNullOrBlank()) {
            null
        } else {
            OAuthHandshake(
                state = state,
                codeVerifier = verifier,
                redirectUri = redirectUri?.takeIf { it.isNotBlank() },
                clientId = clientId?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Returns the pending handshake and clears it, or null if none
     * pending. If the clear cannot be persisted, returns null rather
     * than handing out a replayable verifier.
     *
     * Atomic (pass-3 L3): peek + compare + clear run under one
     * process lock, so two concurrent deliveries of the same redirect
     * cannot both obtain the verifier (the second gets null). When
     * [expectedState] is given, a handshake saved by a NEWER launch
     * (different state) is neither returned nor cleared.
     */
    fun consumeOAuthHandshake(
        connectorId: String,
        expectedState: String? = null,
    ): OAuthHandshake? = synchronized(handshakeLock) {
        val handshake = peekOAuthHandshakeLocked(connectorId) ?: return@synchronized null
        if (expectedState != null && handshake.state != expectedState) {
            return@synchronized null
        }
        // Single-use: clear (durably) whatever the outcome, so a captured
        // redirect can never be replayed after a crash or a failed check.
        val editor = prefs.edit()
        for (suffix in OAUTH_SUFFIXES) editor.remove(key(connectorId, suffix))
        if (!editor.commit()) return@synchronized null
        handshake
    }

    /** Drop a pending handshake (e.g. browser launch failed, pass-3 L3). */
    fun clearOAuthHandshake(connectorId: String): Boolean =
        synchronized(handshakeLock) {
            val editor = prefs.edit()
            for (suffix in OAUTH_SUFFIXES) editor.remove(key(connectorId, suffix))
            editor.commit()
        }

    private fun refresh() {
        sharedStatuses.value = Connectors.ALL.associate { def ->
            val connected = prefs.getString(key(def.id, SUFFIX_TOKEN), null)?.isNotBlank() == true
            def.id to ConnectorStatus(
                connectorId = def.id,
                connected = connected,
                accountLabel = if (connected) prefs.getString(key(def.id, SUFFIX_LABEL), null) else null,
                connectedAtEpochMs = if (connected) prefs.getLong(key(def.id, SUFFIX_CONNECTED_AT), 0L) else 0L,
                verified = connected && prefs.getBoolean(key(def.id, SUFFIX_VERIFIED), false),
                expiresAtEpochMs = if (connected) prefs.getLong(key(def.id, SUFFIX_EXPIRES_AT), 0L) else 0L,
                hasRefreshToken = connected &&
                    prefs.getString(key(def.id, SUFFIX_REFRESH), null)?.isNotBlank() == true,
                grantedScopes = if (connected) {
                    prefs.getString(key(def.id, SUFFIX_GRANTED_SCOPES), null)
                        ?.split(' ')?.filter { it.isNotBlank() } ?: emptyList()
                } else {
                    emptyList()
                },
                verifyErrorBn = if (connected) {
                    prefs.getString(key(def.id, SUFFIX_VERIFY_ERROR), null)
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                },
            )
        }
    }

    private fun key(connectorId: String, suffix: String) = "connector.$connectorId.$suffix"

    companion object {
        private val sharedStatuses =
            MutableStateFlow<Map<String, ConnectorStatus>>(emptyMap())

        // Serialises handshake save/peek/consume/clear across every
        // ConnectorStore instance in the process (pass-3 L3).
        private val handshakeLock = Any()

        // Serialises credential check+write across every store
        // instance (pass-4 M3), so a generation check and the write
        // it guards cannot be split by a disconnect/reconnect.
        private val credentialLock = Any()

        // Per-connector connect generation (pass-4 M3), process-wide
        // like sharedStatuses: bumped by saveToken/disconnect and by
        // a Google client-ID change (ConnectorConfig.setClientId).
        // Refresh/callback capture it before networking and abort
        // their store write if it moved. Process death resets it,
        // which is safe: in-flight work dies with the process too.
        private val generations = ConcurrentHashMap<String, AtomicLong>()

        internal fun bumpGeneration(connectorId: String): Long =
            generations.computeIfAbsent(connectorId) { AtomicLong(0L) }
                .incrementAndGet()

        /** Pending OAuth handshakes older than this are treated as absent. */
        private const val OAUTH_HANDSHAKE_MAX_AGE_MS = 10 * 60 * 1000L

        private const val PREFS_NAME = "connector_tokens_encrypted"
        private const val SUFFIX_TOKEN = "token"
        private const val SUFFIX_REFRESH = "refresh_token"
        private const val SUFFIX_LABEL = "account_label"
        private const val SUFFIX_CONNECTED_AT = "connected_at"
        private const val SUFFIX_VERIFIED = "verified"
        private const val SUFFIX_EXPIRES_AT = "expires_at"
        private const val SUFFIX_GRANTED_SCOPES = "granted_scopes"
        private const val SUFFIX_VERIFY_ERROR = "verify_error"
        private const val SUFFIX_OAUTH_STATE = "oauth_state"
        private const val SUFFIX_OAUTH_VERIFIER = "oauth_verifier"
        private const val SUFFIX_OAUTH_AT = "oauth_started_at"
        private const val SUFFIX_OAUTH_REDIRECT = "oauth_redirect_uri"
        private const val SUFFIX_OAUTH_CLIENT_ID = "oauth_client_id"
        private val OAUTH_SUFFIXES = listOf(
            SUFFIX_OAUTH_STATE, SUFFIX_OAUTH_VERIFIER, SUFFIX_OAUTH_AT,
            SUFFIX_OAUTH_REDIRECT, SUFFIX_OAUTH_CLIENT_ID,
        )
        private val ALL_SUFFIXES = listOf(
            SUFFIX_TOKEN, SUFFIX_REFRESH, SUFFIX_LABEL, SUFFIX_CONNECTED_AT,
            SUFFIX_VERIFIED, SUFFIX_EXPIRES_AT, SUFFIX_GRANTED_SCOPES,
            SUFFIX_VERIFY_ERROR,
        ) + OAUTH_SUFFIXES

        @Volatile
        private var wipeNoticePending = false

        private const val NOTICE_PREFS_NAME = "connector_store_notices"
        private const val KEY_WIPE_NOTICE = "wipe_notice_pending"

        /**
         * True once after a corrupted-keyset wipe destroyed stored
         * tokens, so the UI can explain why everything disconnected
         * instead of silently showing it (pass-2 M6). Consuming clears
         * it. The flag is persisted in plain prefs (pass-3 L7 — it is
         * a boolean, not a secret) so process death between the wipe
         * and opening Connectors no longer loses the explanation; the
         * in-memory flag is only a fallback if that write failed.
         */
        fun consumeWipeNotice(context: Context): Boolean {
            val prefs = runCatching {
                context.applicationContext
                    .getSharedPreferences(NOTICE_PREFS_NAME, Context.MODE_PRIVATE)
            }.getOrNull()
            val persisted = prefs?.getBoolean(KEY_WIPE_NOTICE, false) == true
            if (persisted) {
                runCatching { prefs?.edit()?.remove(KEY_WIPE_NOTICE)?.commit() }
            }
            val pending = wipeNoticePending || persisted
            wipeNoticePending = false
            return pending
        }

        private fun recordWipeNotice(context: Context) {
            wipeNoticePending = true
            runCatching {
                context.applicationContext
                    .getSharedPreferences(NOTICE_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_WIPE_NOTICE, true).commit()
            }
        }

        private fun openEncryptedPrefs(context: Context): SharedPreferences {
            try {
                return createEncryptedPrefs(context)
            } catch (e: Exception) {
                if (e !is IOException && e !is java.security.GeneralSecurityException) {
                    throw e
                }
                // A transient Keystore failure must not destroy every
                // credential (pass-2 M6): retry once WITHOUT deleting.
                try {
                    return createEncryptedPrefs(context)
                } catch (retryFailure: Exception) {
                    if (retryFailure !is IOException &&
                        retryFailure !is java.security.GeneralSecurityException
                    ) {
                        throw retryFailure
                    }
                }
                // Still unreadable: corrupted keyset / invalidated master
                // key (known EncryptedSharedPreferences failure after
                // keystore changes) would otherwise crash every launch
                // forever, because the store is opened eagerly in init.
                // Fail closed: wipe only the unreadable encrypted file,
                // then retry ONCE. Tokens are lost and the user
                // reconnects; there is still no plaintext fallback. If
                // this retry also fails, that exception propagates loudly.
                // Delete ONLY this store's file. Never delete the shared
                // master-key alias: keys/pool/pairing/push stores share
                // it and would be orphaned permanently.
                runCatching { context.deleteSharedPreferences(PREFS_NAME) }
                val prefs = createEncryptedPrefs(context)
                recordWipeNotice(context)
                return prefs
            }
        }

        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}

/**
 * Non-secret connector configuration (OAuth client ids) in plain preferences.
 * A client id is not a secret; a client secret must never be stored or shipped.
 *
 * Gmail/Calendar/Drive share ONE Google client id (pass-2 H2): the
 * manifest can only declare one redirect scheme, so three separately
 * pasted ids could never all work. Legacy per-connector Google keys are
 * read as a fallback once and cleared on the next save.
 */
class ConnectorConfig(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun clientId(connectorId: String): String? {
        val def = Connectors.byId(connectorId)
        val raw = if (def?.isGoogle == true) {
            prefs.getString(KEY_GOOGLE_CLIENT_ID, null)
                ?: ConnectorDef.GOOGLE_IDS.firstNotNullOfOrNull { legacyId ->
                    prefs.getString("client_id.$legacyId", null)
                }
        } else {
            prefs.getString("client_id.$connectorId", null)
        }
        // Normalise on read too, so a value stored before normalisation
        // existed is still sent in canonical form (pass-2 L3).
        return if (def != null) {
            normalizeClientId(def, raw)
        } else {
            raw?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    /**
     * Store (or clear, when blank) a client id. Callers must validate
     * with [clientIdValidationErrorBn] first. Returns the commit result.
     */
    fun setClientId(connectorId: String, clientId: String?): Boolean {
        val def = Connectors.byId(connectorId)
        val normalized = if (def != null) {
            normalizeClientId(def, clientId)
        } else {
            clientId?.trim()?.takeIf { it.isNotEmpty() }
        }
        // Pass-4 M3: tokens are bound to the client that issued them;
        // changing the shared Google id invalidates in-flight
        // refresh/callback work for every Google connector. Bump
        // before the commit so no stale write can land in between
        // (a failed commit leaves generations bumped, which only
        // aborts in-flight work conservatively).
        if (def?.isGoogle == true) {
            for (googleId in ConnectorDef.GOOGLE_IDS) {
                ConnectorStore.bumpGeneration(googleId)
            }
        }
        val editor = prefs.edit()
        if (def?.isGoogle == true) {
            if (normalized == null) {
                editor.remove(KEY_GOOGLE_CLIENT_ID)
            } else {
                editor.putString(KEY_GOOGLE_CLIENT_ID, normalized)
            }
            // One shared id: legacy per-connector keys must not shadow it.
            for (legacyId in ConnectorDef.GOOGLE_IDS) {
                editor.remove("client_id.$legacyId")
            }
        } else if (normalized == null) {
            editor.remove("client_id.$connectorId")
        } else {
            editor.putString("client_id.$connectorId", normalized)
        }
        // commit(), not apply(): the value must survive process death
        // before the browser round-trip (pass-2 M5/L4).
        return editor.commit()
    }

    /**
     * Pass-3 L6: legacy per-connector Google client ids disagree with
     * each other and no shared id is saved yet, so [clientId] silently
     * picks the first and tokens bound to another legacy id fail
     * forever while showing connected. The card warns and asks the
     * user to save one shared id (which clears the legacy keys).
     */
    fun hasConflictingLegacyGoogleClientIds(): Boolean {
        if (prefs.getString(KEY_GOOGLE_CLIENT_ID, null) != null) return false
        val legacy = ConnectorDef.GOOGLE_IDS.mapNotNull { legacyId ->
            prefs.getString("client_id.$legacyId", null)
                ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        }
        return legacyGoogleClientIdConflict(legacy)
    }

    /**
     * Honest "config needed" check: an available OAuth connector with no
     * client id configured cannot start a sign-in yet. PAT/share and
     * unavailable connectors never need app config.
     */
    fun needsConfig(def: ConnectorDef): Boolean =
        def.available && def.isOAuth && clientId(def.id) == null

    companion object {
        private const val PREFS_NAME = "connector_config"
        private const val KEY_GOOGLE_CLIENT_ID = "client_id.google_shared"
    }
}

/** True when legacy Google client-id values contain >1 distinct id. Pure. */
internal fun legacyGoogleClientIdConflict(values: List<String>): Boolean =
    values.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().size > 1

/**
 * Pass-4 M3 refresh-write guard: a refresh may store its result only
 * when the credential it refreshed is still the stored one — same
 * connect generation (no disconnect/reconnect/client-ID change) and
 * same refresh token. Null expectations mean "unguarded" (legacy
 * callers). Pure; unit-tested.
 */
internal fun refreshWriteAllowed(
    expectedGeneration: Long?,
    currentGeneration: Long,
    expectedRefreshToken: String?,
    currentRefreshToken: String?,
): Boolean =
    (expectedGeneration == null || expectedGeneration == currentGeneration) &&
        (expectedRefreshToken == null ||
            expectedRefreshToken == currentRefreshToken)
