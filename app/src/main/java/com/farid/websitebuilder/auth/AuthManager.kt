package com.farid.websitebuilder.auth

import android.content.Context
import android.content.Intent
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
            _state.value = auth.currentUser?.let { AuthState.SignedIn(it.toAuthUser()) }
                ?: AuthState.SignedOut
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

    /** Sign out of Firebase and clear the Google account-picker session. */
    suspend fun signOut() {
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
            _state.value = AuthState.SignedOut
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
