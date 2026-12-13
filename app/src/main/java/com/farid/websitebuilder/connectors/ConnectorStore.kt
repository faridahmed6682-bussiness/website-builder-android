package com.farid.websitebuilder.connectors

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    private val _statuses = MutableStateFlow<Map<String, ConnectorStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ConnectorStatus>> = _statuses.asStateFlow()

    init {
        refresh()
    }

    fun status(connectorId: String): ConnectorStatus =
        _statuses.value[connectorId] ?: ConnectorStatus(connectorId, connected = false)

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
        prefs.edit()
            .putString(key(connectorId, SUFFIX_TOKEN), token.trim())
            .putString(key(connectorId, SUFFIX_LABEL), accountLabel)
            .putLong(key(connectorId, SUFFIX_CONNECTED_AT), System.currentTimeMillis())
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), verified)
            .putLong(key(connectorId, SUFFIX_EXPIRES_AT), expiresAtEpochMs)
            .apply {
                if (refreshToken != null) {
                    putString(key(connectorId, SUFFIX_REFRESH), refreshToken)
                } else {
                    remove(key(connectorId, SUFFIX_REFRESH))
                }
            }
            .apply()
        refresh()
    }

    /** Mark an already-saved token verified (e.g. after a successful call). */
    fun markVerified(connectorId: String, accountLabel: String? = null) {
        if (!isConnected(connectorId)) return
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
        prefs.edit().apply {
            for (suffix in ALL_SUFFIXES) remove(key(connectorId, suffix))
        }.apply()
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
        prefs.edit()
            .putString(key(connectorId, SUFFIX_OAUTH_STATE), state)
            .putString(key(connectorId, SUFFIX_OAUTH_VERIFIER), codeVerifier)
            .apply()
    }

    /** Returns (state, codeVerifier) and clears them, or null if none pending. */
    fun consumeOAuthHandshake(connectorId: String): Pair<String, String>? {
        val state = prefs.getString(key(connectorId, SUFFIX_OAUTH_STATE), null)
        val verifier = prefs.getString(key(connectorId, SUFFIX_OAUTH_VERIFIER), null)
        prefs.edit()
            .remove(key(connectorId, SUFFIX_OAUTH_STATE))
            .remove(key(connectorId, SUFFIX_OAUTH_VERIFIER))
            .apply()
        return if (state.isNullOrBlank() || verifier.isNullOrBlank()) null else state to verifier
    }

    private fun refresh() {
        _statuses.value = Connectors.ALL.associate { def ->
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
        private const val PREFS_NAME = "connector_tokens_encrypted"
        private const val SUFFIX_TOKEN = "token"
        private const val SUFFIX_REFRESH = "refresh_token"
        private const val SUFFIX_LABEL = "account_label"
        private const val SUFFIX_CONNECTED_AT = "connected_at"
        private const val SUFFIX_VERIFIED = "verified"
        private const val SUFFIX_EXPIRES_AT = "expires_at"
        private const val SUFFIX_OAUTH_STATE = "oauth_state"
        private const val SUFFIX_OAUTH_VERIFIER = "oauth_verifier"
        private val ALL_SUFFIXES = listOf(
            SUFFIX_TOKEN, SUFFIX_REFRESH, SUFFIX_LABEL, SUFFIX_CONNECTED_AT,
            SUFFIX_VERIFIED, SUFFIX_EXPIRES_AT, SUFFIX_OAUTH_STATE, SUFFIX_OAUTH_VERIFIER,
        )

        private fun openEncryptedPrefs(context: Context): SharedPreferences {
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
