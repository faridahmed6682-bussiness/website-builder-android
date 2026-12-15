package com.farid.websitebuilder.auth

import android.content.Context
import android.content.Intent
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.connectors.ConnectorScopeResult
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.keys.AccountScopeResult
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.keyScopeBlockedHash
import com.farid.websitebuilder.keys.markKeyScopePending
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Signed-in account, display-safe fields only. Never carries a token. */
data class AuthUser(
    val uid: String,
    val email: String?,
    val displayName: String?,
    val photoUrl: String?,
)

/** Current sign-in state for the UI to render. */
sealed interface AuthState {
    /**
     * Firebase is not set up in this build (no google-services.json was
     * present at build time, so the google-services plugin never ran and
     * there is no default_web_client_id). The app must keep working in
     * local / keyless mode; sign-in UI should explain, not crash.
     */
    data class NotConfigured(val reason: String) : AuthState

    data object SignedOut : AuthState

    data class SignedIn(val user: AuthUser) : AuthState
}

/**
 * Google sign-in through Firebase Auth (play-services-auth account picker
 * -> Google ID token -> Firebase credential), the same Firebase project
 * the website uses, so the uid matches the website's
 * `nexus_users/{uid}` tree (key pools, settings).
 *
 * Graceful when unconfigured: every entry point checks [isConfigured]
 * first and reports [AuthState.NotConfigured] / null / a failed [Result]
 * instead of throwing. `default_web_client_id` is resolved by resource
 * name at runtime on purpose: the resource only exists when
 * google-services.json was present at build time, so referencing
 * `R.string.default_web_client_id` directly would break compilation of
 * builds without it.
 *
 * No token is ever logged or stored by this class; [idToken] hands the
 * short-lived Firebase ID token to the caller (SiteClient sign-in) only.
 */
class AuthManager(context: Context) {

    private val appContext: Context = context.applicationContext

    /** Web OAuth client id from google-services.json, or null if absent. */
    private val webClientId: String? by lazy {
        val resId = appContext.resources.getIdentifier(
            "default_web_client_id",
            "string",
            appContext.packageName,
        )
        if (resId == 0) {
            null
        } else {
            runCatching { appContext.getString(resId) }.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    /**
     * True only when Firebase initialised (google-services config baked
     * into the build) AND a web client id is available for the Google
     * account picker. Checked live, never cached at construction, because
     * FirebaseApp auto-init happens through a content provider whose
     * timing relative to our construction is not guaranteed.
     */
    val isConfigured: Boolean
        get() {
            if (webClientId == null) return false
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                // No auto-init happened; one explicit attempt (returns null
                // when the config resources are absent).
                runCatching { FirebaseApp.initializeApp(appContext) }
            }
            return FirebaseApp.getApps(appContext).isNotEmpty()
        }

    // Never SignedIn over an unscoped pool (audit M2): the listener
    // fires immediately, scopes on IO, then publishes SignedIn.
    private val _state = MutableStateFlow<AuthState>(
        if (isConfigured) {
            AuthState.SignedOut
        } else {
            AuthState.NotConfigured(NOT_CONFIGURED_REASON)
        },
    )

    /** Observable sign-in state; starts at the persisted Firebase session. */
    val state: StateFlow<AuthState> = _state.asStateFlow()

    @Volatile
    private var authListener: FirebaseAuth.AuthStateListener? = null

    /**
     * Bengali notice from the latest account scoping (quarantine /
     * restore / claim / failure), or null. WIRING (ui/MainActivity):
     * collect this and toast non-null values, and replace the
     * `auth.idToken()` + `SiteClient.signIn(token)` handoff with
     * `auth.signInToSite()` so expectedUid + forced-refresh retry
     * actually run (audit M2/H2). KeysUi already shows the notice.
     */
    private val _scopeNoticeBn = MutableStateFlow<String?>(null)
    val scopeNoticeBn: StateFlow<String?> = _scopeNoticeBn.asStateFlow()

    /**
     * One-shot scope notices (audit H1/M2): emitted exactly once per
     * scoping that produced a notice, never replayed to a panel
     * opened later. [scopeNoticeBn] remains for callers that read
     * the latest value after sign-in; a later idempotent scope no
     * longer overwrites it with null (see publishScopeNotice).
     */
    private val _scopeNoticeEvents = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 4,
    )
    val scopeNoticeEvents: SharedFlow<String> =
        _scopeNoticeEvents.asSharedFlow()

    // Pass-5 M1/L2: per-instance notice state (was companion-static,
    // so a recreated manager suppressed notices its collectors had
    // never seen) with an unconsumed-pending slot: exactly one
    // surface toasts a notice, and a panel that subscribes after
    // the one-shot event fired can still catch up from
    // [pendingScopeNotice] instead of losing it to replay=0.
    private val noticeTracker = ScopeNoticeTracker()

    /**
     * Latest scope notice nobody has toasted yet, with its publish
     * time, or null. Catch-up path for a Keys panel first opened
     * during/after sign-in (pass-5 M1).
     */
    fun pendingScopeNotice(): Pair<String, Long>? =
        noticeTracker.pending()?.let { it.text to it.atMs }

    /**
     * Claim the toast for [text]: true only for the first caller.
     * Every surface that toasts a scope notice must consume first
     * (MainActivity included), or the same notice toasts once per
     * live collector (pass-5 M1).
     */
    fun consumeScopeNotice(text: String): Boolean =
        noticeTracker.consume(text)

    /** Uid the pool was last successfully bound to (pass-5 M2). */
    @Volatile
    private var lastScopedUid: String? = null

    @Volatile
    private var lastScopeBound: Boolean = false

    /** Last uid seen signed in; signed-out cleanup targets it (M3). */
    @Volatile
    private var lastKnownUid: String? = null

    /**
     * Restoring-session guard: while a persisted/new session is
     * being scoped on IO, [state] still reads SignedOut (SignedIn
     * publishes only after scoping, audit M2), so without this a
     * duplicate listener fire / panel refresh re-marked scope
     * pending (blocking key use again) and launched a second
     * scoping, and the sign-in button visible in that window
     * could launch the account picker against a session that is
     * already restoring. No new AuthState subtype: WorkingPanel's
     * exhaustive `when` over AuthState lives outside auth/, so a
     * Restoring state would break its compile; [isRestoringSession]
     * exposes the window instead.
     */
    private val restoreTracker = AuthRestoreTracker()

    /** True while a session restore/scope is in flight. */
    val isRestoringSession: Boolean
        get() = restoreTracker.restoringUid() != null

    // Scoping decrypts every key row + commits: never on the main
    // thread (audit M6). Generation guard drops stale completions.
    private val scopeJob = SupervisorJob()
    private val scopeExecutor = CoroutineScope(scopeJob + Dispatchers.IO)
    private val scopeGeneration = AtomicInteger(0)

    init {
        ensureAuthListener()
    }

    /**
     * Register the auth-state listener once Firebase is configured.
     * Called again from the public entry points: if Firebase auto-init
     * had not happened yet at construction, [isConfigured] was false
     * then and no listener exists, so sign-in/out would never reach
     * [state] for the life of this instance.
     */
    private fun ensureAuthListener() = synchronized(this) {
        if (authListener != null || !isConfigured) return@synchronized
        val listener = FirebaseAuth.AuthStateListener { auth ->
            val user = auth.currentUser
            if (user != null) {
                // Stale fire: a newer account is already current.
                // Acting on this snapshot would publish SignedIn
                // for the wrong account and mark its scope block
                // over the newer account's (see
                // markScopePendingIfCurrent).
                if (currentUser()?.uid != user.uid) {
                    return@AuthStateListener
                }
                lastKnownUid = user.uid
                if (user.uid == lastScopedUid && lastScopeBound &&
                    keyScopeBlockedHash() == null &&
                    ConnectorStore.connectorScopeBlockedHash() == null
                ) {
                    // Duplicate listener fire for the already-bound
                    // account (mirror refreshState pass-5 M2):
                    // re-marking scope pending would block key use
                    // process-wide for a no-op re-scope.
                    _state.value = AuthState.SignedIn(user.toAuthUser())
                } else if (!restoreTracker.begin(user.uid)) {
                    // Same session already restoring: the in-flight
                    // job publishes SignedIn; a second mark/scope
                    // here only extends the blocked window.
                } else {
                    // Account scoping (audit M2/H2) on sign-in AND on
                    // app start with a persisted session, on IO
                    // (M6): a different account never inherits the
                    // previous account's pairing/keys, and nothing
                    // is deleted — keys quarantine and restore on
                    // the owner's return. State publishes after
                    // scoping so UI never renders SignedIn over an
                    // unscoped pool.
                    if (!markScopePendingIfCurrent(user.uid)) {
                        // Superseded before the mark landed: the
                        // newer account's listener/scope owns the
                        // pending block and the state publish.
                        restoreTracker.finish(user.uid)
                        return@AuthStateListener
                    }
                    val generation = scopeGeneration.incrementAndGet()
                    val authUser = user.toAuthUser()
                    scopeExecutor.launch {
                        try {
                            scopeAccountNow(user.uid)
                            if (scopeGeneration.get() == generation &&
                                currentUser()?.uid == user.uid
                            ) {
                                _state.value =
                                    AuthState.SignedIn(authUser)
                            }
                        } finally {
                            // Release even if scoping threw, or the
                            // guard would block sign-in/refresh for
                            // the life of this instance.
                            restoreTracker.finish(user.uid)
                        }
                    }
                }
            } else {
                // Stale signed-out fire after a newer sign-in:
                // clearing the restore guard / bumping the
                // generation / publishing SignedOut here would
                // orphan the new account's in-flight scope.
                if (currentUser() != null) return@AuthStateListener
                restoreTracker.clear()
                scopeGeneration.incrementAndGet()
                _state.value = AuthState.SignedOut
                // External revocation (not explicit signOut): forget
                // an owned pairing + mark keys unbound-from-now, so
                // the device cannot keep acting as that account
                // (audit M2). Pairing presentation is already gated
                // on a signed-in uid in SiteClient.
                val outgoingUid = lastKnownUid
                scopeExecutor.launch {
                    // Pass-5 M3: serialized with scoping/sign-out
                    // under scopeLock and owner-guarded — a late
                    // cleanup must not clear a newer account's
                    // pairing, session stamp, or pending scope-block.
                    synchronized(scopeLock) {
                        if (currentUser() != null) return@synchronized
                        lastScopedUid = null
                        lastScopeBound = false
                        runCatching {
                            SiteClient(appContext)
                                .clearPairingIfOwner(outgoingUid)
                        }
                        runCatching {
                            KeyStore(appContext).noteSignedOut(outgoingUid)
                        }
                        runCatching {
                            ConnectorStore(appContext)
                                .noteSignedOut(outgoingUid)
                        }
                    }
                }
            }
        }
        // Publish before registering: addAuthStateListener fires the
        // listener immediately, and a re-entrant call must not register
        // a second one.
        authListener = listener
        runCatching { FirebaseAuth.getInstance().addAuthStateListener(listener) }
            .onFailure { authListener = null }
        Unit
    }

    /**
     * Mark key + connector scope pending for [uid] ONLY if it is
     * still the signed-in account, checked and marked atomically
     * under [scopeLock] (the lock scoping clears the block
     * under). A stale sign-in completion for account A landing
     * after account B signed in and scoped used to mark A's
     * pending block over B's cleared one; A's scope then failed
     * as stale without clearing it, blocking B's key/connector
     * use until the next refresh/sign-in. Returns false when
     * [uid] is no longer current (nothing was marked).
     */
    private fun markScopePendingIfCurrent(uid: String): Boolean =
        synchronized(scopeLock) {
            if (!shouldMarkScopePending(currentUser()?.uid, uid)) {
                false
            } else {
                markKeyScopePending(uid)
                // Parity-wave H1: connectors fail closed in the
                // same instant — no window where the previous
                // account's tokens are usable/stampable.
                ConnectorStore.markScopePending(uid)
                true
            }
        }

    private fun initialState(): AuthState = when {
        !isConfigured -> AuthState.NotConfigured(NOT_CONFIGURED_REASON)
        else -> currentUser()?.let { AuthState.SignedIn(it) } ?: AuthState.SignedOut
    }

    /** The persisted Firebase user, or null when signed out / unconfigured. */
    fun currentUser(): AuthUser? {
        if (!isConfigured) return null
        return runCatching { FirebaseAuth.getInstance().currentUser }
            .getOrNull()
            ?.toAuthUser()
    }

    /**
     * Intent for the Google account picker, to launch with
     * `startActivityForResult` / an ActivityResult launcher. Null when
     * Firebase is not configured — the UI should say so instead of
     * launching anything.
     */
    fun signInIntent(): Intent? {
        ensureAuthListener()
        // Restoring guard: state still reads SignedOut while a
        // persisted session scopes, so the sign-in button is
        // visible in that window — launching the picker then
        // races the restore of the very session it would pick.
        // Null (same as unconfigured) until restore publishes;
        // a stale restore for a no-longer-current uid is dropped.
        val restoringUid = restoreTracker.restoringUid()
        if (restoringUid != null) {
            if (currentUser()?.uid == restoringUid) return null
            restoreTracker.finish(restoringUid)
        }
        val client = googleSignInClient() ?: return null
        return client.signInIntent
    }

    /**
     * Complete sign-in from the account-picker result: Google ID token ->
     * Firebase credential -> Firebase session. On success [state] moves to
     * [AuthState.SignedIn]; the caller should then hand [idToken] to
     * SiteClient.signIn so the site mints/keeps this device's pairing.
     */
    suspend fun handleSignInResult(data: Intent?): Result<AuthUser> {
        if (!isConfigured) {
            return Result.failure(IllegalStateException(NOT_CONFIGURED_REASON))
        }
        if (data == null) {
            return Result.failure(IllegalStateException("Sign-in was cancelled."))
        }
        ensureAuthListener()
        return try {
            val account = try {
                GoogleSignIn.getSignedInAccountFromIntent(data).awaitTask()
            } catch (e: ApiException) {
                // 12501 = user cancelled the picker; keep the message plain.
                when (e.statusCode) {
                    12501 -> throw IllegalStateException("Sign-in was cancelled.")
                    // DEVELOPER_ERROR: the signing certificate's SHA-1 is
                    // not registered for this package in the Firebase
                    // console (or google-services.json predates it).
                    10 -> throw IllegalStateException(
                        "Google sign-in is not set up for this build " +
                            "(code 10: register the signing SHA-1 in Firebase).",
                    )
                    7 -> throw IllegalStateException(
                        "Google sign-in failed: no network connection (code 7).",
                    )
                    else -> throw IllegalStateException(
                        "Google sign-in failed (code ${e.statusCode}).",
                    )
                }
            }
            val googleIdToken = account.idToken
                ?: throw IllegalStateException(
                    "Google did not return an ID token — check the Firebase web client setup.",
                )
            val credential = GoogleAuthProvider.getCredential(googleIdToken, null)
            val result = FirebaseAuth.getInstance().signInWithCredential(credential).awaitTask()
            val user = result.user
                ?: throw IllegalStateException("Firebase sign-in returned no user.")
            // H1: block key + connector use before the async scope
            // below, even if the auth listener has not fired (or
            // failed to register) — the previous account's tokens
            // must not be usable in this session meanwhile. The
            // mark is current-guarded: a stale completion for an
            // account a newer sign-in already superseded must not
            // mark its pending block over the newer account's.
            if (!markScopePendingIfCurrent(user.uid)) {
                return Result.failure(
                    IllegalStateException(
                        "The signed-in account changed during sign-in.",
                    ),
                )
            }
            lastKnownUid = user.uid
            // Await scoping off-main and surface failure (M1/M6):
            // Firebase sign-in stands, but the caller is told keys
            // could not be scoped (key use stays blocked meanwhile).
            withContext(Dispatchers.IO) { scopeAccountNow(user.uid) }
            // This synchronous scope completes any restore the
            // listener started for the same uid (its queued job
            // then early-returns BOUND and re-publishes harmlessly).
            restoreTracker.finish(user.uid)
            if (currentUser()?.uid != user.uid) {
                return Result.failure(
                    IllegalStateException(
                        "The signed-in account changed during sign-in.",
                    ),
                )
            }
            _state.value = AuthState.SignedIn(user.toAuthUser())
            // Audit L2: Firebase sign-in STANDS even when key scoping
            // failed (key use stays blocked, notice published).
            // Returning failure told the user "sign-in failed" while
            // signed in and blocked site pairing entirely.
            // scopeAccountNow already published the notice (key or
            // pairing) through publishScopeNotice.
            Result.success(user.toAuthUser())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Fresh Firebase ID token for the signed-in user (for
     * `POST /api/google/signin`), or null when signed out / unconfigured /
     * the refresh fails. Never log the returned value.
     */
    suspend fun idToken(forceRefresh: Boolean = false): String? {
        if (!isConfigured) return null
        val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
            ?: return null
        return try {
            val token = user.getIdToken(forceRefresh).awaitTask().token
                ?.takeIf { it.isNotBlank() }
            // Account-switch guard: the fetch is async — if the
            // signed-in account changed while it ran, this token
            // belongs to the previous account and must not be
            // handed out as the current account's credential.
            if (currentUser()?.uid != user.uid) null else token
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Fresh Firebase ID token ONLY if [expectedUid] is still the
     * signed-in account, before and after the async fetch — the
     * site-free Bearer fallback's credential source
     * (SiteFreeAuthInterceptor captures the uid at request start
     * and passes it here). Null when signed out, unconfigured,
     * the account switched, or the refresh fails. Never log the
     * returned value; callers must not store it.
     */
    suspend fun idTokenForUid(expectedUid: String): String? {
        if (expectedUid.isBlank() || currentUser()?.uid != expectedUid) {
            return null
        }
        val token = idToken() ?: return null
        return if (currentUser()?.uid == expectedUid) token else null
    }

    /**
     * Bind pairing + on-device keys + connector tokens to [uid]
     * (audits M1/M2/H2, slice C).
     * The uid is validated against FirebaseAuth — an arbitrary uid
     * from a future caller can no longer quarantine the pool.
     * Failures are returned (never swallowed) and published to
     * [scopeNoticeBn]; a failed key scope blocks key use in-process
     * (KeyStore) until a scope succeeds. Blocking IO: call off-main.
     */
    fun scopeAccountNow(uid: String): AccountScopeResult =
        // Audit H1: ONE process-wide lock across every AuthManager
        // instance (listener, explicit await, refreshState, panels).
        // Scoping never runs concurrently, and work whose uid is no
        // longer current is dropped before it can clear a newer
        // account's pending block or overwrite its notice.
        synchronized(scopeLock) {
            val current = currentUser()?.uid
            if (current == null || current != uid) {
                // Stale scope: publish nothing, touch nothing. The
                // newer account's pending block stays in force.
                return AccountScopeResult(AccountScopeResult.Outcome.FAILED)
            }
            // Pass-5 M2: already bound to this uid with no pending
            // block — a full re-scope (decrypt every row, commit,
            // pairing check, notice re-publish) on every
            // WorkingPanel refresh flickered key use to blocked and
            // re-nagged the pairing notice. Sign-out and auth
            // changes clear lastScopedUid, so claim/quarantine
            // still runs whenever the account actually changes.
            if (uid == lastScopedUid && lastScopeBound &&
                keyScopeBlockedHash() == null &&
                ConnectorStore.connectorScopeBlockedHash() == null
            ) {
                return AccountScopeResult(AccountScopeResult.Outcome.BOUND)
            }
            // H1: direct callers (panels, handleSignInResult) get
            // the same pending block the listener sets, before any
            // store is constructed — a constructor throw then
            // leaves connector/key use blocked, never unscoped.
            // The already-bound early return above is the only
            // path that skips this, and it requires no block.
            markKeyScopePending(uid)
            ConnectorStore.markScopePending(uid)
            // Audit M1: a pairing THROW is FAILED, never silently
            // BOUND. Contract: pairing failure blocks pairing
            // presentation (SiteClient) but not key use; key-scope
            // failure blocks key use (KeyStore).
            val pairing = runCatching {
                SiteClient(appContext).clearPairingIfOwnerMismatch(uid)
            }.getOrElse { PairingScopeResult.FAILED }
            val store = KeyStore(appContext)
            val result = runCatching { store.scopeToAccount(uid) }
                .getOrElse {
                    AccountScopeResult(AccountScopeResult.Outcome.FAILED)
                }
            if (result.isBound && result.quarantined > 0) {
                // Prune only true orphans; quarantined state survives.
                runCatching { KeyPool(appContext, store).prune() }
            }
            // Slice C: connector tokens scope exactly like keys —
            // another account's connections quarantine (never
            // delete), this account's restore, unbound are claimed.
            // A failure blocks connector token use in-process
            // (ConnectorStore) and is disclosed in the notice.
            val connectorResult = runCatching {
                ConnectorStore(appContext).scopeToAccount(uid)
            }.getOrElse {
                ConnectorScopeResult(ConnectorScopeResult.Outcome.FAILED)
            }
            val site = SiteClient(appContext)
            var pairingResetNoted = false
            val pairingNote = when {
                pairing == PairingScopeResult.FAILED ->
                    "The site connection could not be linked to this account."
                site.pairingStorageIsMemoryOnly ->
                    "The site connection can only be kept for now — " +
                        "you will need to sign in again after closing the app."
                site.pairingStorageWasReset -> {
                    pairingResetNoted = true
                    "The saved site connection could not be read; sign in again."
                }
                else -> null
            }
            val notice = listOfNotNull(
                result.noticeBn(),
                connectorResult.noticeBn(),
                pairingNote,
            ).joinToString(" ").ifBlank { null }
            publishScopeNotice(uid, notice)
            // Pass-5 M2/M8: the reset warning has been published —
            // acknowledge it so it does not re-nag on every scope
            // forever. Memory-only is a live condition and is NOT
            // acknowledged; recovery clears both flags itself.
            if (pairingResetNoted) {
                runCatching { site.acknowledgePairingStorageReset() }
            }
            lastScopedUid = uid
            lastScopeBound = result.isBound && connectorResult.isBound &&
                pairing != PairingScopeResult.FAILED
            if (pairing == PairingScopeResult.FAILED) {
                AccountScopeResult(AccountScopeResult.Outcome.FAILED)
            } else {
                result
            }
        }

    /**
     * Publish a scope notice without the H1 race: a later idempotent
     * scope for the same account (counts 0, notice null) must not
     * erase the quarantine/restore notice the first scope produced
     * before MainActivity reads it after the site sign-in call.
     * Recent notices are preserved in the StateFlow; the one-shot
     * event fires only for a genuinely new notice.
     */
    private fun publishScopeNotice(uid: String, notice: String?) {
        val result = noticeTracker.publish(
            uid, notice, System.currentTimeMillis(), NOTICE_PRESERVE_MS,
        )
        _scopeNoticeBn.value = result.stateText
        result.emitText?.let { _scopeNoticeEvents.tryEmit(it) }
    }

    /**
     * Full site sign-in handoff with one forced-refresh retry
     * (audit L4): a cached near-expiry ID token rejected with 401
     * is retried once with `forceRefresh=true` instead of leaving
     * Firebase signed in but unpaired. Returns null when there is
     * no token; throws [SiteException] on site failure.
     */
    suspend fun signInToSite(
        siteClient: SiteClient = SiteClient(appContext),
    ): SiteIdentity? {
        // Capture and re-validate the uid around the token fetch
        // (audit M3): an account switch in between must not pair
        // account B's token under account A's expected uid.
        val uid = currentUser()?.uid ?: return null
        val token = idToken() ?: return null
        if (currentUser()?.uid != uid) return null
        return try {
            siteClient.signIn(token, expectedUid = uid)
        } catch (e: SiteException) {
            if (e.statusCode != 401) throw e
            val fresh = idToken(forceRefresh = true) ?: throw e
            if (fresh == token || currentUser()?.uid != uid) throw e
            siteClient.signIn(fresh, expectedUid = uid)
        }
    }

    /**
     * Remove the Firebase auth-state listener and stop queued
     * scoping (audits L1/M2): generation bump + executor cancel, so
     * nothing publishes state/notice after close.
     */
    fun close() {
        scopeGeneration.incrementAndGet()
        restoreTracker.clear()
        noticeTracker.clear()
        lastScopedUid = null
        lastScopeBound = false
        scopeExecutor.cancel()
        synchronized(this) {
            authListener?.let { listener ->
                runCatching {
                    FirebaseAuth.getInstance()
                        .removeAuthStateListener(listener)
                }
            }
            authListener = null
        }
        synchronized(companionLock) {
            if (sharedInstance === this) sharedInstance = null
        }
    }

    /**
     * Sign out of Firebase, clear the Google account-picker session,
     * and forget the site pairing HERE (audit M2) — not in one
     * Activity caller, so every sign-out path is safe. On-device
     * keys and connector connections stay bound to this account; a
     * different account's sign-in quarantines (never deletes) them
     * (see [scopeAccountNow]).
     */
    suspend fun signOut() {
        // Push device doc out FIRST, while Firestore rules still
        // see the user (bg BG-02): every sign-out path is safe,
        // not only the MainActivity caller.
        val signingOutUid = currentUser()?.uid
        try {
            // Awaited with timeout while still signed in (audit H4):
            // fire-and-forget lost the delete when auth flipped first.
            // Failure keeps a pending-delete record the registrar
            // retries at that account's next sign-in. Bound to the
            // outgoing uid (pass-5 M3): if a different account signed
            // in meanwhile, its device doc must not be unregistered.
            // Cancellation is NOT a failure to swallow: runCatching
            // here ate it and sign-out ran to completion (pairing
            // cleared, Firebase signed out) inside a coroutine the
            // caller had already cancelled, which then reported
            // success. Rethrow; the finally below still refreshes
            // state to reality.
            try {
                PushTokenRegistrar.unregisterForSignOutAwait(
                    appContext,
                    expectedUid = signingOutUid,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Pending-delete record retries at next sign-in.
            }
            // Pass-5 M3: pairing/session mutation serialized with
            // scoping under scopeLock and owner-guarded. The push
            // await above can take seconds; a sign-in completing in
            // that window must not have its pairing cleared or its
            // session stamp removed by this late sign-out.
            withContext(Dispatchers.IO) {
                synchronized(scopeLock) {
                    val nowUid = currentUser()?.uid
                    if (nowUid == null || nowUid == signingOutUid) {
                        // Pairing first, committed: even if the rest
                        // is interrupted, the next account cannot
                        // present it. Keys added after sign-out are
                        // unbound (claimed by the next account), not
                        // the previous account's (H2).
                        // Already signed out when called: target the
                        // last known account's pairing/stamp, not
                        // nobody's (pass-5 M3).
                        val outgoingUid = signingOutUid ?: lastKnownUid
                        runCatching {
                            SiteClient(appContext)
                                .clearPairingIfOwner(outgoingUid)
                        }
                        runCatching {
                            KeyStore(appContext)
                                .noteSignedOut(outgoingUid)
                        }
                        runCatching {
                            ConnectorStore(appContext)
                                .noteSignedOut(outgoingUid)
                        }
                        lastScopedUid = null
                        lastScopeBound = false
                    }
                }
            }
            if (isConfigured) {
                ensureAuthListener()
                // Never sign out a DIFFERENT account that signed in
                // during the push-unregister window (pass-5 M3).
                val uidBeforeFirebaseOut = currentUser()?.uid
                if (uidBeforeFirebaseOut == null ||
                    uidBeforeFirebaseOut == signingOutUid
                ) {
                    runCatching { FirebaseAuth.getInstance().signOut() }
                }
                // Skip Google sign-out if a DIFFERENT account signed
                // in meanwhile (audit L1): never clear its picker
                // session.
                val nowUid = currentUser()?.uid
                if (nowUid == null || nowUid == signingOutUid) {
                    googleSignInClient()?.let { client ->
                        try {
                            client.signOut().awaitTask()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Firebase is already signed out; a stuck
                            // Google picker session must not block it.
                        }
                    }
                }
            }
        } finally {
            // Sign-out supersedes a restore of the outgoing uid
            // (a different account's restore is left alone).
            signingOutUid?.let { restoreTracker.finish(it) }
            // State always reflects reality, even on cancellation
            // (audit L1): pairing cleared + Firebase out must not
            // leave the UI SignedIn.
            _state.value = when {
                !isConfigured -> AuthState.NotConfigured(NOT_CONFIGURED_REASON)
                else -> currentUser()?.let { AuthState.SignedIn(it) }
                    ?: AuthState.SignedOut
            }
        }
    }

    /**
     * Re-read the persisted session into [state] (e.g. after app
     * resume). Scopes on IO first when signed in (audit L2): if
     * listener registration had failed, keys must not stay bound to
     * the previous account.
     */
    fun refreshState() {
        ensureAuthListener()
        val user = currentUser()
        if (user == null) {
            restoreTracker.clear()
            _state.value = initialState()
            if (isConfigured) {
                // Mirror the listener's signed-out cleanup (audit
                // L1): a missed listener must not leave an owned
                // pairing / session stamp / scope-block stale.
                // Owner-guarded under scopeLock (pass-5 M3).
                scopeGeneration.incrementAndGet()
                val outgoingUid = lastKnownUid
                scopeExecutor.launch {
                    synchronized(scopeLock) {
                        if (currentUser() != null) return@synchronized
                        lastScopedUid = null
                        lastScopeBound = false
                        runCatching {
                            SiteClient(appContext)
                                .clearPairingIfOwner(outgoingUid)
                        }
                        runCatching {
                            KeyStore(appContext).noteSignedOut(outgoingUid)
                        }
                        runCatching {
                            ConnectorStore(appContext)
                                .noteSignedOut(outgoingUid)
                        }
                    }
                }
            }
            return
        }
        // Pass-5 M2: already bound to this account — refresh is a
        // state re-publish only. Marking scope-pending + full
        // re-scope on every WorkingPanel refresh blocked key use
        // process-wide each time.
        if (user.uid == lastScopedUid && lastScopeBound &&
            keyScopeBlockedHash() == null &&
            ConnectorStore.connectorScopeBlockedHash() == null
        ) {
            _state.value = AuthState.SignedIn(user)
            return
        }
        // Restoring guard: a restore/scope for this uid is
        // already in flight (listener or an earlier refresh) and
        // will publish SignedIn. Re-marking pending + bumping the
        // generation here would extend the key-blocked window
        // and orphan the in-flight publisher.
        if (!restoreTracker.begin(user.uid)) return
        if (!markScopePendingIfCurrent(user.uid)) {
            // Superseded between the snapshot and the mark: the
            // newer account owns the pending block/state.
            restoreTracker.finish(user.uid)
            return
        }
        lastKnownUid = user.uid
        val generation = scopeGeneration.incrementAndGet()
        scopeExecutor.launch {
            try {
                scopeAccountNow(user.uid)
                if (scopeGeneration.get() == generation &&
                    currentUser()?.uid == user.uid
                ) {
                    _state.value = AuthState.SignedIn(user)
                }
            } finally {
                restoreTracker.finish(user.uid)
            }
        }
    }

    private fun googleSignInClient(): GoogleSignInClient? {
        val clientId = webClientId ?: return null
        if (!isConfigured) return null
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(clientId)
            .requestEmail()
            .build()
        return GoogleSignIn.getClient(appContext, options)
    }

    private fun FirebaseUser.toAuthUser(): AuthUser = AuthUser(
        uid = uid,
        email = email,
        displayName = displayName,
        photoUrl = photoUrl?.toString(),
    )

    companion object {
        /** Process-wide scoping serialization (audit H1). */
        private val scopeLock = Any()
        private val companionLock = Any()

        /** How long an idempotent re-scope preserves a notice (H1). */
        private const val NOTICE_PRESERVE_MS = 5 * 60_000L

        @Volatile
        private var sharedInstance: AuthManager? = null

        /**
         * The one process-wide AuthManager (audit M2): panels must
         * use this instead of constructing (and leaking) their own
         * listener + executor per open. WIRING: ui/WorkingPanel.auth
         * should delegate here so the whole app shares one instance.
         */
        fun shared(context: Context): AuthManager =
            sharedInstance ?: synchronized(companionLock) {
                sharedInstance ?: AuthManager(context.applicationContext)
                    .also { sharedInstance = it }
            }

        const val NOT_CONFIGURED_REASON: String =
            "Google sign-in is not set up in this build (google-services.json missing). " +
                "The app still works with on-device keys and free models."
    }
}

/**
 * Await a Play Services [Task] without the
 * kotlinx-coroutines-play-services dependency (not in the build).
 */
private suspend fun <T> Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) {
                cont.resumeWithException(IllegalStateException("The operation was cancelled."))
            }
        }
    }

/**
 * Scope-notice dedupe / preserve / consume state (pass-5 M1/L2),
 * extracted pure so it is unit-testable without Android. One
 * instance per AuthManager: notice state must not outlive the
 * instance whose collectors saw the first emission.
 */
internal class ScopeNoticeTracker {
    data class Pending(val uid: String, val text: String, val atMs: Long)

    /** [stateText] for the StateFlow; [emitText] for the one-shot. */
    data class PublishResult(val stateText: String?, val emitText: String?)

    private var last: Pending? = null
    private var pendingNotice: Pending? = null

    @Synchronized
    fun publish(
        uid: String,
        notice: String?,
        nowMs: Long,
        preserveMs: Long,
    ): PublishResult {
        if (notice.isNullOrBlank()) {
            // Idempotent re-scope must not erase a recent notice
            // before it is read (audit H1).
            val recent = last?.takeIf {
                it.uid == uid && nowMs - it.atMs < preserveMs
            }
            return PublishResult(stateText = recent?.text, emitText = null)
        }
        val previous = last
        val isRepeat = previous != null && previous.uid == uid &&
            previous.text == notice && nowMs - previous.atMs < preserveMs
        val entry = Pending(uid, notice, nowMs)
        last = entry
        if (!isRepeat) pendingNotice = entry
        return PublishResult(
            stateText = notice,
            emitText = if (isRepeat) null else notice,
        )
    }

    @Synchronized
    fun pending(): Pending? = pendingNotice

    /** True only for the first surface claiming the toast. */
    @Synchronized
    fun consume(text: String): Boolean {
        if (pendingNotice?.text != text) return false
        pendingNotice = null
        return true
    }

    @Synchronized
    fun clear() {
        last = null
        pendingNotice = null
    }
}

/**
 * One in-flight session restore/scope at a time, extracted pure
 * so it is unit-testable without Android. [begin] returns false
 * only for a duplicate restore of the SAME uid (the in-flight
 * job publishes); a different uid supersedes, and [finish] for a
 * superseded uid is a no-op so a stale job cannot release the
 * newer account's guard.
 */
internal class AuthRestoreTracker {
    private var restoringUid: String? = null

    @Synchronized
    fun begin(uid: String): Boolean {
        if (restoringUid == uid) return false
        restoringUid = uid
        return true
    }

    @Synchronized
    fun finish(uid: String) {
        if (restoringUid == uid) restoringUid = null
    }

    @Synchronized
    fun restoringUid(): String? = restoringUid

    @Synchronized
    fun clear() {
        restoringUid = null
    }
}

/**
 * Stale sign-in pending guard, extracted pure for unit tests:
 * scope-pending may be marked only for the account that is
 * still signed in. Marking for a superseded uid leaves its
 * block in force over the newer account (its scope fails as
 * stale without clearing), blocking the newer account's
 * key/connector use.
 */
internal fun shouldMarkScopePending(
    currentUid: String?,
    signingInUid: String,
): Boolean = currentUid != null && currentUid == signingInUid
