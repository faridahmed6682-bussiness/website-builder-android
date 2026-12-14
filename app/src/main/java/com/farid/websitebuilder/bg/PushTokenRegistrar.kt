package com.farid.websitebuilder.bg

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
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
        // BG-15: token rotation must not leave the old device doc
        // behind. If the previous token was uploaded for the account
        // still signed in, delete its doc and clear the marker before
        // storing the new token (server-side pruning is only a backstop).
        val previous = storedToken(context)
        if (previous != null && previous != clean) {
            val uploadedUid = readString(context, KEY_UPLOADED_UID)
            val uploadedHash = readString(context, KEY_UPLOADED_HASH)
            if (uploadedUid != null && uploadedHash == tokenHash(previous)) {
                val currentUid = runCatching {
                    FirebaseAuth.getInstance().currentUser?.uid
                }.getOrNull()
                if (isFirebaseConfigured(context) && currentUid == uploadedUid) {
                    runCatching {
                        devicesRef(uploadedUid).document(uploadedHash).delete()
                    }
                    writeStrings(
                        context,
                        mapOf(KEY_UPLOADED_UID to null, KEY_UPLOADED_HASH to null)
                    )
                }
                // P3-BG-12: rotation while signed out / as another
                // account cannot delete the old doc from here (rules
                // see the wrong user). Keep the marker instead of
                // clearing it: if the same account signs in again,
                // uploadIfSignedIn deletes the old doc before
                // uploading the new token. If a different account
                // signs in, the marker is overwritten and the old doc
                // holds a rotated-away (dead) token — the server
                // sender must prune unregistered tokens.
            }
        }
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
                    tokenFetchAttempts = 0
                    if (!token.isNullOrBlank()) onNewToken(appContext, token)
                }
                // BG-15: failure (no Play services, offline first run)
                // retries with backoff in-process instead of waiting
                // for the next app start / auth change / token refresh.
                .addOnFailureListener { scheduleTokenRetry(appContext) }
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
        // BG-02: fall back to the uploaded hash when the token itself
        // is gone (prefs reset), and always clear the marker — an
        // early return here left the previous account's doc live.
        val hash = storedToken(context)?.let { tokenHash(it) }
            ?: readString(context, KEY_UPLOADED_HASH)
        if (hash != null && isFirebaseConfigured(context)) {
            runCatching {
                devicesRef(cleanUid).document(hash).delete()
            }
        }
        writeStrings(
            context,
            mapOf(KEY_UPLOADED_UID to null, KEY_UPLOADED_HASH to null)
        )
    }

    /**
     * BG-02 sign-out hook: capture the current uid and unregister this
     * device BEFORE FirebaseAuth.signOut() runs (afterwards Firestore
     * rules no longer let this device delete the old account's doc,
     * and that account's pushes would keep arriving here). One-line
     * wiring for AuthManager.signOut():
     * `PushTokenRegistrar.unregisterForSignOut(appContext)` as the
     * first statement, before `FirebaseAuth.getInstance().signOut()`.
     */
    fun unregisterForSignOut(context: Context) {
        val uid = runCatching {
            if (isFirebaseConfigured(context)) {
                FirebaseAuth.getInstance().currentUser?.uid
            } else {
                null
            }
        }.getOrNull()
        if (uid != null) {
            unregisterCurrentDevice(context, uid)
        } else {
            // Already signed out / unconfigured: the doc (if any) can no
            // longer be deleted from here; at least forget the marker
            // so the next sign-in re-uploads under its own uid.
            writeStrings(
                context,
                mapOf(KEY_UPLOADED_UID to null, KEY_UPLOADED_HASH to null)
            )
        }
    }

    /** True when a token is stored on-device (value itself never exposed). */
    fun hasStoredToken(context: Context): Boolean = storedToken(context) != null

    // ------------------------------------------------------------ internal

    @Volatile
    private var authListenerInstalled = false

    /**
     * One process-wide auth listener: a token minted while signed out is
     * uploaded the moment sign-in completes, without waiting for the next
     * app start or token refresh. Sign-out CANNOT be handled here
     * (BG-02): by the time the listener sees a null user, Firestore
     * rules no longer allow deleting the old account's device doc, and
     * FCM still considers the per-install token registered, so the old
     * account's pushes would keep arriving. AuthManager.signOut() must
     * call [unregisterForSignOut] before FirebaseAuth.signOut().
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
        val markerUid = readString(context, KEY_UPLOADED_UID)
        val markerHash = readString(context, KEY_UPLOADED_HASH)
        if (markerUid == uid && markerHash == hash) {
            return // Already uploaded for this account + token.
        }
        // P3-BG-12: same account, older token doc still recorded
        // (rotation happened while signed out) — delete it now that
        // rules see the right user, before uploading the new token.
        if (markerUid == uid && markerHash != null && markerHash != hash) {
            runCatching { devicesRef(uid).document(markerHash).delete() }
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
                    // P3-BG-12: an upload completing after sign-out /
                    // account switch / another rotation must not write
                    // the marker for the old uid/token — the next
                    // sign-in would then skip a needed upload/delete.
                    val currentUid = runCatching {
                        FirebaseAuth.getInstance().currentUser?.uid
                    }.getOrNull()
                    if (currentUid == uid && storedToken(appContext) == token) {
                        writeStrings(
                            appContext,
                            mapOf(KEY_UPLOADED_UID to uid, KEY_UPLOADED_HASH to hash)
                        )
                    }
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
        writeStrings(context, mapOf(KEY_TOKEN to token))
    }

    private fun storedToken(context: Context): String? =
        readString(context, KEY_TOKEN)?.takeIf { it.isNotBlank() }

    // ------------------------------------------------ BG-06 guarded prefs
    // EncryptedSharedPreferences creation was guarded, but reads/writes
    // on it were not: a corrupted prefs file or invalidated keystore
    // key (lock-screen change, OEM keystore bugs) made getString /
    // putString throw out of onNewToken and the auth listener — a
    // crash loop, since the corrupt file was never deleted. Every
    // access now goes through these helpers: on failure, drop the
    // cached instance, delete the prefs file, recreate once, retry.
    // Token loss is acceptable (FCM re-delivers); a crash loop is not.

    private fun readString(context: Context, key: String): String? {
        repeat(2) { attempt ->
            try {
                return prefs(context)?.getString(key, null)
            } catch (_: RuntimeException) {
                if (attempt == 0) resetPrefs(context) else return null
            }
        }
        return null
    }

    /** Values of null remove the key. */
    private fun writeStrings(context: Context, values: Map<String, String?>) {
        repeat(2) { attempt ->
            try {
                val editor = prefs(context)?.edit() ?: return
                for ((key, value) in values) {
                    if (value == null) editor.remove(key) else editor.putString(key, value)
                }
                editor.apply()
                return
            } catch (_: RuntimeException) {
                if (attempt == 0) resetPrefs(context) else return
            }
        }
    }

    private fun resetPrefs(context: Context) {
        synchronized(this) {
            cachedPrefs = null
            runCatching {
                context.applicationContext.deleteSharedPreferences(PREFS_FILE)
            }
        }
    }

    // ------------------------------------------------ BG-15 token retry

    @Volatile
    private var tokenFetchAttempts = 0

    @Volatile
    private var tokenRetryScheduled = false

    private fun scheduleTokenRetry(appContext: Context) {
        if (tokenRetryScheduled) return
        val attempt = tokenFetchAttempts++
        val delayMs = when (attempt) {
            0 -> 30_000L
            1 -> 120_000L
            2 -> 600_000L
            else -> return // next app start / auth change retries
        }
        tokenRetryScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            tokenRetryScheduled = false
            registerCurrentToken(appContext)
        }, delayMs)
    }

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
