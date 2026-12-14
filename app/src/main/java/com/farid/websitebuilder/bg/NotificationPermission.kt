package com.farid.websitebuilder.bg

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R

/**
 * POST_NOTIFICATIONS runtime-permission flow (API 33+).
 *
 * In-context only: the caller asks at the moment notifications first
 * matter (first background agent job, first live call, sign-in completing)
 * — never cold on first launch. When Android says a rationale should be
 * shown, a short Bengali explanation dialog comes first and the system
 * prompt only follows if the user taps through; a "পরে" (later) tap asks
 * nothing and records nothing, so the next in-context moment can ask
 * again. [maybeRequestOnce] additionally caps the automatic ask to once
 * ever; an explicit settings-row tap should use [requestInContext]
 * directly (and [openNotificationSettings] once permanently denied).
 *
 * Usage from an Activity:
 * ```
 * private val notificationPermission =
 *     NotificationPermission.register(this) { granted -> /* optional */ }
 * // later, in context:
 * NotificationPermission.maybeRequestOnce(this, notificationPermission)
 * ```
 * [register] must be called before the activity is STARTED (field
 * initialiser / onCreate), per the Activity Result API contract.
 */
object NotificationPermission {

    private const val PREFS_FILE = "notification_permission"
    private const val KEY_ASKED_ONCE = "asked_once"

    /** True when notifications can be posted without asking anything. */
    fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** True when the runtime permission still needs to be requested. */
    fun needsPermission(context: Context): Boolean = !isGranted(context)

    /**
     * Register the result launcher. Call from a field initialiser or
     * onCreate; keep the returned launcher and pass it to
     * [requestInContext] / [maybeRequestOnce].
     */
    fun register(
        activity: ComponentActivity,
        onResult: (granted: Boolean) -> Unit = {},
    ): ActivityResultLauncher<String> =
        activity.registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            // P4-BG-10: a fresh grant is the way back for alert
            // channels deleted while permission was denied — posts
            // to a deleted channel are dropped, so recreate them
            // now instead of waiting for a settings-row tap.
            if (granted) Notifications.ensureAlertChannels(activity)
            onResult(granted)
        }

    /**
     * Ask now, in context. No-op (returns false) when already granted or
     * below API 33. Shows the Bengali rationale dialog first when Android
     * recommends one; otherwise launches the system prompt directly.
     * Returns true when a dialog/prompt was shown.
     */
    fun requestInContext(
        activity: Activity,
        launcher: ActivityResultLauncher<String>,
    ): Boolean {
        if (!needsPermission(activity)) return false
        // Showing a dialog on a finishing activity crashes (BadToken).
        if (activity.isFinishing || activity.isDestroyed) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.shouldShowRequestPermissionRationale(
                activity, Manifest.permission.POST_NOTIFICATIONS
            )
        ) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.notification_permission_title)
                .setMessage(R.string.notification_permission_rationale)
                .setPositiveButton(R.string.notification_permission_allow) { _, _ ->
                    launch(activity, launcher)
                }
                .setNegativeButton(R.string.notification_permission_later, null)
                .show()
            return true
        }
        // P5-BG-13: report the launch result honestly — a throwing
        // launch used to return true, so callers could skip a
        // fallback for a prompt that never showed.
        return launch(activity, launcher)
    }

    /**
     * The automatic in-context ask: at most once ever (the first
     * background job / live call / sign-in). If the user declines, only
     * an explicit settings action ([requestInContext] /
     * [openNotificationSettings]) asks again — the app never nags.
     */
    fun maybeRequestOnce(
        activity: Activity,
        launcher: ActivityResultLauncher<String>,
    ): Boolean {
        if (!needsPermission(activity)) return false
        val prefs = activity.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_ONCE, false)) return false
        // Deliberately NOT marked here: [launch] marks it when the system
        // prompt actually shows. Marking now would spend the one automatic
        // ask on a rationale-dialog "পরে" tap, which must record nothing
        // so the next in-context moment can ask again.
        return requestInContext(activity, launcher)
    }

    /**
     * True when the user has permanently denied ("don't ask again") and
     * only the system settings page can re-enable notifications. Only
     * meaningful after at least one request has been made.
     */
    fun isPermanentlyDenied(activity: Activity): Boolean {
        if (!needsPermission(activity)) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val asked = activity.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASKED_ONCE, false)
        return asked && !ActivityCompat.shouldShowRequestPermissionRationale(
            activity, Manifest.permission.POST_NOTIFICATIONS
        )
    }

    /**
     * BG-04 settings-row entry point: one tap does the right thing —
     * system settings once permanently denied (the prompt would never
     * show again), otherwise the in-context request. Wire a settings
     * row to this; the automatic ask stays [maybeRequestOnce] at the
     * first background job / live call, never cold on first launch.
     * Returns true when a dialog, prompt, or settings page was shown.
     */
    fun requestForSettings(
        activity: Activity,
        launcher: ActivityResultLauncher<String>,
    ): Boolean {
        if (!needsPermission(activity)) {
            // P3-BG-09: permission is granted but the user may have
            // deleted the alert channels in system settings; this
            // explicit settings tap is the way back.
            Notifications.ensureAlertChannels(activity)
            return false
        }
        if (isPermanentlyDenied(activity)) {
            openNotificationSettings(activity)
            return true
        }
        return requestInContext(activity, launcher)
    }

    /** Open this app's system notification-settings page. */
    fun openNotificationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            )
        }
        // Callers may pass an application/service context, which cannot
        // start an activity without this flag (it would silently no-op).
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun launch(
        activity: Activity, launcher: ActivityResultLauncher<String>
    ): Boolean {
        // P4-BG-10: launch FIRST, mark asked only on success. Marking
        // before a launch that throws (activity finishing/destroyed
        // between the rationale tap and here) spent the one
        // automatic ask with no prompt ever shown and made
        // isPermanentlyDenied misread the state.
        val launched = runCatching {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }.isSuccess
        if (!launched) return false
        // Mark as asked here too, so isPermanentlyDenied works even when
        // the caller used requestInContext directly. P5-BG-13:
        // commit(), not apply() — process death before the async
        // flush spent nothing and the automatic ask could repeat.
        activity.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ASKED_ONCE, true).commit()
        return true
    }
}
