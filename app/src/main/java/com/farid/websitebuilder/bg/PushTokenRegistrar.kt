package com.farid.websitebuilder.bg

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import java.security.MessageDigest

/**
 * FCM registration-token storage + upload.
 *
 * The token is a credential-like identifier for this device: it is kept in
 * [EncryptedSharedPreferences] (same pattern as the pairing id in
 * auth/SiteClient) and is NEVER logged, put in an intent extra, or shown in
 * UI. Only its SHA-256 hash is used as the Firestore document id, so the
 * same device re-registering overwrites one doc instead of stacking docs.
 *
 * Upload target: Firestore `nexus_users/{uid}/devices/{tokenHash}` (same
 * root as the rest of the app's sync, auth/FirestoreSync), written only
 * while a Firebase user is signed in. When nobody is signed in the token
 * stays on-device; an auth-state listener installed by
 * [registerCurrentToken] uploads it as soon as a sign-in completes in
 * this process, and the next app start retries otherwise.
 *
 * Sender path (server side, not in this repo): the website server
 * (firebase-admin, service account from its FIREBASE_SERVICE_ACCOUNT_JSON
 * env var) reads `nexus_users/{uid}/devices`, takes each doc's `token`
 * field, and sends a DATA payload via FCM HTTP v1 /
 * `getMessaging().send(...)` — see README "Push notifications (FCM)".
 * The service-account key must never ship in the app or this repo.
 *
 * Graceful when Firebase is not configured (no google-services.json in the
 * build): every entry point checks [isFirebaseConfigured] and no-ops
 * instead of throwing, mirroring auth/AuthManager. Nothing here blocks
 * chat, sign-in, or background work; failures are swallowed and retried on
 * the next token refresh / sign-in / app start.
 */
object PushTokenRegistrar {

    private const val PREFS_FILE = "push_token_store"
    private const val KEY_TOKEN = "fcm_token"
    private const val KEY_UPLOADED_UID = "fcm_token_uploaded_uid"
    private const val KEY_UPLOADED_HASH = "fcm_token_uploaded_hash"

    /** True when Firebase initialised in this build (google-services.json). */
    fun isFirebaseConfigured(context: Context): Boolean {
        val appContext = context.applicationContext
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            // No auto-init happened; one explicit attempt (returns null
            // when the config resources are absent).
            runCatching { FirebaseApp.initializeApp(appContext) }
        }
        return FirebaseApp.getApps(appContext).isNotEmpty()
    }

    /**
     * Called from [PushService.onNewToken]: persist the fresh token and
     * upload it if a user is signed in. Safe to call with Firebase
     * unconfigured (the service simply never fires then).
     */
    fun onNewToken(context: Context, token: String) {
        val clean = token.trim().takeIf { it.isNotEmpty() } ?: return
        storeToken(context, clean)
        uploadIfSignedIn(context, clean)
    }

    /**
     * Fetch the current FCM token (generating one if needed), store it,
     * and upload it if signed in. Call after sign-in and on app start so a
     * token minted while signed out still reaches Firestore. No-op when
     * Firebase is not configured.
     */
    fun registerCurrentToken(context: Context) {
        // The manifest's FCM default channel must exist before a
        // backgrounded notification-payload push can be displayed.
        Notifications.ensureChannels(context)
        if (!isFirebaseConfigured(context)) return
        val appContext = context.applicationContext
        ensureAuthListener(appContext)
        runCatching {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (!token.isNullOrBlank()) onNewToken(appContext, token)
                }
                // Failure (no Play services, offline first run, ...) is
                // non-fatal: onNewToken / the next app start retries.
                .addOnFailureListener { /* deliberately silent */ }
        }
    }

    /**
     * Best-effort removal of this device's doc for [uid] (call before
     * sign-out completes, while Firestore rules still see the user), and
     * forget the uploaded marker so a later sign-in re-uploads. The token
     * itself stays stored; FCM tokens are per-install, not per-account.
     */
    fun unregisterCurrentDevice(context: Context, uid: String?) {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (!isFirebaseConfigured(context)) return
        val token = storedToken(context) ?: return
        runCatching {
            devicesRef(cleanUid).document(tokenHash(token)).delete()
        }
        prefs(context)?.edit()
            ?.remove(KEY_UPLOADED_UID)
            ?.remove(KEY_UPLOADED_HASH)
            ?.apply()
    }

    /** True when a token is stored on-device (value itself never exposed). */
    fun hasStoredToken(context: Context): Boolean = storedToken(context) != null

    // ------------------------------------------------------------ internal

    @Volatile
    private var authListenerInstalled = false

    /**
     * One process-wide auth listener: a token minted while signed out is
     * uploaded the moment sign-in completes, without waiting for the next
     * app start or token refresh. Sign-out needs no action here — the
     * device doc stays (tokens are per-install, not per-account) and the
     * sender prunes tokens FCM reports as unregistered; a different
     * account signing in re-uploads under its own uid.
     */
    private fun ensureAuthListener(appContext: Context) {
        if (authListenerInstalled) return
        synchronized(this) {
            if (authListenerInstalled) return
            val installed = runCatching {
                FirebaseAuth.getInstance().addAuthStateListener { auth ->
                    if (auth.currentUser != null) {
                        storedToken(appContext)?.let { uploadIfSignedIn(appContext, it) }
                            ?: registerCurrentToken(appContext)
                    }
                }
            }.isSuccess
            authListenerInstalled = installed
        }
    }

    private fun uploadIfSignedIn(context: Context, token: String) {
        if (!isFirebaseConfigured(context)) return
        val uid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return // Signed out: token stays local until next sign-in.
        val hash = tokenHash(token)
        val store = prefs(context)
        if (store?.getString(KEY_UPLOADED_UID, null) == uid &&
            store.getString(KEY_UPLOADED_HASH, null) == hash
        ) {
            return // Already uploaded for this account + token.
        }
        val appContext = context.applicationContext
        val fields = HashMap<String, Any>()
        fields["token"] = token
        fields["ownerUid"] = uid
        fields["platform"] = "android"
        fields["deviceModel"] = Build.MODEL ?: ""
        fields["androidSdk"] = Build.VERSION.SDK_INT
        fields["appVersion"] = appVersion(appContext)
        fields["updatedAtMs"] = System.currentTimeMillis()
        runCatching {
            devicesRef(uid).document(hash)
                .set(fields, SetOptions.merge())
                .addOnSuccessListener {
                    prefs(appContext)?.edit()
                        ?.putString(KEY_UPLOADED_UID, uid)
                        ?.putString(KEY_UPLOADED_HASH, hash)
                        ?.apply()
                }
                // Offline / rules failure: marker stays unset, so the
                // next registerCurrentToken() retries. Never logged with
                // the token; the error carries no token either way.
                .addOnFailureListener { /* deliberately silent */ }
        }
    }

    private fun devicesRef(uid: String) =
        FirebaseFirestore.getInstance()
            .collection("nexus_users").document(uid)
            .collection("devices")

    private fun storeToken(context: Context, token: String) {
        prefs(context)?.edit()?.putString(KEY_TOKEN, token)?.apply()
    }

    private fun storedToken(context: Context): String? =
        prefs(context)?.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    /**
     * Encrypted store, or null if the keystore is unavailable on this
     * device — push then simply does not persist (FCM re-delivers the
     * token via onNewToken), it never falls back to plaintext storage.
     */
    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun prefs(context: Context): SharedPreferences? {
        // Cached: building a MasterKey + EncryptedSharedPreferences hits
        // the keystore, and the token success listener runs on the main
        // thread — recreating it on every store/check/upload janks the UI.
        cachedPrefs?.let { return it }
        return synchronized(this) {
            cachedPrefs ?: runCatching {
                val appContext = context.applicationContext
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appContext,
                    PREFS_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            }.getOrNull()?.also { cachedPrefs = it }
        }
    }

    private fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    /** SHA-256 hex of the token; used only as a stable document id. */
    internal fun tokenHash(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
