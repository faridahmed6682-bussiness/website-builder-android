package com.farid.websitebuilder.connectors

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.security.KeyStore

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
) {
    val expired: Boolean
        get() = connected && expiresAtEpochMs in 1 until System.currentTimeMillis()
}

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
    ) {
        require(token.isNotBlank()) { "Token must not be blank" }
        val editor = prefs.edit()
            .putString(key(connectorId, SUFFIX_TOKEN), token.trim())
            .putString(key(connectorId, SUFFIX_LABEL), accountLabel)
            .putLong(key(connectorId, SUFFIX_CONNECTED_AT), System.currentTimeMillis())
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), verified)
            .putLong(key(connectorId, SUFFIX_EXPIRES_AT), expiresAtEpochMs)
            .apply {
                if (!refreshToken.isNullOrBlank()) {
                    putString(key(connectorId, SUFFIX_REFRESH), refreshToken)
                } else {
                    remove(key(connectorId, SUFFIX_REFRESH))
                }
                // A saved credential supersedes any pending OAuth handshake;
                // a stale verifier must not let a later redirect overwrite it.
                remove(key(connectorId, SUFFIX_OAUTH_STATE))
                remove(key(connectorId, SUFFIX_OAUTH_VERIFIER))
                remove(key(connectorId, SUFFIX_OAUTH_AT))
            }
        // commit(), not apply(): the process may be killed right after an
        // OAuth redirect returns, and an async write could lose the token.
        check(editor.commit()) { "Could not save token to encrypted storage" }
        refresh()
    }

    /** Mark an already-saved token verified (e.g. after a successful call). */
    fun markVerified(connectorId: String, accountLabel: String? = null) {
        if (tokenFor(connectorId) == null) return
        prefs.edit()
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), true)
            .apply {
                if (accountLabel != null) putString(key(connectorId, SUFFIX_LABEL), accountLabel)
            }
            .apply()
        refresh()
    }

    /** Disconnect: erase token, refresh token and all metadata. */
    fun disconnect(connectorId: String) {
        // commit(): a disconnect must not be undone by process death
        // before an async apply() flush reaches disk.
        prefs.edit().apply {
            for (suffix in ALL_SUFFIXES) remove(key(connectorId, suffix))
        }.commit()
        refresh()
    }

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

    fun saveOAuthHandshake(connectorId: String, state: String, codeVerifier: String) {
        // commit(): the user now leaves for the browser and Android may kill
        // this process; the verifier must already be on disk when the
        // redirect comes back, or the sign-in can never complete.
        prefs.edit()
            .putString(key(connectorId, SUFFIX_OAUTH_STATE), state)
            .putString(key(connectorId, SUFFIX_OAUTH_VERIFIER), codeVerifier)
            .putLong(key(connectorId, SUFFIX_OAUTH_AT), System.currentTimeMillis())
            .commit()
    }

    /** Returns (state, codeVerifier) and clears them, or null if none pending. */
    fun consumeOAuthHandshake(connectorId: String): Pair<String, String>? {
        val state = prefs.getString(key(connectorId, SUFFIX_OAUTH_STATE), null)
        val verifier = prefs.getString(key(connectorId, SUFFIX_OAUTH_VERIFIER), null)
        val startedAt = prefs.getLong(key(connectorId, SUFFIX_OAUTH_AT), 0L)
        // Single-use: clear (durably) whatever the outcome, so a captured
        // redirect can never be replayed after a crash or a failed check.
        prefs.edit()
            .remove(key(connectorId, SUFFIX_OAUTH_STATE))
            .remove(key(connectorId, SUFFIX_OAUTH_VERIFIER))
            .remove(key(connectorId, SUFFIX_OAUTH_AT))
            .commit()
        // An abandoned handshake must not stay valid forever: without an
        // expiry, anyone who later obtains a code for this client could
        // inject it with the still-pending state (account-linking CSRF).
        val fresh = startedAt > 0L &&
            System.currentTimeMillis() - startedAt in 0..OAUTH_HANDSHAKE_MAX_AGE_MS
        return if (!fresh || state.isNullOrBlank() || verifier.isNullOrBlank()) {
            null
        } else {
            state to verifier
        }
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
            )
        }
    }

    private fun key(connectorId: String, suffix: String) = "connector.$connectorId.$suffix"

    companion object {
        private val sharedStatuses =
            MutableStateFlow<Map<String, ConnectorStatus>>(emptyMap())

        /** Pending OAuth handshakes older than this are treated as absent. */
        private const val OAUTH_HANDSHAKE_MAX_AGE_MS = 10 * 60 * 1000L

        private const val PREFS_NAME = "connector_tokens_encrypted"
        private const val SUFFIX_TOKEN = "token"
        private const val SUFFIX_REFRESH = "refresh_token"
        private const val SUFFIX_LABEL = "account_label"
        private const val SUFFIX_CONNECTED_AT = "connected_at"
        private const val SUFFIX_VERIFIED = "verified"
        private const val SUFFIX_EXPIRES_AT = "expires_at"
        private const val SUFFIX_OAUTH_STATE = "oauth_state"
        private const val SUFFIX_OAUTH_VERIFIER = "oauth_verifier"
        private const val SUFFIX_OAUTH_AT = "oauth_started_at"
        private val ALL_SUFFIXES = listOf(
            SUFFIX_TOKEN, SUFFIX_REFRESH, SUFFIX_LABEL, SUFFIX_CONNECTED_AT,
            SUFFIX_VERIFIED, SUFFIX_EXPIRES_AT, SUFFIX_OAUTH_STATE, SUFFIX_OAUTH_VERIFIER,
            SUFFIX_OAUTH_AT,
        )

        private fun openEncryptedPrefs(context: Context): SharedPreferences =
            try {
                createEncryptedPrefs(context)
            } catch (e: Exception) {
                // A corrupted keyset / invalidated master key (known
                // EncryptedSharedPreferences failure after keystore changes)
                // would otherwise crash every launch forever, because the
                // store is opened eagerly in init. Fail closed instead:
                // wipe the unreadable encrypted file and its master key,
                // then retry ONCE. Tokens are lost and the user reconnects;
                // there is still no plaintext fallback. If the retry also
                // fails, that exception propagates loudly.
                if (e is IOException || e is java.security.GeneralSecurityException) {
                    runCatching { context.deleteSharedPreferences(PREFS_NAME) }
                    runCatching {
                        KeyStore.getInstance("AndroidKeyStore").apply {
                            load(null)
                            // MasterKey.Builder's default alias.
                            if (containsAlias(MASTER_KEY_ALIAS)) {
                                deleteEntry(MASTER_KEY_ALIAS)
                            }
                        }
                    }
                    createEncryptedPrefs(context)
                } else {
                    throw e
                }
            }

        private const val MASTER_KEY_ALIAS = "_androidx_security_master_key_"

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
 */
class ConnectorConfig(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun clientId(connectorId: String): String? =
        prefs.getString("client_id.$connectorId", null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setClientId(connectorId: String, clientId: String?) {
        prefs.edit().apply {
            if (clientId.isNullOrBlank()) remove("client_id.$connectorId")
            else putString("client_id.$connectorId", clientId.trim())
        }.apply()
    }

    /**
     * Honest "config needed" check: an OAuth connector with no client id
     * configured cannot start a sign-in yet. PAT connectors never need app
     * config — only the user's own token.
     */
    fun needsConfig(def: ConnectorDef): Boolean =
        def.isOAuth && clientId(def.id) == null

    companion object {
        private const val PREFS_NAME = "connector_config"
    }
}
