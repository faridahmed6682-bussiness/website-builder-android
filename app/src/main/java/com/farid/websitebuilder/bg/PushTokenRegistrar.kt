package com.farid.websitebuilder.bg

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import java.security.MessageDigest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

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
    // Audit H4 pending-delete record: written BEFORE the delete is
    // issued, cleared only when Firestore confirms it. A delete lost
    // to sign-out/process death is retried at that uid's next sign-in.
    private const val KEY_PENDING_DELETE_UID = "fcm_pending_delete_uid"
    private const val KEY_PENDING_DELETE_HASH = "fcm_pending_delete_hash"
    /**
     * P5-BG-07: pending deletes per uid, `uid=hash,hash;uid=hash`.
     * The single uid/hash pair overwrote a previous account's
     * unconfirmed delete when another account signed out.
     */
    private const val KEY_PENDING_DELETES = "fcm_pending_deletes"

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
                    // P5-BG-07: record the pending delete FIRST and
                    // clear the marker only on confirmed delete (via
                    // clearPendingDelete). Fire-and-forget with the
                    // marker cleared immediately relied solely on
                    // server pruning when the delete was lost.
                    recordPendingDelete(
                        context, uploadedUid, setOf(uploadedHash)
                    )
                    runCatching {
                        devicesRef(uploadedUid).document(uploadedHash).delete()
                            .addOnSuccessListener {
                                clearPendingDelete(
                                    context, uploadedUid, uploadedHash
                                )
                            }
                            .addOnFailureListener { /* pending stays */ }
                    }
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
     * P4-BG-09: every hash whose doc may exist for the outgoing
     * account — the stored token's AND the uploaded marker's. After
     * a signed-out rotation they differ (marker = old doc, stored =
     * new token); deleting only the stored hash orphaned the old
     * doc. Hashes only; the token itself never leaves the store.
     */
    private fun hashesToDelete(context: Context, uid: String): Set<String> =
        buildSet {
            storedToken(context)?.let { add(tokenHash(it)) }
            // Only this account's marker/pending hashes: another
            // account's pending delete cannot be issued under this
            // uid (rules see the wrong user) and must not be merged
            // into — or overwritten by — this account's record.
            if (readString(context, KEY_UPLOADED_UID) == uid) {
                readString(context, KEY_UPLOADED_HASH)?.let { add(it) }
            }
            // An earlier unconfirmed delete may name a hash neither
            // of the above still points at (rotation since sign-out).
            addAll(pendingDeleteHashes(context, uid))
        }

    /** Pending deletes by uid, legacy single-pair record merged in. */
    private fun pendingDeletes(context: Context): MutableMap<String, MutableSet<String>> {
        val map = mutableMapOf<String, MutableSet<String>>()
        readString(context, KEY_PENDING_DELETES)
            ?.split(';')?.filter { it.isNotBlank() }?.forEach { part ->
                val uid = part.substringBefore('=', "")
                val hashes = part.substringAfter('=', "")
                    .split(',').filter { it.isNotBlank() }
                if (uid.isNotBlank() && hashes.isNotEmpty()) {
                    map.getOrPut(uid) { mutableSetOf() }.addAll(hashes)
                }
            }
        val legacyUid = readString(context, KEY_PENDING_DELETE_UID)
        val legacyHashes = readString(context, KEY_PENDING_DELETE_HASH)
            ?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
        if (!legacyUid.isNullOrBlank() && legacyHashes.isNotEmpty()) {
            map.getOrPut(legacyUid) { mutableSetOf() }.addAll(legacyHashes)
        }
        return map
    }

    private fun writePendingDeletes(
        context: Context, map: Map<String, Set<String>>
    ) {
        val encoded = map.entries
            .filter { it.value.isNotEmpty() }
            .joinToString(";") { (uid, hashes) ->
                uid + "=" + hashes.joinToString(",")
            }
        writeStrings(
            context,
            mapOf(
                KEY_PENDING_DELETES to encoded.takeIf { it.isNotBlank() },
                // Legacy pair migrated into the map above.
                KEY_PENDING_DELETE_UID to null,
                KEY_PENDING_DELETE_HASH to null,
            )
        )
    }

    /** Pending-delete hashes for [uid] (P4-BG-09: both candidates). */
    private fun pendingDeleteHashes(context: Context, uid: String): List<String> =
        pendingDeletes(context)[uid]?.toList() ?: emptyList()

    private fun recordPendingDelete(context: Context, uid: String, hashes: Set<String>) {
        // P5-BG-07: merge, never overwrite another uid's record.
        val map = pendingDeletes(context)
        map.getOrPut(uid) { mutableSetOf() }.addAll(hashes)
        writePendingDeletes(context, map)
    }

    private fun clearMarker(context: Context) {
        writeStrings(
            context,
            mapOf(
                KEY_UPLOADED_UID to null,
                KEY_UPLOADED_HASH to null,
            )
        )
    }

    /**
     * Best-effort removal of this device's doc(s) for [uid] (call
     * before sign-out completes, while Firestore rules still see
     * the user). The token itself stays stored; FCM tokens are
     * per-install, not per-account.
     *
     * P4-BG-08: fire-and-forget, but no longer forgetful — the
     * pending-delete record is written first and the marker is
     * cleared only when every delete succeeds; a failure (or
     * process death mid-delete) leaves the record so the next
     * same-account sign-in retries in [uploadIfSignedIn]. Prefer
     * [unregisterCurrentDeviceAwait] where the caller can suspend.
     */
    fun unregisterCurrentDevice(context: Context, uid: String?) {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val hashes = hashesToDelete(context, cleanUid)
        if (hashes.isEmpty()) {
            clearMarker(context)
            return
        }
        // Audit H4 / P4-BG-08: record the pending delete FIRST and
        // keep the uploaded marker until Firestore confirms.
        // Fire-and-forget with the marker cleared immediately lost
        // the delete when auth flipped (or the process died) before
        // it landed; the record is retried on the next same-account
        // sign-in (uploadIfSignedIn).
        recordPendingDelete(context, cleanUid, hashes)
        if (!isFirebaseConfigured(context)) return
        for (hash in hashes) {
            runCatching {
                devicesRef(cleanUid).document(hash).delete()
                    .addOnSuccessListener {
                        clearPendingDelete(context, cleanUid, hash)
                    }
                    // Failure: pending record stays for retry.
                    .addOnFailureListener { /* deliberately silent */ }
            }
        }
    }

    /**
     * P4-BG-08: awaited unregister for suspend sign-out paths.
     * Deletes both candidate docs (P4-BG-09) bounded by
     * [timeoutMs] so a dead network cannot hang sign-out; the
     * pending-delete record + marker are cleared only per
     * confirmed delete. On timeout/failure they stay, and the
     * next same-account sign-in retries (a different account
     * cannot delete the old doc — rules see the wrong user — so
     * that orphan relies on server pruning, as before). Returns
     * true when every doc is confirmed gone (or nothing to do).
     */
    suspend fun unregisterCurrentDeviceAwait(
        context: Context,
        uid: String?,
        timeoutMs: Long = 5_000L
    ): Boolean {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val hashes = hashesToDelete(context, cleanUid)
        if (hashes.isEmpty()) {
            clearMarker(context)
            return true
        }
        recordPendingDelete(context, cleanUid, hashes)
        if (!isFirebaseConfigured(context)) return false
        val confirmed = withTimeoutOrNull(timeoutMs) {
            hashes.all { hash ->
                deleteDocAwait(cleanUid, hash).also { ok ->
                    if (ok) clearPendingDelete(context, cleanUid, hash)
                }
            }
        } ?: false
        if (!confirmed) {
            // Note only — never the token or hash.
            Log.w(
                "PushTokenRegistrar",
                "device doc delete unconfirmed at sign-out; will retry on next sign-in"
            )
        }
        return confirmed
    }

    private suspend fun deleteDocAwait(uid: String, hash: String): Boolean {
        val task = runCatching {
            devicesRef(uid).document(hash).delete()
        }.getOrNull() ?: return false
        return suspendCancellableCoroutine { continuation ->
            task.addOnSuccessListener {
                if (continuation.isActive) continuation.resume(true)
            }
            task.addOnFailureListener {
                if (continuation.isActive) continuation.resume(false)
            }
        }
    }

    private fun clearPendingDelete(context: Context, uid: String, hash: String) {
        val map = pendingDeletes(context)
        if (map[uid]?.remove(hash) == true) {
            if (map[uid]?.isEmpty() == true) map.remove(uid)
            writePendingDeletes(context, map)
        }
        if (readString(context, KEY_UPLOADED_UID) == uid &&
            readString(context, KEY_UPLOADED_HASH) == hash
        ) {
            writeStrings(
                context,
                mapOf(KEY_UPLOADED_UID to null, KEY_UPLOADED_HASH to null)
            )
        }
    }

    /**
     * Audit H4 / P4-BG-08: awaited sign-out unregister. Issues the
     * deletes while Firestore rules still see the user and waits
     * (bounded) for confirmation before AuthManager flips auth.
     * On timeout/failure the pending-delete record remains and is
     * retried when that uid signs in again (see uploadIfSignedIn).
     * Returns true only when every delete is confirmed (or nothing
     * was registered). Call as the first statement of a suspend
     * sign-out, before FirebaseAuth.signOut().
     */
    suspend fun unregisterForSignOutAwait(
        context: Context,
        timeoutMs: Long = 8_000L,
    ): Boolean {
        val uid = currentUidOrNull(context) ?: return true
        return unregisterCurrentDeviceAwait(context, uid, timeoutMs)
    }

    /**
     * Pass-5 M3 (auth/keys): sign-out bound to the OUTGOING uid.
     * If a different account is signed in by the time this runs,
     * do nothing — unregistering then would delete the new
     * account's device doc. The outgoing account's pending-delete
     * retry on its next sign-in covers the missed delete.
     */
    suspend fun unregisterForSignOutAwait(
        context: Context,
        expectedUid: String?,
        timeoutMs: Long = 8_000L,
    ): Boolean {
        val expected = expectedUid?.trim()?.takeIf { it.isNotEmpty() }
            ?: return true
        if (currentUidOrNull(context) != expected) return false
        return unregisterCurrentDeviceAwait(context, expected, timeoutMs)
    }

    /**
     * BG-02 sign-out hook: capture the current uid and unregister
     * this device BEFORE FirebaseAuth.signOut() runs (afterwards
     * Firestore rules no longer let this device delete the old
     * account's doc, and that account's pushes would keep arriving
     * here). Prefer [unregisterForSignOutAwait] from suspend
     * sign-out paths (P4-BG-08).
     */
    fun unregisterForSignOut(context: Context) {
        val uid = currentUidOrNull(context)
        if (uid != null) {
            unregisterCurrentDevice(context, uid)
        } else {
            // Already signed out / unconfigured: the doc (if any) can no
            // longer be deleted from here; at least forget the marker
            // so the next sign-in re-uploads under its own uid.
            clearMarker(context)
        }
    }

    private fun currentUidOrNull(context: Context): String? = runCatching {
        if (isFirebaseConfigured(context)) {
            FirebaseAuth.getInstance().currentUser?.uid
        } else {
            null
        }
    }.getOrNull()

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
        // Audit H4 / P4-BG-08 retry: pending deletes for THIS uid
        // (lost at sign-out) are issued now that rules see the
        // right user, before any re-upload of the same token.
        val pendingHashes = pendingDeleteHashes(context, uid)
        if (pendingHashes.isNotEmpty()) {
            for (pendingHash in pendingHashes) {
                runCatching {
                    devicesRef(uid).document(pendingHash).delete()
                        .addOnSuccessListener {
                            clearPendingDelete(context, uid, pendingHash)
                            // Delete landed: now safe to upload this
                            // token for the returning account.
                            if (pendingHash == tokenHash(token)) {
                                uploadIfSignedIn(context, token)
                            }
                        }
                        .addOnFailureListener { /* retry next sign-in */ }
                }
            }
            // If a pending delete is for the very token we would
            // upload, uploading now would resurrect-then-delete in
            // unknown order. Skip this upload; the success listener
            // above (or registerCurrentToken on next app start /
            // token refresh) re-uploads after the delete lands.
            if (tokenHash(token) in pendingHashes) return
        }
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
                            mapOf(
                                KEY_UPLOADED_UID to uid,
                                KEY_UPLOADED_HASH to hash,
                                )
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

    /**
     * Values of null remove the key. P5-BG-07: commit(), not apply()
     * — the pending-delete/marker record exists for process death,
     * and an async flush lost to a kill right after a failed
     * sign-out delete orphaned the old account's device doc. These
     * writes are rare (token/sign-in/sign-out), so the synchronous
     * write is cheap.
     */
    private fun writeStrings(context: Context, values: Map<String, String?>) {
        repeat(2) { attempt ->
            try {
                val editor = prefs(context)?.edit() ?: return
                for ((key, value) in values) {
                    if (value == null) editor.remove(key) else editor.putString(key, value)
                }
                if (!editor.commit()) {
                    Log.w("PushTokenRegistrar", "prefs commit failed")
                }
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
