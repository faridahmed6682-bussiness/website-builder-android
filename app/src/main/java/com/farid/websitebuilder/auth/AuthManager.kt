package com.farid.websitebuilder.auth

import android.content.Context
import android.content.Intent
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.keys.AccountScopeResult
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyStore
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
                // Account scoping (audit M2/H2) on sign-in AND on app
                // start with a persisted session, on IO (M6): a
                // different account never inherits the previous
                // account's pairing/keys, and nothing is deleted —
                // keys quarantine and restore on the owner's return.
                // State publishes after scoping so UI never renders
                // SignedIn over an unscoped pool.
                markKeyScopePending(user.uid)
                val generation = scopeGeneration.incrementAndGet()
                val authUser = user.toAuthUser()
                scopeExecutor.launch {
                    scopeAccountNow(user.uid)
                    if (scopeGeneration.get() == generation &&
                        currentUser()?.uid == user.uid
                    ) {
                        _state.value = AuthState.SignedIn(authUser)
                    }
                }
            } else {
                scopeGeneration.incrementAndGet()
                _state.value = AuthState.SignedOut
                // External revocation (not explicit signOut): forget
                // an owned pairing + mark keys unbound-from-now, so
                // the device cannot keep acting as that account
                // (audit M2). Pairing presentation is already gated
                // on a signed-in uid in SiteClient.
                scopeExecutor.launch {
                    // Only if still signed out when this runs: a late
                    // cleanup must not clear a newer account's pairing
                    // or pending scope-block (audits H1/M1).
                    if (currentUser() != null) return@launch
                    runCatching {
                        val site = SiteClient(appContext)
                        if (site.pairingOwnerUid() != null) site.clearPairing()
                        KeyStore(appContext).noteSignedOut()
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
            // Await scoping off-main and surface failure (M1/M6):
            // Firebase sign-in stands, but the caller is told keys
            // could not be scoped (key use stays blocked meanwhile).
            withContext(Dispatchers.IO) { scopeAccountNow(user.uid) }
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
            user.getIdToken(forceRefresh).awaitTask().token
                ?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Bind pairing + on-device keys to [uid] (audits M1/M2/H2).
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
            val site = SiteClient(appContext)
            val pairingNote = when {
                pairing == PairingScopeResult.FAILED ->
                    "সাইটের সংযোগ এই অ্যাকাউন্টের সঙ্গে যুক্ত করা যায়নি।"
                site.pairingStorageIsMemoryOnly ->
                    "সাইটের সংযোগ শুধু এখনকার জন্য রাখা যাচ্ছে — " +
                        "অ্যাপ বন্ধ হলে আবার সাইন ইন করতে হবে।"
                site.pairingStorageWasReset ->
                    "সাইটের সংরক্ষিত সংযোগ পড়া যায়নি, আবার সাইন ইন করুন।"
                else -> null
            }
            val notice = listOfNotNull(result.noticeBn(), pairingNote)
                .joinToString(" ").ifBlank { null }
            publishScopeNotice(uid, notice)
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
        synchronized(noticeLock) {
            val now = System.currentTimeMillis()
            if (notice.isNullOrBlank()) {
                val last = lastScopeNotice
                if (last != null && last.uid == uid &&
                    now - last.atMs < NOTICE_PRESERVE_MS
                ) {
                    _scopeNoticeBn.value = last.text
                } else {
                    _scopeNoticeBn.value = null
                }
                return
            }
            val last = lastScopeNotice
            val isRepeat = last != null && last.uid == uid &&
                last.text == notice && now - last.atMs < NOTICE_PRESERVE_MS
            lastScopeNotice = ScopeNotice(uid, notice, now)
            _scopeNoticeBn.value = notice
            if (!isRepeat) _scopeNoticeEvents.tryEmit(notice)
        }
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
     * keys stay bound to this account; a different account's
     * sign-in quarantines (never deletes) them (see
     * [scopeAccountNow]).
     */
    suspend fun signOut() {
        // Push device doc out FIRST, while Firestore rules still
        // see the user (bg BG-02): every sign-out path is safe,
        // not only the MainActivity caller.
        val signingOutUid = currentUser()?.uid
        // Awaited with timeout while still signed in (audit H4):
        // fire-and-forget lost the delete when auth flipped first.
        // Failure keeps a pending-delete record the registrar
        // retries at that account's next sign-in.
        runCatching {
            PushTokenRegistrar.unregisterForSignOutAwait(appContext)
        }
        try {
            // Pairing first, committed: even if the rest is
            // interrupted, the next account cannot present it.
            // Keys added after sign-out are unbound (claimed by the
            // next account), not the previous account's (H2).
            withContext(Dispatchers.IO) {
                runCatching { SiteClient(appContext).clearPairing() }
                runCatching { KeyStore(appContext).noteSignedOut(signingOutUid) }
            }
            if (isConfigured) {
                ensureAuthListener()
                runCatching { FirebaseAuth.getInstance().signOut() }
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
            _state.value = initialState()
            if (isConfigured) {
                // Mirror the listener's signed-out cleanup (audit
                // L1): a missed listener must not leave an owned
                // pairing / session stamp / scope-block stale.
                scopeGeneration.incrementAndGet()
                scopeExecutor.launch {
                    if (currentUser() != null) return@launch
                    runCatching {
                        val site = SiteClient(appContext)
                        if (site.pairingOwnerUid() != null) {
                            site.clearPairing()
                        }
                        KeyStore(appContext).noteSignedOut()
                    }
                }
            }
            return
        }
        markKeyScopePending(user.uid)
        val generation = scopeGeneration.incrementAndGet()
        scopeExecutor.launch {
            scopeAccountNow(user.uid)
            if (scopeGeneration.get() == generation &&
                currentUser()?.uid == user.uid
            ) {
                _state.value = AuthState.SignedIn(user)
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
        private val noticeLock = Any()
        private val companionLock = Any()

        private data class ScopeNotice(
            val uid: String,
            val text: String,
            val atMs: Long,
        )

        @Volatile
        private var lastScopeNotice: ScopeNotice? = null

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
