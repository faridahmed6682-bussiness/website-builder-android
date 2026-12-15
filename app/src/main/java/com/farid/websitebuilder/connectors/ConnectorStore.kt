package com.farid.websitebuilder.connectors

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import com.farid.websitebuilder.BuildConfig
import com.farid.websitebuilder.keys.KeyCodec
import com.farid.websitebuilder.keys.encryptedPrefs
import com.farid.websitebuilder.keys.encryptedPrefsAcknowledgeReset
import com.farid.websitebuilder.keys.encryptedPrefsIsMemoryOnly
import com.farid.websitebuilder.keys.encryptedPrefsWasReset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * S10 — Encrypted connector token storage.
 *
 * Tokens live ONLY in EncryptedSharedPreferences (AES-256, key in the
 * Android Keystore), opened through the shared keys-slice factory
 * ([encryptedPrefs]). If encrypted storage cannot be opened the file
 * is NEVER deleted (parity-wave H3, mirroring pass-5 auth H1 in
 * KeyStore): a transient keystore failure (locked/busy after reboot
 * or restore) is indistinguishable from corruption after two immediate
 * retries, and deleting destroyed every GitHub + Google credential.
 * Instead the factory falls back to process memory with a reset flag
 * and retries creation throttled; on recovery memory writes migrate
 * into the intact file. While memory-only, saves/handshakes/scoping
 * refuse (see [storageIsMemoryOnly]) so nothing is silently lost and
 * unscoped on-disk rows can never be claimed by the wrong account.
 * There is deliberately NO plaintext fallback.
 *
 * The token value is never exposed to the UI: [ConnectorStatus] carries no
 * secret, and [tokenFor] is for API clients only. Nothing here logs tokens.
 *
 * Account scoping (slice C, mirroring keys/KeyStore): a credential is
 * stamped with the hash of the Firebase uid signed in when it was
 * connected ("" = connected signed-out / legacy pre-scoping row).
 * [scopeToAccount] on sign-in QUARANTINES another account's credentials
 * (moved to `q:<uidHash>:connector.…` rows, never deleted) and restores
 * this account's; unbound credentials are claimed by the signing-in
 * account. Sign-out ([noteSignedOut]) keeps the outgoing account's
 * connections usable on this device — exactly like the key pool — and
 * the next DIFFERENT account's sign-in quarantines them, so no account
 * ever inherits another's connector tokens. A failed scope blocks token
 * use in-process until a scope succeeds (fail closed), and
 * [markScopePending] blocks it from the moment a sign-in is seen —
 * before the async scope runs — so the previous account's tokens are
 * never usable (or newly stamped) in the pending window (H1).
 */

/**
 * Outcome of binding connector credentials to a signed-in account.
 * Callers MUST surface [noticeBn] (AuthManager merges it into the
 * scope notice) so a quarantine/restore/claim is never silent.
 */
data class ConnectorScopeResult(
    val outcome: Outcome,
    /** Previous account's connections quarantined (not deleted). */
    val quarantined: Int = 0,
    /** This account's quarantined connections restored. */
    val restored: Int = 0,
    /** Unbound (signed-out / legacy) connections claimed. */
    val claimedUnbound: Int = 0,
    /** This account's connections left quarantined: an active
     *  connection for the same service already exists. */
    val restoreSkipped: Int = 0,
    /** Oldest quarantined connections evicted over the cap. */
    val quarantineEvicted: Int = 0,
) {
    enum class Outcome { BOUND, FAILED }

    val isBound: Boolean get() = outcome == Outcome.BOUND

    /** English user notice, or null when nothing worth saying happened. */
    fun noticeBn(): String? = when {
        outcome == Outcome.FAILED ->
            "Connector connections could not be linked to this account — " +
                "connector use is disabled for safety. " +
                "Sign in again and try again."
        quarantined > 0 || restored > 0 || claimedUnbound > 0 ||
            restoreSkipped > 0 || quarantineEvicted > 0 -> buildString {
            if (quarantined > 0) {
                append(
                    "${quarantined} connector connection(s) from the previous account " +
                        "were not deleted — they are kept separate; sign in to that " +
                        "account again and they will come back. ",
                )
            }
            if (restored > 0) {
                append("Your ${restored} previous connector connection(s) have been restored. ")
            }
            if (claimedUnbound > 0) {
                append(
                    "${claimedUnbound} connector connection(s) connected while signed out " +
                        "have been linked to this account. ",
                )
            }
            if (restoreSkipped > 0) {
                append(
                    "Because an active connection for the same service exists, ${restoreSkipped} " +
                        "older connection(s) are still kept separate. ",
                )
            }
            if (quarantineEvicted > 0) {
                append(
                    "To stay within the storage limit, the oldest kept-separate " +
                        "${quarantineEvicted} connector connection(s) were deleted.",
                )
            }
        }.trim()
        else -> null
    }
}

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
    /**
     * Pass-5 M1 (GitHub): true only when the workflow scope was
     * granted through the explicit workflow opt-in flow (or a
     * workflow-scoped PAT paste). A legacy workflow grant without
     * this flag warns as excess scope on the card.
     */
    val gitHubWorkflowOptIn: Boolean = false,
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
    /**
     * Connect generation at launch (pass-5 M4). A disconnect /
     * reconnect / client-ID change while the browser is open bumps
     * the generation, and the callback must then refuse to save —
     * capturing the generation only at callback time (pass-4) made
     * everything between launch and callback invisible to the guard.
     * Generations are persisted (see [ConnectorStore.bumpGeneration])
     * so this survives the process death the handshake itself is
     * designed to survive. Null = handshake saved by an older build.
     */
    val connectGeneration: Long? = null,
)

class ConnectorStore internal constructor(
    private val prefsProvider: () -> SharedPreferences,
) {
    constructor(context: Context) : this(
        { encryptedPrefs(context.applicationContext, PREFS_NAME) },
    ) {
        noteContext(context.applicationContext)
    }

    // Resolved per access (mirroring keys/KeyStore): the shared
    // factory caches per file for the process and may replace a
    // memory-only fallback with a recovered encrypted instance on a
    // throttled retry; a captured instance would keep reading the
    // broken fallback (and its empty view) for this store's life.
    private val prefs: SharedPreferences get() = prefsProvider()

    /** True when encrypted storage had to fall back / was reset (H3). */
    val storageWasReset: Boolean
        get() = encryptedPrefsWasReset(PREFS_NAME)

    /**
     * True when writes would vanish on process death because the
     * encrypted file could not be opened (H3). Resolves [prefs]
     * FIRST so a due recovery retry runs before refusing. Keyed on
     * the factory's per-file flag, not `prefs is MemoryPrefs`, so
     * unit tests injecting MemoryPrefs directly stay writable.
     * Call off the main thread — a due retry touches the keystore.
     */
    val storageIsMemoryOnly: Boolean
        get() {
            prefs
            return encryptedPrefsIsMemoryOnly(PREFS_NAME)
        }

    /** UI showed the reset warning; stop warning forever. */
    fun acknowledgeStorageReset() =
        encryptedPrefsAcknowledgeReset(PREFS_NAME)

    // Shared across ALL ConnectorStore instances in this process: callers
    // legitimately create short-lived stores (e.g. MainActivity handling an
    // OAuth redirect while ConnectorsFragment holds its own store), and a
    // save/disconnect through any of them must update every collector.
    val statuses: StateFlow<Map<String, ConnectorStatus>> = sharedStatuses.asStateFlow()

    init {
        refresh()
    }

    fun status(connectorId: String): ConnectorStatus {
        val stored = sharedStatuses.value[connectorId]
            ?: return ConnectorStatus(connectorId, connected = false)
        // H1: derive the block live, not only at refresh() time —
        // markScopePending can land after the last refresh, and a
        // stale verified=true here would advertise the previous
        // account's tools in the pending window.
        if (stored.connected && scopeBlockedForHash != null &&
            stored.verified
        ) {
            return stored.copy(
                verified = false,
                verifyErrorBn = SCOPE_BLOCKED_VERIFY_ERROR,
            )
        }
        // Slice I: a Google grant carrying excess scopes is never
        // verified, however the stored flag reads (legacy grant,
        // refresh that widened, verify-again) — derive it live so
        // tools/pins refuse it until a clean reconnect.
        val def = Connectors.byId(connectorId)
        if (stored.connected && stored.verified && def != null &&
            def.isGoogle &&
            excessGrantedScopes(def, stored.grantedScopes).isNotEmpty()
        ) {
            return stored.copy(
                verified = false,
                verifyErrorBn = GOOGLE_EXCESS_SCOPE_ERROR,
            )
        }
        return stored
    }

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
        // Pass-5 M1 (GitHub): explicit workflow opt-in flag.
        workflowOptIn: Boolean = false,
        // Why this credential is saved unverified (e.g. GitHub App
        // authorized but not installed), shown on the card with the
        // re-verify action; tools stay unadvertised while unverified.
        // Ignored when [verified] is true.
        verifyErrorBn: String? = null,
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
        // Slice C / H1: while account scoping is pending or has
        // failed, a new credential must not land in the unscoped
        // pool either — it would be stamped with the previous
        // account (or "") and inherited by whoever scopes next.
        // Refuse; the caller surfaces the failure and the user
        // retries after signing in again.
        if (scopeBlockedForHash != null) return@synchronized false
        // H3: memory-only storage would lose the token on process
        // death while showing connected — refuse instead.
        if (storageIsMemoryOnly) return@synchronized false
        require(token.isNotBlank()) { "Token must not be blank" }
        // Bump BEFORE the write: any in-flight refresh/callback for
        // the previous credential is stale from this moment, even if
        // the commit below fails.
        bumpGeneration(connectorId)
        val editor = prefs.edit()
            .putString(key(connectorId, SUFFIX_TOKEN), token.trim())
            // Slice C: stamp the owning account (hash only; "" when
            // connected signed-out, claimed by the next sign-in).
            .putString(key(connectorId, SUFFIX_OWNER_HASH), sessionOwnerHash())
            // Pass-5 L2: a GitHub label is only stored with a
            // valid login shape; scopes are shape-sanitised so a
            // newline-bearing element cannot forge card lines.
            .putString(
                key(connectorId, SUFFIX_LABEL),
                cleanAccountLabel(connectorId, accountLabel),
            )
            .putLong(key(connectorId, SUFFIX_CONNECTED_AT), System.currentTimeMillis())
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), verified)
            .putLong(key(connectorId, SUFFIX_EXPIRES_AT), expiresAtEpochMs)
            .putString(
                key(connectorId, SUFFIX_GRANTED_SCOPES),
                sanitizeStoredScopes(connectorId, grantedScopes)
                    .joinToString(" "),
            )
            .putBoolean(
                key(connectorId, SUFFIX_WORKFLOW_OPT_IN),
                workflowOptIn && connectorId == Connectors.GITHUB.id,
            )
            .apply {
                if (!verified && !verifyErrorBn.isNullOrBlank()) {
                    putString(
                        key(connectorId, SUFFIX_VERIFY_ERROR),
                        verifyErrorBn.take(500),
                    )
                } else {
                    remove(key(connectorId, SUFFIX_VERIFY_ERROR))
                }
            }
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
        // Pass-5 L3: on commit failure Android has already updated
        // in-memory prefs — refresh status before throwing so the
        // status flow never diverges from what tokenFor() returns.
        if (!editor.commit()) {
            refresh()
            throw IllegalStateException(
                "Could not save token to encrypted storage",
            )
        }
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
        // Slice I: never persist verified=true for an excess-scope
        // Google grant (scopes being learned now, else stored) —
        // Verify-again must not re-verify a broader-than-read-only
        // token; only a clean reconnect can.
        val def = Connectors.byId(connectorId)
        if (def != null && def.isGoogle) {
            val effectiveScopes = grantedScopes
                ?: status(connectorId).grantedScopes
            if (excessGrantedScopes(def, effectiveScopes).isNotEmpty()) {
                return@synchronized false
            }
        }
        val editor = prefs.edit()
            .putBoolean(key(connectorId, SUFFIX_VERIFIED), true)
            .remove(key(connectorId, SUFFIX_VERIFY_ERROR))
        if (accountLabel != null) {
            editor.putString(
                key(connectorId, SUFFIX_LABEL),
                cleanAccountLabel(connectorId, accountLabel),
            )
        }
        if (grantedScopes != null) {
            editor.putString(
                key(connectorId, SUFFIX_GRANTED_SCOPES),
                sanitizeStoredScopes(connectorId, grantedScopes)
                    .joinToString(" "),
            )
        }
        val ok = editor.commit()
        // Pass-5 L3: refresh even on commit failure (in-memory
        // prefs already moved); a GitHub verify-state change bumps
        // the generation so pinned tool work refuses (pass-5 M2).
        refresh()
        if (ok && connectorId == Connectors.GITHUB.id) {
            bumpGeneration(connectorId)
        }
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
        refresh()
        if (ok && connectorId == Connectors.GITHUB.id) {
            bumpGeneration(connectorId)
        }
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
        // Slice C / H1: no refresh writes while scoping is
        // pending/blocked. H3: none into memory-only storage
        // either — the rotated token would vanish on death.
        if (scopeBlockedForHash != null) return@synchronized false
        if (storageIsMemoryOnly) return@synchronized false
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
                sanitizeStoredScopes(connectorId, grantedScopes)
                    .joinToString(" "),
            )
        }
        if (!editor.commit()) {
            refresh()
            throw IllegalStateException(
                "Could not save refreshed token to encrypted storage",
            )
        }
        refresh()
        // Pass-5 L3/M2: a GitHub refresh write bumps the
        // generation, so work pinned to the pre-refresh credential
        // refuses instead of writing under a changed token. (Google
        // keeps its generation: its refresh path guards a
        // subsequent markUnverified with the captured value.)
        if (connectorId == Connectors.GITHUB.id) {
            bumpGeneration(connectorId)
        }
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

    /**
     * Disconnect only if the stored credential is still the one
     * connected at [expectedConnectedAtEpochMs] (pass-5 M2).
     * connectedAt survives process death (unlike a generation
     * captured before death in older builds), so the
     * pending-disconnect replay can tell the old-client credential
     * it must erase from a fresh reconnect it must not touch.
     * Check + erase are atomic under credentialLock. Returns false
     * (nothing erased) on an identity mismatch.
     */
    fun disconnectIfConnectedAt(
        connectorId: String,
        expectedConnectedAtEpochMs: Long,
    ): Boolean = synchronized(credentialLock) {
        if (!pendingVictimIdentityMatches(
                expectedConnectedAtEpochMs,
                prefsLong(key(connectorId, SUFFIX_CONNECTED_AT)),
                tokenFor(connectorId) != null,
            )
        ) {
            false
        } else {
            disconnectLocked(connectorId)
        }
    }

    /**
     * The token to revoke (refresh, else access) ONLY if the stored
     * credential is still the one connected at
     * [expectedConnectedAtEpochMs] (pass-5 M2): capturing it under
     * credentialLock means a reconnect racing the revoke can never
     * have its fresh token read out and revoked at the provider.
     * Null on identity mismatch or no token. Same handling rules
     * as [tokenFor].
     */
    fun revokeTokenIfConnectedAt(
        connectorId: String,
        expectedConnectedAtEpochMs: Long,
    ): String? = synchronized(credentialLock) {
        if (!pendingVictimIdentityMatches(
                expectedConnectedAtEpochMs,
                prefsLong(key(connectorId, SUFFIX_CONNECTED_AT)),
                tokenFor(connectorId) != null,
            )
        ) {
            null
        } else {
            refreshTokenFor(connectorId) ?: tokenFor(connectorId)
        }
    }

    /**
     * Put back a previous refresh token after a reconnect whose
     * token response omitted one (pass-5 L1) — only when the
     * caller has verified the new credential belongs to the same
     * account label as the old one, and only onto the credential
     * [expectedGeneration] captured. Returns the commit result.
     */
    fun restoreRefreshToken(
        connectorId: String,
        refreshToken: String,
        expectedGeneration: Long,
    ): Boolean = synchronized(credentialLock) {
        // FIX2: scope-blocked like saveToken/updateOAuthAccessToken,
        // and refresh even on commit failure (pass-5 L3: in-memory
        // prefs already moved, so hasRefreshToken must not diverge
        // from what refreshTokenFor returns).
        if (refreshToken.isBlank() || storageIsMemoryOnly ||
            scopeBlockedForHash != null ||
            generation(connectorId) != expectedGeneration ||
            tokenFor(connectorId) == null
        ) {
            return@synchronized false
        }
        val ok = prefs.edit()
            .putString(key(connectorId, SUFFIX_REFRESH), refreshToken)
            .commit()
        refresh()
        ok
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

    /** Owner hash stamped on credentials saved right now ("" = unbound). */
    private fun sessionOwnerHash(): String =
        prefsString(META_SESSION_UID)
            ?.takeIf { it.isNotBlank() }
            ?.let { KeyCodec.uidHash(it) } ?: ""

    /** Account uid credentials are bound to, or null if never scoped. */
    fun ownerUid(): String? = synchronized(credentialLock) {
        prefsString(META_OWNER_UID)?.takeIf { it.isNotBlank() }
    }

    /** True while a pending/failed scope blocks token use (H1). */
    fun isScopeBlocked(): Boolean = scopeBlockedForHash != null

    /**
     * Bind connector credentials to [uid] (slice C, mirroring
     * KeyStore.scopeToAccount). NEVER deletes a connection: another
     * account's active credentials move to quarantine rows and are
     * restored when that account returns; this account's quarantined
     * credentials move back (unless an active connection for the same
     * service already exists — that one wins and the quarantined copy
     * stays, reported); unbound credentials (connected signed-out, or
     * legacy pre-scoping rows) are claimed by [uid] and reported.
     * Pending OAuth handshakes from a previous account/session are
     * dropped so a callback cannot land in this account. One commit;
     * on read/commit failure the result is FAILED and token use is
     * blocked in-process until a scope succeeds, so a failed scope
     * cannot leave the previous account's tokens usable. Callers must
     * pass the uid from FirebaseAuth (AuthManager enforces this).
     * Blocking IO: call off the main thread.
     */
    fun scopeToAccount(uid: String): ConnectorScopeResult =
        synchronized(credentialLock) {
            val clean = uid.trim()
            require(clean.isNotEmpty()) { "uid must not be blank" }
            val myHash = KeyCodec.uidHash(clean)
            // H3: never "succeed" scoping over the memory fallback.
            // Its empty view would stamp this uid as owner/session
            // in memory, those stamps would migrate over the real
            // file on recovery, and the previous account's on-disk
            // rows would then read as this account's with no block
            // left. Fail (block stays) until storage recovers and a
            // later scope runs against the real rows.
            if (storageIsMemoryOnly) {
                scopeBlockedForHash = myHash
                refresh()
                return ConnectorScopeResult(ConnectorScopeResult.Outcome.FAILED)
            }
            val all = runCatching { prefs.all }.getOrNull() ?: run {
                scopeBlockedForHash = myHash
                refresh()
                return ConnectorScopeResult(ConnectorScopeResult.Outcome.FAILED)
            }
            // Account actually changing? In-flight work pinned to a
            // generation must refuse from this moment, even if the
            // commit below fails (same rule as disconnect).
            val previousOwner = (all[META_OWNER_UID] as? String)
                ?.takeIf { it.isNotBlank() }
            val previousSession = (all[META_SESSION_UID] as? String)
                ?.takeIf { it.isNotBlank() }
            val accountChanged = previousOwner != clean ||
                (previousSession != null && previousSession != clean)
            if (accountChanged) {
                // FIX2: bump EVERY connector, not only ones holding a
                // token. A handshake launched under the previous
                // account for a not-yet-connected service has no token
                // row, so its generation never moved: a callback that
                // had already consumed the handshake (racing the row
                // removal below) could still save the previous
                // account's credential stamped as this account's.
                for (def in Connectors.ALL) bumpGeneration(def.id)
            }
            val editor = prefs.edit()
            var quarantined = 0
            // FIX2: active row quarantined over an existing
            // quarantined row for the same account+service destroys
            // the older copy — count it as evicted (reported), never
            // silently, and do not count it as a new quarantine group.
            var quarantineOverwritten = 0
            val quarantineOverwrittenPrefixes = mutableSetOf<String>()
            var restored = 0
            var claimed = 0
            var restoreSkipped = 0
            // Pass 1: active rows.
            for (def in Connectors.ALL) {
                if (accountChanged) {
                    // A handshake launched under the previous
                    // account/session must not complete into this one.
                    for (suffix in OAUTH_SUFFIXES) {
                        editor.remove(key(def.id, suffix))
                    }
                }
                if (rawTokenFor(def.id) == null) continue
                val ownerHash =
                    prefsString(key(def.id, SUFFIX_OWNER_HASH)).orEmpty()
                when {
                    ownerHash == myHash -> Unit // already this account's
                    ownerHash.isEmpty() -> {
                        bumpGeneration(def.id)
                        editor.putString(
                            key(def.id, SUFFIX_OWNER_HASH), myHash,
                        )
                        claimed++
                    }
                    else -> {
                        bumpGeneration(def.id)
                        val qPrefix = "q:$ownerHash:connector.${def.id}."
                        if ((all[qPrefix + SUFFIX_TOKEN] as? String)
                                ?.isNotBlank() == true
                        ) {
                            quarantineOverwritten++
                            quarantineOverwrittenPrefixes += qPrefix
                        }
                        moveRowLocked(
                            editor,
                            fromPrefix = "connector.${def.id}.",
                            toPrefix = qPrefix,
                            all = all,
                        )
                        quarantined++
                    }
                }
            }
            // Pass 2: restore this account's quarantined rows. An
            // active connection (kept or just claimed) wins; the
            // quarantined copy stays and is reported, never merged.
            for (def in Connectors.ALL) {
                val qPrefix = "q:$myHash:connector.${def.id}."
                if ((all[qPrefix + SUFFIX_TOKEN] as? String)
                        .isNullOrBlank()
                ) {
                    continue
                }
                // Active row survives pass 1 iff it was this
                // account's or unbound (claimed); another account's
                // was just quarantined, freeing the slot.
                val activeOwner =
                    prefsString(key(def.id, SUFFIX_OWNER_HASH)).orEmpty()
                val slotTaken = rawTokenFor(def.id) != null &&
                    (activeOwner == myHash || activeOwner.isEmpty())
                if (slotTaken) {
                    restoreSkipped++
                } else {
                    bumpGeneration(def.id)
                    moveRowLocked(
                        editor,
                        fromPrefix = qPrefix,
                        toPrefix = "connector.${def.id}.",
                        all = all,
                    )
                    editor.putString(
                        key(def.id, SUFFIX_OWNER_HASH), myHash,
                    )
                    restored++
                }
            }
            // Pass 3: cap total quarantine, oldest first, reported.
            var quarantineEvicted = 0
            val quarantinedGroups = quarantinedGroupPrefixes(all)
            // Post-move total: pre-existing groups, minus the ones
            // just restored, plus the ones just quarantined.
            val totalQuarantined = quarantinedGroups.size - restored +
                quarantined - quarantineOverwritten
            if (totalQuarantined > MAX_QUARANTINED_CONNECTORS) {
                var excess = totalQuarantined - MAX_QUARANTINED_CONNECTORS
                val oldestFirst = quarantinedGroups.sortedBy { prefix ->
                    (all[prefix + SUFFIX_CONNECTED_AT] as? Number)
                        ?.toLong() ?: 0L
                }
                for (prefix in oldestFirst) {
                    if (excess <= 0) break
                    // Never evict this account's rows in the scope
                    // that just promised to keep/restore them, nor a
                    // row just (re)written this pass — its snapshot
                    // connectedAt is the overwritten copy's, so it
                    // could sort "oldest" and evict the fresh row.
                    if (prefix.startsWith("q:$myHash:")) continue
                    if (prefix in quarantineOverwrittenPrefixes) continue
                    for (suffix in CREDENTIAL_SUFFIXES) {
                        editor.remove(prefix + suffix)
                    }
                    quarantineEvicted++
                    excess--
                }
            }
            editor.putString(META_OWNER_UID, clean)
            editor.putString(META_SESSION_UID, clean)
            val committed = runCatching { editor.commit() }
                .getOrDefault(false)
            if (!committed) {
                scopeBlockedForHash = myHash
                refresh()
                return ConnectorScopeResult(
                    ConnectorScopeResult.Outcome.FAILED,
                )
            }
            // Clear the block only if it is this account's (a stale
            // scope must not unblock a newer account's session).
            if (scopeBlockedForHash == myHash) scopeBlockedForHash = null
            refresh()
            ConnectorScopeResult(
                outcome = ConnectorScopeResult.Outcome.BOUND,
                quarantined = quarantined,
                restored = restored,
                claimedUnbound = claimed,
                restoreSkipped = restoreSkipped,
                quarantineEvicted = quarantineEvicted +
                    quarantineOverwritten,
            )
        }

    /**
     * Mark the signed-in session ended (AuthManager.signOut /
     * external revocation). Like the key pool, the outgoing account's
     * connections stay usable on this device while signed out; the
     * next DIFFERENT account's [scopeToAccount] quarantines them.
     * Credentials connected after this are unbound and claimed by the
     * next sign-in. A pending OAuth handshake launched under the
     * outgoing session is dropped. Owner-guarded: a late cleanup
     * after a new account scoped touches nothing of theirs.
     * [previousUid] null means the caller verified nobody is signed
     * in. Returns commit success.
     */
    fun noteSignedOut(previousUid: String? = null): Boolean =
        synchronized(credentialLock) {
            val blocked = scopeBlockedForHash
            if (blocked != null &&
                (previousUid == null ||
                    blocked == KeyCodec.uidHash(previousUid))
            ) {
                scopeBlockedForHash = null
            }
            val stamp = runCatching {
                prefsString(META_SESSION_UID)
            }
            if (stamp.isFailure) return false
            val current = stamp.getOrNull()?.takeIf { it.isNotBlank() }
            if (current == null) {
                refresh()
                return true
            }
            if (previousUid != null && current != previousUid) {
                return true // a newer session's stamp: leave it
            }
            // FIX2: same handshake race as scopeToAccount — a
            // callback that consumed the handshake just before
            // sign-out must not save afterwards as an unbound
            // credential the next account then claims.
            for (def in Connectors.ALL) bumpGeneration(def.id)
            val editor = prefs.edit().remove(META_SESSION_UID)
            for (def in Connectors.ALL) {
                for (suffix in OAUTH_SUFFIXES) {
                    editor.remove(key(def.id, suffix))
                }
            }
            val ok = runCatching { editor.commit() }.getOrDefault(false)
            refresh()
            ok
        }

    /** Quarantined connection groups held for other accounts. */
    fun quarantinedCount(): Int = synchronized(credentialLock) {
        runCatching { quarantinedGroupPrefixes(prefs.all).size }
            .getOrDefault(0)
    }

    /**
     * Delete every quarantined connection (manual escape hatch for a
     * shared phone, mirroring KeyStore.purgeQuarantined). Returns
     * groups deleted, or -1 when storage could not be read/committed.
     */
    fun purgeQuarantined(): Int = synchronized(credentialLock) {
        val all = runCatching { prefs.all }.getOrNull() ?: return -1
        val groups = quarantinedGroupPrefixes(all)
        if (groups.isEmpty()) return 0
        val editor = prefs.edit()
        for (prefix in groups) {
            for (suffix in CREDENTIAL_SUFFIXES) editor.remove(prefix + suffix)
        }
        if (runCatching { editor.commit() }.getOrDefault(false)) {
            groups.size
        } else {
            -1
        }
    }

    /** Move one credential row between key prefixes in [editor]. */
    private fun moveRowLocked(
        editor: SharedPreferences.Editor,
        fromPrefix: String,
        toPrefix: String,
        all: Map<String, *>,
    ) {
        for (suffix in CREDENTIAL_SUFFIXES) {
            val value = all[fromPrefix + suffix]
            when (value) {
                is String -> editor.putString(toPrefix + suffix, value)
                is Long -> editor.putLong(toPrefix + suffix, value)
                is Boolean -> editor.putBoolean(toPrefix + suffix, value)
                is Int -> editor.putInt(toPrefix + suffix, value)
                else -> editor.remove(toPrefix + suffix)
            }
            editor.remove(fromPrefix + suffix)
        }
        // Handshakes never travel with a quarantined credential.
        for (suffix in OAUTH_SUFFIXES) editor.remove(fromPrefix + suffix)
    }

    /** `q:<hash>:connector.<id>.` prefixes holding a token in [all]. */
    private fun quarantinedGroupPrefixes(
        all: Map<String, *>,
    ): List<String> = all.keys.mapNotNull { name ->
        if (!name.startsWith("q:") ||
            !name.endsWith("." + SUFFIX_TOKEN)
        ) {
            null
        } else {
            name.removeSuffix(SUFFIX_TOKEN)
                .takeIf {
                    (all[name] as? String)?.isNotBlank() == true
                }
        }
    }.distinct()

    /** Current connect generation for [connectorId] (pass-4 M3). */
    fun generation(connectorId: String): Long =
        generations.computeIfAbsent(connectorId) {
            AtomicLong(persistedGeneration(connectorId))
        }.get()

    /**
     * The stored token, for API clients ONLY. Never render, log, copy to the
     * clipboard, or put in an intent extra.
     */
    fun tokenFor(connectorId: String): String? =
        // Slice C fail-closed: while account scoping has failed, no
        // token leaves the store — the active rows may still be the
        // previous account's. Disconnect (erase) stays possible.
        if (scopeBlockedForHash != null) {
            null
        } else {
            prefsString(key(connectorId, SUFFIX_TOKEN))
                ?.takeIf { it.isNotBlank() }
        }

    /** OAuth refresh token, same handling rules as [tokenFor]. */
    fun refreshTokenFor(connectorId: String): String? =
        if (scopeBlockedForHash != null) {
            null
        } else {
            prefsString(key(connectorId, SUFFIX_REFRESH))
                ?.takeIf { it.isNotBlank() }
        }

    /**
     * FIX2: connect generation + refresh token captured atomically
     * under credentialLock. Reading them separately let a
     * disconnect/reconnect slip between the reads, so a refresh
     * could spend the NEW credential's refresh token (possibly
     * rotating it) under the OLD generation and then discard the
     * result. Refresh token is null while scope-blocked, exactly
     * like [refreshTokenFor].
     */
    fun refreshCredentialSnapshot(connectorId: String): Pair<Long, String?> =
        synchronized(credentialLock) {
            generation(connectorId) to refreshTokenFor(connectorId)
        }

    /** Raw token read bypassing the scope block; store-internal only. */
    private fun rawTokenFor(connectorId: String): String? =
        prefsString(key(connectorId, SUFFIX_TOKEN))
            ?.takeIf { it.isNotBlank() }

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
        connectGeneration: Long? = null,
    ): Boolean = synchronized(handshakeLock) { saveOAuthHandshakeLocked(
        connectorId, state, codeVerifier, redirectUri, clientId,
        connectGeneration,
    ) }

    private fun saveOAuthHandshakeLocked(
        connectorId: String,
        state: String,
        codeVerifier: String,
        redirectUri: String? = null,
        clientId: String? = null,
        connectGeneration: Long? = null,
    ): Boolean {
        // Slice C / H1: do not launch a sign-in whose callback save
        // would be refused by a pending/failed scope; H3: nor one
        // whose handshake lives only in memory and dies with the
        // process during the browser round-trip. False = caller
        // must not launch.
        if (scopeBlockedForHash != null) return false
        if (storageIsMemoryOnly) return false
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
        // Pass-5 M4: pin the launch generation alongside state/PKCE.
        if (connectGeneration == null) {
            editor.remove(key(connectorId, SUFFIX_OAUTH_GENERATION))
        } else {
            editor.putLong(key(connectorId, SUFFIX_OAUTH_GENERATION), connectGeneration)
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
        val state = prefsString(key(connectorId, SUFFIX_OAUTH_STATE))
        val verifier = prefsString(key(connectorId, SUFFIX_OAUTH_VERIFIER))
        val redirectUri = prefsString(key(connectorId, SUFFIX_OAUTH_REDIRECT))
        val clientId = prefsString(key(connectorId, SUFFIX_OAUTH_CLIENT_ID))
        val startedAt = prefsLong(key(connectorId, SUFFIX_OAUTH_AT))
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
                // contains(), not a 0 default: generation 0 is a
                // real launch generation (never bumped yet), and
                // only a pre-pass-5 handshake lacks the key.
                connectGeneration = if (
                    prefs.contains(key(connectorId, SUFFIX_OAUTH_GENERATION))
                ) {
                    prefsLong(key(connectorId, SUFFIX_OAUTH_GENERATION))
                } else {
                    null
                },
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

    // FIX2: type-safe prefs reads. SharedPreferences typed getters
    // throw ClassCastException when a stored value has another type
    // (an Int connected_at from an older build / restored backup —
    // moveRowLocked already anticipates Int rows and preserves them,
    // after which refresh()'s getLong crashed every store creation).
    // A wrong-typed value reads as absent / numeric-converted, never
    // as a crash on the connect path.
    private fun prefsString(name: String): String? =
        runCatching { prefs.getString(name, null) }.getOrNull()

    private fun prefsLong(name: String): Long =
        runCatching { prefs.getLong(name, 0L) }.getOrElse {
            (runCatching { prefs.all[name] }.getOrNull() as? Number)
                ?.toLong() ?: 0L
        }

    private fun prefsBoolean(name: String): Boolean =
        runCatching { prefs.getBoolean(name, false) }.getOrDefault(false)

    private fun refresh() = synchronized(credentialLock) {
        // Pass-5 L3: refresh under credentialLock (re-entrant for
        // callers already holding it) — an init-time refresh racing
        // a save/disconnect could otherwise publish a stale/mixed
        // snapshot (ghost connected+verified after disconnect).
        sharedStatuses.value = Connectors.ALL.associate { def ->
            val connected = prefsString(key(def.id, SUFFIX_TOKEN))?.isNotBlank() == true
            val grantedScopes = if (connected) {
                sanitizeStoredScopes(
                    def.id,
                    prefsString(key(def.id, SUFFIX_GRANTED_SCOPES))
                        ?.split(' ')?.filter { it.isNotBlank() }
                        ?: emptyList(),
                )
            } else {
                emptyList()
            }
            // Slice I: excess Google scopes => unverified (see
            // status()'s live derivation; both must agree).
            val googleExcess = connected && def.isGoogle &&
                excessGrantedScopes(def, grantedScopes).isNotEmpty()
            def.id to ConnectorStatus(
                connectorId = def.id,
                connected = connected,
                accountLabel = if (connected) {
                    cleanAccountLabel(
                        def.id,
                        prefsString(key(def.id, SUFFIX_LABEL)),
                    )
                } else {
                    null
                },
                connectedAtEpochMs = if (connected) prefsLong(key(def.id, SUFFIX_CONNECTED_AT)) else 0L,
                // Slice C: while scoping is blocked the card must
                // not advertise a verified, usable connection.
                // Slice I: neither may an excess-scope Google grant.
                verified = connected && scopeBlockedForHash == null &&
                    !googleExcess &&
                    prefsBoolean(key(def.id, SUFFIX_VERIFIED)),
                expiresAtEpochMs = if (connected) prefsLong(key(def.id, SUFFIX_EXPIRES_AT)) else 0L,
                hasRefreshToken = connected &&
                    prefsString(key(def.id, SUFFIX_REFRESH))?.isNotBlank() == true,
                grantedScopes = grantedScopes,
                gitHubWorkflowOptIn = connected &&
                    def.id == Connectors.GITHUB.id &&
                    prefsBoolean(key(def.id, SUFFIX_WORKFLOW_OPT_IN)),
                verifyErrorBn = if (connected && scopeBlockedForHash != null) {
                    SCOPE_BLOCKED_VERIFY_ERROR
                } else if (googleExcess) {
                    GOOGLE_EXCESS_SCOPE_ERROR
                } else if (connected) {
                    prefsString(key(def.id, SUFFIX_VERIFY_ERROR))
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                },
            )
        }
    }

    /**
     * FIX2: account label as stored/rendered. GitHub labels keep the
     * strict login shape; other providers' labels (Gmail address,
     * Calendar id) lose control characters/newlines and are capped,
     * so a provider-supplied label cannot forge extra card lines.
     */
    private fun cleanAccountLabel(
        connectorId: String,
        label: String?,
    ): String? = if (connectorId == Connectors.GITHUB.id) {
        label?.takeIf { isValidGitHubLogin(it) }
    } else {
        label?.filterNot { it.isISOControl() }?.trim()
            ?.take(320)?.takeIf { it.isNotBlank() }
    }

    /**
     * Pass-5 L2: scopes as stored/rendered. GitHub scopes get the
     * strict shape check; other providers (Google scope URLs)
     * only lose whitespace/control-bearing elements, which could
     * forge card lines after the space-joined round-trip.
     */
    private fun sanitizeStoredScopes(
        connectorId: String,
        scopes: List<String>,
    ): List<String> = if (connectorId == Connectors.GITHUB.id) {
        sanitizeGitHubGrantedScopes(scopes)
    } else {
        scopes.map { it.trim() }
            .filter { scope ->
                scope.isNotEmpty() &&
                    scope.none { it.isWhitespace() || it.code < 0x20 }
            }
            .distinct()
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
        // their store write if it moved.
        //
        // Pass-5 M4: the counter is PERSISTED (plain prefs — a
        // monotonic number is not a secret) and re-seeded on first
        // use after process death. The OAuth handshake pins the
        // launch generation and is itself designed to survive the
        // browser round-trip killing the process; an in-memory-only
        // counter resetting to 0 would refuse every such callback
        // (or, worse, coincidentally match a stale one).
        private val generations = ConcurrentHashMap<String, AtomicLong>()

        @Volatile
        private var appContextRef: Context? = null

        internal fun noteContext(context: Context) {
            if (appContextRef == null) {
                appContextRef = context.applicationContext
            }
        }

        private const val GENERATION_PREFS_NAME = "connector_generations"

        private fun persistedGeneration(connectorId: String): Long =
            runCatching {
                appContextRef
                    ?.getSharedPreferences(GENERATION_PREFS_NAME, Context.MODE_PRIVATE)
                    ?.getLong(connectorId, 0L)
            }.getOrNull() ?: 0L

        internal fun bumpGeneration(connectorId: String): Long =
            // Serialised so two concurrent bumps cannot persist out
            // of order (a lower value overwriting a higher one would
            // resurrect a stale generation after process death).
            // Re-entrant for saveToken/disconnect, which already
            // hold credentialLock.
            synchronized(credentialLock) {
                val next = generations.computeIfAbsent(connectorId) {
                    AtomicLong(persistedGeneration(connectorId))
                }.incrementAndGet()
                // commit(): the bump must be durable before the
                // credential write it guards, or process death could
                // rewind the counter under a pinned handshake. A
                // failed commit fails closed — the in-memory value
                // still guards this process, and a post-death
                // callback mismatch just asks the user to retry.
                runCatching {
                    appContextRef
                        ?.getSharedPreferences(
                            GENERATION_PREFS_NAME, Context.MODE_PRIVATE,
                        )
                        ?.edit()?.putLong(connectorId, next)?.commit()
                }
                next
            }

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
        private const val SUFFIX_WORKFLOW_OPT_IN = "workflow_opt_in"
        private const val SUFFIX_OWNER_HASH = "owner_hash"
        private const val META_OWNER_UID = "meta.owner_uid"
        private const val META_SESSION_UID = "meta.session_uid"

        /** Total quarantined connections kept across accounts. */
        private const val MAX_QUARANTINED_CONNECTORS = 55

        private const val SCOPE_BLOCKED_VERIFY_ERROR: String =
            "The connection could not be linked to the account — " +
                "use is disabled for safety; sign in again."

        /**
         * Slice C / H1 scope block: hash of the account whose
         * scoping is pending or failed; token use/save is refused
         * process-wide until a scope for that account succeeds
         * (or it signs out, owner-guarded in [noteSignedOut]).
         */
        @Volatile
        private var scopeBlockedForHash: String? = null

        /** Hash of the account a pending/failed scope blocks, or null. */
        internal fun connectorScopeBlockedHash(): String? =
            scopeBlockedForHash

        /**
         * Block connector token use until scoping for [uid]
         * completes (H1, mirroring keys' markKeyScopePending):
         * AuthManager calls this synchronously on the auth
         * callback / refresh / sign-in result BEFORE launching
         * async scoping, closing the window where the new
         * session could use (or newly stamp) the previous
         * account's tokens. No storage is touched, so it is
         * main-thread safe and never waits on credentialLock —
         * a scope in flight for the previous account must not
         * delay the block (its success clears only its own hash).
         * Cleared only by a successful [scopeToAccount] for this
         * uid or an owner-guarded [noteSignedOut].
         */
        internal fun markScopePending(uid: String) {
            scopeBlockedForHash = KeyCodec.uidHash(uid.trim())
            // Cards/collectors must stop advertising verified at
            // once; status() also derives this live (H1).
            sharedStatuses.update { current ->
                current.mapValues { (_, status) ->
                    if (status.connected && status.verified) {
                        status.copy(
                            verified = false,
                            verifyErrorBn = SCOPE_BLOCKED_VERIFY_ERROR,
                        )
                    } else {
                        status
                    }
                }
            }
        }
        private const val SUFFIX_OAUTH_STATE = "oauth_state"
        private const val SUFFIX_OAUTH_VERIFIER = "oauth_verifier"
        private const val SUFFIX_OAUTH_AT = "oauth_started_at"
        private const val SUFFIX_OAUTH_REDIRECT = "oauth_redirect_uri"
        private const val SUFFIX_OAUTH_CLIENT_ID = "oauth_client_id"
        private const val SUFFIX_OAUTH_GENERATION = "oauth_generation"
        private val OAUTH_SUFFIXES = listOf(
            SUFFIX_OAUTH_STATE, SUFFIX_OAUTH_VERIFIER, SUFFIX_OAUTH_AT,
            SUFFIX_OAUTH_REDIRECT, SUFFIX_OAUTH_CLIENT_ID,
            SUFFIX_OAUTH_GENERATION,
        )
        /** Credential row suffixes (quarantine/restore move these). */
        private val CREDENTIAL_SUFFIXES = listOf(
            SUFFIX_TOKEN, SUFFIX_REFRESH, SUFFIX_LABEL, SUFFIX_CONNECTED_AT,
            SUFFIX_VERIFIED, SUFFIX_EXPIRES_AT, SUFFIX_GRANTED_SCOPES,
            SUFFIX_VERIFY_ERROR, SUFFIX_WORKFLOW_OPT_IN, SUFFIX_OWNER_HASH,
        )
        private val ALL_SUFFIXES = CREDENTIAL_SUFFIXES + OAUTH_SUFFIXES

        private const val NOTICE_PREFS_NAME = "connector_store_notices"
        private const val KEY_WIPE_NOTICE = "wipe_notice_pending"

        /**
         * True once when saved connections could not be read, so
         * the UI can explain instead of silently showing
         * everything disconnected. Two sources: a legacy wipe
         * notice persisted by an older build (which deleted the
         * file — H3 removed that), and the shared factory's
         * reset flag for the current memory-fallback behaviour
         * (file kept intact, recovery retried throttled).
         * Consuming clears both so it does not nag; recovery
         * clears the reset flag by itself.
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
            val reset = encryptedPrefsWasReset(PREFS_NAME)
            if (reset) encryptedPrefsAcknowledgeReset(PREFS_NAME)
            return persisted || reset
        }
    }
}

/**
 * Non-secret connector configuration (OAuth client ids) in plain preferences.
 * A client id is not a secret; a client secret must never be stored or shipped.
 *
 * The Google connectors share ONE client id (pass-2 H2): the
 * manifest can only declare one redirect scheme, so separately
 * pasted ids could never all work. Legacy per-connector Google keys are
 * read as a fallback once and cleared on the next save.
 *
 * S9: when nothing is pasted, the client id baked into this build
 * (derived at build time from google-services.json Android
 * oauth_client entries, or GOOGLE_OAUTH_CLIENT_ID when set —
 * the same values that derived the manifest redirect schemes) is the default, so the
 * user never pastes the same id a second time. A pasted id still
 * overrides it; clearing the paste returns to the built-in one.
 */
class ConnectorConfig(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        // setClientId bumps generations without a store instance;
        // the persisted counter needs a context (pass-5 M4).
        ConnectorStore.noteContext(context)
    }

    /**
     * The client id the user actually pasted (shared Google key,
     * else a legacy per-connector key), with NO build-time
     * default. The dialog pre-fills from this, so a built-in id
     * is never copied into prefs just by opening/saving it.
     */
    fun pastedClientId(connectorId: String): String? {
        val def = Connectors.byId(connectorId)
        val raw = if (def?.isGoogle == true) {
            // FIX2: a blank stored value (older build / restored
            // prefs) must not shadow a valid legacy id — `?:` alone
            // treated "" as present and normalised it to null.
            prefs.getString(KEY_GOOGLE_CLIENT_ID, null)
                ?.takeIf { it.isNotBlank() }
                ?: ConnectorDef.GOOGLE_IDS.firstNotNullOfOrNull { legacyId ->
                    prefs.getString("client_id.$legacyId", null)
                        ?.takeIf { it.isNotBlank() }
                }
        } else {
            prefs.getString("client_id.$connectorId", null)
        }
        return validatedClientId(def, raw)
    }

    /**
     * Built-in Google client id for this APK: candidates baked in
     * at build time (google-services.json Android clients, or the
     * GOOGLE_OAUTH_CLIENT_ID override), selected by this build's
     * actual signing-certificate SHA-1 so the pinned-release and
     * older-key clients each land on the build Google registered
     * them for. Null only when the build carries no candidate.
     */
    fun builtInGoogleClientId(): String? {
        cachedBuiltInGoogleClientId?.let { return it }
        val candidates = listOf(
            BuiltInGoogleClient(
                BuildConfig.GOOGLE_OAUTH_CLIENT_ID,
                BuildConfig.GOOGLE_OAUTH_CERT_SHA1,
            ),
            BuiltInGoogleClient(
                BuildConfig.GOOGLE_OAUTH_CLIENT_ID_2,
                BuildConfig.GOOGLE_OAUTH_CERT_SHA1_2,
            ),
        )
        val selected = selectBuiltInGoogleClientId(
            candidates, signingCertSha1(),
        )
        cachedBuiltInGoogleClientId = selected
        return selected
    }

    /** SHA-1 (hex) of this APK's signing certificate, or null. */
    private fun signingCertSha1(): String? = runCatching {
        val pm = appContext.packageManager
        val signature = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(
                appContext.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            ).signingInfo?.apkContentsSigners?.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(
                appContext.packageName,
                PackageManager.GET_SIGNATURES,
            ).signatures?.firstOrNull()
        }
        signature?.let {
            MessageDigest.getInstance("SHA-1").digest(it.toByteArray())
                .joinToString("") { byte -> "%02x".format(byte) }
        }
    }.getOrNull()

    /** True when this build carries a usable built-in Google id. */
    fun hasBuiltInGoogleClientId(): Boolean =
        resolveGoogleClientId(null, builtInGoogleClientId())
            ?.let {
                clientIdValidationErrorBn(Connectors.GMAIL, it) == null
            } == true

    /**
     * Effective id after saving [raw] for [def]: a blank Google
     * paste falls back to the built-in id, so "clear the paste"
     * under a built-in build is NOT a client-id change and must
     * not disconnect anything (S9). Pure apart from BuildConfig.
     */
    fun clientIdAfterSave(def: ConnectorDef, raw: String?): String? =
        if (def.isGoogle) {
            resolveGoogleClientId(raw, builtInGoogleClientId())
        } else {
            normalizeClientId(def, raw)
        }

    fun clientId(connectorId: String): String? {
        val def = Connectors.byId(connectorId)
        val raw = if (def?.isGoogle == true) {
            // S9: pasted override first, built-in default second.
            resolveGoogleClientId(
                pastedClientId(connectorId),
                builtInGoogleClientId(),
            )
        } else {
            prefs.getString("client_id.$connectorId", null)
        }
        return validatedClientId(def, raw)
    }

    private fun validatedClientId(
        def: ConnectorDef?,
        raw: String?,
    ): String? {
        // Normalise on read too, so a value stored before normalisation
        // existed is still sent in canonical form (pass-2 L3).
        val normalized = if (def != null) {
            normalizeClientId(def, raw)
        } else {
            raw?.trim()?.takeIf { it.isNotEmpty() }
        }
        // Pass-5 M3: a GitHub value stored before shape validation
        // (e.g. a pasted PAT) is never read back, pre-filled, or
        // sent as client_id. FIX2: same for every connector — a
        // stored Google client secret (GOCSPX-…) or Facebook app
        // secret was read back, pre-filled into the dialog, and sent
        // as client_id because only GitHub had the read guard.
        return if (def != null && normalized != null &&
            clientIdValidationErrorBn(def, normalized) != null
        ) {
            null
        } else {
            normalized
        }
    }

    /**
     * Store (or clear, when blank) a client id. Callers must validate
     * with [clientIdValidationErrorBn] first. Returns the commit result.
     */
    fun setClientId(connectorId: String, clientId: String?): Boolean {
        val def = Connectors.byId(connectorId)
        // Pass-5 M3: never persist a rejected-shape GitHub value
        // (pasted PAT/client secret) in plaintext prefs, whoever
        // the caller is. Blank (clear) stays allowed. FIX2: the
        // guard covers every connector, not only GitHub — a Google
        // client secret pasted into the Google field reached plain
        // prefs through any caller that skipped UI validation.
        if (def != null && !clientId.isNullOrBlank() &&
            clientIdValidationErrorBn(def, clientId) != null
        ) {
            return false
        }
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
        // FIX2: blank shared value is absent (see clientId), so
        // conflicting legacy ids still warn instead of being masked.
        if (!prefs.getString(KEY_GOOGLE_CLIENT_ID, null)
                .isNullOrBlank()
        ) {
            return false
        }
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
        // Signing cert never changes within an install; resolve once.
        @Volatile
        private var cachedBuiltInGoogleClientId: String? = null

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

/**
 * Pass-5 M3/M4: work that captured a connect generation before
 * networking (re-verify, disconnect, OAuth callback) may only
 * write its result while that generation is still current. A null
 * capture (handshake saved by an older build) is unguarded, like
 * [refreshWriteAllowed]. Pure; unit-tested.
 */
internal fun generationStillCurrent(
    capturedGeneration: Long?,
    currentGeneration: Long,
): Boolean = capturedGeneration == null ||
    capturedGeneration == currentGeneration

/**
 * Pass-5 M2: a pending-disconnect victim is still the credential
 * the marker was written for only when it is connected with the
 * exact connectedAt the marker recorded. A missing/zero recorded
 * identity (marker from an older build, or a credential that never
 * recorded connectedAt) never matches — replay must not guess and
 * revoke/erase what may be a fresh reconnect. Pure; unit-tested.
 */
internal fun pendingVictimIdentityMatches(
    expectedConnectedAtEpochMs: Long?,
    currentConnectedAtEpochMs: Long,
    connected: Boolean,
): Boolean = connected &&
    expectedConnectedAtEpochMs != null &&
    expectedConnectedAtEpochMs > 0L &&
    expectedConnectedAtEpochMs == currentConnectedAtEpochMs

/**
 * Pass-5 M2 marker encoding: victim id to connectedAt, as
 * "id=epochMs,id=epochMs" in one prefs string (connector ids
 * contain neither ',' nor '='). Pure; unit-tested.
 */
internal fun encodePendingVictimIdentities(
    identities: Map<String, Long>,
): String = identities.entries
    .filter { it.key.isNotBlank() && it.value > 0L }
    .joinToString(",") { it.key + "=" + it.value }

internal fun decodePendingVictimIdentities(
    encoded: String?,
): Map<String, Long> = encoded.orEmpty().split(',')
    .mapNotNull { entry ->
        val id = entry.substringBefore('=', "").trim()
        val at = entry.substringAfter('=', "").trim().toLongOrNull()
        if (id.isBlank() || at == null || at <= 0L) null else id to at
    }.toMap()

/**
 * Pass-5 M4: connectors a client-ID change must disconnect, from
 * the CURRENT connected set — recomputed immediately before the
 * save, not snapshotted when the first dialog was tapped, so a
 * connection completing while the confirmation dialog sat open is
 * not stranded verified under the old client. Google ids share
 * one client id, so every connected Google connector is affected;
 * other providers only themselves. Pure; unit-tested.
 */
internal fun clientIdChangeAffectedIds(
    isGoogle: Boolean,
    defId: String,
    googleIds: List<String>,
    connectedIds: Set<String>,
): List<String> = if (isGoogle) {
    googleIds.filter { it in connectedIds }
} else if (defId in connectedIds) {
    listOf(defId)
} else {
    emptyList()
}
