package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.text.InputFilter
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.farid.websitebuilder.R
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Pure JVM-testable salted PBKDF2 codec for the Privacy Lock PIN.
 * Plaintext PINs are never stored or logged.
 */
object PrivacyPinCodec {
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 100_000
    private const val KEY_BITS = 256
    const val SALT_BYTES = 16
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 6

    private val DIGITS_ONLY = Regex("^[0-9]{$MIN_LENGTH,$MAX_LENGTH}$")

    fun isValidPin(pin: String): Boolean = DIGITS_ONLY.matches(pin)

    fun generateSalt(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(SALT_BYTES).also { random.nextBytes(it) }

    fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun verifyPin(pin: String, salt: ByteArray, expectedHash: ByteArray): Boolean {
        if (!isValidPin(pin) || salt.isEmpty() || expectedHash.isEmpty()) return false
        val actual = hashPin(pin, salt)
        return MessageDigest.isEqual(actual, expectedHash)
    }

    fun encodeBase64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(encoded: String?): ByteArray? {
        if (encoded.isNullOrBlank()) return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }
}

/**
 * App-level Privacy Lock backed by EncryptedSharedPreferences, salted
 * PBKDF2-HMAC-SHA256 PIN verification, and native BiometricPrompt
 * (API 28+) with device-credential fallback.
 */
object PrivacyLock {
    private const val PREFS_NAME = "privacy_lock_prefs"
    private const val KEY_ENABLED = "lock_enabled"
    private const val KEY_BIOMETRIC = "biometric_enabled"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_HASH = "pin_hash"
    private const val LOCK_GRACE_MS = 3_000L

    @Volatile
    private var unlockedForSession = false

    @Volatile
    private var lastPausedAtMs = 0L

    @Volatile
    private var unlockDialogShowing = false

    private var activeCancellation: CancellationSignal? = null

    private fun prefs(context: Context): SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrNull()

    fun isEnabled(context: Context): Boolean {
        val store = prefs(context) ?: return false
        return store.getBoolean(KEY_ENABLED, false) && hasPin(store)
    }

    fun isBiometricEnabled(context: Context): Boolean {
        val store = prefs(context) ?: return false
        return store.getBoolean(KEY_BIOMETRIC, true)
    }

    private fun hasPin(store: SharedPreferences): Boolean =
        !store.getString(KEY_SALT, null).isNullOrBlank() &&
            !store.getString(KEY_HASH, null).isNullOrBlank()

    fun canUseBiometricOrDeviceLock(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isDeviceSecure == true
    }

    fun onAppPaused() {
        lastPausedAtMs = System.currentTimeMillis()
    }

    fun shouldPromptUnlock(context: Context): Boolean {
        if (!isEnabled(context)) {
            unlockedForSession = true
            return false
        }
        val elapsed = if (lastPausedAtMs > 0L) {
            System.currentTimeMillis() - lastPausedAtMs
        } else {
            Long.MAX_VALUE
        }
        if (unlockedForSession && elapsed <= LOCK_GRACE_MS) {
            return false
        }
        unlockedForSession = false
        return true
    }

    fun promptUnlockIfLocked(
        activity: Activity,
        onUnlocked: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (unlockDialogShowing) return
        if (!shouldPromptUnlock(activity)) {
            onUnlocked()
            return
        }
        val store = prefs(activity)
        if (store == null || !store.getBoolean(KEY_ENABLED, false) || !hasPin(store)) {
            unlockedForSession = true
            onUnlocked()
            return
        }

        if (isBiometricEnabled(activity) && canUseBiometricOrDeviceLock(activity)) {
            showBiometricPrompt(activity, onUnlocked) {
                showPinUnlockDialog(activity, onUnlocked)
            }
        } else {
            showPinUnlockDialog(activity, onUnlocked)
        }
    }

    private fun showBiometricPrompt(
        activity: Activity,
        onUnlocked: () -> Unit,
        onUsePin: () -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            onUsePin()
            return
        }
        unlockDialogShowing = true
        val cancellation = CancellationSignal()
        activeCancellation = cancellation

        val builder = BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.privacy_lock))
            .setSubtitle("Unlock Website Builder")
            .setNegativeButton(
                "Use PIN",
                activity.mainExecutor,
            ) { _, _ ->
                unlockDialogShowing = false
                activeCancellation = null
                onUsePin()
            }

        val prompt = builder.build()
        prompt.authenticate(
            cancellation,
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(
                    result: BiometricPrompt.AuthenticationResult?,
                ) {
                    unlockDialogShowing = false
                    activeCancellation = null
                    unlockedForSession = true
                    lastPausedAtMs = 0L
                    onUnlocked()
                }

                override fun onAuthenticationError(
                    errorCode: Int,
                    errString: CharSequence?,
                ) {
                    unlockDialogShowing = false
                    activeCancellation = null
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onUsePin()
                    }
                }
            },
        )
    }

    private fun verifyStoredPin(context: Context, pin: String): Boolean {
        val store = prefs(context) ?: return false
        val salt = PrivacyPinCodec.decodeBase64(store.getString(KEY_SALT, null)) ?: return false
        val expected = PrivacyPinCodec.decodeBase64(store.getString(KEY_HASH, null)) ?: return false
        return PrivacyPinCodec.verifyPin(pin, salt, expected)
    }

    private fun savePin(
        context: Context,
        pin: String,
        enableLock: Boolean,
        biometric: Boolean,
    ): Boolean {
        if (!PrivacyPinCodec.isValidPin(pin)) return false
        val store = prefs(context) ?: return false
        val salt = PrivacyPinCodec.generateSalt()
        val hash = PrivacyPinCodec.hashPin(pin, salt)
        return store.edit()
            .putString(KEY_SALT, PrivacyPinCodec.encodeBase64(salt))
            .putString(KEY_HASH, PrivacyPinCodec.encodeBase64(hash))
            .putBoolean(KEY_ENABLED, enableLock)
            .putBoolean(KEY_BIOMETRIC, biometric)
            .commit()
    }

    private fun clearLock(context: Context): Boolean {
        val store = prefs(context) ?: return false
        return store.edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_SALT)
            .remove(KEY_HASH)
            .commit()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun color(context: Context, resId: Int): Int =
        ContextCompat.getColor(context, resId)

    private fun pinInput(context: Context, hintText: String): EditText =
        EditText(context).apply {
            hint = hintText
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            filters = arrayOf(InputFilter.LengthFilter(PrivacyPinCodec.MAX_LENGTH))
            gravity = Gravity.CENTER
            textSize = 20f
            letterSpacing = 0.25f
            setTextColor(color(context, R.color.text_primary))
            setHintTextColor(color(context, R.color.text_hint))
            background = ContextCompat.getDrawable(context, R.drawable.bg_card_inner)
            minHeight = dp(context, 52)
            setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10))
        }

    private fun showPinUnlockDialog(
        activity: Activity,
        onUnlocked: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        unlockDialogShowing = true

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(activity, 22), dp(activity, 24), dp(activity, 22), dp(activity, 18))
        }
        val iconWrap = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(activity, R.drawable.bg_icon_box_privacy)
        }
        iconWrap.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_lock)
                setColorFilter(color(activity, R.color.quick_privacy_icon))
                contentDescription = activity.getString(R.string.privacy_lock)
            },
            LinearLayout.LayoutParams(dp(activity, 24), dp(activity, 24)),
        )
        root.addView(iconWrap, LinearLayout.LayoutParams(dp(activity, 52), dp(activity, 52)))

        root.addView(
            TextView(activity).apply {
                text = "App Locked"
                textSize = 20f
                setTextColor(color(activity, R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 14) },
        )
        root.addView(
            TextView(activity).apply {
                text = "Enter your 4–6 digit PIN to continue."
                textSize = 13f
                setTextColor(color(activity, R.color.text_secondary))
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 4) },
        )

        val etPin = pinInput(activity, "••••")
        root.addView(
            etPin,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 16) },
        )

        val tvError = TextView(activity).apply {
            textSize = 12f
            setTextColor(color(activity, R.color.quick_privacy_icon))
            gravity = Gravity.CENTER
        }
        root.addView(
            tvError,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) },
        )

        val dialog = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)

        val btnUnlock = TextView(activity).apply {
            text = "Unlock"
            textSize = 14f
            setTextColor(color(activity, R.color.pill_primary_text))
            setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_primary)
            gravity = Gravity.CENTER
            minHeight = dp(activity, 48)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val entered = etPin.text?.toString().orEmpty()
                if (verifyStoredPin(activity, entered)) {
                    unlockDialogShowing = false
                    unlockedForSession = true
                    lastPausedAtMs = 0L
                    dialog.dismiss()
                    onUnlocked()
                } else {
                    etPin.text?.clear()
                    tvError.text = "Incorrect PIN. Try again."
                }
            }
        }
        root.addView(
            btnUnlock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 12) },
        )

        if (isBiometricEnabled(activity) && canUseBiometricOrDeviceLock(activity)) {
            val btnBio = TextView(activity).apply {
                text = "Use Biometric"
                textSize = 13f
                setTextColor(color(activity, R.color.pill_secondary_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    unlockDialogShowing = false
                    showBiometricPrompt(activity, onUnlocked) {
                        showPinUnlockDialog(activity, onUnlocked)
                    }
                }
            }
            root.addView(
                btnBio,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(activity, 8) },
            )
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP
            ) {
                activity.moveTaskToBack(true)
                true
            } else {
                false
            }
        }
        dialog.show()
    }

    /**
     * Settings dialog to enable/disable Privacy Lock, change PIN,
     * toggle Biometric unlock, or jump straight to Encrypted Backup.
     */
    fun showSettingsDialog(
        activity: Activity,
        onEncryptedBackup: () -> Unit,
    ): AlertDialog {
        val enabled = isEnabled(activity)
        val biometricOn = isBiometricEnabled(activity)
        val biometricAvailable = canUseBiometricOrDeviceLock(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 16))
        }

        lateinit var dialog: AlertDialog

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.privacy_lock)
                textSize = 19f
                setTextColor(color(activity, R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            TextView(activity).apply {
                text = if (enabled) "ON" else "OFF"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    color(
                        activity,
                        if (enabled) R.color.badge_unlimited_text else R.color.pill_secondary_count,
                    ),
                )
                background = ContextCompat.getDrawable(
                    activity,
                    if (enabled) R.drawable.bg_badge_unlimited else R.drawable.bg_pill_secondary,
                )
                setPadding(dp(activity, 10), dp(activity, 3), dp(activity, 10), dp(activity, 3))
            },
        )
        root.addView(header)

        root.addView(
            TextView(activity).apply {
                text = if (enabled) {
                    "Your app locks automatically when sent to the background."
                } else {
                    "Protect chats, keys, and provider accounts with a 4–6 digit PIN and optional biometrics."
                }
                textSize = 13f
                setTextColor(color(activity, R.color.text_secondary))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) },
        )

        fun pillAction(label: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(activity).apply {
                text = label
                textSize = 14f
                setTextColor(
                    color(
                        activity,
                        if (primary) R.color.pill_primary_text else R.color.pill_secondary_text,
                    ),
                )
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(
                    activity,
                    if (primary) R.drawable.bg_pill_primary else R.drawable.bg_pill_secondary,
                )
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }

        if (!enabled) {
            root.addView(
                pillAction("Set PIN & enable lock", primary = true) {
                    showSetPinDialog(activity, onSaved = {
                        unlockedForSession = true
                        Toast.makeText(activity, "Privacy Lock enabled", Toast.LENGTH_SHORT).show()
                    })
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(activity, 16) },
            )
        } else {
            root.addView(
                pillAction("Change PIN", primary = true) {
                    showConfirmCurrentPinDialog(activity, "Verify current PIN") {
                        showSetPinDialog(activity, onSaved = {
                            Toast.makeText(activity, "PIN updated", Toast.LENGTH_SHORT).show()
                        })
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(activity, 16) },
            )
            if (biometricAvailable) {
                root.addView(
                    pillAction(
                        if (biometricOn) "Biometric unlock: ON" else "Biometric unlock: OFF",
                        primary = false,
                    ) {
                        val store = prefs(activity)
                        if (store != null) {
                            store.edit().putBoolean(KEY_BIOMETRIC, !biometricOn).apply()
                            Toast.makeText(
                                activity,
                                if (!biometricOn) "Biometric unlock enabled" else "Biometric unlock turned off",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(activity, 8) },
                )
            }
            root.addView(
                pillAction("Turn off Privacy Lock", primary = false) {
                    showConfirmCurrentPinDialog(activity, "Enter PIN to turn off lock") {
                        if (clearLock(activity)) {
                            unlockedForSession = true
                            Toast.makeText(activity, "Privacy Lock turned off", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(activity, "Could not update lock setting", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(activity, 8) },
            )
        }

        root.addView(
            pillAction(activity.getString(R.string.encrypted_backup), primary = false) {
                onEncryptedBackup()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 12) },
        )

        root.addView(
            pillAction(activity.getString(R.string.close), primary = false) {},
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) },
        )

        dialog = AlertDialog.Builder(activity)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.show()
        return dialog
    }

    private fun showConfirmCurrentPinDialog(
        activity: Activity,
        title: String,
        onVerified: () -> Unit,
    ) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 16))
        }
        root.addView(
            TextView(activity).apply {
                text = title
                textSize = 17f
                setTextColor(color(activity, R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val etPin = pinInput(activity, "Current PIN")
        root.addView(
            etPin,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 14) },
        )
        val tvError = TextView(activity).apply {
            textSize = 12f
            setTextColor(color(activity, R.color.quick_privacy_icon))
        }
        root.addView(
            tvError,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 6) },
        )
        val dialog = AlertDialog.Builder(activity).setView(root).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.cancel)
                textSize = 14f
                setTextColor(color(activity, R.color.pill_secondary_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 4)
            },
        )
        btnRow.addView(
            TextView(activity).apply {
                text = "Confirm"
                textSize = 14f
                setTextColor(color(activity, R.color.pill_primary_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_primary)
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val entered = etPin.text?.toString().orEmpty()
                    if (verifyStoredPin(activity, entered)) {
                        dialog.dismiss()
                        onVerified()
                    } else {
                        etPin.text?.clear()
                        tvError.text = "Incorrect PIN."
                    }
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(activity, 4)
            },
        )
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 10) },
        )
        dialog.show()
    }

    private fun showSetPinDialog(
        activity: Activity,
        onSaved: () -> Unit,
    ) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 16))
        }
        root.addView(
            TextView(activity).apply {
                text = "Create 4–6 digit PIN"
                textSize = 17f
                setTextColor(color(activity, R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val etPin1 = pinInput(activity, "New PIN (4–6 digits)")
        val etPin2 = pinInput(activity, "Confirm PIN")
        root.addView(
            etPin1,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 14) },
        )
        root.addView(
            etPin2,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 10) },
        )
        val tvError = TextView(activity).apply {
            textSize = 12f
            setTextColor(color(activity, R.color.quick_privacy_icon))
        }
        root.addView(
            tvError,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 6) },
        )
        val dialog = AlertDialog.Builder(activity).setView(root).create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.cancel)
                textSize = 14f
                setTextColor(color(activity, R.color.pill_secondary_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 4)
            },
        )
        btnRow.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.save)
                textSize = 14f
                setTextColor(color(activity, R.color.pill_primary_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_primary)
                gravity = Gravity.CENTER
                minHeight = dp(activity, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val p1 = etPin1.text?.toString().orEmpty()
                    val p2 = etPin2.text?.toString().orEmpty()
                    when {
                        !PrivacyPinCodec.isValidPin(p1) ->
                            tvError.text = "Use 4 to 6 digits."
                        p1 != p2 ->
                            tvError.text = "PINs do not match."
                        else -> {
                            val ok = savePin(
                                activity,
                                p1,
                                enableLock = true,
                                biometric = canUseBiometricOrDeviceLock(activity),
                            )
                            if (ok) {
                                dialog.dismiss()
                                onSaved()
                            } else {
                                tvError.text = "Could not save PIN on this device."
                            }
                        }
                    }
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(activity, 4)
            },
        )
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 10) },
        )
        dialog.show()
    }
}
