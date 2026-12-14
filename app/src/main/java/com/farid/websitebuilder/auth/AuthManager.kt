package com.farid.websitebuilder.auth

import android.content.Context
import android.content.Intent
import com.farid.websitebuilder.keys.AccountScopeResult
import com.farid.websitebuilder.keys.KeyPool
import com.farid.websitebuilder.keys.KeyStore
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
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

    private val _state = MutableStateFlow<AuthState>(initialState())

    /** Observable sign-in state; starts at the persisted Firebase session. */
    val state: StateFlow<AuthState> = _state.asStateFlow()

    @Volatile
    private var authListener: FirebaseAuth.AuthStateListener? = null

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
                // Account scoping (audit M2) on sign-in AND on app
                // start with a persisted session: a different
                // account must never inherit the previous account's
                // pairing or on-device keys.
                scopeAccount(user.uid)
                _state.value = AuthState.SignedIn(user.toAuthUser())
            } else {
                _state.value = AuthState.SignedOut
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
            scopeAccount(user.uid)
            Result.success(
                user.toAuthUser().also { _state.value = AuthState.SignedIn(it) },
            )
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
     * Bind pairing + on-device keys to [uid] (audit M2). Best-effort:
     * a storage failure must not break sign-in state, but the
     * sign-in caller should still surface [AccountScopeResult] via
     * [scopeAccountNow] when it can. Returns the key-pool outcome.
     */
    fun scopeAccountNow(uid: String): AccountScopeResult? = runCatching {
        SiteClient(appContext).clearPairingIfOwnerMismatch(uid)
        val store = KeyStore(appContext)
        val result = store.scopeToAccount(uid)
        if (result == AccountScopeResult.CLEARED_PREVIOUS) {
            runCatching { KeyPool(appContext, store).prune() }
        }
        result
    }.getOrNull()

    private fun scopeAccount(uid: String) {
        scopeAccountNow(uid)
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
        val uid = currentUser()?.uid
        val token = idToken() ?: return null
        return try {
            siteClient.signIn(token, expectedUid = uid)
        } catch (e: SiteException) {
            if (e.statusCode != 401) throw e
            val fresh = idToken(forceRefresh = true) ?: throw e
            if (fresh == token) throw e
            siteClient.signIn(fresh, expectedUid = uid)
        }
    }

    /** Remove the Firebase auth-state listener (audit L3). */
    fun close() = synchronized(this) {
        authListener?.let { listener ->
            runCatching {
                FirebaseAuth.getInstance().removeAuthStateListener(listener)
            }
        }
        authListener = null
        Unit
    }

    /**
     * Sign out of Firebase, clear the Google account-picker session,
     * and forget the site pairing HERE (audit M2) — not in one
     * Activity caller, so every sign-out path is safe. On-device
     * keys stay bound to this account; they are cleared only if a
     * DIFFERENT account signs in (see [scopeAccountNow]).
     */
    suspend fun signOut() {
        // Pairing first, committed: even if the rest is interrupted,
        // the next account cannot present this pairing.
        runCatching { SiteClient(appContext).clearPairing() }
        if (isConfigured) {
            ensureAuthListener()
            runCatching { FirebaseAuth.getInstance().signOut() }
            googleSignInClient()?.let { client ->
                try {
                    client.signOut().awaitTask()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Firebase is already signed out; a stuck Google
                    // picker session must not block sign-out.
                }
            }
            // Only claim SignedOut if nobody signed in meanwhile (L3):
            // a sign-in completing during the Google sign-out await
            // must not be overwritten in UI state.
            _state.value = currentUser()?.let { AuthState.SignedIn(it) }
                ?: AuthState.SignedOut
        } else {
            _state.value = AuthState.NotConfigured(NOT_CONFIGURED_REASON)
        }
    }

    /** Re-read the persisted session into [state] (e.g. after app resume). */
    fun refreshState() {
        ensureAuthListener()
        _state.value = initialState()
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
